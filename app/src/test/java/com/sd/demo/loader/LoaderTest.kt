package com.sd.demo.loader

import app.cash.turbine.test
import com.sd.lib.loader.FLoader
import com.sd.lib.loader.safeRunCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class LoaderTest {

  // 带业务字段的异常，用于验证类型和数据原样保留
  private class BusinessException(val code: Int) : RuntimeException("business error: $code")

  // 自定义取消原因，用于验证原始异常实例
  private class CustomCancellationException(val code: Int = 1) : CancellationException("custom cause")

  @Test
  fun `test load when success`() = runTest {
    val loader = FLoader()
    loader.load {
      assertEquals(true, loader.isBusyFlow.value)
      1
    }.also { result ->
      assertEquals(1, result.getOrThrow())
    }
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when error in block`() = runTest {
    val loader = FLoader()
    val cause = BusinessException(1)
    loader.load {
      assertEquals(true, loader.isBusyFlow.value)
      throw cause
    }.also { result ->
      assertSame(cause, result.exceptionOrNull())
    }
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when error in child coroutine`() = runTest {
    val loader = FLoader()
    val cause = BusinessException(2)
    val job = async {
      loader.load {
        CoroutineScope(currentCoroutineContext()).launch {
          delay(100)
          throw cause
        }
        1
      }
    }.also {
      runCurrent()
    }

    // onLoad 已返回，但子协程未结束，加载尚未结束
    assertEquals(true, loader.isBusyFlow.value)
    assertEquals(false, job.isCompleted)

    // 子协程的普通异常包装为 Result.failure，不会直接抛出
    assertSame(cause, job.await().exceptionOrNull())
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when result is null`() = runTest {
    val loader = FLoader()
    assertNull(loader.load<String?> { null }.getOrThrow())
    assertNull(loader.tryLoad<String?> { null }.getOrThrow())
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when withTimeoutOrNull in block`() = runTest {
    val loader = FLoader()
    val job = async {
      loader.load {
        withTimeoutOrNull(100) { delay(Long.MAX_VALUE) }
      }
    }.also {
      runCurrent()
    }

    advanceUntilIdle()
    // 超时返回 null 并包装为 Result.success，不像 withTimeout 那样抛出异常
    assertNull(job.await().getOrThrow())
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when loading`() = runTest {
    val loader = FLoader()
    var container = ""

    val job = launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          container += "1"
        }
      }
    }.also {
      runCurrent()
    }

    loader.load {
      assertEquals(true, loader.isBusyFlow.value)
      assertEquals("1", container)
      assertEquals(true, job.isCancelled)
      assertEquals(true, job.isCompleted)
      2
    }.also { result ->
      assertEquals(2, result.getOrThrow())
    }
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when cancelled by new load`() = runTest {
    val loader = FLoader()
    var exceptionInBlock: Throwable? = null

    val job = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } catch (e: CancellationException) {
            exceptionInBlock = e
            throw e
          }
        }
      }.exceptionOrNull()
    }.also {
      runCurrent()
    }

    loader.load { }.getOrThrow()
    // onLoad 和调用方都收到 ReplacedCancellationException
    assertEquals(true, exceptionInBlock is FLoader.ReplacedCancellationException)
    assertEquals("Cancelled by new load", exceptionInBlock?.message)
    job.await().also { cause ->
      assertEquals(true, cause is FLoader.ReplacedCancellationException)
      assertEquals("Cancelled by new load", cause?.message)
    }
  }

  @Test
  fun `test load when cancelled by cancelAndJoin`() = runTest {
    val loader = FLoader()
    var exceptionInBlock: Throwable? = null

    val job = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } catch (e: CancellationException) {
            exceptionInBlock = e
            throw e
          }
        }
      }.exceptionOrNull()
    }.also {
      runCurrent()
    }

    loader.cancelAndJoin()
    // onLoad 和调用方都收到 ManualCancellationException
    assertEquals(true, exceptionInBlock is FLoader.ManualCancellationException)
    assertEquals("Cancelled manually", exceptionInBlock?.message)
    job.await().also { cause ->
      assertEquals(true, cause is FLoader.ManualCancellationException)
      assertEquals("Cancelled manually", cause?.message)
    }
  }

  @Test
  fun `test load when cancelled by cancelAndJoin after replaced`() = runTest {
    val loader = FLoader()
    val releaseCleanup = CompletableDeferred<Unit>()
    var exceptionInBlock: Throwable? = null
    val firstJob = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } catch (e: CancellationException) {
            exceptionInBlock = e
            throw e
          } finally {
            withContext(NonCancellable) { releaseCleanup.await() }
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      val queuedJob = async {
        runCatching { loader.load { 2 } }.exceptionOrNull()
      }.also { runCurrent() }
      assertTrue(exceptionInBlock is FLoader.ReplacedCancellationException)

      val cancelJob = launch { loader.cancelAndJoin() }.also { runCurrent() }
      assertTrue(queuedJob.await() is FLoader.ManualCancellationException)
      assertEquals(false, firstJob.isCompleted)

      releaseCleanup.complete(Unit)
      cancelJob.join()
      // 先被替换再被 cancelAndJoin 取消的加载保留最先的取消原因
      assertTrue(exceptionInBlock is FLoader.ReplacedCancellationException)
      assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
    }
  }

  @Test
  fun `test load when caller cancelled after replaced`() = runTest {
    checkCallerCancelledAfterCancelled(replace = true)
  }

  @Test
  fun `test load when caller cancelled after cancelAndJoin`() = runTest {
    checkCallerCancelledAfterCancelled(replace = false)
  }

  @Test
  fun `test load when throw other CancellationException after replaced`() = runTest {
    checkOtherCancellationAfterCancelled(replace = true)
  }

  @Test
  fun `test load when throw other CancellationException after cancelAndJoin`() = runTest {
    checkOtherCancellationAfterCancelled(replace = false)
  }

  @Test
  fun `test load when throw other CancellationException after caller cancelled`() = runTest {
    val loader = FLoader()
    val cause = CustomCancellationException()
    var exceptionInBlock: Throwable? = null
    var loadException: Throwable? = null
    val job = launch {
      loadException = runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } catch (e: CancellationException) {
            exceptionInBlock = e
            throw CustomCancellationException(2)
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    job.cancel(cause)
    job.join()

    // 调用方取消后 onLoad 抛出其他取消异常，仍保留调用方的取消原因
    assertSame(cause, exceptionInBlock)
    assertSame(cause, loadException)
    assertEquals(true, job.isCancelled)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
  }

  @Test
  fun `test load when timeout in cleanup after caller timeout`() = runTest {
    checkTimeoutInCleanupAfterCallerTimeout(useTryLoad = false)
  }

  @Test
  fun `test tryLoad when timeout in cleanup after caller timeout`() = runTest {
    checkTimeoutInCleanupAfterCallerTimeout(useTryLoad = true)
  }

  @Test
  fun `test load when cancel`() = runTest {
    val loader = FLoader()
    var container = ""
    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          container += "1"
        }
      }
    }.also { job ->
      runCurrent()
      loader.cancelAndJoin()
      assertEquals(true, job.isCancelled)
      assertEquals(true, job.isCompleted)
      assertEquals("1", container)
      assertEquals(false, loader.isBusyFlow.value)
    }
  }

  @Test
  fun `test load when throw CancellationException in block`() = runTest {
    val loader = FLoader()
    var loadingInBlock = false
    launch {
      loader.load {
        loadingInBlock = loader.isBusyFlow.value
        throw CancellationException()
      }
    }.also { job ->
      runCurrent()
      assertEquals(true, loadingInBlock)
      assertEquals(true, job.isCancelled)
      assertEquals(true, job.isCompleted)
      assertEquals(false, loader.isBusyFlow.value)
    }
  }

  @Test
  fun `test load when throw custom CancellationException in block`() = runTest {
    val loader = FLoader()
    val cause = CustomCancellationException()
    val exception = runCatching { loader.load { throw cause } }.exceptionOrNull()

    assertSame(cause, exception)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test tryLoad when throw custom CancellationException in block`() = runTest {
    val loader = FLoader()
    val cause = CustomCancellationException()
    val exception = runCatching { loader.tryLoad { throw cause } }.exceptionOrNull()

    assertSame(cause, exception)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when cancel in block`() = runTest {
    val loader = FLoader()
    launch {
      loader.load {
        currentCoroutineContext().cancel()
      }
    }.also { job ->
      runCurrent()
      assertEquals(true, job.isCancelled)
      assertEquals(true, job.isCompleted)
      assertEquals(false, loader.isBusyFlow.value)
    }
  }

  @Test
  fun `test load when error after cancel`() = runTest {
    val loader = FLoader()
    val job = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } catch (_: CancellationException) {
            error("error after cancel")
          }
        }
      }.exceptionOrNull()
    }.also {
      runCurrent()
    }

    loader.cancelAndJoin()
    // 取消后 onLoad 抛出的普通异常不能作为 Result 返回
    assertEquals(true, job.await() is FLoader.ManualCancellationException)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when error after replaced`() = runTest {
    val loader = FLoader()
    val job = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } catch (_: CancellationException) {
            error("error after replaced")
          }
        }
      }.exceptionOrNull()
    }.also {
      runCurrent()
    }

    loader.load { 2 }.also { assertEquals(2, it.getOrThrow()) }
    // 被替换后 onLoad 抛出的普通异常不能作为 Result 返回
    assertEquals(true, job.await() is FLoader.ReplacedCancellationException)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when caller cancelled with custom cause`() = runTest {
    val loader = FLoader()
    val cause = CustomCancellationException()
    var thrown: Throwable? = null

    launch {
      try {
        loader.load { delay(Long.MAX_VALUE) }
      } catch (e: CancellationException) {
        thrown = e
      }
    }.also { job ->
      runCurrent()
      job.cancel(cause)
      runCurrent()
    }

    // 调用方的取消原因原样传播，不被替换为其他取消异常
    assertEquals(true, thrown === cause)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test tryLoad when caller cancelled with custom cause`() = runTest {
    val loader = FLoader()
    val cause = CustomCancellationException()
    var thrown: Throwable? = null

    launch {
      try {
        loader.tryLoad { delay(Long.MAX_VALUE) }
      } catch (e: CancellationException) {
        thrown = e
      }
    }.also { job ->
      runCurrent()
      job.cancel(cause)
      runCurrent()
    }

    assertEquals(true, thrown === cause)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when withTimeout in block`() = runTest {
    val loader = FLoader()
    val job = async {
      runCatching {
        loader.load {
          withTimeout(100) { delay(Long.MAX_VALUE) }
        }
      }.exceptionOrNull()
    }.also {
      runCurrent()
    }

    advanceUntilIdle()
    // TimeoutCancellationException 原样抛出，不包装为 Result.failure
    assertEquals(true, job.await() is TimeoutCancellationException)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test tryLoad when withTimeout in block`() = runTest {
    val loader = FLoader()
    val job = async {
      runCatching {
        loader.tryLoad {
          withTimeout(100) { delay(Long.MAX_VALUE) }
        }
      }.exceptionOrNull()
    }.also {
      runCurrent()
    }

    advanceUntilIdle()
    assertEquals(true, job.await() is TimeoutCancellationException)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test cancelAndJoin in block`() = runTest {
    val loader = FLoader()
    loader.load {
      loader.cancelAndJoin()
    }.also { result ->
      // block 内嵌套调用 cancelAndJoin 会被拦截，避免自 join 死锁
      assertEquals(true, result.exceptionOrNull() is IllegalStateException)
      assertEquals("Nested invoke", result.exceptionOrNull()!!.message)
    }
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin in block with NonCancellable`() = runTest {
    val loader = FLoader()
    // 即使用 NonCancellable 包裹，也不会死锁，而是抛出 Nested invoke
    loader.load {
      withContext(NonCancellable) {
        loader.cancelAndJoin()
      }
    }.also { result ->
      assertEquals(true, result.exceptionOrNull() is IllegalStateException)
      assertEquals("Nested invoke", result.exceptionOrNull()!!.message)
    }
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test isBusyFlow`() = runTest {
    val loader = FLoader()
    loader.isBusyFlow.test {
      loader.load {}
      assertEquals(false, awaitItem())
      assertEquals(true, awaitItem())
      assertEquals(false, awaitItem())
    }
  }

  @Test
  fun `test isBusyFlow when error in block`() = runTest {
    val loader = FLoader()
    val cause = BusinessException(5)
    loader.isBusyFlow.test {
      assertSame(cause, loader.load { throw cause }.exceptionOrNull())
      // 普通异常包装为 Result.failure 后状态序列与成功时一致
      assertEquals(false, awaitItem())
      assertEquals(true, awaitItem())
      assertEquals(false, awaitItem())
    }
  }

  @Test
  fun `test isBusyFlow when Reload`() = runTest {
    val loader = FLoader()
    loader.isBusyFlow.test {
      launch {
        loader.load { delay(Long.MAX_VALUE) }
      }.also {
        runCurrent()
        loader.load { }
      }
      // 重新加载期间一直繁忙，不会短暂变为 false
      assertEquals(false, awaitItem())
      assertEquals(true, awaitItem())
      assertEquals(false, awaitItem())
    }
  }

  @Test
  fun `test isBusyFlow when cancel`() = runTest {
    val loader = FLoader()
    loader.isBusyFlow.test {
      launch {
        loader.load { delay(Long.MAX_VALUE) }
      }.also {
        runCurrent()
        loader.cancelAndJoin()
      }
      assertEquals(false, awaitItem())
      assertEquals(true, awaitItem())
      assertEquals(false, awaitItem())
    }
  }

  @Test
  fun `test isBusyFlow when tryLoad replaced by load`() = runTest {
    val loader = FLoader()
    loader.isBusyFlow.test {
      launch {
        loader.tryLoad { delay(Long.MAX_VALUE) }
      }.also {
        runCurrent()
        loader.load { }
      }
      // tryLoad 发起的加载被替换时，状态流与 load 被替换时一致
      assertEquals(false, awaitItem())
      assertEquals(true, awaitItem())
      assertEquals(false, awaitItem())
    }
  }

  @Test
  fun `test isBusyFlow when queued load replaced`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    loader.isBusyFlow.test {
      launch {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } finally {
            withContext(NonCancellable) { delay(1000) }
          }
        }
      }.also { runCurrent() }
      val queued = async {
        runCatching { loader.load { container.add("queued") } }.exceptionOrNull()
      }.also { runCurrent() }
      loader.load { container.add("latest") }.getOrThrow()
      assertTrue(queued.await() is FLoader.ReplacedCancellationException)

      // 排队和替换期间一直繁忙，状态流中没有多余的翻转
      assertEquals(false, awaitItem())
      assertEquals(true, awaitItem())
      assertEquals(false, awaitItem())
      assertEquals(listOf("latest"), container)
    }
  }

  @Test
  fun `test tryLoad`() = runTest {
    val loader = FLoader()

    val job = launch {
      loader.load { delay(Long.MAX_VALUE) }
    }.also {
      runCurrent()
    }

    runCatching { loader.tryLoad { 1 } }.also { result ->
      assertEquals(true, result.exceptionOrNull() is FLoader.BusyCancellationException)
      assertEquals("Loader is busy", result.exceptionOrNull()?.message)
    }
    assertEquals(true, loader.isBusyFlow.value)

    job.cancelAndJoin()

    loader.tryLoad { 2 }.also { result ->
      assertEquals(2, result.getOrThrow())
    }
  }

  @Test
  fun `test tryLoad when busy does not cancel caller`() = runTest {
    val loader = FLoader()
    val job = launch {
      loader.load { delay(Long.MAX_VALUE) }
    }.also {
      runCurrent()
    }

    val cause = runCatching { loader.tryLoad { 1 } }.exceptionOrNull()
    // 忙异常只从 tryLoad 抛出，捕获后调用方协程仍处于活动状态
    assertTrue(cause is FLoader.BusyCancellationException)
    assertEquals(true, currentCoroutineContext().isActive)
    assertEquals(true, loader.isBusyFlow.value)

    job.cancelAndJoin()
    assertEquals(2, loader.tryLoad { 2 }.getOrThrow())
  }

  @Test
  fun `test isBusy`() = runTest {
    val loader = FLoader()
    assertEquals(false, loader.isBusy())

    // 回调内自己就是尚未结束的加载
    assertEquals(true, loader.load { loader.isBusy() }.getOrThrow())
    assertEquals(false, loader.isBusy())
    assertEquals(true, loader.tryLoad { loader.isBusy() }.getOrThrow())
    assertEquals(false, loader.isBusy())

    val job = launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
        }
      }
    }.also { runCurrent() }
    assertEquals(true, loader.isBusy())

    // 取消后仍在清理，仍算繁忙
    job.cancel()
    runCurrent()
    assertEquals(false, job.isCompleted)
    assertEquals(true, loader.isBusy())

    job.join()
    assertEquals(false, loader.isBusy())
  }

  @Test(timeout = 10_000)
  fun `test isBusy when queued load not resumed after previous finished`() = runTest {
    val loader = FLoader()
    val queuedScheduler = TestCoroutineScheduler()
    val queuedDispatcher = StandardTestDispatcher(queuedScheduler)
    val firstJob = async {
      runCatching { loader.load { delay(Long.MAX_VALUE) } }.exceptionOrNull()
    }.also { runCurrent() }

    // 使用独立调度器，让排队任务在旧任务结束后停在恢复前
    val queuedJob = async(queuedDispatcher + queuedScheduler) { loader.load { 2 }.getOrThrow() }
    try {
      queuedScheduler.runCurrent()
      runCurrent()
      assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)
      assertEquals(false, queuedJob.isCompleted)

      // 没有加载在执行，但排队加载尚未结束，仍算繁忙
      assertEquals(true, loader.isBusyFlow.value)
      assertEquals(true, loader.isBusy())
      assertTrue(runCatching { loader.tryLoad { 3 } }.exceptionOrNull() is FLoader.BusyCancellationException)

      queuedScheduler.runCurrent()
      assertEquals(2, queuedJob.await())
      assertEquals(false, loader.isBusy())
    } finally {
      queuedScheduler.runCurrent()
      runCurrent()
    }
  }

  @Test(timeout = 10_000)
  fun `test isBusy is false after load completed before isBusyFlow synced`() = runTest {
    Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { loadDispatcher ->
      val loader = FLoader()
      val mutator = loader.readField("_mutator")
      val entered = CompletableDeferred<Unit>()
      val finishLoad = CompletableDeferred<Unit>()
      val loadJob = async(loadDispatcher) {
        loader.load {
          entered.complete(Unit)
          finishLoad.await()
          1
        }.getOrThrow()
      }
      try {
        entered.await()

        // 持有登记的锁再让加载结束：任务已完成，清空登记和同步状态流被锁挡住
        synchronized(mutator.readField("_lock")) {
          val job = mutator.readField("_job") as Job
          finishLoad.complete(Unit)
          while (!job.isCompleted) Thread.sleep(1)

          // isBusy 看任务是否完成，不经过尚未同步的状态流
          assertEquals(true, loader.isBusyFlow.value)
          assertEquals(false, loader.isBusy())

          // tryLoad 的判忙与 isBusy 一致：登记尚未清空、状态流仍为 true 时也不判忙；锁可重入，在持锁线程上调用
          assertSame(job, mutator.readField("_job"))
          assertEquals(2, runBlocking { loader.tryLoad { 2 } }.getOrThrow())
        }

        assertEquals(1, loadJob.await())
        assertEquals(false, loader.isBusyFlow.value)
      } finally {
        finishLoad.complete(Unit)
      }
    }
  }

  @Test
  fun `test nested load`() = runTest {
    val loader = FLoader()
    val list = mutableListOf<String>()

    loader.load {
      runCatching {
        loader.load { }
      }.also {
        assertEquals(true, it.exceptionOrNull() is IllegalStateException)
        assertEquals("Nested invoke", it.exceptionOrNull()!!.message)
        list.add("1")
      }
      list.add("2")
    }.getOrThrow()

    assertEquals(listOf("1", "2"), list)
  }

  @Test
  fun `test nested load across dispatchers`() = runTest {
    val loader = FLoader()
    var nestedEntered = false

    val result = loader.load {
      withContext(Dispatchers.Default) {
        loader.load { nestedEntered = true }.getOrThrow()
      }
    }

    assertTrue(result.exceptionOrNull() is IllegalStateException)
    assertEquals("Nested invoke", result.exceptionOrNull()?.message)
    assertEquals(false, nestedEntered)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test
  fun `test nested tryLoad`() = runTest {
    val loader = FLoader()

    loader.load {
      runCatching {
        loader.tryLoad { }
      }.also {
        assertEquals(true, it.exceptionOrNull() is IllegalStateException)
        assertEquals("Nested invoke", it.exceptionOrNull()!!.message)
      }
    }.getOrThrow()
  }

  @Test
  fun `test nested load with other loader`() = runTest {
    val loader = FLoader()
    val otherLoader = FLoader()

    loader.load {
      otherLoader.load {
        runCatching {
          loader.load { }
        }.also {
          assertEquals(true, it.exceptionOrNull() is IllegalStateException)
          assertEquals("Nested invoke", it.exceptionOrNull()!!.message)
        }
      }.getOrThrow()
    }.getOrThrow()
  }

  @Test
  fun `test nested load in child coroutine`() = runTest {
    val loader = FLoader()
    // 子协程继承上下文，嵌套调用同样会被检测
    loader.load {
      coroutineScope {
        launch { loader.load { } }
      }
    }.also { result ->
      assertEquals(true, result.exceptionOrNull() is IllegalStateException)
      assertEquals("Nested invoke", result.exceptionOrNull()!!.message)
    }
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test(timeout = 10_000)
  fun `test nested load in new root scope replaces outer load`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    // 独立的根 scope 不继承上下文，嵌套检测失效，内层 load 会替换外层而不是死锁
    val rootScope = CoroutineScope(StandardTestDispatcher(testScheduler))

    try {
      val exception = runCatching {
        loader.load {
          container.add("outer-started")
          rootScope.async { loader.load { container.add("inner-load") }.getOrThrow() }.await()
          container.add("outer-returned")
        }
      }.exceptionOrNull()
      advanceUntilIdle()

      assertTrue(exception is FLoader.ReplacedCancellationException)
      assertEquals(listOf("outer-started", "inner-load"), container)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
    } finally {
      rootScope.cancel()
    }
  }

  @Test(timeout = 10_000)
  fun `test nested tryLoad in new root scope throws busy from outer load`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    // 独立的根 scope 不继承上下文，嵌套检测失效，内层 tryLoad 立即判忙而不是死锁
    val rootScope = CoroutineScope(StandardTestDispatcher(testScheduler))

    try {
      val exception = runCatching {
        loader.load {
          container.add("outer-started")
          rootScope.async { loader.tryLoad { container.add("inner-load") }.getOrThrow() }.await()
          container.add("outer-returned")
        }
      }.exceptionOrNull()

      // 忙异常是取消异常，从外层 onLoad 穿透后由外层 load 原样抛出
      assertTrue(exception is FLoader.BusyCancellationException)
      assertEquals(listOf("outer-started"), container)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
    } finally {
      rootScope.cancel()
    }
  }

  @Test(timeout = 10_000)
  fun `test nested cancelAndJoin in new root scope cancels outer load`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    // 独立的根 scope 不继承上下文，嵌套检测失效，内层 cancelAndJoin 会取消外层而不是死锁
    val rootScope = CoroutineScope(StandardTestDispatcher(testScheduler))

    try {
      val exception = runCatching {
        loader.load {
          container.add("outer-started")
          rootScope.async {
            loader.cancelAndJoin()
            container.add("inner-cancel-finished")
          }.await()
          container.add("outer-returned")
        }
      }.exceptionOrNull()
      advanceUntilIdle()

      // 外层等待内层时被取消，内层 cancelAndJoin 等外层结束后才返回
      assertTrue(exception is FLoader.ManualCancellationException)
      assertEquals(listOf("outer-started", "inner-cancel-finished"), container)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
    } finally {
      rootScope.cancel()
    }
  }

  @Test
  fun `test nested call from detached coroutine with inherited context after load finished`() = runTest {
    val loader = FLoader()
    val release = CompletableDeferred<Unit>()
    val detachedJob = Job()
    val causes = mutableListOf<Throwable?>()

    try {
      val result = loader.load {
        // 继承当前上下文但换成独立 Job 的协程不挂在加载上，却带着嵌套标记
        CoroutineScope(currentCoroutineContext() + detachedJob).launch {
          release.await()
          causes.add(runCatching { loader.load { } }.exceptionOrNull())
          causes.add(runCatching { loader.tryLoad { } }.exceptionOrNull())
          causes.add(runCatching { loader.cancelAndJoin() }.exceptionOrNull())
        }
        1
      }
      assertEquals(1, result.getOrThrow())
      assertEquals(false, loader.isBusyFlow.value)

      // 外层加载已结束，这些调用仍被判为嵌套
      release.complete(Unit)
      runCurrent()
      assertEquals(3, causes.size)
      causes.forEach { cause ->
        assertTrue(cause is IllegalStateException)
        assertEquals("Nested invoke", cause?.message)
      }
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(2, loader.tryLoad { 2 }.getOrThrow())
    } finally {
      release.complete(Unit)
      detachedJob.cancel()
    }
  }

  @Test
  fun `test load other loader in block`() = runTest {
    val loader = FLoader()
    val otherLoader = FLoader()

    loader.load {
      otherLoader.load { 1 }
    }.also { result ->
      assertEquals(1, result.getOrThrow().getOrThrow())
    }
  }

  @Test
  fun `test cancelAndJoin other loader in block waits for cleanup`() = runTest {
    val loader = FLoader()
    val otherLoader = FLoader()
    val cleanupStarted = CompletableDeferred<Unit>()
    val releaseCleanup = CompletableDeferred<Unit>()
    val container = mutableListOf<String>()
    val otherJob = async {
      runCatching {
        otherLoader.load {
          try {
            delay(Long.MAX_VALUE)
          } finally {
            withContext(NonCancellable) {
              cleanupStarted.complete(Unit)
              releaseCleanup.await()
            }
            container.add("other-cleaned")
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      val loading = async {
        loader.load {
          container.add("outer-started")
          otherLoader.cancelAndJoin()
          container.add("outer-resumed")
          2
        }
      }.also { runCurrent() }

      assertEquals(true, cleanupStarted.isCompleted)
      assertEquals(false, otherJob.isCompleted)
      assertEquals(false, loading.isCompleted)
      assertEquals(true, otherLoader.isBusyFlow.value)
      assertEquals(true, loader.isBusyFlow.value)
      assertEquals(listOf("outer-started"), container)

      releaseCleanup.complete(Unit)
      assertEquals(2, loading.await().getOrThrow())
      assertTrue(otherJob.await() is FLoader.ManualCancellationException)
      assertEquals(listOf("outer-started", "other-cleaned", "outer-resumed"), container)
      assertEquals(false, otherLoader.isBusyFlow.value)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(3, otherLoader.tryLoad { 3 }.getOrThrow())
      assertEquals(4, loader.tryLoad { 4 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
      otherJob.cancelAndJoin()
    }
  }

  @Test
  fun `test load other loader in block when cancelled by cancelAndJoin`() = runTest {
    val loader = FLoader()
    val otherLoader = FLoader()
    var otherException: Throwable? = null

    launch {
      loader.load {
        try {
          otherLoader.load { delay(Long.MAX_VALUE) }
        } catch (e: CancellationException) {
          otherException = e
          throw e
        }
      }
    }.also {
      runCurrent()
    }

    loader.cancelAndJoin()
    // 取消原因会传给内层，内层抛出的是外层的 ManualCancellationException
    assertEquals(true, otherException is FLoader.ManualCancellationException)
    assertEquals(false, otherLoader.isBusyFlow.value)
  }

  @Test
  fun `test load other loader in block when cancelled by new load`() = runTest {
    val loader = FLoader()
    val otherLoader = FLoader()
    val container = mutableListOf<String>()
    var exceptionInBlock: Throwable? = null
    var otherException: Throwable? = null

    val firstJob = async {
      runCatching {
        loader.load {
          try {
            otherLoader.load {
              try {
                delay(Long.MAX_VALUE)
              } catch (e: CancellationException) {
                exceptionInBlock = e
                throw e
              } finally {
                withContext(NonCancellable) { delay(100) }
                container.add("inner-cleaned")
              }
            }
          } catch (e: CancellationException) {
            otherException = e
            throw e
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }
    assertEquals(true, loader.isBusyFlow.value)
    assertEquals(true, otherLoader.isBusyFlow.value)

    val nextJob = async {
      loader.load {
        assertEquals(listOf("inner-cleaned"), container)
        assertEquals(false, otherLoader.isBusyFlow.value)
        container.add("new-load")
        2
      }
    }.also { runCurrent() }

    // 内层收到替换取消后仍在清理，新加载必须等待
    assertEquals(true, exceptionInBlock is FLoader.ReplacedCancellationException)
    assertEquals(false, firstJob.isCompleted)
    assertEquals(false, nextJob.isCompleted)
    assertEquals(emptyList<String>(), container)

    advanceUntilIdle()
    assertEquals(true, otherException is FLoader.ReplacedCancellationException)
    assertEquals(true, firstJob.await() is FLoader.ReplacedCancellationException)
    assertEquals(2, nextJob.await().getOrThrow())
    assertEquals(listOf("inner-cleaned", "new-load"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(false, otherLoader.isBusyFlow.value)
    assertEquals(3, otherLoader.tryLoad { 3 }.getOrThrow())
  }

  @Test
  fun `test load other loader in block when other loader cancelled by cancelAndJoin`() = runTest {
    checkOtherLoaderCancelledInBlock(replace = false)
  }

  @Test
  fun `test load other loader in block when other loader cancelled by new load`() = runTest {
    checkOtherLoaderCancelledInBlock(replace = true)
  }

  @Test
  fun `test tryLoad busy from other loader propagates`() = runTest {
    val loader = FLoader()
    val otherLoader = FLoader()

    val otherJob = launch {
      otherLoader.load { delay(Long.MAX_VALUE) }
    }.also {
      runCurrent()
    }

    runCatching {
      loader.load {
        otherLoader.tryLoad { }
      }
    }.also { result ->
      assertEquals(true, result.exceptionOrNull() is FLoader.BusyCancellationException)
    }

    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(true, otherLoader.isBusyFlow.value)
    assertEquals(false, otherJob.isCancelled)

    otherJob.cancelAndJoin()
  }

  @Test
  fun `test tryLoad when error in block`() = runTest {
    val loader = FLoader()
    val cause = BusinessException(3)
    loader.tryLoad {
      assertEquals(true, loader.isBusyFlow.value)
      throw cause
    }.also { result ->
      assertSame(cause, result.exceptionOrNull())
    }
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test tryLoad when busy not cancel loading`() = runTest {
    val loader = FLoader()
    var container = ""

    val job = launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          container += "1"
        }
      }
    }.also {
      runCurrent()
    }

    runCatching { loader.tryLoad { } }.also { result ->
      assertEquals(true, result.exceptionOrNull() is FLoader.BusyCancellationException)
    }
    assertEquals(true, loader.isBusyFlow.value)
    assertEquals("", container)
    assertEquals(false, job.isCancelled)

    job.cancelAndJoin()
    assertEquals("1", container)
  }

  // 回归时新的 load 会一直等待未被取消的旧任务，用超时让测试失败而不是卡住
  @Test(timeout = 10_000)
  fun `test load replaces running load after busy tryLoad`() = runTest {
    val loader = FLoader()
    val firstJob = async {
      runCatching { loader.load { delay(Long.MAX_VALUE) } }.exceptionOrNull()
    }.also { runCurrent() }

    assertTrue(runCatching { loader.tryLoad { 1 } }.exceptionOrNull() is FLoader.BusyCancellationException)
    assertEquals(false, firstJob.isCompleted)

    // 判忙的 tryLoad 不能改动任务登记，之后的 load 仍须能替换运行中的加载
    assertEquals(2, loader.load { 2 }.getOrThrow())
    assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when tryLoad loading`() = runTest {
    val loader = FLoader()
    var container = ""

    val job = async {
      runCatching {
        loader.tryLoad {
          try {
            delay(Long.MAX_VALUE)
          } finally {
            container += "1"
          }
        }
      }.exceptionOrNull()
    }.also {
      runCurrent()
    }

    // tryLoad 发起的加载同样会被新的 load 取消
    loader.load {
      assertEquals("1", container)
      2
    }.also { result ->
      assertEquals(2, result.getOrThrow())
    }
    assertEquals(true, job.await() is FLoader.ReplacedCancellationException)
  }

  @Test
  fun `test cancelAndJoin when tryLoad loading`() = runTest {
    val loader = FLoader()
    var container = ""

    val job = async {
      runCatching {
        loader.tryLoad {
          try {
            delay(Long.MAX_VALUE)
          } finally {
            container += "1"
          }
        }
      }.exceptionOrNull()
    }.also {
      runCurrent()
    }

    loader.cancelAndJoin()
    assertEquals("1", container)
    assertEquals(true, job.await() is FLoader.ManualCancellationException)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test tryLoad when cancelAndJoin waiting cleanup`() = runTest {
    val loader = FLoader()
    var container = ""

    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container += "1"
        }
      }
    }.also {
      runCurrent()
    }

    val cancelJob = launch { loader.cancelAndJoin() }.also { runCurrent() }

    // 旧任务取消中，tryLoad 立即判定为忙，不等待清理
    val startTime = currentTime
    runCatching { loader.tryLoad { container += "2" } }.also { result ->
      assertEquals(true, result.exceptionOrNull() is FLoader.BusyCancellationException)
    }
    assertEquals(startTime, currentTime)
    assertEquals("", container)

    cancelJob.join()
    assertEquals("1", container)

    loader.tryLoad { container += "2" }.getOrThrow()
    assertEquals("12", container)
  }

  @Test
  fun `test tryLoad when load waiting previous cleanup`() = runTest {
    val loader = FLoader()
    var container = ""

    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container += "1"
        }
      }
    }.also {
      runCurrent()
    }

    val loadJob = launch { loader.load { container += "2" } }.also { runCurrent() }

    // 新任务正在等待旧任务清理，tryLoad 立即判定为忙
    val startTime = currentTime
    runCatching { loader.tryLoad { container += "3" } }.also { result ->
      assertEquals(true, result.exceptionOrNull() is FLoader.BusyCancellationException)
    }
    assertEquals(startTime, currentTime)

    loadJob.join()
    assertEquals("12", container)
  }

  @Test
  fun `test load when previous load waiting cleanup`() = runTest {
    val loader = FLoader()
    var container = ""

    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container += "1"
        }
      }
    }.also {
      runCurrent()
    }

    val loadJob = async {
      runCatching { loader.load { container += "2" } }.exceptionOrNull()
    }.also {
      runCurrent()
    }

    val startTime = currentTime
    launch { loader.load { container += "3" } }.also { runCurrent() }

    // 等待旧任务清理的 load 被新的 load 立即取消，不等清理结束
    assertEquals(true, loadJob.isCompleted)
    assertEquals(true, loadJob.await() is FLoader.ReplacedCancellationException)

    advanceUntilIdle()
    // 被取消的 load 不会执行，最新的 load 只等旧任务清理一次
    assertEquals("13", container)
    assertEquals(startTime + 1000, currentTime)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load waits for previous load cleanup when its caller cancelled`() = runTest {
    checkLoadAfterCallerCancelledCleanup(useTryLoad = false, cancel = false)
  }

  @Test
  fun `test load waits for previous tryLoad cleanup when its caller cancelled`() = runTest {
    checkLoadAfterCallerCancelledCleanup(useTryLoad = true, cancel = false)
  }

  @Test
  fun `test cancelAndJoin waits for previous load cleanup when its caller cancelled`() = runTest {
    checkLoadAfterCallerCancelledCleanup(useTryLoad = false, cancel = true)
  }

  @Test
  fun `test cancelAndJoin waits for previous tryLoad cleanup when its caller cancelled`() = runTest {
    checkLoadAfterCallerCancelledCleanup(useTryLoad = true, cancel = true)
  }

  @Test
  fun `test cancelling newest queued caller does not revive replaced load`() = runTest {
    val loader = FLoader()
    val cause = CustomCancellationException()
    val releaseCleanup = CompletableDeferred<Unit>()
    val container = mutableListOf<Int>()
    var latestException: Throwable? = null
    val firstJob = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } finally {
            withContext(NonCancellable) { releaseCleanup.await() }
            container.add(1)
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      val queuedJob = async {
        runCatching { loader.load { container.add(2) } }.exceptionOrNull()
      }.also { runCurrent() }
      val latestJob = launch {
        try {
          loader.load { container.add(3) }.getOrThrow()
        } catch (e: CancellationException) {
          latestException = e
          throw e
        }
      }.also { runCurrent() }

      latestJob.cancel(cause)
      runCurrent()
      assertEquals(true, latestJob.isCompleted)
      assertSame(cause, latestException)
      assertEquals(true, queuedJob.isCompleted)
      assertTrue(queuedJob.await() is FLoader.ReplacedCancellationException)
      assertEquals(false, firstJob.isCompleted)
      assertEquals(emptyList<Int>(), container)
      assertTrue(runCatching { loader.tryLoad { container.add(4) } }.exceptionOrNull() is FLoader.BusyCancellationException)

      releaseCleanup.complete(Unit)
      assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)
      runCurrent()
      assertEquals(listOf(1), container)
      assertEquals(false, loader.isBusyFlow.value)
      loader.tryLoad { container.add(4) }.getOrThrow()
      assertEquals(listOf(1, 4), container)
    } finally {
      releaseCleanup.complete(Unit)
    }
  }

  // 回归时新的 load 会一直等待未被取消的旧任务，用超时让测试失败而不是卡住
  @Test(timeout = 10_000)
  fun `test queued load cancelled right after registration still cancels running load`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    val firstJob = async {
      runCatching { loader.load { delay(Long.MAX_VALUE) } }.exceptionOrNull()
    }.also { runCurrent() }

    // 排队任务登记后不让出调度就被调用方取消，运行中的旧任务仍须已被取消
    val queuedJob = launch(start = CoroutineStart.UNDISPATCHED) { loader.load { container.add("queued") } }
    queuedJob.cancel()

    assertEquals(2, loader.load { 2 }.getOrThrow())
    assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)
    assertEquals(true, queuedJob.isCompleted)
    assertEquals(emptyList<String>(), container)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test load when caller already cancelled`() = runTest {
    val loader = FLoader()
    val cause = CustomCancellationException()
    var container = ""
    var thrown: Throwable? = null

    val loadingJob = launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          container += "1"
        }
      }
    }.also {
      runCurrent()
    }

    launch {
      currentCoroutineContext().cancel(cause)
      thrown = runCatching { loader.load { container += "2" } }.exceptionOrNull()
    }.also { cancelledJob ->
      runCurrent()
      assertSame(cause, thrown)
      assertEquals(true, cancelledJob.isCancelled)
      assertEquals(true, cancelledJob.isCompleted)
    }

    assertEquals(true, loader.isBusyFlow.value)
    assertEquals(false, loadingJob.isCancelled)
    assertEquals("", container)

    loadingJob.cancelAndJoin()
    assertEquals("1", container)

    val idleCause = CustomCancellationException(2)
    launch {
      currentCoroutineContext().cancel(idleCause)
      thrown = runCatching { loader.load { container += "2" } }.exceptionOrNull()
    }.also { cancelledJob ->
      runCurrent()
      assertSame(idleCause, thrown)
      assertEquals(true, cancelledJob.isCancelled)
      assertEquals(true, cancelledJob.isCompleted)
    }
    assertEquals("1", container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
  }

  // 回归时新的 load 会一直等待未被取消的旧任务，用超时让测试失败而不是卡住
  @Test(timeout = 10_000)
  fun `test load replaces running load after already cancelled caller`() = runTest {
    val loader = FLoader()
    val cause = CustomCancellationException()
    var thrown: Throwable? = null
    val firstJob = async {
      runCatching { loader.load { delay(Long.MAX_VALUE) } }.exceptionOrNull()
    }.also { runCurrent() }

    launch {
      currentCoroutineContext().cancel(cause)
      thrown = runCatching { loader.load { } }.exceptionOrNull()
    }.also { runCurrent() }
    assertSame(cause, thrown)
    assertEquals(false, firstJob.isCompleted)

    // 已取消的调用方不能顶掉运行中任务的登记，之后的 load 仍须能替换它
    assertEquals(2, loader.load { 2 }.getOrThrow())
    assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test tryLoad when caller already cancelled`() = runTest {
    val loader = FLoader()
    val cause = CustomCancellationException()
    var container = ""
    var thrown: Throwable? = null

    val loadingJob = launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          container += "1"
        }
      }
    }.also {
      runCurrent()
    }

    launch {
      currentCoroutineContext().cancel(cause)
      thrown = runCatching { loader.tryLoad { container += "2" } }.exceptionOrNull()
    }.also { cancelledJob ->
      runCurrent()
      assertSame(cause, thrown)
      assertEquals(true, cancelledJob.isCancelled)
      assertEquals(true, cancelledJob.isCompleted)
    }

    assertEquals(true, loader.isBusyFlow.value)
    assertEquals(false, loadingJob.isCancelled)
    assertEquals("", container)

    loadingJob.cancelAndJoin()
    assertEquals("1", container)

    // 空闲时已取消的调用方也不会执行 onLoad
    val idleCause = CustomCancellationException(2)
    launch {
      currentCoroutineContext().cancel(idleCause)
      thrown = runCatching { loader.tryLoad { container += "2" } }.exceptionOrNull()
    }.also { cancelledJob ->
      runCurrent()
      assertSame(idleCause, thrown)
      assertEquals(true, cancelledJob.isCancelled)
      assertEquals(true, cancelledJob.isCompleted)
    }
    assertEquals("1", container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
  }

  @Test
  fun `test concurrent load and tryLoad on multiple threads`() = runTest {
    withContext(Dispatchers.Default) {
      repeat(100) {
        val loader = FLoader()
        val start = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val started = AtomicInteger()
        val overlapped = AtomicBoolean()
        val loadCauses = ConcurrentLinkedQueue<CancellationException>()
        val tryLoadCauses = ConcurrentLinkedQueue<CancellationException>()
        val onLoad: suspend () -> Unit = {
          if (running.incrementAndGet() != 1) overlapped.set(true)
          started.incrementAndGet()
          try {
            yield()
          } finally {
            running.decrementAndGet()
          }
        }

        coroutineScope {
          val loadJobs = List(8) {
            async {
              start.await()
              try {
                loader.load(onLoad).getOrThrow()
              } catch (e: CancellationException) {
                loadCauses.add(e)
              }
            }
          }
          val tryLoadJobs = List(8) {
            async {
              start.await()
              try {
                loader.tryLoad(onLoad).getOrThrow()
              } catch (e: CancellationException) {
                tryLoadCauses.add(e)
              }
            }
          }
          start.complete(Unit)
          (loadJobs + tryLoadJobs).awaitAll()
        }

        // 所有调用结束后应处于空闲，tryLoad 不能误判为忙
        loader.tryLoad { }.getOrThrow()
        assertEquals(false, overlapped.get())
        assertEquals(0, running.get())
        assertEquals(true, started.get() > 0)
        assertEquals(false, loader.isBusyFlow.value)
        // load 只会被后续任务替换，tryLoad 还可能判忙
        loadCauses.forEach { cause ->
          assertTrue("unexpected load cause: $cause", cause is FLoader.ReplacedCancellationException)
        }
        tryLoadCauses.forEach { cause ->
          val expected = cause is FLoader.ReplacedCancellationException || cause is FLoader.BusyCancellationException
          assertTrue("unexpected tryLoad cause: $cause", expected)
        }
      }
    }
  }

  @Test(timeout = 20_000)
  fun `test concurrent load and tryLoad with error in block on multiple threads`() = runTest(timeout = 20.seconds) {
    withContext(Dispatchers.Default) {
      repeat(100) {
        val loader = FLoader()
        val start = CompletableDeferred<Unit>()
        val failures = AtomicInteger()
        val running = AtomicInteger()
        val overlapped = AtomicBoolean()
        val loadCauses = ConcurrentLinkedQueue<CancellationException>()
        val tryLoadCauses = ConcurrentLinkedQueue<CancellationException>()
        val onLoad: suspend () -> Unit = {
          if (running.incrementAndGet() != 1) overlapped.set(true)
          try {
            yield()
            throw BusinessException(5)
          } finally {
            running.decrementAndGet()
          }
        }

        coroutineScope {
          List(8) { index ->
            async {
              start.await()
              val useTryLoad = index % 2 == 0
              try {
                val result = if (useTryLoad) loader.tryLoad(onLoad) else loader.load(onLoad)
                // 执行到的任务只能以 Result.failure 结束
                assertTrue(result.exceptionOrNull() is BusinessException)
                failures.incrementAndGet()
              } catch (e: CancellationException) {
                if (useTryLoad) tryLoadCauses.add(e) else loadCauses.add(e)
              }
            }
          }.also { jobs ->
            start.complete(Unit)
            jobs.awaitAll()
          }
        }

        // 以普通异常结束的任务必须释放锁和忙状态
        assertEquals(true, failures.get() > 0)
        assertEquals(false, overlapped.get())
        assertEquals(0, running.get())
        assertEquals(false, loader.isBusyFlow.value)
        assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
        // load 只会被后续任务替换，tryLoad 还可能判忙
        loadCauses.forEach { cause ->
          assertTrue("unexpected load cause: $cause", cause is FLoader.ReplacedCancellationException)
        }
        tryLoadCauses.forEach { cause ->
          val expected = cause is FLoader.ReplacedCancellationException || cause is FLoader.BusyCancellationException
          assertTrue("unexpected tryLoad cause: $cause", expected)
        }
      }
    }
  }

  @Test(timeout = 60_000)
  fun `test concurrent load with random caller cancellation on multiple threads`() = runTest(timeout = 60.seconds) {
    withContext(Dispatchers.Default) {
      repeat(200) { round ->
        val loader = FLoader()
        val start = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val overlapped = AtomicBoolean()
        val causes = ConcurrentLinkedQueue<CancellationException>()
        val onLoad: suspend () -> Unit = {
          if (running.incrementAndGet() != 1) overlapped.set(true)
          try {
            yield()
          } finally {
            running.decrementAndGet()
          }
        }

        coroutineScope {
          val callerJobs = List(12) { index ->
            launch {
              start.await()
              try {
                (if (index % 3 == 0) loader.tryLoad(onLoad) else loader.load(onLoad)).getOrThrow()
              } catch (e: CancellationException) {
                causes.add(e)
              }
            }
          }
          // 排队、替换和 cancelAndJoin 并发期间随机取消调用方
          val cancellerJobs = List(4) {
            launch {
              start.await()
              repeat(3) {
                yield()
                callerJobs[Random.nextInt(callerJobs.size)].cancel(CustomCancellationException(round))
              }
            }
          }
          if (round % 2 == 0) {
            launch {
              start.await()
              yield()
              loader.cancelAndJoin()
            }
          }
          start.complete(Unit)
          (callerJobs + cancellerJobs).joinAll()
        }

        // 调用方被取消后不能留下忙状态，也不能让其他任务重叠执行
        assertEquals(false, overlapped.get())
        assertEquals(0, running.get())
        assertEquals(false, loader.isBusyFlow.value)
        assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
        causes.forEach { cause ->
          val expected = cause is FLoader.ManualCancellationException ||
            cause is FLoader.ReplacedCancellationException ||
            cause is FLoader.BusyCancellationException ||
            cause is CustomCancellationException
          assertTrue("unexpected cause: $cause", expected)
        }
      }
    }
  }

  @Test(timeout = 60_000)
  fun `test concurrent calls with loads awaiting cancellation on multiple threads`() = runTest(timeout = 60.seconds) {
    withContext(Dispatchers.Default) {
      // 登记去掉加锁后出错的窗口很窄，机器满载时轮数少了撞不上
      repeat(3000) { round ->
        val loader = FLoader()
        val start = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val entered = AtomicInteger()
        val exited = AtomicInteger()
        val overlapped = AtomicBoolean()
        val cancelReturnedEarly = AtomicBoolean()
        val causes = ConcurrentLinkedQueue<CancellationException>()

        // 回调都能自行结束时任务登记出错表现不出来，这里让多数回调只在被取消时结束
        fun newOnLoad(finite: Boolean): suspend () -> Unit = {
          if (running.incrementAndGet() != 1) overlapped.set(true)
          val index = entered.incrementAndGet()
          try {
            when (Random.nextInt(if (finite) 2 else 4)) {
              0 -> Unit
              1 -> yield()
              else -> delay(Long.MAX_VALUE)
            }
          } finally {
            if (Random.nextInt(3) == 0) withContext(NonCancellable) { yield() }
            // 回调串行执行，退出序号只增不减
            exited.set(index)
            running.decrementAndGet()
          }
        }
        val onLoad = newOnLoad(finite = false)
        // NonCancellable 中的调用方超时取消不掉，回调必须能自行结束
        val finiteOnLoad = newOnLoad(finite = true)

        val finished = withTimeoutOrNull(10_000) {
          coroutineScope {
            val callerJobs = List(8) { index ->
              // Unconfined 上的调用方被取消时，清理在取消方线程内联执行
              launch(if (index % 2 == 0) Dispatchers.Default else Dispatchers.Unconfined) {
                start.await()
                repeat(3) {
                  try {
                    when (Random.nextInt(7)) {
                      0, 1 -> loader.load(onLoad)
                      2 -> loader.tryLoad(onLoad)
                      3 -> withContext(NonCancellable) { loader.load(finiteOnLoad) }
                      4 -> loader.cancel()
                      else -> {
                        val enteredBefore = entered.get()
                        loader.cancelAndJoin()
                        // 调用前已进入的回调必须都已退出
                        if (exited.get() < enteredBefore) cancelReturnedEarly.set(true)
                      }
                    }
                  } catch (e: CancellationException) {
                    causes.add(e)
                  }
                }
              }
            }
            // 排队、替换和 cancelAndJoin 并发期间随机取消调用方
            launch {
              start.await()
              repeat(2) {
                yield()
                callerJobs[Random.nextInt(callerJobs.size)].cancel(CustomCancellationException(round))
              }
            }
            // 反复替换停在回调里的加载，直到所有调用方结束
            launch {
              start.await()
              while (callerJobs.any { !it.isCompleted }) {
                try {
                  loader.load { }
                } catch (e: CancellationException) {
                  // 收尾的 load 自己也会被替换或取消，不捕获的话收尾协程会静默结束
                  causes.add(e)
                }
                yield()
              }
            }
            start.complete(Unit)
          }
          true
        }

        // 登记出错时停在回调里的加载可能没人取消，调用方无法结束
        assertEquals(true, finished)
        assertEquals(false, cancelReturnedEarly.get())
        assertEquals(false, overlapped.get())
        assertEquals(0, running.get())
        assertEquals(entered.get(), exited.get())
        assertEquals(false, loader.isBusyFlow.value)
        assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
        causes.forEach { cause ->
          val expected = cause is FLoader.ManualCancellationException ||
            cause is FLoader.ReplacedCancellationException ||
            cause is FLoader.BusyCancellationException ||
            cause is CustomCancellationException
          assertTrue("unexpected cause: $cause", expected)
        }
      }
    }
  }

  @Test(timeout = 10_000)
  fun `test concurrent tryLoad accepts only one caller`() = runTest {
    withContext(Dispatchers.Default) {
      // 判忙与登记不原子的窗口很窄，机器满载时轮数少了撞不上
      repeat(1000) {
        val loader = FLoader()
        val start = CompletableDeferred<Unit>()
        val releaseLoad = CompletableDeferred<Unit>()
        val attempted = List(16) { CompletableDeferred<Unit>() }
        val entered = AtomicInteger()
        val loadJobs = attempted.map { attempt ->
          async {
            start.await()
            try {
              loader.tryLoad {
                entered.incrementAndGet()
                attempt.complete(Unit)
                releaseLoad.await()
                1
              }.getOrThrow()
            } catch (_: FLoader.BusyCancellationException) {
              attempt.complete(Unit)
              null
            }
          }
        }

        try {
          start.complete(Unit)
          // 成功任务保持加载，其余调用必须立即判忙，不能等待它结束
          withTimeout(5_000) { attempted.awaitAll() }
          assertEquals(1, entered.get())
          assertEquals(true, loader.isBusyFlow.value)
        } finally {
          releaseLoad.complete(Unit)
        }

        val results = loadJobs.awaitAll()
        assertEquals(1, results.count { it == 1 })
        assertEquals(15, results.count { it == null })
        assertEquals(false, loader.isBusyFlow.value)
        assertEquals(2, loader.tryLoad { 2 }.getOrThrow())
      }
    }
  }

  @Test
  fun `test concurrent cancelAndJoin on multiple threads`() = runTest {
    withContext(Dispatchers.Default) {
      repeat(50) {
        val loader = FLoader()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cleaned = AtomicBoolean()
        val loadJob = async {
          try {
            loader.load {
              started.complete(Unit)
              try {
                delay(Long.MAX_VALUE)
              } finally {
                withContext(NonCancellable) {
                  release.await()
                  cleaned.set(true)
                }
              }
            }.getOrThrow()
          } catch (_: CancellationException) {
            // cancelAndJoin 取消加载属于预期行为
          }
        }

        try {
          started.await()
          coroutineScope {
            val cancelStarted = AtomicInteger()
            val cancelJobs = List(8) {
              async {
                cancelStarted.incrementAndGet()
                loader.cancelAndJoin()
                // cancelAndJoin 必须等待清理结束才返回
                assertEquals(true, cleaned.get())
              }
            }
            while (cancelStarted.get() < cancelJobs.size) yield()
            release.complete(Unit)
            cancelJobs.awaitAll()
          }

          loadJob.await()
          assertEquals(false, loader.isBusyFlow.value)
        } finally {
          release.complete(Unit)
        }
      }
    }
  }

  @Test
  fun `test concurrent cancelAndJoin and tryLoad when idle`() = runTest {
    withContext(Dispatchers.Default) {
      repeat(100) {
        val loader = FLoader()
        val start = CompletableDeferred<Unit>()

        coroutineScope {
          val cancelJobs = List(8) {
            async {
              start.await()
              loader.cancelAndJoin()
            }
          }
          val tryLoadJob = async {
            start.await()
            runCatching { loader.tryLoad { yield() }.getOrThrow() }.exceptionOrNull()
          }

          start.complete(Unit)
          cancelJobs.awaitAll()

          // tryLoad 只能成功或被并发的 cancelAndJoin 手动取消
          val exception = tryLoadJob.await()
          if (exception != null && exception !is FLoader.ManualCancellationException) throw exception
        }
      }
    }
  }

  @Test
  fun `test concurrent cancelAndJoin and tryLoad when busy`() = runTest {
    withContext(Dispatchers.Default) {
      repeat(100) {
        val loader = FLoader()
        val started = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val overlapped = AtomicBoolean()
        val first = async {
          runCatching {
            loader.load {
              running.incrementAndGet()
              started.complete(Unit)
              try {
                delay(Long.MAX_VALUE)
              } finally {
                try {
                  withContext(NonCancellable) {
                    cleanupStarted.complete(Unit)
                    releaseCleanup.await()
                  }
                } finally {
                  running.decrementAndGet()
                }
              }
            }.getOrThrow()
          }.exceptionOrNull()
        }

        try {
          started.await()
          coroutineScope {
            val start = CompletableDeferred<Unit>()
            val cancelJobs = List(8) {
              async {
                start.await()
                loader.cancelAndJoin()
              }
            }
            val tryLoadJobs = List(16) {
              async {
                start.await()
                runCatching {
                  loader.tryLoad {
                    if (running.incrementAndGet() != 1) overlapped.set(true)
                    try {
                      yield()
                      1
                    } finally {
                      running.decrementAndGet()
                    }
                  }.getOrThrow()
                }.exceptionOrNull()
              }
            }
            val cleanup = launch {
              start.await()
              cleanupStarted.await()
              releaseCleanup.complete(Unit)
            }

            start.complete(Unit)
            tryLoadJobs.awaitAll().forEach { cause ->
              val expected = cause == null || cause is FLoader.BusyCancellationException || cause is FLoader.ManualCancellationException
              assertTrue("unexpected cause: $cause", expected)
            }
            cancelJobs.awaitAll()
            cleanup.join()
          }

          assertTrue(first.await() is FLoader.ManualCancellationException)
          assertEquals(false, overlapped.get())
          assertEquals(0, running.get())
          assertEquals(false, loader.isBusyFlow.value)
          assertEquals(2, loader.tryLoad { 2 }.getOrThrow())
        } finally {
          releaseCleanup.complete(Unit)
        }
      }
    }
  }

  @Test
  fun `test cancelAndJoin when caller cancelled while waiting cleanup`() = runTest {
    val loader = FLoader()
    val cause = CustomCancellationException()
    val cleanupStarted = CompletableDeferred<Unit>()
    val releaseCleanup = CompletableDeferred<Unit>()
    val container = mutableListOf<String>()
    var cancelException: Throwable? = null
    val firstJob = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } finally {
            withContext(NonCancellable) {
              cleanupStarted.complete(Unit)
              releaseCleanup.await()
            }
            container.add("old-cleaned")
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      val cancelJob = launch {
        try {
          loader.cancelAndJoin()
        } catch (e: CancellationException) {
          cancelException = e
          throw e
        }
      }.also { runCurrent() }
      assertEquals(true, cleanupStarted.isCompleted)
      assertEquals(false, cancelJob.isCompleted)

      val nextJob = async {
        loader.load {
          container.add("new-load")
          2
        }
      }.also { runCurrent() }
      cancelJob.cancel(cause)
      runCurrent()

      assertEquals(true, cancelJob.isCancelled)
      assertEquals(true, cancelJob.isCompleted)
      assertSame(cause, cancelException)
      assertEquals(false, firstJob.isCompleted)
      assertEquals(false, nextJob.isCompleted)
      assertEquals(true, loader.isBusyFlow.value)
      assertEquals(emptyList<String>(), container)
      assertTrue(runCatching { loader.tryLoad { 3 } }.exceptionOrNull() is FLoader.BusyCancellationException)

      releaseCleanup.complete(Unit)
      assertTrue(firstJob.await() is FLoader.ManualCancellationException)
      assertEquals(2, nextJob.await().getOrThrow())
      assertEquals(listOf("old-cleaned", "new-load"), container)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
    }
  }

  @Test
  fun `test cancelAndJoin with NonCancellable waits for cleanup when caller already cancelled`() = runTest {
    val loader = FLoader()
    val cleanupStarted = CompletableDeferred<Unit>()
    val releaseCleanup = CompletableDeferred<Unit>()
    val container = mutableListOf<String>()
    val firstJob = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } finally {
            withContext(NonCancellable) {
              cleanupStarted.complete(Unit)
              releaseCleanup.await()
            }
            container.add("old-cleaned")
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      val queuedJob = async {
        runCatching { loader.load { container.add("queued-load") } }.exceptionOrNull()
      }.also { runCurrent() }
      assertEquals(true, cleanupStarted.isCompleted)
      assertEquals(false, queuedJob.isCompleted)

      val cancelJob = launch {
        currentCoroutineContext().cancel()
        withContext(NonCancellable) {
          loader.cancelAndJoin()
          container.add("cancel-finished")
        }
      }.also { runCurrent() }

      assertEquals(true, queuedJob.isCompleted)
      assertTrue(queuedJob.await() is FLoader.ManualCancellationException)
      assertEquals(true, cancelJob.isCancelled)
      assertEquals(false, cancelJob.isCompleted)
      assertEquals(false, firstJob.isCompleted)
      assertEquals(true, loader.isBusyFlow.value)
      assertEquals(emptyList<String>(), container)

      releaseCleanup.complete(Unit)
      cancelJob.join()
      assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)
      assertEquals(listOf("old-cleaned", "cancel-finished"), container)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(2, loader.tryLoad { 2 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
    }
  }

  @Test
  fun `test load other loader in NonCancellable cleanup when caller cancelled`() = runTest {
    val loader = FLoader()
    val otherLoader = FLoader()
    var cleanupResult: Int? = null

    val job = launch {
      try {
        loader.load { delay(Long.MAX_VALUE) }
      } finally {
        // 调用方已取消，NonCancellable 中的加载仍正常执行并返回结果
        withContext(NonCancellable) {
          cleanupResult = otherLoader.load { 1 }.getOrThrow()
        }
      }
    }.also { runCurrent() }

    job.cancelAndJoin()
    assertEquals(1, cleanupResult)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(false, otherLoader.isBusyFlow.value)
    assertEquals(2, otherLoader.tryLoad { 2 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test load in NonCancellable cancelled by cancelAndJoin`() = runTest {
    checkLoadInNonCancellableCancelled(useTryLoad = false, replace = false)
  }

  @Test(timeout = 10_000)
  fun `test load in NonCancellable cancelled by new load`() = runTest {
    checkLoadInNonCancellableCancelled(useTryLoad = false, replace = true)
  }

  @Test(timeout = 10_000)
  fun `test tryLoad in NonCancellable cancelled by cancelAndJoin`() = runTest {
    checkLoadInNonCancellableCancelled(useTryLoad = true, replace = false)
  }

  @Test(timeout = 10_000)
  fun `test tryLoad in NonCancellable cancelled by new load`() = runTest {
    checkLoadInNonCancellableCancelled(useTryLoad = true, replace = true)
  }

  @Test
  fun `test cancelAndJoin when caller already cancelled and load waiting previous cleanup`() = runTest {
    val loader = FLoader()
    var container = ""

    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container += "1"
        }
      }
    }.also {
      runCurrent()
    }

    // 新的 load 等待旧任务清理
    val loadJob = async {
      runCatching { loader.load { container += "2" } }.exceptionOrNull()
    }.also {
      runCurrent()
    }

    launch {
      currentCoroutineContext().cancel()
      loader.cancelAndJoin()
    }.also { cancelledJob ->
      runCurrent()
      // 不等待旧任务清理
      assertEquals(true, cancelledJob.isCompleted)
    }

    // 等待旧任务清理的 load 也会被取消，并立即返回
    assertEquals(true, loadJob.await() is FLoader.ManualCancellationException)
    assertEquals("", container)

    advanceUntilIdle()
    assertEquals("1", container)
    assertEquals(false, loader.isBusyFlow.value)

    // 之后发起的加载不受影响
    loader.load { container += "3" }.getOrThrow()
    assertEquals("13", container)
  }

  @Test
  fun `test cancelAndJoin when caller already cancelled and multiple loads called`() = runTest {
    val loader = FLoader()
    var container = ""

    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container += "1"
        }
      }
    }.also {
      runCurrent()
    }

    // 第二个 load 进入时取消第一个，并接替它等待旧任务清理
    val loadJobs = List(2) { index ->
      async {
        runCatching { loader.load { container += "${index + 2}" } }.exceptionOrNull()
      }
    }.also {
      runCurrent()
    }

    launch {
      currentCoroutineContext().cancel()
      loader.cancelAndJoin()
    }.also {
      runCurrent()
    }

    // 第一个 load 被第二个替换，第二个 load 被 cancelAndJoin 取消
    assertEquals(true, loadJobs[0].await() is FLoader.ReplacedCancellationException)
    assertEquals(true, loadJobs[1].await() is FLoader.ManualCancellationException)
    advanceUntilIdle()
    assertEquals("1", container)
    assertEquals(false, loader.isBusyFlow.value)
  }

  // 回归时会在单线程上忙等，用超时让测试失败而不是卡住
  @Test(timeout = 10_000)
  fun `test load while cancelAndJoin waiting cleanup`() = runTest {
    val loader = FLoader()
    var container = ""

    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container += "1"
        }
      }
    }.also {
      runCurrent()
    }

    val cancelJob = launch {
      loader.cancelAndJoin()
      container += "2"
    }.also {
      runCurrent()
    }

    // cancelAndJoin 等待旧任务清理期间发起的 load 不受影响
    loader.load { container += "3" }.getOrThrow()
    cancelJob.join()
    // 旧任务必须先清理，取消方和新加载的恢复顺序不限
    assertTrue("Unexpected order: $container", container == "123" || container == "132")
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin returns while later load remains running`() = runTest {
    val loader = FLoader()
    val cancelScheduler = TestCoroutineScheduler()
    val cancelDispatcher = StandardTestDispatcher(cancelScheduler)
    val releaseCleanup = CompletableDeferred<Unit>()
    val releaseLoad = CompletableDeferred<Unit>()
    val container = mutableListOf<String>()
    val firstJob = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } finally {
            withContext(NonCancellable) { releaseCleanup.await() }
            container.add("old-cleaned")
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    // 使用独立调度器，让取消方在新加载开始后恢复
    val cancelJob = launch(cancelDispatcher + cancelScheduler) {
      loader.cancelAndJoin()
      container.add("cancel-finished")
    }
    try {
      cancelScheduler.runCurrent()
      runCurrent()
      assertEquals(false, cancelJob.isCompleted)
      assertEquals(false, firstJob.isCompleted)

      val nextJob = async {
        loader.load {
          container.add("new-load")
          releaseLoad.await()
          2
        }.getOrThrow()
      }.also { runCurrent() }
      assertEquals(emptyList<String>(), container)

      releaseCleanup.complete(Unit)
      runCurrent()
      assertTrue(firstJob.await() is FLoader.ManualCancellationException)
      assertEquals(listOf("old-cleaned", "new-load"), container)
      assertEquals(false, cancelJob.isCompleted)
      assertEquals(true, loader.isBusyFlow.value)

      // 新加载仍在执行，cancelAndJoin 只需等待调用时的任务
      cancelScheduler.runCurrent()
      assertEquals(true, cancelJob.isCompleted)
      assertEquals(listOf("old-cleaned", "new-load", "cancel-finished"), container)
      assertEquals(false, nextJob.isCompleted)
      assertEquals(false, nextJob.isCancelled)
      assertEquals(true, loader.isBusyFlow.value)

      releaseLoad.complete(Unit)
      assertEquals(2, nextJob.await())
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
      releaseLoad.complete(Unit)
      runCurrent()
      cancelScheduler.runCurrent()
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin cancels queued load resumed after previous finished`() = runTest {
    val loader = FLoader()
    val queuedScheduler = TestCoroutineScheduler()
    val queuedDispatcher = StandardTestDispatcher(queuedScheduler)
    var queuedEntered = false
    val firstJob = async {
      runCatching { loader.load { delay(Long.MAX_VALUE) } }.exceptionOrNull()
    }.also { runCurrent() }

    // 使用独立调度器，让排队任务在旧任务结束后仍停在恢复前
    val queuedJob = async(queuedDispatcher + queuedScheduler) {
      runCatching { loader.load { queuedEntered = true } }.exceptionOrNull()
    }
    try {
      queuedScheduler.runCurrent()
      runCurrent()
      assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)
      assertEquals(false, queuedJob.isCompleted)

      val cancelJob = launch { loader.cancelAndJoin() }.also { runCurrent() }
      assertEquals(false, cancelJob.isCompleted)

      // 排队任务已被取消但尚未退出，旧任务也已结束，tryLoad 仍须判忙
      assertTrue(runCatching { loader.tryLoad { 2 } }.exceptionOrNull() is FLoader.BusyCancellationException)

      // 排队任务恢复后发现自己已被取消，不能执行回调
      queuedScheduler.runCurrent()
      runCurrent()
      assertTrue(queuedJob.await() is FLoader.ManualCancellationException)
      assertEquals(false, queuedEntered)
      assertEquals(true, cancelJob.isCompleted)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
    } finally {
      queuedScheduler.runCurrent()
      runCurrent()
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin waits for cancelled queued load to exit after previous cleanup`() = runTest {
    val loader = FLoader()
    val queuedScheduler = TestCoroutineScheduler()
    val queuedDispatcher = StandardTestDispatcher(queuedScheduler)
    val releaseCleanup = CompletableDeferred<Unit>()
    var queuedEntered = false
    val firstJob = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } finally {
            withContext(NonCancellable) { releaseCleanup.await() }
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    // 使用独立调度器，让排队任务被取消后仍停在恢复前
    val queuedJob = async(queuedDispatcher + queuedScheduler) {
      runCatching { loader.load { queuedEntered = true } }.exceptionOrNull()
    }
    try {
      queuedScheduler.runCurrent()
      runCurrent()
      assertEquals(false, firstJob.isCompleted)
      assertEquals(false, queuedJob.isCompleted)

      val cancelJob = launch { loader.cancelAndJoin() }.also { runCurrent() }
      releaseCleanup.complete(Unit)
      runCurrent()
      assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)

      // 旧任务已清理结束，排队任务被取消但尚未退出，cancelAndJoin 仍须等待，tryLoad 仍须判忙
      assertEquals(false, queuedJob.isCompleted)
      assertEquals(false, cancelJob.isCompleted)
      assertTrue(runCatching { loader.tryLoad { 2 } }.exceptionOrNull() is FLoader.BusyCancellationException)

      queuedScheduler.runCurrent()
      runCurrent()
      assertTrue(queuedJob.await() is FLoader.ManualCancellationException)
      assertEquals(false, queuedEntered)
      assertEquals(true, cancelJob.isCompleted)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
      queuedScheduler.runCurrent()
      runCurrent()
    }
  }

  // 回归时新的 load 会一直等待停在恢复前的排队任务，用超时让测试失败而不是卡住
  @Test(timeout = 10_000)
  fun `test load does not wait for replaced queued load to exit`() = runTest {
    val loader = FLoader()
    val queuedScheduler = TestCoroutineScheduler()
    val queuedDispatcher = StandardTestDispatcher(queuedScheduler)
    val container = mutableListOf<String>()
    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container.add("old-cleaned")
        }
      }
    }.also { runCurrent() }

    // 使用独立调度器，让被替换的排队任务停在恢复前
    val queuedJob = async(queuedDispatcher + queuedScheduler) {
      runCatching { loader.load { container.add("queued-load") } }.exceptionOrNull()
    }
    try {
      queuedScheduler.runCurrent()
      runCurrent()
      assertEquals(false, queuedJob.isCompleted)

      val startTime = currentTime
      assertEquals(2, loader.load {
        container.add("new-load")
        2
      }.getOrThrow())
      // 新的 load 只等旧任务清理，不等被它取消的排队任务退出
      assertEquals(false, queuedJob.isCompleted)
      assertEquals(listOf("old-cleaned", "new-load"), container)
      assertEquals(startTime + 1000, currentTime)
      // 被替换的排队任务尚未退出，但不算忙
      assertEquals(false, loader.isBusy())
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(3, loader.tryLoad { 3 }.getOrThrow())

      queuedScheduler.runCurrent()
      assertTrue(queuedJob.await() is FLoader.ReplacedCancellationException)
      assertEquals(listOf("old-cleaned", "new-load"), container)
      assertEquals(false, loader.isBusyFlow.value)
    } finally {
      queuedScheduler.runCurrent()
      runCurrent()
    }
  }

  @Test
  fun `test concurrent cancelAndJoin and load waiting previous cleanup on multiple threads`() = runTest {
    withContext(Dispatchers.Default) {
      repeat(100) { index ->
        // 交替验证调用方正常和已取消两种情况
        val callerCancelled = index % 2 == 0
        val loader = FLoader()
        val started = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val releaseLoad = CompletableDeferred<Unit>()
        val cleaned = AtomicBoolean()
        val loaded = AtomicBoolean()
        val callbackCause = AtomicReference<CancellationException>()

        val firstJob = launch {
          runCatching {
            loader.load {
              started.complete(Unit)
              try {
                delay(Long.MAX_VALUE)
              } finally {
                withContext(NonCancellable) {
                  cleanupStarted.complete(Unit)
                  releaseCleanup.await()
                  cleaned.set(true)
                }
              }
            }
          }
        }
        try {
          started.await()

          val loadJob = async {
            runCatching {
              loader.load {
                try {
                  releaseLoad.await()
                  // 调用方已取消的 cancelAndJoin 不等待就返回，releaseLoad 可能先于 await 完成，此时 await 不挂起也不检查取消
                  currentCoroutineContext().ensureActive()
                  loaded.set(true)
                } catch (e: CancellationException) {
                  callbackCause.set(e)
                  throw e
                }
              }
            }.exceptionOrNull()
          }
          // load 开始等待旧任务清理后，cancelAndJoin 与旧任务清理结束并发
          cleanupStarted.await()
          val cancelJob = launch {
            if (callerCancelled) currentCoroutineContext().cancel()
            loader.cancelAndJoin()
            // 调用方正常时，返回前旧任务必须已清理结束
            assertEquals(true, cleaned.get())
          }
          releaseCleanup.complete(Unit)

          cancelJob.join()
          releaseLoad.complete(Unit)
          // 无论调用方是否已取消，等待旧任务清理的 load 都会被取消
          assertTrue(loadJob.await() is FLoader.ManualCancellationException)
          callbackCause.get()?.also { assertTrue(it is FLoader.ManualCancellationException) }
          assertEquals(false, loaded.get())
          firstJob.join()
          assertEquals(false, loader.isBusyFlow.value)
        } finally {
          releaseCleanup.complete(Unit)
          releaseLoad.complete(Unit)
        }
      }
    }
  }

  @Test
  fun `test concurrent load cancellation causes on multiple threads`() = runTest {
    withContext(Dispatchers.Default) {
      repeat(100) {
        val loader = FLoader()
        val started = CompletableDeferred<Unit>()
        val causes = ConcurrentLinkedQueue<CancellationException>()

        val firstJob = launch {
          try {
            loader.load {
              started.complete(Unit)
              delay(Long.MAX_VALUE)
            }.getOrThrow()
          } catch (e: CancellationException) {
            causes.add(e)
          }
        }
        started.await()

        coroutineScope {
          val start = CompletableDeferred<Unit>()
          val loadJobs = List(8) {
            async {
              start.await()
              try {
                loader.load { yield() }.getOrThrow()
              } catch (e: CancellationException) {
                causes.add(e)
              }
            }
          }
          start.complete(Unit)
          loadJobs.awaitAll()
        }

        firstJob.join()
        assertTrue("expected at least one replaced load", causes.isNotEmpty())
        // 并发下被取消的 load 收到的必须是 ReplacedCancellationException
        causes.forEach { cause ->
          assertTrue("unexpected cause: $cause", cause is FLoader.ReplacedCancellationException)
        }
        assertEquals(false, loader.isBusyFlow.value)
        loader.load { }.getOrThrow()
      }
    }
  }

  @Test
  fun `test concurrent cancelAndJoin and load cancellation causes on multiple threads`() = runTest {
    withContext(Dispatchers.Default) {
      repeat(100) {
        val loader = FLoader()
        val started = CompletableDeferred<Unit>()
        val causes = ConcurrentLinkedQueue<CancellationException>()

        val firstJob = launch {
          try {
            loader.load {
              started.complete(Unit)
              delay(Long.MAX_VALUE)
            }.getOrThrow()
          } catch (e: CancellationException) {
            causes.add(e)
          }
        }
        // 等首个加载运行后再并发发起替换和手动取消
        started.await()

        coroutineScope {
          val start = CompletableDeferred<Unit>()
          val loadJobs = List(4) {
            async {
              start.await()
              try {
                loader.load { yield() }.getOrThrow()
              } catch (e: CancellationException) {
                causes.add(e)
              }
            }
          }
          launch {
            start.await()
            loader.cancelAndJoin()
          }
          start.complete(Unit)
          loadJobs.awaitAll()
        }

        firstJob.join()
        assertTrue("expected at least one cancelled load", causes.isNotEmpty())
        // 取消原因只能是手动取消或被新加载替换
        causes.forEach { cause ->
          val expected = cause is FLoader.ManualCancellationException ||
            cause is FLoader.ReplacedCancellationException
          assertTrue("unexpected cause: $cause", expected)
        }
        assertEquals(false, loader.isBusyFlow.value)
        loader.load { }.getOrThrow()
      }
    }
  }

  @Test(timeout = 10_000)
  fun `test concurrent load and tryLoad on Unconfined dispatcher`() = runTest {
    withContext(Dispatchers.Unconfined) {
      repeat(100) {
        val loader = FLoader()
        val running = AtomicInteger()
        val started = AtomicInteger()
        val overlapped = AtomicBoolean()
        val loadCauses = ConcurrentLinkedQueue<CancellationException>()
        val tryLoadCauses = ConcurrentLinkedQueue<CancellationException>()
        val onLoad: suspend () -> Unit = {
          if (running.incrementAndGet() != 1) overlapped.set(true)
          started.incrementAndGet()
          try {
            yield()
            delay(1)
          } finally {
            running.decrementAndGet()
          }
        }

        // Unconfined 下被取消任务的清理会在 load 调用线程上内联执行，tryLoad 的登记与之交错
        coroutineScope {
          List(8) { index ->
            async {
              val useTryLoad = index % 2 == 0
              try {
                if (useTryLoad) loader.tryLoad(onLoad).getOrThrow() else loader.load(onLoad).getOrThrow()
              } catch (e: CancellationException) {
                if (useTryLoad) tryLoadCauses.add(e) else loadCauses.add(e)
              }
            }
          }.awaitAll()
        }

        assertEquals(false, overlapped.get())
        assertEquals(0, running.get())
        assertEquals(true, started.get() > 0)
        loadCauses.forEach { cause ->
          assertTrue("unexpected load cause: $cause", cause is FLoader.ReplacedCancellationException)
        }
        tryLoadCauses.forEach { cause ->
          val expected = cause is FLoader.ReplacedCancellationException || cause is FLoader.BusyCancellationException
          assertTrue("unexpected tryLoad cause: $cause", expected)
        }
        assertEquals(false, loader.isBusyFlow.value)
        assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
      }
    }
  }

  @Test(timeout = 10_000)
  fun `test load from replaced caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    val firstJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { delay(Long.MAX_VALUE) }
      } finally {
        // 旧任务的清理在新 load 的取消调用内联执行，这里发起的 load 会反过来替换那个新 load
        loader.load { container.add("finally-load") }.getOrThrow()
      }
    }.also { runCurrent() }

    val exception = runCatching { loader.load { container.add("new-load") } }.exceptionOrNull()
    assertTrue(exception is FLoader.ReplacedCancellationException)
    assertEquals(true, firstJob.isCompleted)
    assertEquals(listOf("finally-load"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin from replaced caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    val firstJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { delay(Long.MAX_VALUE) }
      } finally {
        // 旧任务的清理在新 load 的取消调用内联执行，这里的 cancelAndJoin 会取消那个已进入的新 load
        loader.cancelAndJoin()
        container.add("cancel-finished")
      }
    }.also { runCurrent() }

    val exception = runCatching { loader.load { container.add("new-load") } }.exceptionOrNull()
    assertTrue(exception is FLoader.ManualCancellationException)
    assertEquals(true, firstJob.isCompleted)
    assertEquals(listOf("cancel-finished"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test tryLoad from replaced caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    var tryLoadCause: Throwable? = null
    val firstJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { delay(Long.MAX_VALUE) }
      } finally {
        // 旧任务的清理在新 load 的取消调用内联执行，此时新 load 已登记但尚未执行，tryLoad 必须立即判忙
        tryLoadCause = runCatching { loader.tryLoad { container.add("finally-tryLoad") } }.exceptionOrNull()
      }
    }.also { runCurrent() }

    assertEquals(2, loader.load {
      container.add("new-load")
      2
    }.getOrThrow())
    assertTrue(tryLoadCause is FLoader.BusyCancellationException)
    assertEquals(true, firstJob.isCompleted)
    assertEquals(listOf("new-load"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test load from cancelled caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val releaseLoad = CompletableDeferred<Unit>()
    val container = mutableListOf<String>()
    var finallyResult: Result<Int>? = null
    val firstJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { delay(Long.MAX_VALUE) }
      } finally {
        // 旧任务在 cancelAndJoin 的取消调用内联结束并清空登记，这里发起的 load 立即执行，不受该 cancelAndJoin 影响
        finallyResult = runCatching {
          loader.load {
            container.add("finally-load")
            releaseLoad.await()
            2
          }.getOrThrow()
        }
      }
    }.also { runCurrent() }

    try {
      loader.cancelAndJoin()
      container.add("cancel-finished")
      // finally 内的加载仍在运行，cancelAndJoin 不取消也不等待它
      assertNull(finallyResult)
      assertEquals(false, firstJob.isCompleted)
      assertEquals(true, loader.isBusyFlow.value)
      assertEquals(listOf("finally-load", "cancel-finished"), container)

      releaseLoad.complete(Unit)
      firstJob.join()
      assertEquals(2, finallyResult?.getOrThrow())
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
    } finally {
      releaseLoad.complete(Unit)
    }
  }

  @Test(timeout = 10_000)
  fun `test tryLoad from cancelled caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val releaseLoad = CompletableDeferred<Unit>()
    val container = mutableListOf<String>()
    var tryLoadResult: Result<Int>? = null
    val firstJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { delay(Long.MAX_VALUE) }
      } finally {
        // 与被替换时不同，旧任务在 cancelAndJoin 的取消调用内联结束后 Loader 已空闲，tryLoad 不会判忙
        tryLoadResult = runCatching {
          loader.tryLoad {
            container.add("finally-tryLoad")
            releaseLoad.await()
            2
          }.getOrThrow()
        }
      }
    }.also { runCurrent() }

    try {
      loader.cancelAndJoin()
      container.add("cancel-finished")
      // finally 内的加载仍在运行，cancelAndJoin 不取消也不等待它
      assertNull(tryLoadResult)
      assertEquals(false, firstJob.isCompleted)
      assertEquals(true, loader.isBusyFlow.value)
      assertEquals(listOf("finally-tryLoad", "cancel-finished"), container)

      releaseLoad.complete(Unit)
      firstJob.join()
      assertEquals(2, tryLoadResult?.getOrThrow())
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
    } finally {
      releaseLoad.complete(Unit)
    }
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin from cancelled caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    val firstJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { delay(Long.MAX_VALUE) }
      } finally {
        // 旧任务在 cancelAndJoin 的取消调用内联结束后 Loader 已空闲，这里的 cancelAndJoin 立即返回
        loader.cancelAndJoin()
        container.add("finally-cancel-finished")
      }
    }.also { runCurrent() }

    loader.cancelAndJoin()
    container.add("cancel-finished")
    assertEquals(true, firstJob.isCompleted)
    assertEquals(listOf("finally-cancel-finished", "cancel-finished"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test load from replaced queued caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container.add("old-cleaned")
        }
      }
    }.also { runCurrent() }

    val queuedJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { container.add("queued-load") }
      } finally {
        // 排队任务在新 load 的取消调用内联结束，这里发起的 load 会反过来替换那个新 load，并接替等待旧任务清理
        loader.load { container.add("finally-load") }.getOrThrow()
      }
    }.also { runCurrent() }

    val startTime = currentTime
    val exception = runCatching { loader.load { container.add("new-load") } }.exceptionOrNull()
    assertTrue(exception is FLoader.ReplacedCancellationException)
    assertEquals(startTime, currentTime)
    assertEquals(false, queuedJob.isCompleted)
    assertEquals(emptyList<String>(), container)

    advanceUntilIdle()
    assertEquals(true, queuedJob.isCompleted)
    assertEquals(listOf("old-cleaned", "finally-load"), container)
    assertEquals(startTime + 1000, currentTime)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test load from cancelled queued caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val releaseLoad = CompletableDeferred<Unit>()
    val container = mutableListOf<String>()
    var queuedException: Throwable? = null
    var finallyResult: Result<Int>? = null
    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container.add("old-cleaned")
        }
      }
    }.also { runCurrent() }

    val queuedJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { container.add("queued-load") }
      } catch (e: CancellationException) {
        queuedException = e
        throw e
      } finally {
        // 排队任务在 cancelAndJoin 的取消调用内联结束，这里发起的 load 不受该 cancelAndJoin 影响，等旧任务清理后执行
        finallyResult = runCatching {
          loader.load {
            container.add("finally-load")
            releaseLoad.await()
            2
          }.getOrThrow()
        }
      }
    }.also { runCurrent() }

    try {
      val startTime = currentTime
      loader.cancelAndJoin()
      container.add("cancel-finished")
      assertTrue(queuedException is FLoader.ManualCancellationException)
      assertEquals(startTime + 1000, currentTime)

      runCurrent()
      // finally 内的加载仍在运行，cancelAndJoin 不取消也不等待它
      assertNull(finallyResult)
      assertEquals(false, queuedJob.isCompleted)
      assertEquals(true, loader.isBusyFlow.value)
      // 旧任务必须先清理，取消方和 finally 内加载的恢复顺序不限
      assertEquals("old-cleaned", container.first())
      assertEquals(setOf("old-cleaned", "finally-load", "cancel-finished"), container.toSet())
      assertEquals(3, container.size)

      releaseLoad.complete(Unit)
      queuedJob.join()
      assertEquals(2, finallyResult?.getOrThrow())
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
    } finally {
      releaseLoad.complete(Unit)
    }
  }

  @Test(timeout = 10_000)
  fun `test tryLoad from replaced queued caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    var tryLoadCause: Throwable? = null
    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container.add("old-cleaned")
        }
      }
    }.also { runCurrent() }

    val queuedJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { container.add("queued-load") }
      } finally {
        // 排队任务在新 load 的取消调用内联结束，此时旧任务仍在清理、新 load 已登记，tryLoad 必须立即判忙
        tryLoadCause = runCatching { loader.tryLoad { container.add("finally-tryLoad") } }.exceptionOrNull()
      }
    }.also { runCurrent() }

    val startTime = currentTime
    assertEquals(2, loader.load {
      container.add("new-load")
      2
    }.getOrThrow())
    assertTrue(tryLoadCause is FLoader.BusyCancellationException)
    assertEquals(true, queuedJob.isCompleted)
    assertEquals(listOf("old-cleaned", "new-load"), container)
    assertEquals(startTime + 1000, currentTime)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test tryLoad from cancelled queued caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    var tryLoadCause: Throwable? = null
    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container.add("old-cleaned")
        }
      }
    }.also { runCurrent() }

    val queuedJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { container.add("queued-load") }
      } finally {
        // 与运行中任务被 cancelAndJoin 取消时不同，排队任务内联结束后旧任务仍在清理，tryLoad 必须立即判忙
        tryLoadCause = runCatching { loader.tryLoad { container.add("finally-tryLoad") } }.exceptionOrNull()
      }
    }.also { runCurrent() }

    val startTime = currentTime
    loader.cancelAndJoin()
    container.add("cancel-finished")
    assertTrue(tryLoadCause is FLoader.BusyCancellationException)
    assertEquals(true, queuedJob.isCompleted)
    assertEquals(listOf("old-cleaned", "cancel-finished"), container)
    assertEquals(startTime + 1000, currentTime)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin from replaced queued caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container.add("old-cleaned")
        }
      }
    }.also { runCurrent() }

    val queuedJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { container.add("queued-load") }
      } finally {
        // 排队任务在新 load 的取消调用内联结束，这里的 cancelAndJoin 会取消那个已登记的新 load，并等旧任务清理结束
        loader.cancelAndJoin()
        container.add("cancel-finished")
      }
    }.also { runCurrent() }

    val startTime = currentTime
    val exception = runCatching { loader.load { container.add("new-load") } }.exceptionOrNull()
    assertTrue(exception is FLoader.ManualCancellationException)
    assertEquals(startTime, currentTime)
    assertEquals(false, queuedJob.isCompleted)
    assertEquals(emptyList<String>(), container)

    advanceUntilIdle()
    assertEquals(true, queuedJob.isCompleted)
    assertEquals(listOf("old-cleaned", "cancel-finished"), container)
    assertEquals(startTime + 1000, currentTime)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin from cancelled queued caller finally on Unconfined`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    launch {
      loader.load {
        try {
          delay(Long.MAX_VALUE)
        } finally {
          withContext(NonCancellable) { delay(1000) }
          container.add("old-cleaned")
        }
      }
    }.also { runCurrent() }

    val queuedJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { container.add("queued-load") }
      } finally {
        // 排队任务在 cancelAndJoin 的取消调用内联结束，旧任务仍在清理，这里的 cancelAndJoin 等清理结束后返回
        loader.cancelAndJoin()
        container.add("finally-cancel-finished")
      }
    }.also { runCurrent() }

    val startTime = currentTime
    loader.cancelAndJoin()
    container.add("cancel-finished")
    assertEquals(startTime + 1000, currentTime)

    advanceUntilIdle()
    assertEquals(true, queuedJob.isCompleted)
    // 旧任务必须先清理，两个取消方的恢复顺序不限
    assertEquals("old-cleaned", container.first())
    assertEquals(setOf("old-cleaned", "finally-cancel-finished", "cancel-finished"), container.toSet())
    assertEquals(3, container.size)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test
  fun `test cancel when idle`() = runTest {
    val loader = FLoader()
    loader.cancelAndJoin()
    assertEquals(false, loader.isBusyFlow.value)
    loader.load { 1 }.also { result ->
      assertEquals(1, result.getOrThrow())
    }
  }

  @Test
  fun `test cancelAndJoin returns when caller already cancelled and loader idle`() = runTest {
    val loader = FLoader()
    var returned = false
    val caller = launch {
      currentCoroutineContext().cancel()
      loader.cancelAndJoin()
      returned = true
    }
    caller.join()

    assertEquals(true, caller.isCancelled)
    assertEquals(true, returned)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test
  fun `test isBusyFlow value`() = runTest {
    val loader = FLoader()
    assertEquals(false, loader.isBusyFlow.value)
    loader.load {
      assertEquals(true, loader.isBusyFlow.value)
    }.getOrThrow()
    assertEquals(false, loader.isBusyFlow.value)
  }

  @Test
  fun `test isBusyFlow is read only`() {
    // 对外只读，不能强转成 MutableStateFlow 修改状态
    assertEquals(false, FLoader().isBusyFlow is MutableStateFlow<*>)
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin from Unconfined collector when busy starts`() = runTest {
    checkCancelAndJoinFromCollectorWhenBusyStarts(useTryLoad = false)
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin from Unconfined collector when busy starts by tryLoad`() = runTest {
    checkCancelAndJoinFromCollectorWhenBusyStarts(useTryLoad = true)
  }

  @Test(timeout = 10_000)
  fun `test load from Unconfined collector when busy starts`() = runTest {
    checkLoadFromCollectorWhenBusyStarts(useTryLoad = false)
  }

  @Test(timeout = 10_000)
  fun `test load from Unconfined collector when busy starts by tryLoad`() = runTest {
    checkLoadFromCollectorWhenBusyStarts(useTryLoad = true)
  }

  @Test(timeout = 10_000)
  fun `test tryLoad from Unconfined collector when busy starts`() = runTest {
    checkTryLoadFromCollectorWhenBusyStarts(useTryLoad = false)
  }

  @Test(timeout = 10_000)
  fun `test tryLoad from Unconfined collector when busy starts by tryLoad`() = runTest {
    checkTryLoadFromCollectorWhenBusyStarts(useTryLoad = true)
  }

  @Test(timeout = 10_000)
  fun `test Unconfined collector runs after onLoad suspended when caller also on Unconfined`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    val collectorJob = launch(Dispatchers.Unconfined) {
      loader.isBusyFlow.first { it }
      container.add("collector-cancel")
      loader.cancelAndJoin()
      container.add("collector-cancel-finished")
    }

    val callerJob = async(Dispatchers.Unconfined) {
      runCatching {
        loader.load {
          container.add("load-entered")
          delay(Long.MAX_VALUE)
        }
      }.exceptionOrNull()
    }

    // 调用方也在 Unconfined 上时收集者不内联执行，要等调用方挂起才运行，此时已进入 onLoad
    assertTrue(callerJob.await() is FLoader.ManualCancellationException)
    assertEquals(true, collectorJob.isCompleted)
    assertEquals(listOf("load-entered", "collector-cancel", "collector-cancel-finished"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test load from Unconfined collector when busy ends`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    var collectorResult: Result<Int>? = null
    val collectorJob = launch(Dispatchers.Unconfined) {
      loader.isBusyFlow.first { it }
      loader.isBusyFlow.first { !it }
      // 收集者在 isBusyFlow 恢复 false 的同步调用内联执行，此时加载已经结束，这里发起的 load 不影响它的结果
      collectorResult = loader.load {
        container.add("collector-load-entered")
        2
      }
    }

    val result = loader.load {
      container.add("load-returned")
      1
    }

    assertEquals(1, result.getOrThrow())
    assertEquals(true, collectorJob.isCompleted)
    assertEquals(2, collectorResult?.getOrThrow())
    assertEquals(listOf("load-returned", "collector-load-entered"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test cancelAndJoin from Unconfined collector when busy ends`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    val collectorJob = launch(Dispatchers.Unconfined) {
      loader.isBusyFlow.first { it }
      loader.isBusyFlow.first { !it }
      // 收集者在 isBusyFlow 恢复 false 的同步调用内联执行，此时加载已经结束，这里的 cancelAndJoin 没有可取消的任务
      loader.cancelAndJoin()
      container.add("collector-cancel-finished")
    }

    val result = loader.load {
      container.add("load-returned")
      1
    }

    assertEquals(1, result.getOrThrow())
    assertEquals(true, collectorJob.isCompleted)
    assertEquals(listOf("load-returned", "collector-cancel-finished"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(2, loader.tryLoad { 2 }.getOrThrow())
  }

  @Test(timeout = 10_000)
  fun `test tryLoad from Unconfined collector when busy ends`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    var busyInCollector: Boolean? = null
    var collectorResult: Result<Int>? = null
    val collectorJob = launch(Dispatchers.Unconfined) {
      loader.isBusyFlow.first { it }
      loader.isBusyFlow.first { !it }
      // 收集者在 isBusyFlow 恢复 false 的同步调用内联执行，此时加载已经结束，tryLoad 不会判忙
      busyInCollector = loader.isBusy()
      collectorResult = runCatching {
        loader.tryLoad {
          container.add("collector-tryLoad")
          2
        }.getOrThrow()
      }
    }

    val result = loader.load {
      container.add("load-returned")
      1
    }

    assertEquals(1, result.getOrThrow())
    assertEquals(true, collectorJob.isCompleted)
    assertEquals(false, busyInCollector)
    assertEquals(2, collectorResult?.getOrThrow())
    assertEquals(listOf("load-returned", "collector-tryLoad"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
  }

  @Test
  fun `test safeRunCatching`() = runTest {
    safeRunCatching { 1 }.also { result ->
      assertEquals(1, result.getOrThrow())
    }

    val cause = BusinessException(4)
    safeRunCatching { throw cause }.also { result ->
      assertSame(cause, result.exceptionOrNull())
    }

    val error = AssertionError("block failed")
    safeRunCatching { throw error }.also { result ->
      assertSame(error, result.exceptionOrNull())
    }

    val cancellation = CustomCancellationException()
    runCatching {
      safeRunCatching { throw cancellation }
    }.also { result ->
      assertSame(cancellation, result.exceptionOrNull())
    }
  }

  // 反射读取私有字段
  private fun Any.readField(name: String): Any {
    return checkNotNull(javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(this))
  }

  private suspend fun TestScope.checkOtherLoaderCancelledInBlock(replace: Boolean) {
    val loader = FLoader()
    val otherLoader = FLoader()
    var exceptionInBlock: Throwable? = null
    var loadException: Throwable? = null

    val job = launch {
      loadException = runCatching {
        loader.load {
          try {
            otherLoader.load { delay(Long.MAX_VALUE) }
          } catch (e: CancellationException) {
            exceptionInBlock = e
            throw e
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }
    assertEquals(true, loader.isBusyFlow.value)
    assertEquals(true, otherLoader.isBusyFlow.value)

    if (replace) {
      otherLoader.load { 2 }.also { assertEquals(2, it.getOrThrow()) }
    } else {
      otherLoader.cancelAndJoin()
    }
    job.join()

    // 内层 Loader 被别处取消时，外层 load 原样抛出内层的取消异常，而不是返回 Result.failure；调用方协程本身不会被取消
    val expectedType = if (replace) FLoader.ReplacedCancellationException::class else FLoader.ManualCancellationException::class
    assertEquals(expectedType, exceptionInBlock!!::class)
    assertEquals(expectedType, loadException!!::class)
    assertEquals(false, job.isCancelled)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(false, otherLoader.isBusyFlow.value)
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
    assertEquals(4, otherLoader.tryLoad { 4 }.getOrThrow())
  }

  private suspend fun TestScope.checkCallerCancelledAfterCancelled(replace: Boolean) {
    val loader = FLoader()
    val releaseCleanup = CompletableDeferred<Unit>()
    var exceptionInBlock: Throwable? = null
    var loadException: Throwable? = null
    val firstJob = launch {
      loadException = runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } catch (e: CancellationException) {
            exceptionInBlock = e
            throw e
          } finally {
            withContext(NonCancellable) { releaseCleanup.await() }
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      val nextJob = async {
        if (replace) {
          loader.load { 2 }.getOrThrow()
        } else {
          loader.cancelAndJoin()
          2
        }
      }.also { runCurrent() }
      assertEquals(false, firstJob.isCompleted)
      assertEquals(false, nextJob.isCompleted)

      firstJob.cancel(CustomCancellationException())
      runCurrent()
      assertEquals(true, firstJob.isCancelled)
      assertEquals(false, firstJob.isCompleted)

      releaseCleanup.complete(Unit)
      firstJob.join()
      assertEquals(2, nextJob.await())

      // 先被替换或被 cancelAndJoin 取消再被调用方取消的加载保留最先的取消原因
      val expectedType = if (replace) FLoader.ReplacedCancellationException::class else FLoader.ManualCancellationException::class
      assertEquals(expectedType, exceptionInBlock!!::class)
      assertEquals(expectedType, loadException!!::class)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
    }
  }

  private suspend fun TestScope.checkOtherCancellationAfterCancelled(replace: Boolean) {
    val loader = FLoader()
    var exceptionInBlock: Throwable? = null
    val job = async {
      runCatching {
        loader.load {
          try {
            delay(Long.MAX_VALUE)
          } catch (e: CancellationException) {
            exceptionInBlock = e
            throw CustomCancellationException(2)
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    if (replace) {
      loader.load { 2 }.also { assertEquals(2, it.getOrThrow()) }
    } else {
      loader.cancelAndJoin()
    }

    // 取消后 onLoad 抛出其他取消异常，仍保留最先的取消原因
    val expectedType = if (replace) FLoader.ReplacedCancellationException::class else FLoader.ManualCancellationException::class
    assertEquals(expectedType, exceptionInBlock!!::class)
    assertEquals(expectedType, job.await()!!::class)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
  }

  private suspend fun TestScope.checkTimeoutInCleanupAfterCallerTimeout(useTryLoad: Boolean) {
    val loader = FLoader()
    var exceptionInBlock: Throwable? = null
    var cleanupException: Throwable? = null
    val onLoad: suspend () -> Unit = {
      try {
        delay(Long.MAX_VALUE)
      } catch (e: CancellationException) {
        exceptionInBlock = e
        throw e
      } finally {
        withContext(NonCancellable) {
          try {
            withTimeout(10) { delay(Long.MAX_VALUE) }
          } catch (e: TimeoutCancellationException) {
            cleanupException = e
            throw e
          }
        }
      }
    }

    // withTimeoutOrNull 只在超时异常属于自己时返回 null，否则原样抛出
    val result = withTimeoutOrNull(100) {
      if (useTryLoad) loader.tryLoad(onLoad) else loader.load(onLoad)
    }

    // 调用方超时后清理中再次超时，仍保留调用方的超时
    assertTrue(exceptionInBlock is TimeoutCancellationException)
    assertTrue(cleanupException is TimeoutCancellationException)
    assertNull(result)
    assertEquals(110, currentTime)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
  }

  // load 与 tryLoad 的登记路径不同，需分别验证调用方取消后仍占住 Loader 直到清理结束
  private suspend fun TestScope.checkLoadAfterCallerCancelledCleanup(useTryLoad: Boolean, cancel: Boolean) {
    val loader = FLoader()
    val cause = CustomCancellationException()
    val releaseCleanup = CompletableDeferred<Unit>()
    val container = mutableListOf<String>()
    var exceptionInBlock: Throwable? = null
    var loadException: Throwable? = null
    val onLoad: suspend () -> Unit = {
      try {
        delay(Long.MAX_VALUE)
      } catch (e: CancellationException) {
        exceptionInBlock = e
        throw e
      } finally {
        withContext(NonCancellable) { releaseCleanup.await() }
        container.add("old-cleaned")
      }
    }
    val firstJob = launch {
      loadException = runCatching {
        if (useTryLoad) loader.tryLoad(onLoad) else loader.load(onLoad)
      }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      firstJob.cancel(cause)
      runCurrent()
      assertSame(cause, exceptionInBlock)
      assertEquals(false, firstJob.isCompleted)
      assertEquals(true, loader.isBusyFlow.value)

      // 调用方已取消但旧任务仍在清理，新的 load 和 cancelAndJoin 必须等待，tryLoad 立即判忙
      val nextJob = async {
        if (cancel) {
          loader.cancelAndJoin()
          container.add("cancel-finished")
          2
        } else {
          loader.load {
            container.add("new-load")
            2
          }.getOrThrow()
        }
      }.also { runCurrent() }
      assertEquals(false, nextJob.isCompleted)
      assertEquals(emptyList<String>(), container)
      assertTrue(runCatching { loader.tryLoad { 3 } }.exceptionOrNull() is FLoader.BusyCancellationException)

      releaseCleanup.complete(Unit)
      assertEquals(2, nextJob.await())
      firstJob.join()
      // 先被调用方取消再被新的 load 替换或被 cancelAndJoin 取消的加载保留调用方的取消原因
      assertSame(cause, loadException)
      assertEquals(true, firstJob.isCancelled)
      assertEquals(if (cancel) listOf("old-cleaned", "cancel-finished") else listOf("old-cleaned", "new-load"), container)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
    }
  }

  // load 与 tryLoad 的登记路径不同，需分别验证 NonCancellable 内仍会被取消。
  // 回归时调用方不会结束，runTest 的超时也结束不了它，调用处用超时让测试失败而不是卡住。
  private suspend fun TestScope.checkLoadInNonCancellableCancelled(useTryLoad: Boolean, replace: Boolean) {
    val loader = FLoader()
    val container = mutableListOf<String>()
    var exceptionInBlock: Throwable? = null
    var loadException: Throwable? = null
    val onLoad: suspend () -> Unit = {
      try {
        delay(Long.MAX_VALUE)
      } catch (e: CancellationException) {
        exceptionInBlock = e
        throw e
      } finally {
        container.add("cleaned")
      }
    }

    val job = launch {
      withContext(NonCancellable) {
        loadException = runCatching {
          if (useTryLoad) loader.tryLoad(onLoad) else loader.load(onLoad)
        }.exceptionOrNull()
      }
    }.also { runCurrent() }
    assertEquals(true, loader.isBusyFlow.value)

    if (replace) {
      loader.load {
        container.add("new-load")
        2
      }.also { assertEquals(2, it.getOrThrow()) }
    } else {
      loader.cancelAndJoin()
    }
    job.join()

    // NonCancellable 只阻止调用方取消，加载仍会被 cancelAndJoin 或新的 load 取消
    val expectedType = if (replace) FLoader.ReplacedCancellationException::class else FLoader.ManualCancellationException::class
    assertEquals(expectedType, exceptionInBlock!!::class)
    assertEquals(expectedType, loadException!!::class)
    assertEquals(false, job.isCancelled)
    assertEquals(if (replace) listOf("cleaned", "new-load") else listOf("cleaned"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
  }

  // load 与 tryLoad 的登记路径不同，需分别验证收集者在 isBusyFlow 变为 true 时内联取消
  private suspend fun TestScope.checkCancelAndJoinFromCollectorWhenBusyStarts(useTryLoad: Boolean) {
    val loader = FLoader()
    val container = mutableListOf<String>()
    val onLoad: suspend () -> Unit = {
      container.add("load-entered")
      delay(Long.MAX_VALUE)
    }
    val collectorJob = launch(Dispatchers.Unconfined) {
      loader.isBusyFlow.first { it }
      // 收集者在 isBusyFlow 变为 true 的同步调用内联执行，此时加载已登记但尚未进入 onLoad
      container.add("collector-cancel")
      loader.cancelAndJoin()
      container.add("collector-cancel-finished")
    }

    val exception = runCatching {
      if (useTryLoad) loader.tryLoad(onLoad) else loader.load(onLoad)
    }.exceptionOrNull()

    // 取消早于 onLoad，onLoad 不会执行
    assertTrue(exception is FLoader.ManualCancellationException)
    assertEquals(true, collectorJob.isCompleted)
    assertEquals(listOf("collector-cancel", "collector-cancel-finished"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  // load 与 tryLoad 的登记路径不同，需分别验证收集者在 isBusyFlow 变为 true 时内联替换
  private suspend fun TestScope.checkLoadFromCollectorWhenBusyStarts(useTryLoad: Boolean) {
    val loader = FLoader()
    val container = mutableListOf<String>()
    var collectorResult: Result<Int>? = null
    val onLoad: suspend () -> Unit = {
      container.add("load-entered")
      delay(Long.MAX_VALUE)
    }
    val collectorJob = launch(Dispatchers.Unconfined) {
      loader.isBusyFlow.first { it }
      // 收集者在 isBusyFlow 变为 true 的同步调用内联执行，这里发起的 load 会替换尚未进入 onLoad 的加载
      container.add("collector-load")
      collectorResult = loader.load {
        container.add("collector-load-entered")
        2
      }
    }

    val exception = runCatching {
      if (useTryLoad) loader.tryLoad(onLoad) else loader.load(onLoad)
    }.exceptionOrNull()

    // 替换早于 onLoad，onLoad 不会执行
    assertTrue(exception is FLoader.ReplacedCancellationException)
    assertEquals(true, collectorJob.isCompleted)
    assertEquals(2, collectorResult?.getOrThrow())
    assertEquals(listOf("collector-load", "collector-load-entered"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
  }

  // load 与 tryLoad 的登记路径不同，需分别验证收集者在 isBusyFlow 变为 true 时内联调用的 tryLoad 判忙
  private suspend fun TestScope.checkTryLoadFromCollectorWhenBusyStarts(useTryLoad: Boolean) {
    val loader = FLoader()
    val container = mutableListOf<String>()
    var tryLoadCause: Throwable? = null
    val onLoad: suspend () -> Int = {
      container.add("load-entered")
      1
    }
    val collectorJob = launch(Dispatchers.Unconfined) {
      loader.isBusyFlow.first { it }
      // 收集者在 isBusyFlow 变为 true 的同步调用内联执行，此时加载已登记但尚未进入 onLoad，tryLoad 必须立即判忙
      container.add("collector-tryLoad")
      tryLoadCause = runCatching { loader.tryLoad { container.add("collector-tryLoad-entered") } }.exceptionOrNull()
    }

    val result = if (useTryLoad) loader.tryLoad(onLoad) else loader.load(onLoad)

    // 判忙不影响即将进入 onLoad 的加载
    assertEquals(1, result.getOrThrow())
    assertEquals(true, collectorJob.isCompleted)
    assertTrue(tryLoadCause is FLoader.BusyCancellationException)
    assertEquals(listOf("collector-tryLoad", "load-entered"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(2, loader.tryLoad { 2 }.getOrThrow())
  }

  @Test
  fun `test load when cancelled by cancel`() = runTest {
    val loader = FLoader()
    val releaseCleanup = CompletableDeferred<Unit>()
    var exceptionInBlock: Throwable? = null

    try {
      loader.isBusyFlow.test {
        assertEquals(false, awaitItem())
        val job = async {
          runCatching {
            loader.load {
              try {
                awaitCancellation()
              } catch (e: CancellationException) {
                exceptionInBlock = e
                throw e
              } finally {
                withContext(NonCancellable) { releaseCleanup.await() }
              }
            }
          }.exceptionOrNull()
        }.also { runCurrent() }
        assertEquals(true, awaitItem())

        // cancel 不等待清理完成，返回时仍为忙，tryLoad 判忙
        loader.cancel()
        runCurrent()
        assertEquals(false, job.isCompleted)
        assertEquals(true, loader.isBusy())
        assertEquals(true, loader.isBusyFlow.value)
        assertTrue(runCatching { loader.tryLoad { 2 } }.exceptionOrNull() is FLoader.BusyCancellationException)
        expectNoEvents()

        releaseCleanup.complete(Unit)
        assertTrue(exceptionInBlock is FLoader.ManualCancellationException)
        assertEquals("Cancelled manually", exceptionInBlock?.message)
        job.await().also { cause ->
          assertTrue(cause is FLoader.ManualCancellationException)
          assertEquals("Cancelled manually", cause?.message)
        }
        assertEquals(false, awaitItem())
        assertEquals(false, loader.isBusy())
      }
    } finally {
      releaseCleanup.complete(Unit)
    }
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
  }

  @Test
  fun `test tryLoad when cancelled by cancel`() = runTest {
    val loader = FLoader()
    val releaseCleanup = CompletableDeferred<Unit>()

    val job = async {
      runCatching {
        loader.tryLoad<Unit> {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) { releaseCleanup.await() }
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      loader.cancel()
      runCurrent()
      assertEquals(false, job.isCompleted)
      assertEquals(true, loader.isBusy())
      assertTrue(runCatching { loader.tryLoad { 2 } }.exceptionOrNull() is FLoader.BusyCancellationException)

      releaseCleanup.complete(Unit)
      assertTrue(job.await() is FLoader.ManualCancellationException)
      assertEquals(false, loader.isBusy())
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
    }
  }

  @Test
  fun `test cancel cancels queued load without affecting later load`() = runTest {
    val loader = FLoader()
    val releaseCleanup = CompletableDeferred<Unit>()
    val container = mutableListOf<String>()

    val firstJob = async {
      runCatching {
        loader.load {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) { releaseCleanup.await() }
            container.add("first-cleaned")
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    val replacedJob = async {
      runCatching { loader.load { container.add("replaced-entered") } }.exceptionOrNull()
    }.also { runCurrent() }

    val queuedJob = async {
      runCatching { loader.load { container.add("queued-entered") } }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      assertTrue(replacedJob.await() is FLoader.ReplacedCancellationException)
      loader.cancel()
      assertTrue(queuedJob.await() is FLoader.ManualCancellationException)
      assertEquals(false, firstJob.isCompleted)

      // cancel 之后发起的新 load 不受影响，等待旧任务清理结束后执行
      val laterJob = async {
        loader.load {
          container.add("later-entered")
          4
        }.getOrThrow()
      }.also { runCurrent() }
      assertEquals(false, laterJob.isCompleted)
      assertEquals(emptyList<String>(), container)

      releaseCleanup.complete(Unit)
      assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)
      assertEquals(4, laterJob.await())
      assertEquals(listOf("first-cleaned", "later-entered"), container)
      assertEquals(false, loader.isBusyFlow.value)
    } finally {
      releaseCleanup.complete(Unit)
    }
  }

  @Test
  fun `test cancel preserves cause when followed by cancelAndJoin or caller cancel`() = runTest {
    val loader = FLoader()
    val releaseCleanup = CompletableDeferred<Unit>()
    var exceptionInBlock: Throwable? = null
    var loadException: Throwable? = null

    val firstJob = launch {
      loadException = runCatching {
        loader.load {
          try {
            awaitCancellation()
          } catch (e: CancellationException) {
            exceptionInBlock = e
            throw CustomCancellationException(9)
          } finally {
            withContext(NonCancellable) { releaseCleanup.await() }
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      loader.cancel()
      runCurrent()
      assertTrue(exceptionInBlock is FLoader.ManualCancellationException)

      val joinJob = launch { loader.cancelAndJoin() }.also { runCurrent() }
      assertEquals(false, joinJob.isCompleted)
      firstJob.cancel(CustomCancellationException(10))

      releaseCleanup.complete(Unit)
      joinJob.join()
      firstJob.join()
      // 保留首次 cancel 的取消原因，且之后调用的 cancelAndJoin 仍等待清理完成
      assertTrue(loadException is FLoader.ManualCancellationException)
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(2, loader.tryLoad { 2 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
    }
  }

  @Test
  fun `test cancel in block cancels current load even without suspension`() = runTest {
    val loader = FLoader()
    // onLoad 内调用 cancel 后即使不挂起直接返回，也抛出 ManualCancellationException 而不是成功结果
    val loadCause = runCatching {
      loader.load {
        loader.cancel()
        1
      }
    }.exceptionOrNull()
    assertTrue(loadCause is FLoader.ManualCancellationException)
    assertEquals(false, loader.isBusy())
    assertEquals(false, loader.isBusyFlow.value)

    // tryLoad 与在子协程中调用 cancel 同理
    val tryLoadCause = runCatching {
      loader.tryLoad {
        CoroutineScope(currentCoroutineContext()).launch {
          loader.cancel()
        }
        awaitCancellation()
      }
    }.exceptionOrNull()
    assertTrue(tryLoadCause is FLoader.ManualCancellationException)
    assertEquals(false, loader.isBusy())
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(3, loader.tryLoad { 3 }.getOrThrow())
  }

  @Test
  fun `test cancel in block also cancels queued load and preserves replaced cause`() = runTest {
    val loader = FLoader()
    val releaseCleanup = CompletableDeferred<Unit>()
    var queuedEntered = false

    val firstJob = async {
      runCatching {
        loader.load {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              releaseCleanup.await()
              // 回调内调用 cancel 会一并取消已在等待的新 load
              loader.cancel()
            }
          }
        }
      }.exceptionOrNull()
    }.also { runCurrent() }

    val queuedJob = async {
      runCatching { loader.load { queuedEntered = true } }.exceptionOrNull()
    }.also { runCurrent() }

    try {
      releaseCleanup.complete(Unit)
      assertTrue(queuedJob.await() is FLoader.ManualCancellationException)
      assertEquals(false, queuedEntered)
      assertTrue(firstJob.await() is FLoader.ReplacedCancellationException)
      assertEquals(false, loader.isBusy())
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(2, loader.tryLoad { 2 }.getOrThrow())
    } finally {
      releaseCleanup.complete(Unit)
    }
  }

  @Test
  fun `test cancel when idle does not affect state`() = runTest {
    val loader = FLoader()
    loader.isBusyFlow.test {
      assertEquals(false, awaitItem())
      loader.cancel()
      assertEquals(false, loader.isBusy())
      expectNoEvents()
      assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
      assertEquals(true, awaitItem())
      assertEquals(false, awaitItem())
    }
  }

  @Test(timeout = 10_000)
  fun `test load from cancelled caller finally on Unconfined when cancelled by cancel`() = runTest {
    val loader = FLoader()
    val releaseLoad = CompletableDeferred<Unit>()
    val container = mutableListOf<String>()
    var finallyResult: Result<Int>? = null
    val firstJob = launch(Dispatchers.Unconfined) {
      try {
        loader.load { awaitCancellation() }
      } finally {
        // 旧任务在 cancel 的取消调用内联结束并清空登记，这里发起的 load 不受本次 cancel 影响
        finallyResult = runCatching {
          loader.load {
            container.add("finally-load")
            releaseLoad.await()
            2
          }.getOrThrow()
        }
      }
    }.also { runCurrent() }

    try {
      loader.cancel()
      container.add("cancel-returned")
      assertNull(finallyResult)
      assertEquals(false, firstJob.isCompleted)
      assertEquals(true, loader.isBusyFlow.value)
      assertEquals(listOf("finally-load", "cancel-returned"), container)

      releaseLoad.complete(Unit)
      firstJob.join()
      assertEquals(2, finallyResult?.getOrThrow())
      assertEquals(false, loader.isBusyFlow.value)
      assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
    } finally {
      releaseLoad.complete(Unit)
    }
  }

  @Test(timeout = 10_000)
  fun `test cancel from Unconfined collector when busy starts`() = runTest {
    checkCancelFromCollectorWhenBusyStarts(useTryLoad = false)
  }

  @Test(timeout = 10_000)
  fun `test cancel from Unconfined collector when busy starts by tryLoad`() = runTest {
    checkCancelFromCollectorWhenBusyStarts(useTryLoad = true)
  }

  @Test(timeout = 10_000)
  fun `test cancel from Unconfined collector when busy ends`() = runTest {
    val loader = FLoader()
    val container = mutableListOf<String>()
    val collectorJob = launch(Dispatchers.Unconfined) {
      loader.isBusyFlow.first { it }
      loader.isBusyFlow.first { !it }
      loader.cancel()
      container.add("collector-cancel-returned")
    }

    val result = loader.load {
      container.add("load-returned")
      1
    }

    assertEquals(1, result.getOrThrow())
    assertEquals(true, collectorJob.isCompleted)
    assertEquals(listOf("load-returned", "collector-cancel-returned"), container)
    assertEquals(false, loader.isBusyFlow.value)
    assertEquals(2, loader.tryLoad { 2 }.getOrThrow())
  }

  @Test
  fun `test load with cancelRunning false waits for running tryLoad to finish`() {
    runTest {
      val loader = FLoader()
      val container = mutableListOf<String>()
      val releaseFirst = CompletableDeferred<Unit>()

      loader.isBusyFlow.test {
        assertEquals(false, awaitItem())

        val first = async {
          loader.tryLoad {
            container.add("first-start")
            releaseFirst.await()
            container.add("first-end")
            1
          }
        }.also { runCurrent() }

        assertEquals(true, awaitItem())

        val second = async {
          loader.load(cancelRunning = false) {
            container.add("second-run")
            2
          }
        }.also { runCurrent() }

        // 运行中的 tryLoad 未被取消，新任务排队等待，期间持续判忙且状态流无多余翻转
        assertEquals(false, first.isCancelled)
        assertEquals(false, first.isCompleted)
        assertEquals(false, second.isCompleted)
        assertEquals(true, loader.isBusy())
        assertTrue(runCatching { loader.tryLoad { 3 } }.exceptionOrNull() is FLoader.BusyCancellationException)
        assertEquals(listOf("first-start"), container)
        expectNoEvents()

        releaseFirst.complete(Unit)
        assertEquals(1, first.await().getOrThrow())
        assertEquals(2, second.await().getOrThrow())
        assertEquals(listOf("first-start", "first-end", "second-run"), container)
        assertEquals(false, awaitItem())
        assertEquals(false, loader.isBusy())
      }
    }
  }

  @Test
  fun `test load with cancelRunning false waits for running load to finish`() {
    runTest {
      val loader = FLoader()
      val container = mutableListOf<String>()
      val releaseFirst = CompletableDeferred<Unit>()

      val first = async {
        loader.load {
          container.add("first-start")
          releaseFirst.await()
          container.add("first-end")
          1
        }
      }.also { runCurrent() }

      val second = async {
        loader.load(cancelRunning = false) {
          container.add("second-run")
          2
        }
      }.also { runCurrent() }

      assertEquals(false, first.isCancelled)
      assertEquals(false, second.isCompleted)

      releaseFirst.complete(Unit)
      assertEquals(1, first.await().getOrThrow())
      assertEquals(2, second.await().getOrThrow())
      assertEquals(listOf("first-start", "first-end", "second-run"), container)
      assertEquals(false, loader.isBusy())
    }
  }

  @Test
  fun `test load with cancelRunning false runs after running tryLoad fails or cancels`() {
    runTest {
      val loader = FLoader()
      val businessError = BusinessException(10)
      val releaseFirst = CompletableDeferred<Unit>()

      val firstFail = async {
        loader.tryLoad<Int> {
          releaseFirst.await()
          throw businessError
        }
      }.also { runCurrent() }

      val secondAfterFail = async {
        loader.load(cancelRunning = false) { 2 }
      }.also { runCurrent() }

      releaseFirst.complete(Unit)
      assertSame(businessError, firstFail.await().exceptionOrNull())
      assertEquals(2, secondAfterFail.await().getOrThrow())
      assertEquals(false, loader.isBusy())

      val cancelCause = CustomCancellationException(20)
      val releaseCancelTask = CompletableDeferred<Unit>()

      val firstCancel = async {
        runCatching {
          loader.tryLoad<Int> {
            releaseCancelTask.await()
            throw cancelCause
          }
        }.exceptionOrNull()
      }.also { runCurrent() }

      val secondAfterCancel = async {
        loader.load(cancelRunning = false) { 3 }
      }.also { runCurrent() }

      releaseCancelTask.complete(Unit)
      assertSame(cancelCause, firstCancel.await())
      assertEquals(3, secondAfterCancel.await().getOrThrow())
      assertEquals(false, loader.isBusy())
    }
  }

  @Test
  fun `test load with cancelRunning false replaces queued load without cancelling running task`() {
    runTest {
      val loader = FLoader()
      val container = mutableListOf<String>()
      val releaseFirst = CompletableDeferred<Unit>()

      val first = async {
        loader.tryLoad {
          container.add("first-start")
          releaseFirst.await()
          container.add("first-end")
          1
        }
      }.also { runCurrent() }

      val queued1 = async {
        runCatching {
          loader.load(cancelRunning = false) {
            container.add("queued1-run")
            2
          }
        }.exceptionOrNull()
      }.also { runCurrent() }

      val queued2 = async {
        loader.load(cancelRunning = false) {
          container.add("queued2-run")
          3
        }
      }.also { runCurrent() }

      // 旧排队任务立即被替换退出，正在运行的 tryLoad 保持运行不受影响
      assertEquals(true, queued1.isCompleted)
      assertTrue(queued1.await() is FLoader.ReplacedCancellationException)
      assertEquals(false, first.isCancelled)
      assertEquals(false, first.isCompleted)
      assertEquals(false, queued2.isCompleted)
      assertEquals(true, loader.isBusy())

      releaseFirst.complete(Unit)
      assertEquals(1, first.await().getOrThrow())
      assertEquals(3, queued2.await().getOrThrow())
      assertEquals(listOf("first-start", "first-end", "queued2-run"), container)
      assertEquals(false, loader.isBusy())
    }
  }

  @Test
  fun `test load with cancelRunning true cancels both running task and queued cancelRunning false load`() {
    runTest {
      val loader = FLoader()
      val container = mutableListOf<String>()
      val releaseCleanup = CompletableDeferred<Unit>()
      var cleanupStarted = false

      val first = async {
        runCatching {
          loader.tryLoad {
            container.add("first-start")
            try {
              awaitCancellation()
            } finally {
              withContext(NonCancellable) {
                cleanupStarted = true
                releaseCleanup.await()
                container.add("first-cleaned")
              }
            }
          }
        }.exceptionOrNull()
      }.also { runCurrent() }

      try {
        val queued = async {
          runCatching {
            loader.load(cancelRunning = false) {
              container.add("queued-run")
              2
            }
          }.exceptionOrNull()
        }.also { runCurrent() }

        assertEquals(false, cleanupStarted)
        assertEquals(false, queued.isCompleted)

        val latest = async {
          loader.load {
            container.add("latest-run")
            3
          }
        }.also { runCurrent() }

        assertEquals(true, queued.isCompleted)
        assertTrue(queued.await() is FLoader.ReplacedCancellationException)
        assertEquals(true, cleanupStarted)
        assertEquals(false, first.isCompleted)
        assertEquals(false, latest.isCompleted)

        releaseCleanup.complete(Unit)
        assertTrue(first.await() is FLoader.ReplacedCancellationException)
        assertEquals(3, latest.await().getOrThrow())
        assertEquals(listOf("first-start", "first-cleaned", "latest-run"), container)
        assertEquals(false, loader.isBusy())
      } finally {
        releaseCleanup.complete(Unit)
      }
    }
  }

  @Test
  fun `test load with cancelRunning true cancels running task after queued cancelRunning false caller cancelled`() {
    runTest {
      val loader = FLoader()
      val container = mutableListOf<String>()
      val releaseCleanup = CompletableDeferred<Unit>()
      val callerCause = CustomCancellationException(30)
      var cleanupStarted = false
      var queuedCause: Throwable? = null

      val first = async {
        runCatching {
          loader.tryLoad {
            container.add("first-start")
            try {
              awaitCancellation()
            } finally {
              withContext(NonCancellable) {
                cleanupStarted = true
                releaseCleanup.await()
                container.add("first-cleaned")
              }
            }
          }
        }.exceptionOrNull()
      }.also { runCurrent() }

      try {
        val queued = launch {
          try {
            loader.load(cancelRunning = false) {
              container.add("queued-run")
            }
          } catch (e: CancellationException) {
            queuedCause = e
            throw e
          }
        }.also { runCurrent() }

        // 排队等待方自行取消退出后，运行任务仍未取消且保持忙碌
        queued.cancel(callerCause)
        runCurrent()
        assertEquals(true, queued.isCompleted)
        assertSame(callerCause, queuedCause)
        assertEquals(false, cleanupStarted)
        assertEquals(true, loader.isBusy())
        assertEquals(true, loader.isBusyFlow.value)
        assertTrue(runCatching { loader.tryLoad { 0 } }.exceptionOrNull() is FLoader.BusyCancellationException)

        // 后续普通 load 仍须取消正在运行的任务并等待其清理结束
        val latest = async {
          loader.load {
            container.add("latest-run")
            3
          }
        }.also { runCurrent() }

        assertEquals(true, cleanupStarted)
        assertEquals(false, latest.isCompleted)

        releaseCleanup.complete(Unit)
        assertTrue(first.await() is FLoader.ReplacedCancellationException)
        assertEquals(3, latest.await().getOrThrow())
        assertEquals(listOf("first-start", "first-cleaned", "latest-run"), container)
        assertEquals(false, loader.isBusy())
      } finally {
        releaseCleanup.complete(Unit)
      }
    }
  }

  @Test
  fun `test already cancelled caller of load with cancelRunning false does not affect running or queued task`() {
    runTest {
      val loader = FLoader()
      val callerCause = CustomCancellationException(40)

      // 空闲时已取消的调用方直接抛出自身取消原因且不变忙
      val idleThrown = runCatching {
        coroutineScope {
          currentCoroutineContext().cancel(callerCause)
          loader.load(cancelRunning = false) { 1 }
        }
      }.exceptionOrNull()
      assertSame(callerCause, idleThrown)
      assertEquals(false, loader.isBusy())

      val releaseFirst = CompletableDeferred<Unit>()
      val first = async {
        loader.tryLoad {
          releaseFirst.await()
          1
        }
      }.also { runCurrent() }

      val queued = async {
        loader.load(cancelRunning = false) { 2 }
      }.also { runCurrent() }

      var thrown: Throwable? = null
      val cancelledCaller = launch {
        thrown = runCatching {
          currentCoroutineContext().cancel(callerCause)
          loader.load(cancelRunning = false) { 3 }
        }.exceptionOrNull()
      }.also { runCurrent() }

      cancelledCaller.join()
      assertSame(callerCause, thrown)
      assertEquals(false, first.isCancelled)
      assertEquals(false, queued.isCancelled)

      releaseFirst.complete(Unit)
      assertEquals(1, first.await().getOrThrow())
      assertEquals(2, queued.await().getOrThrow())
      assertEquals(false, loader.isBusy())
    }
  }

  @Test
  fun `test cancel and cancelAndJoin cancel running task and queued cancelRunning false load`() {
    runTest {
      for (useJoin in listOf(false, true)) {
        val loader = FLoader()
        val releaseCleanup = CompletableDeferred<Unit>()
        var cleanupStarted = false
        var queuedEntered = false

        val first = async {
          runCatching {
            loader.tryLoad {
              try {
                awaitCancellation()
              } finally {
                withContext(NonCancellable) {
                  cleanupStarted = true
                  releaseCleanup.await()
                }
              }
            }
          }.exceptionOrNull()
        }.also { runCurrent() }

        val queued = async {
          runCatching {
            loader.load(cancelRunning = false) { queuedEntered = true }
          }.exceptionOrNull()
        }.also { runCurrent() }

        try {
          assertEquals(false, cleanupStarted)
          if (useJoin) {
            val cancelJob = launch { loader.cancelAndJoin() }.also { runCurrent() }
            assertEquals(true, queued.isCompleted)
            assertTrue(queued.await() is FLoader.ManualCancellationException)
            assertEquals(false, queuedEntered)
            assertEquals(true, cleanupStarted)
            assertEquals(false, cancelJob.isCompleted)

            releaseCleanup.complete(Unit)
            cancelJob.join()
            assertTrue(first.await() is FLoader.ManualCancellationException)
            assertEquals(false, loader.isBusy())
          } else {
            loader.cancel()
            runCurrent()
            assertEquals(true, queued.isCompleted)
            assertTrue(queued.await() is FLoader.ManualCancellationException)
            assertEquals(false, queuedEntered)
            assertEquals(true, cleanupStarted)
            assertEquals(false, first.isCompleted)
            assertEquals(true, loader.isBusy())

            releaseCleanup.complete(Unit)
            assertTrue(first.await() is FLoader.ManualCancellationException)
            assertEquals(false, loader.isBusy())
          }
        } finally {
          releaseCleanup.complete(Unit)
        }
      }
    }
  }

  @Test
  fun `test nested load with cancelRunning false throws and keeps outer load replaceable`() {
    runTest {
      val loader = FLoader()
      val nestedChecked = CompletableDeferred<Throwable?>()

      val outer = async {
        runCatching {
          loader.tryLoad {
            val nestedError = runCatching {
              loader.load(cancelRunning = false) { 2 }
            }.exceptionOrNull()
            nestedChecked.complete(nestedError)
            awaitCancellation()
          }
        }.exceptionOrNull()
      }.also { runCurrent() }

      val nestedCause = nestedChecked.await()
      assertTrue(nestedCause is IllegalStateException)
      assertEquals("Nested invoke", nestedCause?.message)
      assertEquals(false, outer.isCompleted)

      // 嵌套调用被拦截后不得破坏外层任务登记，后续 load 仍能取消并替换外层
      assertEquals(3, loader.load { 3 }.getOrThrow())
      assertTrue(outer.await() is FLoader.ReplacedCancellationException)
      assertEquals(false, loader.isBusy())
    }
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun TestScope.checkCancelFromCollectorWhenBusyStarts(useTryLoad: Boolean) {
  val loader = FLoader()
  val container = mutableListOf<String>()
  val onLoad: suspend () -> Unit = {
    container.add("load-entered")
    awaitCancellation()
  }
  val collectorJob = launch(Dispatchers.Unconfined) {
    loader.isBusyFlow.first { it }
    // 收集者在 isBusyFlow 变为 true 的同步调用内联执行，此时加载已登记但尚未进入 onLoad
    container.add("collector-cancel")
    loader.cancel()
  }

  val exception = runCatching {
    if (useTryLoad) loader.tryLoad(onLoad) else loader.load(onLoad)
  }.exceptionOrNull()

  assertTrue(exception is FLoader.ManualCancellationException)
  assertEquals(true, collectorJob.isCompleted)
  assertEquals(listOf("collector-cancel"), container)
  assertEquals(false, loader.isBusyFlow.value)
  assertEquals(1, loader.tryLoad { 1 }.getOrThrow())
}
