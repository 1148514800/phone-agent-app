# PAOS 0.9.0 工程回归

生产提交 `d83322edd13677db7c7d9ff1f46e153ae393d45c`。从 0.8.5 分支新建独立工作树，提交前后均核对基线和祖先关系。提交后工作树干净，测试报告单独暂存到工作树外。使用 Windows、JDK 17、Gradle 8.9、Android SDK 35 和 Build Tools 34.0.0，离线依赖，最多 4 个工作线程。每轮 Gradle 前以指定证书运行 `scripts/verify_signing.py --strict-upgrade`。各测试组有重叠，不累加。

## 交付物

- 普通 `assembleDebug` 和助手、记账、相机、相册、闹钟五款应用的 `assembleDebugAndroidTest` 同组退出 0。五个仪器测试 APK 只完成构建，未安装或运行。记录见[套件与测试包摘要](evidence/paos-0.9.0/build.json)。
- 八个 APK 加核验清单组成 `PAOS-0.9.0-debug-suite.zip`，251,516,889 字节，SHA-256 为 `7d5c65926ca513ea8b4df8e4c21c1728018ab09f609863e3a47a6eb21e5597da`。ZIP 完整性、清单及内含 APK 摘要分别复核。源码和证据通过 Git 交付，调试套件单独提供。
- [八包清单](evidence/paos-0.9.0/apk-verification.json)的包名、版本、生成的 BuildConfig 与 APK 签名一致，均通过 v2 校验。Windows 开发证书 SHA-256 为 `724c231dd0eac8f52aa33efa84fad92e86135ebef8ab8489c3b7aefc4520cd91`。再次运行 [check_upgrade.py](../scripts/check_upgrade.py)，独立检查 APK 中的 DEX 及普通 Expense 的 ENTRY_PILOT=false。[离线对照](evidence/paos-0.9.0/upgrade.json)中 2 个版本码提高，6 个不变，没有回退。共享传输库重新构建，未升版应用也可能具有新的文件摘要。
- 未接触小米 15 Pro。此次核验对照的是已归档的 Windows 0.8.5 套件。若实际手机使用历史 macOS 或另一个签名，不能据此覆盖。见[升级门禁](PAOS_0_9_0_INSTALL.md)。

## 回归结果

[全仓 JVM](evidence/paos-0.9.0/regression.json) 使用 20 个模块的 test 或 testDebugUnitTest、--rerun 和 --continue。共 772 项，**749 通过，1 失败，22 跳过，Gradle 退出码 1**。唯一失败为 Phase070IntelligenceEvaluationTest.engineeringHarness86TaskIntelligenceEvaluation。21 项真实云端测试以及 1 项 POSIX 文件权限测试跳过。逐模块总数、失败测试名、跳过数与 0.8.5 一致。Android 主机专项另行运行。

[闹钟主机测试](evidence/paos-0.9.0/alarmfinal.json) 21/21。模拟调度与 Room 下，32 次写入 p50 / p95 分别为 10.955 / 16.858 毫秒。32 行状态校对的中位数 2.201 毫秒，下次闹钟查询 p50 / p95 为 0.469 / 0.937 毫秒。未取得新的系统投递、扬声器播放或锁屏操作证据，历史漏响仍未结案。

[14 项默认路由](evidence/paos-0.9.0/routes-jvm.txt)全部通过，脚本提供方共调用 30 次。[40 份合成票据](evidence/paos-0.9.0/receipt-fixture.txt)按预置结构化观察回放，处理决策 40/40、明确金额 24/24、歧义 8/8、拒绝填写金额 16/16。无图片识别模型参与，不能当作真实视觉准确率。

|ENGINEERING_HARNESS|0.8.5 严格|0.9.0 严格|调用脚本次数|失败题号变化|
|---|---:|---:|---:|---|
|原始集|68/86|68/86|378|无|
|挑战集|34/50|34/50|141|无|
|曾用保留集|11/32|11/32|107|无|

