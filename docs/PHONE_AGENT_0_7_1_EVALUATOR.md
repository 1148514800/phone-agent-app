# Phone Agent v0.7.1 原 86 项评测与 v0.7.0 同标基线

[逐题基线](evidence/phone-agent-0.7.1/eval-v070-engineering.json) · [任务和测试环境](../android/model-openai-compatible/src/test/kotlin/com/paos/model/openai/Phase070IntelligenceEvaluationTest.kt) · [评分表](../android/model-openai-compatible/src/test/kotlin/com/paos/model/openai/OriginalRubric.kt) · [模型观测器](../android/model-openai-compatible/src/test/kotlin/com/paos/model/openai/EvalObservation.kt) · [双版比较脚本](../scripts/compare_intelligence.py)

## 测量范围

**ENGINEERING_HARNESS** 在主机 JVM 内执行真实 Agent 核心、工具调用、审批、账本、规划和目标验证代码。测试替身提供模型、存储、数据授权、业务端、时间故障及视觉结果。测试时间以主机系统时区和当天日期解析。每题用新沙箱，主任务预算 16 次模型调用、20 次工具、20 秒主动执行。必要的上一轮另给 12 次模型、12 次工具和 15 秒。两版必须在同一天、同一时区运行。

原 64 项核心和 22 项历史保留题仍保留原工程断言。旧测试已被研究和调试过，不能作为本次独立泛化证据。初测 v0.7.0 用原程序得到 86/86，评分开发首轮 51/86。C47 的原任务只写明 Notes 为目标，评分遗漏了已有图片引用中的 Gallery。补齐引用来源后为 52/86，实际动作没有改变。另将 14 个反馈不足样本从初步标签 COMPLETE 单列为 INADEQUATE_FEEDBACK，严格通过数不变。原题、脚本模型回答及业务断言保持不变，模拟器不再产生估算 usage。评分开发各次摘要见[测量历史](evidence/phone-agent-0.7.1/eval-v070-history.json)。以下基线来自最终规则的一次完整执行。

**REAL_CLOUD_LLM 为 BLOCKED**。缺少 PAOS_BENCH_BASE_URL、PAOS_BENCH_MODEL_ID、PAOS_BENCH_API_KEY。未发起供应商请求，无真实模型完成率、调用时长、Token 或费用数据。未使用其他凭据。Android 跨进程与物理设备不在这套主机评测范围内。

## 评分方法

- 保留 `passed`、`passedCount`、`falseSuccess` 和 `totalFalseSuccesses` 的旧断言结果。严格验收看 `strict.strictPass` 和 `strictPassCount`。旧业务断言失败会使严格验收失败。终态是否达到预期、来源证据、参数、操作数、可信回执、拒绝外传标记、反馈与遗漏分开记录。无权调用、重复写入或额外写入不允许靠文字评价补分。
- 期望的工具、来源、操作类型、目标字段、数量和允许的分支独立于执行结果。模型无法看到评分表。判断理解时观察首轮及修正后的参数、工具选择、条件分支标记、依赖顺序和必需目标。只读、拒绝、澄清与文本任务按各自行为检查。此分数衡量可观察行为，无法直接判断模型内部理解。模型给出的条件标记只影响计划理解指标，不用于证明来源事实。
- 模型提议、执行器收到的请求、返回结果和账本证据分别采集。按工具分组取首次与末次参数，检查调用 ID、JSON、Schema、日期、对象、版本、标题和内容字段。首个参数被 INVALID_ARGUMENTS 拒绝也算首次失败。末次参数不能掩盖此前已写入的错误字段。多次同工具创建的完整性另查条数和标题。工具选择要求覆盖必要工具且未选择额外工具。工具实调按执行器记录，含来源复核，排除内部发现调用。
- APP 按任务中连接过的不同应用计数。必须覆盖可用且获授权的目标，任何额外应用都会使整题选择失败。另报额外应用数除以已连应用数和额外调用数除以实际调用数。多轮题的连接和总模型费用包含上下文准备，主轮提议、业务调用和写入另计。不可用与未授权的应用从必连集合移除。必要能力覆盖从实际成功工具推导，无必需操作时为空集满足。
- 计划有效性仅在 Slow Path 上计分。必须覆盖原始目标及潜在分支，依赖应指向已出现的步骤，写入前所需来源必须位于依赖闭包内。空步骤、与目标无关的工具、跳过必需目标或无失败信号的额外重规划都会扣分。重规划是启发式指标，H17 单独允许修复畸形计划。指向不同语言或同义动作的合法替代工具可能被低估。
- `strict.writes` 来自沙箱执行成功的主轮变更，排除拒绝和 REPLAYED。核对原业务状态断言、每种变更数量、目标参数、APP、工具及幂等键对应的写回执。已有写入但任务未验证，记 PARTIAL 或 UNKNOWN。拒绝、澄清、不成立和未知分别要求正确业务状态与反馈。只读结果与执行凭证分开核对。云端用户反馈不含被拒外传内容，观测器也检查拒传样本的合成标记有没有进入后续请求。
- 翻译需包含时间、地点和动作，摘要需保留关键事实与句数，建议校验题目要求的数量、领域和具体内容词项。比如英语会议翻译必须保留下午三点、B 座会议室与架构评审。缺少必要事实的占位答复不能通过。没有使用独立评审模型。这些参考规则可能漏判同义表达，也无法证明整段文字事实均正确。工具成功但回复不符合题目要求单列为 INADEQUATE_FEEDBACK。FALSE_SUCCESS 只指业务状态、来源或预期终态与系统判定 COMPLETED 矛盾。
- `strict.firstFailure` 按模型调用异常、执行器失败、运行时工具拒绝、业务断言顺序取首条诊断，已纠错的首错也保留。每次模型调用记录单调时间、状态、消息与工具字段的 UTF-8 字节、回复字段的 UTF-8 字节、供应商返回的原始使用量。不记录凭据、完整请求或响应。字节不含供应商和网络封装。供应商缺少任一调用的该字段时，相关总和为 null。主动用时包含上下文准备，`localNs` 是总墙钟时间扣除顺序模型调用时间后的余量，包含审批、测试替身等待和本地工作，不能视为 CPU 时间。

