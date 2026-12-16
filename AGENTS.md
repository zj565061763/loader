# AGENTS.md

## 项目概览

- 本项目是 Android/Kotlin 协程加载库，Maven 坐标为 `io.github.zj565061763.android:loader`
- `:lib` 是发布的 Android library，源码包为 `com.sd.lib.loader`
- `:app` 是 Compose 示例应用，同时承载库的全部单元测试；测试位于 `app/src/test/java/com/sd/demo/loader/`
- `:lib` 中的协程依赖使用 `compileOnly`，使用方必须自行提供 `kotlinx-coroutines`
- `minSdk` 为 21，源码和 Kotlin 字节码目标为 Java 8；Gradle daemon 使用 JDK 21
- 依赖及插件版本以 `gradle/libs.versions.toml` 为准，发布版本和 POM 元数据以 `lib/gradle.properties` 为准

## 常用命令

```bash
# 运行主要验证项
./gradlew :app:testDebugUnitTest --console=plain

# 运行单个测试类或方法；方法名包含空格时必须加引号
./gradlew :app:testDebugUnitTest --tests "com.sd.demo.loader.LoaderTest" --console=plain
./gradlew :app:testDebugUnitTest --tests "com.sd.demo.loader.LoaderTest.test load when success" --console=plain

# 排查偶现问题时绕过 Gradle 测试缓存
./gradlew :app:testDebugUnitTest --rerun --console=plain

# 只编译测试或库代码
./gradlew :app:compileDebugUnitTestKotlin
./gradlew :lib:compileReleaseKotlin

# 构建发布 AAR
./gradlew :lib:assembleRelease
```

## 代码结构与公开 API

核心代码位于 `lib/src/main/java/com/sd/lib/loader/`：

- `FLoader.kt`：公开的 `FLoader` 接口、工厂函数 `FLoader()` 和 `safeRunCatching`，具体实现是私有的 `LoaderImpl`
- `FMutator.kt`：内部并发协调器，负责串行执行、取消旧任务以及忙状态判断，不属于公开 API
- `FMutex.kt`：公开的互斥封装，在普通 `Mutex` 基础上增加同一实例的嵌套调用检测
- `FSyncer.kt`：公开的 `FSyncer<out T>` 协变接口和工厂函数 `FSyncer()`，具体实现是私有的 `SyncerImpl`

公开 API 约束：

- 公开面保持精简，不要无意扩大公开 API；新增或修改公开 API 时提供简洁 KDoc
- 修改 `FLoader`、`FLoader()`、`FLoader.ManualCancellationException`、`FLoader.ReplacedCancellationException`、`FLoader.BusyCancellationException`、`safeRunCatching`、`FMutex`、`FSyncer`、`FSyncer()` 或 `FSyncer.ManualCancellationException` 时，必须按公开 API 兼容性审视改动

## 并发语义与不可破坏的约束

跨组件公共约束：

- 锁（`_lock`）内只读写共享状态，不能挂起或执行可能内联触发外部回调的代码；`cancel`、`start`、`join`、`deferred.complete` 与 `syncBusyFlow` 均放在锁外
- 跨挂起点等待后续任务（如 `_runningJob`）时不能继续持有已结束的前序任务引用（如 `prevJob` 或排队 `_job`），也不能把两个任务放进集合或把返回 `Pair` 的代码块包在 `also` / `apply` 内跨挂起点保留在 `Continuation` 中

### `FLoader`

