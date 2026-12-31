# PAOS 0.8.5 构建与回归记录

生产提交 `95c9bd24efad879d9c3e10b5fb7b3198cce7536d`，Git 工作树中无未提交文件。普通版与隔离试点分别使用工作树，同一提交。Windows 开发证书沿用已有密钥，JDK 17、Gradle 8.9、Android SDK 35、Build Tools 34.0.0。全程只使用合成数据，未操作物理设备。各组样本有交集，不合计通过数。

## 构建、签名与兼容性

构建任务独立复验成功，八款普通应用及 Phone Agent、Expense、Camera、Gallery 的仪器测试 APK 均已生成。试点 Expense 和仪器包单独构建。用 aapt 读取每个应用的包名、版本名和 versionCode，用 apksigner 验签。八款普通包与单独的 Expense 试点均通过 v2 校验，并检查了 BuildConfig 的证书和 DEX 内的证书固定值。八款应用与 0.8.4 的归档逐包对照，应用 ID 和证书一致，版本码均不降级。普通包 ENTRY_PILOT=false，隔离包为 true。检查 ZIP 中的 APK 与单包 SHA-256 一致，普通套件共 250,878,973 字节，SHA-256 为 `c7ba70f232ec04c92caa591e597ed41064e882d61efcb3229b88a7b03022f030`。构建与验签仅说明静态条件满足。

各包的应用 ID、实际清单版本、字节数、SHA-256、签名方案、签名证书及 BuildConfig 白名单见[普通套件核验](evidence/paos-0.8.5/apk-verification.json)及[隔离试点核验](evidence/paos-0.8.5/pilot-verification.json)。普通包和试点应用 ID 相同。隔离版绝不能覆盖用户账本。

Windows 证书为 `724c231dd0eac8f52aa33efa84fad92e86135ebef8ab8489c3b7aefc4520cd91`。历史 macOS 证书为 `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df`。如设备签名不同且无有效轮换证明，覆盖升级为 BLOCKED。没有通过卸载、重签或清空数据解决兼容性问题。

## JVM 与默认任务路由

最终 20 模块强制复跑共 772 项，749 通过、22 跳过、1 失败、0 错误。Gradle 测试退出码为 1，构建任务独立成功。21 项模型适配测试和 1 项平台相关的网络测试跳过。31 项 Python 测试通过。14 项默认路由回放通过 14 项，30 次脚本模型调用。普通版及试点主机专项与全仓 JVM 有重叠。

|ENGINEERING_HARNESS|0.8.4 严格|0.8.5 严格|脚本提供方调用|逐题耗时之和|
|---|---:|---:|---:|---:|
|原始任务|68/86|68/86|378|3.214 s|
|挑战回归|34/50|34/50|141|0.110 s|
|曾用保留集|11/32|11/32|107|0.119 s|

[逐题结果](evidence/paos-0.8.5/harness.json)和[汇总及原始文件摘要](evidence/paos-0.8.5/regression.json)保留本次全部失败，三组失败题号与 0.8.4 分别相同。各组所报告的重复、额外写入及虚假成功计数为零。未提供的指标不按零填补。旧工程断言要求全过，实际 80/86，未通过 C25、C34、H09、H10、H13、H14。未改动评分真值。挑战和曾用保留集的种子为 17402、67212。本次不据脚本调用或主机时长推断云端智能、Token 或手机性能。

[14 项路由](evidence/paos-0.8.5/routes-jvm.txt)使用原路由及脚本工具，[40 项字段回放](evidence/paos-0.8.5/receipt-fixture.txt)使用人工构造的结构化输出。票据细项指标及真实模型复验所需条件见[专项](PAOS_0_8_5_SAMPLES.md)。

## 主机专项

