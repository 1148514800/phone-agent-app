# PAOS 记账 0.1.2

默认套件只开放原有三项读取。自然语言记账处于[隔离试点](PAOS_0_8_2_EXPENSE.md)，日常记账请在应用内手动保存。升级保留账本、币种、时区和版本。新增本机幂等回执不随备份导出。

个人单币种支出账本。首次打开选择 CNY、USD 或 JPY，同时固定当时的系统时区。币种选定后即固定，包括删光记录以后。设置页可核对币种和时区、切换简体中文、English 或跟随系统。应用不申请网络权限，无需助手或模型。

## 使用

- **账本** 顶部的本月、今天、本周显示整个账本的累计。点“记一笔”，金额框会自动获得焦点。选择分类图标，默认当前时间、餐饮，直接保存即可。可选填标题和备注。点已有记录查看、修改或确认删除。
- **筛选** 默认本月，支持类别、今天、本周、本月和含首尾的起止日期。范围内合计和笔数随筛选变化。每页 30 笔，先按消费时间降序，再按 ID 降序。数据变更后回第一页。
- **统计** 沿用筛选范围。分类按金额排列，占比四舍五入至一位小数，可能不刚好相加为 100%。每日趋势只显示有支出的日期，最长条为该区间单日最高支出。

## 备份与恢复

在设置中选“导出账本”，用系统文件选择器选择可信的本地位置。**JSON 是明文，含私人金额、标题和备注**。不要把它放在共享文件夹中。系统选择器中的第三方存储提供方可能同步文件。核对导出成功后再保管副本。

在首次设置页或设置中选“从备份恢复”。选择原始导出文件，核对预览里的币种、时区和笔数后确认。已有记录时不能恢复或合并。已有空账本必须与备份币种和时区一致。不要为了导入而删除原有账本。仅接受本应用导出的原始格式，勿修改、排版或重新保存 JSON。上限为 16 MiB。详见[数据安全与实测](PAOS_0_8_1_EXPENSE.md)。

## 计算与存储

[Ledger.kt](../android/apps/expense/src/main/kotlin/com/paos/expense/Ledger.kt) 使用 Room 私有数据库。每笔有 UUID、正整数最小货币单位、类别、发生时间、标题、备注、创建和更新时间及从 1 起的 revision。CNY/USD 最多两位小数，JPY 仅整数。拒绝零、负数、指数、超精度和超过 Long.MAX_VALUE 最小单位的单笔金额。BigInteger 累加，BigDecimal 格式化，浮点仅用于绘制进度条。统计读取金额、类别、时间投影，内存随匹配记录数增长，已测 10,000 条合成记录，未测容量上限。

时间存储为 Unix 毫秒。账本当地周一开始一周，区间使用起始日零点至结束日次日零点的半开区间。手输时间使用 YYYY-MM-DD HH:mm，夏令时缺失或重复的民用时间不允许新录入，未编辑时间保留原瞬间。修改和删除在事务中核对原行，冲突则拒绝，成功变更递增账本 version。固定时区不随旅行切换。

## 只读接口

[实现与 Schema](../android/apps/expense/src/main/kotlin/com/paos/expense/ExpenseAgentService.kt) · com.paos.expense · paos.expense · AAP 0.1 · expense.read · PRIVATE_CONTENT。未设币种会拒绝查询。没有记账、导入、执行 SQL 或通用编辑入口。

| 方法 | 输入 | 关键结果 |
|---|---|---|
| expense.list | 范围、类别、limit 1–50 默认 20、offset 默认 0 | items 含 id、amount、category、spentAt、title、revision，另有 offset、hasMore |
| expense.get | list 返回的完整 UUID | 指定记录、备注、创建和更新时间及精确来源 |
| expense.summary | 范围和可选类别 | 全匹配集 total、count、categories 含类别、笔数、合计和百分比 |

范围省略时查全部。period 取 today、yesterday、week、lastWeek、month、all，或同时指定 from 与 to，禁止混用。稳定分类 ID 为 food、transport、shopping、entertainment、housing、daily、other。各方法都返回 currency、unit=major、timeZone、version。金额为主币种十进制字符串，例如 CNY 的 7.50 表示七元五角。翻页及关联查询建议回传 version，变化时拒绝旧快照，需重新查询。列表页不能作为汇总写入依据。精确统计或单笔的 sourceFact 不含用户备注和标题。

本地读取、传入模型、在目标应用新增数据分别受控。拒绝外传后模型不能用读取结果继续推理。已授权的输出可能含私人标题和备注，审批时应检查数据范围。撤权不会删除已经由用户批准写入其他应用的内容。
