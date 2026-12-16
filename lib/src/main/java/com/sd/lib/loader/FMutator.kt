package com.sd.lib.loader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 串行执行任务，新任务可以取消并等待旧任务，也可以在繁忙时被拒绝 */
internal class FMutator(
  /** [cancel]或[cancelAndJoin]取消任务时使用的取消原因 */
  private val newCancelCause: () -> CancellationException,
  /** 新任务替换旧任务时使用的取消原因 */
  private val newReplaceCause: () -> CancellationException,
  /** [mutateOrThrow]繁忙时抛出的异常 */
  private val newBusyCause: () -> CancellationException,
) {
  /** 保护[_job]和[_runningJob]，锁内不能挂起 */
  private val _lock = Any()

  /**
   * 最近进入的任务，可能还在等待[_runningJob]结束。
   * 结束后到清空登记前仍指向它。
   */
  private var _job: Job? = null

  /**
   * 获准执行 block 的任务，新任务要等它结束才能执行。
   * 结束后到清空登记前仍指向它。
   */
  private var _runningJob: Job? = null

  /** 串行执行用户 block，并提供同一实例的嵌套调用检测 */
  private val _mutateMutex = FMutex()

  private val _isBusyFlow = MutableStateFlow(false)

  /** [isBusy]的状态流，快速变化的中间值可能被合并 */
  val isBusyFlow: StateFlow<Boolean> = _isBusyFlow.asStateFlow()

  /**
   * 等待运行中的任务结束后执行[block]，[cancelRunning]为 true 时先取消运行中的任务；已有尚未开始执行的排队任务时始终将其取消。
   * 登记后、获准执行前被更新的任务顶替时不执行[block]，以替换原因取消自己。
   */
  suspend fun <T> mutate(
    cancelRunning: Boolean,
    block: suspend () -> T,
  ): T {
    _mutateMutex.checkNested()
    return coroutineScope {
      val mutateJob = coroutineContext[Job]!!
      mutateJob.clearOnCompletion()
      mutateJob.ensureActive()

      val runningJob = registerJob(mutateJob = mutateJob, cancelRunning = cancelRunning)
      syncBusyFlow()
      runningJob?.join()

      // 仍是最新任务才登记为运行任务，否则已被更新的任务顶替
      val isLatest = synchronized(_lock) {
        (_job === mutateJob).also { if (it) _runningJob = mutateJob }
      }
      if (!isLatest) {
        // 取消自己后直接退出，不进入 doMutate。
        // 否则跨线程并发时可能先于最新任务拿到 _mutateMutex，让它多挂起一次。
        mutateJob.cancel(newReplaceCause())
        mutateJob.ensureActive()
      }

      doMutate(block)
    }
  }

  /** 不繁忙时执行[block]，繁忙时抛出异常，不取消也不等待已有任务 */
  suspend fun <T> mutateOrThrow(block: suspend () -> T): T {
    _mutateMutex.checkNested()
    return coroutineScope {
      val mutateJob = coroutineContext[Job]!!
      mutateJob.clearOnCompletion()
      mutateJob.ensureActive()

      // 判忙和登记必须在同一次加锁中完成
      synchronized(_lock) {
        if (isBusy()) throw newBusyCause()
        _job = mutateJob
        _runningJob = mutateJob
      }
      syncBusyFlow()

      doMutate(block)
    }
  }

  /** 取消调用时的最新任务和运行中的任务，不等待它们结束，不包括被顶替的排队任务 */
  fun cancel() {
    cancelJobs()
  }

  /** 取消调用时的最新任务和运行中的任务并等待它们结束，不包括被顶替的排队任务 */
  suspend fun cancelAndJoin() {
    _mutateMutex.checkNested()
    val (job, runningJob) = cancelJobs()

    // 逐个等待，等 runningJob 时不能再引用 job，否则它结束后仍被持有
    job?.join()
    runningJob?.join()
  }

  /** 最新任务或运行中的任务尚未结束时为忙，被顶替的排队任务不算 */
  fun isBusy(): Boolean {
    return synchronized(_lock) {
      _job?.isCompleted == false || _runningJob?.isCompleted == false
    }
  }

  /** 登记[mutateJob]为最新任务并按[cancelRunning]取消旧任务，返回需等待结束的运行任务 */
  private fun registerJob(
    mutateJob: Job,
    cancelRunning: Boolean,
  ): Job? {
    val prevJob: Job?
    val runningJob: Job?
    synchronized(_lock) {
      prevJob = _job
      runningJob = _runningJob
      _job = mutateJob
    }
    if (cancelRunning) {
      // 先取消排队任务再取消运行任务，避免 Unconfined 运行任务内联结束时排队任务尚未取消
      prevJob?.cancel(newReplaceCause())
      runningJob?.takeIf { it !== prevJob && !it.isCancelled }?.cancel(newReplaceCause())
    } else if (prevJob !== runningJob) {
      prevJob?.cancel(newReplaceCause())
    }
    return runningJob
  }

  private fun cancelJobs(): Pair<Job?, Job?> {
    val jobs = synchronized(_lock) {
      _job to _runningJob.takeIf { it !== _job }
    }
    jobs.first?.cancel(newCancelCause())
    jobs.second?.cancel(newCancelCause())
    return jobs
  }

  private fun Job.clearOnCompletion() {
    val job = this
    job.invokeOnCompletion {
      synchronized(_lock) {
        if (_job === job) _job = null
        if (_runningJob === job) _runningJob = null
      }
      syncBusyFlow()
    }
  }

  /** 把[isBusy]同步到[isBusyFlow]，必须在锁外调用，因为收集者可能在赋值时内联执行 */
  private fun syncBusyFlow() {
    do {
      val busy = isBusy()
      _isBusyFlow.value = busy
      // 赋值期间登记变了的话，刚赋的值可能已经过期，重新同步
    } while (isBusy() != busy)
  }

  private suspend fun <T> doMutate(block: suspend () -> T): T {
    return _mutateMutex.withLock {
      // 进入锁时切换上下文期间可能被取消，执行 block 前再检查
      currentCoroutineContext().ensureActive()
      block()
    }
  }
}
