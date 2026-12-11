package com.sd.lib.loader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking

/** 协调多个协程共享同一次同步结果 */
interface FSyncer<out T> {
  /**
   * 触发或等待同步完成并返回结果
   *
   * 当前没有协程在等待时触发同步任务，若上一次任务尚未结束则先取消它并等待结束后重新执行；
   * 已有协程在等待时，[restart]为 false 则直接复用当前任务的结果，为 true 则取消当前任务并等待结束后重新执行，已在等待的协程不会被取消，继续等待重新执行的结果。
   * 同步任务一旦发起，即使所有调用方都取消也会继续执行。
   * 调用方已取消时直接抛出其取消异常，不会触发同步或取消运行中的任务；
   * 等待期间被取消时同样抛出其取消异常，不影响其他等待中的调用方；
   * 被取消的调用方退出[sync]前仍算在等待，调用[Job.cancel]后未等待结束就调用`sync()`仍可能复用当前任务，需要重新执行时请传`restart = true`。
   * 等待期间同步任务被[cancel]取消时抛出[ManualCancellationException]，同步回调内收到的也是同一类型：
   * 尚未开始执行时不会执行回调，也无需等待上一次任务结束；已开始执行时在当前同步任务结束后抛出，即使同步回调正常返回也一样。
   * 在[NonCancellable]中调用时只是不会被调用方取消，仍会被[cancel]取消。
   * 多个[FSyncer]嵌套使用时，[ManualCancellationException]也可能来自外层或内层的[FSyncer]，不代表当前实例被取消。
   *
   * 同步回调在指定的调度器（默认为`Dispatchers.Main.immediate`）上执行，返回值包装为[Result.success]，普通异常包装为[Result.failure]，[CancellationException]原样抛出；
   * 同步会等回调内用当前协程上下文启动的子协程结束，子协程的普通异常同样包装为[Result.failure]。
   *
   * 同步回调内不能调用同一实例的[sync]，否则抛出[IllegalStateException]，不捕获的话会包装为[Result.failure]。
   * 嵌套检测依赖协程上下文，而同步回调不继承调用方的上下文，通过[runBlocking]、新线程、新的根协程作用域或经由其他[FSyncer]间接调用时检测不到，可能死锁。
   * 在同步回调内启动的协程如果继承了上下文但换成独立`Job`，同步结束后调用[sync]仍会抛出[IllegalStateException]。
   *
   * @param restart 为 true 时取消正在执行的同步任务并重新执行，已在等待的协程继续等待新结果
   */
  suspend fun sync(restart: Boolean = false): Result<T>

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
 * @param dispatcher 执行[block]的调度器，为 null 时使用`Dispatchers.Main.immediate`
 * @param block 同步回调
 */
fun <T> FSyncer(
  dispatcher: CoroutineDispatcher? = null,
  block: suspend () -> T,
): FSyncer<T> {
  return SyncerImpl(dispatcher, block)
}

//-------------------- impl --------------------

private class SyncerImpl<T>(
  private val dispatcher: CoroutineDispatcher?,
  private val block: suspend () -> T,
) : FSyncer<T> {

  private val _mutex = FMutex()

  /** 保护[_task]及其内部状态，锁内不能挂起或执行外部回调 */
  private val _lock = Any()
  private var _task: SyncTask<T>? = null

  override suspend fun sync(restart: Boolean): Result<T> {
    _mutex.checkNested()
    currentCoroutineContext().ensureActive()

    val task = acquireTask(restart)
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

  /** 已有等待方且不重启时复用当前任务，否则取消旧执行协程并启动新协程 */
  private fun acquireTask(restart: Boolean): SyncTask<T> {
    val task: SyncTask<T>
    val prevJob: Job?
    val newJob: Job
    synchronized(_lock) {
      val current = _task
      if (current != null && current.waiters > 0) {
        if (!restart) {
          current.waiters++
          return current
        }
        prevJob = current.job
        newJob = createJob(current).also { current.job = it }
        current.waiters++
        task = current
      } else {
        task = SyncTask<T>().also {
          it.job = createJob(it)
          _task = it
        }
        prevJob = current?.job
        newJob = task.job
      }
    }
    prevJob?.cancel()
    try {
      newJob.start()
    } catch (e: Throwable) {
      completeTask(task, newJob, Result.failure(e))
    }
    return task
  }

  /** 创建惰性启动的同步执行协程，串行在目标调度器上执行[block] */
  private fun createJob(task: SyncTask<T>): Job {
    val targetDispatcher = dispatcher ?: Dispatchers.Main.immediate
    @OptIn(DelicateCoroutinesApi::class)
    return GlobalScope.async(context = targetDispatcher, start = CoroutineStart.LAZY) {
      val currentJob = coroutineContext[Job]!!
      val result = doSync(task, currentJob) ?: return@async
      completeTask(task, currentJob, result)
    }.also { job ->
      job.invokeOnCompletion { cause ->
        if (cause != null) {
          completeTask(task, job, Result.failure(cause))
        }
      }
    }
  }

  /** 在互斥锁内校验协程未被取消或顶替后执行[block]，协程自身未取消时将异常包装为[Result.failure] */
  private suspend fun doSync(
    task: SyncTask<T>,
    job: Job,
  ): Result<T>? {
    return try {
      _mutex.withLock {
        val isCurrent = synchronized(_lock) {
          if (task.job !== job) {
            false
          } else {
            val cause = task.cancelCause
            if (cause != null) throw cause
            _task === task
          }
        }
        if (!isCurrent) return@withLock null
        currentCoroutineContext().ensureActive()
        Result.success(block())
      }
    } catch (e: Throwable) {
      currentCoroutineContext().ensureActive()
      Result.failure(e)
    }
  }

  /** 仍是[task]的当前执行协程时，按需清空[_task]、优先采用已记录的[SyncTask.cancelCause]并在锁外完成[SyncTask.deferred] */
  private fun completeTask(
    task: SyncTask<T>,
    job: Job,
    result: Result<T>,
  ) {
    val finalResult = synchronized(_lock) {
      if (task.job !== job) return
      if (_task === task) {
        _task = null
      }
      task.cancelCause?.let { Result.failure(it) } ?: result
    }
    task.deferred.complete(finalResult)
  }

  private class SyncTask<T> {
    val deferred = CompletableDeferred<Result<T>>()
    lateinit var job: Job

    var waiters: Int = 1
    var cancelCause: CancellationException? = null
  }
}
