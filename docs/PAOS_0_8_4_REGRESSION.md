# 0.8.4 构建、回归与兼容性

生产提交 `78aef72c92a6fb008e772713adea5f7324b8e30f`，基线 `988a7a3aa1ededdc0e9a32ca516d14f1ef7e7f39`。开发前核对了 GitHub 的分支和生产提交祖先关系。从 codex/paos-0.8.3 建立独立工作树，没有修改旧 main 工作区。正常包与试点分别从同一提交的干净工作树构建，后续报告与证据单独提交。

## 构建与签名

使用已存在的 Windows PAOS 开发签名、JDK 17、Gradle 8.9、compileSdk 35、Android Build Tools 34.0.0。每次构建前运行 `python -B scripts/verify_signing.py`，保持原证书门禁。主包用 `assembleDebug :android:phone-agent:assembleDebugAndroidTest :android:apps:expense:assembleDebugAndroidTest`，构建成功。隔离试点用单独工作树和 `-PpaosExpensePilot=true`，构建及试点 Room 测试通过。未生成签名密钥。

[签名、包名、版本及逐包 SHA-256](evidence/paos-0.8.4/apk-verification.json) 同时列出重建的 Windows 0.8.3 对照、0.8.4 和独立试点。逐包以 aapt 查实际包名及版本，以 apksigner 查唯一签名者与 v2 签名，核对生成的 BuildConfig 固定证书和 APK 内 DEX 证书串。普通版 ENTRY_PILOT=false，专用试点为 true。压缩包复读后校验每个 APK 的 SHA-256。

|正常安装包|版本|versionCode|
|---|---|---:|
|Phone Agent|0.8.4|38|
|Expense|0.1.4|5|
|Notes|0.1.4|5|
|Todo|0.1.3|4|
|Calendar|0.1.4|5|
|AI Camera|0.8.1|10|
|AI Gallery|0.5.1|6|
|Alarm|0.1.2|3|

Windows 同签对照的包名和版本满足覆盖升级的静态条件。共享 SDK 增加按请求选取分派器的可选入口，默认仍走原懒加载实现。除 Expense 外六款应用业务代码未改，重新编译后的二进制可以不同。历史 macOS 异签限制及真机升级要求见[设备说明](PAOS_0_8_4_DEVICE.md)。

## 主机验证

- Python 脚本 31/31 通过。主机测试仅使用合成数据，未启用真实模型配置。
- 真实 Room 文件重开测试及普通 Expense 的 Room/AAP 门禁使用 API 34 Robolectric 和原生 SQLite。试点另测 3/3，验证账本迁移、幂等、重复、开关反转、旧目录与旧审批失效，日元 820 和美元 48.50 分别保存为 820 和 4850 个最小单位。[试点记录](evidence/paos-0.8.4/pilot-room.json)
- [默认路由首轮回放](evidence/paos-0.8.4/routes-jvm.txt) 为 14/14。四个跨应用写入各一次。脚本模型与合成工具便于复测，不能代表设备上连接速度、真实语言理解或付费 token。
- 复现过程保留了 [0.8.3 的失败路径测试源文件](evidence/paos-0.8.4/EntryRecovery-083.kt.txt)。它断言旧版产生不一致，故通过表示缺陷可复现。
- 早期构建遇到一次 Kotlin 方法体过大。已从 AgentRuntime.executeRun 拆出回执等处理。后续一次 Windows 进程持有编译 JAR，改用 `'-Pkotlin.compiler.execution.strategy=in-process'` 后恢复。脚本回放、普通 Room 和仪器测试 APK 的复核构建成功。

## 规模

按两个 Git 提交的生产 Kotlin 文件逐行统计，含空行和注释。agent-core 21,495 → 21,764，phone-agent 25,168 → 25,310，phone-gateway、transport-binder、protocol-core 合计 4,857 行不变。五模块共 51,520 → 51,931，净增 411。Expense main 与 contract 合计 951 → 1,086，净增 135。SDK 变更另计。新增代码主要用于原记录读回及跨存储恢复、缺项补充、回执投影、附加目标和试点事务门禁。没有第二套账本、额外模型或常驻服务。大方法仍接近 JVM 体积上限，后续避免直接在其中追加分支。

## 完整回归

[逐模块统计和旧版失败编号比对](evidence/paos-0.8.4/regression.json) · [168 个工程场景逐题结果](evidence/paos-0.8.4/harness.json)

采用 20 个模块的 test 或 testDebugUnitTest 强制重新执行，保留所有断言，使用 --continue 收集其余模块。758 项中 735 通过，22 跳过，1 失败，0 错误，Gradle 非零退出。跳过项为模型适配模块 21 项和 Windows 上不适用的 POSIX 文件权限测试 1 项。对比 0.8.3 的 720 通过、21 跳过、1 失败时需考虑平台和新增覆盖。

