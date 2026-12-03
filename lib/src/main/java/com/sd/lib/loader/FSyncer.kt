package com.sd.lib.loader

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.cancellation.CancellationException

/** 协调多个协程共享同一次同步结果 */
interface FSyncer<T> {
  /**
   * 触发或等待同步完成并返回结果
   *
   * 当前没有协程在等待时触发同步任务，否则直接等待当前同步任务的结果；
   * 同步任务一旦发起，即使所有调用方都取消也会继续执行。
   * 调用方自身被取消时抛出其取消异常，不影响其他等待中的调用方。
   *
   * 同步回调在主线程执行，返回值包装为[Result.success]，普通异常包装为[Result.failure]，[CancellationException]原样抛出；
   * 同步会等回调内用当前协程上下文启动的子协程结束，子协程的普通异常同样包装为[Result.failure]。
   *
   * 同步回调内不能调用同一实例的[sync]，否则抛出[IllegalStateException]，不捕获的话会包装为[Result.failure]。
   * 嵌套检测依赖协程上下文，通过[runBlocking]、新线程或新的根协程作用域调用时检测不到，可能死锁。
   * 在同步回调内启动的协程如果继承了上下文但换成独立`Job`，同步结束后调用[sync]仍会抛出[IllegalStateException]。
   */
  suspend fun sync(): Result<T>
}

/**
 * 创建一个[FSyncer]
 *
 * @param cancelJobWhenFirstSync 第一个协程触发[FSyncer.sync]而上一次任务尚未结束时，为 true 则取消上一次任务并重新执行，为 false 则复用上一次任务的结果
 * @param block 在主线程执行的同步回调
 */
fun <T> FSyncer(
  cancelJobWhenFirstSync: Boolean = true,
  block: suspend () -> T,
): FSyncer<T> {
  return SyncerImpl(
    cancelJobWhenFirstSync = cancelJobWhenFirstSync,
    block = block,
  )
}

//-------------------- impl --------------------

private class SyncerImpl<T>(
  private val cancelJobWhenFirstSync: Boolean,
  private val block: suspend () -> T,
) : FSyncer<T> {
  private val _scope = CoroutineScope(SupervisorJob())
  private val _mutex = FMutex()

  /** 保护[_task]及其等待计数，锁内不能挂起或执行外部回调 */
  private val _lock = Any()
  private var _task: SyncTask<T>? = null

  override suspend fun sync(): Result<T> {
    _mutex.checkNested()
    currentCoroutineContext().ensureActive()

    val task = acquireTask(mainImmediateDispatcher())
    val result = try {
      task.deferred.await()
    } finally {
      synchronized(_lock) {
        task.waiters--
      }
    }

    currentCoroutineContext().ensureActive()
    return result.onFailure { if (it is CancellationException) throw it }
  }

  /** 获取可复用的同步任务，或按需取消旧任务并启动新任务 */
  private fun acquireTask(dispatcher: CoroutineDispatcher): SyncTask<T> {
    val task: SyncTask<T>
    val prevJob: Job?
    val isNew: Boolean
    synchronized(_lock) {
      val current = _task
      if (current != null && (current.waiters > 0 || !cancelJobWhenFirstSync)) {
        current.waiters++
        task = current
        prevJob = null
        isNew = false
      } else {
        task = createTask(dispatcher).also { _task = it }
        prevJob = current?.job
        isNew = true
      }
    }
    prevJob?.cancel()
    if (isNew) task.job.start()
    return task
  }

  /** 创建惰性启动的同步任务，串行在主线程执行[block] */
  private fun createTask(dispatcher: CoroutineDispatcher): SyncTask<T> {
    val deferred = CompletableDeferred<Result<T>>()
    val job = _scope.launch(dispatcher, start = CoroutineStart.LAZY) {
      val syncJob = coroutineContext[Job]!!
      val result = doSync(syncJob) ?: return@launch
      completeIfCurrent(syncJob, deferred, result)
    }.also { job ->
      job.invokeOnCompletion { cause ->
        if (cause != null) {
          completeIfCurrent(job, deferred, Result.failure(cause))
        }
      }
    }
    return SyncTask(job = job, deferred = deferred)
  }

  private fun completeIfCurrent(
    syncJob: Job,
    deferred: CompletableDeferred<Result<T>>,
    result: Result<T>,
  ) {
    val isCurrent = synchronized(_lock) {
      (_task?.job === syncJob).also { if (it) _task = null }
    }
    if (isCurrent) {
      deferred.complete(result)
    }
  }

  private suspend fun doSync(syncJob: Job): Result<T>? {
    return try {
      _mutex.withLock {
        val isCurrent = synchronized(_lock) { _task?.job === syncJob }
        if (!isCurrent) return@withLock null
        currentCoroutineContext().ensureActive()
        Result.success(block())
      }
    } catch (e: Throwable) {
      if (e is CancellationException) {
        currentCoroutineContext().ensureActive()
      }
      Result.failure(e)
    }
  }

  private class SyncTask<T>(
    val job: Job,
    val deferred: CompletableDeferred<Result<T>>,
  ) {
    var waiters: Int = 1
  }
}

private fun mainImmediateDispatcher(): CoroutineDispatcher {
  val main = Dispatchers.Main
  return try {
    main.immediate
  } catch (_: UnsupportedOperationException) {
    main
  }
}
