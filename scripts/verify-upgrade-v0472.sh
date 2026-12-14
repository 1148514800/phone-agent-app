#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/upgrade-test.sh"

mkdir -p "$PAOS_LOGS_DIR"
LOG_FILE="$PAOS_LOGS_DIR/upgrade-v0472-to-v0481-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee -a "$LOG_FILE") 2>&1
MODEL="Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"
[[ -f "$PAOS_ENV_ROOT/models/$MODEL" ]] || { echo "Missing model $MODEL" >&2; exit 1; }
./scripts/emulator.sh start --headless
STOP_EMULATOR=1
for arg in "$@"; do
  if [[ "$arg" == --keep-emulator ]]; then STOP_EMULATOR=0; fi
done
prepare_upgrade 0.4.7.2 14 325610342e00829b01052f2333a08cb200972f7f \
  0.4.8.1 16 f576be9c3f5742f6e729830110b0842ed4e2d56e

for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
  device shell settings put global "$setting" 0
done
device logcat -c
STAGED_MODEL="/data/local/tmp/$MODEL"
device push "$PAOS_ENV_ROOT/models/$MODEL" "$STAGED_MODEL"
upgrade_test Phase34SessionHistoryStreamingAndVoiceE2eTest#test1StrictTriAppJointPlanningOverRealSseStreamingVerifiesToolOutputsAndDatabases
upgrade_test Phase35ProactiveAndPreFixesE2eTest#test2RealWorkManagerAutoTriggerLocalRuleZeroModelAndEncryptedSqliteAudit
upgrade_test Phase36MemoryAndPreFixesE2eTest#test2MemoryCrudEncryptionAuditSecretRejectionConflictUpdateAndLocalZeroHttpQuery
upgrade_test Phase372SecurityAndToolRegressionE2eTest#test1_e2eRetroactivePrivilegeDenialNonResurrectionAndKeystoreCredentialRotation

# 5. Seed real OS per-app zh-CN locale & a genuine v0.4.7.2 legacy v1 paired peer + legacy v1 remote grant!
device shell cmd locale set-app-locales com.paos.phoneagent --locales zh-CN
device shell "run-as com.paos.phoneagent mkdir -p shared_prefs"
cat <<'EOF' | device shell "run-as com.paos.phoneagent tee shared_prefs/paos_trusted_devices.xml >/dev/null"
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="peers_json">{&quot;peers&quot;:[{&quot;deviceId&quot;:&quot;mac-legacy-v0472&quot;,&quot;deviceName&quot;:&quot;LegacyMacV0472&quot;,&quot;deviceType&quot;:&quot;MAC_DESKTOP&quot;,&quot;certSha256&quot;:&quot;aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa&quot;,&quot;certPem&quot;:&quot;-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----&quot;,&quot;endpointUrl&quot;:&quot;https://127.0.0.1:18443&quot;}]}</string>
</map>
EOF
cat <<'EOF' | device shell "run-as com.paos.phoneagent tee shared_prefs/paos_device_permissions.xml >/dev/null"
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="snapshot_json">{&quot;toolGrants&quot;:[&quot;mac-legacy-v0472|paos.notes|notes.list&quot;],&quot;egressGrants&quot;:[],&quot;boundToolGrants&quot;:[{&quot;peerDeviceId&quot;:&quot;mac-legacy-v0472&quot;,&quot;appId&quot;:&quot;paos.notes&quot;,&quot;toolName&quot;:&quot;notes.list&quot;,&quot;peerCertSha256&quot;:&quot;aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa&quot;,&quot;grantSchemaVersion&quot;:1}],&quot;boundEgressGrants&quot;:[]}</string>
</map>
EOF

device shell am force-stop com.paos.phoneagent

upgrade_in_place
upgrade_test Phase381FinalAcceptanceE2eTest#test3_verifyPostUpgradeFromV0472PreservesDataAndRejectsLegacyGrants
device logcat -d -s PAOS_PHASE381_UPGRADE_V0472:I
echo "=== Cross-Version In-Place Upgrade Verification (v0.4.7.2 -> v0.4.8.1): PASSED ==="
