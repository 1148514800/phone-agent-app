# Phone Agent v0.6.2 安全边界与动态能力收口报告

**结论：建议作为 v0.6.x 基础架构系列的收口版本完成冻结，具备启动 v0.7.0 智能能力开发的工程基础；同时严格保留真实模型、Android 设备跨进程性能、真机可靠性、Alarm 0.1.2 候选状态及跨签名历史升级的未完成验收项。**

- **基线提交**：`d4a73321ace9754fc1472453cd6f1b47891c03d0`（Phone Agent v0.6.1 / 生产构建 `ef5e8ff781b790fa1d7846dae1ebe28d7dfa8024`）
- **生产构建提交**：`e278fd421c84e9221fd44854d0234e88942b565f`（Phone Agent **0.6.2 / versionCode 30**，AAP **v0.1**）
- **关联专项报告**：
  - [Binder 排队撤权与执行回执收口报告](PHONE_AGENT_0_6_2_BINDER.md)
  - [动态能力筛选与 Fast Path 纠错报告](PHONE_AGENT_0_6_2_DEMAND.md)
  - [全项目回归、性能非退化与七包核验报告](PHONE_AGENT_0_6_2_REGRESSION.md)
  - [七款 APP 签名与摘要核验清单](evidence/phone-agent-0.6.2/apk-verification.json)

---

## 一、九项核心验收问题明确回答

