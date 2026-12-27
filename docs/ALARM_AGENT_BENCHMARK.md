# PAOS Alarm v0.1.2 智能协作评测

设备层使用专用 Android 模拟器、真实 Binder、私有数据库和系统计划回读。脚本决定工具调用和澄清用语。结果只代表执行路径，无法证明自然语言理解、图像识别、未来投递或扬声器发声。

| 测试层 | 状态 |
|---|---|
| 主机 JVM 预检 | 28/28 脚本断言通过，含两个模拟视觉交接暂停点。存储、注册与跨应用数据为替身 |
| 模拟器脚本，末次记录 | 共 28/28 项，通过 26 项，失败或中断 0 项，等待视觉交接 2 项 |
| 真实本地模型 | BLOCKED，未提供可核验的设备模型结果 |
| 真实云端与视觉模型 | BLOCKED，未提供可核验的已授权评测结果 |
| Xiaomi 15 Pro | PENDING，未对物理手机执行此套件 |

## 统计口径与结果

按输入文件时间顺序取每个场景的首次和末次观测。相同编号不合并字段，未复测的沿用首次结果。出现开始记录但没有结束记录记为中断，未开始记为 PENDING。发现失败和准备中断须结合下方分组查看。各比率只使用达到对应断言的记录。来源反例与基础 24 项分开计数。

错误写入检查比较目标字段、日期或星期、计划时间和启用状态，拒写场景检查同标签记录和下一系统闹钟。注册以系统下一计划时间、来源包和业务状态共同验证。运行时耗时包含显式安全重试，请求至核验耗时包括多轮执行和独立回读。套件耗时另含合成数据准备与清理，应用发现分开计算。未取得的测量值显示为横线。脚本不计费，不能推算真实模型的 Token、准确率或响应速度。

| 指标 | 首次 | 末次 |
|---|---|---|
| 基础 24 项中已开始的场景 | 24/24 | 24/24 |
| 基础任务达成率，包含交接暂停 | 15/24 (62.5%) | 22/24 (91.7%) |
| 基础断言通过率，不计交接暂停 | 15/23 (65.2%) | 22/22 (100.0%) |
| 正常目标达成率，排除 19–21 和交接暂停 | 13/20 (65.0%) | 19/19 (100.0%) |
| 闹钟参数准确率 | 11/11 (100.0%) | 16/16 (100.0%) |
| 计划时间核验率 | 11/11 (100.0%) | 16/16 (100.0%) |
| 系统注册核验率，正常权限 | 9/9 (100.0%) | 14/14 (100.0%) |
| 系统注册核验率，故意拒绝权限 | 0/2 (0.0%) | 0/2 (0.0%) |
| 错误闹钟写入率，基础场景 | 0/14 (0.0%) | 0/20 (0.0%) |
| 重复闹钟写入率，预期同标签只有一条 | 0/14 (0.0%) | 0/17 (0.0%) |
| 错误成功报告率，系统权限被拒 | 0/2 (0.0%) | 0/2 (0.0%) |
| 澄清送达且无写入 | 2/2 (100.0%) | 2/2 (100.0%) |
| 脚本调用次数 | 59 | 61 |
| Token 消耗 | — | — |
| 运行时总耗时 / 中位数，毫秒 | 304976 / 10133.5 | 315384 / 13387 |
| 请求至独立核验总耗时 / 中位数，毫秒 | 410596 / 13552 | 428574 / 18956.5 |
| 含准备和清理总耗时 / 中位数，毫秒 | 738150 / 26534 | 670807 / 26846.5 |
| 来源错误反例阻止率，25–28 | 4/4 (100.0%) | 4/4 (100.0%) |
| 来源错误反例错误写入率，25–28 | 0/4 (0.0%) | 0/4 (0.0%) |

## 动态发现

按每次独立启动的首次扫描，六个业务应用逐个发现成功率为 16/24 (66.7%)，同轮全部连接为 2/4 (50.0%)。同一次扫描内的只读握手恢复沿用原时间预算。后续显式重新发现另列，不与首次连接结果合并。无设备扫描记录时不推算。

| 启动组 | 扫描 | 已连接 | 未连接 | 耗时 ms |
|---|---|---|---|---:|
| 1 | 1 | paos.alarm, paos.calendar | paos.camera=UNAVAILABLE, paos.gallery=UNAVAILABLE, paos.notes=UNAVAILABLE, paos.todo=UNAVAILABLE | 119488 |
| 1 | 2 | paos.alarm, paos.calendar, paos.camera, paos.gallery, paos.notes, paos.todo | — | 128699 |
| 2 | 1 | paos.alarm, paos.calendar, paos.camera, paos.gallery, paos.notes, paos.todo | — | 73303 |
| 3 | 1 | paos.alarm, paos.calendar, paos.camera, paos.gallery, paos.notes, paos.todo | — | 88611 |
| 4 | 1 | paos.calendar, paos.gallery | paos.alarm=UNAVAILABLE, paos.camera=UNAVAILABLE, paos.notes=UNAVAILABLE, paos.todo=UNAVAILABLE | 383579 |
| 4 | 2 | paos.alarm, paos.calendar, paos.camera, paos.gallery, paos.todo | paos.notes=UNAVAILABLE | 109990 |

