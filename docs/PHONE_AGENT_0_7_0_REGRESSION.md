# Phone Agent v0.7.0 安全收口、全项目回归、性能非退化与签名兼容性报告

- **生产构建快照**：`b636f1c13730b127b33f701d9d82001d4fe73436`（`Phone Agent 0.7.0 / versionCode 31`，AAP `v0.1`）
- **构建环境**：macOS 隔离开发环境（`.dev-env`）、Temurin JDK 17、Gradle 8.9、Android Build Tools `35.0.0`、既有隔离开发签名配置。全程未连接/操作物理手机，未卸载应用或清除数据，未推送远程仓库。

---

## 一、P0 历史遗留安全闭环核验

### 1. 读取回执三态安全校验（`PhoneGateway.kt`）
- 修复读取结果返回后仅显式处理 `DispatchAuthorizationResult.Denied` 而遗漏 `Unavailable` 的缺陷，完善 `Allowed` / `Denied` / `Unavailable` 三态完备分支：
  - `Denied`：撤销过期读结果并按权限拒绝处理。
  - `Unavailable`：撤销过期读结果、立即触发 `catalog.invalidate(appId, scope)`，返回 `APP_UNAVAILABLE`（明确标记 `dispatched=true, outcomeUnknown=false`），防止连接失效或包所有权漂移后的旧读取内容污染后续步骤。
- 确定性并发反例测试 [BinderQueuedRevocationHostTest.kt](../android/phone-gateway/src/ipcHostTest/kotlin/com/paos/gateway/BinderQueuedRevocationHostTest.kt) 新增 `postReadOwnershipDriftAndConnectionLossWithholdStaleReadResults`，通过可控 `identityRegistry` 漂移与中途 `onBindingDied()` 验证 **12/12 PASS**。

### 2. 核心代码规模控制（五个核心生产模块）
| 核心模块（`src/main/kotlin`） | v0.6.2 基线 | v0.7.0 实测 | 增量 |
| --- | ---: | ---: | ---: |
| `android/protocol-core` | 1,873 | 1,873 | `0` |
| `android/agent-core` | 18,912 | 19,537 | `+625` |
| `android/phone-gateway` | 2,058 | 2,085 | `+27` |
| `android/transport-binder` | 884 | 884 | `0` |
| `android/phone-agent` | 24,903 | 24,903 | `0` |
| **五核心模块合计** | **48,630** | **49,282** | **`+652`（`+1.34%`）** |

零新增业务 APP、零新增外部大模型/向量库/重型框架依赖。

---

## 二、全仓 19 模块单元测试（逐模块显式 `--rerun`）

全部 19 个 Gradle 模块逐一显式 `--rerun` 实测执行（零 `UP-TO-DATE` / `FROM-CACHE` 跳过）：**合计 633 项，612 通过、21 跳过、0 失败、0 错误**。21 项跳过全部为依赖外部真实云端凭据 `PAOS_BENCH_*` 的实测用例（`RealCloudLlmBenchmarkTest` 20 项 + `Phase070IntelligenceEvaluationTest.realCloudLlm86TaskIntelligenceEvaluation` 1 项）。

| 模块任务 | 通过 | 跳过 | 失败/错误 | 相对 v0.6.2 变化 |
| --- | ---: | ---: | ---: | --- |
| `:android:protocol-core:test` | 7 | 0 | 0 | 持平 |
| `:android:memory-core:test` | 10 | 0 | 0 | 持平 |
| `:android:agent-core:test` | 256 | 0 | 0 | `+6`（新增 `Phase070AgentIntelligenceTest`） |
| `:android:model-openai-compatible:test` | 25 | 21 | 0 | `+1` 通过（86 项工程评测套） / `+1` 跳过（86 项真实云评测缺凭据） |
| `:android:transport-binder:testDebugUnitTest` | 12 | 0 | 0 | 持平 |
| `:android:agent-sdk:testDebugUnitTest` | 1 | 0 | 0 | 持平 |
| `:android:app-locale:testDebugUnitTest` | 1 | 0 | 0 | 持平 |
| `:android:phone-gateway:testDebugUnitTest` | 40 | 0 | 0 | 持平 |
| `:android:phone-agent:testDebugUnitTest` | 91 | 0 | 0 | 持平 |
| `:android:apps:notes:testDebugUnitTest` | 1 | 0 | 0 | 冻结持平 |
| `:android:apps:todo:testDebugUnitTest` | 2 | 0 | 0 | 冻结持平 |
| `:android:apps:calendar:testDebugUnitTest` | 9 | 0 | 0 | 冻结持平 |
| `:android:apps:camera:testDebugUnitTest` | 48 | 0 | 0 | 冻结持平 |
| `:android:apps:gallery:testDebugUnitTest` | 41 | 0 | 0 | 冻结持平 |
| `:android:apps:alarm:testDebugUnitTest` | 37 | 0 | 0 | 冻结持平 |
| `:network-core:test` | 8 | 0 | 0 | 持平 |
| `:transport-https:test` | 20 | 0 | 0 | 持平 |
| `:desktop-gateway:test` | 1 | 0 | 0 | 持平 |
| `:desktop-cli:test` | 2 | 0 | 0 | 持平 |
| **合计** | **612** | **21** | **0** | **`+7` 通过 / `0` 失败** |

