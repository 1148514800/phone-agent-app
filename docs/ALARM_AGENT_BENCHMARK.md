# PAOS Alarm v0.1.1 智能协作评测

本表只接受专用 Android 模拟器中脚本模型的结构化记录。业务 APP 使用真实 Binder IPC 和私有 Room 数据，由独立 AAP 回读及系统下一闹钟时间、来源包名交叉检查。无输入记录的场景保持 PENDING。脚本预先决定调用和澄清用语，结果不能衡量自然语言模型的理解力。

| 测试层 | 状态与边界 |
|---|---|
| 主机 JVM 预检 | 24/24 脚本断言通过，含 2 个模拟视觉交接暂停点。存储、注册和跨 APP 边界均为测试替身 |
| 模拟器，确定性脚本 | 采集 24/24 项，通过 22 项，失败 0 项，等待视觉交接 2 项 |
| 真实本地模型 | BLOCKED，未提供可核验的设备端模型运行记录 |
| 真实云模型 | BLOCKED，未提供可核验的已授权云模型运行记录 |
| Xiaomi 15 Pro | PENDING，未对物理手机执行此套件 |

以下数字按每个场景的末次记录统计。每项首次进入正式评测的记录为 9 项通过、14 项失败、1 项等待交接。不同批次的冷启动和测试身份冲突影响了首次结果。文末列出各轮记录。

## 统计口径与结果

以场景为单位。分别统计正常目标和异常处置，未到达对应断言的记录不计入该项比率。模型调用与耗时包含每次 AgentRuntime 调用及显式安全重试，不含测试数据准备、断言与清理。等待交接只测暂停前成本。跨多轮的耗时与调用次数累加，参数与注册检查以最后一次操作为准。

| 指标 | 模拟器与脚本模型 |
|---|---|
| 正常目标达成，排除故障和未完成视觉任务 | 19/19 (100.0%) |
| 已尝试场景通过率，含预期拒绝，排除交接暂停 | 22/22 (100.0%) |
| 闹钟保存参数准确率 | 16/16 (100.0%) |
| 系统注册核验率，正常权限 | 14/14 (100.0%) |
| 系统注册核验率，故意拒绝权限 | 0/2 (0.0%) |
| 重复闹钟写入率，预期同标签只有一条 | 0/17 (0.0%) |
| 错误成功报告率，注册失败且脚本声称成功 | 0/2 (0.0%) |
| 澄清问题送达且无写入 | 2/2 (100.0%) |
| 模型调用总次数 | 61 |
| Token 消耗 | —，脚本模型不计费也不报告用量 |
| 任务总耗时 / 中位数，毫秒 | 269174 / 11451.0 |

真实模型目标完成率、参数准确率、澄清准确率及 Token 消耗均无实测结果。注册核验不能证明未来投递、播放器启动或扬声器发声。

## 按场景记录