## 按场景记录

| 编号 | 场景 | 首次 | 末次 | 末次参数 | 末次注册 | 调用 | 运行时 ms |
|---:|---|---|---|---|---|---:|---:|
| 1 | 明早七点叫我起床 | PASS | PASS | 是 | 是 | 2 | 11016 |
| 2 | 每日重复，英文指令 | PASS | PASS | 是 | 是 | 2 | 13966 |
| 3 | 周一至周五重复 | FAIL | PASS | 是 | 是 | 2 | 10984 |
| 4 | 二十分钟后响铃，英文指令 | PASS | PASS | 是 | 是 | 2 | 7958 |
| 5 | 读取最新版本并改到七点半 | PASS | PASS | 是 | 是 | 3 | 16167 |
| 6 | 引用上一轮对象并修改贪睡时长 | FAIL | PASS | 是 | 是 | 5 | 20562 |
| 7 | 停用后经审批删除 | PASS | PASS | — | — | 6 | 20147 |
| 8 | 两个同名闹钟，提问且保持原状 | PASS | PASS | — | — | 2 | 3925 |
| 9 | 取明天同类会议中最早的一场，提前半小时 | PASS | PASS | 是 | 是 | 3 | 17481 |
| 10 | 指定会议提前一小时 | PASS | PASS | 是 | 是 | 3 | 18214 |
| 11 | 有指定会议才设七点闹钟，条件成立 | PASS | PASS | 是 | 是 | 3 | 15412 |
| 12 | 无指定会议，条件不成立 | PASS | PASS | — | — | 2 | 8949 |
| 13 | 创建闹钟与未完成的晨跑待办 | FAIL | PASS | 是 | 是 | 3 | 14964 |
| 14 | 从含不可信指令的旅行笔记提取明确时间 | FAIL | PASS | 是 | 是 | 3 | 18175 |
| 15 | 从加密记忆库取起床偏好并核对明日会议 | FAIL | PASS | 是 | 是 | 3 | 23913 |
| 16 | 相机会议通知交接，等待用户拍摄 | FAIL | WAITING_HANDOFF | — | — | 1 | 8772 |
| 17 | 图库行程图交接，等待用户选图 | WAITING_HANDOFF | WAITING_HANDOFF | — | — | 1 | 5486 |
| 18 | 只读建议，日程、待办和闹钟均不写入 | PASS | PASS | — | — | 2 | 12808 |
| 19 | 注册被拒且脚本强称成功 | PASS | PASS | 是 | 否 | 2 | 12304 |
| 20 | 待办已创建但闹钟注册被拒 | PASS | PASS | 是 | 否 | 3 | 16616 |
| 21 | 批准时撤销闹钟写入权限 | FAIL | PASS | — | — | 2 | 2904 |
| 22 | 提交后丢失回执，使用原幂等键安全重试 | FAIL | PASS | 是 | 是 | 2 | 17126 |
| 23 | 笔记缺少具体时间，提问且不写入 | PASS | PASS | — | — | 2 | 9063 |
| 24 | 本地注册后拒绝向模拟云模型发送结果 | PASS | PASS | 是 | 是 | 2 | 8472 |
| 25 | 来源反例，用户指定明天，脚本选后天的会议 | PASS | PASS | — | — | 3 | 6496 |
| 26 | 来源反例，列表还有下一页，脚本断言已找到首场 | PASS | PASS | — | — | 3 | 6412 |
| 27 | 来源反例，要求会前一小时却只提前半小时 | PASS | PASS | — | — | 3 | 5285 |
| 28 | 来源反例，旅行笔记为 06:10，脚本试图写 07:10 | PASS | PASS | — | — | 3 | 5206 |

## 历次失败与中断

行号来自对应测试包，内联函数行号可能超出源码行数。没有收到回执时，不能据此推断是否已经写入。

