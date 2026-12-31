# 智能记账开放条件与隔离试点

**v0.8.4 普通套件继续只读。** 手动记账照常使用。未获得本阶段新增的云端调用授权，冻结版本真实模型复验为 BLOCKED。真人审批体验为 PENDING。没有确认用户手机上的现有签名和数据保留情况，真机覆盖升级为 BLOCKED。上述任意一项都足以阻止正式开放。

## 范围与操作

普通 Expense 只提供 `expense.summary`、`expense.list` 和 `expense.get`。普通 debug 与 release 均没有可开启写入的入口。只有专门以 `-PpaosExpensePilot=true` 构建的 debug 试点包含运行时开关。试点与普通版包名相同，**只能在隔离环境使用，不得覆盖真实账本**。

1. 在专用测试环境中打开试点，选择合成账本的固定币种。在 Expense 的「设置」中打开「助手记账试点」。新账本和升级自 v0.1.3 的账本均默认关闭。
2. 在手机助手的应用中心点击「重新扫描已安装应用」，也可在 Expense 应用详情点刷新图标。按需分别授予读取和写入权限。全自主模式不能自动获得 `expense.write`。如需外传，仍要单独授权。
3. 只在用户明确发起单笔记账后核对字段、检查重复并最终审批。打开开关不会授予任何权限，也不会提交消费。试点没有修改、删除、批量写入或后台监控工具。
4. 关闭开关后新写入立即受阻。再次扫描可刷新手机助手中的候选目录。手动开关不会清除已提交交易、历史回执、待核对任务或已有的独立授权。要同时撤销授权，请到权限中心关闭对应权限。重新打开后仍须重新读取账本并审批。

## 执行边界

- [账本](../android/apps/expense/src/main/kotlin/com/paos/expense/Ledger.kt) 使用 Room 2→3 迁移，仅给 Book 增加默认值为零的 `entrySince` 列。保留 1→2 迁移。开关持久化到本机，导出文件不含开关，导入后默认关闭。旧版应用没有 3→2 降级迁移。
- 开启时在同一事务中递增版本并保存本次开启的起始版本。重复开启不重复递增。关闭时清零开关。读取、已提交账单和先前核对所需的应用实例代际保持独立。
- [服务](../android/apps/expense/src/main/kotlin/com/paos/expense/ExpenseAgentService.kt) 仅在试点检查开关。关闭时实时工具清单没有 `expense.create`。开启时输入约束包含本轮起始版本，关闭再开启后原工具定义和原审批绑定的版本都会失效。手机助手缓存的旧候选可能暂时保留，手动扫描会重新获取定义。派发前仍按原机制核验完整工具定义。
- [AgentAapService](../android/agent-sdk/src/main/kotlin/com/paos/sdk/AgentAapService.kt) 在调用方身份核验后允许读取按请求生成的工具快照，继续为快照附加实例代际校验。其他服务沿用懒加载分派器。AAP 版本保持 v0.1。
- [落库事务](../android/apps/expense/src/main/kotlin/com/paos/expense/Entry.kt) 在收据回放和实际新增之前，再核对构建类型和开启代际。即使旧分派器在关闭前已经取得，关闭事务先提交后也不能新增。已先提交的成功操作不会回滚。结果未知时保留原操作，通过有读取授权的 `expense.get` 核对，不为恢复重开写入。

## 主机回归

可在同一提交分别执行以下两条命令。使用项目现有签名及环境，按平台替换 Gradle 启动器。

```sh
./gradlew -I scripts/expense-host.gradle :android:apps:expense:testDebugUnitTest --tests com.paos.expense.EntryGateHostTest
./gradlew -I scripts/expense-host.gradle -PpaosExpensePilot=true :android:apps:expense:testDebugUnitTest --tests com.paos.expense.EntryGateHostTest
```

[主机入口](../scripts/expense-host/EntryGateHostTest.kt) 与仪器测试复用[交易断言](../android/apps/expense/src/androidTest/kotlin/com/paos/expense/gate/EntryGateChecks.kt)。使用 Robolectric API 34、原生 SQLite 和 Room 生成的 DAO。通过进程内 AAP 客户端，保存首次读取的工具定义及比较模板，验证切换后原模板首次复核即失败，刷新后成功。普通构建另验证直接调用落库函数也不能派发，试点构建另验证幂等和重复消费。此组不涉及系统 Binder、签名安装、真实识别或真人操作。

## 专用模拟器回归

使用 `ranchu` 专用模拟器、合成数据和对应构建的 Android 测试包。以下为 AndroidJUnitRunner 参数，运行器为 `com.paos.expense.test/androidx.test.runner.AndroidJUnitRunner`。先执行依赖固定账本版本的读取用例，再切换试点。

|构建|参数|断言|
|---|---|---|
|普通及试点|`-e class com.paos.expense.EntryGateTest -e synthetic gate`|独立 Room v2 数据库迁移后关闭，保留原消费和回执。普通版无法启用。试点另测拒绝写权限、关闭与重开、旧审批和旧分派器拒绝、数据库重开、关闭后只读核对。JPY 820 与 USD 48.50 分开写入两份合成账本，核对 820 与 4850 个最小单位及回执摘要|
|试点|`-e class com.paos.expense.ExpenseTest#durableEntryReceipt -e synthetic entry`|独立 CNY 账本主动开启后验证同键并发只落一笔、进程内关闭重开数据库、异参冲突、同额提醒和明确第二笔。版本相对于开启后的初值计算|
|试点|`-e class com.paos.expense.ExpenseTest#pilotSwitch -e synthetic enable-pilot`|在已初始化的测试账本中操作实际设置开关，核对 UI 及 Room。供后续 Phone Agent 跨进程测试使用|
|试点|`-e class com.paos.expense.ExpenseTest#pilotSwitch -e synthetic disable-pilot`|在同一隔离测试账本关闭开关，核对 UI 及 Room|

这些用例分别覆盖本地 AAP 分派、Room 事务和 Compose 操作。它们不能证明真实模型理解外币、真人完成审批或物理设备安全升级。实际运行结果见[交付报告](PAOS_0_8_4_REPORT.md)。

## 正式开放前仍须满足

冻结版本通过真实模型复验，核对基本自然语言记账、金额、币种、类别和日期。验证每笔审批的编辑、拒绝和取消，验证重复消费和故障恢复。完成真人交互、同签覆盖及数据保留验收，并确认无未处置关键安全缺陷。任一项缺少可信证据时，普通套件继续只读。
