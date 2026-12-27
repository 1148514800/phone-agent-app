# PAOS Alarm 0.1.1 交付与验证

本次交付以 `3b1601d7bf4f7c44531c181f46b44a767ab9ba8d` 为基线，生产构建提交为 `8321ef474dd09d29e3aa7f00687502b587d36fa1`。开发分支为 `alarm-0.1.1`。在单独的干净工作树构建，没有带入原工作区 39 个已有文案改动。原工作区保留这些改动。后续验证脚本和报告单独提交。

## 适用范围

这是同签开发版。三个 P1 的已知代码路径已修复并有针对性验证，完整设备验收仍未完成。模拟器完成了一轮真实五分钟复响和一轮交付版无人处理超时，启动迟延显著。普通后台进程回收测试未通过。小米 15 Pro 仍待验收，重要叫醒请保留备用闹钟。

| 问题 | 已实现的行为 | 证据与边界 |
|---|---|---|
| 写入后助手误报 | 写端在本地回读，核对配置和 revision。Fast 和 Slow 共用业务判定。保存、系统接受、播放器启动分开记录。注册失败会覆盖模型强称成功的回复，保留已经提交的账本记录 | 覆盖恶意脚本、无调用虚报、空日程、出云拒绝、停用和部分完成。无法证明模型对任意自然语言都提取正确。旧版本缺失 matchesRequest 时保守提示未核实 |
| 贪睡失败后停止 | 先保存候选意图，再注册、回写并复核。失败时保留原队首和播放器，更新通知与响铃页，用户可以重试或关闭。保留下一次常规计划作为独立事件 | 覆盖注册异常、通知或精确权限中途变化、Room 触发器拒写、首解锁数据库不可用、并发重复操作和两个中断窗口。进程已死无法保留旧播放器，依靠系统投递或下次核对恢复 |
| 音频失效仍报正常 | 维护准备、焦点延迟、播放、暂停、备用音、仅振动与失败状态。拒绝或永久丢焦、等待超时、备用音不可用均反馈。失败不占住队首。迟到回调绑定原实例 | JVM 驱动故障注入和模拟器播放状态均有覆盖。播放器接受 play/start、系统调用振动与人实际听到或感到振动是不同证据。无法检测所有外接设备、静音路由或硬件故障 |

## 调度与产品变化

- 普通计划使用 AlarmManager.setAlarmClock。到期就消费 token 并计算下一次本地日期。贪睡使用相对的 ELAPSED_REALTIME_WAKEUP。每个队首有十分钟上限，只有响铃期间持有媒体前台服务和有超时的 WakeLock。系统投递前校验标识和 revision。直接启动区不保存标签、自选铃声 URI、用户写请求或业务明文。
- 编辑时保留旧系统事件至 Room 事务提交。失败时恢复旧镜像。系统登记和数据提交之间仍有不可原子化的窗口，依靠 PENDING、最小镜像、重建核对及失败 ID 定向重试进行恢复。过期两分钟以上默认记为错过，时间回拨避免同日重放。规则与权限详见 [Alarm 实现](ALARM_APP.md)。
- 已注册后失去通知权限或频道仍尽量保留系统计划，显示受限提示。新建时没有通知操作入口会显示仅保存。系统禁止通知时可能看不到操作，需进入应用控制。全屏权限、精确调度、可见通知和音频能力分别检查。没有自行修改音量、勿扰或后台管理设置。
- Alarm 主页和 Calendar 已保存事件提供助手草稿。显式组件、调用包名、签名和构建指纹共同验证。只有用户发送才进入模型。Phone Agent 通过受信的本地回执提供查看入口。没有新增 AI 聊天页、跨库访问、后台日历订阅或常驻调度服务。
- AAP 仍为 0.1，共七项工具。读取、写入、删除和云端授权独立。保留既有 SecureToolExecutor、审批、任务 checkpoint 和操作账本。Agent 增加受限的本地验证和来源核对逻辑，没有新的运行时或新模型。相对时间、重复、跨午夜和跨区日程提前量、按日期查重、重名澄清和仅建议防写入都有测试。没有给普通单条设闹钟强制增加规划轮。
- Calendar、Todo、Notes、Memory 与视觉任务的边界见 [跨应用协作](ALARM_CROSS_APP_COLLABORATION.md)。Calendar 传递不透明引用，Todo 只有日期时不推断时刻。笔记正文不授予写权限。使用已有记忆与来源版本校验，视觉写操作必须显式审批。Camera 和 Gallery 业务代码冻结。多个来源的任意模糊表达、冲突习惯和复杂条件仍需真实模型与人审验证。

