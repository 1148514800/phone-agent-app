# PAOS v0.8.2 交付报告

**八款同签调试 APK 已构建。Expense 默认保持 AAP 只读。真实模型复验 BLOCKED。全仓 Gradle 仍有 1 项失败。**

基线 `49855ce04a403df5fd625a181ef72329d55ae08f`，构建提交 `f8cc05639fac0dc11be3e00be8cfb4091bfeb068`。在独立工作树 codex/paos-0.8.2 完成并从干净提交构建。使用原 Mac 签名和隔离 PAOS_ENV_ROOT。未改动原主工作区，未推送远程。AAP 仍为 v0.1。

## 九个验收问题

| 问题 | 判定 |
|---|---|
| 简单跨应用任务是否需要完整规划 | 有界读取或一次下游创建可直接走 FAST。原 14 个提示在合成工程测试中均默认走 FAST。原先 6 个慢路径题的执行链可在原预算内跑通。 |
| 是否减少无意义的调用 | 已验证 4 个读后创建场景各 2 轮，成功后本地收尾。给定同轮全量和七类查询时只派发 1 次汇总。拒绝试点写入后停止调用。真实模型节省量未知。 |
| 默认完成率是否提高 | 无法判断。历史真实默认 8/14。本轮无新增模型授权，未调用外部模型。不能将脚本断言通过当作真实完成率。 |
| SLOW 是否仍能处理复杂任务 | 条件、顺序和批量反例保留 SLOW，测试覆盖多步执行、恢复、升级与重规划。没有证明真实模型能可靠完成全部复杂目标。 |
| 耗尽时能否准确反馈 | 已覆盖可核验的创建、前一步已写入后只读核验耗尽、部分提交、取消、超时与未知结果。无法核验的部分保留不确定性。 |
| 能否确认后创建消费 | 显式开启的隔离试点通过脚本审批、真实 Binder 和 Room 验证，默认安装包不开放。真实模型与真人端到端确认仍待验收。 |
| 是否仍有重复或错账风险 | 有。原键重放只落库一次，旧参数与过期版本被拒绝。跨会话的新键可能代表另一笔消费，无法完全自动判别。 |
| 写入达到启用条件吗 | 未达到。实际交付件只暴露 expense.list、expense.get、expense.summary。用户仍可在 Expense 内手动记账。 |
| 能否进入多模态记账 | 暂不建议。应先完成文字试点的真实模型、审批界面和故障恢复验证。 |

## 交付与证据

| 文件 | 内容 |
|---|---|
| PAOS-Phone-Agent-0.8.2.apk | com.paos.phoneagent，versionCode 36 |
| PAOS-Expense-0.1.2.apk | com.paos.expense，versionCode 3，无网络权限 |
| PAOS-0.8.2-debug-suite.zip | 以上两款与 Notes 0.1.4、Todo 0.1.3、Calendar 0.1.4、Camera 0.8.1、Gallery 0.5.1、Alarm 0.1.2 |
| PAOS-0.8.2-source.zip | 本地 Git 归档，包含生产代码、测试和报告，不含签名密钥 |

签名证书 SHA-256 为 `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df`。八款 APK 分别验证并复核套件内容。Mac 0.8.1 到 0.8.2 同签覆盖通过，历史 Windows 异签升级 BLOCKED，用户手机签名 UNVERIFIED。未操作物理手机。

[路由与来源](PAOS_0_8_2_ROUTING.md) · [逐轮预算与 Token](PAOS_0_8_2_BUDGET.md) · [任务收尾与 Phase2](PAOS_0_8_2_RECEIPTS.md) · [记账安全](PAOS_0_8_2_EXPENSE.md) · [真实模型与 Android](PAOS_0_8_2_ACCEPTANCE.md) · [全项目回归](PAOS_0_8_2_REGRESSION.md)

[构建哈希、JVM 分项及严格评测失败清单](evidence/paos-0.8.2/verification.json) · [Android 运行证据](evidence/paos-0.8.2/android.json)

默认新版 17 项 Android 专项通过，另有 2 项旧版准备和 2 项隔离试点测试。JVM 共 736 项，714 通过、21 跳过、1 失败。旧聚合为 80/86，三套严格口径为 68/86、34/50、11/32，失败集合与基线相同。原 Todo 界面准备与 Phase2 模拟对话本次均通过。