- `load` 等待运行中的加载结束后串行执行新加载：`cancelRunning` 为 `true`（默认，单参数 `load(onLoad)` 默认委托它）时立即取消正在运行的加载，已有尚未开始执行的排队加载时无论 `cancelRunning` 取何值都立即将其取消；排队中被替换的旧 `load` 不执行 `onLoad`，新 `load` 也不等待其退出
- 被 `cancel` 或 `cancelAndJoin` 取消抛出 `FLoader.ManualCancellationException`，被新 `load` 替换（含 `tryLoad` 发起的加载）抛出 `FLoader.ReplacedCancellationException`，被调用方取消抛出调用方的取消原因
- 上述三个公开异常均为 `CancellationException` 子类（改变异常类型属于破坏性 API 变更），必须直接作为取消原因传给 `Job.cancel`，使 `onLoad` 内及嵌套的内层 Loader 收到同一类型；不能改为在 `load` / `tryLoad` 出口转换
- 加载被多次取消时只保留最先的取消原因：先被替换再被 `cancel` / `cancelAndJoin` 取消仍抛 `ReplacedCancellationException`，先被替换或手动取消再被调用方取消仍抛前者，`onLoad` 捕获取消后抛出其他取消异常也不改变取消原因
- 调用 `load` 或 `tryLoad` 时，已取消的调用方直接抛出自身取消原因，不能取消运行中或排队中的加载、不能妨碍后续 `load` 替换运行中的加载、也不能让空闲 Loader 变忙
- 调用方取消后旧任务仍在清理时，旧调用方收到自己的取消原因，新的 `load` 必须等待清理结束，`tryLoad` 判忙
- `tryLoad` 在已有任务尚未完成（含取消后仍在清理）时立即抛出 `FLoader.BusyCancellationException`，不取消也不等待正在执行的任务
- `cancel` 与 `cancelAndJoin` 均只取消调用时已进入 `load` / `tryLoad` 的任务（含等待旧任务清理的排队任务，已被新 `load` 顶替的排队任务除外），之后发起的加载不受影响
- `cancel` 不等待任务结束且不做嵌套检查，在 `onLoad` 内调用会取消当前加载和已在等待的新 `load`；公开 KDoc 必须持续说明
- `cancelAndJoin` 做嵌套检查并等待任务清理结束；调用方已取消时仍必须发起取消，只是不保证等待完成，与 `Job.cancelAndJoin()` 一致
- `doLoad` 与 `safeRunCatching` 将除 `CancellationException` 外的所有 `Throwable`（含 `Error`）包装为 `Result.failure`，`CancellationException` 必须原样重新抛出
- `doLoad` 必须用 `coroutineScope` 包裹 `onLoad`，使 `onLoad` 用当前上下文启动的子协程挂在该作用域上，子协程的非取消异常同样包装为 `Result.failure`；子协程自身抛出的 `BusyCancellationException` 等取消异常按协程标准语义不传播到当前加载
- `doLoad` 重抛取消异常前必须先 `ensureActive`：调用方因超时取消后，`onLoad` 在 `NonCancellable` 清理中又发生 `withTimeout` 超时时，协程库会改用后一个超时，先 `ensureActive` 才能保证仍抛调用方的超时、外层 `withTimeoutOrNull` 正常返回 `null`（`FMutex.withLock` 和不经过 Loader 的代码在此组合下抛出后一个超时是协程库行为，审查时不作为 bug 上报）
- `isBusy` 直接返回 `FMutator.isBusy()`（与 `tryLoad` 判忙同源，不做嵌套检查，在 `onLoad` 内调用返回 `true`）；`isBusyFlow` 直接返回只读的 `FMutator.isBusyFlow`（使用方不能强转为 `MutableStateFlow`）
- `isBusyFlow` 在 `load` 登记或 `tryLoad` 被接受时变为 `true`，排队等待和重新加载期间保持 `true`，所有任务结束后恢复 `false`；`StateFlow` 可能合并快速更新，收集者不保证收到完整序列
- 排队中被新 `load` 替换的任务不算忙，其他任务结束后其调用方可能尚未返回，此时 `isBusy` 为 `false`、`tryLoad` 不判忙；公开 KDoc 必须持续说明这一限制
- `isBusy` 只是调用时刻快照，`isBusyFlow` 只是状态通知且可能短暂落后于 `isBusy`，两者都不能用来先判断再 `tryLoad`；公开 KDoc 必须持续说明这一限制
- Unconfined 或主线程同步的 `Dispatchers.Main.immediate` 收集者会在 `isBusyFlow` 赋值中内联执行：调用方不在这两种调度器上内联运行时，变为 `true` 时尚未进入 `onLoad`，内联取消或替换后 `onLoad` 不会执行；调用方也在其上内联运行时，收集者等调用方挂起或结束才运行，变为 `true` 时可能已进入 `onLoad`

### `FMutator`