---

## 三、Android Robolectric 主机测试、预检、脚本测试、编译与 Lint

| 套件 / 检查项 | 覆盖内容 | 通过 | 跳过 | 失败 |
| --- | --- | ---: | ---: | ---: |
| `ipc-host.gradle`（`transport-binder` + `phone-gateway`） | `BinderQueuedRevocationHostTest` (12, +1), `IpcIdentityHostTest` (10) | **22** | 0 | 0 |
| `alarm-host.gradle`（`apps:alarm` + `apps:calendar`） | `AlarmHostTest` (15), `AlarmUiTest` (5), `AlarmHandoffUiTest` (1), `ChineseAlarmScreensTest` (1), `EnglishAlarmScreensTest` (1), `RingAudioFaultTest` (2), `RingNotificationTest` (2), `CalendarAlarmShortcutTest` (1); `AlarmDeliveryTest` (1 skip) | **28** | 1 | 0 |
| `motion-host.gradle`（`phone-agent`） | `ChatMotionHostTest` (1), `DisclosureMotionHostTest` (1), `MotionHostTest` (1) | **3** | 0 | 0 |
| **非重叠 Android 主机测试合计** | — | **53** | **1** | **0** |
| 28 项智能协作预检（`alarm_benchmark_preflight.py`） | 独立连续 3 轮，每轮 28/28 达标（含 16/17 交接暂停与 4 项来源反例） | **84/84** | 0 | 0 |
| Python 脚本单测（`scripts/test_*.py`） | 含新增 `test_verify_signing.py` (4) 与既有 17 项统计校验 | **21** | 0 | 0 |
| AndroidTest 源码编译（`:android:phone-agent:compileDebugAndroidTestKotlin`） | 4 个版本校验升级至 `0.7.0 / 31` 的仪器测试文件全部编译通过 | **PASS** | — | 0 |
| Android Lint（`transport-binder` / `phone-gateway` / `phone-agent`） | `0` errors / `0 + 3 + 84 = 87` warnings（与 v0.6.2 基线完全一致，零新增告警） | **0 err** | — | 0 |

---

## 四、性能非退化核验（主机实测）

### 1. 任务连接数、模型调用与提示词载荷（`PAOS_TASK`）
| 场景 | 冷启 `opened / active` | 热复用 `opened / active` | `calls` | `models` | `modelBytes` | 结论 |
| --- | --- | --- | ---: | ---: | ---: | --- |
| `chat` | `0 / 0` | `0 / 0` | 0 | 1 | 3,363 | 零业务连接、零额外模型调用 |
| `translate` | `0 / 0` | `0 / 0` | 0 | 1 | 3,380 | 零业务连接、零额外模型调用 |
| `summarize` | `0 / 0` | `0 / 0` | 0 | 1 | 3,405 | 零业务连接、零额外模型调用 |
| `write` / `todo` / `calendar` / `alarm` / `wide` | `1 / 1` | `0 / 1` | 1 | 2 | 9,891–31,449 | 零无关连接、零额外模型调用 |
| `three`（三 APP Slow Path） | `3 / 3` | `0 / 3` | 3 | 8 | 63,940 | 与 v0.6.2 完全一致 |

### 2. 合成扩展 p50（`PAOS_SCALE`，每格 10 次测量，单位 µs）
| 端点数 | `single` (opens=1) | `warm` (opens=0) | `three` (opens=3) | `full` (calls=0) | `degraded` (opens=1) |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 6 | 647.5 | 239.0 | 1,738.0 | 2,167.5 | 621.0 |
| 20 | 319.0 | 140.5 | 788.0 | 2,990.5 | 339.0 |
| 50 | 370.5 | 154.0 | 841.0 | 6,461.5 | 419.0 |

### 3. 安全开销与 IPC 隔离计数
```text
PAOS_SECURE_READ describe=0 manifests=1 calls=1
PAOS_PM calls=20 signed=80 version=0 services=20 active=1
PAOS_HOST IPC_QUEUE us n=40 p50=28 p95=35 max=43
PAOS_HOST PACKAGE_VERIFY us n=40 p50=23 p95=38 max=100
PAOS_HOST IPC us n=40 p50=67 p95=127 max=207
PAOS_IPC_IDLE cycles=50 permits=4 before=4 waitedMs=0 after=4
PAOS_IPC_STALL blocked=2 permits=2 healthy=20/20
PAOS_IDLE cycles=1..50 live=0 heapBytes=63570568..63588360
```
无任何结构性指标退化（`describe=0`、`PAOS_PM calls=20`、`healthy=20/20`、`live=0`）。

