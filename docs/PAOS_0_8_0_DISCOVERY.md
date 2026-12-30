# PAOS 0.8.0 动态发现与新增应用成本

## 哪些是自动发现

在 API 35 专用模拟器安装签名一致的八个 APK。助手界面初次进入 Apps 时显示 0 个已连接应用，已列出 com.paos.expense、paos.expense，状态为按需可用。主动刷新后显示 7 个应用、48 个工具，PAOS Expense 0.1.0 提供 3 读、0 写，默认未授权。实际展开可看到 expense.get、expense.list、expense.summary。手动打开 expense.read 再撤销，两项外传授权均保持关闭。

系统通过 manifest 的 AAP service action、APP_ID 元数据和应用签名获得候选，连接后由现有 SDK 返回工具描述和 Schema。受信身份、实例代际、权限和调用回执沿用原机制。Phone Agent 没有增加 Expense 包名白名单、Room 访问、专用关键词表或固定调用链。冷发现只能提供候选身份，业务字段的含义由应用作者编写。模型选用工具的证据见[实测记录](PAOS_0_8_0_COLLABORATION.md)。

## 真实接入暴露的问题

1. 熟悉的目标应用可以抢占候选集。早期 Calendar 或 Notes 读取成功后，模型没有看到被点名的新应用，甚至直接回答零消费。CapabilityDemand 增加通用的 PAOS 名称到候选 ID 提示，对已知应用保持原路由。AgentRuntime 对点名且带来源证据的扩展补查缺失读取。名称推导只影响发现，不能授权。它依赖 PAOS 名称与 appId 尾段相符，不能代替任意别名理解。
2. 模型重抄长 ID、时间、币种和明细不稳定。应用输出受控来源字符串和账本版本。模型用整字段引用，运行时在校验及审批前代入已读来源，并沿用 SourceReadChecks 对授权、身份、实例、Schema、请求与返回摘要复核。列表不提供可写引用。跨多个不同来源版本、无效范围、部分页和指定 ID 不匹配均会阻止引用写入。
3. 上述逻辑是自愿遵循的字段约定。费用计算、分类表和日期解析仍在 Expense。无需新协议。不能保证模型理解任意中文同义表达，也不能识别所有错误标题、分类或用途推断。复杂多步任务在另一步缺失本地证据时可能被拒绝，需要重新核实。测试中没有将这些情况算作成功。

## 接入步骤与本次成本

以 2a46931 到 f81b72a 的 git diff 为准，文档另计。27 个文件增加 1,251 行、删除 20 行。

| 位置 | 工作 |
|---|---|
| android/apps/expense | 13 个文件共 835 行。其中生产 Kotlin 545 行，金额与 Room、UI、AAP 各一个文件。其余为签名构建、清单、资源、单元与设备测试。 |
| settings.gradle.kts、scripts/build.sh、scripts/test.sh | 注册 Gradle 模块、八包构建和测试任务。原五包安装助手保持原行为。 |
| android/phone-agent | build.gradle.kts 升级版本。androidTest 下 ExpensePilotTest 180 行负责跨进程实测。 |
| android/agent-core | 七个生产文件增加 165、删除 14，净增 151 行，含上阶段顺序及部分状态修复。AgentRuntime、CapabilityDemand、SourceFacts、AlarmEvidence、AlarmSourceBinding、OperationGoals、AutonomousTaskOrchestrator。两个测试文件增加 61 行。 |
| 其余核心模块和六个已有业务应用 | 无生产 Kotlin 改动。协议、Binder、权限存储和模型供应商没有新增依赖。 |

下一款同类只读应用可以直接复用本次机制。开发者需实现业务数据库、交互和只读 Schema，接入 agent-sdk 与 app-locale，配置同签和包标识，在应用自身声明受保护服务，注册发现元数据及工具，更新构建和测试清单，再验证授权和外传。接入前的规模参考是一个 835 行业务模块及端到端测试。没有测量下一款应用的人天成本。新型业务凭据、特殊副作用或更复杂的来源关系仍需单独评审。