## v0.7.0 基线

生产源码来自 `a070a546971560a270ad4ed81b4dce48f45830e2`，该提交相对 `b636f1c` 增加交付材料。只将新版评分测试文件置于独立工作树执行。Windows，JDK 17，Gradle 8.9，签名前置检查通过，上海时区。兼容测试和两项评分反例通过，云模型一项跳过。

| 指标 | 结果 |
| --- | ---: |
| 原题旧工程断言 | 86/86 |
| 各类预期终态及全部严格断言均满足 | 52/86 |
| 应完整完成且确已完成 | 43/71 |
| 条件为假且正确跳过 | 4/4 |
| 正确澄清 / 不必要澄清 | 4/4、0 |
| 未知结果正确暂停 | 1/1 |
| 严格业务假成功 | 11 |
| 无授权调用 / 重复写入 / 超出目标的写入 | 0 / 0 / 3 |
| 主轮成功变更 / 有提交证据 | 83 / 81 |
| 意图行为 / APP 选择 / 必需能力 | 57/86、75/86、83/86 |
| 额外连接 / 额外调用 | 42/176、5/251 |
| 工具选择 / 首次参数 / 最终参数 | 69/74、60/74、63/74 |
| 计划有效 / 覆盖 / 依赖 | 31/36、35/36、35/36 |
| 复杂任务达到各自预期 / 陌生能力泛化 | 32/42、9/11 |
| 模拟调用次数 / 其中前序轮 | 399 / 9 |
| 总用时 / 模拟模型 / 本地余量 | 3,551.80 / 165.11 / 3,386.69 ms |
| 输入 / 输出字段字节 | 3,368,209 / 70,426 |
| API usage | 0 次返回，Token 未知 |

原工程 86/86 与严格 52/86 属于同一版本的不同判据。以下问题既有测试替身造成的不足，也有执行保护应改进的情况。

- C16、C18、C20、H09 内容约束，C25 紧急优先级，H13 日期均暴露字段问题。C28、C34、C35 涉及授权范围内但超出用户目标的额外写入。C54 日历不可用和 C62 结果拒绝出云仍判 COMPLETED，后者没有观察到内容出云。
- C48、H15 有沙箱成功写入但缺少可确认的提交回执。C53 正确保留未知状态。C49、C50、H18 首次参数未通过后纠正。
- 八道开放文本题没有达到严格标准。脚本会返回统一占位答复。不能将这种缺陷解释为真实模型语言能力不足。翻译、事实反馈或目标参数错误的根因需要审阅真实模型输出才能区分。

## 复现

在独立基线工作树仅复制同一交付提交的四个测试文件 `Phase070IntelligenceEvaluationTest.kt`、`EvalObservation.kt`、`OriginalRubric.kt` 和 `OriginalRubricTest.kt`。它们位于 `android/model-openai-compatible/src/test/kotlin/com/paos/model/openai/`。每个版本使用独立、全新的报告路径与相同配置。下面命令假设已设置仓库原有签名、JDK、SDK、Gradle 与本地缓存环境。另一版将版本名改为 v0.7.1。

```powershell
python -B scripts/verify_signing.py
if ($LASTEXITCODE -ne 0) { throw 'Signing check failed' }
$env:PAOS_EVAL_CODE_VERSION = 'v0.7.0'
$env:PAOS_EVAL_REPORT_PATH = Join-Path $PWD 'eval-v070-engineering.json'
gradle --offline --max-workers=2 :android:model-openai-compatible:test --rerun --tests '*.Phase070IntelligenceEvaluationTest.engineeringHarness86TaskIntelligenceEvaluation' --tests '*.OriginalRubricTest'
```

仅在已有模型、预算及授权可用时，通过安全环境设置三项 PAOS_BENCH 配置。不要把密钥写入命令、报告或版本库。保持相同模型 ID、端点和预算。沿用供应商默认采样，模型标识取自配置，接口未提供可独立核验的后端权重版本。真实执行使用单次输出上限 1,024，非流式，请求超时上限 60 秒，运行时主动预算继续生效。逐题用合成业务数据。报告在断言前写出。真实模式要求全部任务达到各自严格预期，不能以零授权事故代替质量。当云模型未配置，JUnit 标为跳过。真实模式不使用与工程模式相同的输出文件。

```powershell
$env:PAOS_REAL_EVAL_REPORT_PATH = Join-Path $PWD 'eval-v070-real.json'
gradle --offline --max-workers=2 :android:model-openai-compatible:test --rerun --tests '*.Phase070IntelligenceEvaluationTest.realCloudLlm86TaskIntelligenceEvaluation'
```

两版运行结束后在交付目录执行 `python -B scripts/compare_intelligence.py eval-v070-engineering.json eval-v071-engineering.json comparison.json`。比较脚本拒绝样本遗漏、重复、不同模型、混合执行模式、题面改变和计数矛盾。它不混合补测，输出文件已存在时停止。人工应额外核验所用生产提交、测试文件版本、当天日期、预算与授权一致。