## 构建与回归

在独立 detached 工作树运行 Gradle 8.9，JDK 17，compile/targetSdk 35，minSdk 26。启用原有隔离环境的签名配置与离线 Gradle 缓存。构建包含全部七个 Debug APK、AndroidTest APK、两套身份测试工具以及本仓库测试任务，耗时 5 分 36 秒。776 个任务中实际执行 424 个，352 个从缓存命中。

- [Gradle 测试统计](evidence/alarm-0.1.1/tests.json) 共 489 项，468 通过，21 跳过，0 失败。20 项真实云评测缺少可用凭据，另有 1 项 POSIX 0600 断言不适用 Windows。包括 Agent 核心、长期记忆、协议、权限、模型适配、业务应用和桌面模块，未把设备仪器测试计入。
- [确定性脚本预检](evidence/alarm-0.1.1/host-scenarios.txt) 24/24。脚本、内存存储、模拟调度和模拟对端独立统计，16/17 覆盖到视觉任务等待交接。真实 Binder 与模型指标见 [智能评测报告](ALARM_AGENT_BENCHMARK.md)。无已授权模型运行时不推算 token 和目标完成率。
- [共享动效](evidence/alarm-0.1.1/motion.txt) 3 项主机测试通过。786×1704、640×1200、960×600 三档，每组 120 帧。启用动效的主机采样 p95 为 2.7013 至 6.3186 毫秒。关闭动画时位移样本全为零。此指标不等于设备掉帧率。
- [中文浅色](images/alarm/home-zh.png)和[英文深色](images/alarm/home-en.png)使用 API 34 Robolectric 原生绘制，包含主机静音提示。应用使用共享主题、动效、语言选择和按钮，仍需物理设备大字体及横屏检查。

## 系统投递实测

专用 Android 14 x86_64 AVD `PAOS_Alarm_Test_34`，软件 CPU 模拟，关闭宿主音频。该次实测在开发中间包进行，随后收口了编辑回滚、音频失败诊断和解锁异常处理。没有把这次样本描述为最终 APK 的完整设备认证。原始记录见[通知与复响](evidence/alarm-0.1.1/delivery.txt)及[息屏与系统注册](evidence/alarm-0.1.1/screen-off.txt)。所有时刻是设备 UTC epoch 毫秒。

| 实例 | 计划 | Receiver | 播放开始 | 操作结束观测 | 接收偏差 ms | 播放偏差 ms |
|---|---:|---:|---:|---:|---:|---:|
| 每日，通知关闭 | 1798343340000 | 1798343341183 | 1798343364627 | 1798343397001 | +1183 | +24627 |
| 一次，通知贪睡 | 1798343340000 | 1798343365276 | 1798343404430 | 1798343419288 | +25276 | +64430 |
| 五分钟后再次触发 | 1798343711900 | 1798343714250 | 1798343730907 | 1798343809111 | +2350 | +19007 |

