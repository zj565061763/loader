# Changelog

## Unreleased

### ⚠️ Breaking Changes

- **`FLoader` 新增抽象重载 `load(cancelRunning, onLoad)`**：单参数 `load(onLoad)` 已提供默认实现委托给 `load(cancelRunning = true, onLoad = onLoad)`，现有调用方源码与二进制均兼容；自定义 `FLoader` 实现和测试替身需改为实现带 `cancelRunning` 参数的 `load` 并重新编译，对按旧版接口编译的自定义实现调用带 `cancelRunning` 参数的 `load` 会抛出 `AbstractMethodError`。

### ✨ Improvements

- **`FLoader.load` 支持 `cancelRunning` 参数**：传入 `cancelRunning = false` 时不取消正在运行的加载（含 `tryLoad` 发起的加载），等待它结束后再执行，期间保持繁忙状态并受 `cancel()` / `cancelAndJoin()` 管理；若等待期间已有尚未开始执行的排队加载，仍会将其替换取消并抛出 `FLoader.ReplacedCancellationException`。

### Migration

```kotlin
// 自定义 FLoader 实现或测试替身需改为实现带 cancelRunning 参数的 load
class FakeLoader : FLoader {
  override val isBusyFlow: StateFlow<Boolean> = MutableStateFlow(false)

  override fun isBusy(): Boolean {
    return false
  }

  override suspend fun <T> load(
    cancelRunning: Boolean,
    onLoad: suspend () -> T,
  ): Result<T> {
    return safeRunCatching { onLoad() }
  }

  override suspend fun <T> tryLoad(onLoad: suspend () -> T): Result<T> {
    return load(onLoad)
  }

  override fun cancel() {}

  override suspend fun cancelAndJoin() {}
}
```

## 2.2.0

### ⚠️ Breaking Changes

- **`FSyncer` 新增抽象方法 `cancelAndJoin()`**：自定义实现和测试替身需实现该方法并重新编译，对按旧版接口编译的实现调用 `cancelAndJoin()` 会抛出 `AbstractMethodError`。

### ✨ Improvements

- **新增 `FSyncer.cancelAndJoin()`**：取消调用时已发起的同步任务并等待其结束（含回调内子协程与取消后的清理逻辑），无尚未结束的同步任务时立即返回，不传播同步任务的异常或取消原因，之后发起的同步不受影响；调用方已取消时仍会发起取消但不保证等待完成，不能在同步回调内嵌套调用。

### Migration

```kotlin
// 自定义 FSyncer 实现或测试替身需补充实现 cancelAndJoin()
class FakeSyncer<T>(private val value: T) : FSyncer<T> {
  override suspend fun sync(restart: Boolean): Result<T> {
    return Result.success(value)
  }

  override fun cancel() {}

  override suspend fun cancelAndJoin() {}
}
```

## 2.1.5

### ⚠️ Breaking Changes

- **`FSyncer` 默认调度器改为 `Dispatchers.Main`**：此前默认在 `Dispatchers.Default` 上执行，需要在后台执行的同步回调请显式传入 `Dispatchers.Default` 或 `Dispatchers.IO`；纯 JVM 单元测试可通过 `Dispatchers.setMain(...)` 或显式传入调度器运行。
- **`FSyncer()` 与旧版二进制不兼容**：新增可选参数 `dispatcher` 后，按旧版编译的调用方需重新编译，否则运行时会抛出 `NoSuchMethodError`。

### ✨ Improvements

- **`FSyncer()` 支持指定 `dispatcher`**：可通过 `FSyncer(dispatcher) { ... }` 自定义同步回调的执行调度器。

### Migration

```kotlin
// 2.1.2：回调默认在 Dispatchers.Default 执行
val syncer = FSyncer {
  computeInBackground()
}

// 2.1.5：回调默认在 Dispatchers.Main 执行，后台同步或纯 JVM 测试可显式指定调度器（纯 JVM 测试也可调用 Dispatchers.setMain）
val syncer = FSyncer(Dispatchers.Default) {
  computeInBackground()
}
```

## 2.1.2

### ⚠️ Breaking Changes

- **`FSyncer` 同步回调改为在 `Dispatchers.Default` 上执行**：此前在主线程上执行，回调内需要访问主线程的代码请用 `withContext(Dispatchers.Main)` 切换。

### ✨ Improvements

- **`FSyncer<out T>` 支持协变**：可将 `FSyncer<Sub>` 赋值给 `FSyncer<Super>`。

### 📝 Documentation

- **补充 `FLoader` 与 `FSyncer` 的取消说明**：明确 `FLoader.load` / `tryLoad` 在调用方已取消时直接抛出调用方的取消原因（不执行回调、不取消运行中的加载、繁忙时也不抛出 `BusyCancellationException`），以及加载被取消或同步任务被 `cancel()` 取消时，即使回调正常返回仍会抛出取消异常。

