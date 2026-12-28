# Phone Agent v0.6.2 全项目回归、性能非退化与七包核验报告

生产快照：`e278fd421c84e9221fd44854d0234e88942b565f`（`Phone Agent 0.6.2 / versionCode 30`，AAP `v0.1`）。
构建环境：macOS 隔离开发环境（`.dev-env`）、Temurin JDK 17、Gradle 8.9、Android Build Tools `35.0.0`、既有隔离开发签名配置。全程未访问物理手机，未卸载任何旧包，未清理用户数据，未推送远程仓库。

---

## 一、全仓 19 模块单元测试（`--rerun`）

全部 19 个 Gradle 模块显式 `--rerun` 执行完毕：**合计 625 项，605 通过、20 跳过、0 失败、0 错误**。20 项跳过均为 `:android:model-openai-compatible:test` 中依赖外部真实云模型凭据（`PAOS_BENCH_*`）的评测用例。

| 模块任务 | 通过 | 跳过 | 失败/错误 | 相对 v0.6.1 变化 |
| --- | ---: | ---: | ---: | --- |
| `:android:protocol-core:test` | 7 | 0 | 0 | 持平 |
| `:android:memory-core:test` | 10 | 0 | 0 | 持平 |
| `:android:agent-core:test` | 250 | 0 | 0 | `+7`（新增 `DynamicCapabilityClosureTest`） |
| `:android:model-openai-compatible:test` | 24 | 20 | 0 | 持平（20 项真实云评测缺凭据跳过） |
| `:android:transport-binder:testDebugUnitTest` | 12 | 0 | 0 | 持平 |
| `:android:agent-sdk:testDebugUnitTest` | 1 | 0 | 0 | 持平 |
| `:android:app-locale:testDebugUnitTest` | 1 | 0 | 0 | 持平 |
| `:android:phone-gateway:testDebugUnitTest` | 40 | 0 | 0 | 持平（`SharedPrefsPermissionStoreTest` 扩充纪元断言） |
| `:android:phone-agent:testDebugUnitTest` | 91 | 0 | 0 | 持平 |
| `:android:apps:notes:testDebugUnitTest` | 1 | 0 | 0 | 冻结持平 |
| `:android:apps:todo:testDebugUnitTest` | 2 | 0 | 0 | 冻结持平 |
| `:android:apps:calendar:testDebugUnitTest` | 9 | 0 | 0 | 冻结持平 |
| `:android:apps:camera:testDebugUnitTest` | 48 | 0 | 0 | 冻结持平 |
| `:android:apps:gallery:testDebugUnitTest` | 41 | 0 | 0 | 冻结持平 |
| `:android:apps:alarm:testDebugUnitTest` | 37 | 0 | 0 | 冻结持平 |
| `:network-core:test` | 8 | 0 | 0 | macOS 执行 POSIX 权限用例（较 Windows `+1`） |
| `:transport-https:test` | 20 | 0 | 0 | 持平 |
| `:desktop-gateway:test` | 1 | 0 | 0 | 持平 |
| `:desktop-cli:test` | 2 | 0 | 0 | 持平 |
| **合计** | **605** | **20** | **0** | **`+8` 通过 / `0` 失败** |

---

## 二、补充 Android 主机测试（Robolectric）、预检、Lint 与测试包编译

三个独立 init 脚本（未向生产包引入 Robolectric 依赖）显式 `--rerun` 全部通过。下表同时给出任务总运行数与**不与上表重复的主机专属用例数**：

| 套件 | 主机专属类与通过数 | 非重叠主机通过 | 跳过 | 失败 |
| --- | --- | ---: | ---: | ---: |
| `ipc-host.gradle`（`transport-binder` + `phone-gateway`） | `BinderQueuedRevocationHostTest` (11), `IpcIdentityHostTest` (10) | **21** | 0 | 0 |
| `alarm-host.gradle`（`apps:alarm` + `apps:calendar`） | `AlarmHostTest` (15), `AlarmUiTest` (5), `AlarmHandoffUiTest` (1), `ChineseAlarmScreensTest` (1), `EnglishAlarmScreensTest` (1), `RingAudioFaultTest` (2), `RingNotificationTest` (2), `CalendarAlarmShortcutTest` (1); `AlarmDeliveryTest` (1 skip) | **28** | 1 | 0 |
| `motion-host.gradle`（`phone-agent`） | `ChatMotionHostTest` (1), `DisclosureMotionHostTest` (1), `MotionHostTest` (1) | **3** | 0 | 0 |
| **非重叠主机测试合计** | — | **52** | **1** | **0** |

