package com.sd.lib.loader

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
   * 当前没有协程在等待时触发同步任务，若上一次任务尚未结束则先取消它并等待结束后重新执行，已有协程在等待时直接复用当前任务的结果；
   * 同步任务一旦发起，即使所有调用方都取消也会继续执行。
   * 调用方已取消时直接抛出其取消异常，不会触发同步或取消运行中的任务；
   * 等待期间被取消时同样抛出其取消异常，不影响其他等待中的调用方；
   * 等待期间同步任务被[cancel]取消时，在当前同步任务结束后抛出[ManualCancellationException]，同步回调内收到的也是同一类型。
   * 在[NonCancellable]中调用时只是不会被调用方取消，仍会被[cancel]取消。
   * 多个[FSyncer]嵌套使用时，[ManualCancellationException]也可能来自外层或内层的[FSyncer]，不代表当前实例被取消。
   *
   * 同步回调在主线程执行，返回值包装为[Result.success]，普通异常包装为[Result.failure]，[CancellationException]原样抛出；
   * 同步会等回调内用当前协程上下文启动的子协程结束，子协程的普通异常同样包装为[Result.failure]。
   *
   * 同步回调内不能调用同一实例的[sync]（[cancel]除外），否则抛出[IllegalStateException]，不捕获的话会包装为[Result.failure]。
   * 嵌套检测依赖协程上下文，而同步回调不继承调用方的上下文，通过[runBlocking]、新线程、新的根协程作用域或经由其他[FSyncer]间接调用时检测不到，可能死锁。
   * 在同步回调内启动的协程如果继承了上下文但换成独立`Job`，同步结束后调用[sync]仍会抛出[IllegalStateException]。
   */
  suspend fun sync(): Result<T>

  /**
   * 取消调用时已发起的同步任务，不等待取消完成，之后发起的[sync]不受影响。
   * 返回时同步任务可能尚未结束，之后发起的[sync]会等待其结束后再执行。
   * 在同步回调内调用不会抛出[IllegalStateException]，但会一并取消已在等待的新[sync]。
   */
  fun cancel()

  /** 同步任务被[cancel]取消时抛出的取消异常 */
  class ManualCancellationException : CancellationException("Cancelled manually")
}

/**
 * 创建一个[FSyncer]
 *
 * @param block 在主线程执行的同步回调
 */
fun <T> FSyncer(
  block: suspend () -> T,
): FSyncer<T> {
  return SyncerImpl(block)
}

//-------------------- impl --------------------

private class SyncerImpl<T>(
  private val block: suspend () -> T,
) : FSyncer<T> {
  private val _scope = CoroutineScope(SupervisorJob())
  private val _mutex = FMutex()

  /** 保护[_task]及其等待计数与取消原因，锁内不能挂起或执行外部回调 */
  private val _lock = Any()
  private var _task: SyncTask<T>? = null

  override suspend fun sync(): Result<T> {
    _mutex.checkNested()
    currentCoroutineContext().ensureActive()

    val task = acquireTask()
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

  override fun cancel() {
    val (job, cause) = synchronized(_lock) {
      val current = _task ?: return
      _task = null
      val cause = FSyncer.ManualCancellationException()
      current.cancelCause = cause
      current.job to cause
    }
    job.cancel(cause)
  }

  /** 已有等待方时复用当前任务，否则取消旧任务并启动新任务 */
  private fun acquireTask(): SyncTask<T> {
    val task: SyncTask<T>
    val prevJob: Job?
    synchronized(_lock) {
      val current = _task
      if (current != null && current.waiters > 0) {
        current.waiters++
        return current
      }
      task = createTask().also { _task = it }
      prevJob = current?.job
    }
    prevJob?.cancel()
    task.job.start()
    return task
  }

  /** 创建惰性启动的同步任务，串行在主线程执行[block] */
  private fun createTask(): SyncTask<T> {
    val task = SyncTask<T>()
    val job = _scope.launch(mainImmediateDispatcher(), start = CoroutineStart.LAZY) {
      val result = doSync(task) ?: return@launch
      completeTask(task, result)
    }
    task.job = job
    job.invokeOnCompletion { cause ->
      if (cause != null) {
        completeTask(task, Result.failure(cause))
      }
    }
    return task
  }

  /** 在互斥锁内校验任务未被取消或顶替后执行[block]，任务自身未取消时将异常包装为[Result.failure] */
  private suspend fun doSync(task: SyncTask<T>): Result<T>? {
    return try {
      _mutex.withLock {
        val isCurrent = synchronized(_lock) {
          val cause = task.cancelCause
          if (cause != null) throw cause
          _task === task
        }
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

  /** 若仍是当前任务则清空[_task]，并在锁外完成[SyncTask.deferred] */
  private fun completeTask(
    task: SyncTask<T>,
    result: Result<T>,
  ) {
    synchronized(_lock) {
      if (_task === task) {
        _task = null
      }
    }
    task.deferred.complete(result)
  }

  private class SyncTask<T> {
    val deferred = CompletableDeferred<Result<T>>()
    lateinit var job: Job

    var waiters: Int = 1
    var cancelCause: CancellationException? = null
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
