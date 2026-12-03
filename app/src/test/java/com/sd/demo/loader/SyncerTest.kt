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
import kotlinx.coroutines.withTimeout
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

      // 子协程抛出 Error 时同样包装为 Result.failure，不触发未捕获异常且正常释放互斥锁
      var throwChildError = true
      val err = BusinessError(8)
      val errorSyncer = FSyncer {
        if (throwChildError) {
          CoroutineScope(currentCoroutineContext()).launch {
            delay(50.milliseconds)
            throw err
          }
        }
        "recovered"
      }
      val e1 = async { errorSyncer.sync() }

      val e2 = async { errorSyncer.sync() }

      advanceUntilIdle()
      assertSame(err, e1.await().exceptionOrNull())
      assertSame(err, e2.await().exceptionOrNull())
      throwChildError = false
      assertEquals("recovered", errorSyncer.sync().getOrThrow())

      // 子协程内的取消异常只取消该子协程，不影响兄弟子协程和外层同步结果
      val busyLoader = FLoader()
      val busyHolder = launch { busyLoader.load { awaitCancellation() } }
      runCurrent()

      val childCancelTrace = mutableListOf<String>()
      var childCause: Throwable? = null
      val childCancelSyncer = FSyncer {
        val scope = CoroutineScope(currentCoroutineContext())
        scope.launch {
          busyLoader.tryLoad { }
        }.invokeOnCompletion { childCause = it }

        scope.launch {
          delay(50.milliseconds)
          childCancelTrace.add("sibling-done")
        }
        childCancelTrace.add("block-return")
        "ok"
      }

      assertEquals("ok", childCancelSyncer.sync().getOrThrow())
      assertTrue(childCause is FLoader.BusyCancellationException)
      assertEquals(listOf("block-return", "sibling-done"), childCancelTrace)
      busyHolder.cancelAndJoin()
    }
  }

  @Test
  fun `test child coroutine cleanup is awaited when sync is cancelled or replaced`() {
    runSyncTest {
      val events = mutableListOf<String>()
      val cleanupGate1 = CompletableDeferred<Unit>()
      val cleanupGate2 = CompletableDeferred<Unit>()
      var attempt = 0
      val syncer = FSyncer {
        val id = ++attempt
        events.add("block-return-$id")
        if (id <= 2) {
          val gate = if (id == 1) cleanupGate1 else cleanupGate2
          CoroutineScope(currentCoroutineContext()).launch {
            try {
              awaitCancellation()
            } finally {
              withContext(NonCancellable) {
                gate.await()
                events.add("child-cleanup-$id")
              }
            }
          }
        }
        id
      }

      // block 已返回但子协程仍在运行，主动 cancel 后等待方与下一轮 sync 都必须等子协程清理结束
      val c1 = async { runCatching { syncer.sync() } }
      runCurrent()
      assertEquals(listOf("block-return-1"), events)

      syncer.cancel()
      val nextAfterCancel = async { syncer.sync() }
      runCurrent()
      assertFalse(c1.isCompleted)
      assertFalse(nextAfterCancel.isCompleted)
      assertEquals(listOf("block-return-1"), events)

      cleanupGate1.complete(Unit)
      runCurrent()
      assertTrue(c1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertEquals(listOf("block-return-1", "child-cleanup-1", "block-return-2"), events)
      assertFalse(nextAfterCancel.isCompleted)

      // 无等待方时新的 sync 取消孤儿任务的子协程，同样等待子协程清理结束后再进入下一轮
      nextAfterCancel.cancelAndJoin()
      val nextAfterReplace = async { syncer.sync() }
      runCurrent()
      assertFalse(nextAfterReplace.isCompleted)
      assertEquals(listOf("block-return-1", "child-cleanup-1", "block-return-2"), events)

      cleanupGate2.complete(Unit)
      advanceUntilIdle()
      assertEquals(3, nextAfterReplace.await().getOrThrow())
      assertEquals(
        listOf("block-return-1", "child-cleanup-1", "block-return-2", "child-cleanup-2", "block-return-3"),
        events,
      )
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
  fun `test sync inside NonCancellable ignores caller cancellation and awaits completion`() {
    runSyncTest {
      var attempt = 0
      val syncer = FSyncer {
        delay(200.milliseconds)
        ++attempt
      }

      // 调用方已取消时，在 NonCancellable 中仍可正常触发并等待挂起中的同步完成
      var resultFromPreCancelled = 0
      val preCancelledCaller = launch {
        currentCoroutineContext().cancel(CustomCancellationException(1))
        resultFromPreCancelled = withContext(NonCancellable) {
          syncer.sync().getOrThrow()
        }
      }
      advanceUntilIdle()
      preCancelledCaller.join()
      assertEquals(1, resultFromPreCancelled)

      // 等待期间外层调用方被取消时，NonCancellable 内的 sync 不受影响继续等待完成
      var resultWhileCancelled = 0
      val waitingCaller = launch {
        resultWhileCancelled = withContext(NonCancellable) {
          syncer.sync().getOrThrow()
        }
      }
      runCurrent()
      waitingCaller.cancel(CustomCancellationException(2))
      runCurrent()
      assertFalse(waitingCaller.isCompleted)

      advanceUntilIdle()
      waitingCaller.join()
      assertEquals(2, resultWhileCancelled)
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

  @Test
  fun `test immediate inline execution handles exceptions nested invoke and self cancel`() {
    runTest {
      val unconfined = UnconfinedTestDispatcher(testScheduler)
      Dispatchers.setMain(unconfined)

      // 内联执行抛出普通异常与 Error 时正常包装，且后续调用不受影响
      val businessErr = BusinessException(1)
      val fatalErr = BusinessError(2)
      var mode = 0
      val errorSyncer = FSyncer {
        when (++mode) {
          1 -> throw businessErr
          2 -> throw fatalErr
          else -> "ok-$mode"
        }
      }
      withContext(unconfined) {
        assertSame(businessErr, errorSyncer.sync().exceptionOrNull())
        assertSame(fatalErr, errorSyncer.sync().exceptionOrNull())
        assertEquals("ok-3", errorSyncer.sync().getOrThrow())
      }

      // 内联执行抛出取消异常时原样抛出，后续调用正常
      val cancelCause = CustomCancellationException(3)
      var throwCancel = true
      val cancelSyncer = FSyncer {
        if (throwCancel) throw cancelCause
        "recovered"
      }
      withContext(unconfined) {
        assertSame(cancelCause, runCatching { cancelSyncer.sync() }.exceptionOrNull())
        throwCancel = false
        assertEquals("recovered", cancelSyncer.sync().getOrThrow())
      }

      // 内联执行期间嵌套调用同一实例时抛出 Nested invoke 并释放锁
      var shouldNest = true
      lateinit var nestedSyncer: FSyncer<String>
      nestedSyncer = FSyncer {
        if (shouldNest) {
          nestedSyncer.sync().getOrThrow()
        } else {
          "after-nested"
        }
      }
      withContext(unconfined) {
        val nestedEx = nestedSyncer.sync().exceptionOrNull()
        assertTrue(nestedEx is IllegalStateException)
        assertEquals("Nested invoke", nestedEx?.message)
        shouldNest = false
        assertEquals("after-nested", nestedSyncer.sync().getOrThrow())
      }

      // 内联执行期间回调内自调用 cancel() 时抛出 ManualCancellationException，后续调用正常
      var shouldSelfCancel = true
      lateinit var selfCancelSyncer: FSyncer<String>
      selfCancelSyncer = FSyncer {
        if (shouldSelfCancel) {
          selfCancelSyncer.cancel()
        }
        "after-cancel"
      }
      withContext(unconfined) {
        assertTrue(runCatching { selfCancelSyncer.sync() }.exceptionOrNull() is FSyncer.ManualCancellationException)
        shouldSelfCancel = false
        assertEquals("after-cancel", selfCancelSyncer.sync().getOrThrow())
      }
    }
  }

  @Test
  fun `test cancel when idle is no-op and subsequent sync succeeds`() {
    runSyncTest {
      var count = 0
      val syncer = FSyncer { ++count }

      syncer.cancel()
      assertEquals(1, syncer.sync().getOrThrow())

      syncer.cancel()
      assertEquals(2, syncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test cancel cancels running sync and throws ManualCancellationException to all callers after cleanup`() {
    runSyncTest {
      val events = mutableListOf<String>()
      var blockCause: Throwable? = null
      var attempt = 0
      val syncer = FSyncer {
        val id = ++attempt
        events.add("start-$id")
        try {
          delay(1.seconds)
          events.add("finish-$id")
          id
        } catch (e: CancellationException) {
          blockCause = e
          withContext(NonCancellable) {
            delay(500.milliseconds)
            events.add("cleanup-$id")
          }
          throw e
        }
      }

      val d1 = async { runCatching { syncer.sync() } }

      val d2 = async { runCatching { syncer.sync() } }

      runCurrent()
      assertEquals(listOf("start-1"), events)

      // 主动取消后立即返回，等待方在清理结束后与回调同样收到 ManualCancellationException
      syncer.cancel()
      syncer.cancel()
      runCurrent()
      assertFalse(d1.isCompleted)
      assertFalse(d2.isCompleted)
      assertEquals(listOf("start-1"), events)

      advanceUntilIdle()
      val e1 = d1.await().exceptionOrNull()
      val e2 = d2.await().exceptionOrNull()
      assertTrue(e1 is FSyncer.ManualCancellationException)
      assertTrue(e2 is FSyncer.ManualCancellationException)
      assertTrue(blockCause is FSyncer.ManualCancellationException)
      assertEquals("Cancelled manually", e1?.message)
      assertEquals(listOf("start-1", "cleanup-1"), events)

      assertEquals(2, syncer.sync().getOrThrow())
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "finish-2"), events)
    }
  }

  @Test
  fun `test sync after cancel does not reuse cancelled task and waits for cleanup`() {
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

      val d1 = async { runCatching { syncer.sync() } }
      runCurrent()
      assertEquals(listOf("start-1"), events)

      syncer.cancel()
      runCurrent()
      assertFalse(d1.isCompleted)

      // cancel 之后发起的 sync 不会复用已取消任务，等旧任务清理完后共享新一轮执行
      val d2 = async { syncer.sync() }

      val d3 = async { syncer.sync() }

      runCurrent()
      assertEquals(listOf("start-1"), events)

      advanceUntilIdle()
      assertTrue(d1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertEquals(2, d2.await().getOrThrow())
      assertEquals(2, d3.await().getOrThrow())
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "finish-2"), events)
    }
  }

  @Test
  fun `test cancel cancels orphan background job`() {
    runSyncTest {
      val events = mutableListOf<String>()
      var blockCause: Throwable? = null
      var attempt = 0
      val syncer = FSyncer {
        val id = ++attempt
        events.add("start-$id")
        try {
          delay(1.seconds)
          events.add("finish-$id")
          id
        } catch (e: CancellationException) {
          blockCause = e
          events.add("cancelled-$id")
          throw e
        }
      }

      val caller1 = launch { syncer.sync() }
      runCurrent()
      caller1.cancelAndJoin()
      assertEquals(listOf("start-1"), events)

      // 无等待方的后台孤儿任务同样会被 cancel 取消
      syncer.cancel()
      runCurrent()
      assertTrue(blockCause is FSyncer.ManualCancellationException)
      assertEquals(listOf("start-1", "cancelled-1"), events)

      assertEquals(2, syncer.sync().getOrThrow())
      assertEquals(listOf("start-1", "cancelled-1", "start-2", "finish-2"), events)
    }
  }

  @Test
  fun `test cancel cancels queued sync immediately while previous task is in cleanup`() {
    runSyncTest {
      val events = mutableListOf<String>()
      val cleanupGate = CompletableDeferred<Unit>()
      var attempt = 0
      val syncer = FSyncer {
        val id = ++attempt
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
          events.add("finish-$id")
          id
        }
      }

      val w1 = launch { syncer.sync() }
      runCurrent()
      w1.cancelAndJoin()

      // 第 2 波排队等待任务 1 清理释放锁
      val w2 = async { runCatching { syncer.sync() } }
      runCurrent()
      assertFalse(w2.isCompleted)

      // 此时调用 cancel，排队中的第 2 波尚未进入 block，立即抛出 ManualCancellationException
      syncer.cancel()
      runCurrent()
      assertTrue(w2.isCompleted)
      assertTrue(w2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertEquals(listOf("start-1"), events)

      cleanupGate.complete(Unit)
      advanceUntilIdle()
      assertEquals(2, syncer.sync().getOrThrow())
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "finish-2"), events)
    }
  }

  @Test
  fun `test caller cancelled during cleanup after manual cancel exits immediately with caller cause`() {
    runSyncTest {
      val cleanupGate = CompletableDeferred<Unit>()
      val syncer = FSyncer {
        try {
          awaitCancellation()
        } finally {
          withContext(NonCancellable) {
            cleanupGate.await()
          }
        }
      }

      var thrown: Throwable? = null
      val caller = launch {
        thrown = runCatching { syncer.sync() }.exceptionOrNull()
      }
      runCurrent()

      syncer.cancel()
      runCurrent()
      assertFalse(caller.isCompleted)

      // 旧任务仍在 NonCancellable 清理时，等待方自身取消可立即退出，不被清理阻塞
      val callerCause = CustomCancellationException(55)
      caller.cancel(callerCause)
      runCurrent()
      assertTrue(caller.isCompleted)
      assertSame(callerCause, thrown)

      cleanupGate.complete(Unit)
      advanceUntilIdle()
    }
  }

  @Test
  fun `test cancel before dispatched job runs prevents block and throws ManualCancellationException`() {
    runSyncTest {
      var invokeCount = 0
      var shouldRun = false
      val syncer = FSyncer {
        invokeCount++
        if (shouldRun) invokeCount else error("should not run")
      }

      // 调用方在 Unconfined 上同步完成登记，Main 上的任务尚未被调度执行时立即 cancel
      val d1 = async(UnconfinedTestDispatcher(testScheduler)) {
        runCatching { syncer.sync() }
      }
      syncer.cancel()
      advanceUntilIdle()

      assertEquals(0, invokeCount)
      assertTrue(d1.await().exceptionOrNull() is FSyncer.ManualCancellationException)

      shouldRun = true
      assertEquals(1, syncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test doSync checks cancelCause inside lock before job cancellation arrives`() {
    runSyncTest {
      var invokeCount = 0
      val syncer = FSyncer {
        ++invokeCount
      }

      val unconfined = UnconfinedTestDispatcher(testScheduler)
      val d1 = async(unconfined) {
        runCatching { syncer.sync() }
      }

      val d2 = async(unconfined) {
        runCatching { syncer.sync() }
      }

      // 模拟 cancel() 已在 _lock 内清空 _task 并写入 cancelCause，但锁外的 job.cancel 尚未执行
      val manualCause = FSyncer.ManualCancellationException()
      val lock = checkNotNull(syncer.readField("_lock"))
      synchronized(lock) {
        val task = checkNotNull(syncer.readField("_task"))
        val job = task.readField("job") as Job
        assertTrue(job.isActive)
        assertFalse(job.isCancelled)
        syncer.writeField("_task", null)
        task.writeField("cancelCause", manualCause)
      }

      // 此时未取消的 job 被调度进入 doSync，必须识别 cancelCause 完成 deferred，不能提前返回导致等待方挂起
      advanceUntilIdle()
      assertEquals(0, invokeCount)
      assertTrue(d1.isCompleted)
      assertTrue(d2.isCompleted)
      assertTrue(d1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(d2.await().exceptionOrNull() is FSyncer.ManualCancellationException)

      assertEquals(1, syncer.sync().getOrThrow())
      assertEquals(1, invokeCount)
    }
  }

  @Test
  fun `test swallowed or replaced cancellation in block after manual cancel still throws ManualCancellationException`() {
    runSyncTest {
      var receivedInSwallow: Throwable? = null
      val swallowSyncer = FSyncer {
        try {
          awaitCancellation()
        } catch (e: CancellationException) {
          receivedInSwallow = e
          "swallowed"
        }
      }

      val d1 = async { runCatching { swallowSyncer.sync() } }
      runCurrent()
      swallowSyncer.cancel()
      advanceUntilIdle()

      val e1 = d1.await().exceptionOrNull()
      assertTrue(e1 is FSyncer.ManualCancellationException)
      assertTrue(receivedInSwallow is FSyncer.ManualCancellationException)

      var receivedInReplace: Throwable? = null
      val replaceSyncer = FSyncer<String> {
        try {
          awaitCancellation()
        } catch (e: CancellationException) {
          receivedInReplace = e
          throw CustomCancellationException(77)
        }
      }

      val d2 = async { runCatching { replaceSyncer.sync() } }
      runCurrent()
      replaceSyncer.cancel()
      advanceUntilIdle()

      val e2 = d2.await().exceptionOrNull()
      assertTrue(e2 is FSyncer.ManualCancellationException)
      assertTrue(receivedInReplace is FSyncer.ManualCancellationException)

      // 清理阶段发生 withTimeout 超时时，抛出的仍是最初的 ManualCancellationException
      val timeoutCleanupSyncer = FSyncer<String> {
        try {
          awaitCancellation()
        } finally {
          withContext(NonCancellable) {
            withTimeout(50.milliseconds) {
              awaitCancellation()
            }
          }
        }
      }

      val d3 = async {
        withContext(NonCancellable) {
          runCatching { timeoutCleanupSyncer.sync() }
        }
      }
      runCurrent()
      timeoutCleanupSyncer.cancel()
      advanceUntilIdle()

      assertTrue(d3.await().exceptionOrNull() is FSyncer.ManualCancellationException)
    }
  }

  @Test
  fun `test nested FSyncer propagates ManualCancellationException in both directions`() {
    runSyncTest {
      // 外层被 cancel 时，内层 sync 的等待被取消，内层回调收到外层的 ManualCancellationException
      val innerStarted = CompletableDeferred<Unit>()
      val innerGate = CompletableDeferred<Unit>()
      val innerSyncer1 = FSyncer {
        innerStarted.complete(Unit)
        innerGate.await()
        "inner"
      }
      var caughtInOuterBlock: Throwable? = null
      val outerSyncer1 = FSyncer {
        try {
          innerSyncer1.sync().getOrThrow()
        } catch (e: CancellationException) {
          caughtInOuterBlock = e
          throw e
        }
      }

      val outerCaller1 = async { runCatching { outerSyncer1.sync() } }
      runCurrent()
      assertTrue(innerStarted.isCompleted)

      outerSyncer1.cancel()
      runCurrent()
      assertTrue(outerCaller1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(caughtInOuterBlock is FSyncer.ManualCancellationException)
      innerGate.complete(Unit)
      advanceUntilIdle()

      // 内层被 cancel 时，ManualCancellationException 经外层原样向外抛出
      val innerSyncer2 = FSyncer<String> {
        awaitCancellation()
      }
      val outerSyncer2 = FSyncer {
        innerSyncer2.sync().getOrThrow()
      }

      val outerCaller2 = async { runCatching { outerSyncer2.sync() } }
      runCurrent()
      innerSyncer2.cancel()
      advanceUntilIdle()

      assertTrue(outerCaller2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
    }
  }

  @Test
  fun `test cancel inside block cancels current sync and queued sync without Nested invoke`() {
    runSyncTest {
      // 在同步回调内调用 cancel 不会触发 Nested invoke，而是取消当前同步任务
      lateinit var selfCancelSyncer: FSyncer<String>
      selfCancelSyncer = FSyncer {
        selfCancelSyncer.cancel()
        "ignored"
      }

      val selfResult = runCatching { selfCancelSyncer.sync() }.exceptionOrNull()
      assertTrue(selfResult is FSyncer.ManualCancellationException)

      // 在清理阶段调用 cancel 会一并取消已在排队等待的新 sync
      val events = mutableListOf<String>()
      val cleanupEntered = CompletableDeferred<Unit>()
      val releaseCancel = CompletableDeferred<Unit>()
      var attempt = 0
      lateinit var syncer: FSyncer<Int>
      syncer = FSyncer {
        val id = ++attempt
        events.add("start-$id")
        if (id == 1) {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              cleanupEntered.complete(Unit)
              releaseCancel.await()
              syncer.cancel()
              events.add("cleanup-1")
            }
          }
        } else {
          events.add("finish-$id")
          id
        }
      }

      val w1 = launch { syncer.sync() }
      runCurrent()
      w1.cancelAndJoin()

      val w2 = async { runCatching { syncer.sync() } }
      runCurrent()
      assertTrue(cleanupEntered.isCompleted)

      releaseCancel.complete(Unit)
      advanceUntilIdle()

      assertTrue(w2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertEquals(listOf("start-1", "cleanup-1"), events)
      assertEquals(2, syncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test unconfined caller reentrant sync in catch after manual cancel starts next round`() {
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

      var caughtManual = false
      var secondResult = 0
      val job = launch(UnconfinedTestDispatcher(testScheduler)) {
        try {
          syncer.sync()
        } catch (_: FSyncer.ManualCancellationException) {
          caughtManual = true
          secondResult = syncer.sync().getOrThrow()
        }
      }

      syncer.cancel()
      job.join()

      assertTrue(caughtManual)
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
          if ((counter.get() % 3) == 0) {
            yield()
          }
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
        repeat(1500) { round ->
          // 交替覆盖调用方整波取消、无延迟或让出后主动 cancel() 与多线程共享完成
          val cancelAllCallers = (round % 4) == 0
          val manualCancelRound = (round % 3) == 0
          val jobs = (0 until 6).map { idx ->
            val shouldCancelCaller = cancelAllCallers || (((round + idx) % 3) == 0)
            async {
              if (manualCancelRound && (idx == 0)) {
                if ((round % 2) == 0) {
                  yield()
                }
                syncer.cancel()
                -1
              } else if (shouldCancelCaller) {
                val child = launch { syncer.sync() }
                if ((idx % 2) == 0) {
                  yield()
                }
                child.cancelAndJoin()
                -1
              } else {
                try {
                  syncer.sync().getOrThrow()
                } catch (_: FSyncer.ManualCancellationException) {
                  -1
                }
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

    val cancelSyncer = FSyncer<Any> {
      awaitCancellation()
    }
    assertReleased(cancelSyncer) {
      val deferred = async { runCatching { cancelSyncer.sync() } }
      runCurrent()
      cancelSyncer.cancel()
      advanceUntilIdle()
      deferred.await().exceptionOrNull() as FSyncer.ManualCancellationException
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

  @Test(timeout = 10_000)
  fun `test cancelled caller closure is released while background sync is still running`() {
    val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "ref-main") }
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

    val blockStarted = CompletableDeferred<Unit>()
    val releaseBlock = CompletableDeferred<Unit>()
    val syncer = FSyncer {
      blockStarted.complete(Unit)
      releaseBlock.await()
      "done"
    }

    try {
      val queue = ReferenceQueue<Any>()
      val reference = startAndCancelCallerCapturingObject(syncer, blockStarted, queue)
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      do {
        System.gc()
        if (queue.remove(50) === reference) break
      } while (System.nanoTime() < deadline)
      assertNull(reference.get())
    } finally {
      releaseBlock.complete(Unit)
      Reference.reachabilityFence(syncer)
      mainExecutor.shutdownNow()
    }
  }

  private fun startAndCancelCallerCapturingObject(
    syncer: FSyncer<String>,
    blockStarted: CompletableDeferred<Unit>,
    queue: ReferenceQueue<Any>,
  ): WeakReference<Any> {
    var reference: WeakReference<Any>? = null
    runBlocking(Dispatchers.Default) {
      val capture = Any()
      reference = WeakReference(capture, queue)
      val caller = launch {
        // 让协程帧持有 capture
        val local = capture
        try {
          syncer.sync()
        } finally {
          Reference.reachabilityFence(local)
        }
      }
      blockStarted.await()
      caller.cancelAndJoin()
    }
    return checkNotNull(reference)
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

private fun Any.readField(name: String): Any? {
  return javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(this)
}

private fun Any.writeField(name: String, value: Any?) {
  javaClass.getDeclaredField(name).also { it.isAccessible = true }.set(this, value)
}
