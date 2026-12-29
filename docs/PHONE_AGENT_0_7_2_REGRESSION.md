# Phone Agent 0.7.2 回归与代码规模

## 可追溯性

对照 56931675b4b98ba528a2ae757bdd468435e01822。在独立工作树中开发，原工作树中的 39 个变更未提交。生产和提示词首次冻结在 34f52a4，保留集暴露问题后做了 98bb3e0 和 3c39af8 两次安全收紧。最终源码来自 3c39af88ad32d25c9b0a954a16d608dd7ed49491。构建树和 Android 主机测试树分别在干净提交运行。复用现有离线 Gradle 缓存，不声称字节级可重现或从空缓存全量下载。测试生成的界面图片只在隔离环境产生，不进入发布改动。

| 验证 | 实际结果 |
|---|---|
| 全仓 19 个有测试结果的模块 | 718 项，695 通过、22 跳过、1 失败 |
| 旧 86 项聚合断言 | 失败。预计全过，实际 80/86。未屏蔽断言，主回归 Gradle 退出非零。 |
| Android 主机专项 | 54 项，53 通过、1 跳过，无失败 |
| Python 脚本 | 30/30 通过 |
| 构建 | 独立 assembleDebug、assembleDebugAndroidTest 和三模块 lintDebug 成功。核验七个正式应用的 debug 包，另有 13 个 Android 测试包。 |
| Lint | 无错误。Phone Agent 84 条警告，phone-gateway 3 条，transport-binder 0 条。各模块警告数和 Windows 0.7.1 交付相同。 |
| Alarm 协作 JVM 预检 | 28/28，使用模拟存储、调度和对端。第 16、17 项仅覆盖交接边界。 |
| 真实 Android Binder、覆盖安装和跨进程性能 | BLOCKED，硬件加速检测返回 6，未安装模拟器虚拟化驱动。没有更改驱动、安全策略或反复运行不稳定的软件模拟器。 |
| 真实云模型 | BLOCKED，缺少指定授权配置。 |
| 物理设备、长时间息屏和真实扬声器 | PENDING，未连接操作实体手机。 |

[全模块和测试类](evidence/phone-agent-0.7.2/jvm-verified.json) · [主机专项](evidence/phone-agent-0.7.2/host-verified.json) · [Gradle 任务、Lint 和 IPC](evidence/phone-agent-0.7.2/build-checks.json) · [Alarm 预检](evidence/phone-agent-0.7.2/alarm-preflight.txt) · [撤权专项](PHONE_AGENT_0_7_2_REVOCATION.md)

JVM 总数包含聚合测试而非把每道智能题都计为一个独立 JUnit 测试。22 个跳过包含 21 个真实云评测入口以及 1 个要求 POSIX 文件权限的用例。主机专项仅统计注入的类别，排除与普通 JVM 重复的测试。AlarmDeliveryTest 中真实系统定时投递用例在主机跳过。主机模拟的 Binder 身份、排队撤权、死亡与恢复、共享动效、响铃资源失败和通知动作均不可替代系统进程和物理设备。Alarm 0.1.2 的冷启动漏响和厂商后台限制继续保留。

在最后一轮主机测试中，同时阻塞两个端点时其余 20 次调用均成功。50 轮连接释放后，IPC 工作者从 4 个降为 0 个，测试在 35 秒后检查。这段观测没有证明长期无泄漏。主机端的 Binder 替身和 Robolectric 不具备真实系统进程冷启动成本。工程调用量、主体运行耗时和缺失的真实 Token 统计另见[评测报告](PHONE_AGENT_0_7_2_EVALUATION.md)。

交付版 agent-core 330/330，通过项包括操作恢复 15 项、并行读取安全 16 项及 Phase070AgentIntelligenceTest 35 项。网关的 JVM 测试共 43 项。授权撤销与重授、审批完毕后实时检查、连接状态、未知回执、幂等恢复和多业务来源分别由原有和新增测试覆盖。未在 Android 实机上制造进程崩溃验证。

## 开发记录与失败处理

[调试及冻结轮次](evidence/phone-agent-0.7.2/development.json)记录从基线到交付的题目分数和失败项。base 与 init 得到相同的 54/86 和 22/50。p1 为早期诊断。int1 整合发现能力范围纠正优先级、内容核验失败提示和操作匹配测试问题。纠正后 int2 达到 68/86 和 34/50。加入日程继续测试时首次编译对 JSON 构造器使用了不支持的 putAll，改为逐字段写入并复测。int3 暴露混合查询答案丢失，int4 的访问失败反馈不够明确。int5 修正后再冻结。原评测的内容和断言未调整。int6 在开发树打包用于测试的类时遇到 Windows 文件占用。隔离的交付构建另行验证。开发轮次不用于挑选最佳值。

新增的乱序测试最初用含先后约束的原文要求乱序成功，这是错误预期。修复后保留无序并列请求的两个正例，另要求明确指示顺序的请求在缺少前置回执时必须拒绝。没有调整原有评测真值。文件名 jvm-first 对应首次冻结，jvm-intermediate、host-intermediate 及智能评测文件名含 final 或 regression 的中间结果对应 98bb3e0。以 jvm-verified、host-verified 和智能评测的 delivery 文件作为交付结果。

## 规模与兼容性

按相同五个模块 src/main/kotlin 下受 Git 跟踪的 Kotlin 文件计行，含空行和注释。总计 49,826 → 50,480，净增 654 行，约 1.31%。agent-core 从 20,076 增为 20,720，phone-gateway 从 2,090 增为 2,100。phone-agent 仍为 24,903，协议 1,873、Binder 884。净行数相同不表示文件未修改。新增成本集中于原目标和序号核对、读取代际、来源校验、澄清及保守的结果投影。复用操作账本、检查点和授权中心，未新增数据库、框架、服务或分类模型。[同口径计数](evidence/phone-agent-0.7.2/size.json)

七款 APK 均用已有 Windows 开发证书。构建前检查签名配置与历史清单，构建后检查每个 APK 的包名、版本、签名、生成的 BuildConfig 和 DEX 中的信任摘要。既有 Windows 0.6.1、0.7.1 清单同签。macOS 0.7.0 证书不同，跨签覆盖仍受阻。签名一致只证明同签前提满足，实际安装还要核对设备当前版本、签名链等条件。未更换密钥、卸载、清数据或放宽权限。[签名前置检查](evidence/phone-agent-0.7.2/signing-compatibility.json) · [七包逐项验证](evidence/phone-agent-0.7.2/apk-verification.json)