### Migration

```kotlin
// 2.1.1：回调默认在主线程执行
val syncer = FSyncer {
  updateMainThreadState()
}

// 2.1.2：回调默认在 Dispatchers.Default 执行，需访问主线程时显式切换
val syncer = FSyncer {
  withContext(Dispatchers.Main) {
    updateMainThreadState()
  }
}
```

## 2.1.1

### ✨ Improvements

- **新增 `FSyncer`**：协调多个协程共享同一次主线程同步结果。同步任务一旦发起，即使调用方全部取消也会继续执行；无等待方时触发 `sync` 或传入 `restart = true` 会取消尚未结束的任务并等待结束后重新执行，且 `restart = true` 不会取消已在等待的调用方；可通过 `cancel()` 主动取消已发起的任务，等待中的 `sync` 抛出 `FSyncer.ManualCancellationException`（任务已开始执行时等其结束后抛出），之后发起的 `sync` 不受影响。

### 🐛 Bug Fixes

- **修复 Maven POM 的源码检出地址**，使 Maven SCM 工具可通过 HTTPS 从 GitHub 检出源码。

## 2.1.0

### ⚠️ Breaking Changes

- **`FLoader` 新增抽象方法 `cancel()`**。自定义实现和测试替身需要实现该方法并重新编译。对按旧版接口编译的实现调用 `cancel()` 会抛出 `AbstractMethodError`。

### ✨ Improvements

- **新增 `FLoader.cancel()`**：取消调用时已发起的加载，不等待取消完成，之后发起的加载不受影响。在加载回调内调用不会抛出 `IllegalStateException`，但会一并取消已在等待的新 `load`。
- **调整 `FLoader.ManualCancellationException` 的消息**：异常消息由 `Cancelled by cancelAndJoin` 改为 `Cancelled manually`。
- **支持通过 JitPack 引入**：使用 `com.github.zj565061763:loader` 坐标，版本号填写 Git 标签。

## 2.0.2

### 🐛 Bug Fixes

- **修复 `kotlin_module` 文件名冲突**：此前 AAR 中的 `META-INF/lib_release.kotlin_module` 可能与其他库重名，现改为 `META-INF/com.sd.lib.loader_release.kotlin_module`。

## 2.0.1

### 🐛 Bug Fixes

- **修正 POM 中的许可证**：此前发布的 POM 声明为 Apache 2.0，与仓库的 `LICENSE` 不一致。现在改为 MIT。

### 📝 Documentation

- **补充 `isBusyFlow` 收到值时的加载进度**：收到 `true` 时 `onLoad` 可能还没开始。收到 `false` 时上一次加载可能还没返回。

## 2.0.0

### ⚠️ Breaking Changes

- **移除 `stateFlow`、`FLoader.State`、`loadingFlow` 和 `isLoading()`**：请改用新增的 `isBusyFlow` 和 `isBusy()`。
- **状态的含义由“正在执行 `onLoad`”变为“繁忙”**：`isBusyFlow` 在 `load` 被调用或 `tryLoad` 被接受时变为 `true`，等待上一次加载清理期间也是 `true`，所有加载都结束后才变为 `false`，等待中就被替换的加载除外。重新加载时的状态序列由 `false, true, false, true, false` 变为 `false, true, false`。

### ✨ Improvements

- **新增 `FLoader.isBusyFlow`**：是否繁忙的状态流，类型为 `StateFlow<Boolean>`。
- **新增 `FLoader.isBusy()`**：有尚未结束的加载时返回 `true`，等待中或取消后仍在清理的也算，此时 `tryLoad` 会抛出 `BusyCancellationException`。等待中就被新的 `load` 替换的加载不算，它可能在不繁忙之后才抛出 `ReplacedCancellationException`。它只是调用时刻的快照，不能用来先判断再调用 `tryLoad`。

### 🐛 Bug Fixes

- **修复 `onLoad` 中启动的子协程失败时异常直接从 `load` 抛出**：此前在 `onLoad` 中用当前协程上下文启动子协程（如 `CoroutineScope(currentCoroutineContext()).launch`）时，`onLoad` 一返回 `isLoading` 就变为 `false`，子协程的普通异常会直接从 `load` / `tryLoad` 抛出。现在加载会等子协程结束，子协程的普通异常包装为 `Result.failure`。
- **修复排队加载结束后仍被持有到旧任务清理结束**：此前排队中的 `load` 被新的 `load` 替换或被 `cancelAndJoin()` 取消后，在旧任务清理结束前，它的调用方和 `onLoad` 捕获的对象仍被 Loader 持有。现在排队加载结束后立即释放。
- **修复调用方超时后清理中再次超时时抛出后一次超时**：此前调用方因 `withTimeout` / `withTimeoutOrNull` 超时取消加载后，`onLoad` 在 `NonCancellable` 清理中又发生 `withTimeout` 超时，`load` / `tryLoad` 抛出的是清理中的超时异常，外层的 `withTimeoutOrNull` 也会抛出异常而不是返回 `null`。现在抛出的仍是调用方的超时。

