package com.paos.alarm

import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.alarm.data.AlarmDatabase
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Read only the completed fixture after delivery, never instrument Alarm while waiting for it. */
@RunWith(AndroidJUnit4::class)
class AlarmRecoveryEvidenceTest {
    @Test fun snapshot() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("alarmRecovery") == "emulator-5576" && Build.HARDWARE == "ranchu")
        val nonce = UUID.fromString(args.getString("nonce"))
        val id = UUID.fromString(args.getString("alarmId")).toString()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val db = AlarmDatabase.open(instrumentation.targetContext)
        try {
            val row = checkNotNull(db.alarms().get(id))
            check(row.spec.label == "recovery-$nonce" && row.revision == 1L)
            // Inspection after a real, unattended timeout is a separate, explicit probe.
            // Never let a missed occurrence satisfy the standard dismissal test.
            val expected = if (args.getString("inspectMissed") == "true") "MISSED" else "COMPLETED"
            check(row.state == expected && row.active == null && row.nextAt == null && !row.spec.enabled)
            check(row.lastOutcome == expected)
            val report = buildJsonObject {
                put("alarmId", id)
                put("lastOutcome", row.lastOutcome)
                put("triggerMs", checkNotNull(row.triggerAt))
                put("receivedMs", checkNotNull(row.receivedAt))
                put("playerStartedMs", row.startedAt)
                put("state", row.state)
                put("completed", row.state == "COMPLETED")
            }
            instrumentation.sendStatus(2, Bundle().apply { putString("paosRecovery", report.toString()) })
        } finally {
            db.close()
        }
    }
}
