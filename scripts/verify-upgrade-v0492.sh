#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/upgrade-test.sh"

prepare_upgrade 0.4.9.2 21 356a6f7a52c9d2ee74fb6009c64bf612b1659ada \
  0.5.0 22

upgrade_test Phase391CrashRecoveryAndClosureE2eTest#test4_phase392CorruptedLedgerRowFailClosedAndIdenticalArgsNotesInRealRoomDb
upgrade_test Phase391CrashRecoveryAndClosureE2eTest#test3a_seedRealCrashWindowBeforeForceStop

upgrade_in_place
upgrade_test Phase391CrashRecoveryAndClosureE2eTest#test3b_coldStartRecoverAfterForceStopZeroDuplicateWrite
upgrade_test Phase391CrashRecoveryAndClosureE2eTest#test5_phase310ExcessSameStepDuplicateNotesBlockedAndMultiTurnTodoFollowUp
echo "=== Cross-Version In-Place Upgrade Verification (v0.4.9.2 -> v0.5.0): PASSED ==="