### 📝 Documentation

- **补充 `NonCancellable` 中调用 `load` 的说明**：在 `NonCancellable` 中调用 `load` 只是不会被调用方取消，仍会被 `cancelAndJoin()` 或新的 `load` 取消。
- **补充跨 Loader 取消异常的传播说明**：在 `onLoad` 中调用其他 Loader 时，它被别处取消抛出的 `ManualCancellationException` 或 `ReplacedCancellationException` 会从当前 `load` 原样抛出，不代表当前 Loader 被取消。
- **补充 `tryLoad` 繁忙判定的说明**：上一次加载取消后仍在清理时也算繁忙。
- **修正 `tryLoad` 的说明**：`tryLoad` 不取消也不等待上一次加载，繁忙时立即抛出 `BusyCancellationException`，其余行为与 `load` 相同。
- **补充嵌套检测失效的场景**：除 `runBlocking` 和新线程外，通过新的根协程作用域绕开原上下文时同样无法检测嵌套调用，可能导致死锁。
- **补充多次取消时的异常说明**：加载被多次取消时只保留最先的取消原因，先被新的 `load` 替换再被 `cancelAndJoin()` 取消时抛出的仍是 `ReplacedCancellationException`。
- **补充子协程内忙异常的说明**：在 `onLoad` 内启动的子协程中调用其他 Loader 的 `tryLoad`，忙异常按子协程取消处理，不会传播到当前加载。
- **补充嵌套检测误判的场景**：在 `onLoad` 内启动继承了上下文但换成独立 `Job` 的协程（如 `CoroutineScope(currentCoroutineContext() + Job()).launch`），即使加载已结束，它调用同一 Loader 的 `load` / `tryLoad` / `cancelAndJoin` 仍会被判为嵌套，直接抛出 `IllegalStateException`，`FMutex.withLock` 同理。
- **移除 `withTimeout` 超时说明**：`withTimeout` 超时抛出的是 `CancellationException`，已包含在“`CancellationException` 会原样抛出”的说明中。此前建议改用的 `withTimeoutOrNull` 超时返回 `null`，`load` 得到的是成功结果；需要 `Result.failure` 时请把超时转换为普通异常。
- **补充 `cancelAndJoin` 的作用范围**：只取消调用时已发起的加载，之后发起的加载不受影响。还没开始执行就被新的 `load` 替换的加载不在等待范围内，返回时它的 `load` 可能还没抛出 `ReplacedCancellationException`。
- **补充 `FMutex.withLock` 的取消和子协程说明**：调用方已取消时不执行 `action`；执行期间被取消时，即使 `action` 正常返回也抛出取消异常。锁会等 `action` 内用当前协程上下文启动的子协程结束才释放，子协程的普通异常从 `withLock` 抛出。

### Migration

```kotlin
// 1.9.0
import com.sd.lib.loader.loadingFlow
loader.loadingFlow.collect { isLoading -> render(isLoading) }
loader.stateFlow.collect { state -> render(state.isLoading) }
val isLoading = loader.isLoading()

// 2.0.0
loader.isBusyFlow.collect { isBusy -> render(isBusy) }
val isBusy = loader.isBusy()
```

## 1.9.0

### 🐛 Bug Fixes

- **修复连续调用 `load` 时排队中的旧加载仍会先执行**：此前一个 `load` 在等待旧任务清理时，即使又有更新的 `load` 进入，它仍会在旧任务结束后开始执行 `onLoad`，之后才被取消，最新的加载还要多等它清理一次。现在更新的 `load` 进入时会立即取消它，它抛出 `FLoader.ReplacedCancellationException`，不会执行 `onLoad`。如果更新的 `load` 随后被其调用方取消，两者都不会执行。

### 📝 Documentation

- **修正调用方取消时的异常说明**：`load` 被调用方取消时抛出调用方的取消原因，不一定是普通的 `CancellationException`。在外层 Loader 的加载回调中调用 `load` 时，外层被取消，内层抛出的是外层的 `ManualCancellationException` 或 `ReplacedCancellationException`，不能据此判断是内层 Loader 发起的取消。
- **补充 `withTimeout` 超时说明**：`onLoad` 中 `withTimeout` 超时抛出的 `TimeoutCancellationException` 属于 `CancellationException`，`load` 会原样抛出，不返回 `Result.failure`。需要失败结果时改用 `withTimeoutOrNull`，或转换为普通异常。
- **补充在 `flow {}` 中使用的限制**：在 `flow {}` 中，`load` / `tryLoad` 的 `onLoad` 内不能调用 `emit`，否则返回 `Result.failure`。`FMutex.withLock` 的 `action` 内同样不能调用 `emit`。请改用 `channelFlow`，或在回调外 `emit`。

