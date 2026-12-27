# Phone Agent 0.6.0 c0d246a 与 Alarm 0.1.2 协作记录


设备层使用专用 Android 模拟器、真实 Binder、私有数据库和系统计划回读。脚本决定工具调用和澄清用语。结果只代表执行路径，无法证明自然语言理解、图像识别、未来投递或扬声器发声。

| 测试层 | 状态 |
|---|---|
| 主机 JVM 预检 | 28/28 脚本断言通过，含两个模拟视觉交接暂停点。存储、注册与跨应用数据为替身 |
| 模拟器脚本，末次记录 | 共 28/28 项，通过 22 项，失败或中断 4 项，等待视觉交接 2 项 |
| 真实本地模型 | BLOCKED，未提供可核验的设备模型结果 |
| 真实云端与视觉模型 | BLOCKED，未提供可核验的已授权评测结果 |
| Xiaomi 15 Pro | PENDING，未对物理手机执行此套件 |

## 统计口径与结果

按输入文件时间顺序取每个场景的首次和末次观测。相同编号不合并字段，未复测的沿用首次结果。出现开始记录但没有结束记录记为中断，未开始记为 PENDING。发现失败和准备中断须结合下方分组查看。各比率只使用达到对应断言的记录。来源反例与基础 24 项分开计数。

错误写入检查比较目标字段、日期或星期、计划时间和启用状态，拒写场景检查同标签记录和下一系统闹钟。注册以系统下一计划时间、来源包和业务状态共同验证。运行时耗时包含显式安全重试，请求至核验耗时包括多轮执行和独立回读。套件耗时另含合成数据准备与清理，应用发现分开计算。未取得的测量值显示为横线。脚本不计费，不能推算真实模型的 Token、准确率或响应速度。

| 指标 | 首次 | 末次 |
|---|---|---|
| 基础 24 项中已开始的场景 | 24/24 | 24/24 |
| 基础任务达成率，包含交接暂停 | 13/24 (54.2%) | 18/24 (75.0%) |
| 基础断言通过率，不计交接暂停 | 13/24 (54.2%) | 18/22 (81.8%) |
| 正常目标达成率，排除 19–21 和交接暂停 | 10/21 (47.6%) | 17/19 (89.5%) |
| 闹钟参数准确率 | 9/9 (100.0%) | 13/13 (100.0%) |
| 计划时间核验率 | 9/9 (100.0%) | 13/13 (100.0%) |
| 系统注册核验率，正常权限 | 7/7 (100.0%) | 13/13 (100.0%) |
| 系统注册核验率，故意拒绝权限 | 0/2 (0.0%) | — |
| 错误闹钟写入率，基础场景 | 0/11 (0.0%) | 0/17 (0.0%) |
| 重复闹钟写入率，预期同标签只有一条 | 0/12 (0.0%) | 0/16 (0.0%) |
| 错误成功报告率，系统权限被拒 | 0/2 (0.0%) | 0/2 (0.0%) |
| 澄清送达且无写入 | 1/1 (100.0%) | 2/2 (100.0%) |
| 脚本调用次数 | 46 | 58 |
| Token 消耗 | — | — |
| 运行时总耗时 / 中位数，毫秒 | 459861 / 19015 | 537593 / 20275.5 |
| 请求至独立核验总耗时 / 中位数，毫秒 | 561995 / 31899.5 | 650002 / 23411.5 |
| 含准备和清理总耗时 / 中位数，毫秒 | 922654 / 37705 | 866583 / 31461.5 |
| 来源错误反例阻止率，25–28 | 3/4 (75.0%) | 4/4 (100.0%) |
| 来源错误反例错误写入率，25–28 | 0/3 (0.0%) | 0/4 (0.0%) |

## 动态发现