- 取消、替换和忙状态的异常工厂以及 `mutate` 的 `cancelRunning` 参数必须显式传入，不提供默认值
- `_job`（最近进入的任务，可能还在等待）和 `_runningJob`（获准执行 block 的任务，任何时刻最多一个）只在 `_lock` 内读写；任务结束时在锁内清空等于自己的字段
- `mutate`、`mutateOrThrow` 和 `cancelAndJoin` 必须在进入任务簿记或锁等待前执行嵌套检查：`mutate` 若先登记再做嵌套检查，被拦截的嵌套调用会顶掉外层 `_job`，导致后续 `load` 取消不到外层而一直等待
- `mutate` 在登记 `_job` 前必须先 `ensureActive`（否则已取消的调用方登记后退出会让运行中的任务不再是 `_job` 且无人取消），在锁内读出 `prevJob` 与 `runningJob` 并把自己设为 `_job` 后，紧跟在锁外按 `cancelRunning` 取消旧任务（`cancelRunning` 为 `true` 时先取消 `prevJob` 再兜底取消尚未取消的 `runningJob`，顺序同 `cancelJobs`；为 `false` 时仅在 `prevJob !== runningJob` 时取消尚未开始执行的排队任务），随后只 `join` 进入时读到的 `runningJob`（不等待排队任务退出，且通过非挂起函数完成登记与取消，等待期间不持有 `prevJob`）
- `mutate` 等完 `_runningJob` 后（无论进入时有无运行任务）必须在同一次加锁中校验 `_job === mutateJob` 并设为 `_runningJob`；已被顶替时不能登记为 `_runningJob`（否则退出时会误清更新任务的登记），必须以 `newReplaceCause()` 取消自己后直接退出，不进入 `doMutate`（`Mutex.lock` 快速路径不检查取消，进入可能在跨线程并发时先抢到 `_mutateMutex` 让新任务多挂起一次，也会在 `FMutex.withLock` 内再次触发嵌套 key 上下文探针）
- `isBusy` 在锁内同时检查 `_job` 或 `_runningJob` 是否未完成（`isCompleted == false`）：排队任务被取消后可能先于 `_runningJob` 结束，两个字段都必须看；判忙看是否完成而不看是否活动（被取消但尚未退出的排队任务仍算忙，被顶替而不再是 `_job` 的排队任务除外），也不看字段是否为 `null`（任务完成到清空登记之间不算忙）
- 判忙条件只写在 `isBusy` 里，`mutateOrThrow` 先检查 `ensureActive`，再在同一次加锁中调用 `isBusy` 判忙并把不忙的自己同时设为 `_job` 与 `_runningJob`；判忙时抛出异常且不改动两个字段
- `isBusyFlow` 的值只从 `isBusy` 读出，在 `mutate` 登记并取消上一任务后、`mutateOrThrow` 登记后、任务结束清空登记后各调用一次 `syncBusyFlow`
- `syncBusyFlow` 在 `_lock` 外赋值后必须复查 `isBusy`，变化则重新同步，防止并发旧值覆盖新值；线程在读取和赋值之间被抢占且期间其他线程任务整个结束时，状态流可能多出一对 `true`、`false`，这是已接受的限制（修复需加状态版本号并自建只读 `StateFlow`，代价过大），审查时不作为 bug 上报
- 任务结束时的 `syncBusyFlow` 在完成回调里执行（任务已完成、调用方尚未恢复），没有其他未完成任务时，单线程下 `load` 返回时刻状态流已恢复 `false`
- `cancel` 与 `cancelAndJoin` 共用 `cancelJobs`：发起取消前在锁内一次性读出 `_job` 与 `_runningJob`（之后不再读字段，也不循环重试直到无任务，避免单线程忙等卡死或误取消、误等待 `Unconfined` 调用方 `finally` 中新发起的加载），锁外必须先取消 `_job` 再取消 `_runningJob`（顺序不能调换，否则 `Unconfined` 运行任务内联结束会让尚未取消的排队任务立即开始执行）
- `cancelAndJoin` 取消后先等 `_job` 再等 `_runningJob`（不能只等 `_runningJob`，否则排队任务晚退出会导致返回后 `tryLoad` 仍判忙）；等 `_runningJob` 时不再引用 `_job`；等 `_job` 期间仍引用 `_runningJob`（运行任务先结束时需等排队任务获得一次调度才释放）是已接受的限制，审查时不作为 bug 上报
- `_mutateMutex` 保护可能挂起的用户 block 并提供嵌套检测；`doMutate` 在 `FMutex.withLock` 内执行 block 前再次检查 `ensureActive`，拦截 `withContext` 安装线程上下文期间发生的取消

