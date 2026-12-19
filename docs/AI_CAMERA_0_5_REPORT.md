# PAOS AI Camera 0.5 手机助手集成验收

基线 `53d3b8579b95eceb699ef4787f6c12c169e00809`，使用项目 `PAOS_ENV_ROOT` 隔离构建。相机仍可独立运行。交接入口随 Phone Agent 一起更新，助手沿用现有版本号。

| 调试包 | 应用标识 | 版本 / code | SHA-256 |
|---|---|---|---|
| PAOS-AI-Camera-v0.5.0.apk | com.paos.camera | 0.5.0 / 6 | `b7f8848c8d5f488e3367ca8a182cf68660c7077dab6c768aac8d9dc4cd1f2c41` |
| PAOS-Phone-Agent-v0.5.0-camera.apk | com.paos.phoneagent | 0.5.0 / 22 | `eda31e3015b32d3dff6abb2ee5f8c894d1f89b30a79c9641ce45eebc8b50832c` |

两个 APK 均通过 apksigner 校验，使用相同的第一方开发证书。交付副本位于 `$PAOS_ENV_ROOT/releases/`。手机上两个 base.apk 的 SHA-256 与上表一致。

## 使用方式

1. 在助手应用中心找到 PAOS AI Camera，按需授予读取和写入权限。相机自身的 Android 相机授权、云端配置和助手的工具授权彼此独立。
2. 对助手说“帮我准备拍夜景，减少噪点并保留灯光细节”。确认创建任务后，点回复里的“打开应用”。若已有任务在处理，请先完成或取消当前任务，再接手下一项。
3. 在相机查看任务编号和已填入的意图。可主动点击 AI 分析，也可直接拍照。只有用户点击分析才向相机自己的模型发送单帧。快门仍需用户操作。
4. 返回助手按任务 ID 查询结果。要写入笔记，可要求助手读取已保存的曝光参数并写入 Notes。跨应用读取、对模型提供私有结果、写笔记均沿用相应授权流程。

## 实现边界

`CameraAgentService` 和 `CameraToolsFactory` 注册 `paos.camera`。沿用 agent-sdk、签名级绑定权限、Binder UID / 包名 / 证书校验、应用中心发现、按身份授权、调用历史和输入输出 Schema。未改变 AgentRuntime 或 Gateway 的业务逻辑，未给相机默认授予工具权限。中英文能力说明随描述符提供。

| AAP 工具 | 权限 | 结果与限制 |
|---|---|---|
| camera.get_capabilities | camera.read | 通过 Camera2 静态特征汇总 AUTO、PRO、JPEG、快门、ISO、对焦与白平衡能力。各镜头可能不同 |
| camera.get_status | camera.read | 预览状态、系统权限、模型是否配置、可用性估计及当前任务。查询不打开相机，不探测网络连接 |
| camera.prepare | camera.write | 接收 1 至 200 字符非空意图，返回 UUID、PENDING_HANDOFF 与到期时间 |
| camera.get_task_result | camera.read | 按调用者和任务 ID 查询。保存后提供拍摄时间、照片文件名、快门时 AI 状态、用户修改标记及可验证的实测值 |
| camera.cancel_task | camera.write | 仅取消对应未完成任务，终止相关分析，保留已保存照片与既有终态 |

- Room 将写操作和幂等回执放进同一事务，按验证后的调用者、工具名和幂等键隔离。相同参数重放原始回执，不同参数返回冲突。查最新状态应使用结果工具。
- 任务按创建顺序接手。本次采用 30 分钟有效期，检查到期后进入 EXPIRED。PENDING_HANDOFF → WAITING_ANALYSIS → ANALYZING → WAITING_CAPTURE 是典型路径。分析失败可重试或普通拍摄。重启后失去的分析和硬件确认回到 WAITING_ANALYSIS。未完成任务可进入 CANCELLED，拍摄或保存失败进入 FAILED。
- 按下快门时固定任务 ID、时间与 AI 状态。仅 JPEG 保存成功才进入 COMPLETED。IDLE、分析中、SUBMITTED 或 PARTIAL 均不能解释为 AI 全部生效。只有 MATCHED_EXACT 才输出存在的实测快门、ISO、对焦屈光度、AWB 模式、曝光补偿步数。缺测时不使用预览值填补。终态拒绝迟到回调。
- 私有拍摄意图只为接手保存在相机私有数据库，进入终态清空该字段。AAP 不回传意图、场景描述、图片、图片 URI 或凭据。回执为 METADATA，详细结果为 PRIVATE_CONTENT。助手调用历史保留参数名。云端助手处理用户主动输入的文字仍遵守助手自身的模型策略。
- 助手对最后一步成功且有 PENDING_HANDOFF 回执的本地 `.prepare` 调用生成待完成提示。入口按当前连接与授权身份解析目标启动器。相机无权直接访问 Notes 数据库。用户锁定与已有 AI 验证逻辑不变。