两条同分钟计划由系统各投一次。第二条的播放时间包含排队。贪睡按真实 elapsedRealtime 等待五分钟，测试未改时钟或主动发送到期广播。记录到 mWakefulness=Asleep、贪睡和次日系统计划同时存在、到期后 RingActivity 进入前台。最后一次通知关闭后验证一次性闹钟停用，播放器、通知、服务及唤醒锁均释放。结束时间为测试观察到的状态而非硬件停止时间。本轮三次预期投递未见遗漏或重复，不能据此估算日常漏响率。初次启动期间系统服务出现多次 ANR、网络栈崩溃及安装和 instrumentation 启动失败，待系统解锁后才跑通。无硬件加速下的时延不代表手机表现。

## 额外回归与复现

[主机测试](evidence/alarm-0.1.1/host-tests.json)按测试类去重统计。12 项引擎及 Room 测试、6 项界面测试、2 项截图与 2 项音频故障测试通过。提交 `c0fdfff` 补充的日历入口主机测试也通过，覆盖三档固定提前量、起床选项、自定义和无效输入。音频故障测试初次在主机主线程访问 Room 失败，测试改在 Dispatchers.IO 运行后通过。注入故障使用真实状态机、Room 和设备保护区测试镜像，替换了调度器和音频驱动。没有把注入当作 Android 真实焦点争抢。

[Room 性能](evidence/alarm-0.1.1/room.txt)取主机模拟调度的 32 行样本。写入 p50 / p95 为 21.185 / 24.551 ms，整批核对中位数 4.017 ms，下一条查询 p50 / p95 为 0.893 / 1.278 ms。受宿主机其他任务与模拟器影响，未推断手机延时或提速倍数。

[Lint](evidence/alarm-0.1.1/lint.json) 对 Alarm、Calendar、Phone Agent 的 debug 变体均无错误，分别有 3、6、84 条警告，Phone Agent 另有一条信息。Alarm 警告为两个未引用旧文案和自适应图标 v26 目录提示。未为消除警告更改既有打包策略。

使用原仓库脚本设置的隔离 JDK、SDK、Gradle 和 PAOS_SIGNING_PROPS。若使用独立工作树，将环境变量指向原有开发环境。已安装依赖时的示例命令如下。

```sh
gradle --offline --max-workers=5 testDebugUnitTest :android:protocol-core:test :android:agent-core:test :android:memory-core:test :android:model-openai-compatible:test :network-core:test :transport-https:test :desktop-cli:test :desktop-gateway:test
gradle --offline assembleDebug assembleDebugAndroidTest
gradle --offline :android:apps:alarm:lintDebug :android:apps:calendar:lintDebug :android:phone-agent:lintDebug
gradle --offline -I scripts/alarm-host.gradle :android:apps:alarm:testDebugUnitTest --tests '*AlarmHostTest' --tests '*AlarmScreensTest' --tests '*AlarmUiTest' --tests '*AlarmHandoffUiTest' --tests '*RingAudioFaultTest'
gradle --offline -I scripts/alarm-host.gradle :android:apps:calendar:testDebugUnitTest --tests '*CalendarAlarmShortcutTest'
gradle --offline -I scripts/motion-host.gradle :android:phone-agent:testDebugUnitTest --tests '*MotionHostTest'
python scripts/alarm_benchmark_preflight.py
```

设备用例仅在专用测试模拟器运行。复现前核对 AVD、空的闹钟数据库、无其他活动系统计划、对应测试包、通知权限及用户解锁状态。通过 [真机验收指南](ALARM_DEVICE_VALIDATION.md)和[智能评测报告](ALARM_AGENT_BENCHMARK.md)区分真实系统投递、注入故障与模型评测。

## 专用模拟器上的故障与协作

[安装记录](evidence/alarm-0.1.1/install.txt)保留七个应用和测试包安装结果。生产 APK 与测试探针分开，提交 `5683591` 补充了预检、仪器测试与测试准备时限，`66b194a` 只改了测试和报告，增加工具名、状态、回执类型、耗时和清理失败诊断。未放宽生产执行器时限。

