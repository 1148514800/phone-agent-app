# PAOS 闹钟 0.1.2

`com.paos.alarm` · AAP `paos.alarm` · versionCode 2 · minSdk 26 · targetSdk 35

| 简体中文 · 浅色 | English · Dark |
|---|---|
| ![中文首页](images/alarm/home-zh.png) | ![English home](images/alarm/home-en.png) |

截图来自 API 34 Robolectric 的原生绘制。示例中的静音警告取自主机测试音频环境。

## 使用

单独安装 Alarm 即可离线使用。打开右上角设置，确认通知、闹钟权限、全屏显示、音量、勿扰和后台限制。点击加号选时间，选择具体日期或星期。周一至周五、周六日仅代表星期组合。选择系统铃声或内置提示音，可试听、启用渐强和振动。贪睡可设 5、10 或 15 分钟，默认 5 分钟。通过开关启停，点击行编辑，垃圾桶删除前确认。重新启用已经过去的一次性闹钟时，需明确选定新日期。

首页显示最近已注册的计划。时间按分钟更新，离开页面停止刷新。新建时缺少精确调度权限或可见通知，配置会保存并明确提示未注册。对已注册的闹钟，关闭通知或频道后保留可用的系统计划并提示操作受限。若在通知受限时到期，可以打开 Alarm 操作当前响铃。请恢复通知并回到应用核对。全屏受限时通过高优先级通知操作。静音、勿扰、频道重要性和系统后台策略可能改变实际体验。应用不修改音量或系统策略。

## 时间与状态

- 保存一次性计划时固化当地 ISO 日期，未指定日期就选下一个未来的该时分。指定日期和每周重复都跟随设备时区。重复掩码最低位为周一，127 为每天。
- 使用 `java.time` 和可注入的 `Clock`。当地时间落入夏令时缺口时按缺口长度向后平移。秋季重叠小时只使用第一次出现的偏移。已经消费的当地日期作为下界，回拨不会重放同一天。相对创建向上取整到分钟，若目标落在无法表示的第二个重叠分钟则拒绝。
- 收到有效事件立即消费当前 token。重复计划在开始响铃前计算并注册下一次。关闭只结束本次，单次完成后停用。十分钟未操作、服务未能启动或重建时发现上次会话已经丢失，记为错过。重复计划保留 `lastOutcome`。超过两分钟的迟到事件不补响。宽限只适用于之前已计划的时刻。
- 贪睡以 `elapsedRealtime` 的相对期限重新注册。调整系统时间后以剩余时长修正展示，跨重启以持久化的绝对到期时间恢复。贪睡期间保留原星期规则，早于贪睡期限的下一次常规闹钟优先。Android 的空闲模式配额可能延后贪睡。
- 状态为 DISABLED、PENDING、SCHEDULED、RINGING、SNOOZED、COMPLETED、MISSED、ERROR。配置 revision 与系统事件 token 分开。响铃中的重复记录可同时有下一次触发时间。所有进入响铃、贪睡、关闭、超时和失败的转换都校验当前实例。

## 持久化与恢复

凭据保护区的私有 Room 保存配置、状态、最近一次实例和 AAP 写入回执。每个安装数据实例有 SDK 代际与 Room UUID。最多 128 个闹钟。回执只保留最近 2048 项，含按调用者、工具和幂等键区分的摘要以及最小结果，不保留标题、具体时刻或铃声。超出窗口的请求需要先重新读取核对。

一个进程、一把互斥锁串行化前端、系统事件和 Binder 写入。修改或删除时先移出旧镜像，保留旧系统计划到 Room 提交成功。失败时尝试恢复镜像。Room 在一个事务中提交配置意图和幂等回执，随后撤销旧事件，写最小启动镜像、调用系统、落盘注册结果。实际系统调用返回前不会确认注册。崩溃留下 PENDING 时，在下个恢复点重试相同身份并复核回执。Android 没有可与 SQLite 共用的提交事务，崩溃到恢复点之间仍可能漏响。

设备保护区仅有受限的 `BootPlan`，包括不透明 ID、版本、当地重复规则、必要时钟、实例状态与响铃选项。标签、自选铃声 URI、写请求均不复制。首次解锁前优先使用系统默认音或内置音。运行期转换先保存最小镜像，解锁后只接受匹配 revision，合并回 Room 并清除停用及孤立项。备份与设备迁移均排除本应用数据。

