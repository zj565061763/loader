package com.sd.lib.loader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** 协调多个协程共享同一次同步结果 */
interface FSyncer<out T> {
  /**
   * 触发或等待同步完成并返回结果
   *
   * 无协程等待时触发同步（上次任务未结束则先取消并等它结束）；
   * 已有协程等待时，[restart]为 false 直接共享当前任务的结果，为 true 则取消当前任务并等它结束后重新执行，已在等待的协程继续等待新结果。
   * 同步任务一旦发起，即使所有等待方都取消也会继续执行。
   *
   * 同步回调在指定调度器（默认[Dispatchers.Main]）上执行，返回值包装为[Result.success]，普通异常包装为[Result.failure]，[CancellationException]原样抛出。
   * 同步会等回调内用当前协程上下文启动的子协程结束，子协程的普通异常同样包装为[Result.failure]。
   *
   * 调用方已取消时直接抛出其取消原因，不触发或重启同步；被取消的调用方退出[sync]前仍计入等待，未等其结束就调用`sync()`可能复用当前任务。
   * 任务被[cancel]或[cancelAndJoin]取消时抛出[ManualCancellationException]：回调未开始时不执行回调，也不等上次任务结束；回调已开始时等其结束后抛出，即使正常返回也一样。
   *
   * 回调内不能调用同一实例的[sync]或[cancelAndJoin]，否则抛出[IllegalStateException]。
   * 嵌套检测依赖协程上下文，而回调不继承调用方上下文，通过[runBlocking]、新线程、新的根协程作用域或经由其他[FSyncer]间接调用时检测不到，可能死锁；
   * 回调内启动的协程若继承了上下文但换成独立`Job`，同步结束后调用[sync]或[cancelAndJoin]仍会抛出[IllegalStateException]。
   *
   * @param restart 是否取消当前任务并重新执行
   */
  suspend fun sync(restart: Boolean = false): Result<T>

  /**
   * 取消调用时已发起的同步任务，不等待取消完成，之后发起的[sync]不受影响（若上次任务尚未结束仍会等其结束后再执行）。
   * 在同步回调内调用不会抛出[IllegalStateException]，会取消当前同步任务和排队等待重新执行的任务。
   */
  fun cancel()

  /**
   * 取消调用时已发起的同步任务，并等待其结束（尚未开始执行就被替换的任务不在等待范围内），无正在执行的任务时立即返回，不传播同步任务的异常或取消原因；之后发起的[sync]不受影响，也不在等待范围内。
   * 调用方已取消时仍会发起取消，但不保证等待完成；等待期间调用方被取消时直接抛出调用方的取消原因，已发起的取消继续生效。
   * 不能在同步回调内调用，否则抛出[IllegalStateException]，嵌套检测规则同[sync]。
   */
  suspend fun cancelAndJoin()

  /** 同步任务被[cancel]或[cancelAndJoin]取消时抛出的取消异常 */
  class ManualCancellationException : CancellationException("Cancelled manually")
}

/**
 * 创建一个[FSyncer]
 *
 * @param dispatcher 执行[block]的调度器，为 null 时使用[Dispatchers.Main]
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
  private val _lock = Any()

  private var _task: SyncTask<T>? = null
  private var _job: Job? = null
  private var _runningJob: Job? = null

  override suspend fun sync(restart: Boolean): Result<T> {
    _mutex.checkNested()
    currentCoroutineContext().ensureActive()
    return acquireTask(restart).let { task ->
      try {
        task.deferred.await()
      } finally {
        synchronized(_lock) { task.waiters-- }
      }
    }.also { result ->
      currentCoroutineContext().ensureActive()
      result.onFailure { if (it is CancellationException) throw it }
    }
  }

  override fun cancel() {
    cancelJobs()
  }

  override suspend fun cancelAndJoin() {
    _mutex.checkNested()
    val (job, runningJob) = cancelJobs()

    // 逐个等待，等 runningJob 时不能再引用 job，否则它结束后仍被持有
    job?.awaitCompletion()
    runningJob?.awaitCompletion()
  }

  /** 解绑并取消当前同步任务，返回调用时需等待完成的最新协程与运行中协程 */
  private fun cancelJobs(): Pair<Job?, Job?> {
    var taskJob: Job? = null
    var cause: CancellationException? = null
    val jobs = synchronized(_lock) {
      _task?.also { task ->
        _task = null
        taskJob = task.job
        cause = FSyncer.ManualCancellationException().also { task.cancelCause = it }
      }
      _job to _runningJob.takeIf { it !== _job }
    }
    taskJob?.cancel(cause)
    jobs.first?.takeIf { it !== taskJob && !it.isCancelled }?.cancel(FSyncer.ManualCancellationException())
    jobs.second?.cancel()
    return jobs
  }

  /** 已有等待方且不重启时复用当前任务，否则取消旧执行协程并启动新协程 */
  private fun acquireTask(restart: Boolean): SyncTask<T> {
    val task: SyncTask<T>
    val prevJob: Job?
    val newJob: Job

    synchronized(_lock) {
      val currentTask = _task
      if (currentTask != null && currentTask.waiters > 0) {
        // 已经发起同步
        if (!restart) {
          currentTask.waiters++
          return currentTask
        }
        prevJob = currentTask.job
        newJob = createJob(currentTask).also { job ->
          currentTask.job = job
          _job = job
        }
        currentTask.waiters++
        task = currentTask
      } else {
        // 准备发起同步
        val newTask = SyncTask<T>()
        newJob = createJob(newTask).also { job ->
          newTask.job = job
          _job = job
          _task = newTask
        }
        prevJob = currentTask?.job
        task = newTask
      }
    }

    prevJob?.cancel()
    try {
      newJob.start()
    } catch (e: Throwable) {
      completeTask(task, newJob, Result.failure(e))
      newJob.cancel()
    }
    return task
  }

  /** 在目标调度器上创建惰性启动的执行协程 */
  private fun createJob(task: SyncTask<T>): Job {
    val targetDispatcher = dispatcher ?: Dispatchers.Main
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
        synchronized(_lock) {
          if (task.job === job) {
            task.cancelCause?.also { throw it }
            (_task === task).also { if (it) _runningJob = job }
          } else {
            false
          }
        }.let { isCurrent ->
          if (isCurrent) {
            currentCoroutineContext().ensureActive()
            Result.success(block())
          } else {
            null
          }
        }
      }
    } catch (e: Throwable) {
      currentCoroutineContext().ensureActive()
      Result.failure(e)
    }
  }

  /** 清理已结束协程的登记；仍是[task]的当前协程时一并清空[SyncTask.job]与[_task]并完成[SyncTask.deferred] */
  private fun completeTask(
    task: SyncTask<T>,
    job: Job,
    result: Result<T>,
  ) {
    synchronized(_lock) {
      if (_job === job) _job = null
      if (_runningJob === job) _runningJob = null
      if (task.job !== job) return
      task.job = null
      if (_task === task) _task = null
      task.cancelCause?.let { Result.failure(it) } ?: result
    }.also { finalResult ->
      task.deferred.complete(finalResult)
    }
  }

  private class SyncTask<T> {
    val deferred = CompletableDeferred<Result<T>>()
    var job: Job? = null
    var waiters: Int = 1
    var cancelCause: CancellationException? = null
  }
}

private suspend fun Job.awaitCompletion() {
  if (isCompleted) {
    currentCoroutineContext().ensureActive()
    return
  }
  return suspendCancellableCoroutine { cont ->
    val handle = invokeOnCompletion { cont.resume(Unit) }
    cont.invokeOnCancellation { handle.dispose() }
  }
}
