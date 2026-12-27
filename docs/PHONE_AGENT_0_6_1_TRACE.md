# 0.6.1 任务追踪与瓶颈

## 观测范围

- 主机任务从 AutonomousTaskOrchestrator.execute 到返回，包含真实路由、AgentRuntime、网关、授权、账本与 AAP 编解码。模型、审批人、存储和应用端为合成夹具。初建网关会触发逻辑握手，不能当作 Android 冷进程。连接命中指网关复用路由，清单命中指全量响应比较命中。
- TaskTrace 是可选协程上下文。单调时钟记录阶段、起点偏移、持续纳秒、枚举结果、UTF-8 请求和响应字节。每次最多 1024 项并记丢弃计数，跨执行线程显式传递记录器。没有全局日志、用户文本、工具实参、原始报文、令牌、密钥或设备标识。默认关闭时不序列化诊断数据。
- TASK 包含 RUN 与其他工作，MODEL、APPROVAL、SOURCE、IPC、DECODE 等可以嵌套，不能累加得到端到端耗时。RPC 是完整传输调用；IPC_QUEUE 为等待配额及工作者，IPC 只围绕 Binder execute，二者只在 Binder 路径有样本。字节不含系统封装。正常返回拒绝报文也可能是 RPC 层 OK，须结合 OUTCOME、DISPATCH、EXTERNAL、异常与最终业务断言判断。0 时长标记用于次数和状态。
- CANDIDATES 与 EXPANSION 是本地索引，INVENTORY 包含安装查找。DESCRIBE、LIST 是初始握手。GENERATION 是实时代际查询。MANIFEST 包含清单往返及校验。AUTHORIZE 为实时工具查找。LEDGER 包括预登记、屏障和确认等已埋点操作。HISTORY 单列辅助历史。RECEIPT 记录写回执校验。REQUIREMENTS、GOAL 为目标提取与判定。PLAN 包括规划模型，MODEL 只统计模型边界。PRESENT 为会话发布最终消息的代码段，未量到屏幕绘制。脚本没有走真实会话展示，用户思考等待、真实来源回读、系统 Binder 和首帧相应位置无样本，不能以零填补。
- 0.6.0 诊断使用最小埋点补丁，不含优化。两个版本的阶段覆盖面不同，横向速度以[不开追踪的三版本实验](PHONE_AGENT_0_6_1_COMPARISON.md)为准。阶段分布用于定位开销，不能相减后宣称获得独立的 CPU 时间或设备收益。

## 最终阶段分布

[基线 TSV](evidence/phone-agent-0.6.1/stages-060.tsv) · [候选 TSV](evidence/phone-agent-0.6.1/stages-061.tsv) · [基线逐次记录](evidence/phone-agent-0.6.1/stages-060.txt.gz) · [候选逐次记录](evidence/phone-agent-0.6.1/stages-061.txt.gz)

两个版本分别运行 720 个正式样本。下表单位为微秒，每格依次为任务内该阶段合计的 p50 / p95 / 最大值，× 后为每任务平均调用次数。每组 40 例。横杠表示未观测到。完整列表含聊天、翻译、总结、待办、日历、闹钟、笔记和三应用组合的所有正式样本。追踪版本加入计时开销且执行顺序固定，不作为单次提速估值。

### 阶段排序与剩余成本

对 warm 样本按同层次较少重叠的局部计时排序，排除 TASK、RUN 和嵌套子阶段。GENERATION 为审批两侧的合计，MODEL 包含全部模型轮次，PLAN 不再加入，以免二次计入规划模型。旧版没有单独记录 CATALOG 和 REQUIREMENTS。清单比较包含传输及解析，6 工具返回约 2.4 KB，48 工具返回 18,029 B。没有计时的运行时工作还包括模型输入准备、消息处理、事件发布和协程切换。
- 单笔记写入的候选版主要可见阶段依次为 GENERATION 84.8 µs、MANIFEST 45.8 µs、EXECUTION 45.5 µs、REQUIREMENTS 30.9 µs。基线与候选清单核验分别为 57.4 和 45.8 µs。
- 48 工具笔记写入的候选版主要可见阶段依次为 MANIFEST 171.4 µs、GENERATION 107.9 µs、EXECUTION 65.8 µs、CATALOG 46.6 µs。基线与候选清单核验分别为 260.5 和 171.4 µs。
- 查询下次闹钟的候选版主要可见阶段依次为 MANIFEST 45.1 µs、EXECUTION 42.6 µs、REQUIREMENTS 30.1 µs、ROUTE 22.0 µs。基线与候选清单核验分别为 65.8 和 45.1 µs。
- 三应用顺序读取的候选版主要可见阶段依次为 REQUIREMENTS 177.8 µs、MANIFEST 136.3 µs、GOAL 126.9 µs、EXECUTION 122.2 µs。基线与候选清单核验分别为 178.4 和 136.3 µs。