开机、首次解锁、覆盖安装、系统时间或时区更改、精确权限重新授予和前台恢复都会重核。只有已启用的闹钟参与整批恢复。普通单次投递按 ID 查询，使用显式不可变的 `paos-alarm://fire/{id}/{revision}/{token}`。旧事件、重复点击、已删除或停用的目标均无效。普通计划使用 `setAlarmClock`，贪睡使用 `setExactAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP)`。不设周期任务。启动广播只重建系统计划。

0.1.2 使用 [PendingIntent.getForegroundService](https://developer.android.com/reference/android/app/PendingIntent#getForegroundService(android.content.Context,int,android.content.Intent,int))，将 [AlarmManager 精确事件](https://developer.android.com/reference/android/app/AlarmManager)直接交给非导出的 RingService。曾在软件模拟器发现进程冷启动后先打开 Room 再申请前台服务会错过系统允许的启动窗口。现在服务先提交不带操作和私人内容的通知，短时持锁核对 ID、revision、token 和触发时间。只有验证成功才能进入输出队列、打开全屏或提供贪睡与关闭。旧广播入口只用于早期版本遗留的系统事件，仍使用相同校验。启动广播不会启动播放服务。系统拒绝启动进程时应用没有机会执行，已进入服务但前台提升被拒时尽力记录错过。服务只在核对事件和响铃期间存在，前台后申请闹钟音频焦点。不同闹钟按到达顺序排队，共用一套输出。每个队首独立计时，只有当前 token 能通过通知按钮操作。系统音读取或解码失败、准备超时会切到本地生成的非音乐提示音。播放启动时间来自播放器调用成功，不代表麦克风证实有声。播放器、音频焦点、振动、通知和限时唤醒锁随会话结束释放。锁屏和通知不显示私人标签。

0.1.2 在系统投递、恢复和响铃操作的冷启动路径中先确认凭据区数据库能打开。若首次解锁和数据库就绪之间出现短暂空窗，使用已有的设备保护镜像。普通配置编辑仍要求数据库可写，已经开始的变更不会因为数据库故障改走另一份数据。

## 注册、贪睡与输出异常

- 查询复用当次进程已核对的状态。系统最近拒绝过注册时，按失败 ID 重试。系统注册返回后再次核对精确调度和通知状态。若中途失去精确权限，撤销候选并标明异常。若仅丢失通知能力，保留系统闹钟并明确提示操作受限。权限变化、重启、时间或时区变化、覆盖安装和界面恢复会触发完整核对。
- 贪睡先在设备保护区保存不含标签和 URI 的当前及候选计划。原播放器保持工作，下一次常规计划保留。注册新计划前后都检查权限，确认 Room 和启动镜像后才移除队首。失败时撤销候选并提示，可以重试或直接关闭。首解锁前只更新启动镜像。进程重建后按 revision 和 token 恢复已记录的意图，已经错过的计划按宽限处理。
- 失去焦点时暂停。临时丢失或延迟最多等待 10 秒，焦点拒绝、永久丢失和备用音失败均上报。只有振动可用时显示降级。完全无输出时结束该实例、记录失败并让下一个实例继续。音频焦点、播放器启动、系统实际输出、用户听见是不同观测点。静音和勿扰可能由外部条件改变。
- Android 在禁止通知后仍允许合规的前台服务启动。系统可能隐藏通知栏中的操作，全屏权限也有独立限制。用户可以从应用进入响铃页。详见 [Android 通知授权](https://developer.android.com/develop/ui/compose/notifications/notification-permission)和[音频焦点](https://developer.android.com/media/optimize/audio-focus)。

## Android 权限

| 声明 | 用途 |
|---|---|
| SCHEDULE_EXACT_ALARM，maxSdk 32 | Android 12 / 12L 的精确闹钟特殊访问。26–30 无此运行时门槛 |
| USE_EXACT_ALARM | 33 起闹钟核心用途。分发需满足商店政策，注册前仍实时检查 |
| POST_NOTIFICATIONS | 33 起由用户授权，提供可见响铃及操作 |
| USE_FULL_SCREEN_INTENT | 锁屏响铃。34 起检查可用性，不可用时退回通知 |
| RECEIVE_BOOT_COMPLETED | 恢复首解锁前后的计划 |
| FOREGROUND_SERVICE、FOREGROUND_SERVICE_MEDIA_PLAYBACK | 限时的媒体播放前台服务 |
| WAKE_LOCK | 受限的广播处理和响铃期保持 CPU 工作 |
| VIBRATE | 遵循每条闹钟的振动开关 |

导出项为启动页、受签名权限保护的 AAP 服务及 SDK 唤醒页。没有网络、无障碍、定位、麦克风、摄像头或广泛媒体权限。参考 [Android 精确闹钟](https://developer.android.com/develop/background-work/services/alarms)、[Android 14 精确访问](https://developer.android.com/about/versions/14/changes/schedule-exact-alarms)、[Direct Boot](https://developer.android.com/privacy-and-security/direct-boot)、[前台服务类型及启动限制](https://developer.android.com/develop/background-work/services/fgs/service-types)、[全屏通知权限](https://developer.android.com/about/versions/14/behavior-changes-14)。

## AAP 0.1

安装同签名 Phone Agent，刷新应用目录，在权限中心单独授权。本地响铃不依赖这些权限。所有结果按 PRIVATE_CONTENT 处理，云端传输另行授权。工具通过现有 AgentAapService、注册表、网关和安全执行器调用。禁止 Agent 取消正在响铃的实例。SDK 在进入工具前核对调用 UID、签名、权限及预期数据代际。

| 工具 | 权限 | 参数与语义 |
|---|---|---|
| alarm.list | alarm.read | 可选 label 子串、当地 date、limit 1–20、offset 0–128。按日期包含匹配的重复项 |
| alarm.get | alarm.read | alarmId，返回有版本的配置和状态 |
| alarm.next | alarm.read | 无参数。返回最近已注册计划或空 |
| alarm.create | alarm.write | hour 0–23、minute 0–59，可带 date 或 ISO weekdays 数组。也可单独用 inMinutes 1–1440 |
| alarm.update | alarm.write | alarmId、expectedRevision 和需要修改的字段 |
| alarm.set_enabled | alarm.write | alarmId、expectedRevision、enabled |
| alarm.delete | alarm.delete | alarmId、expectedRevision，经破坏性操作审批 |

名称 label 最多 120 个 UTF-16 代码单元，铃声仅允许 default 或 fallback，另有 vibrate、gradual、snoozeMinutes 和 enabled。完整中英文输入输出约束在 [AlarmSchemas.kt](../android/apps/alarm/src/main/kotlin/com/paos/alarm/agent/AlarmSchemas.kt)。写入使用 idempotencyKey，回执提供通用 id、alarmId、revision、saved、registered、deleted、state、issue、matchesRequest。应用在本地用最新记录与请求比对，重放保留原操作身份。若读取失败或 revision 已变化，返回未核实状态，不向只写调用者暴露时刻或标签。ID 和版本冲突、过去日期、歧义时间或正在响铃等业务错误由结构化 reason 说明。

`saved=true` 只确认配置落盘。启用目标须同时满足请求匹配、当前状态为已登记、`registered=true` 且无异常。停用、删除和明确停用的新建按各自目标核对。ERROR 及 EXACT_DENIED、NOTIFICATIONS_DISABLED、CHANNEL_BLOCKED、SCHEDULE_FAILED 要提示检查。实际开始播放另看 `playbackStarted`。下一次登记不保证设备一定有声。

## 跨应用验收语句

| 用户请求 | 预期操作 |
|---|---|
| 查看明天首个日程，提前一小时叫我 | 查日程，按手机时区计算日期，查重后创建。无起点或歧义时澄清 |
| 明天上午有会议才设七点闹钟 | 先读取会议，条件不成立时不写入 |
| 明早七点叫我起床，添加晨跑待办 | 经各自授权后分别执行并核实，分别报告结果 |
| 综合明天日程、待办、闹钟，建议是否提前起床 | 仅读取授权数据和建议，不创建 |
| 把刚才那个改到七点半、把起床闹钟贪睡改成十分钟 | 读取引用或按标签查找，唯一匹配后带最新 revision 修改，多项则澄清 |

这些是现有运行时的验收目标，实际验证分级见[报告](ALARM_0_1_2_REPORT.md)和[协作指南](ALARM_CROSS_APP_COLLABORATION.md)。无持续监控，日程后续变更不会自动改动闹钟。