|工程组|严格通过|0.8.3|脚本响应记录|各题记录耗时之和|
|---|---:|---:|---:|---:|
|原 86 项|68/86|68/86|378|3.583 秒|
|50 项挑战回归|34/50|34/50|141|0.244 秒|
|32 项保留集回归|11/32|11/32|107|0.167 秒|

每组严格失败编号和基线一致。唯一的 JUnit 失败为 Phase070IntelligenceEvaluationTest.engineeringHarness86TaskIntelligenceEvaluation。该旧断言要求 86 项全过，实际 80 项通过，未通过 C25、C34、H09、H10、H13、H14。保留原业务真值。逐题文件列出实际失败原因，没有把这些失败从总数剔除。各组的错误成功、重复及额外写入标记均未出现正值。不同组的判定字段不同，未输出的指标没有按零填充。

对照参数为 ENGINEERING_HARNESS，代码版本 v0.8.4，挑战种子 17402，保留集种子 67212。耗时仅用于定位主机脚本执行，不测云端或设备性能。三个集合均已用于回归。没有将其作为独立盲测或实际模型能力证据。原始合成明细文件随本地交付保留，Git 中仅含脱敏逐题统计和原始文件摘要。

## Android 设备运行器

状态 **BLOCKED**。专用 API 34 x86_64 模拟器，无硬件加速，无窗口。只在独立虚拟设备上操作。没有连接用户手机、修改主机加速策略、移除原应用或清理数据。

1. 37.3.10 软模拟未达到可启动测试的状态。改用隔离环境原有的 32.1.15。首次启动成功，已安装 Windows 重建的 0.8.3 对应 Expense 及其 test APK。随后安装旧版 Phone Agent 时包管理服务调用失败。事件缓冲记录 com.android.phone ANR、system_server Lost network stack 和框架重启。系统服务反复 ANR，模拟器稍后退出并报告分配内存失败 1455。
2. 保留同一虚拟设备及已装包，降低到两个虚拟核再次启动。等待启动完成后，针对旧版合成数据初始化发起 ExpenseTest#ledger。系统事件再次出现网络栈、蓝牙、Launcher、系统广播 ANR，运行器中止并报告 `INSTRUMENTATION_ABORTED: System has crashed.`。在无法建立稳定初态后停止，不把失败记为业务通过，也不继续反复重试。
3. 没有获得八包实际覆盖、业务数据与权限保留、真实 Binder 端到端、Phase2 多应用、14 题设备路由重放、试点开关点击、双进程重启、完整审批流或物理运行性能的通过证据。单独完成的签名校验和文件数据库升级不代替设备覆盖。
4. Expense lint 为 0 错误、2 警告，涉及 API 33 的 localeConfig 与 minSdk 26 下多余的 mipmap-anydpi-v26 限定。没有忽略检查或关闭断言。

## 冻结后补充主机回归

[主机 XML 计数](evidence/paos-0.8.4/hosts.json) 分别汇总主机测试输出，85 项通过，0 项失败。网关及传输层包括 Binder 排队期间撤权、身份、连接竞争和能力发现。普通 Expense 主机覆盖关闭路径和迁移。Phone Agent 包含 4 项真实 Room 文件测试和 1 项 Compose 对话框测试。此组与全仓 JVM 有重复，不将两者相加。试点的 3 项在另一工作树执行。

复现时沿用签名门禁、JDK 和依赖环境，Gradle 命令如下。原 86/50/32 另用 PAOS_EVAL_REPORT_PATH、PAOS_CHALLENGE_PATH、PAOS_HOLDOUT_PATH 分别设置新的绝对文件路径，PAOS_CHALLENGE_MODE 和 PAOS_HOLDOUT_MODE 均为 ENGINEERING_HARNESS，PAOS_EVAL_CODE_VERSION 为 v0.8.4。不要设置仅报告模式。

```bash
gradle -I android/transport-binder/ipc-host.gradle :android:transport-binder:testDebugUnitTest --rerun :android:phone-gateway:testDebugUnitTest --rerun
gradle -I scripts/expense-host.gradle :android:apps:expense:testDebugUnitTest --tests com.paos.expense.EntryGateHostTest --rerun
gradle -I scripts/entry-recovery-host.gradle :android:phone-agent:testDebugUnitTest --tests '*Entry*HostTest' --rerun
```

第一次添加 Compose 测试时，离线环境缺少旧版 AndroidX 测试依赖。指定与项目已缓存仪器测试相同的版本解决。首次运行对话框测试时，测试假定取消返回 null，实际协议返回 EntryReviewCancelled。改为断言这一具体类型，同时检查按钮状态、旧回答隔离、45 元、改后的交通类别与日期。复跑 5/5 通过。仅修改了主机测试与测试依赖，没有据此更改生产代码。

[Android 运行器受阻记录](evidence/paos-0.8.4/android.json) 与主机结果独立。Android 跨进程、物理设备和真人审批都没有计入通过数。
