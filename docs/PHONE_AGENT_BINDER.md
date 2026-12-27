# Phone Agent 0.6.0 的本地目录与 Binder 生命周期

## 目标和边界

本版保留 AAP v0.1。手机助手先知道哪些签名可信的组件已安装。只有在任务、用户操作或显式完整刷新需要时，才通过 Binder 建立连接，获取工具定义。目录仅保存在当前进程中，既不持久化用户业务内容，也不存储权限副本。授权以派发时权限中心的实际结果为准。

涉及的主要实现为 [PhoneGateway](../android/phone-gateway/src/main/kotlin/com/paos/gateway/PhoneGateway.kt)、[EndpointCatalog](../android/phone-gateway/src/main/kotlin/com/paos/gateway/EndpointCatalog.kt)、[EndpointMetadata](../android/phone-gateway/src/main/kotlin/com/paos/gateway/EndpointMetadata.kt)、[AndroidPackageEndpointDiscovery](../android/phone-gateway/src/main/kotlin/com/paos/gateway/EndpointDiscovery.kt)、[GatewayAgentToolExecutor](../android/phone-gateway/src/main/kotlin/com/paos/gateway/GatewayAgentToolExecutor.kt) 和 [BinderAapTransport](../android/transport-binder/src/main/kotlin/com/paos/transport/binder/BinderAapTransport.kt)。

## 调用入口

| 入口 | 已有连接 | 对未连接应用的操作 |
|---|---|---|
| `discoverApps()` 或 `ensureApps(emptySet())` | 保留同一安装实例的有效连接，淘汰失效项 | 只做 PackageManager 组件与信任检查，不启动 AAP 服务 |
| `ensureApps(ids)` | 复用活跃目标 | 核验指定应用，必要时探测尚未识别的 AAP 组件 |
| `ensureAllApps()` | 复用活跃连接 | 补齐当前目录 |
| `rescanApps()` | 手动强制丢弃原有绑定 | 全量重新读取 |
| `releaseIdleConnections(exceptAppIds)` | 释放当前空闲且未被保留的连接 | 不绑定 |
| `shutdown()` | 取消正在进行的探测，释放全部绑定，清空目录 | 不绑定 |

上层 `AgentToolExecutor.prepareLocalApps` 使用空集合表示无需本机业务应用，直接返回，连 PackageManager 也不查询。传入非空集合表示需要的本机应用，传入 `null` 表示明确需要完整目录。`listAuthorizedTools` 只投影已连接且具备全部必要权限的工具，不附带发现、提权或重连副作用。未授权的状态始终以当前 grants 与动态策略的交集计算。云端数据出域另行审批。

## 组件与逻辑身份

Android 只查询 AAP 服务的 action。读取组件名、应用 UID、签名、安装更新时间。核验签名与 UID 后，才为组件建立进程内目录项。托管层对六个现有的、已验证签名的业务服务按**精确组件名**约束允许的 appId，兼容现有安装包。其余 APP 仍可通过标准 AAP 动态发现。为了减少首次判定所需的跨进程探测，新 APP 可在其 AAP **服务节点内**附加以下可选元数据。

```xml
<meta-data android:name="com.paos.aap.APP_ID" android:value="paos.example" />
```

这项声明只允许该组件声称指定的 ID。实际的 `app/describe` 仍须与约束一致，`tools/list` 仍须与描述、协议、模式定义和工具名称约束一致。未声明时，由可信服务返回的实际描述确定其 ID。首次碰到没有声明且未识别的组件时，定向准备也要核对它可能提出的竞争声明。因此“单 APP 一次连接”适用于所有可见服务均有确定身份约束的正常目录。没有提示、重装、重复组件及故障恢复场景要单独计量。

目录保留既有的归属规则。若未固定所有者且多方同时声称同一 appId，全部拒绝。已有固定主体时，只有该主体恰好一个服务能成为合法所有者，其他服务被隔离。同一主体有两个服务声称同一 ID 时也拒绝。重复组件键全部拒绝，不能先到先得。卸载会清除当前目录项，不会把原所有者的授权转给后来者。