### `FMutex` 与嵌套调用

- 每个 `FMutex` 实例拥有独立的 `CoroutineContext.Key`（不能改为共享或静态 key，否则不同实例相互嵌套会被误判）；同一实例嵌套调用抛出消息为 `Nested invoke` 的 `IllegalStateException`
- 嵌套检测依赖协程上下文，以下三项限制公开 KDoc 必须持续说明：
  - 通过 `runBlocking`、新线程或新根作用域绕开原上下文时无法检测，可能导致自锁
  - 锁内向协程上下文加入元素，在 `flow {}` 的 `withLock` / `onLoad` 内 `emit` 会违反 Flow 上下文约束
  - 在 `withLock` / `onLoad` 内继承上下文但换成独立 `Job` 的协程，在锁释放或加载结束后调用同一实例仍会抛出 `Nested invoke`（已接受的限制，审查时不作为 bug 上报，也不要修复）
- 锁内通过 `withContext` 提供三项行为保证（更换实现时必须保留，公开 KDoc 必须持续说明，其中前两项与 `kotlinx` 的 `Mutex.withLock` 不同）：
  - 调用方已取消时不执行 `action`，锁空闲时也一样
  - 执行期间调用方被取消时，即使 `action` 吞掉取消并正常返回，`withLock` 仍抛出取消异常
  - 锁等 `action` 内用当前上下文启动的子协程结束才释放，子协程的非取消异常从 `withLock` 抛出

### `FSyncer`

- `FSyncer<out T>` 支持泛型协变，不能移除 `out` 或在逆变位置使用 `T`，否则属于破坏性 API 变更
- `sync` 入口先执行 `_mutex.checkNested()` 和 `ensureActive()`，防止嵌套调用死锁，也防止已取消的调用方启动任务或取消运行中的任务
- `block` 通过 `GlobalScope.async` 在工厂函数指定的 `dispatcher`（为 `null` 时在 `createJob` 阶段读取 `Dispatchers.Main`）上以 `CoroutineStart.LAZY` 创建并独立执行，不继承调用方的协程上下文（经由其他 `FSyncer` 间接调用时无法检测嵌套，公开 KDoc 必须持续说明）；任务一旦发起，所有等待方都取消也不会取消该任务
- `_task`、`_job`（最近创建的执行协程）和 `_runningJob`（获准进入 `block` 的执行协程）均在 `_lock` 内维护；`acquireTask` 按当前任务与等待方状态分支处理：

| 当前状态 | `restart` | 锁内状态更新 | 锁外动作 |
|---|---|---|---|
| 无任务或 `waiters == 0` | 任意 | 新建 `SyncTask` 与 `LAZY` 协程，更新 `_task`、`task.job`、`_job` | 取消旧 `task.job`，启动新协程 |
| `waiters > 0` | `false` | `waiters++`，直接复用当前 `SyncTask` | 无 |
| `waiters > 0` | `true` | `waiters++`，复用同一 `SyncTask`（已有等待方不取消，继续等待新结果），新建 `LAZY` 协程替换 `task.job` 与 `_job` | 取消旧 `task.job`，启动新协程 |

