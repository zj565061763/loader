package com.sd.demo.loader

import com.sd.lib.loader.FLoader
import com.sd.lib.loader.FMutex
import com.sd.lib.loader.FSyncer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.ref.Reference
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class SyncerTest {

  private open class BaseItem(val id: Int)

  private class SubItem(id: Int, val label: String) : BaseItem(id)

  private class BusinessException(code: Int) : RuntimeException("business error: $code")

  private class BusinessError(code: Int) : Error("business error: $code")

  private class CustomCancellationException(code: Int) : CancellationException("custom cancel: $code")

  private class PayloadException(val payload: Any) : RuntimeException("payload error")

  @Test
  fun `test sync executes block on Main dispatcher by default`() {
    Dispatchers.resetMain()
    val mainThreadRef = AtomicReference<Thread>()
    val mainExecutor = Executors.newSingleThreadExecutor { r ->
      Thread(r, "test-main-thread").also { mainThreadRef.set(it) }
    }
    val secondMainThreadRef = AtomicReference<Thread>()
    val secondMainExecutor = Executors.newSingleThreadExecutor { r ->
      Thread(r, "test-main-thread-2").also { secondMainThreadRef.set(it) }
    }
    val callerThreadRef = AtomicReference<Thread>()
    val callerExecutor = Executors.newSingleThreadExecutor { r ->
      Thread(r, "test-caller-thread").also { callerThreadRef.set(it) }
    }

    val events = ConcurrentLinkedQueue<String>()
    var blockThread: Thread? = null
    val blockEntered = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()
    var shouldSuspend = false
    // 在 Dispatchers.setMain 之前创建实例，验证后续 setMain 与切换 Main 调度器均能生效
    val syncer = FSyncer {
      blockThread = Thread.currentThread()
      events.add("enter-block")
      if (shouldSuspend) {
        blockEntered.complete(Unit)
        gate.await()
      }
      "ok"
    }
    val explicitNullSyncer = FSyncer(dispatcher = null) {
      Thread.currentThread()
    }

    val mainDispatchCount = AtomicInteger(0)
    val immediateDispatchCount = AtomicInteger(0)
    val immediateDispatcher = object : MainCoroutineDispatcher() {
      override val immediate: MainCoroutineDispatcher
        get() {
          return this
        }

      override fun isDispatchNeeded(context: CoroutineContext): Boolean {
        return Thread.currentThread() !== mainThreadRef.get()
      }

      override fun dispatch(context: CoroutineContext, block: Runnable) {
        immediateDispatchCount.incrementAndGet()
        mainExecutor.execute(block)
      }
    }
    val mainDispatcher = object : MainCoroutineDispatcher() {
      override val immediate: MainCoroutineDispatcher
        get() {
          return immediateDispatcher
        }

      override fun dispatch(context: CoroutineContext, block: Runnable) {
        mainDispatchCount.incrementAndGet()
        mainExecutor.execute(block)
      }
    }
    val secondMainDispatcher = object : MainCoroutineDispatcher() {
      override val immediate: MainCoroutineDispatcher
        get() {
          throw AssertionError("Dispatchers.Main.immediate should not be used")
        }

      override fun dispatch(context: CoroutineContext, block: Runnable) {
        secondMainExecutor.execute(block)
      }
    }
    Dispatchers.setMain(mainDispatcher)

    try {
      // 预热主线程，确保线程引用在校验 isDispatchNeeded 前已就绪
      mainExecutor.submit {}.get(5, TimeUnit.SECONDS)
      secondMainExecutor.submit {}.get(5, TimeUnit.SECONDS)

      // 非主线程调用时，通过 Dispatchers.Main 分发到主线程执行，不使用 Main.immediate
      val crossThreadResult = runBlocking(callerExecutor.asCoroutineDispatcher()) {
        syncer.sync()
      }
      assertEquals("ok", crossThreadResult.getOrThrow())
      assertSame(mainThreadRef.get(), blockThread)
      assertFalse(blockThread === callerThreadRef.get())
      assertEquals(1, mainDispatchCount.get())
      assertEquals(0, immediateDispatchCount.get())

      val explicitNullThread = runBlocking(callerExecutor.asCoroutineDispatcher()) {
        explicitNullSyncer.sync().getOrThrow()
      }
      assertSame(mainThreadRef.get(), explicitNullThread)

      // 已在主线程（如 Main.immediate）调用时，仍投递到主线程队列而不内联重入当前调用栈
      events.clear()
      shouldSuspend = true
      runBlocking(immediateDispatcher) {
        val mainDispatchesBefore = mainDispatchCount.get()
        val immediateDispatchesBefore = immediateDispatchCount.get()
        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
          syncer.sync()
        }
        events.add("after-start")
        assertEquals(mainDispatchesBefore + 1, mainDispatchCount.get())
        assertEquals(immediateDispatchesBefore, immediateDispatchCount.get())
        assertEquals(listOf("after-start"), events.toList())

        blockEntered.await()
        assertEquals(listOf("after-start", "enter-block"), events.toList())
        gate.complete(Unit)
        assertEquals("ok", deferred.await().getOrThrow())
      }

      // 切换 Main 调度器后，已创建的默认实例跟随新的 Dispatchers.Main 执行
      shouldSuspend = false
      Dispatchers.setMain(secondMainDispatcher)
      val switchedResult = runBlocking(callerExecutor.asCoroutineDispatcher()) {
        syncer.sync()
      }
      assertEquals("ok", switchedResult.getOrThrow())
      assertSame(secondMainThreadRef.get(), blockThread)
    } finally {
      callerExecutor.shutdownNow()
      secondMainExecutor.shutdownNow()
      mainExecutor.shutdownNow()
      Dispatchers.resetMain()
    }
  }

  @Test
  fun `test sync executes block on custom dispatcher`() {
    val forbiddenMain = object : MainCoroutineDispatcher() {
      override val immediate: MainCoroutineDispatcher
        get() {
          throw AssertionError("Main.immediate should not be used")
        }

      override fun dispatch(context: CoroutineContext, block: Runnable) {
        throw AssertionError("Main dispatcher should not be used")
      }
    }
    Dispatchers.setMain(forbiddenMain)

    val customThreadRef = AtomicReference<Thread>()
    val customExecutor = Executors.newSingleThreadExecutor { r ->
      Thread(r, "test-custom-sync-thread").also { customThreadRef.set(it) }
    }
    val callerThreadRef = AtomicReference<Thread>()
    val callerExecutor = Executors.newSingleThreadExecutor { r ->
      Thread(r, "test-caller-thread").also { callerThreadRef.set(it) }
    }

    try {
      var blockThread: Thread? = null
      val syncer = FSyncer(customExecutor.asCoroutineDispatcher()) {
        blockThread = Thread.currentThread()
        "custom-ok"
      }

      val result = runBlocking(callerExecutor.asCoroutineDispatcher()) {
        syncer.sync()
      }

      assertEquals("custom-ok", result.getOrThrow())
      val executedThread = checkNotNull(blockThread)
      assertSame(customThreadRef.get(), executedThread)
      assertFalse(executedThread === callerThreadRef.get())
    } finally {
      callerExecutor.shutdownNow()
      customExecutor.shutdownNow()
      Dispatchers.resetMain()
    }
  }

  @Test(timeout = 10_000)
  fun `test missing Main dispatcher failure is not reported twice to uncaught exception handler`() {
    Dispatchers.resetMain()
    val uncaught = ConcurrentLinkedQueue<Throwable>()
    val resultRef = AtomicReference<Result<String>?>()

    val missingMainSyncer = FSyncer { "ok" }
    val thread = Thread(
      {
        val result = runBlocking(Dispatchers.Unconfined) {
          missingMainSyncer.sync()
        }
        resultRef.set(result)
      },
      "missing-main-test-thread",
    ).also {
      it.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e ->
        uncaught.add(e)
      }
    }

    thread.start()
    thread.join(5_000)
    assertFalse(thread.isAlive)

    // 缺少 Main 调度器时包装为 Result.failure 返回，且不上报给线程的未捕获异常处理器
    assertTrue(resultRef.get()?.exceptionOrNull() is IllegalStateException)
    assertTrue("unexpected uncaught exceptions: $uncaught", uncaught.isEmpty())

    // 调度器启动新协程抛异常（含已有等待方时 restart = true）后，所有等待方均收到 Result.failure、waiters 归零，恢复后可正常同步
    val failNextStart = AtomicBoolean(true)
    val gate = CompletableDeferred<Unit>()
    val entered = CompletableDeferred<Unit>()
    val runningBlockJob = AtomicReference<Job?>()
    var shouldSuspend = false
    val flakyDispatcher = object : MainCoroutineDispatcher() {
      override val immediate: MainCoroutineDispatcher
        get() {
          return this
        }

      override fun dispatch(context: CoroutineContext, block: Runnable) {
        // 已进入 block 的旧协程取消恢复正常放行以释放互斥锁，新启动的协程模拟分发异常
        if (context[Job] !== runningBlockJob.get() && failNextStart.compareAndSet(true, false)) {
          throw IllegalStateException("dispatcher unavailable")
        }
        Dispatchers.Default.dispatch(context, block)
      }
    }
    val recoverableSyncer = FSyncer(flakyDispatcher) {
      runningBlockJob.set(currentCoroutineContext()[Job])
      if (shouldSuspend) {
        entered.complete(Unit)
        gate.await()
      }
      "recovered"
    }
    val flakyResultRef = AtomicReference<Result<String>?>()
    val thread2 = Thread(
      {
        flakyResultRef.set(
          runBlocking(Dispatchers.Unconfined) {
            recoverableSyncer.sync()
          }
        )
      },
      "flaky-dispatcher-test-thread",
    ).also {
      it.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e ->
        uncaught.add(e)
      }
    }
    thread2.start()
    thread2.join(5_000)
    assertFalse(thread2.isAlive)
    assertEquals("dispatcher unavailable", flakyResultRef.get()?.exceptionOrNull()?.message)
    assertTrue("unexpected uncaught exceptions: $uncaught", uncaught.isEmpty())

    // 已有等待方挂起时 restart = true 遇到新协程启动失败：两个等待方均返回 Result.failure 且 waiters 递减归零
    shouldSuspend = true
    runBlocking(Dispatchers.Default) {
      val waiter1 = async { recoverableSyncer.sync() }
      entered.await()
      val activeTask = checkNotNull(recoverableSyncer.readField("_task"))
      assertEquals(1, activeTask.readField("waiters"))

      failNextStart.set(true)
      val waiter2Result = recoverableSyncer.sync(restart = true)
      val waiter1Result = waiter1.await()

      assertEquals("dispatcher unavailable", waiter1Result.exceptionOrNull()?.message)
      assertEquals("dispatcher unavailable", waiter2Result.exceptionOrNull()?.message)
      assertEquals(0, activeTask.readField("waiters"))
      assertNull(recoverableSyncer.readField("_task"))
    }
    assertTrue("unexpected uncaught exceptions: $uncaught", uncaught.isEmpty())

    shouldSuspend = false
    assertEquals("recovered", runBlocking { recoverableSyncer.sync().getOrThrow() })
  }

  @Test
  fun `test immediate dispatcher inline start handles sharing restart and cancel`() {
    runTest {
      val immediate = UnconfinedTestDispatcher(testScheduler)
      val events = mutableListOf<String>()
      val gates = mutableMapOf<Int, CompletableDeferred<String>>()
      var attempt = 0

      val syncer = FSyncer(immediate) {
        val id = ++attempt
        events.add("enter-$id")
        try {
          gates.getOrPut(id) { CompletableDeferred() }.await()
        } finally {
          events.add("exit-$id")
        }
      }

      // 首个调用方立即内联进入 block，第二个调用方复用同一轮任务
      val w1 = async(immediate) { syncer.sync() }

      val w2 = async(immediate) { syncer.sync() }

      assertEquals(listOf("enter-1"), events)
      assertFalse(w1.isCompleted)
      assertFalse(w2.isCompleted)

      // restart = true 取消第 1 轮并内联进入第 2 轮，已有等待方继续等待第 2 轮结果
      val w3 = async(immediate) { syncer.sync(restart = true) }
      assertEquals(listOf("enter-1", "exit-1", "enter-2"), events)

      gates.getValue(2).complete("res-2")
      assertEquals("res-2", w1.await().getOrThrow())
      assertEquals("res-2", w2.await().getOrThrow())
      assertEquals("res-2", w3.await().getOrThrow())

      // 运行中主动 cancel() 时等待方收到 ManualCancellationException，后续 sync 正常恢复
      val w4 = async(immediate) { runCatching { syncer.sync() } }
      assertEquals(listOf("enter-1", "exit-1", "enter-2", "exit-2", "enter-3"), events)
      syncer.cancel()
      assertTrue(w4.await().exceptionOrNull() is FSyncer.ManualCancellationException)

      gates[4] = CompletableDeferred("res-4")
      assertEquals("res-4", syncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test FSyncer covariance`() {
    runBlocking {
      val attempt = AtomicInteger(0)
      val subSyncer: FSyncer<SubItem> = FSyncer(Dispatchers.Default) {
        val id = attempt.incrementAndGet()
        SubItem(id, "item-$id")
      }
      val baseSyncer: FSyncer<BaseItem> = subSyncer
      val anySyncer: FSyncer<Any> = baseSyncer
      val syncers: List<FSyncer<BaseItem>> = listOf(subSyncer)

      val first: BaseItem = baseSyncer.sync().getOrThrow()
      assertEquals(1, first.id)
      assertTrue(first is SubItem)

      val second: BaseItem = syncers.single().sync(restart = true).getOrThrow()
      assertEquals(2, second.id)
      assertEquals("item-3", (anySyncer.sync().getOrThrow() as SubItem).label)

      val started = CompletableDeferred<Unit>()
      val cancelableSub: FSyncer<SubItem> = FSyncer(Dispatchers.Default) {
        started.complete(Unit)
        awaitCancellation()
      }
      val cancelableBase: FSyncer<BaseItem> = cancelableSub
      val waiting = async { runCatching { cancelableBase.sync() } }
      started.await()
      cancelableBase.cancel()
      assertTrue(waiting.await().exceptionOrNull() is FSyncer.ManualCancellationException)
    }
  }

  @Test
  fun `test multiple coroutines share single block execution`() {
    runTest {
      var invokeCount = 0
      val syncer = testSyncer {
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
    runTest {
      val exception = BusinessException(100)
      val syncer = testSyncer<Int> {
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
      val errorSyncer = testSyncer<Int> { throw err }
      assertSame(err, errorSyncer.sync().exceptionOrNull())
    }
  }

  @Test
  fun `test CancellationException thrown by block is rethrown to callers`() {
    runTest {
      val otherLoader = FLoader()
      val busyHolder = launch {
        otherLoader.load { awaitCancellation() }
      }
      runCurrent()

      val syncer = testSyncer {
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
      val customCancelSyncer = testSyncer {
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
      val selfCancelSyncer = testSyncer {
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
    runTest {
      val trace = mutableListOf<String>()
      val okSyncer = testSyncer {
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
      val failSyncer = testSyncer {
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
      val errorSyncer = testSyncer {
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
      val childCancelSyncer = testSyncer {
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
    runTest {
      val events = mutableListOf<String>()
      val cleanupGate1 = CompletableDeferred<Unit>()
      val cleanupGate2 = CompletableDeferred<Unit>()
      val cleanupGate3 = CompletableDeferred<Unit>()
      var attempt = 0
      val syncer = testSyncer {
        val id = ++attempt
        events.add("block-return-$id")
        if (id <= 3) {
          val gate = when (id) {
            1 -> cleanupGate1
            2 -> cleanupGate2
            else -> cleanupGate3
          }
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
      runCurrent()
      assertFalse(nextAfterReplace.isCompleted)
      assertEquals(listOf("block-return-1", "child-cleanup-1", "block-return-2", "child-cleanup-2", "block-return-3"), events)

      // 已有等待方时传入 restart = true 取消子协程，等子协程清理结束后向新旧等待方返回新结果
      val restartCaller = async { syncer.sync(restart = true) }
      runCurrent()
      assertFalse(nextAfterReplace.isCompleted)
      assertFalse(restartCaller.isCompleted)

      cleanupGate3.complete(Unit)
      advanceUntilIdle()
      assertEquals(4, nextAfterReplace.await().getOrThrow())
      assertEquals(4, restartCaller.await().getOrThrow())
      assertEquals(
        listOf(
          "block-return-1",
          "child-cleanup-1",
          "block-return-2",
          "child-cleanup-2",
          "block-return-3",
          "child-cleanup-3",
          "block-return-4",
        ),
        events,
      )
    }
  }

  @Test
  fun `test child failure cancels sibling and waits for cleanup`() {
    runTest {
      val cause = BusinessException(1)
      val failChild = CompletableDeferred<Unit>()
      val cleanupStarted = CompletableDeferred<Unit>()
      val releaseCleanup = CompletableDeferred<Unit>()
      val events = mutableListOf<String>()
      var shouldFail = true
      val syncer = testSyncer {
        if (shouldFail) {
          val scope = CoroutineScope(currentCoroutineContext())
          scope.launch {
            try {
              awaitCancellation()
            } finally {
              withContext(NonCancellable) {
                cleanupStarted.complete(Unit)
                releaseCleanup.await()
                events.add("sibling-cleaned")
              }
            }
          }

          scope.launch {
            failChild.await()
            throw cause
          }
        }
        "ok"
      }

      try {
        val d1 = async { syncer.sync() }

        val d2 = async { syncer.sync() }

        runCurrent()
        failChild.complete(Unit)
        runCurrent()
        assertTrue(cleanupStarted.isCompleted)
        assertFalse(d1.isCompleted)
        assertFalse(d2.isCompleted)
        assertEquals(emptyList<String>(), events)

        releaseCleanup.complete(Unit)
        advanceUntilIdle()
        assertSame(cause, d1.await().exceptionOrNull())
        assertSame(cause, d2.await().exceptionOrNull())
        assertEquals(listOf("sibling-cleaned"), events)

        shouldFail = false
        assertEquals("ok", syncer.sync().getOrThrow())
      } finally {
        failChild.complete(Unit)
        releaseCleanup.complete(Unit)
      }
    }
  }

  @Test
  fun `test block failure or cancellation cancels child and waits for cleanup`() {
    runTest {
      // block 抛出普通异常时取消子协程并等待子协程清理完再向等待方返回 Result.failure
      val failCause = BusinessException(2)
      val childStarted1 = CompletableDeferred<Unit>()
      val failBlock = CompletableDeferred<Unit>()
      val cleanupStarted1 = CompletableDeferred<Unit>()
      val releaseCleanup1 = CompletableDeferred<Unit>()
      val events1 = mutableListOf<String>()
      var shouldFail = true
      val failSyncer = testSyncer {
        if (shouldFail) {
          CoroutineScope(currentCoroutineContext()).launch {
            try {
              childStarted1.complete(Unit)
              awaitCancellation()
            } finally {
              withContext(NonCancellable) {
                cleanupStarted1.complete(Unit)
                releaseCleanup1.await()
                events1.add("child-cleaned")
              }
            }
          }
          childStarted1.await()
          failBlock.await()
          throw failCause
        }
        "recovered-1"
      }

      try {
        val f1 = async { failSyncer.sync() }

        val f2 = async { failSyncer.sync() }

        runCurrent()
        assertTrue(childStarted1.isCompleted)
        failBlock.complete(Unit)
        runCurrent()
        assertTrue(cleanupStarted1.isCompleted)
        assertFalse(f1.isCompleted)
        assertFalse(f2.isCompleted)
        assertEquals(emptyList<String>(), events1)

        releaseCleanup1.complete(Unit)
        advanceUntilIdle()
        assertSame(failCause, f1.await().exceptionOrNull())
        assertSame(failCause, f2.await().exceptionOrNull())
        assertEquals(listOf("child-cleaned"), events1)

        shouldFail = false
        assertEquals("recovered-1", failSyncer.sync().getOrThrow())
      } finally {
        failBlock.complete(Unit)
        releaseCleanup1.complete(Unit)
      }

      // block 抛出取消异常时将同一取消原因传给子协程，等子协程清理完再原样抛给等待方
      val cancelCause = CustomCancellationException(4)
      val childStarted2 = CompletableDeferred<Unit>()
      val cleanupStarted2 = CompletableDeferred<Unit>()
      val releaseCleanup2 = CompletableDeferred<Unit>()
      val events2 = mutableListOf<String>()
      var childCause: Throwable? = null
      var shouldCancel = true
      val cancelSyncer = testSyncer {
        if (shouldCancel) {
          CoroutineScope(currentCoroutineContext()).launch {
            try {
              childStarted2.complete(Unit)
              awaitCancellation()
            } catch (e: CancellationException) {
              childCause = e
              throw e
            } finally {
              withContext(NonCancellable) {
                cleanupStarted2.complete(Unit)
                releaseCleanup2.await()
                events2.add("child-cleaned")
              }
            }
          }
          childStarted2.await()
          throw cancelCause
        }
        "recovered-2"
      }

      try {
        val c1 = async { runCatching { cancelSyncer.sync() } }

        val c2 = async { runCatching { cancelSyncer.sync() } }

        runCurrent()
        assertTrue(cleanupStarted2.isCompleted)
        assertSame(cancelCause, childCause)
        assertFalse(c1.isCompleted)
        assertFalse(c2.isCompleted)
        assertEquals(emptyList<String>(), events2)

        releaseCleanup2.complete(Unit)
        advanceUntilIdle()
        assertSame(cancelCause, c1.await().exceptionOrNull())
        assertSame(cancelCause, c2.await().exceptionOrNull())
        assertEquals(listOf("child-cleaned"), events2)

        shouldCancel = false
        assertEquals("recovered-2", cancelSyncer.sync().getOrThrow())
      } finally {
        releaseCleanup2.complete(Unit)
      }
    }
  }

  @Test
  fun `test nested sync inside child coroutine fails with Nested invoke and releases lock`() {
    runTest {
      val events = mutableListOf<String>()
      var mode = 0
      lateinit var syncer: FSyncer<String>
      syncer = testSyncer {
        when (++mode) {
          1, 2 -> {
            val useRestart = mode == 2
            val scope = CoroutineScope(currentCoroutineContext())
            scope.launch {
              try {
                awaitCancellation()
              } finally {
                withContext(NonCancellable) {
                  delay(50.milliseconds)
                  events.add("sibling-cleaned-$mode")
                }
              }
            }

            scope.launch {
              delay(10.milliseconds)
              syncer.sync(restart = useRestart).getOrThrow()
            }
            "ignored"
          }
          else -> "ok-$mode"
        }
      }

      val d1 = async { syncer.sync() }

      val d2 = async { syncer.sync() }

      advanceUntilIdle()
      val err1 = d1.await().exceptionOrNull()
      assertTrue(err1 is IllegalStateException)
      assertEquals("Nested invoke", err1?.message)
      assertSame(err1, d2.await().exceptionOrNull())
      assertEquals(listOf("sibling-cleaned-1"), events)

      val err2 = syncer.sync().exceptionOrNull()
      assertTrue(err2 is IllegalStateException)
      assertEquals("Nested invoke", err2?.message)
      assertEquals(listOf("sibling-cleaned-1", "sibling-cleaned-2"), events)

      assertEquals("ok-3", syncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test block continues running when all callers cancel`() {
    runTest {
      var blockFinished = false
      val syncer = testSyncer {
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
  fun `test sync immediately after cancelling last waiter without join reuses running task unless restart is true`() {
    runTest {
      var param = "old"
      var invokeCount = 0
      val syncer = testSyncer {
        val id = ++invokeCount
        val captured = param
        delay(500.milliseconds)
        "$captured-$id"
      }

      // 取消最后一个等待方但尚未等待其退出 sync 时，普通 sync() 仍复用当前任务，传 restart = true 则立即重新执行
      val caller1 = launch { syncer.sync() }
      runCurrent()
      assertEquals(1, invokeCount)

      param = "new"
      caller1.cancel()
      assertEquals("old-1", syncer.sync().getOrThrow())
      assertEquals(1, invokeCount)

      param = "v1"
      val caller2 = launch { syncer.sync() }
      runCurrent()
      assertEquals(2, invokeCount)

      param = "v2"
      caller2.cancel()
      assertEquals("v2-3", syncer.sync(restart = true).getOrThrow())
      assertEquals(3, invokeCount)
    }
  }

  @Test
  fun `test partial caller cancellation including initiator keeps task shared`() {
    runTest {
      var invokeCount = 0
      var jobCancelled = false
      val syncer = testSyncer {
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
    runTest {
      // block 正常返回，但调用方在恢复执行前已被取消，应抛出调用方的取消原因而非返回成功结果
      val callerScheduler1 = TestCoroutineScheduler()
      val callerDispatcher1 = StandardTestDispatcher(callerScheduler1)
      val okSyncer = testSyncer {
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
      val cancelSyncer = testSyncer<String> {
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
    runTest {
      var runCount = 0
      var jobCancelled = false
      val syncer = testSyncer {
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

  @Test(timeout = 10_000)
  fun `test sync inside NonCancellable ignores caller cancellation and awaits completion`() {
    runTest {
      var attempt = 0
      val syncer = testSyncer {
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

      // 外层调用方已取消时，NonCancellable 内的 sync 仍会被主动 cancel() 取消并抛出 ManualCancellationException
      var shouldHang = true
      val cancelSyncer = testSyncer {
        if (shouldHang) awaitCancellation()
        3
      }
      var cancelledInNonCancellable: Throwable? = null
      val manualCancelCaller = launch {
        currentCoroutineContext().cancel(CustomCancellationException(3))
        cancelledInNonCancellable = withContext(NonCancellable) {
          runCatching { cancelSyncer.sync() }.exceptionOrNull()
        }
      }
      runCurrent()
      assertFalse(manualCancelCaller.isCompleted)

      cancelSyncer.cancel()
      advanceUntilIdle()
      manualCancelCaller.join()
      assertTrue(cancelledInNonCancellable is FSyncer.ManualCancellationException)

      shouldHang = false
      assertEquals(3, cancelSyncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test first sync cancels orphan job waits cleanup and runs new block`() {
    runTest {
      val events = mutableListOf<String>()
      var attempt = 0
      val syncer = testSyncer {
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
    runTest {
      val events = mutableListOf<String>()
      val cleanupGate = CompletableDeferred<Unit>()
      var runId = 0
      val syncer = testSyncer {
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
    runTest {
      val innerSyncer = testSyncer { "inner" }
      lateinit var outerSyncer: FSyncer<String>
      outerSyncer = testSyncer {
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
      recoverSyncer = testSyncer {
        val nested = runCatching { recoverSyncer!!.sync() }.exceptionOrNull()
        assertTrue(nested is IllegalStateException)
        "recovered"
      }
      assertEquals("recovered", recoverSyncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test nested sync across dispatcher NonCancellable FLoader and FMutex fails with Nested invoke`() {
    runTest {
      val otherLoader = FLoader()
      val otherMutex = FMutex()
      var mode = 0
      lateinit var syncer: FSyncer<String>
      syncer = testSyncer {
        when (++mode) {
          1 -> withContext(Dispatchers.Default) {
            syncer.sync().getOrThrow()
          }
          2 -> withContext(NonCancellable) {
            syncer.sync(restart = true).getOrThrow()
          }
          3 -> otherLoader.load {
            syncer.sync().getOrThrow()
          }.getOrThrow()
          4 -> otherMutex.withLock {
            syncer.sync(restart = true).getOrThrow()
          }
          else -> "ok-$mode"
        }
      }

      repeat(4) { index ->
        val err = syncer.sync().exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertFalse(err is CancellationException)
        assertEquals("Nested invoke", err?.message)
        assertEquals(index + 1, mode)
      }

      assertEquals("ok-5", syncer.sync().getOrThrow())
      assertEquals(1, otherLoader.tryLoad { 1 }.getOrThrow())
      assertEquals(2, otherMutex.withLock { 2 })
    }
  }

  @Test(timeout = 10_000)
  fun `test nested sync via other FSyncer or new root scope bypasses nested check`() {
    runTest {
      // 经由其他 FSyncer 间接调用同一实例时不继承上下文，嵌套检测失效，最内层超时解开等待链
      var recursiveViaSyncer = true
      lateinit var syncerA: FSyncer<String>
      val syncerB = testSyncer {
        if (recursiveViaSyncer) {
          withTimeout(100.milliseconds) {
            syncerA.sync().getOrThrow()
          }
        } else {
          "b-ok"
        }
      }
      syncerA = testSyncer {
        if (recursiveViaSyncer) {
          syncerB.sync().getOrThrow()
        } else {
          "a-ok"
        }
      }

      val viaSyncerCause = runCatching { syncerA.sync() }.exceptionOrNull()
      assertTrue(viaSyncerCause is TimeoutCancellationException)

      recursiveViaSyncer = false
      assertEquals("a-ok", syncerA.sync().getOrThrow())
      assertEquals("b-ok", syncerB.sync().getOrThrow())

      // 通过新的根协程作用域调用同一实例时同样不继承上下文，最内层超时解开等待链
      val rootScope = CoroutineScope(StandardTestDispatcher(testScheduler))
      try {
        var recursiveViaRoot = true
        lateinit var rootSyncer: FSyncer<String>
        rootSyncer = testSyncer {
          if (recursiveViaRoot) {
            rootScope.async {
              withTimeout(100.milliseconds) {
                rootSyncer.sync().getOrThrow()
              }
            }.await()
          } else {
            "root-ok"
          }
        }

        val viaRootCause = runCatching { rootSyncer.sync() }.exceptionOrNull()
        assertTrue(viaRootCause is TimeoutCancellationException)

        recursiveViaRoot = false
        assertEquals("root-ok", rootSyncer.sync().getOrThrow())
      } finally {
        rootScope.cancel()
      }
    }
  }

  @Test
  fun `test orphan job failure or cleanup failure does not block subsequent sync`() {
    runTest {
      // 所有等待方取消后，孤儿任务在后台抛出普通异常或 Error，不影响后续同步
      var mode = 0
      val syncer = testSyncer {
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
      val cleanupFailSyncer = testSyncer {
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
    runTest {
      val release = CompletableDeferred<Unit>()
      val detachedJob = Job()
      var nestedError: Throwable? = null
      lateinit var syncer: FSyncer<Int>
      syncer = testSyncer {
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
    runBlocking {
      val count = AtomicInteger(0)
      val syncer = FSyncer(Dispatchers.Default) {
        count.incrementAndGet()
      }

      var secondResult = 0
      val job = launch(Dispatchers.Unconfined) {
        val first = syncer.sync().getOrThrow()
        assertEquals(1, first)
        secondResult = syncer.sync().getOrThrow()
      }
      job.join()

      assertEquals(2, secondResult)
      assertEquals(2, count.get())
    }
  }

  @Test(timeout = 10_000)
  fun `test unconfined caller reentrant sync in cancellation finally starts next round`() {
    runBlocking {
      val started = CompletableDeferred<Unit>()
      val count = AtomicInteger(0)
      val syncer = FSyncer(Dispatchers.Default) {
        val id = count.incrementAndGet()
        if (id == 1) {
          started.complete(Unit)
          awaitCancellation()
        } else {
          id
        }
      }

      var secondResult = 0
      val job = launch(Dispatchers.Unconfined) {
        try {
          syncer.sync()
        } finally {
          withContext(NonCancellable) {
            secondResult = syncer.sync().getOrThrow()
          }
        }
      }
      started.await()
      job.cancelAndJoin()

      assertEquals(2, secondResult)
      assertEquals(2, count.get())
    }
  }

  @Test
  fun `test synchronous block execution with unconfined caller handles exceptions nested invoke and self cancel`() {
    runBlocking {
      // 同步回调抛出普通异常与 Error 时正常包装，且后续调用不受影响
      val businessErr = BusinessException(1)
      val fatalErr = BusinessError(2)
      val mode = AtomicInteger(0)
      val errorSyncer = FSyncer(Dispatchers.Default) {
        when (val current = mode.incrementAndGet()) {
          1 -> throw businessErr
          2 -> throw fatalErr
          else -> "ok-$current"
        }
      }
      withContext(Dispatchers.Unconfined) {
        assertSame(businessErr, errorSyncer.sync().exceptionOrNull())
        assertSame(fatalErr, errorSyncer.sync().exceptionOrNull())
        assertEquals("ok-3", errorSyncer.sync().getOrThrow())
      }

      // 同步回调抛出取消异常时原样抛出，后续调用正常
      val cancelCause = CustomCancellationException(3)
      val throwCancel = AtomicBoolean(true)
      val cancelSyncer = FSyncer(Dispatchers.Default) {
        if (throwCancel.get()) throw cancelCause
        "recovered"
      }
      withContext(Dispatchers.Unconfined) {
        assertSame(cancelCause, runCatching { cancelSyncer.sync() }.exceptionOrNull())
        throwCancel.set(false)
        assertEquals("recovered", cancelSyncer.sync().getOrThrow())
      }

      // 同步回调内嵌套调用同一实例时抛出 Nested invoke 并释放锁
      val shouldNest = AtomicBoolean(true)
      lateinit var nestedSyncer: FSyncer<String>
      nestedSyncer = FSyncer(Dispatchers.Default) {
        if (shouldNest.get()) {
          nestedSyncer.sync().getOrThrow()
        } else {
          "after-nested"
        }
      }
      withContext(Dispatchers.Unconfined) {
        val nestedEx = nestedSyncer.sync().exceptionOrNull()
        assertTrue(nestedEx is IllegalStateException)
        assertEquals("Nested invoke", nestedEx?.message)
        shouldNest.set(false)
        assertEquals("after-nested", nestedSyncer.sync().getOrThrow())
      }

      // 同步回调内自调用 cancel() 时抛出 ManualCancellationException，后续调用正常
      val shouldSelfCancel = AtomicBoolean(true)
      lateinit var selfCancelSyncer: FSyncer<String>
      selfCancelSyncer = FSyncer(Dispatchers.Default) {
        if (shouldSelfCancel.get()) {
          selfCancelSyncer.cancel()
        }
        "after-cancel"
      }
      withContext(Dispatchers.Unconfined) {
        assertTrue(runCatching { selfCancelSyncer.sync() }.exceptionOrNull() is FSyncer.ManualCancellationException)
        shouldSelfCancel.set(false)
        assertEquals("after-cancel", selfCancelSyncer.sync().getOrThrow())
      }
    }
  }

  @Test
  fun `test cancel when idle is no-op and subsequent sync succeeds`() {
    runTest {
      var count = 0
      val syncer = testSyncer { ++count }

      syncer.cancel()
      assertEquals(1, syncer.sync().getOrThrow())

      syncer.cancel()
      assertEquals(2, syncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test cancel cancels running sync and throws ManualCancellationException to all callers after cleanup`() {
    runTest {
      val events = mutableListOf<String>()
      var blockCause: Throwable? = null
      var attempt = 0
      val syncer = testSyncer {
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
    runTest {
      val events = mutableListOf<String>()
      var attempt = 0
      val syncer = testSyncer {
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
    runTest {
      val events = mutableListOf<String>()
      var blockCause: Throwable? = null
      var attempt = 0
      val syncer = testSyncer {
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
    runTest {
      val events = mutableListOf<String>()
      val cleanupGate = CompletableDeferred<Unit>()
      var attempt = 0
      val syncer = testSyncer {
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
    runTest {
      val cleanupGate = CompletableDeferred<Unit>()
      val syncer = testSyncer {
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
    runTest {
      var invokeCount = 0
      var shouldRun = false
      val syncer = testSyncer {
        invokeCount++
        if (shouldRun) invokeCount else error("should not run")
      }

      // 调用方在 Unconfined 上同步完成登记，任务尚未被调度执行时立即 cancel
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
    runTest {
      var invokeCount = 0
      val syncer = testSyncer {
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

  @Test(timeout = 10_000)
  fun `test swallowed or replaced cancellation in block after manual cancel still throws ManualCancellationException`() {
    runTest {
      var receivedInSwallow: Throwable? = null
      val swallowSyncer = testSyncer {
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
      val replaceSyncer = testSyncer<String> {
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
      val timeoutCleanupSyncer = testSyncer<String> {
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

      // 回调把取消异常包装为普通异常抛出时，抛出的仍是 ManualCancellationException 而非 Result.failure
      val wrapErrorSyncer = testSyncer<String> {
        try {
          awaitCancellation()
        } catch (_: Exception) {
          throw BusinessException(88)
        }
      }

      val d4 = async { runCatching { wrapErrorSyncer.sync() } }
      runCurrent()
      wrapErrorSyncer.cancel()
      advanceUntilIdle()

      assertTrue(d4.await().exceptionOrNull() is FSyncer.ManualCancellationException)
    }
  }

  @Test
  fun `test nested FSyncer propagates ManualCancellationException in both directions`() {
    runTest {
      // 外层被 cancel 时，外层回调中挂起的 innerSyncer1.sync() 收到外层的 ManualCancellationException，内层回调仍独立运行至结束
      val innerStarted = CompletableDeferred<Unit>()
      val innerGate = CompletableDeferred<Unit>()
      var innerFinished = false
      val innerSyncer1 = testSyncer {
        innerStarted.complete(Unit)
        innerGate.await()
        innerFinished = true
        "inner"
      }
      var caughtInOuterBlock: Throwable? = null
      val outerSyncer1 = testSyncer {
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
      assertFalse(innerFinished)

      innerGate.complete(Unit)
      advanceUntilIdle()
      assertTrue(innerFinished)

      // 内层被 cancel 时，ManualCancellationException 经外层原样向外抛出
      val innerSyncer2 = testSyncer<String> {
        awaitCancellation()
      }
      val outerSyncer2 = testSyncer {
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
    runTest {
      // 在同步回调内调用 cancel 不会触发 Nested invoke，而是取消当前同步任务
      lateinit var selfCancelSyncer: FSyncer<String>
      selfCancelSyncer = testSyncer {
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
      syncer = testSyncer {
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
    runBlocking {
      val started = CompletableDeferred<Unit>()
      val count = AtomicInteger(0)
      val syncer = FSyncer(Dispatchers.Default) {
        val id = count.incrementAndGet()
        if (id == 1) {
          started.complete(Unit)
          awaitCancellation()
        } else {
          id
        }
      }

      var caughtManual = false
      var secondResult = 0
      val job = launch(Dispatchers.Unconfined) {
        try {
          syncer.sync()
        } catch (_: FSyncer.ManualCancellationException) {
          caughtManual = true
          secondResult = syncer.sync().getOrThrow()
        }
      }

      started.await()
      syncer.cancel()
      job.join()

      assertTrue(caughtManual)
      assertEquals(2, secondResult)
      assertEquals(2, count.get())
    }
  }

  @Test(timeout = 10_000)
  fun `test multithreaded concurrent sync and cancellation stress`() {
    val workerExecutor = Executors.newFixedThreadPool(4)

    try {
      val inBlock = AtomicBoolean(false)
      val overlapDetected = AtomicBoolean(false)
      val counter = AtomicInteger(0)
      val syncer = FSyncer(Dispatchers.Default) {
        if (!inBlock.compareAndSet(false, true)) {
          overlapDetected.set(true)
        }
        try {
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
          // 交替覆盖调用方整波取消、主动 cancel()、restart = true 重启与多线程共享完成
          val cancelAllCallers = (round % 4) == 0
          val manualCancelRound = (round % 3) == 0
          val jobs = (0 until 6).map { idx ->
            val shouldCancelCaller = cancelAllCallers || (((round + idx) % 3) == 0)
            val useRestart = ((round + idx) % 4) == 1
            async {
              if (manualCancelRound && (idx == 0)) {
                if ((round % 2) == 0) {
                  yield()
                }
                if ((round % 4) == 0) {
                  syncer.cancel()
                } else {
                  syncer.cancelAndJoin()
                }
                -1
              } else if (shouldCancelCaller) {
                val child = launch { syncer.sync(restart = useRestart) }
                if ((idx % 2) == 0) {
                  yield()
                }
                child.cancelAndJoin()
                -1
              } else {
                try {
                  syncer.sync(restart = useRestart).getOrThrow()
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
    }
  }

  @Test(timeout = 30_000)
  fun `test concurrent calls with syncs awaiting cancellation on multiple threads`() {
    runBlocking(Dispatchers.Default) {
      // 多数回调挂起在 awaitCancellation，登记或链式取消出错时旧任务不会退出，收尾调用将超时失败
      repeat(1000) { round ->
        val start = CompletableDeferred<Unit>()
        val finishing = AtomicBoolean(false)
        val running = AtomicInteger()
        val enteredGen = AtomicInteger()
        val exitedGen = AtomicInteger()
        val overlapped = AtomicBoolean()
        val prematureJoin = AtomicBoolean()
        val causes = ConcurrentLinkedQueue<CancellationException>()

        val syncer = FSyncer(Dispatchers.Default) {
          val gen = enteredGen.incrementAndGet()
          if (running.incrementAndGet() != 1) {
            overlapped.set(true)
          }
          try {
            if (finishing.get()) {
              "ok"
            } else {
              when (Random.nextInt(4)) {
                0 -> "done"
                1 -> {
                  yield()
                  "done"
                }
                else -> awaitCancellation()
              }
            }
          } finally {
            if (Random.nextInt(3) == 0) {
              withContext(NonCancellable) {
                yield()
              }
            }
            running.decrementAndGet()
            exitedGen.set(gen)
          }
        }

        val roundScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val roundJob = roundScope.async {
          coroutineScope {
            val callerJobs = List(8) { index ->
              // Unconfined 调用方在取消或完成时内联递减 waiters，覆盖跨线程锁竞争
              val dispatcher = if ((index % 2) == 0) Dispatchers.Default else Dispatchers.Unconfined
              launch(dispatcher) {
                start.await()
                repeat(3) {
                  try {
                    when (Random.nextInt(8)) {
                      0, 1 -> syncer.sync()
                      2, 3 -> syncer.sync(restart = true)
                      4 -> withContext(NonCancellable) { syncer.sync() }
                      5 -> {
                        val genBefore = enteredGen.get()
                        syncer.cancelAndJoin()
                        if (exitedGen.get() < genBefore) {
                          prematureJoin.set(true)
                        }
                      }
                      6 -> {
                        val genBefore = enteredGen.get()
                        withContext(NonCancellable) { syncer.cancelAndJoin() }
                        if (exitedGen.get() < genBefore) {
                          prematureJoin.set(true)
                        }
                      }
                      else -> syncer.cancel()
                    }
                  } catch (e: CancellationException) {
                    causes.add(e)
                  }
                }
              }
            }

            launch {
              start.await()
              repeat(2) {
                yield()
                callerJobs[Random.nextInt(callerJobs.size)].cancel(CustomCancellationException(round))
              }
            }

            launch {
              start.await()
              repeat(4) { yield() }
              while (callerJobs.any { !it.isCompleted }) {
                if ((round % 2) == 0) {
                  syncer.cancel()
                } else {
                  syncer.cancelAndJoin()
                }
                yield()
              }
            }

            start.complete(Unit)
          }

          // 所有调用方已退出，waiters 必须归零，普通 sync 应取消残留孤儿任务并返回新结果
          finishing.set(true)
          assertEquals("ok", syncer.sync().getOrThrow())
          syncer.cancelAndJoin()
          true
        }

        val finished = try {
          withTimeoutOrNull(5.seconds) { roundJob.await() }
        } finally {
          roundScope.cancel()
        }

        assertEquals(true, finished)
        assertFalse(overlapped.get())
        assertFalse(prematureJoin.get())
        assertEquals(0, running.get())
        causes.forEach { cause ->
          val expected = cause is FSyncer.ManualCancellationException || cause is CustomCancellationException
          assertTrue("unexpected cause: $cause", expected)
        }
      }
    }
  }

  @Test
  fun `test sync with restart true cancels running job and keeps existing waiters waiting for new result`() {
    runTest {
      val events = mutableListOf<String>()
      var cancelledCause1: Throwable? = null
      var attempt = 0
      val syncer = testSyncer {
        val id = ++attempt
        events.add("start-$id")
        try {
          delay(1.seconds)
          events.add("finish-$id")
          Any()
        } catch (e: CancellationException) {
          cancelledCause1 = e
          withContext(NonCancellable) {
            delay(500.milliseconds)
            events.add("cleanup-$id")
          }
          throw e
        }
      }

      val w1 = async { syncer.sync() }

      val w2 = async { syncer.sync() }

      runCurrent()
      assertEquals(listOf("start-1"), events)

      // 传入 restart = true 取消当前任务并重新执行，已在等待的 w1、w2 不取消且无感知继续等待
      val w3 = async { syncer.sync(restart = true) }

      // 重启期间新进入的普通 sync() 一同等待重启后的结果
      val w4 = async { syncer.sync() }

      runCurrent()
      assertFalse(w1.isCompleted)
      assertFalse(w2.isCompleted)
      assertFalse(w3.isCompleted)
      assertFalse(w4.isCompleted)
      assertTrue(cancelledCause1 is CancellationException)
      assertFalse(cancelledCause1 is FSyncer.ManualCancellationException)
      assertEquals(listOf("start-1"), events)

      advanceUntilIdle()
      val r1 = w1.await().getOrThrow()
      val r2 = w2.await().getOrThrow()
      val r3 = w3.await().getOrThrow()
      val r4 = w4.await().getOrThrow()
      assertSame(r3, r1)
      assertSame(r3, r2)
      assertSame(r3, r4)
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "finish-2"), events)
    }
  }

  @Test
  fun `test sync with restart true when idle or orphan starts new execution`() {
    runTest {
      val events = mutableListOf<String>()
      var attempt = 0
      val syncer = testSyncer {
        val id = ++attempt
        events.add("start-$id")
        try {
          delay(500.milliseconds)
          events.add("finish-$id")
          id
        } catch (e: CancellationException) {
          withContext(NonCancellable) {
            delay(200.milliseconds)
            events.add("cleanup-$id")
          }
          throw e
        }
      }

      // 空闲时传入 restart = true 正常执行一次
      assertEquals(1, syncer.sync(restart = true).getOrThrow())
      assertEquals(listOf("start-1", "finish-1"), events)

      // 存在无等待方的后台孤儿任务时，传入 restart = true 同样取消孤儿任务并等待清理后执行
      val orphanCaller = launch { syncer.sync() }
      runCurrent()
      orphanCaller.cancelAndJoin()
      assertEquals(listOf("start-1", "finish-1", "start-2"), events)

      assertEquals(3, syncer.sync(restart = true).getOrThrow())
      assertEquals(listOf("start-1", "finish-1", "start-2", "cleanup-2", "start-3", "finish-3"), events)
    }
  }

  @Test
  fun `test multiple rapid sync with restart true skips intermediate queued jobs while keeping all waiters`() {
    runTest {
      val events = mutableListOf<String>()
      val cleanupGate = CompletableDeferred<Unit>()
      var runId = 0
      val syncer = testSyncer {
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
          Any()
        }
      }

      val w1 = async { syncer.sync() }
      runCurrent()
      assertEquals(listOf("start-1"), events)

      // 连续两次 restart = true：第一次取消任务 1 并排队，第二次取消排队中的中间任务
      val w2 = async { syncer.sync(restart = true) }
      runCurrent()

      val w3 = async { syncer.sync(restart = true) }
      runCurrent()

      assertFalse(w1.isCompleted)
      assertFalse(w2.isCompleted)
      assertFalse(w3.isCompleted)

      cleanupGate.complete(Unit)
      advanceUntilIdle()

      val r1 = w1.await().getOrThrow()
      val r2 = w2.await().getOrThrow()
      val r3 = w3.await().getOrThrow()
      assertSame(r3, r1)
      assertSame(r3, r2)
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "finish-2"), events)
    }
  }

  @Test
  fun `test swallowed cancellation or cleanup failure in restarted job does not affect existing waiters`() {
    runTest {
      // 旧任务吞掉取消异常并返回旧值时，等待方收到的仍是重启后的新结果
      var swallowAttempt = 0
      val swallowSyncer = testSyncer {
        val id = ++swallowAttempt
        if (id == 1) {
          try {
            awaitCancellation()
          } catch (_: CancellationException) {
            "stale"
          }
        } else {
          delay(100.milliseconds)
          "fresh-$id"
        }
      }

      val s1 = async { swallowSyncer.sync() }
      runCurrent()

      val s2 = async { swallowSyncer.sync(restart = true) }
      advanceUntilIdle()

      assertEquals("fresh-2", s1.await().getOrThrow())
      assertEquals("fresh-2", s2.await().getOrThrow())

      // 旧任务被重启取消后在 finally 中抛出普通异常或 Error，不会污染共享结果
      var cleanupAttempt = 0
      val cleanupFailSyncer = testSyncer {
        when (val id = ++cleanupAttempt) {
          1 -> {
            try {
              awaitCancellation()
            } finally {
              throw BusinessException(1)
            }
          }
          2 -> {
            try {
              awaitCancellation()
            } finally {
              throw BusinessError(2)
            }
          }
          else -> {
            delay(50.milliseconds)
            "ok-$id"
          }
        }
      }

      val c1 = async { cleanupFailSyncer.sync() }
      runCurrent()

      val c2 = async { cleanupFailSyncer.sync(restart = true) }
      runCurrent()

      val c3 = async { cleanupFailSyncer.sync(restart = true) }
      advanceUntilIdle()

      assertEquals("ok-3", c1.await().getOrThrow())
      assertEquals("ok-3", c2.await().getOrThrow())
      assertEquals("ok-3", c3.await().getOrThrow())

      // 重启后的新任务自身失败时，新旧等待方统一收到新任务的异常
      val restartErr = BusinessException(99)
      var failOnSecond = 0
      val failRestartSyncer = testSyncer<String> {
        if (++failOnSecond == 1) {
          awaitCancellation()
        } else {
          delay(50.milliseconds)
          throw restartErr
        }
      }

      val f1 = async { failRestartSyncer.sync() }
      runCurrent()

      val f2 = async { failRestartSyncer.sync(restart = true) }
      advanceUntilIdle()

      assertSame(restartErr, f1.await().exceptionOrNull())
      assertSame(restartErr, f2.await().exceptionOrNull())

      // 重启后的新任务抛出取消异常时，新旧等待方统一原样收到同一个取消异常实例
      val restartCancelCause = CustomCancellationException(100)
      var cancelOnSecond = 0
      val cancelRestartSyncer = testSyncer<String> {
        if (++cancelOnSecond == 1) {
          awaitCancellation()
        } else {
          delay(50.milliseconds)
          throw restartCancelCause
        }
      }

      val rc1 = async { runCatching { cancelRestartSyncer.sync() } }
      runCurrent()

      val rc2 = async { runCatching { cancelRestartSyncer.sync(restart = true) } }
      advanceUntilIdle()

      assertSame(restartCancelCause, rc1.await().exceptionOrNull())
      assertSame(restartCancelCause, rc2.await().exceptionOrNull())
    }
  }

  @Test
  fun `test restart initiator or all waiters cancelling after restart keeps restarted job running`() {
    runTest {
      var attempt = 0
      val finishedIds = mutableListOf<Int>()
      val syncer = testSyncer {
        val id = ++attempt
        delay(500.milliseconds)
        finishedIds.add(id)
        id
      }

      val w1 = async { syncer.sync() }
      runCurrent()

      // w2 触发重启后自身取消，w1 不受影响并拿到重启后的结果 2
      val w2Cause = CustomCancellationException(1)
      var w2Thrown: Throwable? = null
      val w2 = launch {
        w2Thrown = runCatching { syncer.sync(restart = true) }.exceptionOrNull()
      }
      runCurrent()
      w2.cancel(w2Cause)
      runCurrent()
      assertSame(w2Cause, w2Thrown)
      assertFalse(w1.isCompleted)

      advanceUntilIdle()
      assertEquals(2, w1.await().getOrThrow())
      assertEquals(listOf(2), finishedIds)

      // 所有等待方（含重启发起方）均取消后，已触发的重启任务仍继续在后台运行至结束
      val a1 = launch { syncer.sync() }
      runCurrent()

      val a2 = launch { syncer.sync(restart = true) }
      runCurrent()

      a1.cancelAndJoin()
      a2.cancelAndJoin()
      assertEquals(listOf(2), finishedIds)

      advanceUntilIdle()
      assertEquals(listOf(2, 4), finishedIds)
    }
  }

  @Test
  fun `test already cancelled or nested caller with restart true does not restart running sync`() {
    runTest {
      var runCount = 0
      var jobCancelled = false
      val syncer = testSyncer {
        val id = ++runCount
        try {
          delay(500.milliseconds)
          id
        } catch (e: CancellationException) {
          jobCancelled = true
          throw e
        }
      }

      val w1 = async { syncer.sync() }
      runCurrent()
      assertEquals(1, runCount)

      // 已取消的调用方传入 restart = true 立即抛出自身取消原因，不能取消或重启正在执行的任务
      val preCause = CustomCancellationException(42)
      var preThrown: Throwable? = null
      val preCaller = launch {
        currentCoroutineContext().cancel(preCause)
        preThrown = runCatching { syncer.sync(restart = true) }.exceptionOrNull()
      }
      preCaller.join()
      assertSame(preCause, preThrown)
      assertFalse(jobCancelled)

      advanceUntilIdle()
      assertEquals(1, w1.await().getOrThrow())
      assertEquals(1, runCount)
      assertFalse(jobCancelled)

      // 同步回调内嵌套调用 sync(restart = true) 同样抛出 Nested invoke，不破坏当前任务
      lateinit var nestedSyncer: FSyncer<String>
      nestedSyncer = testSyncer {
        val ex = runCatching { nestedSyncer.sync(restart = true) }.exceptionOrNull()
        assertTrue(ex is IllegalStateException)
        assertEquals("Nested invoke", ex?.message)
        "ok"
      }
      assertEquals("ok", nestedSyncer.sync().getOrThrow())
    }
  }

  @Test(timeout = 10_000)
  fun `test rejected sync calls preserve waiter count and task registration`() {
    runTest {
      // 已取消调用方的 sync(false/true) 被拒后不残留等待计数，合法等待方退出后普通 sync() 仍能取消孤儿任务并重跑
      val preCancelEvents = mutableListOf<String>()
      var preCancelAttempt = 0
      val preCancelSyncer = testSyncer {
        val id = ++preCancelAttempt
        preCancelEvents.add("start-$id")
        if (id == 1) {
          try {
            awaitCancellation()
          } finally {
            preCancelEvents.add("cancelled-1")
          }
        } else {
          "ok-$id"
        }
      }

      val validWaiter1 = launch { preCancelSyncer.sync() }
      runCurrent()
      assertEquals(listOf("start-1"), preCancelEvents)

      val causeFalse = CustomCancellationException(1)
      val causeTrue = CustomCancellationException(2)
      var thrownFalse: Throwable? = null
      var thrownTrue: Throwable? = null

      val rejectedFalse = launch {
        currentCoroutineContext().cancel(causeFalse)
        thrownFalse = runCatching { preCancelSyncer.sync(restart = false) }.exceptionOrNull()
      }

      val rejectedTrue = launch {
        currentCoroutineContext().cancel(causeTrue)
        thrownTrue = runCatching { preCancelSyncer.sync(restart = true) }.exceptionOrNull()
      }

      rejectedFalse.join()
      rejectedTrue.join()
      assertSame(causeFalse, thrownFalse)
      assertSame(causeTrue, thrownTrue)
      assertEquals(listOf("start-1"), preCancelEvents)

      validWaiter1.cancelAndJoin()
      assertEquals("ok-2", preCancelSyncer.sync().getOrThrow())
      assertEquals(listOf("start-1", "cancelled-1", "start-2"), preCancelEvents)

      // 回调内嵌套调用 sync(false/true) 被拦截后外层继续挂起，合法等待方退出后普通 sync() 仍能取消外层并重跑
      val nestedEvents = mutableListOf<String>()
      var nestedFalseErr: Throwable? = null
      var nestedTrueErr: Throwable? = null
      var nestedAttempt = 0
      lateinit var nestedSyncer: FSyncer<String>
      nestedSyncer = testSyncer {
        val id = ++nestedAttempt
        nestedEvents.add("start-$id")
        if (id == 1) {
          nestedFalseErr = runCatching { nestedSyncer.sync(restart = false) }.exceptionOrNull()
          nestedTrueErr = runCatching { nestedSyncer.sync(restart = true) }.exceptionOrNull()
          try {
            awaitCancellation()
          } finally {
            nestedEvents.add("cancelled-1")
          }
        } else {
          "ok-$id"
        }
      }

      val validWaiter2 = launch { nestedSyncer.sync() }
      runCurrent()
      assertTrue(nestedFalseErr is IllegalStateException)
      assertEquals("Nested invoke", nestedFalseErr?.message)
      assertTrue(nestedTrueErr is IllegalStateException)
      assertEquals("Nested invoke", nestedTrueErr?.message)
      assertEquals(listOf("start-1"), nestedEvents)

      validWaiter2.cancelAndJoin()
      assertEquals("ok-2", nestedSyncer.sync().getOrThrow())
      assertEquals(listOf("start-1", "cancelled-1", "start-2"), nestedEvents)
    }
  }

  @Test
  fun `test manual cancel after restart cancels all waiters with ManualCancellationException`() {
    runTest {
      val cleanupGate = CompletableDeferred<Unit>()
      var attempt = 0
      val syncer = testSyncer {
        val id = ++attempt
        if (id == 1) {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              cleanupGate.await()
            }
          }
        } else {
          awaitCancellation()
        }
      }

      val w1 = async { runCatching { syncer.sync() } }
      runCurrent()

      val w2 = async { runCatching { syncer.sync(restart = true) } }
      runCurrent()

      // 重启任务尚在等待旧任务清理时主动 cancel()，新旧等待方均收到 ManualCancellationException
      syncer.cancel()
      runCurrent()
      assertTrue(w1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(w2.await().exceptionOrNull() is FSyncer.ManualCancellationException)

      cleanupGate.complete(Unit)
      advanceUntilIdle()

      // 旧任务被 restart = true 取消后在清理阶段调用 cancel()，一并取消等待新结果的全部调用方
      var innerAttempt = 0
      lateinit var innerCancelSyncer: FSyncer<Int>
      innerCancelSyncer = testSyncer {
        val id = ++innerAttempt
        if (id == 1) {
          try {
            awaitCancellation()
          } finally {
            innerCancelSyncer.cancel()
          }
        } else {
          id
        }
      }

      val c1 = async { runCatching { innerCancelSyncer.sync() } }
      runCurrent()

      val c2 = async { runCatching { innerCancelSyncer.sync(restart = true) } }
      advanceUntilIdle()

      assertTrue(c1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(c2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertEquals(2, innerCancelSyncer.sync().getOrThrow())

      // 重启后的新任务已进入执行并带有清理逻辑时主动 cancel()，等新任务清理完成后向新旧等待方抛出 ManualCancellationException
      val events = mutableListOf<String>()
      var runningAttempt = 0
      val runningRestartSyncer = testSyncer {
        val id = ++runningAttempt
        events.add("start-$id")
        try {
          awaitCancellation()
        } finally {
          withContext(NonCancellable) {
            delay(200.milliseconds)
            events.add("cleanup-$id")
          }
        }
      }

      val r1 = async { runCatching { runningRestartSyncer.sync() } }
      runCurrent()

      val r2 = async { runCatching { runningRestartSyncer.sync(restart = true) } }
      advanceUntilIdle()
      assertEquals(listOf("start-1", "cleanup-1", "start-2"), events)

      runningRestartSyncer.cancel()
      runCurrent()
      assertFalse(r1.isCompleted)
      assertFalse(r2.isCompleted)

      advanceUntilIdle()
      assertTrue(r1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(r2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "cleanup-2"), events)
    }
  }

  @Test
  fun `test unconfined caller restart wakes existing waiter and returns new result`() {
    runBlocking {
      val started = CompletableDeferred<Unit>()
      val gate = CompletableDeferred<Unit>()
      val attempt = AtomicInteger(0)
      val syncer = FSyncer(Dispatchers.Default) {
        val id = attempt.incrementAndGet()
        if (id == 1) {
          started.complete(Unit)
          gate.await()
        }
        "res-$id"
      }

      val w1 = async(Dispatchers.Unconfined) { syncer.sync() }
      started.await()
      assertFalse(w1.isCompleted)

      val r2 = withContext(Dispatchers.Unconfined) {
        syncer.sync(restart = true).getOrThrow()
      }
      assertEquals("res-2", r2)
      assertEquals("res-2", w1.await().getOrThrow())
      assertEquals("res-3", syncer.sync().getOrThrow())
    }
  }

  @Test
  fun `test superseded job before cancel arrives in doSync is ignored during restart`() {
    runTest {
      val events = mutableListOf<String>()
      var attempt = 0
      val syncer = testSyncer {
        val id = ++attempt
        events.add("run-$id")
        id
      }

      val unconfined = UnconfinedTestDispatcher(testScheduler)
      val d1 = async(unconfined) { syncer.sync() }

      // 模拟 restart = true 已在 _lock 内把 task.job 替换为新协程，但旧 job 尚未收到 cancel 就先被调度
      val lock = checkNotNull(syncer.readField("_lock"))
      val replacementJob: Job
      synchronized(lock) {
        val task = checkNotNull(syncer.readField("_task"))
        val oldJob = task.readField("job") as Job
        assertTrue(oldJob.isActive)
        val createJobMethod = syncer.javaClass.getDeclaredMethod("createJob", task.javaClass).also {
          it.isAccessible = true
        }
        replacementJob = createJobMethod.invoke(syncer, task) as Job
        task.writeField("job", replacementJob)
      }
      replacementJob.start()

      // 旧 job 先被调度进入 doSync 时识别出 task.job !== job 直接退出，仅由 replacementJob 执行一次回调
      advanceUntilIdle()
      assertEquals(1, d1.await().getOrThrow())
      assertEquals(listOf("run-1"), events)
    }
  }

  @Test
  fun `test orphan job superseded by new task before cancel arrives in doSync is ignored`() {
    runTest {
      val events = mutableListOf<String>()
      var attempt = 0
      val syncer = testSyncer {
        val id = ++attempt
        events.add("run-$id")
        id
      }

      val unconfined = UnconfinedTestDispatcher(testScheduler)
      val c1 = launch(unconfined) { syncer.sync() }
      c1.cancelAndJoin()

      // 模拟新 sync 已在 _lock 内替换 _task，但锁外对旧孤儿 job 的 cancel 尚未到达
      val lock = checkNotNull(syncer.readField("_lock"))
      val orphanJob: Job
      synchronized(lock) {
        val orphanTask = checkNotNull(syncer.readField("_task"))
        assertEquals(0, orphanTask.readField("waiters"))
        assertNull(orphanTask.readField("cancelCause"))
        orphanJob = orphanTask.readField("job") as Job
        assertTrue(orphanJob.isActive)
        assertFalse(orphanJob.isCancelled)
        syncer.writeField("_task", null)
      }

      val d2 = async(unconfined) { syncer.sync() }

      // 排在队列前面的孤儿 job 先进入 doSync，识别出 _task !== task 直接退出，不执行回调
      advanceUntilIdle()
      assertEquals(1, d2.await().getOrThrow())
      assertEquals(listOf("run-1"), events)
    }
  }

  @Test(timeout = 10_000)
  fun `test superseded job after doSync returns ignores stale result in completeTask`() {
    val syncExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "complete-race-sync") }

    val firstEntered = CompletableDeferred<Thread>()
    val finishFirst = CompletableDeferred<Unit>()
    var attempt = 0
    val syncer = FSyncer(syncExecutor.asCoroutineDispatcher()) {
      val id = ++attempt
      if (id == 1) {
        firstEntered.complete(Thread.currentThread())
        finishFirst.await()
        "stale"
      } else {
        "fresh-$id"
      }
    }

    val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      val w1 = callerScope.async { syncer.sync() }
      val syncThread = runBlocking { firstEntered.await() }
      val lock = checkNotNull(syncer.readField("_lock"))
      val oldJob: Job
      val replacementJob: Job

      synchronized(lock) {
        // 持锁期间放行第 1 轮回调正常返回，让它在退出 doSync 后停在 completeTask 的锁外
        finishFirst.complete(Unit)
        assertTrue(awaitBlocked(syncThread) { w1.isCompleted })
        assertFalse(w1.isCompleted)

        // 模拟并发的 sync(restart = true) 在 completeTask 进入锁前已替换 task.job
        val task = checkNotNull(syncer.readField("_task"))
        oldJob = task.readField("job") as Job
        val createJobMethod = syncer.javaClass.getDeclaredMethod("createJob", task.javaClass).also {
          it.isAccessible = true
        }
        replacementJob = createJobMethod.invoke(syncer, task) as Job
        task.writeField("job", replacementJob)
      }
      oldJob.cancel()
      replacementJob.start()

      runBlocking {
        assertEquals("fresh-2", w1.await().getOrThrow())
        assertEquals("fresh-3", syncer.sync().getOrThrow())
      }
    } finally {
      finishFirst.complete(Unit)
      callerScope.cancel()
      syncExecutor.shutdownNow()
    }
  }

  @Test(timeout = 10_000)
  fun `test cancel registered after doSync returns delivers ManualCancellationException over stale result`() {
    val syncExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "cancel-complete-race-sync") }

    val entered1 = CompletableDeferred<Thread>()
    val finish1 = CompletableDeferred<Unit>()
    val entered2 = CompletableDeferred<Thread>()
    val finish2 = CompletableDeferred<Unit>()
    var attempt = 0
    val syncer = FSyncer(syncExecutor.asCoroutineDispatcher()) {
      when (val id = ++attempt) {
        1 -> {
          entered1.complete(Thread.currentThread())
          finish1.await()
          "stale-success"
        }
        2 -> {
          entered2.complete(Thread.currentThread())
          finish2.await()
          throw BusinessException(id)
        }
        else -> "fresh-$id"
      }
    }

    val lock = checkNotNull(syncer.readField("_lock"))
    val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      // doSync 已正常返回成功结果，但 completeTask 入锁前 cancel() 先完成登记，等待方必须收到 ManualCancellationException
      val w1 = callerScope.async(start = CoroutineStart.UNDISPATCHED) { runCatching { syncer.sync() } }

      val w2 = callerScope.async(start = CoroutineStart.UNDISPATCHED) { runCatching { syncer.sync() } }

      val syncThread1 = runBlocking { entered1.await() }
      synchronized(lock) {
        finish1.complete(Unit)
        assertTrue(awaitBlocked(syncThread1) { w1.isCompleted })
        assertFalse(w1.isCompleted)
        syncer.cancel()
      }

      runBlocking {
        assertTrue(w1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
        assertTrue(w2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      }

      // doSync 已捕获普通异常返回 Result.failure，completeTask 入锁前 cancel() 先完成登记，同样优先抛出 ManualCancellationException
      val f1 = callerScope.async(start = CoroutineStart.UNDISPATCHED) { runCatching { syncer.sync() } }
      val syncThread2 = runBlocking { entered2.await() }
      synchronized(lock) {
        finish2.complete(Unit)
        assertTrue(awaitBlocked(syncThread2) { f1.isCompleted })
        assertFalse(f1.isCompleted)
        syncer.cancel()
      }

      runBlocking {
        assertTrue(f1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
        assertEquals("fresh-3", syncer.sync().getOrThrow())
      }
    } finally {
      finish1.complete(Unit)
      finish2.complete(Unit)
      callerScope.cancel()
      syncExecutor.shutdownNow()
    }
  }

  @Test(timeout = 10_000)
  fun `test acquireTask registers and reuses task inside lock`() {
    runTest {
      Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { callerDispatcher1 ->
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { callerDispatcher2 ->
          Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { callerDispatcher3 ->
            val releaseFirst = CompletableDeferred<Unit>()
            var attempt = 0
            val syncer = testSyncer {
              val id = ++attempt
              if (id == 1) {
                releaseFirst.await()
              }
              id
            }
            val lock = checkNotNull(syncer.readField("_lock"))

            val thread1Ready = CompletableDeferred<Thread>()
            val start1 = CompletableDeferred<Unit>()
            val c1 = async(callerDispatcher1) {
              thread1Ready.complete(Thread.currentThread())
              start1.await()
              syncer.sync()
            }

            val thread2Ready = CompletableDeferred<Thread>()
            val start2 = CompletableDeferred<Unit>()
            val c2 = async(callerDispatcher2) {
              thread2Ready.complete(Thread.currentThread())
              start2.await()
              syncer.sync(restart = false)
            }

            val thread3Ready = CompletableDeferred<Thread>()
            val start3 = CompletableDeferred<Unit>()
            val c3 = async(callerDispatcher3) {
              thread3Ready.complete(Thread.currentThread())
              start3.await()
              syncer.sync(restart = true)
            }

            try {
              val t1 = thread1Ready.await()
              synchronized(lock) {
                start1.complete(Unit)
                assertTrue(awaitBlocked(t1) { c1.isCompleted })
                assertNull(syncer.readField("_task"))
              }
              // 等 c1 在独立线程完成登记并挂起在 deferred.await
              while (t1.state != Thread.State.WAITING) Thread.sleep(1)
              runCurrent()

              val task = checkNotNull(syncer.readField("_task"))
              val firstJob = task.readField("job") as Job
              assertEquals(1, task.readField("waiters"))

              val t2 = thread2Ready.await()
              synchronized(lock) {
                start2.complete(Unit)
                assertTrue(awaitBlocked(t2) { c2.isCompleted })
                assertEquals(1, task.readField("waiters"))
              }
              while (t2.state != Thread.State.WAITING) Thread.sleep(1)
              assertEquals(2, task.readField("waiters"))

              val t3 = thread3Ready.await()
              synchronized(lock) {
                start3.complete(Unit)
                assertTrue(awaitBlocked(t3) { c3.isCompleted })
                assertEquals(2, task.readField("waiters"))
                assertSame(firstJob, task.readField("job"))
              }
              while (t3.state != Thread.State.WAITING) Thread.sleep(1)

              advanceUntilIdle()
              assertEquals(2, c1.await().getOrThrow())
              assertEquals(2, c2.await().getOrThrow())
              assertEquals(2, c3.await().getOrThrow())
            } finally {
              start1.complete(Unit)
              start2.complete(Unit)
              start3.complete(Unit)
              releaseFirst.complete(Unit)
            }
          }
        }
      }
    }
  }

  @Test(timeout = 10_000)
  fun `test waiter decrement on exit runs inside lock`() {
    runTest {
      Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { callerDispatcher ->
        val releaseBlock = CompletableDeferred<Unit>()
        val syncer = testSyncer {
          releaseBlock.await()
          1
        }
        val lock = checkNotNull(syncer.readField("_lock"))

        val c1 = async { syncer.sync() }
        runCurrent()
        val task = checkNotNull(syncer.readField("_task"))

        val callerThreadReady = CompletableDeferred<Thread>()
        val c2 = launch(callerDispatcher) {
          callerThreadReady.complete(Thread.currentThread())
          syncer.sync()
        }

        try {
          val t2 = callerThreadReady.await()
          while (t2.state != Thread.State.WAITING || task.readField("waiters") != 2) {
            Thread.sleep(1)
          }

          synchronized(lock) {
            c2.cancel()
            assertTrue(awaitBlocked(t2) { c2.isCompleted })
            assertFalse(c2.isCompleted)
            assertEquals(2, task.readField("waiters"))
          }

          c2.join()
          assertEquals(1, task.readField("waiters"))

          releaseBlock.complete(Unit)
          advanceUntilIdle()
          assertEquals(1, c1.await().getOrThrow())
        } finally {
          releaseBlock.complete(Unit)
          c2.cancel()
        }
      }
    }
  }

  @Test(timeout = 10_000)
  fun `test cancel reads and clears task inside lock`() {
    runTest {
      Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { cancelDispatcher ->
        val syncer = testSyncer<Int> {
          awaitCancellation()
        }
        val lock = checkNotNull(syncer.readField("_lock"))

        val caller = async { runCatching { syncer.sync() } }
        runCurrent()
        assertNotNull(syncer.readField("_task"))

        val cancelThreadReady = CompletableDeferred<Thread>()
        val startCancel = CompletableDeferred<Unit>()
        val cancelReturned = AtomicBoolean(false)
        val cancelJob = launch(cancelDispatcher) {
          cancelThreadReady.complete(Thread.currentThread())
          startCancel.await()
          syncer.cancel()
          cancelReturned.set(true)
        }

        try {
          val cancelThread = cancelThreadReady.await()
          synchronized(lock) {
            startCancel.complete(Unit)
            assertTrue(awaitBlocked(cancelThread) { cancelReturned.get() })
            assertFalse(cancelReturned.get())
            assertNotNull(syncer.readField("_task"))
          }

          cancelJob.join()
          advanceUntilIdle()
          assertTrue(caller.await().exceptionOrNull() is FSyncer.ManualCancellationException)
        } finally {
          startCancel.complete(Unit)
          syncer.cancel()
        }
      }
    }
  }

  @Test(timeout = 10_000)
  fun `test doSync checks task state inside lock`() {
    val syncExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "dosync-lock-sync") }
    val syncThreadReady = CompletableDeferred<Thread>()
    val releaseSyncThread = CountDownLatch(1)
    syncExecutor.execute {
      syncThreadReady.complete(Thread.currentThread())
      check(releaseSyncThread.await(5, TimeUnit.SECONDS))
    }

    val blockEntered = AtomicBoolean(false)
    val syncer = FSyncer(syncExecutor.asCoroutineDispatcher()) {
      blockEntered.set(true)
      1
    }
    val lock = checkNotNull(syncer.readField("_lock"))
    val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    try {
      val syncThread = runBlocking { syncThreadReady.await() }
      val d1 = callerScope.async { syncer.sync() }
      while (syncer.readField("_task") == null) {
        Thread.sleep(1)
      }

      synchronized(lock) {
        releaseSyncThread.countDown()
        assertTrue(awaitBlocked(syncThread) { blockEntered.get() })
        assertFalse(blockEntered.get())
      }

      runBlocking {
        assertEquals(1, d1.await().getOrThrow())
      }
      assertTrue(blockEntered.get())
    } finally {
      releaseSyncThread.countDown()
      callerScope.cancel()
      syncExecutor.shutdownNow()
    }
  }

  @Test(timeout = 10_000)
  fun `test completeTask updates task inside lock on normal and cancelled completion`() {
    val syncExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "complete-lock-sync") }

    val firstEntered = CompletableDeferred<Thread>()
    val finishFirst = CompletableDeferred<Unit>()
    val cleanupEntered = CompletableDeferred<Thread>()
    val releaseCleanup = CompletableDeferred<Unit>()
    var attempt = 0
    val syncer = FSyncer(syncExecutor.asCoroutineDispatcher()) {
      if (++attempt == 1) {
        firstEntered.complete(Thread.currentThread())
        finishFirst.await()
        1
      } else {
        try {
          awaitCancellation()
        } finally {
          withContext(NonCancellable) {
            cleanupEntered.complete(Thread.currentThread())
            releaseCleanup.await()
          }
        }
      }
    }

    val lock = checkNotNull(syncer.readField("_lock"))
    val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      // 正常完成时 completeTask 在锁内清空 _task
      val d1 = callerScope.async { syncer.sync() }
      val syncThread1 = runBlocking { firstEntered.await() }
      synchronized(lock) {
        finishFirst.complete(Unit)
        assertTrue(awaitBlocked(syncThread1) { d1.isCompleted })
        assertFalse(d1.isCompleted)
        assertNotNull(syncer.readField("_task"))
      }
      runBlocking {
        assertEquals(1, d1.await().getOrThrow())
      }

      // 取消完成时 invokeOnCompletion 触发的 completeTask 同样在锁内校验状态
      val d2 = callerScope.async { runCatching { syncer.sync() } }
      while (syncer.readField("_task") == null) {
        Thread.sleep(1)
      }
      val task2 = checkNotNull(syncer.readField("_task"))
      val deferred2 = task2.readField("deferred") as CompletableDeferred<*>
      syncer.cancel()
      val syncThread2 = runBlocking { cleanupEntered.await() }

      synchronized(lock) {
        releaseCleanup.complete(Unit)
        assertTrue(awaitBlocked(syncThread2) { d2.isCompleted })
        assertFalse(deferred2.isCompleted)
      }
      runBlocking {
        assertTrue(d2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      }
    } finally {
      finishFirst.complete(Unit)
      releaseCleanup.complete(Unit)
      callerScope.cancel()
      syncExecutor.shutdownNow()
    }
  }

  @Test(timeout = 10_000)
  fun `test sync releases result and exception references`() {
    var produceError = false
    val syncer = FSyncer(Dispatchers.Default) {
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

    val cancelStarted = CompletableDeferred<Unit>()
    val cancelSyncer = FSyncer<Any>(Dispatchers.Default) {
      cancelStarted.complete(Unit)
      awaitCancellation()
    }
    assertReleased(cancelSyncer) {
      val deferred = async { runCatching { cancelSyncer.sync() } }
      cancelStarted.await()
      cancelSyncer.cancel()
      deferred.await().exceptionOrNull() as FSyncer.ManualCancellationException
    }

    val cancelAndJoinStarted = CompletableDeferred<Unit>()
    val cancelAndJoinSyncer = FSyncer<Any>(Dispatchers.Default) {
      cancelAndJoinStarted.complete(Unit)
      awaitCancellation()
    }
    assertReleased(cancelAndJoinSyncer) {
      val deferred = async { runCatching { cancelAndJoinSyncer.sync() } }
      cancelAndJoinStarted.await()
      cancelAndJoinSyncer.cancelAndJoin()
      deferred.await().exceptionOrNull() as FSyncer.ManualCancellationException
    }

    val payloadCancelSyncer = FSyncer<Any>(Dispatchers.Default) {
      throw PayloadCancellationException(Any())
    }
    assertReleased(payloadCancelSyncer) {
      val cause = runCatching { payloadCancelSyncer.sync() }.exceptionOrNull() as PayloadCancellationException
      cause.payload
    }
  }

  @Test(timeout = 10_000)
  fun `test orphan job releases result and exception references after background completion`() {
    var produceError = false
    val startedRef = AtomicReference<CompletableDeferred<Unit>>()
    val releaseRef = AtomicReference<CompletableDeferred<Unit>>()
    val finishedRef = AtomicReference<CompletableDeferred<Unit>>()
    val holder = AtomicReference<Any?>()
    val syncer = FSyncer(Dispatchers.Default) {
      try {
        startedRef.get().complete(Unit)
        releaseRef.get().await()
        if (produceError) {
          val payload = Any()
          holder.set(payload)
          throw PayloadException(payload)
        }
        Any().also { holder.set(it) }
      } finally {
        finishedRef.get().complete(Unit)
      }
    }

    assertReleased(syncer) {
      val started = CompletableDeferred<Unit>().also { startedRef.set(it) }
      val release = CompletableDeferred<Unit>().also { releaseRef.set(it) }
      val finished = CompletableDeferred<Unit>().also { finishedRef.set(it) }
      val caller = launch { syncer.sync() }
      started.await()
      caller.cancelAndJoin()
      release.complete(Unit)
      finished.await()
      while (syncer.readField("_task") != null) {
        yield()
      }
      checkNotNull(holder.getAndSet(null))
    }

    produceError = true
    assertReleased(syncer) {
      val started = CompletableDeferred<Unit>().also { startedRef.set(it) }
      val release = CompletableDeferred<Unit>().also { releaseRef.set(it) }
      val finished = CompletableDeferred<Unit>().also { finishedRef.set(it) }
      val caller = launch { syncer.sync() }
      started.await()
      caller.cancelAndJoin()
      release.complete(Unit)
      finished.await()
      while (syncer.readField("_task") != null) {
        yield()
      }
      checkNotNull(holder.getAndSet(null))
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelled caller closure is released while background sync is still running`() {
    val blockStarted = CompletableDeferred<Unit>()
    val releaseBlock = CompletableDeferred<Unit>()
    val syncer = FSyncer(Dispatchers.Default) {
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
    }
  }

  @Test(timeout = 10_000)
  fun `test replaced execution frame is released while restarted sync is still running`() {
    val firstStarted = CompletableDeferred<Unit>()
    val secondStarted = CompletableDeferred<Unit>()
    val releaseSecond = CompletableDeferred<Unit>()
    val queue = ReferenceQueue<Any>()
    val refHolder = AtomicReference<WeakReference<Any>>()
    var attempt = 0
    val syncer = FSyncer(Dispatchers.Default) {
      if (++attempt == 1) {
        val localPayload = Any()
        refHolder.set(WeakReference(localPayload, queue))
        firstStarted.complete(Unit)
        try {
          awaitCancellation()
        } finally {
          Reference.reachabilityFence(localPayload)
        }
      } else {
        secondStarted.complete(Unit)
        releaseSecond.await()
        "done"
      }
    }

    val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      val w1 = callerScope.async { syncer.sync() }

      val w2 = runBlocking(Dispatchers.Default) {
        firstStarted.await()
        callerScope.async { syncer.sync(restart = true) }.also {
          secondStarted.await()
        }
      }

      // 第 2 轮仍在挂起执行、w1 与 w2 仍在等待期间，已被替换取消的第 1 轮协程帧对象应可被 GC 回收
      val reference = checkNotNull(refHolder.get())
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      do {
        System.gc()
        if (queue.remove(50) === reference) break
      } while (System.nanoTime() < deadline)
      assertNull(reference.get())
      assertFalse(w1.isCompleted)
      assertFalse(w2.isCompleted)

      releaseSecond.complete(Unit)
      runBlocking {
        assertEquals("done", w1.await().getOrThrow())
        assertEquals("done", w2.await().getOrThrow())
      }
    } finally {
      releaseSecond.complete(Unit)
      callerScope.cancel()
      Reference.reachabilityFence(syncer)
    }
  }

  @Test(timeout = 10_000)
  fun `test queued sync cancelled during previous cleanup releases caller closure and cancellation payload`() {
    val firstStarted = CompletableDeferred<Unit>()
    val cleanupStarted = CompletableDeferred<Unit>()
    val releaseCleanup = CompletableDeferred<Unit>()
    var attempt = 0
    val syncer = FSyncer(Dispatchers.Default) {
      val id = ++attempt
      if (id == 1) {
        firstStarted.complete(Unit)
        try {
          awaitCancellation()
        } finally {
          withContext(NonCancellable) {
            cleanupStarted.complete(Unit)
            releaseCleanup.await()
          }
        }
      } else {
        "ok-$id"
      }
    }

    try {
      runBlocking(Dispatchers.Default) {
        val orphan = launch { syncer.sync() }
        firstStarted.await()
        orphan.cancelAndJoin()
      }

      // 旧孤儿任务仍在清理期间，排队等待的新 sync 被调用方取消后应立即释放调用方闭包与取消载荷
      val queue1 = ReferenceQueue<Any>()
      val (closureRef1, payloadRef1) = cancelQueuedCallerCapturingReferences(
        syncer = syncer,
        cleanupStarted = cleanupStarted,
        queue = queue1,
        useManualCancel = false,
      )
      awaitReferenceCollected(closureRef1, queue1)
      awaitReferenceCollected(checkNotNull(payloadRef1), queue1)
      assertFalse(releaseCleanup.isCompleted)

      // 旧任务仍在清理期间，排队等待的新 sync 被 cancel() 主动取消后同样立即释放调用方闭包
      val queue2 = ReferenceQueue<Any>()
      val (closureRef2, _) = cancelQueuedCallerCapturingReferences(
        syncer = syncer,
        cleanupStarted = cleanupStarted,
        queue = queue2,
        useManualCancel = true,
      )
      awaitReferenceCollected(closureRef2, queue2)
      assertFalse(releaseCleanup.isCompleted)

      releaseCleanup.complete(Unit)
      runBlocking(Dispatchers.Default) {
        assertEquals("ok-2", syncer.sync().getOrThrow())
      }
    } finally {
      releaseCleanup.complete(Unit)
      Reference.reachabilityFence(syncer)
    }
  }

  @Test
  fun `test cancelAndJoin when idle or after completion returns immediately without triggering block`() {
    runTest {
      var invokeCount = 0
      var shouldFail = false
      val subSyncer: FSyncer<SubItem> = testSyncer {
        val id = ++invokeCount
        if (shouldFail) throw BusinessException(id)
        SubItem(id, "item-$id")
      }
      val baseSyncer: FSyncer<BaseItem> = subSyncer
      val anySyncer: FSyncer<Any> = baseSyncer

      baseSyncer.cancelAndJoin()
      anySyncer.cancelAndJoin()
      assertEquals(0, invokeCount)

      assertEquals(1, baseSyncer.sync().getOrThrow().id)
      assertEquals(1, invokeCount)

      baseSyncer.cancelAndJoin()
      assertEquals(1, invokeCount)

      shouldFail = true
      assertTrue(baseSyncer.sync().exceptionOrNull() is BusinessException)
      baseSyncer.cancelAndJoin()
      assertEquals(2, invokeCount)

      shouldFail = false
      assertEquals(3, baseSyncer.sync().getOrThrow().id)
      assertEquals(3, invokeCount)
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin cancels undispatched running or orphan sync and waits for child coroutines and multi-wave cleanup`() {
    runTest {
      // 任务刚在 Unconfined 调用方完成登记、尚未被调度进入 block 时，cancelAndJoin 阻止回调执行并唤醒等待方
      var undispatchedInvoked = false
      val undispatchedSyncer = testSyncer {
        undispatchedInvoked = true
        "unexpected"
      }
      val unconfined = UnconfinedTestDispatcher(testScheduler)
      val u1 = async(unconfined) { runCatching { undispatchedSyncer.sync() } }

      val u2 = async(unconfined) { runCatching { undispatchedSyncer.sync() } }

      assertNotNull(undispatchedSyncer.readField("_job"))
      assertNull(undispatchedSyncer.readField("_runningJob"))

      undispatchedSyncer.cancelAndJoin()
      advanceUntilIdle()
      assertFalse(undispatchedInvoked)
      assertTrue(u1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(u2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertNull(undispatchedSyncer.readField("_task"))
      assertNull(undispatchedSyncer.readField("_job"))

      // 运行中的回调含子协程与 NonCancellable 清理时，cancelAndJoin 等两者全部结束后返回，重置外部状态不会被清理覆盖
      var externalState: String? = "initial"
      var blockCause: Throwable? = null
      val blockEntered = CompletableDeferred<Unit>()
      val stateSyncer = testSyncer {
        blockEntered.complete(Unit)
        CoroutineScope(currentCoroutineContext()).launch {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              delay(300.milliseconds)
              externalState = "stale-from-child-cleanup"
            }
          }
        }
        try {
          awaitCancellation()
        } catch (e: CancellationException) {
          blockCause = e
          withContext(NonCancellable) {
            delay(200.milliseconds)
            externalState = "stale-from-block-cleanup"
          }
          throw e
        }
      }

      val w1 = async { runCatching { stateSyncer.sync() } }

      val w2 = async { runCatching { stateSyncer.sync() } }

      blockEntered.await()

      val resetJob = async {
        stateSyncer.cancelAndJoin()
        externalState = null
      }

      val concurrentCanceller = async {
        stateSyncer.cancelAndJoin()
      }

      runCurrent()
      assertFalse(resetJob.isCompleted)
      assertFalse(concurrentCanceller.isCompleted)
      assertFalse(w1.isCompleted)
      assertFalse(w2.isCompleted)

      advanceTimeBy(250.milliseconds)
      runCurrent()
      assertFalse(resetJob.isCompleted)
      assertFalse(concurrentCanceller.isCompleted)

      advanceUntilIdle()
      resetJob.await()
      concurrentCanceller.await()
      assertTrue(blockCause is FSyncer.ManualCancellationException)
      assertTrue(w1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(w2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertNull(externalState)

      // 回调吞掉取消、改抛其他异常或清理阶段超时时，cancelAndJoin 仍等待清理完成且不向外传播异常，等待方仍收到 ManualCancellationException
      var swallowMode = 0
      val swallowTrace = mutableListOf<String>()
      val swallowSyncer = testSyncer {
        val current = ++swallowMode
        try {
          awaitCancellation()
        } catch (_: CancellationException) {
          withContext(NonCancellable) {
            delay(100.milliseconds)
            swallowTrace.add("cleaned-$current")
          }
          when (current) {
            1 -> "swallowed"
            2 -> throw BusinessException(2)
            3 -> throw BusinessError(3)
            4 -> throw CustomCancellationException(4)
            else -> withContext(NonCancellable) {
              withTimeout(20.milliseconds) { awaitCancellation() }
            }
          }
        }
      }

      repeat(5) { index ->
        val round = index + 1
        val waiter = async { runCatching { swallowSyncer.sync() } }
        runCurrent()

        val canceller = async {
          swallowSyncer.cancelAndJoin()
          swallowTrace.add("cancel-joined-$round")
        }
        runCurrent()
        assertFalse(canceller.isCompleted)

        advanceUntilIdle()
        canceller.await()
        assertTrue(waiter.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      }
      assertEquals(
        listOf(
          "cleaned-1",
          "cancel-joined-1",
          "cleaned-2",
          "cancel-joined-2",
          "cleaned-3",
          "cancel-joined-3",
          "cleaned-4",
          "cancel-joined-4",
          "cleaned-5",
          "cancel-joined-5",
        ),
        swallowTrace,
      )

      // 无等待方的后台孤儿任务，以及先调用 cancel() 后任务仍在清理期间调用 cancelAndJoin()，均等待清理完成
      val orphanEvents = mutableListOf<String>()
      var orphanCause: Throwable? = null
      val orphanGate = CompletableDeferred<Unit>()
      var orphanAttempt = 0
      val orphanSyncer = testSyncer {
        val id = ++orphanAttempt
        orphanEvents.add("start-$id")
        if (id <= 2) {
          try {
            awaitCancellation()
          } catch (e: CancellationException) {
            orphanCause = e
            withContext(NonCancellable) {
              if (id == 1) {
                delay(200.milliseconds)
              } else {
                orphanGate.await()
              }
              orphanEvents.add("cleanup-$id")
            }
            throw e
          }
        } else {
          orphanEvents.add("finish-$id")
          id
        }
      }

      val orphanCaller = launch { orphanSyncer.sync() }
      runCurrent()
      orphanCaller.cancelAndJoin()

      val orphanCancelJob = async {
        orphanSyncer.cancelAndJoin()
        orphanEvents.add("orphan-cancel-joined")
      }
      runCurrent()
      assertFalse(orphanCancelJob.isCompleted)

      advanceUntilIdle()
      orphanCancelJob.await()
      assertTrue(orphanCause is FSyncer.ManualCancellationException)
      assertEquals(listOf("start-1", "cleanup-1", "orphan-cancel-joined"), orphanEvents)

      val preCancelWaiter = async { runCatching { orphanSyncer.sync() } }
      runCurrent()
      orphanSyncer.cancel()
      runCurrent()
      assertNull(orphanSyncer.readField("_task"))
      assertNotNull(orphanSyncer.readField("_runningJob"))

      val afterCancelJoiner = async {
        orphanSyncer.cancelAndJoin()
        orphanEvents.add("after-cancel-joined")
      }
      runCurrent()
      assertFalse(afterCancelJoiner.isCompleted)

      orphanGate.complete(Unit)
      advanceUntilIdle()
      afterCancelJoiner.await()
      assertTrue(preCancelWaiter.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertEquals(3, orphanSyncer.sync().getOrThrow())
      assertEquals(
        listOf("start-1", "cleanup-1", "orphan-cancel-joined", "start-2", "cleanup-2", "after-cancel-joined", "start-3", "finish-3"),
        orphanEvents,
      )

      // 旧任务仍在清理（_runningJob）、多波重启后排队任务（_job）尚未进入 block 时调用 cancelAndJoin，立即唤醒等待方且等待旧任务清理结束
      val waveEvents = mutableListOf<String>()
      val waveCleanupGate = CompletableDeferred<Unit>()
      var waveAttempt = 0
      val waveSyncer = testSyncer {
        val id = ++waveAttempt
        waveEvents.add("start-$id")
        if (id == 1) {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              waveCleanupGate.await()
              waveEvents.add("cleanup-1")
            }
          }
        } else {
          waveEvents.add("finish-$id")
          id
        }
      }

      val r1 = async { runCatching { waveSyncer.sync() } }
      runCurrent()

      val r2 = async { runCatching { waveSyncer.sync(restart = true) } }
      runCurrent()

      val r3 = async { runCatching { waveSyncer.sync(restart = true) } }
      runCurrent()

      val waveCanceller = async {
        waveSyncer.cancelAndJoin()
        waveEvents.add("wave-cancel-joined")
      }
      runCurrent()
      assertTrue(r1.isCompleted)
      assertTrue(r2.isCompleted)
      assertTrue(r3.isCompleted)
      assertTrue(r1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(r2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(r3.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertFalse(waveCanceller.isCompleted)
      assertEquals(listOf("start-1"), waveEvents)

      waveCleanupGate.complete(Unit)
      advanceUntilIdle()
      waveCanceller.await()
      assertEquals(listOf("start-1", "cleanup-1", "wave-cancel-joined"), waveEvents)
      assertNull(waveSyncer.readField("_task"))
      assertNull(waveSyncer.readField("_job"))
      assertNull(waveSyncer.readField("_runningJob"))
      assertEquals(2, waveSyncer.sync().getOrThrow())

      // 模拟前一次 cancel 已在锁内清空 _task 但锁外的 job.cancel 尚未执行时调用 cancelAndJoin，仍能主动取消 _job 并等待结束
      var windowCause: Throwable? = null
      val windowSyncer = testSyncer<Int> {
        try {
          awaitCancellation()
        } catch (e: CancellationException) {
          windowCause = e
          throw e
        }
      }
      val windowCaller = async { runCatching { windowSyncer.sync() } }
      runCurrent()

      val windowLock = checkNotNull(windowSyncer.readField("_lock"))
      synchronized(windowLock) {
        val task = checkNotNull(windowSyncer.readField("_task"))
        val job = task.readField("job") as Job
        assertFalse(job.isCancelled)
        windowSyncer.writeField("_task", null)
        task.writeField("cancelCause", FSyncer.ManualCancellationException())
      }

      windowSyncer.cancelAndJoin()
      assertTrue(windowCause is FSyncer.ManualCancellationException)
      assertTrue(windowCaller.await().exceptionOrNull() is FSyncer.ManualCancellationException)
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin does not cancel or wait for sync initiated after cancelAndJoin started`() {
    runTest {
      val events = mutableListOf<String>()
      val cleanupGate1 = CompletableDeferred<Unit>()
      val finishGate2 = CompletableDeferred<Unit>()
      var attempt = 0
      val syncer = testSyncer {
        val id = ++attempt
        events.add("start-$id")
        if (id == 1) {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              cleanupGate1.await()
              events.add("cleanup-1")
            }
          }
        } else {
          finishGate2.await()
          events.add("finish-$id")
          id
        }
      }

      val w1 = async { runCatching { syncer.sync() } }
      runCurrent()

      val canceller = async {
        syncer.cancelAndJoin()
        events.add("cancel-joined-1")
      }
      runCurrent()
      assertFalse(canceller.isCompleted)

      // cancelAndJoin 等待旧任务清理期间新发起的 sync 不会被取消，且不在本次 cancelAndJoin 的等待范围内
      val w2 = async { syncer.sync() }

      val w3 = async { syncer.sync() }

      runCurrent()
      assertFalse(canceller.isCompleted)
      assertFalse(w2.isCompleted)
      assertFalse(w3.isCompleted)

      cleanupGate1.complete(Unit)
      runCurrent()
      canceller.await()
      assertTrue(w1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertFalse(w2.isCompleted)
      assertFalse(w3.isCompleted)
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "cancel-joined-1"), events)

      finishGate2.complete(Unit)
      advanceUntilIdle()
      assertEquals(2, w2.await().getOrThrow())
      assertEquals(2, w3.await().getOrThrow())

      // Unconfined 同步任务在 cancelJobs 的 job.cancel 调用栈内同步结束并唤醒 Unconfined 等待方内联发起第 2 轮同步时，第 2 轮不被取消也不被等待
      val finishInlineNext = CompletableDeferred<Unit>()
      var inlineRound = 0
      val unconfined = UnconfinedTestDispatcher(testScheduler)
      val synchronousInlineSyncer = FSyncer(unconfined) {
        val id = ++inlineRound
        if (id == 1) {
          awaitCancellation()
        } else {
          finishInlineNext.await()
          id
        }
      }
      var inlineNextDeferred: Deferred<Result<Int>>? = null
      val inlineFirstCaller = launch(unconfined) {
        try {
          synchronousInlineSyncer.sync()
        } catch (_: FSyncer.ManualCancellationException) {
          inlineNextDeferred = this@runTest.async(unconfined) {
            synchronousInlineSyncer.sync()
          }
        }
      }

      synchronousInlineSyncer.cancelAndJoin()
      inlineFirstCaller.join()
      val nextDeferred = checkNotNull(inlineNextDeferred)
      assertFalse(nextDeferred.isCompleted)

      finishInlineNext.complete(Unit)
      advanceUntilIdle()
      assertEquals(2, nextDeferred.await().getOrThrow())

      // 多线程下运行中任务被 cancelAndJoin 取消时，Unconfined 等待方在 catch 中内联发起的下一轮同步同样不被取消或等待
      val started3 = CompletableDeferred<Unit>()
      val release4 = CompletableDeferred<Unit>()
      val roundCounter = AtomicInteger(0)
      val inlineSyncer = FSyncer(Dispatchers.Default) {
        val id = roundCounter.incrementAndGet()
        if (id == 1) {
          started3.complete(Unit)
          awaitCancellation()
        } else {
          release4.await()
          id
        }
      }

      val nextScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      var secondSyncDeferred: Deferred<Result<Int>>? = null
      try {
        val unconfinedCaller = nextScope.launch(Dispatchers.Unconfined) {
          try {
            inlineSyncer.sync()
          } catch (_: FSyncer.ManualCancellationException) {
            secondSyncDeferred = nextScope.async(start = CoroutineStart.UNDISPATCHED) {
              inlineSyncer.sync()
            }
          }
        }
        started3.await()

        inlineSyncer.cancelAndJoin()
        unconfinedCaller.join()
        val launchedSecond = checkNotNull(secondSyncDeferred)
        assertFalse(launchedSecond.isCompleted)

        release4.complete(Unit)
        assertEquals(2, launchedSecond.await().getOrThrow())
      } finally {
        release4.complete(Unit)
        nextScope.cancel()
      }

      // 调度器启动新协程抛异常后，cancelAndJoin 正常返回且不残留 _job 登记
      val failDispatch = AtomicBoolean(true)
      val flakyDispatcher = object : MainCoroutineDispatcher() {
        override val immediate: MainCoroutineDispatcher
          get() {
            return this
          }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
          if (failDispatch.get()) {
            throw IllegalStateException("dispatcher unavailable")
          }
          Dispatchers.Default.dispatch(context, block)
        }
      }
      val flakySyncer = FSyncer(flakyDispatcher) { "ok" }
      assertEquals("dispatcher unavailable", flakySyncer.sync().exceptionOrNull()?.message)
      assertNull(flakySyncer.readField("_job"))
      assertNull(flakySyncer.readField("_runningJob"))
      flakySyncer.cancelAndJoin()
      failDispatch.set(false)
      assertEquals("ok", flakySyncer.sync().getOrThrow())
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin respects caller cancellation while still initiating task cancellation`() {
    runTest {
      var runCount = 0
      var blockCause: Throwable? = null
      val cleanupGate1 = CompletableDeferred<Unit>()
      val cleanupGate2 = CompletableDeferred<Unit>()
      val cleanupGate3 = CompletableDeferred<Unit>()
      val events = mutableListOf<String>()
      val syncer = testSyncer {
        val id = ++runCount
        events.add("start-$id")
        try {
          awaitCancellation()
        } catch (e: CancellationException) {
          blockCause = e
          withContext(NonCancellable) {
            when (id) {
              1 -> cleanupGate1.await()
              2 -> cleanupGate2.await()
              3 -> cleanupGate3.await()
            }
            events.add("cleanup-$id")
          }
          throw e
        }
      }

      // 空闲时已取消的调用方调用 cancelAndJoin 直接返回，不触发同步
      var idleReturned = false
      val idleCaller = launch {
        currentCoroutineContext().cancel(CustomCancellationException(1))
        syncer.cancelAndJoin()
        idleReturned = true
      }
      idleCaller.join()
      assertTrue(idleCaller.isCancelled)
      assertTrue(idleReturned)
      assertEquals(0, runCount)

      // 同步运行中（以及有新 sync 排队等待清理时），已取消的调用方调用 cancelAndJoin 仍会发起取消，但不等待清理完成
      val activeWaiter1 = async { runCatching { syncer.sync() } }
      runCurrent()
      assertEquals(listOf("start-1"), events)

      val preCause = CustomCancellationException(2)
      var preThrown: Throwable? = null
      val preCancelledCaller = launch {
        currentCoroutineContext().cancel(preCause)
        preThrown = runCatching { syncer.cancelAndJoin() }.exceptionOrNull()
      }
      preCancelledCaller.join()
      assertSame(preCause, preThrown)
      assertFalse(activeWaiter1.isCompleted)
      assertTrue(blockCause is FSyncer.ManualCancellationException)

      // 旧任务仍在清理期间新发起排队 sync，已取消的调用方调用 cancelAndJoin 同样立即取消该排队 sync
      val queuedWaiter = async { runCatching { syncer.sync() } }
      runCurrent()
      assertFalse(queuedWaiter.isCompleted)

      val preCauseQueued = CustomCancellationException(21)
      var preThrownQueued: Throwable? = null
      val preCancelledQueuedCaller = launch {
        currentCoroutineContext().cancel(preCauseQueued)
        preThrownQueued = runCatching { syncer.cancelAndJoin() }.exceptionOrNull()
      }
      preCancelledQueuedCaller.join()
      runCurrent()
      assertSame(preCauseQueued, preThrownQueued)
      assertFalse(cleanupGate1.isCompleted)
      assertTrue(queuedWaiter.isCompleted)
      assertTrue(queuedWaiter.await().exceptionOrNull() is FSyncer.ManualCancellationException)

      cleanupGate1.complete(Unit)
      advanceUntilIdle()
      assertTrue(activeWaiter1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertEquals(listOf("start-1", "cleanup-1"), events)

      // 任务尚未被调度执行时，已取消的调用方调用 cancelAndJoin 同样取消该任务并抛出调用方取消原因
      val unconfined = UnconfinedTestDispatcher(testScheduler)
      var undispatchedRan = false
      val undispatchedSyncer = testSyncer {
        undispatchedRan = true
        "unexpected"
      }
      val undispatchedWaiter = async(unconfined) { runCatching { undispatchedSyncer.sync() } }
      val undispatchedCallerCause = CustomCancellationException(22)
      var undispatchedCallerThrown: Throwable? = null
      val undispatchedCanceller = launch(start = CoroutineStart.UNDISPATCHED) {
        currentCoroutineContext().cancel(undispatchedCallerCause)
        undispatchedCallerThrown = runCatching { undispatchedSyncer.cancelAndJoin() }.exceptionOrNull()
      }
      undispatchedCanceller.join()
      advanceUntilIdle()
      assertFalse(undispatchedRan)
      assertSame(undispatchedCallerCause, undispatchedCallerThrown)
      assertTrue(undispatchedWaiter.await().exceptionOrNull() is FSyncer.ManualCancellationException)

      // 等待清理期间调用方自身被取消时立即抛出调用方取消原因，已发起的取消继续生效，其他等待方不受影响
      val activeWaiter2 = async { runCatching { syncer.sync() } }
      runCurrent()

      val waitCause = CustomCancellationException(3)
      var waitThrown: Throwable? = null
      val cancelledCanceller = launch {
        waitThrown = runCatching { syncer.cancelAndJoin() }.exceptionOrNull()
      }

      val survivingCanceller = async {
        syncer.cancelAndJoin()
      }

      runCurrent()
      assertFalse(cancelledCanceller.isCompleted)
      assertFalse(survivingCanceller.isCompleted)

      cancelledCanceller.cancel(waitCause)
      runCurrent()
      assertTrue(cancelledCanceller.isCompleted)
      assertSame(waitCause, waitThrown)
      assertFalse(survivingCanceller.isCompleted)
      assertFalse(activeWaiter2.isCompleted)

      cleanupGate2.complete(Unit)
      advanceUntilIdle()
      survivingCanceller.await()
      assertTrue(activeWaiter2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "cleanup-2"), events)

      // 清理已结束但调用方在恢复前被取消时，抛出调用方的取消原因
      val callerScheduler = TestCoroutineScheduler()
      val callerDispatcher = StandardTestDispatcher(callerScheduler)
      val resumeSyncer = testSyncer {
        try {
          awaitCancellation()
        } finally {
          withContext(NonCancellable) {
            delay(100.milliseconds)
          }
        }
      }
      val resumeWaiter = async { runCatching { resumeSyncer.sync() } }
      runCurrent()

      val resumeCause = CustomCancellationException(4)
      var resumeThrown: Throwable? = null
      val delayedCanceller = CoroutineScope(callerDispatcher).launch {
        resumeThrown = runCatching { resumeSyncer.cancelAndJoin() }.exceptionOrNull()
      }
      try {
        callerScheduler.runCurrent()
        advanceUntilIdle()
        assertTrue(resumeWaiter.await().exceptionOrNull() is FSyncer.ManualCancellationException)
        assertFalse(delayedCanceller.isCompleted)

        delayedCanceller.cancel(resumeCause)
        callerScheduler.runCurrent()
        assertTrue(delayedCanceller.isCompleted)
        assertSame(resumeCause, resumeThrown)
      } finally {
        delayedCanceller.cancel()
        callerScheduler.runCurrent()
      }

      // 外层协程已取消时，在 NonCancellable 中调用 cancelAndJoin 会发起取消并等待清理彻底完成
      val activeWaiter3 = async { runCatching { syncer.sync() } }
      runCurrent()

      var nonCancellableFinished = false
      val nonCancellableCaller = launch {
        currentCoroutineContext().cancel(CustomCancellationException(5))
        withContext(NonCancellable) {
          syncer.cancelAndJoin()
          nonCancellableFinished = true
        }
      }
      runCurrent()
      assertFalse(nonCancellableFinished)
      assertFalse(activeWaiter3.isCompleted)

      cleanupGate3.complete(Unit)
      advanceUntilIdle()
      nonCancellableCaller.join()
      assertTrue(nonCancellableFinished)
      assertTrue(activeWaiter3.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertEquals(listOf("start-1", "cleanup-1", "start-2", "cleanup-2", "start-3", "cleanup-3"), events)
    }
  }

  @Test(timeout = 10_000)
  fun `test nested cancelAndJoin fails with Nested invoke and preserves task registration`() {
    runTest {
      val otherLoader = FLoader()
      val otherMutex = FMutex()
      var innerCleaned = false
      val innerSyncer = testSyncer {
        try {
          awaitCancellation()
        } finally {
          withContext(NonCancellable) {
            delay(50.milliseconds)
            innerCleaned = true
          }
        }
      }
      var mode = 0
      lateinit var syncer: FSyncer<String>
      syncer = testSyncer {
        when (++mode) {
          1 -> {
            val innerJob = async { runCatching { innerSyncer.sync() } }
            runCurrent()
            innerSyncer.cancelAndJoin()
            assertTrue(innerCleaned)
            assertTrue(innerJob.await().exceptionOrNull() is FSyncer.ManualCancellationException)
            syncer.cancelAndJoin()
            "ignored"
          }
          2 -> withContext(Dispatchers.Default) {
            syncer.cancelAndJoin()
            "ignored"
          }
          3 -> withContext(NonCancellable) {
            syncer.cancelAndJoin()
            "ignored"
          }
          4 -> otherLoader.load {
            syncer.cancelAndJoin()
            "ignored"
          }.getOrThrow()
          5 -> otherMutex.withLock {
            syncer.cancelAndJoin()
            "ignored"
          }
          6 -> {
            CoroutineScope(currentCoroutineContext()).launch {
              delay(10.milliseconds)
              syncer.cancelAndJoin()
            }
            "ignored"
          }
          else -> "ok-$mode"
        }
      }

      repeat(6) { index ->
        val err = syncer.sync().exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertFalse(err is CancellationException)
        assertEquals("Nested invoke", err?.message)
        assertEquals(index + 1, mode)
      }
      assertEquals("ok-7", syncer.sync().getOrThrow())

      // 回调被取消后在 NonCancellable 清理阶段嵌套调用 cancelAndJoin 同样抛出 Nested invoke
      var cleanupNestedErr: Throwable? = null
      lateinit var cleanupNestedSyncer: FSyncer<Int>
      cleanupNestedSyncer = testSyncer {
        try {
          awaitCancellation()
        } finally {
          withContext(NonCancellable) {
            cleanupNestedErr = runCatching { cleanupNestedSyncer.cancelAndJoin() }.exceptionOrNull()
          }
        }
      }
      val cleanupCaller = async { runCatching { cleanupNestedSyncer.sync() } }
      runCurrent()
      cleanupNestedSyncer.cancelAndJoin()
      assertTrue(cleanupCaller.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(cleanupNestedErr is IllegalStateException)
      assertEquals("Nested invoke", cleanupNestedErr?.message)

      // 继承了回调上下文但换成独立 Job 的协程，在同步结束后调用 cancelAndJoin 仍抛出 Nested invoke 且不取消后续任务
      val releaseDetached = CompletableDeferred<Unit>()
      val detachedDone = CompletableDeferred<Unit>()
      val detachedJob = Job()
      var detachedErr: Throwable? = null
      var detachedRound = 0
      lateinit var detachedSyncer: FSyncer<Int>
      detachedSyncer = testSyncer {
        val id = ++detachedRound
        if (id == 1) {
          CoroutineScope(currentCoroutineContext() + detachedJob).launch {
            releaseDetached.await()
            detachedErr = runCatching { detachedSyncer.cancelAndJoin() }.exceptionOrNull()
            detachedDone.complete(Unit)
          }
          1
        } else {
          delay(100.milliseconds)
          id
        }
      }
      try {
        assertEquals(1, detachedSyncer.sync().getOrThrow())
        val secondRound = async { detachedSyncer.sync() }
        runCurrent()
        releaseDetached.complete(Unit)
        detachedDone.await()
        assertTrue(detachedErr is IllegalStateException)
        assertEquals("Nested invoke", detachedErr?.message)
        advanceUntilIdle()
        assertEquals(2, secondRound.await().getOrThrow())
      } finally {
        releaseDetached.complete(Unit)
        detachedJob.cancel()
      }

      // 回调内捕获嵌套 cancelAndJoin 异常后不破坏当前任务登记，也不取消当前任务
      val regEvents = mutableListOf<String>()
      var nestedCaught: Throwable? = null
      var regAttempt = 0
      lateinit var regSyncer: FSyncer<String>
      regSyncer = testSyncer {
        val id = ++regAttempt
        regEvents.add("start-$id")
        if (id == 1) {
          nestedCaught = runCatching { regSyncer.cancelAndJoin() }.exceptionOrNull()
          assertTrue(currentCoroutineContext().isActive)
          try {
            awaitCancellation()
          } finally {
            regEvents.add("cancelled-1")
          }
        } else {
          "ok-$id"
        }
      }

      val w1 = launch { regSyncer.sync() }
      runCurrent()
      assertTrue(nestedCaught is IllegalStateException)
      assertEquals("Nested invoke", nestedCaught?.message)
      assertNotNull(regSyncer.readField("_task"))

      w1.cancelAndJoin()
      assertEquals("ok-2", regSyncer.sync().getOrThrow())
      assertEquals(listOf("start-1", "cancelled-1", "start-2"), regEvents)

      // 嵌套的两个不同 FSyncer 分别调用 cancelAndJoin 时双向传播 ManualCancellationException
      val innerStarted = CompletableDeferred<Unit>()
      val innerRelease = CompletableDeferred<Unit>()
      var innerFinished = false
      val innerPropagate1 = testSyncer {
        innerStarted.complete(Unit)
        innerRelease.await()
        innerFinished = true
        "inner"
      }
      var outerBlockCaught: Throwable? = null
      val outerPropagate1 = testSyncer {
        try {
          innerPropagate1.sync().getOrThrow()
        } catch (e: CancellationException) {
          outerBlockCaught = e
          withContext(NonCancellable) {
            delay(50.milliseconds)
          }
          throw e
        }
      }
      val outerWaiter1 = async { runCatching { outerPropagate1.sync() } }
      runCurrent()
      assertTrue(innerStarted.isCompleted)

      outerPropagate1.cancelAndJoin()
      assertTrue(outerWaiter1.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      assertTrue(outerBlockCaught is FSyncer.ManualCancellationException)
      assertFalse(innerFinished)

      innerRelease.complete(Unit)
      advanceUntilIdle()
      assertTrue(innerFinished)

      val innerPropagate2 = testSyncer<String> {
        try {
          awaitCancellation()
        } finally {
          withContext(NonCancellable) {
            delay(50.milliseconds)
          }
        }
      }
      val outerPropagate2 = testSyncer {
        innerPropagate2.sync().getOrThrow()
      }
      val outerWaiter2 = async { runCatching { outerPropagate2.sync() } }
      runCurrent()
      innerPropagate2.cancelAndJoin()
      advanceUntilIdle()
      assertTrue(outerWaiter2.await().exceptionOrNull() is FSyncer.ManualCancellationException)
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin reads and clears task inside lock`() {
    runTest {
      Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { cancelDispatcher ->
        val releaseCleanup = CompletableDeferred<Unit>()
        val syncer = testSyncer<Int> {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              releaseCleanup.await()
            }
          }
        }
        val lock = checkNotNull(syncer.readField("_lock"))

        val caller = async { runCatching { syncer.sync() } }
        runCurrent()
        assertNotNull(syncer.readField("_task"))

        val cancelThreadReady = CompletableDeferred<Thread>()
        val startCancel = CompletableDeferred<Unit>()
        val cancelReturned = AtomicBoolean(false)
        val cancelJob = launch(cancelDispatcher) {
          cancelThreadReady.complete(Thread.currentThread())
          startCancel.await()
          syncer.cancelAndJoin()
          cancelReturned.set(true)
        }

        try {
          val cancelThread = cancelThreadReady.await()
          synchronized(lock) {
            startCancel.complete(Unit)
            assertTrue(awaitBlocked(cancelThread) { cancelReturned.get() })
            assertFalse(cancelReturned.get())
            assertNotNull(syncer.readField("_task"))
          }

          while (cancelThread.state != Thread.State.WAITING) {
            Thread.sleep(1)
          }
          assertNull(syncer.readField("_task"))
          assertFalse(cancelReturned.get())

          releaseCleanup.complete(Unit)
          advanceUntilIdle()
          cancelJob.join()
          assertTrue(cancelReturned.get())
          assertTrue(caller.await().exceptionOrNull() is FSyncer.ManualCancellationException)
          assertNull(syncer.readField("_job"))
          assertNull(syncer.readField("_runningJob"))
        } finally {
          startCancel.complete(Unit)
          releaseCleanup.complete(Unit)
          cancelJob.cancel()
        }
      }
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelled cancelAndJoin caller releases closure and payload while cleanup is running`() {
    val cleanupStarted = CompletableDeferred<Unit>()
    val releaseCleanup = CompletableDeferred<Unit>()
    val syncer = FSyncer(Dispatchers.Default) {
      try {
        awaitCancellation()
      } finally {
        withContext(NonCancellable) {
          cleanupStarted.complete(Unit)
          releaseCleanup.await()
        }
      }
    }

    val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      val runningCaller = bgScope.async { runCatching { syncer.sync() } }
      while (syncer.readField("_runningJob") == null) {
        Thread.sleep(1)
      }

      val queue = ReferenceQueue<Any>()
      val (closureRef, payloadRef) = startAndCancelCancelAndJoinCallerCapturingReferences(
        syncer = syncer,
        cleanupStarted = cleanupStarted,
        queue = queue,
      )
      awaitReferenceCollected(closureRef, queue)
      awaitReferenceCollected(payloadRef, queue)
      assertFalse(runningCaller.isCompleted)
      assertFalse(releaseCleanup.isCompleted)

      releaseCleanup.complete(Unit)
      runBlocking {
        assertTrue(runningCaller.await().exceptionOrNull() is FSyncer.ManualCancellationException)
      }
    } finally {
      releaseCleanup.complete(Unit)
      bgScope.cancel()
      Reference.reachabilityFence(syncer)
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin releases ended queued job reference while waiting for running job cleanup`() {
    val firstStarted = CompletableDeferred<Unit>()
    val cleanupStarted = CompletableDeferred<Unit>()
    val releaseCleanup = CompletableDeferred<Unit>()
    var attempt = 0
    val syncer = FSyncer(Dispatchers.Default) {
      val id = ++attempt
      if (id == 1) {
        firstStarted.complete(Unit)
        try {
          awaitCancellation()
        } finally {
          withContext(NonCancellable) {
            cleanupStarted.complete(Unit)
            releaseCleanup.await()
          }
        }
      } else {
        "ok-$id"
      }
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      runBlocking(Dispatchers.Default) {
        val orphan = launch { syncer.sync() }
        firstStarted.await()
        orphan.cancelAndJoin()
      }

      // 旧任务卡在清理阶段（_runningJob），排队的新任务（_job）被 cancelAndJoin 取消且继续等待旧任务清理时，已结束的排队任务与调用方闭包立即释放
      val queue = ReferenceQueue<Any>()
      val (queuedJobRef, closureRef, canceller) = cancelQueuedSyncViaCancelAndJoinDuringCleanup(
        syncer = syncer,
        scope = scope,
        cleanupStarted = cleanupStarted,
        queue = queue,
      )
      awaitReferenceCollected(queuedJobRef, queue)
      awaitReferenceCollected(closureRef, queue)
      assertFalse(canceller.isCompleted)
      assertFalse(releaseCleanup.isCompleted)

      releaseCleanup.complete(Unit)
      runBlocking(Dispatchers.Default) {
        canceller.join()
        assertEquals("ok-2", syncer.sync().getOrThrow())
      }
    } finally {
      releaseCleanup.complete(Unit)
      scope.cancel()
      Reference.reachabilityFence(syncer)
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin after restart releases ended queued job reference while waiting for running job cleanup`() {
    verifyRestartedQueuedJobReleasedDuringCleanup(dispatcher = Dispatchers.Default, useCancelAndJoin = true)
    verifyRestartedQueuedJobReleasedDuringCleanup(dispatcher = Dispatchers.Unconfined, useCancelAndJoin = true)
  }

  @Test(timeout = 10_000)
  fun `test cancel after restart releases ended queued job reference while running job cleanup continues`() {
    verifyRestartedQueuedJobReleasedDuringCleanup(dispatcher = Dispatchers.Default, useCancelAndJoin = false)
    verifyRestartedQueuedJobReleasedDuringCleanup(dispatcher = Dispatchers.Unconfined, useCancelAndJoin = false)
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

  private fun assertReleased(syncer: FSyncer<Any>, block: suspend CoroutineScope.() -> Any) {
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
    block: suspend CoroutineScope.() -> Any,
  ): WeakReference<Any> {
    var reference: WeakReference<Any>? = null
    runBlocking(Dispatchers.Default) {
      reference = WeakReference(block(), queue)
    }
    Reference.reachabilityFence(syncer)
    return checkNotNull(reference)
  }
}

private class PayloadCancellationException(val payload: Any) : CancellationException("payload cancel")

private fun <T> TestScope.testSyncer(block: suspend () -> T): FSyncer<T> {
  return FSyncer(StandardTestDispatcher(testScheduler), block)
}

private fun cancelQueuedCallerCapturingReferences(
  syncer: FSyncer<String>,
  cleanupStarted: CompletableDeferred<Unit>,
  queue: ReferenceQueue<Any>,
  useManualCancel: Boolean,
): Pair<WeakReference<Any>, WeakReference<Any>?> {
  var closureRef: WeakReference<Any>? = null
  var payloadRef: WeakReference<Any>? = null
  runBlocking(Dispatchers.Default) {
    val capture = Any()
    closureRef = WeakReference(capture, queue)
    val caller = launch(start = CoroutineStart.UNDISPATCHED) {
      try {
        runCatching { syncer.sync() }
      } finally {
        Reference.reachabilityFence(capture)
      }
    }
    cleanupStarted.await()
    assertFalse(caller.isCompleted)
    if (useManualCancel) {
      syncer.cancel()
      caller.join()
    } else {
      val payload = Any()
      payloadRef = WeakReference(payload, queue)
      caller.cancel(PayloadCancellationException(payload))
      caller.join()
    }
  }
  return checkNotNull(closureRef) to payloadRef
}

private fun startAndCancelCancelAndJoinCallerCapturingReferences(
  syncer: FSyncer<String>,
  cleanupStarted: CompletableDeferred<Unit>,
  queue: ReferenceQueue<Any>,
): Pair<WeakReference<Any>, WeakReference<Any>> {
  return runBlocking(Dispatchers.Default) {
    val capture = Any()
    val payload = Any()
    val closureRef = WeakReference(capture, queue)
    val payloadRef = WeakReference(payload, queue)
    val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
      try {
        syncer.cancelAndJoin()
      } finally {
        Reference.reachabilityFence(capture)
      }
    }
    cleanupStarted.await()
    assertFalse(canceller.isCompleted)
    canceller.cancel(PayloadCancellationException(payload))
    canceller.join()
    closureRef to payloadRef
  }
}

private fun cancelQueuedSyncViaCancelAndJoinDuringCleanup(
  syncer: FSyncer<String>,
  scope: CoroutineScope,
  cleanupStarted: CompletableDeferred<Unit>,
  queue: ReferenceQueue<Any>,
): Triple<WeakReference<Any>, WeakReference<Any>, Job> {
  return runBlocking(Dispatchers.Default) {
    val capture = Any()
    val closureRef = WeakReference(capture, queue)
    val queuedCaller = launch(start = CoroutineStart.UNDISPATCHED) {
      try {
        runCatching { syncer.sync() }
      } finally {
        Reference.reachabilityFence(capture)
      }
    }
    cleanupStarted.await()
    assertFalse(queuedCaller.isCompleted)
    assertNotSame(syncer.readField("_runningJob"), syncer.readField("_job"))
    val queuedJobRef = WeakReference(checkNotNull(syncer.readField("_job")), queue)

    val canceller = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
      syncer.cancelAndJoin()
    }
    assertFalse(canceller.isCompleted)

    queuedCaller.join()
    while (syncer.readField("_job") != null) {
      yield()
    }
    Triple(queuedJobRef, closureRef, canceller)
  }
}

private data class RestartCancelRefs(
  val restartedJobRef: WeakReference<Any>,
  val firstClosureRef: WeakReference<Any>,
  val restartClosureRef: WeakReference<Any>,
  val canceller: Job?,
)

private fun verifyRestartedQueuedJobReleasedDuringCleanup(
  dispatcher: CoroutineDispatcher,
  useCancelAndJoin: Boolean,
) {
  val firstStarted = CompletableDeferred<Unit>()
  val cleanupStarted = CompletableDeferred<Unit>()
  val releaseCleanup = CompletableDeferred<Unit>()
  var attempt = 0
  val syncer = FSyncer(dispatcher) {
    val id = ++attempt
    if (id == 1) {
      firstStarted.complete(Unit)
      try {
        awaitCancellation()
      } finally {
        withContext(NonCancellable) {
          cleanupStarted.complete(Unit)
          releaseCleanup.await()
        }
      }
    } else {
      "ok-$id"
    }
  }

  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  try {
    val queue = ReferenceQueue<Any>()
    val (restartedJobRef, firstClosureRef, restartClosureRef, canceller) = cancelRestartedQueuedSyncDuringCleanup(
      syncer = syncer,
      scope = scope,
      firstStarted = firstStarted,
      cleanupStarted = cleanupStarted,
      useCancelAndJoin = useCancelAndJoin,
      queue = queue,
    )
    awaitReferenceCollected(restartedJobRef, queue)
    awaitReferenceCollected(firstClosureRef, queue)
    awaitReferenceCollected(restartClosureRef, queue)
    canceller?.also { assertFalse(it.isCompleted) }
    assertFalse(releaseCleanup.isCompleted)

    releaseCleanup.complete(Unit)
    runBlocking(Dispatchers.Default) {
      canceller?.join()
      assertEquals("ok-2", syncer.sync().getOrThrow())
    }
  } finally {
    releaseCleanup.complete(Unit)
    scope.cancel()
    Reference.reachabilityFence(syncer)
  }
}

private fun cancelRestartedQueuedSyncDuringCleanup(
  syncer: FSyncer<String>,
  scope: CoroutineScope,
  firstStarted: CompletableDeferred<Unit>,
  cleanupStarted: CompletableDeferred<Unit>,
  useCancelAndJoin: Boolean,
  queue: ReferenceQueue<Any>,
): RestartCancelRefs {
  return runBlocking(Dispatchers.Default) {
    val firstCapture = Any()
    val restartCapture = Any()
    val firstClosureRef = WeakReference(firstCapture, queue)
    val restartClosureRef = WeakReference(restartCapture, queue)

    val firstCaller = launch(start = CoroutineStart.UNDISPATCHED) {
      try {
        runCatching { syncer.sync() }
      } finally {
        Reference.reachabilityFence(firstCapture)
      }
    }
    firstStarted.await()
    val sharedTask = checkNotNull(syncer.readField("_task"))

    val restartCaller = launch(start = CoroutineStart.UNDISPATCHED) {
      try {
        runCatching { syncer.sync(restart = true) }
      } finally {
        Reference.reachabilityFence(restartCapture)
      }
    }
    cleanupStarted.await()
    assertSame(sharedTask, syncer.readField("_task"))
    assertFalse(firstCaller.isCompleted)
    assertFalse(restartCaller.isCompleted)
    assertNotSame(syncer.readField("_runningJob"), syncer.readField("_job"))
    val restartedJobRef = WeakReference(checkNotNull(syncer.readField("_job")), queue)

    val canceller = if (useCancelAndJoin) {
      scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        syncer.cancelAndJoin()
      }.also {
        assertFalse(it.isCompleted)
      }
    } else {
      syncer.cancel()
      null
    }

    firstCaller.join()
    restartCaller.join()
    while (syncer.readField("_job") != null) {
      yield()
    }
    RestartCancelRefs(
      restartedJobRef = restartedJobRef,
      firstClosureRef = firstClosureRef,
      restartClosureRef = restartClosureRef,
      canceller = canceller,
    )
  }
}

private fun awaitReferenceCollected(reference: WeakReference<Any>, queue: ReferenceQueue<Any>) {
  if (reference.get() == null) return
  val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
  do {
    System.gc()
    if (queue.remove(50) === reference || reference.get() == null) return
  } while (System.nanoTime() < deadline)
  assertNull(reference.get())
}

private fun awaitBlocked(thread: Thread, passed: () -> Boolean): Boolean {
  val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
  while (System.nanoTime() < deadline) {
    if (passed()) return false
    if (thread.state == Thread.State.BLOCKED) return true
    Thread.sleep(1)
  }
  return false
}

private fun Any.readField(name: String): Any? {
  return javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(this)
}

private fun Any.writeField(name: String, value: Any?) {
  javaClass.getDeclaredField(name).also { it.isAccessible = true }.set(this, value)
}
