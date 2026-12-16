package com.sd.lib.loader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.runBlocking

/** 协调加载任务，支持取消旧任务或在繁忙时拒绝新任务 */
interface FLoader {
  /**
   * 是否繁忙的状态流，取值含义同[isBusy]。
   * 变为 true 时`onLoad`可能尚未开始，变为 false 时调用方可能尚未返回。
   * 更新可能短暂落后于[isBusy]，只是状态通知，不能用来先判断再调用[tryLoad]。
   */
  val isBusyFlow: StateFlow<Boolean>

  /**
   * 是否繁忙，即是否有尚未结束的加载（含等待上次加载结束或取消后仍在清理的加载）。
   * 尚未开始执行就被新[load]替换的加载不算繁忙，即使该调用尚未返回。
   * 只是调用时刻的快照，不能用来先判断再调用[tryLoad]。
   */
  fun isBusy(): Boolean

  /** 开始加载：取消上一次加载并等待正在运行的加载结束后执行[onLoad]，详见带`cancelRunning`参数的[load] */
  suspend fun <T> load(onLoad: suspend () -> T): Result<T> {
    return load(cancelRunning = true, onLoad = onLoad)
  }

  /**
   * 开始加载：等待正在运行的加载结束后执行[onLoad]；[cancelRunning]为 true 时先取消正在运行的加载，已有尚未开始执行的排队加载时始终将其取消。
   *
   * [onLoad]的返回值包装为[Result.success]，普通异常包装为[Result.failure]，[CancellationException]原样抛出。
   * 加载会等[onLoad]内用当前协程上下文启动的子协程结束，子协程的普通异常同样包装为[Result.failure]。
   *
   * 调用方已取消时直接抛出其取消原因，不执行[onLoad]，也不影响已发起的加载。
   * 加载被取消时抛出取消异常（即使[onLoad]正常返回也一样）：
   * 被[cancel]或[cancelAndJoin]取消抛出[ManualCancellationException]，
   * 被新的[load]替换抛出[ReplacedCancellationException]，
   * 被调用方取消抛出调用方的取消原因。
   *
   * [onLoad]内不能调用同一实例的[load]、[tryLoad]或[cancelAndJoin]，否则抛出[IllegalStateException]。
   * 嵌套检测依赖协程上下文，通过[runBlocking]、新线程或新的根协程作用域调用时检测不到，可能死锁；
   * [onLoad]内启动的协程若继承了上下文但换成独立`Job`，加载结束后调用上述方法仍会抛出[IllegalStateException]。
   * 在`flow {}`中不能在[onLoad]内调用`emit`，请改用[channelFlow]或在[onLoad]外`emit`。
   *
   * @param cancelRunning 是否取消正在运行的加载
   * @param onLoad 加载回调
   */
  suspend fun <T> load(
    cancelRunning: Boolean,
    onLoad: suspend () -> T,
  ): Result<T>

  /**
   * 开始加载，但不取消也不等待上一次加载：调用方已取消时直接抛出其取消原因；繁忙时立即抛出[BusyCancellationException]，繁忙含义见[isBusy]。
   * 其余行为与[load]相同。
   */
  suspend fun <T> tryLoad(onLoad: suspend () -> T): Result<T>

  /**
   * 取消调用时已发起的加载，不等待取消完成，之后发起的加载不受影响。
   * 在加载回调内调用不会抛出[IllegalStateException]，会取消当前加载和已在等待的新[load]。
   */
  fun cancel()

  /**
   * 取消调用时已发起的加载，并等待取消完成（尚未开始执行就被新[load]替换的加载不在等待范围内），之后发起的加载不受影响。
   * 调用方已取消时仍会发起取消，但不保证等待完成。
   * 不能在加载回调内调用，否则抛出[IllegalStateException]。
   */
  suspend fun cancelAndJoin()

  /** 加载被[cancel]或[cancelAndJoin]取消时抛出的取消异常 */
  class ManualCancellationException : CancellationException("Cancelled manually")

  /** 加载被新的[load]替换时抛出的取消异常 */
  class ReplacedCancellationException : CancellationException("Cancelled by new load")

  /** [tryLoad]在加载繁忙时抛出的取消异常 */
  class BusyCancellationException : CancellationException("Loader is busy")
}

/** 创建一个[FLoader] */
fun FLoader(): FLoader {
  return LoaderImpl()
}

/** 对[runCatching]的包装，如果是取消异常则抛出 */
inline fun <R> safeRunCatching(block: () -> R): Result<R> {
  return runCatching(block)
    .onFailure { if (it is CancellationException) throw it }
}

//-------------------- impl --------------------

private class LoaderImpl : FLoader {
  private val _mutator = FMutator(
    newCancelCause = { FLoader.ManualCancellationException() },
    newReplaceCause = { FLoader.ReplacedCancellationException() },
    newBusyCause = { FLoader.BusyCancellationException() },
  )

  override val isBusyFlow: StateFlow<Boolean>
    get() = _mutator.isBusyFlow

  override fun isBusy(): Boolean {
    return _mutator.isBusy()
  }

  override suspend fun <T> load(
    cancelRunning: Boolean,
    onLoad: suspend () -> T,
  ): Result<T> {
    return _mutator.mutate(cancelRunning = cancelRunning) {
      doLoad(onLoad)
    }
  }

  override suspend fun <T> tryLoad(onLoad: suspend () -> T): Result<T> {
    return _mutator.mutateOrThrow {
      doLoad(onLoad)
    }
  }

  override fun cancel() {
    _mutator.cancel()
  }

  override suspend fun cancelAndJoin() {
    _mutator.cancelAndJoin()
  }
}

private suspend fun <T> doLoad(onLoad: suspend () -> T): Result<T> {
  return try {
    // 等待 onLoad 用当前上下文启动的子协程结束，让其异常也包装为 Result.failure
    Result.success(coroutineScope { onLoad() })
  } catch (e: Throwable) {
    if (e is CancellationException) {
      // 加载已被取消时抛出它的取消原因，不让 onLoad 抛出的其他取消异常盖掉
      currentCoroutineContext().ensureActive()
      throw e
    }
    Result.failure(e)
  }
}