### 首次准备笔记与写入

| 阶段 | 0.6.0 | 0.6.1 |
| --- | ---: | ---: |
| TASK | 1,240 / 2,383 / 3,077 × 1 | 1,157 / 2,602 / 3,072 × 1 |
| RUN | 744 / 1,683 / 1,742 × 1 | 717 / 1,518 / 1,566 × 1 |
| ROUTE | 21 / 51 / 73 × 1 | 25 / 55 / 119 × 1 |
| CANDIDATES | — | 14 / 56 / 80 × 1 |
| INVENTORY | — | 1 / 3 / 34 × 1 |
| CONNECTION_MISS | — | 0 / 0 / 0 × 1 |
| DESCRIBE | — | 61 / 182 / 374 × 1 |
| LIST | — | 76 / 185 / 201 × 1 |
| CATALOG | — | 19 / 60 / 96 × 1 |
| REQUIREMENTS | — | 34 / 64 / 123 × 1 |
| MODEL | 21 / 54 / 76 × 2 | 20 / 48 / 77 × 2 |
| APPROVAL | 3 / 5 / 7 × 1 | 8 / 20 / 29 × 1 |
| AUTHORIZE | 15 / 44 / 58 × 2 | 18 / 47 / 52 × 2 |
| GENERATION | 83 / 193 / 267 × 2 | 108 / 214 / 227 × 2 |
| MANIFEST | 58 / 116 / 174 × 1 | 52 / 94 / 99 × 1 |
| MANIFEST_HIT | — | 0 / 0 / 0 × 1 |
| DEFINITION_HASH | 30 / 109 / 148 × 3 | 29 / 70 / 280 × 3 |
| EXECUTION | 48 / 129 / 132 × 1 | 54 / 94 / 115 × 1 |
| HISTORY | — | 8 / 16 / 17 × 1 |
| LEDGER | 26 / 38 / 59 × 4 | 24 / 49 / 79 × 4 |
| RECEIPT | 5 / 11 / 38 × 1 | 5 / 7 / 12 × 1 |
| GOAL | 57 / 92 / 103 × 1 | 26 / 48 / 58 × 1 |
| DECODE | 34 / 71 / 112 × 6 | 29 / 62 / 82 × 5 |
| RPC_DESCRIBE | 48 / 119 / 175 × 3 | 59 / 149 / 302 × 3 |
| RPC_LIST | 54 / 107 / 190 × 2 | 62 / 122 / 133 × 2 |
| RPC_CALL | 35 / 84 / 109 × 1 | 36 / 67 / 75 × 1 |

### 复用笔记连接写入

| 阶段 | 0.6.0 | 0.6.1 |
| --- | ---: | ---: |
| TASK | 869 / 1,656 / 2,803 × 1 | 778 / 1,816 / 2,409 × 1 |
| RUN | 646 / 1,272 / 2,319 × 1 | 595 / 1,313 / 1,850 × 1 |
| ROUTE | 16 / 32 / 47 × 1 | 22 / 46 / 57 × 1 |
| CANDIDATES | — | 15 / 56 / 110 × 1 |
| INVENTORY | — | 1 / 3 / 4 × 1 |
| CONNECTION_HIT | — | 0 / 0 / 0 × 1 |
| CATALOG | — | 16 / 36 / 47 × 1 |
| REQUIREMENTS | — | 31 / 48 / 165 × 1 |
| MODEL | 18 / 39 / 72 × 2 | 17 / 50 / 70 × 2 |
| APPROVAL | 2 / 4 / 4 × 1 | 6 / 8 / 10 × 1 |
| AUTHORIZE | 13 / 45 / 87 × 2 | 13 / 40 / 53 × 2 |
| GENERATION | 75 / 183 / 250 × 2 | 85 / 203 / 306 × 2 |
| MANIFEST | 57 / 112 / 153 × 1 | 46 / 80 / 184 × 1 |
| MANIFEST_HIT | — | 0 / 0 / 0 × 1 |
| DEFINITION_HASH | 27 / 53 / 68 × 3 | 22 / 61 / 337 × 3 |
| EXECUTION | 40 / 87 / 124 × 1 | 46 / 112 / 186 × 1 |
| HISTORY | — | 9 / 18 / 30 × 1 |
| LEDGER | 20 / 30 / 38 × 4 | 20 / 31 / 50 × 4 |
| RECEIPT | 4 / 8 / 13 × 1 | 4 / 16 / 21 × 1 |
| GOAL | 50 / 87 / 116 × 1 | 22 / 34 / 60 × 1 |
| DECODE | 19 / 32 / 41 × 4 | 10 / 22 / 34 × 3 |
| RPC_DESCRIBE | 26 / 65 / 89 × 2 | 28 / 74 / 160 × 2 |
| RPC_LIST | 25 / 52 / 66 × 1 | 32 / 55 / 131 × 1 |
| RPC_CALL | 30 / 68 / 106 × 1 | 32 / 91 / 127 × 1 |

