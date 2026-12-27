# Phone Agent 0.6.1 回归与协作评测

生产快照 `ef5e8ff781b790fa1d7846dae1ebe28d7dfa8024`。本报告把 JVM、同进程 AIDL、Android 测试包编译和设备执行分别列出。未访问物理手机，不曾卸载应用、清理用户数据、改动宿主驱动或替换签名。

## 首次失败与复核

| 阶段 | 首次结果与处理 |
| --- | --- |
| v0.6.0 探针 | [候选选择](PHONE_AGENT_0_6_1_DEMAND.md) 3 条新增反例均复现。[阻塞与身份](PHONE_AGENT_0_6_1_BINDER.md) 7 项约束中有 5 项失败。细分基线与修复后样本分开保存 |
| 集成首次 | `Phase31SecurityClosureMtlsTest.selectedBinderToolRechecksLocalGrantsWithoutDiscoveringRemoteApps` 在 1038 行报 NoSuchElementException。普通接口委托意外继承了本地特化查询，丢失远程目录。把优化移到明确支持 LocalBinderToolSource 的实现。保留原断言 |
| 第二次 | Windows 文件锁阻止写入 phone-gateway 的 compile classes.jar。切到独立工作树构建，没有删除共享缓存或终止其他进程 |
| 第三次 | PowerShell 拆开 Kotlin 编译策略参数，任务解析失败。给整个 Gradle 参数加引号 |
| 独立工作树 | `cd19dfb` 五个核心测试任务 319 项通过，部分命中 Gradle 缓存。随后增加 3 项超时反例。独立构建从头执行，下面按新样本汇报 |
| 测试版本 | 静态检查发现四个 Android 测试仍断言 0.6.0 / 28，已改为 0.6.1 / 29。独立网关探针允许显式指定 20 轮，默认仍为 10。该修正已包含在最终构建中 |
| 第二轮调整 | `0dd9d91` 的 PhoneGatewayTest.boundedWaitAndCancellationNeverPublishDetachedProbe 失败。去掉单目标子任务导致网关主动退场取消传到等待方。保留独立 Job，用 UNDISPATCHED 启动单个子任务，继续使用相同探测预算、共享许可和原断言。此提交未纳入速度对照或交付 |

## 设备前置检查

[原始系统事件与负载](evidence/phone-agent-0.6.1/device-precheck.json)。i7-14700KF，28 个逻辑处理器，虚拟化已启用，模拟器检查返回代码 6，缺少可用加速驱动。独立 API 34 AVD 使用两个虚拟核、3072 MiB、只读、禁用快照和加速。无并行编译。此时未启动被测应用。System UI、Bluetooth 和 Launcher3 在 84 秒内连续 ANR，客体一分钟负载从 5.50 增至 16.01。前几次检查 boot_completed 仍为空，随后置 1 仍出现系统异常。已按停止条件结束该次预检，未反复引导或挑选成绩。

**BLOCKED** 包括三个版本同设备配对、20 轮系统进程冷启、真实服务绑定及恢复、三轮完整设备协作、安装后数据保留、覆盖升级、前后台切换、真实通知与闹钟投递、设备端 CPU、功耗与界面首帧。新建网关与进程冷启动是两种不同条件。0.6.0 旧数据 4/10 目标连接，18/22 协作，简单/复杂 p50 分别为 18.80 / 30.17 秒，属于历史环境，未进入主机速度比计算。

真实云模型所需 PAOS_BENCH 三项配置未齐，本机隔离环境未发现可运行的本地权重或已连通的真实视觉端点。本地、云端、图像理解和真实 Token 评测 **BLOCKED**。物理手机、Xiaomi 15 Pro 与 HyperOS **PENDING**。Alarm 仍为 0.1.2 候选，先前的冷启动漏响和后台回收问题仍在，重要叫醒继续保留系统闹钟。

## 协作

使用干净构建产物独立运行三次 `python -B scripts/alarm_benchmark_preflight.py`。[逐轮记录](evidence/phone-agent-0.6.1/host-collaboration.txt) 中每轮 28 个编号，无补跑拼接。每轮有 22 个基础脚本走到预期终态，16 和 17 只验证暂停交接，另有 4 个来源反例。预期终态包括正确拒绝、澄清与部分完成，不能当作 28 次成功创建。

- 执行真实 Agent 核心代码和闹钟工具，业务存储、调度、其他应用与模型为测试替身。覆盖笔记、日历、闹钟和待办协作、长期记忆、建议不写、数据不出云和登记失败时模型声称成功等场景。
- 相机和相册从来源到最终系统登记的真实整链路未测。模型调用数、请求大小和任务耗时见[三版主机实验](PHONE_AGENT_0_6_1_COMPARISON.md)。不把任务脚本执行时间与模型推理时间混用。
- 未知写入、原键复核和冲突由 [安全与回执专项](PHONE_AGENT_0_6_1_SECURITY.md) 的故障注入覆盖。明确失败的脚本断言通过，实际手机上的丢回执率和错误成功率没有可用分母。

## 七包构建与可执行测试

第一版构建 48965ca 禁用构建缓存，959 个任务全部执行。[首次构建](evidence/phone-agent-0.6.1/initial-build/release-build.txt)和[首次结果](evidence/phone-agent-0.6.1/initial-build/tests.json)独立归档。依据配对结果调整后，最终使用干净提交 ef5e8ff、JDK 17.0.21、Gradle 8.9、Phone Agent compileSdk / targetSdk 35、Build Tools 34.0.0 签名验证工具及已有隔离签名环境。保持原有各模块 compileSdk 与 targetSdk。离线、最多两个工作者，最后一次允许复用构建缓存，测试任务显式加 --rerun。

