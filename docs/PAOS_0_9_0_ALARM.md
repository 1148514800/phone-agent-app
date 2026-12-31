# PAOS 0.9.0 闹钟可靠性复核

**PAOS Alarm 0.1.2（3）继续保留为候选版。重要事项请同时使用系统闹钟。** 本轮只改测试及验收脚本。没有新的冷启动响铃通过记录，不能用助手的调度成功、系统唤醒或模型回复代替最终验收。

|层级|本轮证据及边界|
|---|---|
|离线证据检查|5/5 通过。逐次读取历史失败，另用构造的时间线检查缺项、错序、错误对象、超时、仅振动及用数据库字段冒充现场观察。|
|主机逻辑|Robolectric 专项 21/21，含 AlarmHostTest 17 项、RingAudioFaultTest 2 项和 RingNotificationTest 2 项。新增锁定重启时变更时区、解锁后合并，以及两个同时到期闹钟的错序与迟到音频回调。全仓 JVM 结果见[本轮交付报告](PAOS_0_9_0_REPORT.md)。模拟的进程、时钟和音频不证明 Android 实际投递。|
|隔离 Android|**BLOCKED**。本机 Windows 缺少硬件加速，上轮软件模拟器有系统服务崩溃。没有可用、已授权的加速设备。本轮有效设备样本为 0，漏响率、重复响铃率和实际时延无新估计。|
|小米 15 Pro|**PENDING**。未连接手机，系统版本、签名、锁屏、后台策略、低电量及实际可听性均未确认。|

## 历史记录重新核对

以下仅来自 [0.1.2 实测](ALARM_0_1_2_REPORT.md)，设备是 API 34 软件模拟器，未接宿主音频输出。旧包 SHA-256 为 `2837ed8b6480961785e2487e77994fb6c641da380ae83630803f3d8ebcf441a8`。本轮即使应用版本号相同，也不沿用其通过结论。

- [同时投递和贪睡](evidence/alarm-0.1.2/delivery.txt)的首轮[测试读取通知失败](evidence/alarm-0.1.2/initial-delivery-instrumentation.txt)。随后一次完整测试用时 408.669 秒。同刻两次接收偏差为 +755 和 +1,540 毫秒，应用记录的播放偏差为 +14,753 和 +41,954 毫秒，第二项含排队。真实等待贪睡后复响的接收和播放偏差分别为 +437、+7,253 毫秒。此轮通过通知完成操作，应用进程内有仪器测试在运行。
- 回收测试的[第一次](evidence/alarm-0.1.2/reclaim-attempt1.txt)、[第二次](evidence/alarm-0.1.2/reclaim-attempt2.txt)及[第五次](evidence/alarm-0.1.2/recovery-setup-failure.txt)在准备或后台核验阶段失败，不能算成有效投递。下表另外三轮均已确认原进程消失且系统计划保留，均未完成正常关闭。

|历史轮次|到期后观察|结论|
|---|---|---|
|[3](evidence/alarm-0.1.2/recover3.json)|系统拉起新进程，未及时提升为前台服务，[系统记录 ANR](evidence/alarm-0.1.2/service-cold-start.txt)。|漏响，失败|
|[4](evidence/alarm-0.1.2/recover4.json)|+14.516 秒观察到前台服务。后续并发访问时发生 ANR。[系统音频记录](evidence/alarm-0.1.2/android-audio.txt)显示 +59.403 秒启动播放器，异常退出。|未正常关闭，失败|
|[6](evidence/alarm-0.1.2/recover6.json)|+6.227 秒应用收到事件，+7.184 秒观察到前台服务。系统播放器 +16.388 秒启动，应用记录 +16.515 秒，+18.001 秒首次独立观察到活动音轨。[最终记录](evidence/alarm-0.1.2/final-audio.txt)显示锁屏控件超时，十分钟后自动停播，释放音轨、服务和唤醒锁，Room 为 MISSED。|自动超时处理符合预期，正常关闭仍失败|

后两轮进行过 ART verify，不能替代首次安装冷启动。播放器活动不证明扬声器出声。旧模拟器负载和系统无响应会影响测试，现有记录无法定位 HyperOS 上的实际表现。

## 新验收约束

1. [原回收脚本](../scripts/verify_alarm_recovery.py)结合[助手仪器夹具](../android/phone-agent/src/androidTest/kotlin/com/paos/phoneagent/AlarmRecoveryFixture.kt)按需连接 Alarm。只有专用空白模拟器的 `reclaim` 模式验证独立冷启动。先比对 AlarmManager 计划和所有者，解除绑定，确认已回桌面，普通回收后两次核实原 PID 不存在及原计划保留。禁止使用强制停止替代。到期后必须先见新 PID、前台服务和唯一活动闹钟音频，才可打开界面及重连。单独的 kill 或覆盖模式不足以证明无人干预的冷启动播放。
2. 关闭时检查当前实例的播放回执和仍然活动的单个闹钟播放器。记录点击关闭的时间、观察到完成的时间，等音频与服务实际消失后再启动[独立数据库复核](../android/apps/alarm/src/androidTest/kotlin/com/paos/alarm/AlarmRecoveryEvidenceTest.kt)，防止仪器进程重启掩盖未释放。要求本次合成记录的 ID、随机标签、版本、触发时刻、播放时间及持久化结果匹配。仅振动、自动超时、错误 ID、无关闭证据或未确认清理均不能判为通过。观察时间只是探针的观测上界。
3. [系统投递测试](../android/apps/alarm/src/androidTest/kotlin/com/paos/alarm/ring/AlarmDeliveryTest.kt)绑定两个同刻通知事件和持久化实例，验证单播放器、通知操作和次日重复计划。以单调时钟记录贪睡请求及到期时限，要求相差至少 300,000 毫秒，再观察同一贪睡实例实际复响、关闭并释放。只看注册记录或缩短等待不能通过。
4. 保留每次结果、设备环境、APK 摘要及音轨起止。按计划、接收、播放、实际听见、操作与释放分列。重启、首次解锁前及解锁合并、精确权限变化、通知或全屏限制、时区变更和真实锁屏须另跑[设备矩阵](ALARM_DEVICE_VALIDATION.md)。不得把模拟时钟调整、睡眠标记或授权变化测试算作真实硬件结论。不得擅改音量、勿扰或厂商后台限制。

离线复核无需设备，可在项目根目录执行 `python -B -m unittest discover -s scripts -p "test_verify_alarm_recovery.py"`。主机专项使用 `gradle -I scripts/alarm-host.gradle :android:apps:alarm:testDebugUnitTest --tests "*AlarmHostTest" --tests "*RingAudioFaultTest" --tests "*RingNotificationTest" --rerun`。实机部分待授权后以非关键测试任务核对听感和操作，故障注入只限专用虚拟设备。
