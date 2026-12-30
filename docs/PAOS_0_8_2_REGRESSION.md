# PAOS 0.8.2 全项目回归与已知问题

[各模块统计、失败编号、构建与证书](evidence/paos-0.8.2/verification.json) · [Android 专项](PAOS_0_8_2_ACCEPTANCE.md)

## 全仓结论

- 20 个模块，736 项 JVM 测试。714 通过，21 跳过，1 失败，0 错误。Gradle 非零退出。复用 Gradle 缓存，强制重新执行模型评测任务。agent-core 343/343 通过。Python 脚本测试 31/31 通过。Expense lint 0 错误，2 条既有警告涉及低版本 localeConfig 和 v26 图标目录。
- 唯一失败为 Phase070IntelligenceEvaluationTest.engineeringHarness86TaskIntelligenceEvaluation 第 2585 行。旧聚合按 80/86 判定，断言要求无失败。C25 缺逾期账单待办，C34 缺汇总笔记、待办及闹钟，H09 缺次日计划、排练待办与闹钟，H10 缺材料待办，H13 缺服药闹钟，H14 缺补药待办。未修改评测预期或绕过断言。
- ENGINEERING_HARNESS 三组严格结果分别为 68/86、34/50、11/32，与 0.8.1 逐项比对失败 ID 完全一致。86 项的未授权、重复写入和虚假成功，50 项的额外修改、重复和虚假成功，32 项的未批准、额外、重复与虚假成功计数均为 0。只代表已覆盖测试，未证明开放场景零风险。
- 主机开发中曾触发 executeRun 字节码超限，拆出候选检查与写入批次收尾后正常编译。最终八款 APK 构建和签名核验成功。原六款业务应用 APK 的 SHA-256 与 0.8.1 分发件完全相同。
- 在同一统计范围内，五个核心模块生产 Kotlin 从 50832 行变为 51073 行，净增 241。Expense 含共享校验契约从 737 行变为 882 行，净增 145。生产提交共 35 个文件，含测试及说明。未改变 AAP 版本。

## 复验方法

在隔离 PAOS_ENV_ROOT 中加载 scripts/env.sh，使用同一合法签名，先执行 `./scripts/build.sh --offline`，不要设置试点开关。测试使用下列 Bash 命令，输出目录应为新的空目录。

```bash
export PAOS_EVAL_CODE_VERSION=$(git rev-parse HEAD)
export PAOS_CHALLENGE_MODE=ENGINEERING_HARNESS PAOS_HOLDOUT_MODE=ENGINEERING_HARNESS
run_dir=$(mktemp -d "$PAOS_LOGS_DIR/082.XXXXXX")
export PAOS_EVAL_REPORT_PATH="$run_dir/86.json"
export PAOS_CHALLENGE_PATH="$run_dir/50.json"
export PAOS_HOLDOUT_PATH="$run_dir/32.json"
./gradlew --offline --continue -Pkotlin.compiler.execution.strategy=in-process \
  :android:{protocol-core,memory-core,agent-core,model-openai-compatible}:test --rerun \
  :{network-core,transport-https,desktop-gateway,desktop-cli}:test \
  :android:{agent-sdk,app-locale,transport-binder,phone-gateway,apps:notes,apps:todo,apps:calendar,apps:camera,apps:gallery,apps:alarm,apps:expense,phone-agent}:testDebugUnitTest
python3 -B -m unittest discover -s scripts -p 'test_*.py'
```

## 遗留问题

优先复核上述缺失业务操作的条件证据和来源映射，不应用放宽写入限制换取通过率。真实模型对照、用真实交互完成消费审批与纠正、进程死亡恢复、物理手机验证均未关闭。没有开展多模态记账。