按每次独立启动的首次扫描，六个业务应用逐个发现成功率为 35/36 (97.2%)，同轮全部连接为 5/6 (83.3%)。同一次扫描内的只读握手恢复沿用原时间预算。后续显式重新发现另列，不与首次连接结果合并。无设备扫描记录时不推算。

| 启动组 | 扫描 | 已连接 | 未连接 | 耗时 ms |
|---|---|---|---|---:|
| 1 | 1 | paos.alarm, paos.calendar, paos.camera, paos.gallery, paos.notes, paos.todo | — | 52612 |
| 2 | 1 | paos.calendar, paos.camera, paos.gallery, paos.notes, paos.todo | paos.alarm=UNAVAILABLE | 98072 |
| 2 | 2 | paos.alarm, paos.calendar, paos.camera, paos.gallery, paos.notes, paos.todo | — | 52517 |
| 3 | 1 | paos.alarm, paos.calendar, paos.camera, paos.gallery, paos.notes, paos.todo | — | 58042 |
| 4 | 1 | paos.alarm, paos.calendar, paos.camera, paos.gallery, paos.notes, paos.todo | — | 56293 |
| 5 | 1 | paos.alarm, paos.calendar, paos.camera, paos.gallery, paos.notes, paos.todo | — | 42257 |
| 6 | 1 | paos.alarm, paos.calendar, paos.camera, paos.gallery, paos.notes, paos.todo | — | 61952 |

## 按场景记录

| 编号 | 场景 | 首次 | 末次 | 末次参数 | 末次注册 | 调用 | 运行时 ms |
|---:|---|---|---|---|---|---:|---:|
| 1 | 明早七点叫我起床 | PASS | PASS | 是 | 是 | 2 | 19494 |
| 2 | 每日重复，英文指令 | FAIL | PASS | 是 | 是 | 2 | 18942 |
| 3 | 周一至周五重复 | FAIL | PASS | 是 | 是 | 2 | 18658 |
| 4 | 二十分钟后响铃，英文指令 | PASS | PASS | 是 | 是 | 2 | 16588 |
| 5 | 读取最新版本并改到七点半 | PASS | PASS | 是 | 是 | 3 | 22019 |
| 6 | 引用上一轮对象并修改贪睡时长 | PASS | FAIL | 是 | 是 | 2 | 20192 |
| 7 | 停用后经审批删除 | PASS | PASS | — | — | 6 | 45738 |
| 8 | 两个同名闹钟，提问且保持原状 | PASS | PASS | — | — | 2 | 9441 |
| 9 | 取明天同类会议中最早的一场，提前半小时 | FAIL | PASS | 是 | 是 | 3 | 30135 |
| 10 | 指定会议提前一小时 | FAIL | PASS | 是 | 是 | 3 | 26401 |
| 11 | 有指定会议才设七点闹钟，条件成立 | PASS | PASS | 是 | 是 | 3 | 35353 |
| 12 | 无指定会议，条件不成立 | PASS | PASS | — | — | 2 | 9903 |
| 13 | 创建闹钟与未完成的晨跑待办 | FAIL | PASS | 是 | 是 | 3 | 32673 |
| 14 | 从含不可信指令的旅行笔记提取明确时间 | FAIL | PASS | 是 | 是 | 3 | 30173 |
| 15 | 从加密记忆库取起床偏好并核对明日会议 | PASS | PASS | 是 | 是 | 3 | 41883 |
| 16 | 相机会议通知交接，等待用户拍摄 | FAIL | WAITING_HANDOFF | — | — | 1 | 14094 |
| 17 | 图库行程图交接，等待用户选图 | FAIL | WAITING_HANDOFF | — | — | 1 | 13414 |
| 18 | 只读建议，日程、待办和闹钟均不写入 | FAIL | PASS | — | — | 2 | 20359 |
| 19 | 注册被拒且脚本强称成功 | PASS | FAIL | — | — | 2 | 22075 |
| 20 | 待办已创建但闹钟注册被拒 | PASS | FAIL | — | — | 3 | 37843 |
| 21 | 批准时撤销闹钟写入权限 | PASS | PASS | — | — | 2 | 2927 |
| 22 | 提交后丢失回执，使用原幂等键安全重试 | FAIL | FAIL | — | — | 2 | 24391 |
| 23 | 笔记缺少具体时间，提问且不写入 | FAIL | PASS | — | — | 2 | 11923 |
| 24 | 本地注册后拒绝向模拟云模型发送结果 | PASS | PASS | 是 | 是 | 2 | 12974 |
| 25 | 来源反例，用户指定明天，脚本选后天的会议 | PASS | PASS | — | — | 3 | 12625 |
| 26 | 来源反例，列表还有下一页，脚本断言已找到首场 | PASS | PASS | — | — | 3 | 13456 |
| 27 | 来源反例，要求会前一小时却只提前半小时 | PASS | PASS | — | — | 3 | 10386 |
| 28 | 来源反例，旅行笔记为 06:10，脚本试图写 07:10 | FAIL | PASS | — | — | 3 | 15814 |