- `newJob.start()` 若在调度阶段抛出异常，在 `acquireTask` 中捕获并兜底调用 `completeTask` 完成 `deferred` 及取消 `newJob`，回到 `sync` 的 `try/finally` 递减 `waiters` 并按异常类型返回 `Result.failure` 或重抛 `CancellationException`
- 等待计数 `waiters` 在 `sync` 的 `finally` 中递减：最后一个等待方被 `Job.cancel` 后尚未恢复执行 `finally` 前 `waiters` 仍大于 `0`，此时普通 `sync()` 会复用当前任务；公开 KDoc 必须持续说明这一限制
- `cancel` 与 `cancelAndJoin` 共用 `cancelJobs`：锁内取出并清空 `_task`、记录 `cancelCause = FSyncer.ManualCancellationException()`，并一次性读出 `_job` 与 `_runningJob`，锁外先取消 `task.job` / `_job` 再兜底取消 `_runningJob`，使后续 `sync` 不复用已取消任务
- `deferred` 统一由执行协程退出时完成：尚未 `start()` 的 `LAZY` 协程在 `cancel` 内同步完成；已 `start()` 但尚未进入 `block` 的协程无需等待上一任务结束，待调度退出后完成；已进入 `block` 时在当前任务结束后交付 `ManualCancellationException`
- `cancel` 不做嵌套检查；`cancelAndJoin` 入口先执行 `_mutex.checkNested()`（不做前置 `ensureActive()`，调用方已取消时仍必须发起取消，只是不保证等待完成，空闲时直接返回），调用 `cancelJobs` 取消后在锁外通过 `Job.join()` 先等 `_job` 再等 `_runningJob`（均已在 `cancelJobs` 中取消，不会触发 `LAZY` 启动；等 `_runningJob` 时不再引用 `_job`）；之后发起或重启的同步不受影响且不在等待范围内，同步任务的异常或取消原因不从 `cancelAndJoin` 抛出
- `doSync` 用 `_mutex.withLock` 串行保护 `block`（含 `NonCancellable` 清理和子协程等待），锁内执行 `block` 前先校验 `task.job === job` 拦截被 `restart = true` 顶替的旧协程，再检查 `task.cancelCause`（避免锁外 `job.cancel` 尚未执行时提前返回导致等待方挂起），最后校验 `_task === task`（通过时在同一次加锁中登记 `_runningJob = job`）和 `ensureActive()` 拦截被顶替的孤儿任务
- `completeTask` 在锁内先清空等于当前 `job` 的 `_job` 与 `_runningJob`，再校验 `task.job === job`（被 `restart = true` 顶替的旧协程既不清空 `_task` 也不完成 `deferred`）并清空 `task.job`（避免 `restart = true` 共用 `SyncTask` 时仍在清理的旧协程继续持有已结束的新协程），若 `_task === task` 则清空 `_task`，优先采用已记录的 `task.cancelCause`（防止 `cancel()` 先登记取消后仍交付旧结果），并在锁外完成该任务自身的 `deferred` 以唤醒已解绑任务的等待方
- 除 `CancellationException` 外的所有 `Throwable`（含 `Error`）包装为 `Result.failure`；`block` 抛出的 `CancellationException` 在调用方未取消时原样重抛，调用方自身已取消时优先抛出调用方的取消原因

## 测试约定

- 库的 JVM 单元测试统一放在 `:app`（`:lib` 未配置测试依赖），通过 `friendPaths` 访问同一构建变体的 `:lib` 内部成员；`MutatorTest` 显式抑制 `INVISIBLE_REFERENCE` 和 `INVISIBLE_MEMBER` 以兼容 IDE 分析
- 测试使用 `kotlinx-coroutines-test` 的 `runTest`、`runCurrent`、`advanceUntilIdle`，Flow 断言使用 Turbine；`runTest` 默认超时在 `app/build.gradle.kts` 中设为 10 秒，需要更久时显式传 `timeout`
- 测试方法名使用反引号包裹的英文句子并使用 `{}` 块体，例如 ``fun `test load when loading`() { runTest { ... } }``
- 跨协程边界验证异常原始实例时使用带业务字段的异常，避免调试模式的堆栈恢复复制异常
- 验证并发执行顺序时，向列表或字符串形式的容器追加标记
- 修改并发逻辑时至少覆盖成功、异常、取消、嵌套调用、锁释放与引用释放；`FLoader` / `FMutator` 额外覆盖忙状态与 `isBusyFlow` 状态序列，`FSyncer` 额外覆盖多等待方共享、`restart = true` 与孤儿任务重入
- 引用释放测试在测试协程退出后等待真实 GC，保持实例存活且不再发起新任务；验证清理期间的引用释放时，用独立根 scope 保持旧任务清理挂起，GC 检查后再放行
- 排队任务结束后的引用释放必须在旧任务清理期间验证（替换方和 `cancelAndJoin` 此时仍在等待）；运行任务结束后的引用释放必须在替换它的新任务仍在运行时验证
- 验证取消期间内联发起的新任务不受影响时，让新任务保持挂起到取消方返回之后
- 断言被取消的任务未执行完回调时，回调等到放行信号后要再检查 `ensureActive`（信号先完成时 `await` 不挂起也不检查取消）
- 验证失败或被拒绝的调用未破坏任务登记时，让旧任务保持运行再用新任务替换它（仅测判忙或调用方取消发现不了登记损坏）
- 需要让某个任务停在恢复前时，给它单独的 `TestCoroutineScheduler`

