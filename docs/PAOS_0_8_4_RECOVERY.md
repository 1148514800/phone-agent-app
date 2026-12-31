# 0.8.4 原记录核对与任务恢复

## 复现范围

在 Windows 重建 `988a7a3`，为 0.8.3 的 agent-core 单独加入一个故障用例。先持久化模拟待核对信息、准备并派发操作，标为未知，再重建执行器，直接调用旧控制器在核对成功后走的 dismiss 入口。断言旧入口返回 true、journal 为空且同键操作仍为 OUTCOME_UNKNOWN，1/1 复现。这个复现覆盖核对成功后的状态分裂，未在旧版本中模拟真正的进程终止。原 EntryCardTest 的临时 orchestrator 使用内存操作账本，原断言只能证明提示消失和业务总额未变，不能证明持久化操作已确认。

[新反例与恢复用例](../android/agent-core/src/test/kotlin/com/paos/agent/core/EntryRecoveryTest.kt) · [文件 Room 测试](../scripts/entry-recovery-host/EntryRecoveryHostTest.kt) · [双进程测试](../android/phone-agent/src/androidTest/kotlin/com/paos/phoneagent/EntryCardTest.kt)

## 恢复顺序

1. 同一写锁串行核对与派发。仅接受当前内存和持久化屏障一致的原操作。普通 dismiss 和通用重复派发入口都不能处理 expense.create。菜单和对话里的重试统一改为核对。
2. 本地 EntryEditor 通过原授权范围、实例代际和原键加批准参数摘要计算记录 ID。调用授权的 expense.get，只接受相同 ID、revision 1。记录被修改或删除均无法确认。未开启写入也可授权读取。核对期间校验授权策略、读权限撤销代际和应用连接；撤销再授予需要新查，不能沿用旧读结果。
3. [EntryRecovery](../android/agent-core/src/main/kotlin/com/paos/agent/core/autonomous/EntryRecovery.kt) 以原键读取加密操作，复算任务、逻辑序号、调用者命名空间、范围、工具、参数摘要绑定。仅接纳 DISPATCHED、OUTCOME_UNKNOWN，或原先已经提交且业务身份一致的 CONFIRMED_SUCCESS。缺项、冲突、已知失败都不放行。
4. [SessionRepository](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/session/storage/SessionRepository.kt) 在同一 Room 事务中更新操作与检查点，复查权限。操作保存原业务 ID 和 revision。检查点替换原不确定证据，保留后续独立步骤、预算和授权来源。计划步骤交由已有恢复校验器核验剩余槽位。核对本身不发送模型请求、不产生重放授权、不授予云端读取权。
5. 无计划的 fast-prior 与 direct 新增只含操作引用的标记。既有版本和首次写标记前进程退出可没有此标记，仅对这两个入口允许无检查点核对。若明确存在删除标记、撤权涂销、解密失败，或计划路径缺检查点，一律保留屏障。无计划路径仅确认这笔消费，不自动把整个请求判定为全部完成。
6. 事务提交后再次读取原账本，校验当前权限与 journal 所有权，再同步提交 SharedPreferences 删除。两种存储没有共同事务。中途退出可再次核对原操作；失败时保留屏障。已确认的业务事实不会回滚或另建记录。用户重新发起相似请求仍经过查重，第二笔需主动选择并另行审批。

## 证据与边界

- 主机覆盖错误记录 ID、修改、删除、错键/摘要、实例代际、操作缺失与状态冲突、写入失败、授权变化、提交后退出、重复核对、带剩余目标的计划。注入回执丢失后两次尝试恢复同一直接任务，未发起第二次消费写入。
- API 34 Robolectric 文件 Room 使用真实 SQLite 和测试用内存 JCE 密钥，覆盖关闭再打开、重复核对、检查点加密失败、事务中撤权、冲突拒绝与无计划直调。未替代 AndroidKeyStore 或物理进程验证。
- 仪器用例保留原键、总额和拒绝未授权断言。旧测试曾要求故障后再派发一次相同键，现改为断言通用重派发遭拒、主动读回、仅一次实际派发。服务端同键持久回放继续由 Expense 事务测试独立验证。
- 一致性验证对应授权读取时刻。账本以后仍可被用户手动修改。没有可靠依据时核对会继续显示未核实，不能用清空状态强行继续。实际设备执行情况单列在[回归记录](PAOS_0_8_4_REGRESSION.md)。