| 状态 | 能否用于业务派发 |
|---|---|
| `DISCONNECTED` | 仅发现身份或保留历史描述，不能派发。历史工具只用于重新核对 |
| `connectingAppIds` 包含目标 | 尚在握手，不依据此信号授权 |
| `CONNECTED` | 仅在当前授权、主体、应用代际与工具定义检查通过后可以派发 |
| `UNAVAILABLE` | 连接或元数据暂不可用，等待下次有界准备 |
| `INCOMPATIBLE_PROTOCOL`、`INVALID_MANIFEST` | 拒绝不兼容或不一致的服务 |
| `IDENTITY_CONFLICT` | 不接受该来源，不向执行器提供其工具 |
| 已卸载、失效或不可信 | 刷新后淘汰原路由，签名不可信项单列至拒绝列表 |

## 并发、取消和失效

- 安装清单更新、路由发布与业务 IPC 使用不同的同步范围。业务请求或慢端点握手不持有目录互斥锁。完整扫描和定向请求使用独立的并发额度，前者最多 3 个，后者最多 2 个。同步 IPC 仍受传输层共享执行器限制。
- 每个组件有独立的互斥锁和探测次数。同一轮的并发调用复用一次握手及其结果。整批完成后统一处理归属、排序和发布。定向请求可在其他无关组件仍处于全量扫描时完成。
- 单次描述和工具清单各沿用 5 秒默认预算，握手总时限为两项预算之和。每次元数据请求最多在剩余预算中额外尝试一次，须先重新校验身份，余额不足 500 毫秒不重试。实时代际查询首探最多 2 秒，总预算默认 4.5 秒。排队按所选端点数与并发额度计算有限等待时间。发起者取消时，未完成的候选不会成为可执行路由。
- 安装清单变化时比较组件、包名、UID、签名、主体、约束和安装更新时间。移除或更新时取消旧探测并断开旧连接。派发前另查目标包的安装更新时间和该 UID 的 AAP 服务集合。传输层在绑定或发送前继续核实签名和身份。没有假定 PackageManager、权限存储与业务数据库具有原子事务。
- 端点存活时监听连接状态流，查阅路由时还会检查实际 Binder 存活性。断开会取消对应监听任务。连接代际及路由对象引用共同隔离过期回调，旧失败不能把后来的连接标为不可用。旧连接的迟到读取不能作为新任务的证据。已核实且对应原请求的写入回执仍是原操作的事实。
- 空闲清理由生命周期显式触发，不运行周期检查。正在执行中的路由和上层指定的保留对象不会被这一轮清理断开。手动完全刷新和关闭会主动淘汰旧连接，正在执行的请求不能因此被推断为未写入。

## 派发与恢复

对带有原工具定义哈希的请求，网关对比当前授权描述，并在业务派发预算内向当前端点再读 `tools/list`，防止同一进程里工具发生变化。代价是多一次只读元数据 RPC。对比通过后再读实时授权，向执行端传递期望的数据代际，校验输入和回执的响应 ID、工具、协议及输出模式。此处只核实协议与派发事实，任务是否达到用户目标仍由可信业务证据和执行验证层判断。

已断开的、已有明确定义的只读目标可在首次派发前重新准备一次。旧记录仅用于验证用户授权范围及约束新身份，完整重读后还要比对定义、版本、主体和代际。不匹配时拒绝本次读取。此路径不会重发已经送出的业务请求。写入操作没有对应的自动重试入口。

派发前本地拒绝明确携带 `dispatched=false`。请求已经提交、响应丢失或写入回执不可信时保守处理为未知结果。网关不合成新幂等键，也不把超时视为远端取消。恢复由安全执行层和原操作账本负责，并再次受授权、工具定义、目标实例和来源检查约束。

## 测试范围

[PhoneGatewayTest](../android/phone-gateway/src/test/kotlin/com/paos/gateway/PhoneGatewayTest.kt) 覆盖动态身份、权限撤销、元数据错误、重复声明、竞争绑定、空闲释放、连接死亡、旧回执、工具变动与取消。[GatewayScaleTest](../android/phone-gateway/src/test/kotlin/com/paos/gateway/GatewayScaleTest.kt) 使用 6、20、50 个进程内端点。它统计逻辑连接与 AAP 请求，不能据此推断真实手机的 Binder 耗时。设备数据和未通过项见[版本验收报告](PHONE_AGENT_0_6_0_REPORT.md)。