- [主机专项](evidence/paos-0.8.5/hosts.json) 96/96。含传输与网关 78 项、图片来源检查 3 项、文件 Room 任务恢复 4 项、普通 Expense 门禁与迁移 4 项、文字与重复核对对话框 2 项、票据 Compose 核对 5 项。使用 Robolectric 模拟身份、临时 URI 和设备 API。损坏图像用例产生预期解码失败消息。
- [只读联测](evidence/paos-0.8.5/normalpipe.json) 6/6。即使测试端添加读写授权，普通 Expense 仍无法启用，零写入且数据库为空。
- [隔离联测](evidence/paos-0.8.5/pilotfinal.json) 6/6。通过受控 URI 读取合成 PNG，脚本提供结构化观察。使用实际批准参数验证、Expense 调度器与 Room。拒绝、审批中换图、撤权重授及关闭再开启均没有记录。模拟 48 元改成 45 元后实际落库 4500 分，交通类别、标题和备注符合编辑。丢回执后核对原操作仍为一条。再次选择相同图片，明确另记并重新审批后共两条。没有把自动回复审批当作真人体验。
- [订正和未签发草稿反例](../android/phone-agent/src/test/kotlin/com/paos/phoneagent/Phase382AuthorityAndMigrationSecurityTest.kt) 纳入最终全仓。模型请求测试覆盖授权连续性、非法载荷、请求不可复用、历史隔离和网络边界撤权。

普通版与试点分别运行跨模块夹具。Phone Agent、Expense 调度器和 Room 在一台主机进程内协作，使用内存 AAP 传输。图片和编辑内容来自测试，视觉结果由替身提供。没有系统 Binder、实际上传、真人点击或设备进程被杀。夹具中的丢回执后重建执行器沿用原操作账本和 journal。另有文件 Room 恢复用例验证重新打开持久化存储，两者不能拼接为设备双进程验证。

## 首次失败与修正

1. 开发中首次编译时界面接线尚未齐备，出现 ReceiptFlow 未解析。相机及相册首次资源链接还遇到中文字符串编码问题。已完成接线并改正资源文件。
2. 首次把试点事务与对话框主机测试合跑，15 项中 7 项失败。1 项为联测夹具的工具枚举路径，6 项为 Compose 资源查找失败。试点限定本机 Binder 来源，并将包含 Expense 应用类的主机夹具与 Compose 资源测试拆开运行。生产依赖没有合并两个应用。首次独立试点结果来自 [d8dc1c0](evidence/paos-0.8.5/initial-pilot.json)。
3. 上述试点曾直接提交弹窗答复。复查发现真实重复消费按钮仍校验文字请求。最终改用原图像草稿绑定校验，补测篡改金额不可继续、相同图片和同日同额两种明确选择。没有复用原审批。
4. 初次整包构建在 Windows 遇到两个调试 classes.jar 被占用，已停止项目使用的空闲 Gradle 守护进程，重新串行构建。最终提交保留全仓失败结果，构建和测试状态分别报告。

5. [生产提交首轮全仓](evidence/paos-0.8.5/first-regression.json)共 771 项，747 通过、2 失败、22 跳过。除原有工程断言外，金额更正测试用仅含 amount 的参数等待弹窗，新增的草稿检查已在显示前拒绝。测试提交 `d916179dc8010333bac06e20eafaa35bd2a7946d` 只更新一份测试文件，改用真实 EntryReview 生成 48 元原始内容和 45 元修订内容，保留旧审批 ID 无法确认新金额、审批摘要不同及只响应首次决策的断言。增加仅有金额及未获本机核对身份的图片标记直接被拒用例。未修改 APK 或生产代码。
6. [中间复跑](evidence/paos-0.8.5/intermediate-regression.json)中助手 95 项通过。旧输出文件已存在，原有防覆盖机制拒绝运行 50 项与 32 项，导致额外两个测试失败。此次不计入对照。完整重跑另用全新输出路径，保留[第一轮逐题数据](evidence/paos-0.8.5/first-harness.json)。

## 设备与模型

- **Android 跨进程 BLOCKED**。本机 Windows 的 emulator 加速检查返回 6，未安装所需加速驱动。本次未发现可用的 macOS ARM64 或其他已授权加速测试环境。[上一版软件模拟器](PAOS_0_8_4_REGRESSION.md)出现系统服务崩溃及 ANR，未重复无效启动。设备侧来源授权与 Activity 返回、真实 Binder、Phase2、14 项端上任务、同签覆盖及数据保留、重启后恢复均待验。
- **REAL_MULTIMODAL 与 REAL_CLOUD_LLM 均为 BLOCKED**。未获新增授权，真实模型零调用。视觉字段准确率、错误写入率、实际 usage 和端到端耗时无样本。上一版文字验收未关闭。
- **物理手机和真人审批 PENDING**。未连接手机，未确认设备签名、版本和数据库。相机拍摄后交接、相册单图选择、取消和重复提醒等体验仍需在安全环境验收。Alarm 可靠性沿用原结论。

