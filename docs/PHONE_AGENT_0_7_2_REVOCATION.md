# 读取证据撤权连续性

## 结论与范围

网关把结果交给执行器后，如果用户撤销本地读取授权又立即重新授权，旧版能将同连接的旧回执再次视为有效。修复后，原读取失效，任务不能沿用这份证据对外发送、继续写入或报告完成。用户可以在新授权下重新读取。凡是已经实际提交的写入都保留原回执。

这项验证使用合成应用、内存 AAP、JVM 确定性并发测试和本机回环 HTTP 捕获。没有业务数据出网，不涉及真实云模型、Android 跨进程 Binder 或实体设备。

## 逐步复现

基线为 `56931675b4b98ba528a2ae757bdd468435e01822`。在单独工作树中补上相同测试，生产代码不变。

- 第一次运行 `PhoneGatewayTest` 有 2/33 项失败。一个用例准确复现问题。另一个探针误以为提供端处理请求期间撤权后还能拿到成功结果。源码及断言堆栈表明，网关已在 `tools/call` 返回时执行 `postReadAuth`，这条路径本来就拒绝了请求。
- 首次加入授权代际的开发验证中，后一个探针依旧失败。将它改为明确要求 `DENIED_PERMISSION` 且无输出后，再用相同测试运行基线与补丁。网关基线通过 32/33，唯一失败是已经完成的读取在同连接撤权重授后重新生效。修复后 33/33 通过。
- `Phase383AuthorityHttpTrapTest` 在基线和修复后均为 11/11。包括两项新测试，确认真实的前台发送路径已经能拦截重授前的请求，无需更改云端授权存储。
- 四组独立开发回归首次通过 375/375。随后增加“终态复核其他应用时原授权变化”的反例，再跑完整专项，376/376 通过，0 跳过、0 失败、0 错误。agent-core 302 项，phone-gateway 43 项，phone-agent 回环发送 11 项，transport-https 20 项。[专项计数和逐测试记录](evidence/phone-agent-0.7.2/revocation.json)。统计只针对授权专项补丁，最终整合结果以版本总报告为准。

## 修复与行为

1. `GatewayAgentToolExecutor` 在只读调用前捕获 `PermissionStore.revocationEpoch`，范围限定为完整应用信任身份及工具要求的权限。连接探针同时检查该代际。撤销同应用另一项权限不会改变这份读取的代际，整应用撤权会失效。现有签名、UID、工具定义、实例代际、连接与实时授权检查均保留。
2. `SourceReadChecks` 为已接纳的读取按权限范围保留首次代际检查。后续读取不能把旧检查替换为新的授权。只存运行期否决函数，不复制原始结果，不写入 AAP、模型输入和持久账本。来源复核开始、实际读取派发和所有分页回读后分别检查。
3. `AgentRuntime` 在即时回执、外传审批、模型使用和终态处核验。模型刚好在撤权时返回，旧证据不能作为成功依据。失效批次的读取从成功记录改为 `STALE_READ`，清除证据字段和当前临时视觉内容。尚未用于证据的实际执行仍记录在案。
4. Fast Path 升级为 Slow Path 时共享本任务的来源检查。跨步骤的发送门禁复用同一检查。写入前及原键恢复时重新验证。替换或丢弃原授权探针的重试请求被拒绝，未决操作保留原键。
5. 本地读取与对云披露分别核验。前台授权事务已通过 `AutonomousGrantLedger.epoch` 为每个任务记录代际，`CloudRun.denial` 和 HTTP 发包前复核会拒绝旧代际。此次没有新建权限系统，未把任何读取授权解释为云端授权。

## 验证矩阵

| 测试 | 观察结果 |
| --- | --- |
| [PhoneGatewayTest](../android/phone-gateway/src/test/kotlin/com/paos/gateway/PhoneGatewayTest.kt) | 连接始终只打开一次。单项和整应用撤权后原接收结果失效。重授后新读可用。提供端内部撤权重授只执行一次，结果无正文。 |
| [ParallelReadSafetyTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/ParallelReadSafetyTest.kt) | 双路并行撤权重授保留两次实际读取，过期内容未送入下一轮。第一或第二个外传提示期间撤权均只有一次模型请求。模型响应期间和终态连接复核期间失效均无可信终态回复。旧步骤不能外传，新任务重新读取一次。 |
| [SourceReadChecksTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/SourceReadChecksTest.kt) | 审批或同内容复核中授权改变，目标写入零次。新任务重新取证后恰好写入一次。未知结果的原授权失效时不能重试，账本原键保持不变。 |
| [Phase383AuthorityHttpTrapTest](../android/phone-agent/src/test/kotlin/com/paos/phoneagent/Phase383AuthorityHttpTrapTest.kt) | 在第二个请求的网络发送门禁处撤销并重授云权限，即使原始授权集合不变，HTTP 捕获仍只有首次请求。外传确认过程中本地撤权重授后选择永久允许也未生成云授权。两个用例均无私人合成标记外传，无遗留发送许可。 |

## 复测

在已有合法签名、离线依赖和项目 JDK 环境下执行。

```powershell
python -B scripts/verify_signing.py
if ($LASTEXITCODE -ne 0) { throw "Signing verification failed" }
gradle.bat --offline --max-workers=2 --console=plain --build-cache --continue :android:agent-core:test --rerun :android:phone-gateway:testDebugUnitTest --rerun :android:phone-agent:testDebugUnitTest --rerun --tests "*Phase383AuthorityHttpTrapTest*" :transport-https:test --rerun
```

本次针对活动任务及保留在进程内的原键重试。授权代际探针不会序列化。跨进程重启依赖既有检查点、实时权限、实例代际、业务来源和账本恢复校验，未在本专项中证明历史授权从未发生中断。撤权不能追回已经合法送出的请求，也不能取消远方已处理的业务写入。
