# PAOS 0.8.3 工程回归与已知问题

[构建、签名、逐模块计数及失败清单](evidence/paos-0.8.3/verification.json) · [Android 运行器](evidence/paos-0.8.3/android.json) · [旧版基线](PAOS_0_8_2_REGRESSION.md)

## 从冻结代码构建

在独立工作树从 `2d91d284bb01dd7b0e7f78d4c138b026f1763ea4` 开发。正式分发的八个 debug APK 对应干净提交 `b498c524599d948cfb3bfadb72a8d1211fe2f6cb`。后续 `ba9e2ea` 仅补充 Android 仪器测试，未改 APK 源码。AAP 保持 0.1。未新增 APP、权限协议或第二套操作账本。相对 0.8.2，生产 Kotlin 在核心模块净增 447 行，Expense 含契约净增 69 行。编辑协调、摘要、日期和 UI 分文件实现。编译未遇到 executeRun 字节码上限。

在具备原签名的 PAOS 环境执行。证书指纹是公开校验值，不含签名私钥。

```bash
source scripts/env.sh
export PAOS_EXPECTED_CERT_SHA256=c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df
./scripts/build.sh --offline -Pkotlin.compiler.execution.strategy=in-process
./gradlew --offline :android:phone-agent:assembleDebugAndroidTest :android:apps:expense:assembleDebugAndroidTest
```

全仓测试按[上一版复验命令](PAOS_0_8_2_REGRESSION.md#复验方法)在独立输出目录收集。默认套件未设置试点参数。隔离试点另外构建 Expense，显式添加 `-PpaosExpensePilot=true`。试点与默认安装包同包名，不能在同一个 Android 用户中并存。

## 回归判定

|范围|结果|限制|
|---|---|---|
|JVM 20 模块|742 项，720 通过，21 跳过，1 失败，0 错误|Gradle 退出码 1，未全绿|
|Agent Core、Phone Agent、Expense|347/347、94/94、6/6|包含新金额、表单绑定、日期、来源、比较和文本检查|
|三组严格工程评测|68/86、34/50、11/32|失败 ID 与 0.8.2 逐项相同|
|旧工程断言|80/86|唯一失败为 Phase070IntelligenceEvaluationTest.engineeringHarness86TaskIntelligenceEvaluation。断言要求 0 个失败，实际 6 个|
|Python 与 Expense lint|31/31，0 错误、2 警告|保留旧版本资源警告|
|最终默认路由脚本|14/14 FAST，30 轮、20 条业务工具记录|四个读后创建任务各两轮。不可代替真实模型成绩|

原有 C25、C34、H09、H10、H13、H14 仍遗漏部分待办、闹钟或笔记。没有更改题目真值、删除失败题或放宽断言。21 项跳过未计入通过。

## Android 选择性回归

在项目专用 Ranchu 模拟器上运行，API 35、arm64-v8a、Asia/Shanghai。工具先校验专用序列号、AVD 名称和路径。没有连接或操作实体手机。未作全仓 connectedAndroidTest 或性能测量。

1. 旧套件预置 2 项通过。使用 Mac 原签名 0.8.2 和 Expense 0.1.2 建四条合成流水，保留 Expense 读授权，撤销 Notes 读权限及指定外传授权。
2. 八个新版 APK 同签覆盖。默认套件合计 17 项通过。今天两笔合计 19.84，账本版本 7，原有权限有效、撤权未复活。再撤销账本读取后检查拒绝。检查只读工具清单、离线隐私、跨进程 Binder、授权损坏隔离、Phase2 模拟 HTTP、多应用发现、Todo UI、备份规模。改账到 v8 及审批中改账到 v9 的来源失效测试通过。
3. 隔离试点 4 项通过，覆盖 Room 事务、Binder、Compose 卡片和冷启动原键核对。另有一项仅测试代码的断线注入通过。[故障与 UI 明细](PAOS_0_8_3_APPROVAL.md)
4. 四次真实云端运行器正常返回只表明采集完成。每题是否成功见[云端评测](PAOS_0_8_3_CLOUD.md)，部分运行使用较早提交。

## 首次异常与处置

|复现|处置与复验|
|---|---|
|开发中候选变量改名未同步，试点审计对空参数序列化失败|修正引用和 JSON 空值，再编译并检查实际反例输出|
|周比较的短语「有增长」被过滤|允许短句并验证方向，周差额、错数和版本反例通过|
|真实首轮 #7、8、11、12 失败|修改等价日期校验和来源交接说明。六题复验仍失败 #8。再补短日期约束，最终 #6、8 通过，#8 当轮未使用短日期|
|记账请求歧义、模型答非所问或多读|补字段提示并收窄汇总回复条件。实际首轮不良回答仍列在[逐题报告](PAOS_0_8_3_EXPENSE.md)，整组未复验|
|准备期 Todo Binder 依赖手工任务，首次缺前置记录|在隔离数据中建立所需任务后按原断言复测通过|
|首次合成账本注入触摸失败，后续旧版验证无有效夹具|唤醒专用模拟器，重做有效预置。未将失败预置计为通过|
|宿主休眠跨午夜后旧账本不再是「今天」|当天 19.84 断言及依赖该日期的重放、离线、变更和漂移检查失败。换独立 AVD 在同一天重建相对日期并重做覆盖流程，未回拨时钟或修改预期。跨日自动维护测试夹具仍待改善|

## 阻塞与边界

- Mac 同签覆盖在模拟器通过。Windows 历史 0.7.2 签名不同，跨签升级 **BLOCKED**。用户设备签名未知，不应卸载、清数据或强行覆盖。没有实机授权，未尝试手机安装。
- 真人表单与输入法验收、系统 Binder 真实超时、Alarm 冷启动可靠性和实机性能待验证。模拟器测试使用合成账本。
- 普通写入口保持关闭。未获准扩大预算，未在最终构建重跑整组真实评测。对缺失回执且没有可验证原记录的情况保留恢复屏障。
