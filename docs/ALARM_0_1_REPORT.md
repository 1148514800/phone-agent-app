# PAOS Alarm v0.1.0 交付与验证

基线为 main 的 `97cf579f93850e05c29a41abf480afedf7232c4c`。核对远端后在现有工作区开发，沿用隔离 JDK 17、Gradle 8.9、SDK 35、Kotlin、Room 和 PAOS 签名。原工作区另有 39 个文件的文案改动，保留在工作区，未作为闹钟改动提交。下方 APK 来自这一实际工作区，包括原有界面改动。

## 交付内容

- 独立的 `android/apps/alarm`，首页、编辑、选音试听、锁屏响铃和可靠性设置共五页。中英双语、系统语言、明暗主题、共享设计与动效、矢量图标。见[简中首页](images/alarm/home-zh.png)、[英文首页](images/alarm/home-en.png)。
- 离线 Room 配置及回执、Direct Boot 最小调度镜像、按当地时间计算的精确单次注册、重复计划自动续约、相对贪睡、单播放器队列和私有通知操作。每个响铃会话最多 10 分钟。详见[数据与时间规则](ALARM_APP.md)。
- `alarm.list/get/next` 需 alarm.read，`alarm.create/update/set_enabled` 需 alarm.write，`alarm.delete` 需 alarm.delete 及破坏性审批。沿用 AAP 0.1、签名级 Binder、代际验证、SecureToolExecutor、权限和云端授权。无远程关闭本次响铃工具。闹钟不依赖网关或模型在线。
- Phone Agent 版本更新到 0.5.3。实测端侧候选筛选在日程加待办加闹钟的请求中只保留前两类。现按授权工具的完整命名空间词和输入 Schema 的双语标题补上明确提到的领域。两项回归覆盖混合请求与无关候选。运行时架构、审批、协议和发现方式保持不变。写回执增加通用 id，供现有多轮业务对象记录识别。
- 已更新构建、安装、测试、E2E 脚本及开发指南。Camera、Gallery 的生产业务代码未改动。

## 构建结果

| 调试包 | 版本 | 本地路径 |
|---|---|---|
| com.paos.alarm | 0.1.0 (1) | `android/apps/alarm/build/outputs/apk/debug/alarm-debug.apk` |
| com.paos.phoneagent | 0.5.3 (25) | `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` |

两包均为 minSdk 26、targetSdk 35。已用 aapt2 核对版本、应用名和合并权限，apksigner verify 通过，证书 SHA-256 均为 `724c231dd0eac8f52aa33efa84fad92e86135ebef8ab8489c3b7aefc4520cd91`。构建产物按仓库规则不入 Git。Alarm 没有 INTERNET、广泛存储、相机、麦克风、定位、无障碍或 QUERY_ALL_PACKAGES。31–32 精确访问权限上限为 32，33 起采用 USE_EXACT_ALARM。

- Alarm APK SHA-256 `152121C8D834743A080BA4EBAEED07739F1D94DBE331F2DFECC50238DE1ED645`
- Phone Agent APK SHA-256 `587B7ECB4951CAF7A02FC3E3E3F719ABF800B57D52340CA332278FA6FC7F7F8D`

## 自动化结果

| 层级 | 结果 | 范围 |
|---|---|---|
| 全仓库构建 | PASS | 七个应用 assembleDebug 和 assembleDebugAndroidTest，另含两个安全测试 APK |
| 常规 JVM / Android 模块单测 | PASS | 454 项中 433 通过、0 失败、21 跳过。20 项真实云模型与 1 项平台相关测试未执行 |
| Alarm 常规单测 | PASS | 上述总数含 26 项，覆盖当地日历、DST、跨界、回拨、过期、并发版本、贪睡、幂等、防重、响铃资源和 AAP 验证 |
| Alarm 主机测试 | PASS | 独立 Robolectric 34 运行 6 项 Room 与调度、5 项 Compose、2 项原生绘制。含 320dp、1.7 字号、深色、隐私、多个实例、模拟停电窗口、拒绝、恢复和跨解锁合并 |
| 旧应用主机检查 | PASS | Notes、Todo、Calendar、Camera、Gallery 选定界面回归，复用本地已有主机测试适配。另执行 Phone Agent 三项 MotionHostTest，覆盖聊天、展开折叠和页面转换。完整六应用设备回归仍待执行 |
| Alarm Lint | PASS | 0 个错误。1 条既有应用风格的图标资源目录 v26 与 minSdk 相同提示 |
| Android 14 模拟器实际投递 | PASS，有限样本 | 真实 AlarmManager 和通知 PendingIntent。两条同分钟投递、队首互斥播放、一次性贪睡与每日关闭、次日注册、通知/服务/播放器/唤醒锁释放 |
| Android 14 通知与音源 | PASS | 2 项设备测试，覆盖无全屏权限的通知操作、私密标签隔离、实例身份和本地音源 |
| Binder 协作和安全 | PASS | 实际跨进程 Calendar、Todo、Alarm 协作及两个未授权调用测试。另见下文 |
| 真实云模型理解、自然语言规划 | BLOCKED | 环境未提供完整 PAOS_BENCH 配置。确定性模型脚本不能代替真实模型 |
| Xiaomi 15 Pro / HyperOS 4.0.5.0 | PENDING | 未操作物理设备。见[逐项清单与原始记录表](ALARM_DEVICE_VALIDATION.md) |

主机用 `scripts/alarm-host.gradle` 按需引入 Robolectric，运行 APK 不含该依赖。Windows 隔离环境运行对应 Gradle 任务。常见复现命令如下。

