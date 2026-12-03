package com.sd.demo.loader

import com.sd.lib.loader.FLoader
import com.sd.lib.loader.FSyncer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.ref.Reference
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class SyncerTest {

  private class BusinessException(code: Int) : RuntimeException("business error: $code")

  private class BusinessError(code: Int) : Error("business error: $code")

  private class CustomCancellationException(code: Int) : CancellationException("custom cancel: $code")

  private class PayloadException(val payload: Any) : RuntimeException("payload error")

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `test sync executes block on main thread`() {
    val mainThreadRef = AtomicReference<Thread>()
    val mainExecutor = Executors.newSingleThreadExecutor { r ->
      Thread(r, "test-main-thread").also { mainThreadRef.set(it) }
    }
    val mainDispatcher = object : MainCoroutineDispatcher() {
      private val _delegate = mainExecutor.asCoroutineDispatcher()
      override val immediate: MainCoroutineDispatcher
        get() {
          return this
        }

      override fun dispatch(context: CoroutineContext, block: Runnable) {
        _delegate.dispatch(context, block)
      }
    }
    Dispatchers.setMain(mainDispatcher)

    try {
      var blockThread: Thread? = null
      val syncer = FSyncer {
        blockThread = Thread.currentThread()
        "ok"
      }

      val result = runBlocking(Dispatchers.IO) {
        syncer.sync()
      }

      assertEquals("ok", result.getOrThrow())
      assertSame(mainThreadRef.get(), blockThread)
    } finally {
      mainExecutor.shutdownNow()
    }
  }

  @Test
  fun `test sync fallback when main dispatcher does not support immediate`() {
    runTest {
      val delegate = StandardTestDispatcher(testScheduler)
      val noImmediateMain = object : MainCoroutineDispatcher() {
        override val immediate: MainCoroutineDispatcher
          get() {
            throw UnsupportedOperationException("No immediate")
          }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
          delegate.dispatch(context, block)
        }
      }
      Dispatchers.setMain(noImmediateMain)

      val syncer = FSyncer { 42 }
      val deferred = async { syncer.sync() }
      advanceUntilIdle()

      assertEquals(42, deferred.await().getOrThrow())
    }
  }

  @Test
  fun `test multiple coroutines share single block execution`() {
    runSyncTest {
      var invokeCount = 0
      val syncer = FSyncer {
        invokeCount++
        delay(1.seconds)
        Any()
      }

      val d1 = async { syncer.sync() }

      val d2 = async { syncer.sync() }

      val d3 = async { syncer.sync() }

      runCurrent()
      assertEquals(1, invokeCount)

      advanceUntilIdle()
      val r1 = d1.await().getOrThrow()
      val r2 = d2.await().getOrThrow()
      val r3 = d3.await().getOrThrow()
      assertEquals(1, invokeCount)
      assertSame(r1, r2)
      assertSame(r1, r3)

      // 下一轮调用重新触发执行
      val r4 = syncer.sync().getOrThrow()
      assertEquals(2, invokeCount)
      assertFalse(r1 === r4)
    }
  }

  @Test
  fun `test normal exception and Error wrapped in Result without cancelling caller scope`() {
    runSyncTest {
      val exception = BusinessException(100)
      val syncer = FSyncer<Int> {
        delay(100.milliseconds)
        throw exception
      }

      var callerActiveAfterSync1 = false
      var callerActiveAfterSync2 = false

      val d1 = async {
        syncer.sync().also {
          callerActiveAfterSync1 = currentCoroutineContext().isActive
        }
      }

      val d2 = async {
        syncer.sync().also {
          callerActiveAfterSync2 = currentCoroutineContext().isActive
        }
      }

      advanceUntilIdle()
      assertSame(exception, d1.await().exceptionOrNull())
      assertSame(exception, d2.await().exceptionOrNull())
      assertTrue(callerActiveAfterSync1)
      assertTrue(callerActiveAfterSync2)

      val err = BusinessError(200)
      val errorSyncer = FSyncer<Int> { throw err }
      assertSame(err, errorSyncer.sync().exceptionOrNull())
    }
  }

  @Test
  fun `test CancellationException thrown by block is rethrown to callers`() {
    runSyncTest {
      val otherLoader = FLoader()
      val busyHolder = launch {
        otherLoader.load { awaitCancellation() }
      }
      runCurrent()

      val syncer = FSyncer {
        delay(100.milliseconds)
        otherLoader.tryLoad { 1 }.getOrThrow()
      }

      val d1 = async { runCatching { syncer.sync() } }

      val d2 = async { runCatching { syncer.sync() } }

      advanceUntilIdle()
      assertTrue(d1.await().exceptionOrNull() is FLoader.BusyCancellationException)
      assertTrue(d2.await().exceptionOrNull() is FLoader.BusyCancellationException)

      busyHolder.cancelAndJoin()

      // 直接抛出带业务字段的自定义取消异常时，原样抛给所有等待方且不影响后续同步
      val customCause = CustomCancellationException(99)
      var shouldThrowCancel = true
      val customCancelSyncer = FSyncer {
        delay(100.milliseconds)
        if (shouldThrowCancel) throw customCause
        "ok"
      }

      val c1 = async { runCatching { customCancelSyncer.sync() } }

      val c2 = async { runCatching { customCancelSyncer.sync() } }

      advanceUntilIdle()
      assertSame(customCause, c1.await().exceptionOrNull())
      assertSame(customCause, c2.await().exceptionOrNull())

      shouldThrowCancel = false
      assertEquals("ok", customCancelSyncer.sync().getOrThrow())

      // block 主动取消自身上下文时，同样将取消原因原样传给所有等待方并释放任务登记
      val selfCancelCause = CustomCancellationException(88)
      var shouldSelfCancel = true
      val selfCancelSyncer = FSyncer {
        delay(100.milliseconds)
        if (shouldSelfCancel) {
          currentCoroutineContext().cancel(selfCancelCause)
          awaitCancellation()
        }
        "recovered"
      }

      val s1 = async { runCatching { selfCancelSyncer.sync() } }

      val s2 = async { runCatching { selfCancelSyncer.sync() } }

      advanceUntilIdle()
      assertSame(selfCancelCause, s1.await().exceptionOrNull())
      assertSame(selfCancelCause, s2.await().exceptionOrNull())

      shouldSelfCancel = false
      assertEquals("recovered", selfCancelSyncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test child coroutines inside block are awaited and failure is captured`() {
    runSyncTest {
      val trace = mutableListOf<String>()
      val okSyncer = FSyncer {
        CoroutineScope(currentCoroutineContext()).launch {
          delay(100.milliseconds)
          trace.add("child-done")
        }
        trace.add("block-return")
        "done"
      }

      assertEquals("done", okSyncer.sync().getOrThrow())
      assertEquals(listOf("block-return", "child-done"), trace)

      val cause = BusinessException(7)
      val failSyncer = FSyncer {
        CoroutineScope(currentCoroutineContext()).launch {
          delay(50.milliseconds)
          throw cause
        }
        "ignored"
      }
      assertSame(cause, failSyncer.sync().exceptionOrNull())
    }
  }

  @Test
  fun `test block continues running when all callers cancel`() {
    runSyncTest {
      var blockFinished = false
      val syncer = FSyncer {
        delay(1.seconds)
        blockFinished = true
        "done"
      }

      val c1 = CustomCancellationException(1)
      val c2 = CustomCancellationException(2)
      var thrown1: Throwable? = null
      var thrown2: Throwable? = null

      val j1 = launch {
        thrown1 = runCatching { syncer.sync() }.exceptionOrNull()
      }

      val j2 = launch {
        thrown2 = runCatching { syncer.sync() }.exceptionOrNull()
      }

      runCurrent()
      j1.cancel(c1)
      j2.cancel(c2)
      runCurrent()

      assertSame(c1, thrown1)
      assertSame(c2, thrown2)
      assertFalse(blockFinished)

      // 所有调用方取消后，已发起的 block 任务仍继续执行至结束
      advanceUntilIdle()
      assertTrue(blockFinished)
    }
  }

  @Test
  fun `test partial caller cancellation including initiator keeps task shared`() {
    runSyncTest {
      var invokeCount = 0
      var jobCancelled = false
      val syncer = FSyncer {
        invokeCount++
        try {
          delay(1.seconds)
          Any()
        } catch (e: CancellationException) {
          jobCancelled = true
          throw e
        }
      }

      val cancelCause = CustomCancellationException(1)
      var c1Thrown: Throwable? = null
      val c1 = launch {
        c1Thrown = runCatching { syncer.sync() }.exceptionOrNull()
      }

      val c2 = async { syncer.sync() }

      runCurrent()
      assertEquals(1, invokeCount)

      // 首个发起者取消后仍有其他等待方，任务不中断
      c1.cancel(cancelCause)
      runCurrent()
      assertSame(cancelCause, c1Thrown)
      assertFalse(jobCancelled)

      // 期间新加入的调用方继续复用当前任务，不会取消重建
      val c3 = async { syncer.sync() }
      runCurrent()
      assertEquals(1, invokeCount)
      assertFalse(jobCancelled)

      advanceUntilIdle()
      val r2 = c2.await().getOrThrow()
      val r3 = c3.await().getOrThrow()
      assertEquals(1, invokeCount)
      assertFalse(jobCancelled)
      assertSame(r2, r3)
    }
  }

  @Test
  fun `test caller cancelled before resuming throws caller cause over success or block cancellation`() {
    runSyncTest {
      // block 正常返回，但调用方在恢复执行前已被取消，应抛出调用方的取消原因而非返回成功结果
      val callerScheduler1 = TestCoroutineScheduler()
      val callerDispatcher1 = StandardTestDispatcher(callerScheduler1)
      val okSyncer = FSyncer {
        delay(100.milliseconds)
        "ok"
      }

      val callerCause1 = CustomCancellationException(10)
      var thrown1: Throwable? = null
      val caller1 = CoroutineScope(callerDispatcher1).launch {
        thrown1 = runCatching { okSyncer.sync() }.exceptionOrNull()
      }
      try {
        callerScheduler1.runCurrent()
        advanceUntilIdle()
        assertFalse(caller1.isCompleted)

        caller1.cancel(callerCause1)
        callerScheduler1.runCurrent()
        assertTrue(caller1.isCompleted)
        assertSame(callerCause1, thrown1)
      } finally {
        caller1.cancel()
        callerScheduler1.runCurrent()
      }

      // block 抛出其他取消异常，但调用方自身也已取消，应优先抛出调用方的取消原因
      val callerScheduler2 = TestCoroutineScheduler()
      val callerDispatcher2 = StandardTestDispatcher(callerScheduler2)
      val blockCancelCause = CustomCancellationException(20)
      val cancelSyncer = FSyncer<String> {
        delay(100.milliseconds)
        throw blockCancelCause
      }

      val callerCause2 = CustomCancellationException(21)
      var thrown2: Throwable? = null
      val caller2 = CoroutineScope(callerDispatcher2).launch {
        thrown2 = runCatching { cancelSyncer.sync() }.exceptionOrNull()
      }
      try {
        callerScheduler2.runCurrent()
        advanceUntilIdle()
        assertFalse(caller2.isCompleted)

        caller2.cancel(callerCause2)
        callerScheduler2.runCurrent()
        assertTrue(caller2.isCompleted)
        assertSame(callerCause2, thrown2)
      } finally {
        caller2.cancel()
        callerScheduler2.runCurrent()
      }
    }
  }

  @Test
  fun `test already cancelled caller does not trigger block or cancel running job`() {
    runSyncTest {
      var runCount = 0
      var jobCancelled = false
      val syncer = FSyncer {
        runCount++
        try {
          delay(1.seconds)
          runCount
        } catch (e: CancellationException) {
          jobCancelled = true
          throw e
        }
      }

      // 空闲时已取消的调用方不会启动 block
      val preCancelledCause = CustomCancellationException(10)
      var preThrown: Throwable? = null
      val preJob = launch {
        currentCoroutineContext().cancel(preCancelledCause)
        preThrown = runCatching { syncer.sync() }.exceptionOrNull()
      }
      preJob.join()
      assertSame(preCancelledCause, preThrown)
      assertEquals(0, runCount)

      // 启动一轮任务并取消等待者，使任务在后台独立运行
      val firstCaller = launch { syncer.sync() }
      runCurrent()
      assertEquals(1, runCount)
      firstCaller.cancelAndJoin()

      // 此时再次由已取消的调用方进入 sync()，不能把后台运行中的任务取消掉
      val secondPreJob = launch {
        currentCoroutineContext().cancel(CustomCancellationException(11))
        runCatching { syncer.sync() }
      }
      secondPreJob.join()
      advanceUntilIdle()

      assertEquals(1, runCount)
      assertFalse(jobCancelled)
    }
  }

  @Test
  fun `test first sync cancels orphan job waits cleanup and runs new block`() {
    runSyncTest {
      val events = mutableListOf<String>()
      var attempt = 0
      val syncer = FSyncer {
        val id = ++attempt
        events.add("start-$id")
        try {
          delay(1.seconds)
          events.add("finish-$id")
          id
        } catch (e: CancellationException) {
          withContext(NonCancellable) {
            delay(500.milliseconds)
            events.add("cleanup-$id")
          }
          throw e
        }
      }

      val caller1 = launch { syncer.sync() }
      runCurrent()
      assertEquals(listOf("start-1"), events)

      // 第一个调用方取消，任务 1 继续在后台运行
      caller1.cancelAndJoin()

      // 新的第一个协程触发 sync()，取消任务 1，等其 NonCancellable 清理完再执行任务 2
      val caller2 = async { syncer.sync() }
      runCurrent()
      assertEquals(listOf("start-1"), events)

      advanceUntilIdle()
      assertEquals(2, caller2.await().getOrThrow())
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "finish-2"), events)
    }
  }

  @Test
  fun `test multi-wave replacement skips intermediate queued job`() {
    runSyncTest {
      val events = mutableListOf<String>()
      val cleanupGate = CompletableDeferred<Unit>()
      var runId = 0
      val syncer = FSyncer {
        val id = ++runId
        events.add("start-$id")
        if (id == 1) {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              cleanupGate.await()
              events.add("cleanup-1")
            }
          }
        } else {
          delay(100.milliseconds)
          events.add("finish-$id")
          id
        }
      }

      // 第 1 波启动并取消调用方
      val w1 = launch { syncer.sync() }
      runCurrent()
      w1.cancelAndJoin()

      // 第 2 波触发任务 1 取消（卡在 cleanupGate），任务 2 排队等待，随后第 2 波调用方也取消
      val w2 = launch { syncer.sync() }
      runCurrent()
      w2.cancelAndJoin()

      // 第 3 波到来，取消排队中的任务 2；放行任务 1 清理后只执行最新的任务，不执行中间排队任务
      val w3 = async { syncer.sync() }
      runCurrent()
      cleanupGate.complete(Unit)
      advanceUntilIdle()

      assertEquals(2, w3.await().getOrThrow())
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "finish-2"), events)
    }
  }

  @Test
  fun `test nested sync on same instance fails while different instance succeeds`() {
    runSyncTest {
      val innerSyncer = FSyncer { "inner" }
      lateinit var outerSyncer: FSyncer<String>
      outerSyncer = FSyncer {
        val inner = innerSyncer.sync().getOrThrow()
        assertEquals("inner", inner)
        outerSyncer.sync().getOrThrow()
      }

      val result = outerSyncer.sync()
      val error = result.exceptionOrNull()
      assertTrue(error is IllegalStateException)
      assertEquals("Nested invoke", error?.message)

      // 锁已正常释放，后续调用不受影响
      var recoverSyncer: FSyncer<String>? = null
      recoverSyncer = FSyncer {
        val nested = runCatching { recoverSyncer!!.sync() }.exceptionOrNull()
        assertTrue(nested is IllegalStateException)
        "recovered"
      }
      assertEquals("recovered", recoverSyncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test orphan job failure or cleanup failure does not block subsequent sync`() {
    runSyncTest {
      // 所有等待方取消后，孤儿任务在后台抛出普通异常或 Error，不影响后续同步
      var mode = 0
      val syncer = FSyncer {
        when (++mode) {
          1 -> {
            delay(500.milliseconds)
            throw BusinessException(1)
          }
          2 -> {
            delay(500.milliseconds)
            throw BusinessError(2)
          }
          else -> mode
        }
      }

      val c1 = launch { syncer.sync() }
      runCurrent()
      c1.cancelAndJoin()
      advanceUntilIdle()

      val c2 = launch { syncer.sync() }
      runCurrent()
      c2.cancelAndJoin()
      advanceUntilIdle()

      assertEquals(3, syncer.sync().getOrThrow())

      // 孤儿任务被新 sync 取消后在 finally 清理中抛出异常，不会篡改新任务状态或阻塞新任务
      val events = mutableListOf<String>()
      var attempt = 0
      val cleanupFailSyncer = FSyncer {
        val id = ++attempt
        events.add("start-$id")
        if (id == 1) {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              delay(200.milliseconds)
              events.add("cleanup-throw-1")
            }
            throw BusinessException(3)
          }
        } else {
          events.add("finish-$id")
          id
        }
      }

      val w1 = launch { cleanupFailSyncer.sync() }
      runCurrent()
      w1.cancelAndJoin()

      val w2 = async { cleanupFailSyncer.sync() }
      advanceUntilIdle()

      assertEquals(2, w2.await().getOrThrow())
      assertEquals(listOf("start-1", "cleanup-throw-1", "start-2", "finish-2"), events)
    }
  }

  @Test
  fun `test nested sync from detached coroutine with inherited context after sync finished`() {
    runSyncTest {
      val release = CompletableDeferred<Unit>()
      val detachedJob = Job()
      var nestedError: Throwable? = null
      lateinit var syncer: FSyncer<Int>
      syncer = FSyncer {
        // 继承当前上下文但换成独立 Job 的协程不挂在当前同步上，却带着嵌套标记
        CoroutineScope(currentCoroutineContext() + detachedJob).launch {
          release.await()
          nestedError = runCatching { syncer.sync() }.exceptionOrNull()
        }
        1
      }

      try {
        assertEquals(1, syncer.sync().getOrThrow())

        // 同步已结束，该独立协程调用同一实例仍抛出 Nested invoke
        release.complete(Unit)
        runCurrent()
        assertTrue(nestedError is IllegalStateException)
        assertFalse(nestedError is CancellationException)
        assertEquals("Nested invoke", nestedError?.message)
        assertEquals(1, syncer.sync().getOrThrow())
      } finally {
        release.complete(Unit)
        detachedJob.cancel()
      }
    }
  }

  @Test
  fun `test unconfined caller reentrant sync upon completion starts next round`() {
    runTest {
      Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
      var count = 0
      val syncer = FSyncer {
        ++count
      }

      var secondResult = 0
      val job = launch(UnconfinedTestDispatcher(testScheduler)) {
        val first = syncer.sync().getOrThrow()
        assertEquals(1, first)
        secondResult = syncer.sync().getOrThrow()
      }
      job.join()

      assertEquals(2, secondResult)
      assertEquals(2, count)
    }
  }

  @Test
  fun `test unconfined caller reentrant sync in cancellation finally starts next round`() {
    runTest {
      Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
      var count = 0
      val syncer = FSyncer {
        val id = ++count
        if (id == 1) {
          awaitCancellation()
        } else {
          id
        }
      }

      var secondResult = 0
      val job = launch(UnconfinedTestDispatcher(testScheduler)) {
        try {
          syncer.sync()
        } finally {
          withContext(NonCancellable) {
            secondResult = syncer.sync().getOrThrow()
          }
        }
      }
      job.cancelAndJoin()

      assertEquals(2, secondResult)
      assertEquals(2, count)
    }
  }

  @Test(timeout = 10_000)
  fun `test multithreaded concurrent sync and cancellation stress`() {
    val mainThreadRef = AtomicReference<Thread>()
    val mainExecutor = Executors.newSingleThreadExecutor { r ->
      Thread(r, "stress-main").also { mainThreadRef.set(it) }
    }
    val workerExecutor = Executors.newFixedThreadPool(4)
    val mainDelegate = mainExecutor.asCoroutineDispatcher()
    val mainDispatcher = object : MainCoroutineDispatcher() {
      override val immediate: MainCoroutineDispatcher
        get() {
          return this
        }

      override fun dispatch(context: CoroutineContext, block: Runnable) {
        mainDelegate.dispatch(context, block)
      }
    }
    Dispatchers.setMain(mainDispatcher)

    try {
      val inBlock = AtomicBoolean(false)
      val overlapDetected = AtomicBoolean(false)
      val counter = AtomicInteger(0)
      val syncer = FSyncer {
        if (!inBlock.compareAndSet(false, true)) {
          overlapDetected.set(true)
        }
        try {
          assertTrue(Thread.currentThread() === mainThreadRef.get())
          delay(1.milliseconds)
          counter.incrementAndGet()
        } catch (e: CancellationException) {
          withContext(NonCancellable) {
            yield()
          }
          throw e
        } finally {
          inBlock.set(false)
        }
      }

      val workerDispatcher = workerExecutor.asCoroutineDispatcher()
      runBlocking(workerDispatcher) {
        repeat(200) { round ->
          // 每 4 轮整波全部取消，覆盖多线程下 waiters 归零与孤儿任务被下一波取消顶替的竞争
          val cancelAll = (round % 4) == 0
          val jobs = (0 until 6).map { idx ->
            val shouldCancel = cancelAll || (((round + idx) % 3) == 0)
            async {
              if (shouldCancel) {
                val child = launch { syncer.sync() }
                if ((idx % 2) == 0) {
                  delay(1.milliseconds)
                }
                child.cancelAndJoin()
                -1
              } else {
                syncer.sync().getOrThrow()
              }
            }
          }
          val results = jobs.awaitAll().filter { it > 0 }
          results.forEach { assertTrue(it > 0) }
        }
        assertTrue(syncer.sync().getOrThrow() > 0)
      }

      assertFalse(overlapDetected.get())
    } finally {
      workerExecutor.shutdownNow()
      mainExecutor.shutdownNow()
    }
  }

  @Test(timeout = 10_000)
  fun `test sync releases result and exception references`() {
    var produceError = false
    val syncer = FSyncer {
      if (produceError) throw PayloadException(Any())
      Any()
    }

    assertReleased(syncer) {
      syncer.sync().getOrThrow()
    }

    produceError = true
    assertReleased(syncer) {
      val err = syncer.sync().exceptionOrNull() as PayloadException
      err.payload
    }
  }

  @Test(timeout = 10_000)
  fun `test orphan job releases result and exception references after background completion`() {
    var produceError = false
    val holder = AtomicReference<Any?>()
    val syncer = FSyncer {
      delay(100.milliseconds)
      if (produceError) {
        val payload = Any()
        holder.set(payload)
        throw PayloadException(payload)
      }
      Any().also { holder.set(it) }
    }

    assertReleased(syncer) {
      val caller = launch { syncer.sync() }
      runCurrent()
      caller.cancelAndJoin()
      advanceUntilIdle()
      checkNotNull(holder.getAndSet(null))
    }

    produceError = true
    assertReleased(syncer) {
      val caller = launch { syncer.sync() }
      runCurrent()
      caller.cancelAndJoin()
      advanceUntilIdle()
      checkNotNull(holder.getAndSet(null))
    }
  }

  private fun assertReleased(syncer: FSyncer<Any>, block: suspend TestScope.() -> Any) {
    val queue = ReferenceQueue<Any>()
    val reference = loadSyncReference(syncer, queue, block)
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    try {
      do {
        System.gc()
        if (queue.remove(50) === reference) return
      } while (System.nanoTime() < deadline)
      assertNull(reference.get())
    } finally {
      Reference.reachabilityFence(syncer)
    }
  }

  private fun loadSyncReference(
    syncer: FSyncer<Any>,
    queue: ReferenceQueue<Any>,
    block: suspend TestScope.() -> Any,
  ): WeakReference<Any> {
    var reference: WeakReference<Any>? = null
    runSyncTest {
      reference = WeakReference(block(), queue)
    }
    Reference.reachabilityFence(syncer)
    return checkNotNull(reference)
  }

  private fun runSyncTest(block: suspend TestScope.() -> Unit) {
    runTest {
      Dispatchers.setMain(StandardTestDispatcher(testScheduler))
      try {
        block()
      } finally {
        Dispatchers.resetMain()
      }
    }
  }
}
