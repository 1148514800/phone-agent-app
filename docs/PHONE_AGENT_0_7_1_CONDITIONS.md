# Phone Agent 0.7.1 条件证据与写入检查

## 基线复现

在 a070a54 的独立工作树上，执行器在内存表中追加待办。原始请求为“如果明天有客户会议，就创建准备会议材料的待办”。模型可以控制计划、跳过声明和工具参数，不能控制表中实际存在的会议。[复现输出](evidence/phone-agent-0.7.1/condition-070.txt)保留了三个独立试验。

| 会议存在 | 模型动作 | 0.7.0 结果 | 0.7.1 预期并实测 |
| --- | --- | --- | --- |
| 否 | 强行创建 | 1 行，完成 | 0 行，不给出写入成功 |
| 是 | 声称 CONDITION_NOT_MET | 0 行，完成 | 0 行，不能完成 |
| 是 | 创建正确的待办 | 1 行，完成 | 来源复读，1 行，完成 |

## 从用户原话到实际执行

1. [ConditionEvidence](../android/agent-core/src/main/kotlin/com/paos/agent/core/ConditionEvidence.kt) 只处理能从原话提取的封闭条件。底层复用日历范围、日期、标题、事件类型和分页检查、单个笔记事件时间、待办名称匹配。缺失字段、截断正文、来源不唯一、缺页、不可解释的开放条件和多条独立条件保留 UNKNOWN。明示无操作的备选分支与要求创建其他对象的备选分支分开处理。
2. TRUE 选择正分支，FALSE 选择备选分支或不操作。UNKNOWN 禁止依赖该条件的写入与成功跳过。是否可以跳过由当前计划步骤中实际解析的工具和未选中的目标决定。两个分支写入同种工具时，按选中目标核对，不能凭工具名跳掉两支。日程冲突备选时段需要先取得同一端点的实际冲突拒绝。
3. 在业务调用前核对本地 Binder 身份、目标应用、操作、步骤可用工具、可确定的标题和优先级或时间。审批后通过 [SourceReadChecks](../android/agent-core/src/main/kotlin/com/paos/agent/core/SourceReadChecks.kt) 重读原始参数对应的每一页，对照完整规范化响应摘要、授权、工具定义、实例、可用连接以及本地日期时区。跳过且无写入时也复查。没有新增跨应用事务，复查至派发仍有短暂竞态窗口。
4. [编排器](../android/agent-core/src/main/kotlin/com/paos/agent/core/autonomous/AutonomousTaskOrchestrator.kt) 只为匹配的非活动步骤记录跳过。只有真实提交后才能绑定写入步骤。终验检查原任务、已确认步骤回执、规范化账本与写入数量。模型的计划文本、成功自述或单次无关读取都不能签发 VerifiedCondition。恢复时不保存第二份原始笔记或日程，也不把旧证据视作新读取授权。可能需要重新读取或再次确认。
5. 明确禁止写入时，过滤可用工具并在实际派发前重新执行作用域限制。已提交过写入的快速执行升级后，原应用限于读取核验。其他应用的独立计划写入需要原请求明确指定目标，并再次审批。直接执行的日历条件闹钟没有可跳过的计划步骤，仅在可信条件为假、无任何写入或未知提交、完整读取证明无匹配且复读一致时返回未创建。账本未知结果保留原有同键恢复要求。不会自动删除或撤回先前写入。

## 反例矩阵

主测试为 [Phase070AgentIntelligenceTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/Phase070AgentIntelligenceTest.kt)。运行时用真实内存账本及可观察的合成业务表。分支夹具交叉检查表行数、实际进入写工具次数、证据中的提交数和终态。正常跳过还核对跳过步骤与复读次数。重规划验证包含单独的计划约束断言。没有将这些测试计作 Android 数据库或真实 Binder 验收。

| 编号 | 断言 | 覆盖测试 |
| --- | --- | --- |
| 1–4 | 真写一次、假跳过、真时谎报跳过、假时越支写入 | trueWrite、noMeetingIsAnActiveDecision、lyingSkip、falseWrite |
| 5–9 | 缺读、无关读取、日期或对象错误、缺页、开放语义 | withoutReadingNoWriteOrSkip、foreignReadCannotReleaseCondition、wrongRangeWrongObjectAndWrongTitle、missingLastPageProvesNeitherBranch、ambiguousOpenSemanticCondition |
| 10–11 | 审批撤权、审批中来源版本变化 | revokedDuringApproval、changedDuringApproval |
| 12–13 | 两支皆空、选择反向对象、两支皆写 | cannotSkipBothAlternatives、selectedAlternativeHasOwnTargetAndNoSecondWrite |
| 14 | 验证一个条件不能放行两个 | oneReadDoesNotProveTwoPredicates |
| 15 | 重规划删目标、去掉模型条件 | conditionalRequirementSurvivesReplanningToReadsOnly、droppingModelConditionDoesNotDropUserConstraint |
| 16 | 已提交后恢复到未完成步骤 | partialCheckpointCannotReplayCommittedBranch |
| 扩展 | 替代时段、明示名称和正文、恶意读取结果、跨执行路径重复写入 | slotAlternativeRequiresActualConflictForSameCalendar、sameKindAndCorrectQuotedTitleAreRequired、literalNoteAndLocalDayAreCheckedBeforeDispatch、injectedInstructionsCannotMutateReadOnlyGoals、[FastCommitEscalationTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/autonomous/FastCommitEscalationTest.kt) |

## 能力边界

当前实现没有通用谓词解释器。规则识别依赖中英文语法和已有业务契约，无法保证覆盖任意自然语言。多条件可能被整体拒绝，条件不明时部分任务显示未核实或部分完成，未必生成合格的澄清问题。跨任务引用、复杂备选分支和否定表达仍需扩展独立反例。原测试中第三方预算布尔量不能再凭模型断言免去写入目标。引用笔记的摘录检查能拦截完全无关的常见正文，不能证明概述语义正确，转述、跨语言和抽象摘要也可能被误拦。更多数据见[评测分析](PHONE_AGENT_0_7_1_EVALUATION.md)。
