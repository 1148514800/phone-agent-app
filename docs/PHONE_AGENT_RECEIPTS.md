# Phone Agent 0.6.0 的执行回执与恢复

核心问题是把三个判断分开。APP 是否提交了操作？外部系统是否接受了请求？证据能否说明用户的目标已完成？例如，闹钟配置已保存、Android 尚未注册时，助手应报告保存事实和失败原因，保留幂等记录，避免再创建一份。

## 执行边界

| 阶段或结果 | 证据与下一步 |
| --- | --- |
| 尚未派发 | 验证当前授权、实例、工具定义、参数、审批和来源。自主任务写入前先登记 PREPARED。未通过检查就拒绝请求。 |
| 已准备派发 | 先写入待核对摘要，再记 DISPATCHED，随后调用工具。若这段时间进程退出，按可能已经派发处理。 |
| 业务明确拒绝、确定未写入 | 保留失败状态和原因。读请求超时或断连也按读失败处理，不产生待核对写入。 |
| 回执丢失或无法验证 | 写入超时、派发后断连、缺少输出、成功与错误并存、写回执违反 Schema 或已知契约都保留未知状态。禁止自动换键重发。 |
| 写入提交 | 校验回执后，自主任务先把确认结果写入原操作账本，再清理该操作的待核对摘要。确认无法保存时保留拦截。 |
| 已提交，另有业务问题 | 保存外部系统执行结果。即使任务只完成一部分，也保留已提交的对象，禁止自动回滚或重新创建。 |
| 已提交，结果禁止传输 | 本地核实结果与云端数据授权独立。只有经认证的跨设备通道允许明确的成功但禁止回传正文的响应。禁止为验证扩大权限。 |
| 目标完成 | Fast Path 和 Slow Path 均根据可信执行证据判断。模型文字不能补齐丢失的回执。 |

[ToolReceipts.kt](../android/agent-core/src/main/kotlin/com/paos/agent/core/ToolReceipts.kt) 集中处理读、写、显式重试和远端重试的派发与回执。请求携带批准时的实例代际和工具定义摘要，后者覆盖工具名、输入输出 Schema、权限集合、副作用、幂等要求和数据分类。身份与授权范围另行核对。Binder 网关在实际派发前检查，未更改 AAP v0.1 线协议。

## 原操作如何恢复

1. [SecureToolExecutor](../android/agent-core/src/main/kotlin/com/paos/agent/core/SecureToolExecutor.kt) 在写锁内读取待核对记录。自主任务只扫描一次当前任务的账本，同时验证已有逻辑操作、未知状态和重规划重复项。读取或解密出错时停止派发。内存账本和 Room 都禁止用新的 PREPARED 覆盖既有操作。
2. 用户触发安全重试时，须同时匹配持久摘要与进程内原审批，包括原调用者、参数摘要、幂等键、工具定义和来源复核回调。自主任务还要读取原账本，确认任务、逻辑操作、授权主体、工具和代际都相同，状态仍为 DISPATCHED 或 OUTCOME_UNKNOWN。
3. 连接过期时只请求恢复所需本地端点。重新检查授权、持久幂等能力、实例代际和记录连续性。明确缺失、探测错误或超时一律阻断。对没有记录探测接口的本地 APP，须验证原非空实例代际未变，仍依赖该 APP 实现持久幂等。跨设备请求还要通过接收端的身份和原操作检查。
4. 重新验证原来源及视觉版本，在探测和来源复核之后再次检查目标授权。凡授权撤销、定义漂移、来源改变或状态不可读，均不重发。重试只能使用原键。即使重试本身被拒绝，原写入事实仍可能未知。
5. 进程重启只留下待核对摘要时，不重建审批或自动重试。需先到目标 APP 核对实际对象。摘要不含原始参数值、回执正文或可恢复的授权凭证。保留原账本和用户数据，不自动补偿。跨 APP 没有原子事务保证。

远端写入确认也必须先落账再清理摘要。设备取消配对后到达的迟到回执不能重建其原授权记录。仅有远端 APPROVED_IN_FLIGHT 记录、缺少原进程的待核对操作时，禁止凭该记录自动重发。Android 端跨设备账本只删除明确拒绝的对应操作，读取失败时拒绝写入并保留原始记录。

本版保留原配对授权指纹，远端操作账本改用包含权限集合的完整定义摘要。旧远端操作的历史摘要可能无法匹配，重放会返回 `TOOL_DEFINITION_CHANGED`，需要手动核对。无需变更配对、重装业务 APP 或清除记录。

## 验证的职责

- [GoalVerifier](../android/agent-core/src/main/kotlin/com/paos/agent/core/autonomous/GoalVerifier.kt) 先将逻辑操作 ID 和幂等键归一，再合并运行记录、恢复记录和账本。重复回执只计一次。主体、对象、版本、代际、业务状态或同名已核实字段冲突时报告未核实。目标对象 ID 区分大小写，不能用一次操作的对象与另一次的时间拼成成功证据。
- [BusinessOutcomes](../android/agent-core/src/main/kotlin/com/paos/agent/core/autonomous/BusinessOutcomes.kt) 按受支持的 APP 与工具组合核实业务语义，包括删除目标、完成待办、日历更新版本和闹钟注册。Android 注册成功不证明未来一定响铃。未知工具不会因为返回同名字段而获得某个已知 APP 的成功结论。
- 来源分页、日期范围与时区仍由 ReadCoverage、CalendarRequest 等处理。SourceReadChecks 为有界本地读集保留摘要，并按原工具、参数、权限和代际复核。AlarmEvidence、AlarmSourceBinding 与 SourceTimeEvidence 保留具体业务约束。无需为普通 AAP 工具在 AgentRuntime 新增业务分支。需要独立外部结果时，应在本地可信规则中定义所需证据和反例测试。

## 测试边界

`WriteReceiptRecoveryTest` 使用合成 APP 和内存数据库替身，覆盖先提交后断连、回执异常、超时、取消、双击、撤权、原键恢复与重启拦截。`ReceiptBindingTest` 检查镜像去重、对象和时间一致性、版本验证、冲突回执与未知 APP。`SessionHistoryRegressionTest.pendingOperationSurvivesReopeningTheLedgerAndConflictingPreparation` 使用 Android 内存 Room，重建账本访问器并检查原记录。该测试没有重启操作系统进程。同类中的 remoteLedgerRemovesOnlyRejectedOperationAndPreservesCorruptStorage 使用隔离的 SharedPreferences 文件，核对拒绝操作移除和损坏记录保留。实际执行结果与设备覆盖范围见 [版本报告](PHONE_AGENT_0_6_0_REPORT.md)。