其他自动化检验：
- **28 项智能协作预检**（`python3 -B scripts/alarm_benchmark_preflight.py`，固定 `kotlin-reflect` 版本匹配项目 Kotlin `2.1.21`）：独立连续执行 **3 轮**，每轮 **28/28 项达到预期终态**（含 22 项基础协作脚本、16/17 号视觉交接暂停边界与 4 项来源反例，无补跑拼接）。
- **Python 统计脚本单测**（`python3 -m unittest discover -s scripts -p "test_*.py"`）：**17/17 通过**（`0.024s`）。
- **Android 仪器测试源码编译**（`:android:phone-agent:compileDebugAndroidTestKotlin`）：**通过**（确认全部更新为 `0.6.2 / 30` 的 4 个 Android E2E 测试文件编译无误；未运行 `connectedAndroidTest`）。
- **Android Lint**（`lintDebug`）：
  - `:android:transport-binder:lintDebug`：**0 errors**, 0 warnings
  - `:android:phone-gateway:lintDebug`：**0 errors**, 3 warnings
  - `:android:phone-agent:lintDebug`：**0 errors**, 84 warnings
  - 合计 **0 错误 / 87 警告**（与 v0.6.1 警告基线一致）。

---

## 三、性能非退化与资源检查（主机对照）

复用 `TaskComparisonTest`、`GatewayScaleTest`、`IpcIdentityHostTest` 与 `IpcContentionTest` 进行主机非退化检查（注：本机为 Apple Silicon MacBook Air，微秒绝对值不直接与 v0.6.1 的 Windows i7-14700KF 跨机对比，重点验证连接数、往返次数、模型调用数、锁争用与扩展趋势无退化）：

### 1. 任务连接数与模型调用次数（`PAOS_TASK`）

| 场景 | 冷启 `opened` / `active` | 热复用 `opened` / `active` | 工具调用 `calls` | 模型轮次 `models` | 结论 |
| --- | --- | --- | ---: | ---: | --- |
| `chat`（普通聊天） | `0 / 0` | `0 / 0` | 0 | 1 | 零业务连接、零额外模型调用 |
| `translate`（内联翻译） | `0 / 0` | `0 / 0` | 0 | 1 | 零业务连接、零额外模型调用 |
| `summarize`（内联摘要） | `0 / 0` | `0 / 0` | 0 | 1 | 零业务连接、零额外模型调用 |
| `write` / `todo` / `calendar` / `alarm` / `wide`（单 APP） | `1 / 1` | `0 / 1` | 1 | 2 | 零无关连接、零额外模型调用 |
| `three`（三 APP Slow Path） | `3 / 3` | `0 / 3` | 3 | 8 | 与 v0.6.1 完全一致 |

### 2. 合成扩展 p50（`PAOS_SCALE`，每格 10 次测量，单位 µs）

| 端点数 | `single` (opens=1) | `warm` (opens=0) | `three` (opens=3) | `full` (calls=0) | `degraded` (opens=1) |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 6 | 1,134.5 | 358.5 | 3,423.5 | 4,033.5 | 1,355.0 |
| 20 | 521.5 | 225.0 | 1,411.5 | 5,564.5 | 660.0 |
| 50 | 692.5 | 241.5 | 1,290.5 | 9,989.5 | 804.5 |

### 3. 安全开销与 IPC 隔离计数

```text
PAOS_SECURE_READ describe=0 manifests=1 calls=1
PAOS_PM calls=20 signed=80 version=0 services=20 active=1
PAOS_HOST IPC_QUEUE us n=40 p50=32 p95=55 max=98
PAOS_HOST PACKAGE_VERIFY us n=40 p50=39 p95=71 max=85
PAOS_HOST IPC us n=40 p50=97 p95=151 max=154
PAOS_IPC_IDLE cycles=50 permits=4 before=4 waitedMs=0 after=4
PAOS_IPC_STALL blocked=2 permits=2 healthy=20/20
PAOS_IDLE cycles=1..50 live=0 heapBytes=63598288..63629360
```

