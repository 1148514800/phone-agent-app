# 0.7.1 构建、兼容性与回归

生产提交 aeb65d03e6aea389ed00b470ddb275f13efe6740。Windows，隔离 JDK 17.0.21、Gradle 8.9、Android Build Tools 34.0.0。Git 工作树在构建前、打包前后均无未提交修改。沿用项目本地签名配置和 Gradle 缓存，未使用原工作区的 39 项未提交变动。主机截图测试在另一工作树运行，生成物未并入源代码。

## 交付验证

| 项目 | 实测结果 |
| --- | --- |
| 七个正式应用 debug 变体 | 7/7 构建并逐包验签 |
| Android 测试包 | 13 个已构建，未在设备上安装执行 |
| 19 个 JVM 与 Android UnitTest 模块 | 共 677 项，654 通过，22 跳过，1 失败 |
| Android 主机专项 | 独立统计 54 项，53 通过，1 跳过 |
| Python 脚本测试 | 26/26 |
| 闹钟 JVM 协作预检 | 28/28，含 2 个只到交接边界的样本 |
| Phone Agent、Phone Gateway、Transport Binder 的 lintDebug | 0 错误，分别 84、3、0 个警告 |
| REAL_CLOUD_LLM | BLOCKED。授权配置缺失 |
| 真实 Android 跨进程 | BLOCKED。模拟器加速探针返回 6，缺少驱动 |
| Xiaomi 15 Pro 与其他物理设备 | PENDING |

[全部 Gradle 任务、退出结果、Lint 与 IPC 数据](evidence/phone-agent-0.7.1/build-checks.json) · [各模块及测试类明细](evidence/phone-agent-0.7.1/jvm-verified.json) · [Robolectric 专项](evidence/phone-agent-0.7.1/host-verified.json) · [闹钟预检原始结果](evidence/phone-agent-0.7.1/alarm-preflight.txt)

全仓命令使用 --continue，所以评测汇总断言失败后仍执行其他模块与打包。命令退出码 1。单独执行 assembleDebug、assembleDebugAndroidTest 和三项 lintDebug 返回 0，复核七个输出 APK 与交付文件的 SHA-256 完全一致。Lint 警告包括资源、复数文案、偏好存储与导出组件提示，本次未进行无关修整。脚本验证使用 python -B -m unittest discover -s scripts -p "test_*.py"。签名检查采用 scripts/verify_signing.py 的 windows061 与 mac070 两个历史清单参数。完整生产代码差异可用 git diff a070a54 aeb65d0 -- android 检查。

## 测试边界与失败记录

- agent-core 295 项通过。包含条件的真实表行数、撤权和重规划，12 项并行专项、FastCommitEscalationTest、Fast/Slow、动态能力、视觉与记忆、操作账本和检查点。phone-gateway 41、transport-binder 12、phone-agent 91 项通过。主机版权限与连接检查不能代替系统 Binder 身份实测。
- 原 86 项聚合测试 engineeringHarness86TaskIntelligenceEvaluation 失败。保留旧脚本及断言，交付版通过 76 题。未通过 C16、C18、C20、C25、C34、C52、H09、H10、H13、H14。[同标准分析](PHONE_AGENT_0_7_1_EVALUATION.md)列明失败原因和严格核对结果。21 个云端测试和 Windows 不适用的 POSIX 权限测试跳过。新 50 题的生成执行成功只代表记录完整。
- 主机专项按测试类去重，不重复计算同轮普通测试。包括 22 项 Binder 身份与排队撤权，3 项动效，28 项 Alarm 与 Calendar 主机覆盖。AlarmDeliveryTest 需要设备投递，已跳过。SDK 模型与 Room、主机模拟调度均不能证明系统实际响铃。
- 首次主机测试日志出现测试 HTTP 服务器关闭时仍提交任务的线程池异常，JUnit 未报错。已修复测试夹具关闭竞态，交付轮未再观察到。扩大禁止写入语句时，曾将“只读视觉结果”误判为只读请求，导致混合视觉来源专项没有走到原门禁。缩小识别范围后恢复原断言。
- 协作脚本首次启动缺少 kotlin-reflect 2.1.21。在隔离的测试缓存加入 Maven Central 同版本编译器依赖并检查公布的摘要，没有修改应用依赖。另一次工作树预检缺少 memory-core 编译目录，未进入场景。首次可执行预检在 3f8324d 的第 12 题停止。直接执行曾把已查证的空日程一并标成失败。修正后从交付构建目录运行原脚本 28 项通过。16、17 只验证相机和相册进入交接，未完成视觉真模型任务。
- 主机 IPC 探针 40 次，队列 p50/p95 为 28/102 微秒，包核验 55/94 微秒，调用 123/284 微秒。未启动不稳定的纯软件模拟器。设备进程重启、实际覆盖安装、真机能耗与后台音频不属于主机结果。未操作物理手机，未改安全策略，未安装驱动。

## 签名与升级

[证书对照](evidence/phone-agent-0.7.1/signing-compatibility.json) · [包名、版本、大小和哈希](evidence/phone-agent-0.7.1/apk-verification.json)

七个 APK 均通过 apksigner verify，签名方案 v2。aapt 核对应用 ID、版本名和 versionCode，每个 BuildConfig 的信任证书与实际唯一签名一致，DEX 中也存在对应证书值。签名 SHA-256 为 724c231dd0eac8f52aa33efa84fad92e86135ebef8ab8489c3b7aefc4520cd91。与 Windows 0.6.1 清单一致。历史 macOS 0.7.0 清单为 c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df。不能据此为该安装链覆盖升级或混装后授权提供保证。未使用替代密钥、降低签名门禁、卸载应用或清除数据。

## 代码规模与成本

统计两个 Git 提交中的 src/main/kotlin 文件行数，含注释与空行，排除测试和生成代码。[分模块结果](evidence/phone-agent-0.7.1/size.json)

| 模块 | 0.7.0 | 交付版 | 变化 |
| --- | ---: | ---: | ---: |
| agent-core | 19,537 | 20,076 | +539 |
| phone-gateway | 2,085 | 2,090 | +5 |
| protocol-core | 1,873 | 1,873 | 0 |
| transport-binder | 884 | 884 | 0 |
| phone-agent | 24,903 | 24,903 | 0 |
| 合计 | 49,282 | 49,826 | +544，约 1.10% |

删掉凭模型文字跳过的流程、收紧通用条件豁免，统一串行和并行的参数处理。增长主要来自条件约束、读取存活检查、中断审计和候选摘要。新规则集中在 ConditionEvidence 和已有证据模块，沿用原有执行器。没有新后台服务、分类模型、框架或 AAP 升级。显式语法和保守的摘录核对有维护成本，建议将后续改进优先放在原任务约束的结构化表示与证据缺口反馈。

## 记录文件对应关系

文件名含 first 或 engineering 的 0.7.1 记录、challenge-071.jsonl 和无后缀 comparison 来自首次冻结 5eb0a3d。regression 对应 6dd3a72。apk 后缀对应 3f8324d 的闹钟预检构建。**最终交付使用 verified 后缀的测试记录及 apk-verification.json**，提交为 aeb65d0。所有重复运行分开存档，未拼接最佳结果。
