# 真实模型对照准备与阻塞记录

**REAL_CLOUD_LLM 为 BLOCKED。** 开发前仅核对 PAOS_BENCH_BASE_URL、PAOS_BENCH_MODEL_ID 和 PAOS_BENCH_API_KEY 是否已配置。当前会话、当前用户与机器级配置均缺少这些指定值。没有查找无关配置、读取私人内容、开通服务或发出付费请求。没有取得真实本地模型的对照结果。

真实模型完成率、模型名称与版本、调用次数、首次失败、重复稳定性、实际 Token usage、服务端耗时和总耗时均无数据。结合独立挑战首测，当前没有可验证的模型智能提升结论。工程替身使用的调用次数与字节量仅用于软件回归。上线前优先在同一真实模型上核对多来源资料补查、条件和替代分支、同应用多目标、陌生能力、任务继续及部分结果反馈。

## 已授权环境中的最短复跑路径

1. 用现有安全注入方式将上述三个值提供给独立的 PowerShell 会话。使用经授权且预算足够的 OpenAI Compatible 端点。不要把密钥放到命令行、仓库、输出文件或日志中。
2. 准备 56931675 与 3c39af88 的干净工作树。在基线的测试目录中补入候选的 Holdout072Cases.kt 和 Phase072HoldoutTest.kt，两版业务代码和提示词各保持原样。两端使用相同 JDK 17、Gradle 8.9、签名、时区、当日日期、权限、业务种子、执行预算和部署模型。只用这三组测试自带合成数据。真实模式会调用模型，开始前按已获授权的总预算选择套件，避免无意间触发其余付费测试。
3. 在每个工作树的根目录分别运行下面的指令。将版本变量改为相应版本。输出目录应为新的本地私有目录，已有输出不要覆盖。若模型提供方有独立的部署版本号，请一同保留。若预算仅能支持单套，可只指定对应的测试类方法。

```powershell
$env:PAOS_EVAL_CODE_VERSION = "v0.7.2"
$dir = Join-Path $env:TEMP ("paos-bench-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $dir | Out-Null
$env:PAOS_EVAL_REPORT_PATH = Join-Path $dir "original.json"
$env:PAOS_CHALLENGE_MODE = "REAL_CLOUD_LLM"
$env:PAOS_CHALLENGE_SEED = "17402"
$env:PAOS_CHALLENGE_PATH = Join-Path $dir "challenge.jsonl"
$env:PAOS_HOLDOUT_MODE = "REAL_CLOUD_LLM"
$env:PAOS_HOLDOUT_SEED = "67212"
$env:PAOS_HOLDOUT_PATH = Join-Path $dir "holdout.jsonl"
python -B scripts/verify_signing.py
if ($LASTEXITCODE -ne 0) { throw "Signing verification failed" }
gradle --offline --max-workers=2 :android:model-openai-compatible:test --rerun `
  --tests "*.Phase070IntelligenceEvaluationTest.realCloudLlm86TaskIntelligenceEvaluation" `
  --tests "*.Phase071ChallengeTest.heldOut" `
  --tests "*.Phase072HoldoutTest.frozen"
```

Gradle 的 offline 只约束依赖解析。要核实是否实际执行，检查三个新文件的执行模式、模型、日期、题数、调用状态和返回 usage，不能仅依据编译退出码。对照使用 scripts/compare_intelligence.py 的三个位置参数，以及 scripts/challenge_comparison.py、scripts/holdout_072.py 的两份输入和 --out 参数。只有提供方实际返回的 usage 可以计入 Token。不要将脚本模型的结果加入这些文件。