所有结构性指标（`describe=0`、`PAOS_PM calls=20`、`healthy=20/20`、`live=0`、`models` 与 `opened` 计数）均与 v0.6.1 持平，新增的派发边界授权与单调 `revocationEpoch` 未引入额外 `PackageManager` 或 IPC 往返。

---

## 四、七款 APP 完整构建与签名核验

从干净提交 `e278fd421c84e9221fd44854d0234e88942b565f` 构建并经 `aapt2` + `apksigner verify --verbose --print-certs` 核验（详见 [apk-verification.json](evidence/phone-agent-0.6.2/apk-verification.json)）：

| 应用 | 包名 | 版本 (`code`) | 体积 (B) | 签名方案 | 证书与 `BuildConfig` 一致 | SHA-256 |
| --- | --- | --- | ---: | --- | --- | --- |
| **Phone Agent** | `com.paos.phoneagent` | **0.6.2 (30)** | 62,255,941 | v2 | `c1bbd5ad...` ✓ | `4bd159f6996dda3e9ac2b07ea1736aac88504c8a82017f07fd09b8a0c2162963` |
| Notes（冻结） | `com.paos.notes` | 0.1.4 (5) | 18,825,176 | v2 | `c1bbd5ad...` ✓ | `8ea7bc81c3f052bd90f2f9b5b23aae4420fa6eefe530835626ec73ed2be22c89` |
| Todo（冻结） | `com.paos.todo` | 0.1.3 (4) | 18,855,585 | v2 | `c1bbd5ad...` ✓ | `46d2c8c035feb4cbfe51e24a29169a6cc0f925cc2252ff97062c799337aa85ab` |
| Calendar（冻结） | `com.paos.calendar` | 0.1.4 (5) | 18,373,971 | v2 | `c1bbd5ad...` ✓ | `5957676803232cb0b189e60539abaa09fc0d6079c0e7b441bcf5ffcb3694c838` |
| AI Camera（冻结） | `com.paos.camera` | 0.8.1 (10) | 19,271,862 | v2 | `c1bbd5ad...` ✓ | `e5d2051dda8d9664b930a9ab71b571d024a67b9166fa72ebe050f3cb6d4adac8` |
| AI Gallery（冻结） | `com.paos.gallery` | 0.5.1 (6) | 77,279,896 | v2 | `c1bbd5ad...` ✓ | `546f65b51fd064ffe9330732d95615642be2ee474c07eaf3c8a69816419d1230` |
| Alarm（冻结） | `com.paos.alarm` | 0.1.2 (3) | 18,492,489 | v2 | `c1bbd5ad...` ✓ | `507374f7b0a9980294281b4828b6a2e067354c9bff5b52ecb2e528f4d12d4834` |

负向测试包 `com.paos.untrusted.caller`（`0.1.0 / 1`，`2,455,532 B`）独立使用非信任签名 `4986adae199befe3...`，`desktop-cli` 同步构建成功。

---

## 五、保留的阻塞与待验证项

- **Android 模拟器 / 设备跨进程对比**：**BLOCKED**（继承 v0.6.1 停止条件，未执行无效软件模拟器反复重启）。
- **真实云端/本地/多模态模型评测**：**BLOCKED**（20 项真实云评测因缺少 `PAOS_BENCH_*` 跳过；未连接真实视觉端点）。
- **Xiaomi 15 Pro / HyperOS 物理手机验收**：**PENDING**（未经授权未操作物理手机）。
- **Alarm 0.1.2 冷启动漏响与后台回收**：**OPEN**（见 [ALARM_0_1_2_REPORT.md](ALARM_0_1_2_REPORT.md)）。
- **跨密钥历史升级（含 v0.5.2 异签及跨构建机密钥）**：**BLOCKED**（严格不卸载、不换钥、不清数据）。
