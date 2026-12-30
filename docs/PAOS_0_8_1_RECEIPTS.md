# PAOS 0.8.1 任务收尾与可信回执

## 复现与判定

在 API 35 专用模拟器的 0.8.0 包上，以合成数据、固定模型响应和三轮预算复现。顺序为 expense.get、todo.list、todo.create，三次工具回执均为 SUCCESS，随后返回 FAILED 和 “Maximum model turns (3) reached without final answer”。0.8.0 的[真实评测](PAOS_0_8_0_COLLABORATION.md)也记录了已落库的同类错误。本次复现本身没有计入真实模型成绩。

旧运行时在循环用尽时直接返回失败，没有用已提交的业务证据判断原始任务是否还缺目标。现在 [AgentRuntime](../android/agent-core/src/main/kotlin/com/paos/agent/core/AgentRuntime.kt) 在模型轮次耗尽、网络或提供方错误时调用[本地收尾](../android/agent-core/src/main/kotlin/com/paos/agent/core/autonomous/ReceiptClosure.kt)。取消、策略阻止和授权撤销走原安全分支。

- 复查实时授权、来源读取权限和路由。失效时不能展示旧读取内容。只使用可信工具回执，丢弃模型未完成的回复。
- 完整成功限本机 Notes/Todo 创建。要求工具、应用、授权范围、对象 ID、幂等键、成功或重放状态匹配。自主任务还核对同一任务操作账本的逻辑操作、参数摘要和 CONFIRMED_SUCCESS。无自主任务绑定的直接调用要求验证过实例代际。
- 用 GoalRequirementExtractor 和 GoalVerifier 对照原始要求、目标应用、动作、数量、依赖和已完成步骤。排除条件、禁止写入、可识别的额外目标和无法充分解析的多写请求。读取后提交的场景需要已绑定来源。存在被阻止的外传时不按完整成功处理。
- Fast 和 Slow 共用该入口。慢路径带入前序操作回执，结果只记当前步骤一次。保留已有检查点和操作账本。ExecutionBudgetTracker 的额度不增加，本地收尾没有新工具派发、不生成幂等键，也不追加语义总结调用。预算在尚未写入时用尽仍可失败。

| 业务情况 | 对用户和运行状态的处理 |
|---|---|
| 所有必需创建均有充分证据 | COMPLETED，由 TaskFeedback 描述已核实的操作。简短回复不保证展示标题或 UUID，工具记录保留对象 ID |
| 仍有必要目标未核实 | PARTIALLY_COMPLETED，外层 RunState 可为 FAILED。保留已提交证据，不宣称全部成功 |
| 明确拒绝或确认失败 | 不把审批拒绝当成功。已有其他成功项时保留其状态 |
| 结果未知或账本不可读 | 保留未知标志或 UNVERIFIED。先核对原操作，禁止用新键重发 |
| 缺必要信息 | 保留原等待用户分支。不能用模型的最后一句话代替澄清 |
| 用户取消 | 终止当前执行，已有提交仍需按原检查点和账本核对。继续时不重新创建已证实的对象 |

## 证据和限制

[OperationResumeTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/autonomous/OperationResumeTest.kt) 对照 FAST 和 SLOW 各三种情况，覆盖最后一轮创建、随后网络错误、随后提供方错误。断言业务行、模型轮数、确认账本、用户反馈和终态。双目标只完成一项与未知回执用单次派发验证。既有用例覆盖取消后明确继续、旧检查点、漏回执、重规划和撤权。ParallelReadSafetyTest 覆盖模型返回时授权或连接已变化。

Android 离线回放将 Notes 限两轮，Todo 限三轮。两者各一次创建并完成。审批拒绝、权限撤回和审批中账本修改均为零次成功写入。真实模型快速路径对照中，笔记最后一轮为回读，随后无总结轮仍反馈“笔记已创建。”，数据库有一条匹配笔记。待办第三轮有模型文本，不能算作真实的最后一轮无回复案例。详见[逐项验收](PAOS_0_8_1_ACCEPTANCE.md)。

该判定覆盖可解析的创建目标，不能证明任意隐含要求、多来源推理、设备断电或所有 Provider 异常都可本地完成。部分成功与结果未知仍需结合 verificationStatus、hasUncertainWrite 和回执查看，不能单看 RunState，也不能根据 FAILED 自动重试。
