#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/upgrade-test.sh"

prepare_upgrade 0.4.9.1 20 d6fc6c3606056de931db114db42e279016d0d191 \
  0.4.9.2 21 356a6f7a52c9d2ee74fb6009c64bf612b1659ada

upgrade_test Phase39AutonomousAgentE2eTest#test1_threeAppAutonomousPlanReplanAndComposeUiBilingualScreenshots
upgrade_test Phase391CrashRecoveryAndClosureE2eTest#test3a_seedRealCrashWindowBeforeForceStop

upgrade_in_place
upgrade_test Phase391CrashRecoveryAndClosureE2eTest#test3b_coldStartRecoverAfterForceStopZeroDuplicateWrite
upgrade_test Phase391CrashRecoveryAndClosureE2eTest#test4_phase392CorruptedLedgerRowFailClosedAndIdenticalArgsNotesInRealRoomDb
echo "=== Cross-Version In-Place Upgrade Verification (v0.4.9.1 -> v0.4.9.2): PASSED ==="
