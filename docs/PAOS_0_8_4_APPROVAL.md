# PAOS 0.8.4 · 记账补充、审批和结果反馈

普通套件保留消费查询。以下写入路径只适用于启用了单笔写入、已经授予本机读写权限的隔离试点。用户仍须审批每一笔消费。

## 缺项怎么补

[会话入口](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/session/AgentSessionController.kt) 在询问模型前，先用 [EntryIntent](../android/apps/expense/src/contract/kotlin/com/paos/expense/EntryIntent.kt) 判断短请求能否安全补充。沿用原来的记账意图、类别、时间及金额格式。补充路径只按需检查本机 Expense 的写工具和读写授权，不查账本内容，不请求模型，不派发写入。

|用户输入|本地处理|
|---|---|
|今天午饭帮我记账|询问金额及币种。回答“48 元”即可保留午饭和今天。只答“48”时继续问币种|
|昨天记账48元|询问消费类别。答“交通”后仍保留昨天和 48 元|
|午饭记账 48.50|询问币种。不会根据系统地区猜测或换汇|
|记账午饭48元、50元|要求给出一个明确金额，保留其他字段。此入口不支持批量处理|
|多个已识别的日期或时间、无效的标准日期或 HH:mm|要求确认日期或时间|
|陈述、比较价格、否定、条件、要求更正旧账|不能用补充字段生成可审批消费。已保存记录请在 Expense 手动修改|

只保留同一会话下一条回复所需的文字，切换会话、授权代际变化、跨日或无关回复会使补充失效。待核对写入、可继续的旧任务、历史记录页面及前台交接不套用该快捷路径。补齐后的文字按用户请求重新进入普通执行流程，沿用模型路由、权限和外传限制。未完成问答不跨进程恢复。复杂歧义、非标准日期或混合多笔交易仍可能需要重新说清一笔消费。没有扩展能自动通过审批的表达范围。

## 编辑与审批

[核对卡](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/ui/EntryEditorDialog.kt) 仍接受经验证的候选。若模型先提供了可核对但缺少金额或分类的候选，对应输入必须留空，不能接受模型代填。填写后可改金额、分类、日期、时间、标题和备注。币种、时区和账本版本不可编辑。审批前按编辑后的日期与金额在本机查重。已有记录可以跳过，另一笔真实消费必须重新审批。用户拒绝未编辑的候选后可在下一条消息纠正金额或类别，需经过新的核对和最终审批。已编辑的候选不自动重建。

草稿取消、重复提醒中停止和最终明确拒绝在单笔前台路径中返回 CANCELLED。聊天提示区分“已取消记账”和“已拒绝记账”。业务拒绝仍提示检查账本或重复记录，读取失败、复核失败、过期、系统拒绝不会变成用户批准。未知结果继续保留原核对屏障，不提示已记账。

## 用户看到的金额来自哪里

[ToolReceipts](../android/agent-core/src/main/kotlin/com/paos/agent/core/ToolReceipts.kt) 核对最终审批参数摘要、金额、币种、类别、日期、时间、时区、版本、对象和初始修订。只有已经核验的成功返回才提供给 [EntryFeedback](../android/agent-core/src/main/kotlin/com/paos/agent/core/autonomous/EntryFeedback.kt) 用于本机展示。举例，原候选 48 元，用户改成 45 元及交通，确认回执匹配后，回复为

> 已记账 CNY 45.00<br>
> 交通 · 2026-12-26 · PAOS Expense

示例为合成数据。日期显示账本中的实际日期。CNY、USD 两位小数，JPY 整数，不经过浮点运算。标题、备注、操作键、参数摘要和内部版本号不加入回复。四个展示字段为临时核验字段，不通过结构化读取证据序列化进检查点。正常聊天回复沿用本机加密历史，记账回复及编辑后字段不追加到下一轮模型对话历史。无需模型再总结。原有外传审批继续独立生效。

## 验证范围

- [EntryTest](../android/apps/expense/src/test/kotlin/com/paos/expense/EntryTest.kt) 和 [ReviewTest](../android/apps/expense/src/test/kotlin/com/paos/expense/ReviewTest.kt) 覆盖缺项、保留原日期与分类、明确更正、多金额、币种、否定和编辑后参数绑定。
- [ExpenseFeedbackTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/autonomous/ExpenseFeedbackTest.kt) 检查合成回执与候选不同时只展示回执、三种币种格式、拒绝与未知状态、临时字段不进检查点。这里的 JPY/USD 格式验证不代表外币真实模型验收。
- [EntryCardTest](../android/phone-agent/src/androidTest/kotlin/com/paos/phoneagent/EntryCardTest.kt) 的 missingFieldsBeforeModel 检查先问金额、币种和分类且没有启动助手执行或改变账本。card 使用 Compose、Binder 和 Room，模型回合为脚本。检查空字段禁止继续、取消与拒绝、修改后审批和回复、旧审批 ID、重复消费及丢回执。测试需独立模拟器、空闲试点和合成账本。先执行 missingFieldsBeforeModel，再执行 card，避免未知写入屏障污染前置条件。

[ExpenseRouteReplayTest.entryDecisions](../android/agent-core/src/test/kotlin/com/paos/agent/core/ExpenseRouteReplayTest.kt) 通过默认路由跑到真实运行时、审批绑定和操作账本。脚本提供模型回合，核对表单、授权决定、消费端点和存储均为测试替身。此用例与 14 道统计题分别计数。

## 主机首次结果

EntryTest 两项、ReviewTest 两项、ExpenseFeedbackTest 三项及 entryDecisions 一项均通过。entryDecisions 每种情形各用两轮脚本响应，不再调用模型总结。

|操作|审批次数|写入端点调用次数|最终断言|
|---|---:|---:|---|
|取消草稿|0|0|CANCELLED，说明未新增消费|
|拒绝最终审批|1|0|CANCELLED，说明已拒绝|
|编辑后确认|1|1|COMPLETED，原 48 元改为 45 元，类别改为交通，日期改为前一天，派发与回复均匹配|
|写入后丢回执|1|1|先保存带原键、原逻辑操作和未知状态的检查点。重建运行时后用只读证明核对并修复，连续恢复两次无新增模型调用、审批或派发|

测试中保留了内存操作账本和待核对摘要以模拟运行时重建。这个直接执行路径没有可重放计划，核对成功只证明原操作已提交。它不能证明重启手机、真实进程中断或 Room 持久化的实际行为。

执行结果、失败和未运行项以 [总报告](PAOS_0_8_4_REPORT.md) 为准。自动化交互不计入真人验收。

## 冻结后补做的表单测试

[EntryDialogHostTest](../scripts/entry-recovery-host/EntryDialogHostTest.kt) 在 API 34 Robolectric 中直接挂载生产 Compose 组件，注入合成待核对草稿，无网关写入能力。测试金额留空时禁用下一步、填写后可继续、取消以明确的取消信号退出、旧草稿的迟到回答不影响下一笔。把 48 改为 45、选择交通和改为前一天后，断言提交给下一阶段的字段及 EntryReview 校验。1/1 通过。此用例没有真人操作，没有验证跨进程审批后的落库。
