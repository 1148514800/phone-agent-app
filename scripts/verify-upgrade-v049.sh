#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/upgrade-test.sh"

prepare_upgrade 0.4.9 19 ac0ce2dd7ac8a498a49e75e35428b62a555c38ad \
  0.4.9.1 20 d6fc6c3606056de931db114db42e279016d0d191

upgrade_test Phase39AutonomousAgentE2eTest#test1_threeAppAutonomousPlanReplanAndComposeUiBilingualScreenshots
upgrade_test Phase39AutonomousAgentE2eTest#test2_encryptedCheckpointPersistenceMigrationAndSafeRecovery

upgrade_in_place
upgrade_test Phase391CrashRecoveryAndClosureE2eTest#verifyLiveUpgradedFromV049State
upgrade_test Phase391CrashRecoveryAndClosureE2eTest#test1_roomMigration4To5EncryptedLedgerAndDeletedCheckpointTombstone
echo "=== Cross-Version In-Place Upgrade Verification (v0.4.9 -> v0.4.9.1): PASSED ==="