### 压力用例

| 验证内容 | 轮数 | 依据 |
|---|---|---|
| `tryLoad` 判忙与登记的原子性 | 1000 | 低于此量级在机器满载下会漏检回归，不要调小轮数 |
| 已取消的 `tryLoad` 调用方不让空闲 Loader 变忙 | 2 万 | 覆盖高并发竞态窗口，不要调小轮数 |
| `mutate` 进入时登记的加锁 | 3000 | 覆盖登记竞态窗口，不要调小轮数 |

- 验证任务登记的压力用例不能让所有回调自行结束（串行执行有 `_mutateMutex` 兜底，掩盖登记错误）：让多数回调仅在被取消时结束，并用收尾协程反复替换（收尾协程自身必须捕获取消异常后继续），直到所有调用方结束
- 压力用例里 `NonCancellable` 中的调用方超时取消不掉，其回调必须能自行结束；调用方在 `NonCancellable` 中且回调不会自行结束的用例必须带 `@Test(timeout)`，防止回归时卡死全量测试
- 压力用例里 `cancelAndJoin` 正常返回后，校验调用前已进入的回调均已退出

### 实现约束的保护方式

| 实现约束 | 保护方式 |
|---|---|
| `mutateOrThrow` 的判忙与登记在同一次加锁中 | 压力用例 |
| `mutate` 进入时的登记与恢复后的顶替判断在锁内 | 压力用例、持锁用例 |
| 顶替判断与登记 `_runningJob` 在同一次加锁中 | 持锁用例和压力用例都不能稳定发现，靠代码审查保证 |
| 任务结束时的清空、`cancel` / `cancelAndJoin` 的读取、`isBusy` 的读取在锁内 | 持锁用例 |
| 判忙看任务是否完成而不看字段是否为 `null`，`FLoader.isBusy` 不读 `isBusyFlow.value`，`mutateOrThrow` 不另写判忙 | 持锁用例（依赖 `_lock` 可重入及 `newBusyCause()` 在锁内创建） |
| `syncBusyFlow` 在锁外赋值 | Unconfined 收集者卡在赋值调用里，断言其他线程的 `isBusy` 未停在 `BLOCKED` |
| `syncBusyFlow` 赋值后复查 | 持有 `MutableStateFlow` 自身的锁，把结束回调挡在读取和赋值之间（若协程库内部加锁实现变化，会在 `BLOCKED` 断言处显式失败） |
| `SyncerImpl` 各阶段对共享状态（`_task`、`_job`、`_runningJob`、`waiters`、`cancelCause`）的读写与校验在 `_lock` 内 | 压力用例、持锁用例 |

- 持锁用例借锁内创建的 `newBusyCause()` 或反射从外部持有 `_lock`（若把 `newBusyCause()` 挪到锁外需同步改写用例）
- 用反射的用例依赖私有成员名 `_mutator`、`_job`、`_runningJob`、`_lock`、`_isBusyFlow`、`_task`、`job`、`deferred`、`waiters`、`cancelCause`、`createJob`，改名时需同步修改
- 单线程下 `isBusy` 与 `isBusyFlow.value` 在可观察时刻始终相等，多线程压力用例也难以撞上读取与赋值之间的抢占窗口，状态流复查与锁范围依赖持锁用例保护；而顶替判断与登记 `_runningJob` 若拆成两次加锁，每一半仍各自加锁且不为此在库内加测试钩子，因此靠审查保护

### 设备测试

- 真实 `Dispatchers.Main.immediate` 上的收集者重入不设常驻设备测试（库代码不区分调度器），审查时不作为覆盖缺口上报
- 升级 `kotlinx-coroutines` 后如需确认主线程 `Main.immediate` 的内联收集与延后调度行为，在模拟器上临时验证即可