## 1.8.1

### 🐛 Bug Fixes

- **修复已取消调用方的 `cancelAndJoin()` 可能不取消加载**：此前调用方已取消时（如在 `finally` 中调用），若恰逢新的 `load` 正在等待旧任务清理，`cancelAndJoin()` 会直接抛出 `CancellationException`，新加载照常运行。现在与 `Job.cancelAndJoin()` 一致，调用后一定发起取消，只是不保证等待完成。

### ✨ Improvements

- **`cancelAndJoin()` 一并取消等待旧任务清理的 `load`**：这类 `load` 会立即抛出 `CancellationException`，不再等旧任务清理结束。`cancelAndJoin()` 之后发起的加载不受影响。
- **新增 `FLoader.ManualCancellationException` 和 `FLoader.ReplacedCancellationException`**：加载被 `cancelAndJoin()` 取消时抛出前者，被新的 `load` 取消时抛出后者，便于区分取消来源。两者都是 `CancellationException` 的子类，原有捕获逻辑不受影响。

## 1.8.0

### 🐛 Bug Fixes

- **修复 `tryLoad` 在旧任务取消期间不能立即判定为忙**：此前 `cancelAndJoin()` 或新的 `load` 在等待旧任务清理时，`tryLoad` 会挂起等待清理结束；若是 `cancelAndJoin()`，清理结束后 `tryLoad` 甚至会正常执行。现在这两种情况下 `tryLoad` 都会立即抛出 `FLoader.BusyCancellationException`。
- **避免已取消调用方中断现有加载**：调用方在进入任务替换前检查取消状态，避免已取消的 `load` 调用取消正在运行的加载。
- **避免空闲取消造成短暂忙状态**：空闲时调用 `cancelAndJoin()` 会直接返回，不再与并发的 `tryLoad` 竞争任务锁。

### ✨ Improvements

- **为忙异常增加明确消息**：`FLoader.BusyCancellationException` 的 message 现在是 `Loader is busy`，便于日志排查。

### 📝 Documentation

- **补充公开 API 和取消传播说明**：说明 `load` 被替换时的取消行为、跨 Loader 的忙异常传播，以及 `FMutex` 嵌套检测的限制。
- **补充协程依赖说明**：README 说明使用方需要自行添加兼容版本的 `kotlinx-coroutines`。

## 1.7.1

### 📝 Documentation

- **补充嵌套检测的说明**：嵌套检测基于协程上下文实现，在 `onLoad` 中通过 `runBlocking` 嵌套调用 `load` / `tryLoad` / `cancelAndJoin`，不会被检测到。

## 1.7.0

### ⚠️ Breaking Changes

- **移除 `LoadScope` 和 `onLoadFinish`**：`load` / `tryLoad` 的 block 签名由 `suspend LoadScope.() -> T` 改为 `suspend () -> T`。不再提供 `onLoadFinish` 回调，请在 block 内使用 `try/finally` 处理清理逻辑。
- **`cancel()` 重命名为 `cancelAndJoin()`**：语义更明确，取消当前加载并挂起等待其结束。
- **`tryLoad` 取消行为变更**：加载进行中时抛出新的 `FLoader.BusyCancellationException`（取代原先的裸 `CancellationException`）。它是 `CancellationException` 的子类，若不捕获会静默取消调用方协程。此外，若上一次任务正在取消中，`tryLoad` 也会判定为“忙”并抛出该异常（此前会等待旧任务清理完再放行）。

### ✨ Improvements

- **新增 `FLoader.BusyCancellationException`**：可明确区分“因加载繁忙而取消”的场景，便于调用方按需捕获处理。

### 🐛 Bug Fixes

- **修复多 Loader 场景下嵌套检测失效**：此前嵌套调用检测在多个 loader 同时使用时会失效，现已修复（每个 `FMutex` 实例使用独立的上下文 key）。
- **加载中调用 `tryLoad` 返回明确结果**：不再静默无响应，而是抛出可识别的 `BusyCancellationException`。

### Migration

```kotlin
// 1.6.0
loader.load { /* LoadScope */ onLoadFinish { cleanup() } /* ... */ }
loader.cancel()

// 1.7.0
loader.load { try { /* ... */ } finally { cleanup() } }
loader.cancelAndJoin()
// tryLoad 忙时抛 FLoader.BusyCancellationException（CancellationException 子类）
```