### 复用三应用连接

| 阶段 | 0.6.0 | 0.6.1 |
| --- | ---: | ---: |
| TASK | 2,405 / 6,674 / 17,492 × 1 | 2,427 / 4,180 / 5,754 × 1 |
| RUN | 1,191 / 3,705 / 16,013 × 3 | 1,240 / 2,565 / 3,676 × 3 |
| ROUTE | 32 / 57 / 77 × 1 | 35 / 59 / 65 × 1 |
| CANDIDATES | — | 28 / 64 / 106 × 2 |
| INVENTORY | — | 2 / 4 / 5 × 1 |
| CONNECTION_HIT | — | 0 / 0 / 0 × 3 |
| CATALOG | — | 116 / 265 / 384 × 5 |
| REQUIREMENTS | — | 178 / 265 / 289 × 4 |
| PLAN | — | 78 / 159 / 170 × 1 |
| MODEL | 63 / 158 / 284 × 8 | 61 / 154 / 185 × 8 |
| AUTHORIZE | 27 / 61 / 225 × 3 | 23 / 57 / 87 × 3 |
| MANIFEST | 178 / 409 / 683 × 3 | 136 / 286 / 444 × 3 |
| MANIFEST_HIT | — | 0 / 0 / 0 × 3 |
| DEFINITION_HASH | 48 / 139 / 187 × 6 | 46 / 122 / 208 × 6 |
| EXECUTION | 99 / 323 / 498 × 3 | 122 / 274 / 464 × 3 |
| HISTORY | — | 22 / 58 / 94 × 3 |
| GOAL | 126 / 299 / 456 × 1 | 127 / 213 / 317 × 1 |
| DECODE | 47 / 106 / 169 × 9 | 11 / 31 / 33 × 3 |
| RPC_DESCRIBE | 42 / 147 / 217 × 3 | — |
| RPC_LIST | 78 / 178 / 238 × 3 | 92 / 194 / 326 × 3 |
| RPC_CALL | 68 / 222 / 373 × 3 | 75 / 176 / 324 × 3 |

### 复用 48 工具连接写入

| 阶段 | 0.6.0 | 0.6.1 |
| --- | ---: | ---: |
| TASK | 1,380 / 3,532 / 4,017 × 1 | 1,305 / 2,546 / 3,082 × 1 |
| RUN | 1,085 / 2,751 / 3,128 × 1 | 1,011 / 1,937 / 2,273 × 1 |
| ROUTE | 20 / 40 / 63 × 1 | 28 / 55 / 92 × 1 |
| CANDIDATES | — | 20 / 57 / 76 × 1 |
| INVENTORY | — | 2 / 4 / 6 × 1 |
| CONNECTION_HIT | — | 0 / 0 / 0 × 1 |
| CATALOG | — | 47 / 90 / 126 × 1 |
| REQUIREMENTS | — | 34 / 54 / 103 × 1 |
| MODEL | 23 / 94 / 145 × 2 | 25 / 64 / 88 × 2 |
| APPROVAL | 3 / 4 / 6 × 1 | 8 / 13 / 164 × 1 |
| AUTHORIZE | 22 / 49 / 101 × 2 | 17 / 51 / 60 × 2 |
| GENERATION | 81 / 242 / 330 × 2 | 108 / 267 / 431 × 2 |
| MANIFEST | 260 / 638 / 922 × 1 | 171 / 324 / 448 × 1 |
| MANIFEST_HIT | — | 0 / 0 / 0 × 1 |
| DEFINITION_HASH | 25 / 102 / 347 × 3 | 24 / 92 / 139 × 3 |
| EXECUTION | 64 / 176 / 248 × 1 | 66 / 138 / 195 × 1 |
| HISTORY | — | 12 / 25 / 45 × 1 |
| LEDGER | 22 / 87 / 111 × 4 | 23 / 42 / 46 × 4 |
| RECEIPT | 5 / 14 / 16 × 1 | 5 / 8 / 15 × 1 |
| GOAL | 62 / 186 / 204 × 1 | 26 / 43 / 48 × 1 |
| DECODE | 62 / 98 / 177 × 4 | 12 / 32 / 80 × 3 |
| RPC_DESCRIBE | 28 / 86 / 121 × 2 | 34 / 91 / 167 × 2 |
| RPC_LIST | 110 / 297 / 382 × 1 | 124 / 241 / 306 × 1 |
| RPC_CALL | 43 / 110 / 171 × 1 | 40 / 92 / 123 × 1 |