[最终构建](evidence/phone-agent-0.6.1/release-build.txt) · [测试与全部跳过项](evidence/phone-agent-0.6.1/tests.json) · [首次失败](evidence/phone-agent-0.6.1/attempts.txt) · [Lint 分类](evidence/phone-agent-0.6.1/lint.json) · [签名与摘要](evidence/phone-agent-0.6.1/apk-verification.json)

合计 618 项，597 通过、0 失败、0 错误、21 跳过。20 个真实云端评测缺少配置，另有 1 个涉及 POSIX 权限的用例在此 Windows 平台跳过。生成七个应用安装包及相应 Android 测试包，未执行 connectedAndroidTest。签名仅证明与前版同一签名来源，未实装升级。三个模块执行 lintDebug，0 错误，警告逐项留档。

| 任务 | 通过 | 跳过 | 失败或错误 |
| --- | ---: | ---: | ---: |
| android:protocol-core:test | 7 | 0 | 0 |
| android:memory-core:test | 10 | 0 | 0 |
| android:agent-core:test | 243 | 0 | 0 |
| android:model-openai-compatible:test | 24 | 20 | 0 |
| android:transport-binder:testDebugUnitTest | 12 | 0 | 0 |
| android:agent-sdk:testDebugUnitTest | 1 | 0 | 0 |
| android:app-locale:testDebugUnitTest | 1 | 0 | 0 |
| android:phone-gateway:testDebugUnitTest | 40 | 0 | 0 |
| android:phone-agent:testDebugUnitTest | 91 | 0 | 0 |
| android:apps:notes:testDebugUnitTest | 1 | 0 | 0 |
| android:apps:todo:testDebugUnitTest | 2 | 0 | 0 |
| android:apps:calendar:testDebugUnitTest | 9 | 0 | 0 |
| android:apps:camera:testDebugUnitTest | 48 | 0 | 0 |
| android:apps:gallery:testDebugUnitTest | 41 | 0 | 0 |
| android:apps:alarm:testDebugUnitTest | 37 | 0 | 0 |
| network-core:test | 7 | 1 | 0 |
| transport-https:test | 20 | 0 | 0 |
| desktop-gateway:test | 1 | 0 | 0 |
| desktop-cli:test | 2 | 0 | 0 |

## 补充测试

独立启用 alarm-host.gradle、motion-host.gradle 和 ipc-host.gradle。在构建产物旁的隔离目录执行，未向应用添加 Robolectric。两次开发阶段各 43 项的记录分别见[第一次](evidence/phone-agent-0.6.1/host-tests-initial.json)与[第二次](evidence/phone-agent-0.6.1/host-tests-second.json)。最终轮[逐例记录](evidence/phone-agent-0.6.1/host-tests-sealed.json)与[计数输出](evidence/phone-agent-0.6.1/host-sealed.txt)另列。每一轮独立计数。43 项中有 4 项并发测试在主套件也存在，不能全部相加。覆盖 Room 与系统替身、音频和贪睡异常、通知、交接、动效、签名与应用身份变更、租约和超时。Robolectric 无法证明扬声器、系统超时投递或跨进程稳定性。

Python 统计脚本单测 17 项通过，包含不完整组、失败样本、重复样本、UTF-16 输入和回读校验。重放压缩追踪得到的表格与首次输出逐字节一致。

## 合成扩展与资源

[构建期间样本](evidence/phone-agent-0.6.1/scale-build.tsv)和[停止编译后的样本](evidence/phone-agent-0.6.1/scale-idle.tsv)分开保存。下表来自后者。每格为 10 次独立测量的端到端 p50，单位 µs。每个端点提供四个工具。full 仅发现，没有派发业务请求。单目标和三目标分别执行 1 和 3 次业务读取。degraded 仅连接健康目标，其他端点可以失效。warm 复用刚建立的连接。不能据此外推 50 个真实手机应用。

| 端点数 | 单目标 | 热目标 | 三目标 | 全量 | 无关端点异常 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 6 | 1,033.5 | 358.5 | 2,401.5 | 3,327.5 | 1,055.5 |
| 20 | 627.5 | 297.0 | 1,327.0 | 4,799.5 | 691.0 |
| 50 | 565.5 | 237.5 | 1,056.0 | 5,508.0 | 724.5 |

[资源计数](evidence/phone-agent-0.6.1/scale-idle.txt)来自 50 个端点上每轮连接三个目标再释放的实验。每轮末尾活跃连接数为 0。下列堆占用由主机 JVM 在请求 GC 后读取，单组 50 轮不足以排除泄漏。四个同步工作者在 35 秒空闲后的计数、排队等待与阻塞隔离见[连接专项](PHONE_AGENT_0_6_1_BINDER.md)。持续运行时的手机进程内存、电量、厂商调度、视觉交接后台存活和用户主动退出后行为仍需设备测试。

```text
PAOS_IDLE cycles=1 opens=3 live=0 heapBytes=3948496
PAOS_IDLE cycles=25 opens=75 live=0 heapBytes=3965912
PAOS_IDLE cycles=50 opens=150 live=0 heapBytes=3966944
PAOS_SECURE_READ describe=0 manifests=1 calls=1
```
