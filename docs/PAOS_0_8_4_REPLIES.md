# PAOS v0.8.4 消费统计回答与附加请求

## 哪些结果可以直接展示

[SourceFacts](../android/agent-core/src/main/kotlin/com/paos/agent/core/SourceFacts.kt) 先核对来源、版本、类别、币种和账本时区。统计日期、金额、笔数、分类和占比沿用已验证的查询结果。[SummaryAnswer](../android/agent-core/src/main/kotlin/com/paos/agent/core/SummaryAnswer.kt) 只在本机整理回复，不增加模型轮次。普通查询不会附带模型自行补充的金额或建议。

期间对比要求两段可比较的统计，使用十进制金额计算后一期减前一期。只读到一个期间时，不能凭模型的一句“有增长”算作完成。预算对比仍需明确指定、同日、同币种的预算笔记。上一版[真实复验记录](evidence/paos-0.8.3/confirm.jsonl)中残留的 Markdown 对比标题已加入回归。夹带的模型金额不会替代笔记预算和本地计算的余额。

## 缺项怎样处理

- 用户要求五条建议而只得到一条可用建议时，保留统计和该条建议，提示“还缺 4 条可用建议”。识别常见中英文一到十条的数量表达，尽量避免把统计天数当作条数。识别出超出范围的数字时提示限制。
- 先去除列表标号和强调符号，过滤空标题、表格行、未经验证的金额和缺少账本类别支持的陈述，再对候选建议去重。只把用户请求的解读或建议列在独立段落。要求同时总结、解释原因和给建议时，缺少的部分分别列出。
- 仍使用原运行时的未完成标志。文本筛选只能检查格式和部分覆盖情况，不能证明开放式解释的因果关系、每条建议的可行性或语义互异。非常规量词、同一行多项内容、含数字的合理建议、跨多来源分析可能无法可靠识别。此保护针对统计回答，未扩展为任意任务判定器。

## 日期与验证范围

[LedgerDates](../android/agent-core/src/main/kotlin/com/paos/agent/core/LedgerDates.kt) 以账本当地日期为基准，首尾都计入。最近三天含今天及前两天，过去七天到昨天结束，上个周末为上一自然周的周六和周日。模糊范围、冲突时间或倒置区间不能用全账本替代。补测跨闰日和跨年，并保留错误范围、版本漂移和货币不匹配的断言。

[LedgerReplyTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/LedgerReplyTest.kt) 直接检查最终文本、缺项状态和可信字段。[ExpenseRouteReplayTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/ExpenseRouteReplayTest.kt) 在主机复用 [ExpensePilotTest](../android/phone-agent/src/androidTest/kotlin/com/paos/phoneagent/ExpensePilotTest.kt) 的 14 道题、脚本工具步骤、模型轮次上限和原通过条件。实际运行任务路由、审批、来源校验和本地收尾。使用内存合成端点，按四笔测试消费计算金额，另核对写工具的调用序列。该回放没有连接 Android、真实数据库或模型服务，无法证明识别准确率、真实耗时或真人体验。

[主机首次回放](evidence/paos-0.8.4/routes-jvm.txt) 中 14/14 题满足原条件，全部走 Fast Path，共 30 次脚本响应。写入端点收到三次笔记创建及一次待办创建。另有独立运行时反例，五条建议只给一条时保留统计并提示未完成，给足五条时完成，两种情况都使用两次脚本响应且无写入。首次回放时两个测试类共 9 个 JUnit 测试通过。后续新增的 [entryDecisions](PAOS_0_8_4_APPROVAL.md) 单独计数。

可用以下 Gradle 参数复跑两项主机专项。整体状态见[交付报告](PAOS_0_8_4_REPORT.md)。

    :android:agent-core:test --tests "*LedgerReplyTest" --tests "*ExpenseRouteReplayTest"
