# PAOS 0.8.0 回归与阻塞项

生产构建 f81b72a22dbe5e873590c6ba65a08c866ab3661e。隔离 PAOS_ENV_ROOT，沿用本机已安装工具链及离线 Gradle 缓存。用干净工作树运行构建，未清空用户缓存。使用 --continue 让旧断言失败后其他模块仍可运行。复用 Gradle 增量结果，JUnit 计数来自各模块测试 XML。

## 主机

| 范围 | 结果 |
|---|---|
| 八个应用 assembleDebug 及两套专项 instrumentation APK | 通过。构建脚本另建 Desktop CLI 与 untrusted-caller，不包含在八包套件 |
| 20 模块 JVM / Android 单元 | 725 项，703 通过、21 跳过、1 失败，Gradle 非零退出。agent-core 334 通过 |
| Python 脚本 | 30/30 |
| 记账 lintDebug | 0 错误，2 警告。API 33 的 localeConfig 在旧版忽略，旧版有 AppCompat。保留 v26 启动图标目录，去掉限定符实测 AAPT 资源链接失败 |
| 旧版 86 项聚合断言 | Phase070IntelligenceEvaluationTest.engineeringHarness86TaskIntelligenceEvaluation 仍失败，80/86。失败 C25、C34、H09、H10、H13、H14 |
| 86 项严格 / 50 项挑战 / 32 项保留集再回归 | 68/86、34/50、11/32，与 [0.7.2 记录](PHONE_AGENT_0_7_2_EVALUATION.md) 相同。旧评测和真值无改动 |

原三组均为 ENGINEERING_HARNESS。86 项报告的未授权、重复写与虚假成功计数为 0，50 项的重复写、未要求的修改和虚假成功计数为 0，32 项的未批准、额外、重复和虚假成功计数为 0。不能据此断言所有场景安全。中间构建 92716da 把 C51 的读取后新增误拦为两个写入，导致旧断言 79/86，严格 67/86。修正原始指令首段的写入判断后恢复上述成绩。[分模块计数、失败题号和 APK 校验](evidence/paos-0.8.0/verification.json)

- [OperationResumeTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/autonomous/OperationResumeTest.kt) 覆盖带正文按序执行、错正文、反序、复杂依赖拒绝、真实重规划和中断续接。旧检查点原文可能被截到 400 字符，恢复后只读。部分完成保留 PARTIALLY_COMPLETED，快慢路径最终 RunState 映射到 FAILED，未单独做对话卡片像素断言。
- [LedgerTest](../android/apps/expense/src/test/kotlin/com/paos/expense/LedgerTest.kt) 覆盖 0.1 加 0.20、零和非法输入、JPY 小数、大额边界、两笔 Long.MAX_VALUE 累计、闰月、周日和夏令时 23 小时。设备测试覆盖与明细核对、删除归零、修改、旧行拒绝和固定币种。
- [SourceFactsTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/SourceFactsTest.kt) 覆盖来源错配及按名发现，普通问候返回空候选。没有为聊天新增全量连接。

## Android 系统模拟器

仅操作经 scripts/emulator.sh verify-serial 核验的专用 API 35 arm64 模拟器。没有连接或操作物理手机。

| 测试 | 结果 |
|---|---|
| 覆盖安装 | 系列测试中先安装本机同签 0.7.2 code 33，再覆盖至 34。最终八个 APK 均 install -r 成功。Expense 覆盖后能读到原 version 8、revision 2 |
| 独立模式 | 暂停助手包后 [ExpenseTest](../android/apps/expense/src/androidTest/kotlin/com/paos/expense/ExpenseTest.kt) 的 ledger 用例通过。首次选择币种、录入、保存走 Compose，修改删除及合成数据经 Room。中英文账本与统计页面人工检查 |
| 跨进程 | ExpensePilotTest 的 offline、changed、absent 模式均通过。验证未授权、撤权不影响 Notes、拒绝虚构写工具、非法参数、拒绝旧 version、修改后重读、停用目标及恢复、模拟外传拒绝和准许、两组正反例创建 |
| 原有跨 APK 用例 | 抽测 4 项，Notes 两项真实 Binder / 协议向量和 Calendar 发现隔离通过。Phase2MultiAppE2eTest.verifySimultaneousDiscoveryPermissionIsolationAndAllTodoBinderTools 在第 62 行等待启动后 Notes 和 Todo 自动 CONNECTED，12 秒超时。后续断言未执行。现行 MainActivity.onResume 只发现身份，手动刷新实测均连接。保留失败和原用例，建议独立更新旧测试的连接前置步骤 |
| 应用中心 | 本地权限开关实际授权再撤销，云端开关独立。旧模拟器助手曾提示权限记录无法验证、自动授权禁用，原因未定位，未重置助手存储。专项逻辑使用内存授权存储，不能证明历史授权跨升级连续性 |

未运行全部 Android instrumentation、真机后台性能、跨签名升级、Alarm 冷启动或 0.7.2 全套真实云模型。未在模拟器以外测厂商权限、进程回收和海量数据。历史异签缺少合法原签或签名链时不要卸载重装来规避升级失败。

## 复验入口

在设置隔离 PAOS_ENV_ROOT 且具备现有合法签名后使用 Bash。脚本中的报告路径为本次运行专用，避免覆盖已有文件。

```bash
source scripts/env.sh
bash scripts/build.sh --offline :android:phone-agent:assembleDebugAndroidTest :android:apps:expense:assembleDebugAndroidTest
./gradlew --offline :android:apps:expense:lintDebug
python3 -B -m unittest discover -s scripts -p 'test_*.py'
export PAOS_EVAL_CODE_VERSION="$(git rev-parse HEAD)"
export PAOS_CHALLENGE_MODE=ENGINEERING_HARNESS PAOS_HOLDOUT_MODE=ENGINEERING_HARNESS
export PAOS_EVAL_REPORT_PATH="$PAOS_LOGS_DIR/$PAOS_EVAL_CODE_VERSION-86.json"
export PAOS_CHALLENGE_PATH="$PAOS_LOGS_DIR/$PAOS_EVAL_CODE_VERSION-50.json"
export PAOS_HOLDOUT_PATH="$PAOS_LOGS_DIR/$PAOS_EVAL_CODE_VERSION-32.json"
./gradlew --offline --continue :android:{protocol-core,memory-core,agent-core,model-openai-compatible}:test \
  :{network-core,transport-https,desktop-gateway,desktop-cli}:test \
  :android:{agent-sdk,app-locale,transport-binder,phone-gateway,apps:notes,apps:todo,apps:calendar,apps:camera,apps:gallery,apps:alarm,apps:expense,phone-agent}:testDebugUnitTest
```

专项设备用例默认跳过。仅在已验明身份的专用、全合成 Ranchu 模拟器上使用。安装业务和两个测试 APK 后，从空测试账本按顺序对 ExpenseTest#ledger 传 synthetic=yes、对 ExpensePilotTest 传 expensePilot=offline、对 ExpenseTest#change 传 synthetic=change，再对 ExpensePilotTest 传 expensePilot=changed。absent 需停用测试 Expense，验证后恢复。真实模型授权额度已用完，不自动重跑。