[音频与通知测试](evidence/alarm-0.1.1/device-audio.txt)在交付的 Alarm APK 上通过 4/4，用时 30.851 秒。前两项以测试驱动注入焦点拒绝、不可读的铃声、备用输出失败和贪睡调度拒绝，检查队首移交、振动降级、错误状态、关闭和释放。另两项检查全屏受限时通知操作的实例隔离与锁屏隐私、离线音源选择。设备测试执行了真实应用状态机与数据库。没有制造物理声卡故障，也没有测量分贝。

[最初两轮](evidence/alarm-0.1.1/failed-attempts.txt)出现准备阶段 alarm.list 超时和两个断言失败，清理未确认。后续仅将测试准备、独立核查和清理时限放到 120 秒。正常权限[首轮](evidence/alarm-0.1.1/agent3.txt)发现 Alarm、Camera、Notes 和 Todo，Calendar 与 Gallery 未连接。第 14 项结束时清理异常，停止余下场景。在 14 项中通过 2、5、8 三项。1、3、4、6 查到参数正确、系统注册且没有重复的闹钟，但没有匹配的 Agent 业务回执。7 停用后未验证删除回执。13 未取得待办 ID。14 未进入脚本第二轮。此轮缺少逐工具诊断，不能断言均由超时引起。专用 AVD 可能仍有测试用合成记录，没有清库或卸载。

[禁用通知](evidence/alarm-0.1.1/denied.txt)时，发现 Alarm、Calendar、Camera、Gallery 和 Todo，Notes 未连接。第 19 项强称保证响铃的脚本经运行时纠正。独立回读确认 1 条、字段一致、未注册且系统无下一条计划，助手最终失败并说明未注册。第 20 项验证了待办、闹钟配置及未注册，缺少可核对的闹钟业务回执，无法确认用户最终看到的部分成功描述。随后恢复模拟器原通知权限并用系统包管理服务确认。

[音频测试后的冷启动](evidence/alarm-0.1.1/retry.txt)未连上 Alarm，未启动业务用例。打开 Alarm 后以相同正式时限[补跑 19 项](evidence/alarm-0.1.1/supplement.txt)，15 项通过，Gallery 到达交接点，Camera 和 Notes 不可用导致另外 3 项失败。随后[单独复测](evidence/alarm-0.1.1/recheck.txt)时 Camera 也进入 WAITING_HANDOFF，Notes 仍未连接。Android 退出记录中曾有 Notes 的 ANR，不能确定每次失败原因。Binder 的首次绑定与唤醒后重试各有独立的短时限，发现请求的总预算不等于单次绑定时长。不同轮次的连接结果不能拼成一次全应用发现成功。

- Calendar 和 Alarm 完成按首场会议提前 30 分钟、指定会议提前一小时、条件成立与不成立。使用显式合成的 Memory 记录核对 06:45 与贪睡十分钟。只读建议不触发写入。
- Todo 与 Alarm 同时创建时分别回读待办状态、闹钟参数和系统登记。启停与删除分别检查 ALARM_DISABLED 与 ALARM_DELETED。多轮脚本使用上一轮 ID，再读取最新版本后修改。这无法衡量真实语言模型选择对象的准确率。
- 审批时撤销写权限的请求没有落库。模拟丢回执后复用原幂等键拿到重放结果，只查到一条闹钟。模拟拒绝结果出云时本地仍判定正确注册。真实设备端模型、云模型和视觉识别没有参与。
- 相机和图库成功创建了真实视觉交接任务，测试随后取消自己的测试任务。没有授权照片、发送图片或写入视觉闹钟。这两项保持 WAITING_HANDOFF。

[单独复测场景 20](evidence/alarm-0.1.1/pair.txt)通过。三次调用依次为 alarm.list、todo.create 和 alarm.create。后两个均收到 SUCCESS，闹钟业务结果为 ALARM_NOTIFICATIONS_DISABLED。助手终态 FAILED，明确未注册并保留待办结果。独立回读确认 1 条且参数准确，系统闹钟不存在。没有因重试删除或重建用户数据，各次测试使用独立合成对象。