## 验证记录

| 范围 | 结果 | 证据与边界 |
|---|---|---|
| 构建与静态检查 | PASS | 两个 debug APK、测试 APK 构建成功。相机系统权限为 CAMERA、INTERNET、仅 API 28 及以下的 WRITE_EXTERNAL_STORAGE，另有 AndroidX 自有接收器权限 |
| PAOS JVM | PASS | `./scripts/test.sh --jvm-only` 覆盖 17 个模块。324 项通过，含相机 44 项，20 项真实云模型基准跳过 |
| 隔离模拟器 | PASS | Android 15 API 35，项目专属 ARM64 AVD。执行 `scripts/e2e-verify.sh` 的相机段，18 项相机测试和 4 项专项测试通过。未运行所有历史版本端到端套件 |
| CameraAppInstrumentedTest / CameraTasksTest | PASS | 沿用独立拍照、权限、控制与 AI 回归，并验证任务取消中止模拟分析、迟到回调、并发幂等、重开数据库、队列、调用者隔离、过期、失败和部分生效 |
| CameraHandoffTest | PASS | 确定性模型驱动真实 AgentRuntime、Gateway、跨 APK Binder。拒绝未授权、无幂等键、额外字段和冲突参数。模拟器前台点击快门，真实 Camera2 虚拟场景保存 JPEG，AI 为 IDLE，精确匹配 ISO 和快门。测试授权后通过 notes.create 写入并通过 notes.get 回读核对 |
| CameraChatTest | PASS | 使用回环 HTTP 模拟模型。真实助手聊天、审批、待完成提示及打开入口、查到 WAITING_ANALYSIS、取消。模拟模型声称已拍照，最终显示以任务回执为准 |
| 同签名非助手调用 | PASS | SameSignedCallerSecurityTest 验证 Notes 和 Camera 均拒绝非助手包名，即使签名相同且声明已获授权 |
| 其他应用 | PASS | Phase33CalendarAndTriAppE2eTest 四项通过。Notes、Todo 与 Calendar 的发现、隔离及跨应用协作已复测 |
| Xiaomi 15 Pro | 前台流程 PASS | 用户授权覆盖安装。测试使用内存授权及可控模型响应。已验证签名 Binder、发现、状态与能力查询、夜景任务、重复请求、打开相机接手、查询与取消。未改用户授权，已卸载测试 APK |
| 真机实景、真实助手模型和主观体验 | PENDING | 按授权范围，手机未触发快门、未上传相机画面、未写 Notes。未用真实模型验证自然语言规划 |

## 限制与复现

- 追加的 Phase2MultiAppE2eTest 中，Notes 和 Todo 协作及隐私隔离用例首次运行触发 Compose 的 `performMeasureAndLayout called during measure layout` 异常。相同 APK、每次重置隔离模拟器助手数据后，单独连续复跑 4 次均通过。未定位稳定触发条件，保留为偶发风险。
- 小米第一次冷态扫描未发现相机。启动相机和助手后，测试进程切到后台被 HyperOS 冻结，查询超时。保持助手在前台再执行同一用例通过。完全冷启动和后台唤醒可靠性仍为 PENDING。没有修改系统后台限制。
- 任务库和系统 MediaStore 分属不同存储。如果进程在媒体写入成功到回执提交之间被终止，无法保证自动补记。重启不会凭文件名推断任务已完成。任务历史和幂等记录目前未做定期清理。
- 如需复测，先载入 `scripts/env.sh`，在项目专用模拟器安装相机、助手、Notes 及测试包。仅在经验证的模拟器上给 CameraHandoffTest 传入 `-e cameraEmulatorCapture yes` 执行拍照和 Notes 校验。真机只运行该类且不传该参数，测试开始前应无未完成任务。CameraChatTest 的模型与授权配置仅供隔离模拟器使用。