| # | 验收问题 | 明确结论与证据 |
| --- | --- | --- |
| 1 | **排队期间撤权是否能够阻止尚未派发的业务操作？** | **是（主机确定性同步屏障测试 11/11 通过）。** `BinderAapTransport.sendChecked()` 将 `PinnedBinderTransport` 的实时授权回调放入 `BoundedIpcExecutor` 的 `onSubmitted` 临界区（位于队列等待与 `PackageIdentityVerifier` 之后、远端 `handle.binder.execute()` 之前，在 `gate` + `stateLock` 下线性化完成，且绝不在远端 Binder 调用期间持锁）。同时核验调用者身份、实时策略否决、路线退役/连接代际、应用所有权、实时授权集以及单调递增的 `revocationEpoch`（关闭撤权后立即重授竞态）。已证实读/写排队期间撤权、策略否决、身份核验期间撤权及撤权与断连并发时，业务执行次数均为 `0`，数据零变更。详见 [Binder 专项报告](PHONE_AGENT_0_6_2_BINDER.md)。 |
| 2 | **是否正确区分了拒绝、取消和未知写入？** | **是。** 未跨越 `onSubmitted` 线性化点的撤权、策略拒绝、排队取消与排队超时均明确标记 `dispatched=false, outcomeUnknown=false`（取消与外层超时通过 `onConfirmedNotDispatched` 回调在 `gate` 释放后由 `!submitted.get()` 严格证明未派发），账本记录 `DEFINITELY_FAILED` 并清理 `PendingWriteJournal`，绝不误标 `OUTCOME_UNKNOWN`。反之，已跨越 `onSubmitted` 的派发后超时或异常保留原幂等键与恢复屏障（`TIMEOUT_OUTCOME_UNKNOWN` / `OUTCOME_UNKNOWN`）；已派发且收到合法回执的写入即使中途撤权也保留提交事实；已派发但中途撤权的读取则扣留结果。详见 [Binder 专项报告](PHONE_AGENT_0_6_2_BINDER.md)。 |
| 3 | **个人业务查询是否仍会被错误判定为普通文本任务？** | **否（回归 20/20 通过）。** 修正 `CapabilityDemand.select()` 与 `TaskRouter.termMatches()` 后，“总结一下我的借阅记录”、“分析一下我最近的快递情况”、“解释一下我今天为什么有这么多待办”、“Summarize my recent orders.”、“What have I borrowed recently?” 均不再被“总结/解释”关键词误短接为空集合，而是优先通过轻量能力索引命中或安全扩大发现；同时“翻译这段话”、“总结：...”等自包含纯文本任务与普通聊天继续保持 **0 业务连接、0 额外模型调用**。详见 [动态能力报告](PHONE_AGENT_0_6_2_DEMAND.md)。 |
| 4 | **Fast Path 是否具备有限、安全的候选纠错能力？** | **是。** `AgentRuntime` 增加了最多执行 **1 次** 的有界运行时能力扩展（`CapabilityDemand.expandAtRuntime()` + `tryExpandFastPathCapabilities()`），仅在窄化候选后发生未注册工具调用或明确缺失能力回复时触发，且严格满足：不信任模型伪造的工具/APP 名、不调用 `afterLocalDiscovery` 扩大权限、任何写操作/部分提交/未知写入发生后绝对禁止扩展、严格受原任务截止时间与模型轮次预算约束、无新增已授权工具时不追加模型轮次。详见 [动态能力报告](PHONE_AGENT_0_6_2_DEMAND.md)。 |
| 5 | **新 APP 是否仍需要修改大量 Agent Core 代码？** | **不需要。** 使用合成 AAP 端点 `sample.shipping`（快递）与 `sample.library`（借阅）完成全部 12 项未知 APP 场景验证（查询、总结、跨 APP 协作、初始遗漏、缺少同义词、更新/卸载、无权限、不可用、虚构工具、恶意描述企图提权），全程**未向 `AgentRuntime` 增加任何应用专属业务分支**。需要验证特殊外部业务效果时继续依赖可信业务证据（`BusinessOutcomes`），不凭通用字段猜测成功。 |
| 6 | **是否发生安全性或业务正确性退化？** | **在可执行自动化覆盖范围内未发现退化。** 全仓 19 模块单元测试 `605` 通过 / `20` 跳过 / `0` 失败；补充 Android 主机测试 `52` 项非重叠用例通过 / `1` 跳过 / `0` 失败；Python 脚本单测 `17/17` 通过；28 项智能协作预检独立跑满 `3 轮 × 28/28`；三核心模块 `lintDebug` `0` 错误。真实模型与真机正确性尚未测得，保留为 `BLOCKED` / `PENDING`。 |
| 7 | **是否引入不必要的模型调用、连接或架构复杂度？** | **否。** 性能非退化对照证实：普通聊天/翻译/摘要保持 `opened=0, calls=0, models=1`；明确单 APP 冷/热任务保持 `opened=1/0, calls=1, models=2`；三应用 Slow Path 保持 `opened=3/0, calls=3, models=8`；`PAOS_PM` 查询次数仍为 `20` 次、零新增；五个核心模块生产 Kotlin 代码量为 **48,630 行**（较 v0.6.1 的 48,223 行仅增 **+407 行 / +0.84%**），未引入新协议、插件框架、向量库、常驻服务或扩大线程池。 |
| 8 | **是否具备冻结 v0.6.x 基础架构的条件？** | **具备工程冻结条件。** v0.6.x 系列原定解决的跨进程排队撤权竞态、未派发/已派发/取消/超时语义边界、操作账本与原键恢复、动态能力按需发现与 Fast Path 安全纠错已全部收口并通过全量主机回归。已知边界（如两个异常 APP 同时占满 4 许可 IPC 池）已明确记录，暂不继续扩张架构复杂度。 |
| 9 | **是否具备启动 v0.7.0 智能能力开发的工程条件？** | **具备。** 建议结束 v0.6.x 计划开发，以本版安全与动态能力基线启动 v0.7.0 智能能力开发；但进入 v0.7.0 验收或对外宣称端到端质量前，必须补齐下述尚未完成的真实设备与真实模型验收项。 |

---

## 二、代码改动与规模摘要

五个核心模块生产 Kotlin 代码行数（`src/main/**/*.kt`）：

| 模块 | 文件数 | v0.6.1 基线 | v0.6.2 当前 | 净变化 | 主要用途 |
| --- | ---: | ---: | ---: | ---: | --- |
| `android/protocol-core` | 10 | 1,873 | 1,873 | `0` | 保持 AAP v0.1 冻结 |
| `android/transport-binder` | 5 | 817 | 884 | `+67` | `DispatchAuthorizationResult`、`PinnedBinderTransport` 派发边界授权与未派发证明 |
| `android/phone-gateway` | 11 | 1,929 | 2,075 | `+146` | `revocationEpoch`、`BoundRoute.retired`、派发边界实时鉴权与读结果撤权扣留 |
| `android/agent-core` | 36 | 18,701 | 18,895 | `+194` | `CapabilityDemand` 个人业务区分与有界扩展、`AgentRuntime` Fast Path 单次纠错、`SecureToolExecutor`/`ToolReceipts` 未派发取消/超时语义 |
| `android/phone-agent` | 58 | 24,903 | 24,903 | `0` | 仅更新版本 `0.6.2 / 30` 与 Android E2E 版本断言 |
| **五核心模块合计** | **120** | **48,223** | **48,630** | **`+407 (+0.84%)`** | 无新增模块、无新架构层、无常驻服务 |

