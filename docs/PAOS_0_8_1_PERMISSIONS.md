# PAOS 0.8.1 历史权限与签名兼容性

## 旧提示的原因

历史专用模拟器升级前只核对权限账本状态位和完整性，未导出用户授权内容。发现 schemaVersion 2、migration COMPLETED、explicitOnly=true，mutationPending 和 pendingCleanup 均为 false，独立 guard 的 seal 与记录匹配。UI 将持续生效的显式授权模式显示为当前记录校验失败。此状态足以解释提示。原始触发事件没有可追溯原因字段，无法断言当时发生了写入中断、密钥损坏、签名变化或哪次升级故障。

[AutonomousGrantLedger](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/security/AutonomousGrantLedger.kt) 以独立偏好存储和 SHA-256 一致性标记识别缺失、损坏或未完成提交。此摘要未加密、没有密钥，不能作为抵御任意本地篡改的认证签名。该记录的校验不依靠 Android Keystore 解密。模型配置、记忆等其他受保护存储应分别诊断。没有清除账本或密钥，也没有重签。仅修正中英文提示，恢复后继续要求明确授权。

## 同签覆盖实测

1. 新建 API 35 专用环境，安装 macOS 0.8.0 套件，用合成数据初始化 Expense 0.1.0。测试通过应用权限协调入口保留 expense.read，授予再撤销 notes.read 和模拟供应方的 PRIVATE_CONTENT 外传授权。确认旧版本能读到当天 CNY 19.84，显式恢复模式为关。
2. 用 0.8.1 八包覆盖安装，不清数据。分别运行 ExpensePilotTest.upgrade 的 old/new 阶段，均通过。新进程读取相同合计、本地授权仍有效，已撤销两项仍拒绝，未触发恢复模式。验证结束后主动撤回该测试的 Expense 读取。旧版建立的四条合成记录由后续真实查询再次核对。
3. 历史模拟器的 Phase383AuthorityRecoveryE2eTest 三项通过。隔离测试存储覆盖撤权提交失败阻断复活、旧版迁移仅保留符合条件的授权、损坏后隔离并要求重新授权。无授权、外传拒绝、撤销后重读也分别测试。未模拟真机恢复出厂、厂商备份回滚或硬件密钥丢失。

## 交付签名

| 对象 | SHA-256 或状态 |
|---|---|
| 本次八个 debug APK，与 macOS 0.8.0 相同 | c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df |
| Windows 0.7.2 | 724c231dd0eac8f52aa33efa84fad92e86135ebef8ab8489c3b7aefc4520cd91 |
| 从上述 Windows 包直接覆盖 | BLOCKED，未使用替代签名或卸载 |
| 用户手机当前证书与升级 | UNVERIFIED，未操作物理手机 |

[scripts/build.sh](../scripts/build.sh) 构建前核对现有 signing.properties、真实证书及两份历史交付清单。可用 PAOS_EXPECTED_CERT_SHA256 显式指定合法目标摘要，不一致时严格升级检查退出 2。未提供目标时安装兼容性为 UNVERIFIED。构建后 verify_signing.py --suite 用 apksigner 和 aapt2 检查八个唯一包名及实际单一签名。签名密码通过子进程环境传入 keytool。跨开发机交付需经授权安全配置同一合法原签，仓库和套件不携带私钥。[逐包哈希](evidence/paos-0.8.1/verification.json)