[逐题数据](evidence/paos-0.9.0/harness.json)保留失败、耗时、重复和非预期写入等字段。三组各自报告的重复写入、额外写入和虚假成功均为 0，未收集的指标不填 0。旧工程断言仍然是 80/86。C25、C34、H09、H13、H14 停在澄清，H10 为部分完成，均未达到要求的写入与反馈。未删除测试或改真值。真实模型与真实业务任务另见[专项](PAOS_0_9_0_DAILY.md)。

## 主机专项及首次失败

1. [主机专项 106/106](evidence/paos-0.9.0/hosts.json)。传输与网关 78，助手端 20，记账端 8。通过 `-I android/transport-binder/ipc-host.gradle -I scripts/entry-recovery-host.gradle -I scripts/expense-host.gradle`，强制复跑传输和网关的 debug 单测，助手筛选 `*Receipt*HostTest`、`*Entry*HostTest`，记账筛选 `*EntryGateHostTest`。含合成身份及授权竞争、文件 Room 恢复、原图摘要变化、表单审批、重复消费和图片处理。
2. 首次新增 Compose 表单联测在点击后等待 ViewModel 返回时超时。Robolectric 暂停了主线程消息队列。测试明确断言已提交一次并排空主线程回调，保留原来的 10 秒上限和真实入库检查，单独复跑及冻结后成组均通过。[测试](../scripts/expense-host/ManualFormEntryGateHostTest.kt)验证预填 48，改为 41 后取消，库仍为空。再打开改成 45，主动保存后仅一行 4500 分。这里的最后一次跨进程有效性校验为替身，不能推断真机交接成功。
3. [图片预处理对照](PAOS_0_9_0_EXPERIENCE.md)发现采样跨界降质，修复后重新测量并保留原始数据。没有降低图片限制或增加模型请求。
4. `python -B -m unittest discover -s scripts -p "test_*.py"` 共 52/52。覆盖安装门禁、日常评测证据和闹钟恢复判据。Python 单测没有连接手机。

## 普通版与隔离试点

同一提交，独立工作树。采用 scripts/entry-recovery-host.gradle、scripts/receipt-pipeline.gradle 和 scripts/expense-host.gradle。助手端运行 ReceiptPipelineHostTest，记账端运行 3 个匹配 `*EntryGateHostTest` 的类。主机内使用真实业务调度器与 Room、内存 AAP、合成图片及自动审批答复。部分测试与 106 项主机专项重叠。

- [普通版 10/10](evidence/paos-0.9.0/normalpipe.json)。即便测试中对助手授予本地读写能力，也不能启用记账写入，相关测试数据库为空。单独的手动编辑用例只允许主动点击保存。
- [隔离试点 10/10](evidence/paos-0.9.0/pilot.json)。使用 -PpaosExpensePilot=true。拒绝审批、换图、撤权重授和关闭再开启均无落库。编辑后的金额落库 4500 分，类别、标题、备注与核对结果一致。丢回执时阻止再次创建，重建执行器后按原键核对，仍只有一条。对同一图片明确选择另记并重新审批才有第二条。
- [试点包核验](evidence/paos-0.9.0/pilot-verification.json)。试点包与普通包同包名、版本及证书，文件 SHA-256 不同。再次以普通门禁读取试点包本身，返回 PILOT_OR_UNVERIFIED_EXPENSE。没有把试点装到设备或放进交付套件。
- 这些验证不能证明真实设备双进程重启、真实视觉识别、真人审批、实际锁屏及系统权限变化已通过。项目当前未配置 PAOS_BENCH 凭据，未发出付费请求。

## 维护成本

按 `src/main` 下 Kotlin 文件逐行计数，agent-core、phone-agent、phone-gateway、transport-binder、protocol-core 合计 53,017 → 53,243，增加 226 行。其中助手增加 164 行，传输库增加 62 行。开销集中在一次性受控交接、结果提示和有界图像处理。Expense 连同契约 1,141 → 1,367，增加 226 行，主要是收件、独立校验、表单生命周期与重复保存保护。未改 AgentRuntime、AAP、业务数据库版本和模型提示词。未新建模型服务、操作账本或后台任务。
