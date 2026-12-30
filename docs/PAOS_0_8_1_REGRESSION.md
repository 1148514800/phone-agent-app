# PAOS 0.8.1 全项目回归

基线 53555831e776ace9d4aa97280b19604137a54bef。隔离 PAOS_ENV_ROOT，干净工作树 4789d57 构建。补测提交 42824d0 只变更两个测试文件。生产 APK 不变。[各模块 XML 汇总、评测失败题号和逐包校验](evidence/paos-0.8.1/verification.json)

| 检查项 | 实际结果 |
|---|---|
| scripts/build.sh 与签名预检、构建后核对 | 八个 assembleDebug 成功，Desktop CLI、untrusted-caller 另建，未装入套件。两套专项 AndroidTest APK 编译成功 |
| 全仓 20 模块离线 Gradle | **非零退出**。构建提交 729 项，707 通过、21 跳过、1 失败。增加同名对象测试后 730 项，708 通过、21 跳过、1 失败。agent-core 最终 339/339 |
| 旧 86 项工程聚合断言 | Phase070IntelligenceEvaluationTest.engineeringHarness86TaskIntelligenceEvaluation 第 2585 行失败，80/86。C25、C34、H09、H10、H13、H14，与基线一致 |
| ENGINEERING_HARNESS 三套严格口径 | 68/86、34/50、11/32，均与 0.8.0 一致。没有调整真值。86 项未授权、重复写和虚假成功，50 项额外修改、重复写和虚假成功，32 项未批准、额外、重复和虚假成功各为 0 |
| 脚本、Expense lintDebug | Python 31/31。lint 0 错误，2 警告，旧 API 忽略 localeConfig 和 v26 图标目录限定符 |

JVM 命令使用离线增量缓存和 --continue，统计取各模块 XML。再次补测时复用了已存在的输出文件，50、32 两套报告触发 FileAlreadyExistsException，连同旧断言共 3 项失败。换用独立的补测提交输出路径后重跑，恢复为上述 1 项失败，未删除旧报告。复跑时为每个提交创建独立输出目录。

```bash
source scripts/env.sh
run_dir="$(mktemp -d "$PAOS_LOGS_DIR/081.XXXXXX")"
export PAOS_EVAL_CODE_VERSION="$(git rev-parse HEAD)"
export PAOS_CHALLENGE_MODE=ENGINEERING_HARNESS PAOS_HOLDOUT_MODE=ENGINEERING_HARNESS
export PAOS_EVAL_REPORT_PATH="$run_dir/86.json" PAOS_CHALLENGE_PATH="$run_dir/50.json" PAOS_HOLDOUT_PATH="$run_dir/32.json"
./gradlew --offline --continue --console=plain \
  :android:{protocol-core,memory-core,agent-core,model-openai-compatible}:test \
  :{network-core,transport-https,desktop-gateway,desktop-cli}:test \
  :android:{agent-sdk,app-locale,transport-binder,phone-gateway,apps:notes,apps:todo,apps:calendar,apps:camera,apps:gallery,apps:alarm,apps:expense,phone-agent}:testDebugUnitTest
```

## Android API 35

只使用项目脚本校验名称、路径和序列号的专用 arm64 AVD。历史环境测试旧提示与 Binder，独立合成环境验证同签升级和真实模型，另一空白环境验证 10,000 笔恢复。专项测试并非全量 connectedAndroidTest。

- 组合运行 8/8。包括 ExpensePilotTest 离线、Phase383AuthorityRecoveryE2eTest 三项、PhoneAgentE2eBinderTest 两项、Phase33CalendarAndTriAppE2eTest 权限外传隔离及 Phase2MultiAppE2eTest 的 Binder 全工具测试。另跑审批期间跨进程改账、旧新版本升级两个阶段和规模测试均通过。
- Phase2 旧前置等待启动时两个服务自动连接，与当前只建立候选目录不符。两个测试仅增加对 Notes 和 Todo 的 ensureApps，生产启动逻辑不变，审批、对象、幂等和隐私断言原样保留。历史环境的 TodoUiComposeTest 准备流程曾在 5 秒内未满足条件，后经 Todo 界面手动补齐所需的合成待办。Binder 用例使用该前置数据通过。该独立 UI 超时仍未解决。
- 另跑 Phase2 的 verifyMockHttpCrossAppCollaborationAndPerAppPrivacyIsolation 仍失败。已通过连接和两次审批，在第 284 行等待指定模拟模型文案 “Scenario A complete” 超时 10 秒。独立核查实际数据库存在 Phase2_Todo_From_Notes_1 和 _2。未证实最终聊天状态，后续 B–E 未执行，未用数据库结果代替测试通过。
- [真实模型](PAOS_0_8_1_ACCEPTANCE.md) 50 次调用均计入预算。测试运行器正常结束不代表业务均成功。[独立记账与大账本](PAOS_0_8_1_EXPENSE.md) 和 [同签升级](PAOS_0_8_1_PERMISSIONS.md) 分列。手机、历史异签、Alarm 冷启动和真机性能没有新增通过证据。