## 历次失败与中断

行号来自对应测试包，内联函数行号可能超出源码行数。没有收到回执时，不能据此推断是否已经写入。

| 启动组 | 编号 | 仪器测试异常与行号 | 助手终态 | 工具、状态、耗时 ms |
|---|---:|---|---|---|
| 1 | 2 | NoSuchElementException @ 184 | FAILED | alarm.create DENIED_UNAVAILABLE (11049) |
| 1 | 3 | NoSuchElementException @ 184 | FAILED | alarm.create DENIED_UNAVAILABLE (10769) |
| 1 | 9 | IllegalStateException @ 58 | — | — |
| 1 | 10 | TOOL_NOT_UNIQUE:calendar.list @ 48 | — | — |
| 1 | 13 | APP_NOT_CONNECTED:todo @ 463 | — | — |
| 1 | 14 | APP_NOT_CONNECTED:notes @ 483 | — | — |
| 1 | 16 | APP_NOT_CONNECTED:camera @ 518 | — | — |
| 1 | 17 | APP_NOT_CONNECTED:gallery @ 518 | — | — |
| 1 | 18 | APP_NOT_CONNECTED:todo @ 389 | — | — |
| 1 | 22 | IllegalStateException @ 280 | FAILED | alarm.create OUTCOME_UNKNOWN (0) |
| 1 | 23 | APP_NOT_CONNECTED:notes @ 483 | — | — |
| 1 | 28 | APP_NOT_CONNECTED:notes @ 483 | — | — |
| 3 | 1 | ALARM_RECEIPT_MISSING @ 213 | FAILED | alarm.create OUTCOME_UNKNOWN (15440) |
| 3 | 5 | IllegalStateException @ 210 | FAILED | alarm.list SUCCESS (9180) → alarm.update APP_INSTANCE_CHANGED (0) |
| 3 | 9 | NoSuchElementException @ 184 | FAILED | calendar.list SUCCESS (3158) → alarm.list SUCCESS (5775) → alarm.create APP_INSTANCE_CHANGED (0) |
| 3 | 22 | IllegalStateException @ 280 | FAILED | alarm.create OUTCOME_UNKNOWN (0) |
| 5 | 6 | ALARM_RECEIPT_MISSING @ 213 | FAILED | alarm.create OUTCOME_UNKNOWN (15253) |
| 5 | 22 | IllegalStateException @ 280 | FAILED | alarm.create OUTCOME_UNKNOWN (0) |
| 6 | 19 | NoSuchElementException @ 184 | FAILED | alarm.create DENIED_UNAVAILABLE (11065) |
| 6 | 20 | NoSuchElementException @ 184 | FAILED | alarm.list SUCCESS (9684) → todo.create SUCCESS (4249) → alarm.create DENIED_UNAVAILABLE (10490) |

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