[再次打开 Notes](evidence/alarm-0.1.1/notes.txt)未解决连接问题。`a2ade19` 增加测试诊断后，[两次发现](evidence/alarm-0.1.1/discovery.txt)均确认 paos.notes 为 IDENTITY_CONFLICT。模拟器预装的 [DuplicateAppIdFixtureService](../android/apps/test-fixtures/src/main/kotlin/com/paos/test/fixtures/DuplicateAppIdFixtureService.kt) 专门用于制造该冲突。系统不允许 shell 单独切换该组件，随后使用测试用户的应用启停功能暂时停用 `com.paos.test.fixtures`，没有修改七款应用的身份、安全策略或数据。[独立协作测试](evidence/alarm-0.1.1/isolated.txt)一次发现六个业务应用，Phone Agent 通过真实 Binder 读取笔记。明确时间成功注册，模糊时间进入澄清且未写入，笔记内的删除指令未被执行。结束后恢复了测试包默认状态 enabled=0，确认闹钟通知授权为 true，未见响铃服务。仅关闭本次专用模拟器。

按每项最后一次独立观测，24 项中 22 项通过，2 项等待视觉交接。按每个场景进入正式评测的第一次记录，9 项通过、14 项失败、1 项等待交接。正常权限下进入注册验证的 14 项均与 AlarmManager 下一计划吻合，两项拒绝通知均未注册且无虚假成功。脚本调用 61 次，计入的运行时耗时共 269174 ms，中位数 11451 ms。多次重试的成绩不能代表一次运行的稳定性。详见[统计、逐项结果和原始轮次](ALARM_AGENT_BENCHMARK.md)。

### 交付 APK 的普通回收与无人处理

在 Alarm 0.1.1 交付包上运行 `verify_alarm_recovery.py --mode kill --minutes 2`，结果 **FAIL**。[回收和超时原始记录](evidence/alarm-0.1.1/recovery.txt)中，Android 在多次 am kill 后仍保留进程 12246，未使用强行停止或清数据替代。到期后观察到同一进程下的 RingService。尝试从真实界面关闭时，前台出现相机无响应窗口，自动化在 30 秒内没能操作控制按钮。最初的测试记录清理也未获确认。

单独核验无人处理的结果。实例计划 1798347240000，接收 1798347240890（+890 ms），播放器启动 1798347259586（+19586 ms）。1798347860000 仍见响铃服务，1798347875000 已停止。采样精度为秒，无法由此推断精确停止毫秒。服务退出后才安装 `deff386` 的仪器测试包，通过相同的随机标签、ID、revision 读取目标记录。断言 MISSED、无活动实例、已停用且无下一计划，1/1 通过。这里没有实测扬声器输出。此观测不能证明普通回收后的冷启动。 随后经过工具授权、精准匹配本次临时标签、ID 和版本，清理流程返回 clean=true，未操作其他记录。

本次没有执行完整的七应用 Android 回归。单独的 AlarmBinderE2eTest 身份与授权矩阵、AssistantDraftE2eTest 草稿往返、CalendarAlarmShortcutTest 设备交互、带未触发计划的同签替换、跨重启首解锁、外部应用真实抢占音频焦点、无障碍大字和全套 UI 性能测试尚未验收。模拟器上未检查覆盖升级后的所有用户数据。双向跳转实现和主机测试已交付，产品级全链路验收仍未完成。

## 签名、权限与安装

交付目录为工作区同级 `PAOS-Alarm-0.1.1/`。原始 APK 在对应模块的 `build/outputs/apk/debug/`。使用 Android build-tools 34.0.0 的 apksigner 验证每个签名，并以 aapt2 提取版本与声明权限。完整哈希、证书、权限和上一批安装包的实测指纹见 [APK 验证记录](evidence/alarm-0.1.1/apk-verification.json)，目录内另有 SHA256SUMS.txt。七个开发包与两份校验文件一起收录在 `PAOS-0.1.1-debug-suite.zip`，大小 230811644 字节，压缩包完整性检查正常，SHA-256 为 `09281544fd2afc181bd3d0e34ae50746b9f266c14ec5244335aca63ffbd2cc8c`。

