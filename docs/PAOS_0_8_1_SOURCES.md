# PAOS 0.8.1 来源语义核验

[ExpenseAgentService](../android/apps/expense/src/main/kotlin/com/paos/expense/ExpenseAgentService.kt) 负责分类、账本时区、金额和汇总。输出补充 categoryTerms 和 categoryFilter，保留精确 sourceFact。仍然只有三个只读工具。协议版本不变。旧版若未提供核验所需字段，相关写入可能被保守拒绝，建议用同套件升级。

[SourceFacts](../android/agent-core/src/main/kotlin/com/paos/agent/core/SourceFacts.kt) 先以原要求和结构化查询检查候选，再允许整字段 @sourceFact 替换。校验在审批之前进行。对单工具、已有读取、还有预算的来源错误，最多一次 SOURCE_MISMATCH 反馈，引导重查或澄清。名称相同不构成身份。多个仍符合的不同事实不能靠读取顺序消除歧义。

| 反例 | 验证与结果 |
|---|---|
| 餐饮查成全部，交通查成购物，正确正文配错误类别标题 | 分类词来自业务应用。过滤条件、返回分类和目标标题需相容。单测拒绝。模拟器脚本先查全部再改查 food，第一次没有进入审批，修正后只写一次 |
| 本月查成上月，起止相差一天 | 按返回的账本时区计算日期。明确 YYYY-MM-DD 首尾、今天、昨天、本周、上周、本月与结构化范围核对。正反例通过 |
| 单笔冒充总计，统计冒充单笔，主单位和分混淆 | 详情绑定查询 ID、revision、日期、类型、币种、主单位十进制金额。合计要求汇总。列表页不提供写入事实。检查标题中的金额、币种、日期和类型 |
| 同名对象错 ID、多次读取不同版本 | 同标题不同 UUID、请求与回执 ID 不符、revision 漂移、账本版本变化、来源身份改变均不能随意替换。两个合法不同候选会拒绝绑定 |
| 只读部分分页却声称总计 | hasMore 或非零 offset 标记不完整，拦截可识别的完整性声明。需要完整汇总。没有拼接多页自行累计 |
| 行程只覆盖部分范围 | Calendar 事件 ID 和边界纳入来源。统计需对齐事件覆盖的账本日期，单笔按时刻检查。只重叠一天的跨日统计被拒绝。日期重合不证明用途，也不能证明整日每笔都在行程的小时范围内 |
| 审批期间账本变化、拒绝或撤权 | 原 SourceReadChecks 固定查询、授权代际、身份和返回摘要，派发前复读。模拟器由 Expense 独立进程更新交通记录，账本 7→8、行 revision 1→2，即使餐饮金额没变也拦截此次笔记写入 |

[SourceFactsTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/SourceFactsTest.kt) 和 [ExpensePilotTest](../android/phone-agent/src/androidTest/kotlin/com/paos/phoneagent/ExpensePilotTest.kt) 分别覆盖结构化反例和 Binder。Agent 不计算消费总额，不直连业务数据库。标题词、用途表述、相对日期和中英文短语只能覆盖可识别形式。没有给只读自由文本回答加上任意语义正确性保证。真实模型对本月餐饮先取整月又取截至当天，未实际完成纠错写入。纠错成功证据来自脚本测试。