## 代码规模

同口径统计主源码 Kotlin，含注释及空行。agent-core 增加 191 行，phone-agent 增加 814 行，phone-gateway 增加 17 行，transport-binder 增加 64 行，protocol-core 不变。五模块由 51,931 行增至 53,017 行。主要成本在图片授权、单次发送、草稿核对和审批。Expense main 与共享契约由 1,086 行增至 1,141 行。另计模型适配增加 23 行、Camera 增加 14 行、Gallery 增加 17 行。没有新数据库、常驻服务或新模型依赖。

## 复现入口

先使用仓库已授权的签名配置，启用 `scripts/verify_signing.py --strict-upgrade` 检查，使用可写的全新输出路径。脚本评测设置 PAOS_EVAL_CODE_VERSION 为 v0.8.5，PAOS_CHALLENGE_MODE 和 PAOS_HOLDOUT_MODE 为 ENGINEERING_HARNESS。PAOS_EVAL_REPORT_PATH、PAOS_CHALLENGE_PATH 及 PAOS_HOLDOUT_PATH 分别指向新的 JSON、JSONL 和 JSONL 路径。不要启用真实模型或仅报告模式。

```sh
python -B -m unittest discover -s scripts -p 'test_*.py'
gradle assembleDebug :android:phone-agent:assembleDebugAndroidTest :android:apps:expense:assembleDebugAndroidTest :android:apps:camera:assembleDebugAndroidTest :android:apps:gallery:assembleDebugAndroidTest --continue
gradle --continue :android:memory-core:test --rerun :android:protocol-core:test --rerun :android:model-openai-compatible:test --rerun :network-core:test --rerun :android:agent-core:test --rerun :transport-https:test --rerun :desktop-gateway:test --rerun :desktop-cli:test --rerun :android:transport-binder:testDebugUnitTest --rerun :android:agent-sdk:testDebugUnitTest --rerun :android:app-locale:testDebugUnitTest --rerun :android:phone-gateway:testDebugUnitTest --rerun :android:apps:notes:testDebugUnitTest --rerun :android:apps:todo:testDebugUnitTest --rerun :android:apps:calendar:testDebugUnitTest --rerun :android:phone-agent:testDebugUnitTest --rerun :android:apps:camera:testDebugUnitTest --rerun :android:apps:expense:testDebugUnitTest --rerun :android:apps:gallery:testDebugUnitTest --rerun :android:apps:alarm:testDebugUnitTest --rerun
gradle -I android/transport-binder/ipc-host.gradle -I scripts/entry-recovery-host.gradle -I scripts/expense-host.gradle :android:transport-binder:testDebugUnitTest --rerun :android:phone-gateway:testDebugUnitTest --rerun :android:phone-agent:testDebugUnitTest --tests "*Receipt*HostTest" --tests "*Entry*HostTest" --rerun :android:apps:expense:testDebugUnitTest --tests "*EntryGateHostTest" --rerun --continue
gradle -I scripts/entry-recovery-host.gradle -I scripts/receipt-pipeline.gradle -I scripts/expense-host.gradle :android:phone-agent:testDebugUnitTest --tests "*ReceiptPipelineHostTest" :android:apps:expense:testDebugUnitTest --tests "*EntryGateHostTest" --continue
```

在独立的试点工作树中运行以下命令。使用与普通套件相同的签名校验，保留独立输出目录。

```sh
gradle -PpaosExpensePilot=true -I scripts/entry-recovery-host.gradle -I scripts/receipt-pipeline.gradle -I scripts/expense-host.gradle :android:phone-agent:testDebugUnitTest --tests "*ReceiptPipelineHostTest" --rerun :android:apps:expense:testDebugUnitTest --tests "*EntryGateHostTest" --rerun --continue :android:apps:expense:assembleDebug :android:apps:expense:assembleDebugAndroidTest
```