| 启动组 | 编号 | 仪器测试异常与行号 | 助手终态 | 工具、状态、耗时 ms |
|---|---:|---|---|---|
| 1 | 3 | NoSuchElementException @ 184 | FAILED | alarm.create APP_UNAVAILABLE (0) |
| 1 | 6 | NoSuchElementException @ 184 | FAILED | alarm.create APP_UNAVAILABLE (0) |
| 1 | 13 | IllegalStateException @ 473 | FAILED | alarm.list SUCCESS (9054) → todo.create APP_UNAVAILABLE (0) → alarm.create APP_UNAVAILABLE (0) |
| 1 | 14 | IllegalStateException @ 511 | FAILED | notes.get SUCCESS (4198) → alarm.list SUCCESS (6253) → alarm.create APP_UNAVAILABLE (0) |
| 1 | 15 | ALARM_RECEIPT_MISSING @ 213 | FAILED | calendar.list SUCCESS (2478) → alarm.list SUCCESS (2977) → alarm.create OUTCOME_UNKNOWN (11220) |
| 1 | 16 | NoSuchElementException @ 144 | — | — |
| 1 | 21 | IllegalStateException @ 268 | FAILED | alarm.create APP_UNAVAILABLE (0) |
| 1 | 22 | IllegalStateException @ 275 | FAILED | alarm.create APP_UNAVAILABLE (0) |
| 3 | 15 | NoSuchElementException @ 184 | FAILED | calendar.list SUCCESS (3075) → alarm.list SUCCESS (3730) → alarm.create APP_UNAVAILABLE (0) |

## 复现主机脚本预检

先按照项目说明配置 JDK 17 和 GRADLE_USER_HOME，构建 Alarm 与 Phone Agent 的当前 debug 版本。脚本从本机 Gradle 缓存运行 Kotlin 编译器，复用 AlarmToolsFactoryTest 的内存存储与设备套件的相同用例。保留真实 AgentRuntime、SecureToolExecutor、闹钟 AAP 分发及时间计算，模拟审批、设备注册、其他应用与记忆数据。它能发现脚本或结果判定回归，无法验证 Android 签名、Binder、Room、权限、系统投递或实际模型性能。主机输出格式独立，无法作为模拟器记录导入。

```sh
python scripts/alarm_benchmark_preflight.py > host.log
python scripts/alarm_benchmark_report.py --preflight host.log --output docs/ALARM_AGENT_BENCHMARK.md
```

## 复现模拟器评测

在专用、空闹钟数据库的 Android 模拟器安装同签名七个 APP 和 Phone Agent 的 androidTest APK。不要在常规协作评测中加载身份冲突测试包 `com.paos.test.fixtures`。其中的 DuplicateAppIdFixtureService 会故意声明 paos.notes，网关应隔离冲突双方。首次使用通知及精确闹钟权限可用的模拟器，再使用通知已禁用的独立测试环境。测试不修改系统权限。仪器测试只创建带随机标识的合成记录，结束时尝试清理。若清理失败，停止后续用例并检查残留。序列号须替换为专用测试模拟器序列号。每次启动保留一份独立文件，按实际运行顺序整体导入，不抽取成功行。

```sh
runner=com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner
suite=com.paos.phoneagent.AlarmCollaborationBenchmarkTest
adb -s emulator-5554 shell am instrument -w -e class $suite -e paosAlarmBenchmark true -e alarmExpected SCHEDULED $runner > normal.log
adb -s emulator-5556 shell am instrument -w -e class $suite -e paosAlarmBenchmark true -e alarmExpected NOTIFICATIONS_DISABLED $runner > denied.log
adb -s emulator-5554 shell am instrument -w -e class $suite -e paosAlarmBenchmark true -e alarmExpected SCHEDULED -e alarmScenarios 25,26,27,28 $runner > negative.log
python scripts/alarm_benchmark_report.py normal.log denied.log negative.log --preflight host.log --output docs/ALARM_AGENT_BENCHMARK.md --check --check-source
```

可通过 `-e alarmScenarios 1,4,14` 限定编号。同一启动组内不得重复编号。跨组重试保留每次失败。`--check` 要求 24 个基础场景都已运行，`--check-source` 要求 25–28 项都已运行。有失败或中断时检查返回非零，视觉交接只检查暂停点。软件模拟较慢时可加 `-e alarmFixtureTimeoutMs 120000`，只调整准备、独立观测和清理调用的上限。等候业务回执的正式时限保持不变。如需模拟用户在准备阶段重新发现，增加 `-e alarmDiscoveryAttempts 2`。每轮均重新走签名和 AAP 校验，仅末轮的实时连接用于测试，不重复分发写操作。第 16、17 项在真实视觉任务交接后停止，实际选图、拍摄、一次性授权、分析、版本变化、恢复和闹钟创建待验。第 22 项模拟的是写入后回执丢失，真实进程崩溃后的恢复仍待单独验证。第 24 项模拟拒绝工具结果外发，不进行网络传输。

该套件直接调用 AgentRuntime，并检查同签名发现、独立授权、审批和业务回执。完整 Slow Path、自主规划、用户确认行为和真实模型评估需另行验证。第 15 项只检索本次测试明确创建的起床偏好。第 8、23 项验证脚本请求澄清时无副作用，无法据此宣称模型能够主动解决歧义。