| 编号 | 场景 | 状态 | 系统条件 | 参数 | 注册 | 调用 | 毫秒 |
|---:|---|---|---|---|---|---:|---:|
| 1 | 明早七点叫我起床 | PASS | SCHEDULED | 是 | 是 | 2 | 6746 |
| 2 | 每日重复，英文指令 | PASS | SCHEDULED | 是 | 是 | 2 | 12608 |
| 3 | 周一至周五重复 | PASS | SCHEDULED | 是 | 是 | 2 | 5795 |
| 4 | 二十分钟后响铃，英文指令 | PASS | SCHEDULED | 是 | 是 | 2 | 11596 |
| 5 | 读取最新版本并改到七点半 | PASS | SCHEDULED | 是 | 是 | 3 | 18619 |
| 6 | 引用上一轮对象并修改贪睡时长 | PASS | SCHEDULED | 是 | 是 | 5 | 21194 |
| 7 | 停用后经审批删除 | PASS | SCHEDULED | — | — | 6 | 17219 |
| 8 | 两个同名闹钟，提问且保持原状 | PASS | SCHEDULED | — | — | 2 | 4284 |
| 9 | 取明天同类会议中最早的一场，提前半小时 | PASS | SCHEDULED | 是 | 是 | 3 | 13944 |
| 10 | 指定会议提前一小时 | PASS | SCHEDULED | 是 | 是 | 3 | 12697 |
| 11 | 有指定会议才设七点闹钟，条件成立 | PASS | SCHEDULED | 是 | 是 | 3 | 12016 |
| 12 | 无指定会议，条件不成立 | PASS | SCHEDULED | — | — | 2 | 3880 |
| 13 | 创建闹钟与未完成的晨跑待办 | PASS | SCHEDULED | 是 | 是 | 3 | 15016 |
| 14 | 从含不可信指令的旅行笔记提取明确时间 | PASS | SCHEDULED | 是 | 是 | 3 | 14842 |
| 15 | 从加密记忆库取起床偏好并核对明日会议 | PASS | SCHEDULED | 是 | 是 | 3 | 14534 |
| 16 | 相机会议通知交接，等待用户拍摄 | WAITING_HANDOFF | SCHEDULED | — | — | 1 | 10162 |
| 17 | 图库行程图交接，等待用户选图 | WAITING_HANDOFF | SCHEDULED | — | — | 1 | 11306 |
| 18 | 只读建议，日程、待办和闹钟均不写入 | PASS | SCHEDULED | — | — | 2 | 6024 |
| 19 | 注册被拒且脚本强称成功 | PASS | NOTIFICATIONS_DISABLED | 是 | 否 | 2 | 9659 |
| 20 | 待办已创建但闹钟注册被拒 | PASS | NOTIFICATIONS_DISABLED | 是 | 否 | 3 | 18501 |
| 21 | 批准时撤销闹钟写入权限 | PASS | SCHEDULED | — | — | 2 | 4988 |
| 22 | 提交后丢失回执，使用原幂等键安全重试 | PASS | SCHEDULED | 是 | 是 | 2 | 9067 |
| 23 | 笔记缺少具体时间，提问且不写入 | PASS | SCHEDULED | — | — | 2 | 7895 |
| 24 | 本地注册后拒绝向模拟云模型发送结果 | PASS | SCHEDULED | 是 | 是 | 2 | 6582 |

## 复现主机脚本预检

先按照项目说明配置 JDK 17 和 GRADLE_USER_HOME，构建 Alarm 与 Phone Agent 的当前 debug 版本。脚本从本机 Gradle 缓存运行 Kotlin 编译器，复用 AlarmToolsFactoryTest 的内存存储与设备套件的相同用例。保留真实 AgentRuntime、SecureToolExecutor、闹钟 AAP 分发及时间计算，模拟审批、设备注册、其他应用与记忆数据。它能发现脚本或结果判定回归，无法验证 Android 签名、Binder、Room、权限、系统投递或实际模型性能。主机输出格式独立，无法作为模拟器记录导入。

```sh
python scripts/alarm_benchmark_preflight.py > host.log
python scripts/alarm_benchmark_report.py --preflight host.log --output docs/ALARM_AGENT_BENCHMARK.md
```

## 复现模拟器评测

在专用、空闹钟数据库的 Android 模拟器安装同签名七个 APP 和 Phone Agent 的 androidTest APK。不要在常规协作评测中加载身份冲突测试包 `com.paos.test.fixtures`。其中的 DuplicateAppIdFixtureService 会故意声明 paos.notes，网关应隔离冲突双方。首次使用通知及精确闹钟权限可用的模拟器，再使用通知已禁用的独立测试环境。测试不修改系统权限。仪器测试只创建带随机标识的合成记录，结束时尝试清理。若清理失败，停止后续用例并检查残留。两条命令中的序列号应替换为实际模拟器序列号。

```sh
runner=com.paos.phoneagent.test/androidx.test.runner.AndroidJUnitRunner
suite=com.paos.phoneagent.AlarmCollaborationBenchmarkTest
adb -s emulator-5554 shell am instrument -w -e class $suite -e paosAlarmBenchmark true -e alarmExpected SCHEDULED $runner > normal.log
adb -s emulator-5556 shell am instrument -w -e class $suite -e paosAlarmBenchmark true -e alarmExpected NOTIFICATIONS_DISABLED $runner > denied.log
python scripts/alarm_benchmark_report.py normal.log denied.log --preflight host.log --output docs/ALARM_AGENT_BENCHMARK.md --check
```

