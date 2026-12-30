# PAOS 记账 0.1.0

个人单币种支出账本。首次打开选择 CNY、USD 或 JPY，同时固定当时的系统时区。币种选定后即固定，包括删光记录以后。设置页可核对币种和时区、切换简体中文、English 或跟随系统。应用不申请网络权限，无需助手或模型。

## 使用

- **账本** 顶部的本月、今天、本周显示整个账本的累计。点“记一笔”，输入金额，默认当前时间、餐饮，直接保存即可。可选填标题和备注。点已有记录查看、修改或确认删除。
- **筛选** 默认本月，支持类别、今天、本周、本月和含首尾的起止日期。范围内合计和笔数随筛选变化。每页 30 笔，先按消费时间降序，再按 ID 降序。数据变更后回第一页。
- **统计** 沿用筛选范围。分类按金额排列，占比四舍五入至一位小数，可能不刚好相加为 100%。每日趋势只显示有支出的日期，最长条为该区间单日最高支出。

## 计算与存储

[Ledger.kt](../android/apps/expense/src/main/kotlin/com/paos/expense/Ledger.kt) 使用 Room 私有数据库。每笔有 UUID、正整数最小货币单位、类别、发生时间、标题、备注、创建和更新时间及从 1 起的 revision。CNY/USD 最多两位小数，JPY 仅整数。拒绝零、负数、指数、超精度和超过 Long.MAX_VALUE 最小单位的单笔金额。BigInteger 累加，BigDecimal 格式化，浮点仅用于绘制进度条。统计读取金额、类别、时间投影，内存随匹配记录数增长，尚未测大账本上限。

时间存储为 Unix 毫秒。账本当地周一开始一周，区间使用起始日零点至结束日次日零点的半开区间。手输时间使用 YYYY-MM-DD HH:mm，夏令时缺失或重复的民用时间不允许新录入，未编辑时间保留原瞬间。修改和删除在事务中核对原行，冲突则拒绝，成功变更递增账本 version。固定时区不随旅行切换。

## 只读接口

[实现与 Schema](../android/apps/expense/src/main/kotlin/com/paos/expense/ExpenseAgentService.kt) · com.paos.expense · paos.expense · AAP 0.1 · expense.read · PRIVATE_CONTENT。未设币种会拒绝查询。没有记账、导入、执行 SQL 或通用编辑入口。

| 方法 | 输入 | 关键结果 |
|---|---|---|
| expense.list | 范围、类别、limit 1–50 默认 20、offset 默认 0 | items 含 id、amount、category、spentAt、title、revision，另有 offset、hasMore |
| expense.get | list 返回的完整 UUID | 指定记录、备注、创建和更新时间及精确来源 |
| expense.summary | 范围和可选类别 | 全匹配集 total、count、categories 含类别、合计和百分比 |

范围省略时查全部。period 取 today、week、lastWeek、month、all，或同时指定 from 与 to，禁止混用。稳定分类 ID 为 food、transport、shopping、entertainment、housing、daily、other。各方法都返回 currency、unit=major、timeZone、version。金额为主币种十进制字符串，例如 CNY 的 7.50 表示七元五角。翻页及关联查询建议回传 version，变化时拒绝旧快照，需重新查询。列表页不能作为汇总写入依据。精确统计或单笔的 sourceFact 不含用户备注和标题。

本地读取、传入模型、在目标应用新增数据分别受控。拒绝外传后模型不能用读取结果继续推理。已授权的输出可能含私人标题和备注，审批时应检查数据范围。撤权不会删除已经由用户批准写入其他应用的内容。