## 复现

1. 分别使用两个新工作树，基线为 `9b17a9b`，候选为 `ef5e8ff`。保持 JDK 17、Gradle 8.9、签名配置和缓存环境一致。冷进程、手机网络、远端部署均不在本实验内。
2. 在干净基线先用交付目录的 `python -B scripts/task_comparison.py --deploy <基线目录>` 加入同一套 TaskComparisonTest。用 `git apply --unidiff-zero <交付目录>/scripts/trace-060.patch` 添加诊断埋点，并按相同相对路径拷贝交付树中的 TaskTrace.kt 和 TaskTraceTest.kt。原测量基线的 TaskTrace 枚举只缺后续新增的状态和阶段，记录行为相同。该补丁仅用于追踪对照，三版正式耗时使用未打补丁的基线。
3. 在每个工作树设置独立的 PAOS_TEST_ARGFILE，用 `gradle --offline -I <交付目录>/scripts/task-comparison.gradle :android:phone-gateway:testDebugUnitTest --tests com.paos.gateway.TaskTraceTest --rerun` 导出本机 classpath。该文件含本机路径，不交付。测量前停止编译。
4. 设置 PAOS_TRACE_ROUNDS 为 40，执行 `java -Xmx768m -Dfile.encoding=UTF-8 @<该版本参数文件> org.junit.runner.JUnitCore com.paos.gateway.TaskTraceTest` 并分别保存 stdout。每轮 9 个任务 × 2 种网关状态，另有 5 轮预热。使用 `python -B scripts/task_trace.py <日志> <输出前缀>` 写出逐样本压缩文件和聚合表。输入也可以是交付的 txt.gz 文件。每个场景按任务内同阶段累计耗时取中位数、最近秩 p95 与最大值。各行还记录实际调用次数、失败任务数及收发字节，失败组为空时没有该组行。
5. Android 专用隔离模拟器可在原 AlarmCollaborationBenchmarkTest 参数基础上加入 `-e paosTrace true`。只在模拟器前置检查通过、测试库为空并完成授权准备时运行。PAOS_DEVICE_TRACE 在场景结束后分块输出，包含场景编号、块次序、丢弃数和同格式的枚举记录。设备场景还包含夹具读写，应按 TASK 的时间边界和业务断言核对。此路径本次只编译。

## 样本与解释

[初始 0.6.0 埋点](evidence/phone-agent-0.6.1/trace060-first.tsv)和[开发中 0.6.1](evidence/phone-agent-0.6.1/trace061-first.tsv)各 360 个样本，用于定位，无负载对照承诺。[第一轮生产候选](evidence/phone-agent-0.6.1/initial-build/stages-061.tsv)与[同期基线](evidence/phone-agent-0.6.1/initial-build/stages-060.tsv)各 720 个样本，后续完整复测单独保存。每个 TSV 均有同名前缀的压缩原始记录。

首次诊断的宽表 tools/list 返回 18,029 B。热写入的清单复核 p50 为 349 µs，比完整业务调用 69 µs 高。常规热写入则以两次代际读取和清单校验为较大的可见阶段。对首个候选另取一次 JVM Flight Recorder 执行样本，72 次采样中有 11 次落在夹具的请求大小统计，6 次涉及正则。这组采样数很少且包含测量代码，所以只能提供优化线索。首轮追踪中，三应用热任务用户要求提取 6 次、目录阶段 5 次。后续将复用限制在相同的用户请求和相同的实时可用定义下，保留逐步实时授权。没有以删除审批或跳过来源检查换取时间。

**设备侧瓶颈仍未确认。** 这些微秒级样本无法解释历史软件模拟器上数秒至数十秒的绝对时间。已复现的阻塞和包管理调用、签名复核等见[连接报告](PHONE_AGENT_0_6_1_BINDER.md)。真实设备应在相同业务包、授权与输入下记录系统调度、队列、每个 Binder 请求、模型耗时和全部失败，再决定是否调整预算。