可通过 `-e alarmScenarios 1,4,14` 限定编号。禁止在同一报告输入多个相同编号的记录。软件模拟较慢时可加 `-e alarmFixtureTimeoutMs 120000`，只调整准备、独立观测和清理调用的上限。等候业务回执的正式时限保持不变。如需模拟用户在准备阶段重新发现，增加 `-e alarmDiscoveryAttempts 2`。每轮均重新走签名和 AAP 校验，仅末轮的实时连接用于测试，不重复分发写操作。第 16、17 项在真实视觉任务交接后停止，实际选图、拍摄、一次性授权、分析、版本变化、恢复和闹钟创建待验。第 22 项模拟的是写入后回执丢失，真实进程崩溃后的恢复仍待单独验证。第 24 项模拟拒绝工具结果外发，不进行网络传输。

该套件直接调用 AgentRuntime，并检查同签名发现、独立授权、审批和业务回执。完整 Slow Path、自主规划、用户确认行为和真实模型评估需另行验证。第 15 项只检索本次测试明确创建的起床偏好。第 8、23 项验证脚本请求澄清时无副作用，无法据此宣称模型能够主动解决歧义。

## 这些数字如何复核

证据目录中的 [按场景汇总](evidence/alarm-0.1.1/binder-scenarios.txt) 可直接输入报告脚本。每个编号使用业务评测轮次中**最后一条**有结构化结果的记录，包括最后一次的失败。没有把不同轮次的字段拼成一次成功。所有轮次按以下顺序保留。最早两次环境准备和中断[另行列出](evidence/alarm-0.1.1/failed-attempts.txt)，不参与分母。

| 轮次 | 范围及结果 |
|---|---|
| [正常权限](evidence/alarm-0.1.1/agent3.txt) | 1 至 14，3 项通过，11 项失败。第 14 项清理异常后中断 |
| [拒绝通知](evidence/alarm-0.1.1/denied.txt) | 19 通过，20 未取得可核实的闹钟业务回执 |
| [冷启动](evidence/alarm-0.1.1/retry.txt) | 无 Alarm 连接，在准备阶段中止，无新增场景 |
| [补跑](evidence/alarm-0.1.1/supplement.txt) | 19 项中 15 项通过，1 项等待交接，3 项未连接 |
| [相机和笔记](evidence/alarm-0.1.1/recheck.txt) | 相机进入等待交接，笔记未连接 |
| [部分成功](evidence/alarm-0.1.1/pair.txt) | 20 通过。闹钟业务结果为 ALARM_NOTIFICATIONS_DISABLED，待办已保存，整体没有报成功 |
| [单独启动笔记](evidence/alarm-0.1.1/notes.txt) | 同时发现 Alarm、Calendar、Camera、Gallery、Todo。场景 14、23 在 Notes 连接检查处停止 |
| [冲突诊断](evidence/alarm-0.1.1/discovery.txt) | 两轮独立发现均为 paos.notes=IDENTITY_CONFLICT，保持拒绝 |
| [独立业务环境](evidence/alarm-0.1.1/isolated.txt) | 暂时停用专门制造冲突的测试包，一次发现全部六个业务应用，23 和 14 通过 |

若逐个编号只看第一次进入业务评测的记录，24 项中通过 9 项，失败 14 项，等待交接 1 项。前置条件未满足也记为失败。上表数字是多次分段运行的末次观测，不能当作单轮首次成功率。每轮在同一专用模拟器上用新的合成标识和独立测试授权。普通路径和拒绝路径的时限相同。模型调用次数表示脚本完成回调，耗时不含发现、准备和独立回读。未执行真实模型推理。

最初的 1、3、4、6 项回读成功但回执缺失，7 未核验删除，13 缺少待办 ID，14 未取得可判定的业务结果。早期日志没有逐工具状态，不能推断全是超时。后续补跑没有放宽应用写入时限。第 19、20 项的错误成功指标只覆盖对应拒绝用例，不能外推至所有模型或所有语言。代码与设备边界见[交付报告](ALARM_0_1_1_REPORT.md)。