---

## 五、七款 APK 核验与统一签名兼容性报告

由干净生产提交 `b636f1c13730b127b33f701d9d82001d4fe73436` 执行 `./scripts/build.sh`（自动运行 `verify_signing.py` 构建前门禁），全部经 `aapt2` + `apksigner verify --verbose --print-certs` + `BuildConfig.PAOS_CERT_SHA256` 交叉核验（详见 [apk-verification.json](evidence/phone-agent-0.7.0/apk-verification.json)）：

| 应用 | 包名 | 版本 (`code`) | 体积 (B) | 签名方案 | 证书与 `BuildConfig` | APK SHA-256 |
| --- | --- | --- | ---: | --- | --- | --- |
| **Phone Agent** | `com.paos.phoneagent` | **0.7.0 (31)** | 62,337,861 | v2 | `c1bbd5ad...` ✓ | `3e8c0bc592842dad6c56681cf6d649ef90f772b51f931f7264c9b407fc909c40` |
| Notes（冻结） | `com.paos.notes` | 0.1.4 (5) | 18,825,176 | v2 | `c1bbd5ad...` ✓ | `8ea7bc81c3f052bd90f2f9b5b23aae4420fa6eefe530835626ec73ed2be22c89` |
| Todo（冻结） | `com.paos.todo` | 0.1.3 (4) | 18,855,585 | v2 | `c1bbd5ad...` ✓ | `46d2c8c035feb4cbfe51e24a29169a6cc0f925cc2252ff97062c799337aa85ab` |
| Calendar（冻结） | `com.paos.calendar` | 0.1.4 (5) | 18,373,971 | v2 | `c1bbd5ad...` ✓ | `5957676803232cb0b189e60539abaa09fc0d6079c0e7b441bcf5ffcb3694c838` |
| AI Camera（冻结） | `com.paos.camera` | 0.8.1 (10) | 19,271,862 | v2 | `c1bbd5ad...` ✓ | `e5d2051dda8d9664b930a9ab71b571d024a67b9166fa72ebe050f3cb6d4adac8` |
| AI Gallery（冻结） | `com.paos.gallery` | 0.5.1 (6) | 77,279,896 | v2 | `c1bbd5ad...` ✓ | `546f65b51fd064ffe9330732d95615642be2ee474c07eaf3c8a69816419d1230` |
| Alarm（冻结） | `com.paos.alarm` | 0.1.2 (3) | 18,492,489 | v2 | `c1bbd5ad...` ✓ | `507374f7b0a9980294281b4828b6a2e067354c9bff5b52ecb2e528f4d12d4834` |

负向测试包 `com.paos.untrusted.caller`（`0.1.0 / 1`，`2,455,532 B`）继续独立使用非信任签名 `4986adae199befe3...`，`desktop-cli` 同步构建成功。6 款冻结业务 APK 的 SHA-256 与 v0.6.2 逐比特完全一致。

### 签名与覆盖升级兼容性矩阵（[signing-compatibility.json](evidence/phone-agent-0.7.0/signing-compatibility.json)）
- **当前构建证书**：`c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df`（`signing.properties` 与实测 keystore 一致：`VERIFIED`）。
- **相对 `macos-0.6.2`（`c1bbd5ad...`）**：**`COMPATIBLE`** — 支持原地覆盖升级，无需卸载或清数据。
- **相对 `windows-0.6.1`（`724c231dd0eac8f52aa33efa84fad92e86135ebef8ab8489c3b7aefc4520cd91`）**：**`CROSS_SIGNED_UPGRADE_BLOCKED`** — 本机不持有 Windows `724c231d...` 对应合法私钥，按安全策略拒绝生成替代密钥、拒绝放宽签名校验、拒绝通过卸载或清数据绕过，故跨证书覆盖升级明确标记为 **`BLOCKED`**；可通过 `PAOS_EXPECTED_CERT_SHA256=<installed_cert> ./scripts/build.sh` 在构建前强制校验目标设备实际证书。

---

## 六、已知问题与阻塞事项汇总

| 项目 | 状态 | 边界说明 |
| --- | --- | --- |
| 真实云端模型智能评测（`PAOS_BENCH_*`） | **BLOCKED** | 缺少外部云模型凭据；已提供可复现 86 项与 20 项测试入口 |
| 真实 Android 跨进程 Binder 延迟实测 | **BLOCKED** | 本机 Robolectric/进程内 AIDL 不等同于真实多进程 Binder IPC |
| 物理手机（Xiaomi 15 Pro）安装与端到端真机验收 | **PENDING** | 未经用户授权不操作物理手机 |
| `windows-0.6.1`（`724c231d...`）跨证书原地覆盖升级 | **BLOCKED** | 缺少对应合法私钥，严禁卸载/清数据绕过 |
| Alarm `v0.1.2` 冷启动与后台响铃真机可靠性 | **OPEN** | 冻结模块既有待验收项，未越界修改 |