六款业务 APP（`Notes 0.1.4`、`Todo 0.1.3`、`Calendar 0.1.4`、`AI Camera 0.8.1`、`AI Gallery 0.5.1`、`Alarm 0.1.2`）生产代码 **零改动**，功能完全冻结。

---

## 三、交付物与签名兼容性摘要

从干净生产提交 `e278fd421c84e9221fd44854d0234e88942b565f` 构建全部七款官方 debug APK、`untrusted-caller` 测试包及 `desktop-cli`：

- **Phone Agent APK**：`android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk`（交付名 `PAOS-Phone-Agent-0.6.2.apk`，`com.paos.phoneagent`，`0.6.2 / versionCode=30`，`62,255,941 B`，SHA-256 `4bd159f6996dda3e9ac2b07ea1736aac88504c8a82017f07fd09b8a0c2162963`）。
- **统一签名验证**：七款官方 APK 全部通过 `apksigner`（Build Tools `35.0.0`）`v2` 签名验证，且 APK 签名证书与各自 `BuildConfig.PAOS_CERT_SHA256` 完全一致，均为当前 macOS 隔离开发环境的既有 PAOS 开发证书 `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df`；负向安全包 `untrusted-caller`（`0.1.0 / 1`）使用独立不可信证书 `4986adae199befe3...`。
- **升级边界说明**：在本机同签（`c1bbd5ad...`）套件内具备原地覆盖升级条件（包名一致、`versionCode 29 -> 30`、签名一致）；但**异机/异签**场景（如与 v0.6.1 Windows 构建机局部密钥 `724c231d...` 或更早历史 v0.5.2 异签包之间）仍不可原地覆盖升级，严禁卸载清数据绕过。

---

## 四、尚未完成的验收与已知限制（诚实保留）

本报告严格区分主机/合成验证与真实设备/真实模型验证，不将 JVM、Robolectric、进程内合成 AIDL 或脚本模型冒充真实验收：

1. **Android 真实设备与跨进程 Binder（BLOCKED）**：未在软件模拟器上反复执行易触发系统 ANR 的不稳定测试，也未触碰物理手机。真实跨进程 Binder 延迟、系统冷启、多版本同设备配对、真实原地覆盖升级数据保留、前后台切换与功耗仍为 **BLOCKED**。
2. **真实云端/本地/多模态模型评测（BLOCKED）**：缺少 `PAOS_BENCH_*` 云端凭据（20 项真实云模型测试跳过）及真机端侧/视觉联测条件，真实模型智能质量与 Token 消耗仍为 **BLOCKED**。
3. **物理手机（Xiaomi 15 Pro / HyperOS）真机验收（PENDING）**：遵循“未经授权不得操作物理手机”约束，全程未访问已连接设备。
4. **Alarm 0.1.2 可靠性边界（OPEN）**：仍保持候选状态，此前的冷启动漏响、后台回收及物理设备可靠性问题（见 [ALARM_0_1_2_REPORT.md](ALARM_0_1_2_REPORT.md)）继续开放，重要叫醒请保留系统闹钟。
5. **双异常包占满 IPC 池边界（KNOWN LIMITATION）**：`BoundedIpcExecutor` 维持 4 许可、单包上限 2 许可。单异常包阻塞时其他健康应用保持 `20/20` 隔离；若两个不同异常包同时持续占满各自 2 许可，仍可能耗尽 4 许可池。按本阶段控制复杂度原则，继续保留该说明而不扩大线程池。
6. **历史异签升级（BLOCKED）**：跨密钥库（含 v0.5.2 历史异签及跨构建机本地开发密钥）不可原地升级，维持 fail-closed。