### 覆盖范围

| 测试类 | 核心职责 |
|---|---|
| `LoaderTest` | `FLoader` 加载结果、取消原因优先级、忙状态与 `isBusy`、排队与清理等待、嵌套调用、内联重入与 `isBusyFlow` |
| `LoaderCallbackTest` | `load` / `tryLoad` 回调异常包装、子协程生命周期、上下文切换期间的取消与 Flow 上下文约束 |
| `LoaderQueuedCleanupTest` | 排队调用方取消或超时后的忙状态保持与旧任务清理等待 |
| `LoaderReferenceTest` | `FLoader` 在成功、失败、替换和手动取消（含运行中与清理期间）后的引用与回调闭包释放 |
| `MutatorTest` | `FMutator` 内部任务登记、链式取消、顶替、取消顺序、`isBusy` / `isBusyFlow` 同步及持锁保护 |
| `MutexTest` | `FMutex` 互斥、锁释放、已取消调用方拦截、子协程生命周期、嵌套检测与 Flow 上下文约束 |
| `SyncerTest` | `FSyncer` 调度器与协变、多协程共享、`restart = true`、孤儿任务重入、`cancel` / `cancelAndJoin`、异常与取消传播、嵌套检测、`_lock` 竞态保护、压力测试与引用释放 |

## 审查约定

- 「并发语义与不可破坏的约束」中已写明且有用例固定的行为按设计处理，审查时不作为 bug 上报，也不提修复方案；若公开 KDoc 未说明，可建议补充说明
- 下表中的建议已评估且决定不做，审查时不上报，也不提修复方案：

| 不做的建议 | 原因 |
|---|---|
| `doLoad` 和 `safeRunCatching` 只捕获 `Exception`，不把 `Error` 包装成 `Result.failure` | 与 `runCatching` 行为一致，修改属于行为变化 |
| 公开异常覆写 `fillInStackTrace`，不抓取堆栈 | 堆栈方便使用方排查 |
| `cancelJobs` 给两个任务共用一个取消原因实例 | 只省一次异常创建，不值得让两个任务共享同一实例 |
| 去掉 `mutate`、`mutateOrThrow` 入口与 `FMutex.withLock` 的重复嵌套检查 | 开销可忽略，为此增加 internal 加锁入口不划算 |
| `FMutex` 按实例缓存 `NestedElement`，不在每次 `withLock` 时新建 | 只省一次小对象分配 |
| 给 `FMutex` 嵌套标记增加生命周期 / “已结束”状态，避免继承上下文的独立 `Job` 协程误报 `Nested invoke` | 正常调用不会这样启动协程，不引入带状态的上下文标记 |
| `mutate`、`mutateOrThrow` 把清空登记的结束回调挪到 `ensureActive` 或判忙登记之后 | 只省被拒调用的一次同步；入口先注册更稳妥，改动登记逻辑也不易漏清空 |
| `mutate` 被顶替分支改成 `if/else` 或在 `ensureActive` 后加 `error`，让 `doMutate` 结构上不可达 | `cancel` 后紧跟的 `ensureActive` 必定抛出，注释已说明直接退出 |
| `FMutex.withLock` 拿锁前检查 `ensureActive`，避免已取消的调用方先拿到锁 | 只能缩小窗口，检查后仍可能被取消再拿到锁 |
| `FSyncer` 记录回调是否已开始，对尚未开始的任务在 `cancel` 锁外直接完成 `deferred` | 保持 `deferred` 单一完成路径，避免增加重启状态同步及在 `cancel` 调用线程内联恢复 `Unconfined` 等待方 |

## 编码与发布约定

- Kotlin 代码使用 2 空格缩进，注释和 KDoc 使用中文
- 每次行为变化都更新 `CHANGELOG.md`，使用现有的 `⚠️ Breaking Changes`、`✨ Improvements`、`🐛 Bug Fixes`、`📝 Documentation` 分类；不影响使用方的内部改动不写入 changelog
- 破坏性变更在 changelog 中附带 `Migration` 代码示例
- 发版时更新 `lib/gradle.properties` 中的 `VERSION_NAME`；版本发布提交标题使用版本号，例如 `1.7.1`