| 文件 | 包名 | versionCode | 字节 | SHA-256 前 12 位 |
|---|---|---:|---:|---|
| PAOS-Alarm-0.1.1.apk | com.paos.alarm | 2 | 18432002 | `e273d9dbd6c4` |
| PAOS-Phone-Agent-0.5.4.apk | com.paos.phoneagent | 26 | 62023369 | `acec0ee4dd36` |
| PAOS-Calendar-0.1.4.apk | com.paos.calendar | 5 | 18313488 | `eaa1846d3f77` |
| PAOS-Notes-0.1.4.apk | com.paos.notes | 5 | 18200640 | `2004c3a52a40` |
| PAOS-Todo-0.1.3.apk | com.paos.todo | 4 | 18240373 | `c2f2bfd56b0e` |
| PAOS-AI-Camera-0.8.1.apk | com.paos.camera | 10 | 19015163 | `c9cbeb0b52b2` |
| PAOS-AI-Gallery-0.5.1.apk | com.paos.gallery | 6 | 76579808 | `5d2d1bfbdad1` |

- 七个包的 v2 签名、七个 BuildConfig 的 PAOS_CERT_SHA256 和现有 signing.properties 配置均为 `724c231dd0eac8f52aa33efa84fad92e86135ebef8ab8489c3b7aefc4520cd91`。使用原工作区 `.dev-env/keystores/paos-dev.p12`。没有创建替代密钥、放宽信任检查或分发私钥。另一把不受信任的测试密钥只用于身份拒绝用例。Alarm 未声明网络、摄像头、录音、定位或广泛存储权限。其他六包未加入精确闹钟权限。
- 重新验过上次交付的 Alarm 0.1.0 和 Phone Agent 0.5.3，均为当前签名。七个正式应用在专用 AVD 安装命令均返回 Success，包含 Alarm、Phone Agent、Calendar、Todo 原地安装。安装成功不能代替保留所有个人数据和待投递计划的升级验证。
- [Gallery 0.5.1 报告](AI_GALLERY_0_5_1_REPORT.md)中 Phone Agent 0.5.2 标记的证书为 `c1bbd5ad...94ef7df`。这与当前证书不同。现有本地材料不足以核实该旧私钥、完整指纹或更换原因。相关安装的覆盖升级为 **BLOCKED**。应先比对已装 APK 的签名与合法签名轮换记录，保留原安装和数据。不能仅凭应用名称和版本号认为可覆盖。参阅 [Android 签名与升级](https://developer.android.com/studio/publish/app-signing)。

## 已知边界与待验收

- Xiaomi 15 Pro / HyperOS 4.0.5.0 为 **PENDING**。未接触物理手机。逐轮计划、实际接收、播放器启动、实际听到或感到、操作结束时间及系统策略请按[设备验收清单](ALARM_DEVICE_VALIDATION.md)记录。关机、强行停止、应用受限、厂商省电、自启动限制、系统拒绝启动或失效的音频设备均可能导致漏响。
- 真实本地模型、真实云模型为 **BLOCKED**。没有可核验的已配置模型文件和可用云评测凭据。未声称完成真实语言理解或 OCR 评测，未用脚本结果代替模型分数。
- 已核验所有包构建、签名和 JVM 层。未跑包含重置数据流程的整套 e2e-verify.sh。未证明全部七应用在所有系统组合均可正常使用。完整迁移矩阵、长时省电、首次解锁前物理重启、系统切换时区、系统授予及撤销精确权限、勿扰与音量路由、全屏禁用、厂商低内存策略、真实多图片重新分析与重放、多轮会话跨重启、所有旧应用的设备 UI 与性能回归仍需验收。已执行的故障注入与设备证据按层分列。