```sh
./scripts/build.sh
./scripts/test.sh --jvm-only
./gradlew :android:apps:alarm:lintDebug
./gradlew -I scripts/alarm-host.gradle :android:apps:alarm:testDebugUnitTest --tests '*AlarmHostTest' --tests '*AlarmUiTest' --tests '*AlarmScreensTest'
# Only the dedicated disposable project emulator. This suite resets fixture data.
./scripts/e2e-verify.sh
```

## 性能和实际调度记录

主机用内存 Room、设备保护偏好存储和模拟调度器，32 次创建的 p50/p95 为 15.753/21.107 ms，101 次 next 查询为 0.626/0.997 ms。11 次 32 条已登记记录核对的中位数由 21.758 ms 降到 3.167 ms。优化移除了按记录重复查库，保留必要的系统重注册。数据来自本次单机短测，包含运行时、并发构建和虚拟化噪声，不外推为 Android 性能或整机加速倍数。

Android 14 x86_64 独立模拟器 PAOS_Alarm_Test_34 使用软件 CPU 模拟，无硬件加速，宿主音频输出关闭。首轮两条系统事件已发出，测试在规定时限内未观察到双实例入队，计为一次失败。增加诊断和测试等待预算后按同样的系统调度路径复测通过。下表使用设备 UTC 的 epoch 毫秒，播放列为应用中播放器执行开始的时间，无法验证物理可听性。

| 实例 | 计划 | Receiver | 播放开始 | 接收偏差 ms | 播放偏差 ms | 处理 |
|---|---:|---:|---:|---:|---:|---|
| 一次性 | 1798302600000 | 1798302600227 | 1798302606357 | +227 | +6357 | 通知贪睡，注册 5 分钟相对计划 |
| 每日 | 1798302600000 | 1798302606655 | 1798302619804 | +6655 | +19804 | 等前一条处理后播放，通知关闭并确认次日计划 |

真实测试确认了贪睡注册，未等待五分钟后的二次响铃。软件模拟器的冷启动和排队偏差明显。样本不足以给出可靠的漏响概率或物理手机时延。

## 真实 Binder 与自动化边界

在独立模拟器上安装已签名的应用和测试 APK，按类执行。两次未授权绑定测试均通过。不同签名的应用不能绑定，同签名且持有 BIND_AGENT_APP 的非网关应用也被拒绝。

`AlarmBinderE2eTest.calendarTodoAndFollowupThroughAgentRuntime` 本次设备复测通过。测试脚本读取实际 Calendar 结果，计算提前一小时的当地时刻，经现有 AgentRuntime 和安全执行器创建 Alarm 与晨跑 Todo，再查刚才的目标并修改贪睡。只读建议阶段核对无写入。业务结果经过真实 Binder 和私有数据库，模型选择和审批应答由测试代码确定性提供。该结果验证执行链路，不能证明自然语言理解或生产模型不会猜测。

初次执行时冷启动超过默认发现时限，随后也观察到一次 EXECUTION_TIMEOUT。模拟器上允许用 `-e alarmColdStartMs 90000` 扩展测试发现预算，生产路径和后续工具调用沿用原超时。复测还修正了测试断言，只检查 Alarm 的默认授权范围，避免无关测试应用提供的免授权工具影响结果。设备冷启动失败历史不能从结论中排除。

`discoveryApprovalReplayAndCrud` 以 SCHEDULED 预期单独复测通过。该用例覆盖默认拒绝、审批取消、审批期间撤权、写入幂等与冲突、读回版本与配置、启用、系统下一闹钟、删除及重放。代际测试传入故意过时的 expectedAppInstanceGeneration，验证了拒绝，未执行物理重装。

在模拟器撤销 POST_NOTIFICATIONS 后，第一次冷启动发现超时。打开 Alarm 后用 NOTIFICATIONS_DISABLED 预期重跑同一用例，通过。写入已保存、状态 ERROR、registered=false，下一闹钟不包含未注册记录。测试结束发出恢复通知授权命令，未另行核实恢复后的真实到期事件。

按不同用例分别复测后，实际 Android 测试通过的项目包括 1 项系统投递、2 项通知与音源、2 项不同调用身份的拒绝、1 项跨应用执行，以及同一 Binder CRUD 用例的授权和拒绝两种配置。结果来自分项运行，未将首轮失败记录为通过，未跑完整的 e2e-verify.sh。该模拟器在启动应用时还出现过系统界面无响应，启动命令先超时，后由系统日志确认主页显示。硬件加速缺失时的时延和冷启动结论仅适用于此环境。

## 设备和模型边界

本轮没有验证 Xiaomi 的自启动和长期后台策略。真实重启首解锁前的送达、设备校时与 DST、进程回收、锁屏交互、低电量整夜、实际振动、勿扰与音量组合、OEM 音源失效、升级和重装、旧六应用全套设备 E2E 仍待逐项实测。Direct Boot 的主机模拟验证了状态和隐私，不能代替真机加密区首次解锁测试。自然语言歧义、条件判断、跨应用查重及所有列出的自由表达仍需授权模型实测。

目前不建议直接作为唯一叫醒保障。系统授权、锁屏通知、音频焦点、设备音量、勿扰、闹钟配额和厂商后台限制都可能影响实际响铃。关机或用户强行停止后无送达保证。数据库与系统注册间存在可恢复但非原子的窗口，恢复前若已经到期可能漏响。系统突然结束活动中的响铃进程时，下次核对将其标为错过，避免重放旧响铃。
