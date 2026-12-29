# Phone Agent v0.7.1 并行执行安全回归

## 复现

在 `a070a54` 的独立工作树中用两个本地应用的合成只读工具执行测试。计数器在 `AgentToolExecutor.executeTool` 内递增，并与模型实际收到的消息、运行时记录对照。没有读取用户内容。

| 模型请求 | v0.7.0 实际进入执行器 | v0.7.1 实际进入执行器 |
| --- | --- | --- |
| 空白参数的日历读取 | 无 | 无 |
| 同一空白请求和合法待办读取 | 日历与待办两次，日历仍记为 INVALID_ARGUMENTS | 仅待办一次，日历记为 INVALID_ARGUMENTS |
| 同轮两个相同调用 ID | 无，整批拒绝 | 无，整批拒绝 |

首次探针 2 项失败。空白参数在并行路径被改写为 `{}`，先执行后报错。另一项探针假定重复 ID 会保留一条逐工具记录，实际旧版已由批次门禁提前整批拒绝，探针取记录报 NoSuchElementException。现断言运行失败、INVALID_TOOL_CALL_BATCH 和实际派发零次，保留原行为。首次修复构建中断。恢复后的两项探针及三模块回归通过，扩展到 11 项也通过。追加跨提示撤权测试后一次编译因状态快照参数不匹配失败，改用命名参数后重新执行全部三模块。

## 统一执行与披露

- 同轮 2 至 4 个任务范围内的纯读调用，且本地 Binder 授权域不重复，才可能预取。交接等待、发现请求、读写混合、未注册、跨轮重用 ID、无效参数、超出配额等情形不启用并发。无效批次内的合法独立调用仍可按原串行规则执行。同一回合空白或重复调用 ID 先拒绝整个回合。
- 串行和并行使用相同的 JSON 对象解析、PendingRead 和 SecureToolExecutor。预取先以已注册 Schema 筛选，派发前仍核对实时定义、签名身份、业务授权、实例代际、活跃时限和参数。预取没有用户交互，云端授权提示、事件、记录、输出发布均在父协程按模型顺序处理。读失败不会触发写入或自动重放。
- 所有子调用有独立的结果槽，派发前预留预算。先退出时，对已经成功返回但未通过披露流程的读取记录 READ_RETURNED_UNUSED，对中断执行记录 READ_INTERRUPTED，对尚未进入执行阶段的记录 NOT_DISPATCHED。前两者均不能作成功证据。工具预算计数表示保留的请求数，远端是否真正收到请求应按派发或应用端记录审计。
- 调用完成后复核授权和定义。网关附带进程内的本次连接对象核对函数。相同签名、同代际的重新连接也不能证明旧回执仍可用。此函数只在任务内有效，未放入模型输入、操作账本、检查点或 AAP 协议。云端授权等待后再次查验，对已纳入上下文的读结果还在本地模型使用前或云端请求门禁内复核。失败时撤掉已接受读记录的证据字段，不回滚写入。
- 这里复核本地授权、描述和网关连接，不增加读取完整业务内容的轮询。读取结果不能保证远端对象永不更新，依赖时效的写入仍需来源核对、审批及版本检查。并行限制的依据是不同授权域和已经具备完整参数的单轮只读工具，不能判定任意自然语言依赖。未引入新的常驻服务或独立连接池。

## 验证范围

[ParallelReadSafetyTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/ParallelReadSafetyTest.kt) 包含空白、非对象与无效 JSON、Schema、同轮与跨轮重复 ID、调用限制及任务范围、一项实际失败、撤权、代际/定义漂移、断连、取消、超时迟到、外传拒绝、授权弹窗期间撤权与前一应用失效。用另一次调用验证迟到返回没有复用。原有 Phase070AgentIntelligenceTest 检查不同应用的读取重叠和结果顺序。

[PhoneGatewayTest](../android/phone-gateway/src/test/kotlin/com/paos/gateway/PhoneGatewayTest.kt) 追加同代际断开重连测试。网关使用内存 AAP 和合成服务，测试不代表 Android 跨进程 Binder 的真机表现。未操作物理手机。

```powershell
python -B scripts/verify_signing.py
if ($LASTEXITCODE -ne 0) { throw "Signing verification failed" }
gradle.bat --offline --max-workers=2 --build-cache "-Pkotlin.compiler.execution.strategy=in-process" --continue :android:agent-core:test --rerun :android:phone-gateway:testDebugUnitTest --rerun :transport-https:test --rerun
```

## 本专项提交结果

独立工作树签名核验通过。最终显式重跑三模块合计 329 项通过，0 跳过、0 失败、0 错误。agent-core 268 项含新增并行专项 12 项，phone-gateway 41 项含新增重连用例 1 项，transport-https 20 项。这里统计的是与 a070a54 对比的并行专项提交。整合条件验证等改动后的全仓计数以交付报告为准，不累加。
