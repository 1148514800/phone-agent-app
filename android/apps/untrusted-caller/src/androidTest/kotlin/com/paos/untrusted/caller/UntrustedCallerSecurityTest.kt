package com.paos.untrusted.caller

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.transport.binder.BinderConstants
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Acceptance Criterion G:
 * Signed with a DIFFERENT certificate (`paos-untrusted-test.jks`).
 * Verifies that Android blocks unauthorized binding to NotesAgentService.
 */
@RunWith(AndroidJUnit4::class)
class UntrustedCallerSecurityTest {

    @Test
    fun differentlySignedCallerCannotBindToNotesService() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val intent = Intent(BinderConstants.ACTION_AAP_SERVICE).apply {
            component = ComponentName("com.paos.notes", "com.paos.notes.agent.NotesAgentService")
        }

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }

        var securityExceptionThrown = false
        var bound = false
        try {
            bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            securityExceptionThrown = true
        } finally {
            if (bound) {
                runCatching { context.unbindService(conn) }
            }
        }

        assertFalse("Untrusted caller MUST NOT bind to NotesAgentService", bound)
        assertTrue(
            "Expected SecurityException from Android signature-level permission enforcement",
            securityExceptionThrown
        )
    }

    @Test
    fun differentlySignedCallerCannotBindToTodoService() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val intent = Intent(BinderConstants.ACTION_AAP_SERVICE).apply {
            component = ComponentName("com.paos.todo", "com.paos.todo.agent.TodoAgentService")
        }

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }

        var securityExceptionThrown = false
        var bound = false
        try {
            bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            securityExceptionThrown = true
        } finally {
            if (bound) {
                runCatching { context.unbindService(conn) }
            }
        }

        assertFalse("Untrusted caller MUST NOT bind to TodoAgentService", bound)
        assertTrue(
            "Expected SecurityException from Android signature-level permission enforcement on Todo",
            securityExceptionThrown
        )
    }

    @Test
    fun differentlySignedCallerCannotBindToCalendarService() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val intent = Intent(BinderConstants.ACTION_AAP_SERVICE).apply {
            component = ComponentName("com.paos.calendar", "com.paos.calendar.agent.CalendarAgentService")
        }

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }

        var securityExceptionThrown = false
        var bound = false
        try {
            bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            securityExceptionThrown = true
        } finally {
            if (bound) {
                runCatching { context.unbindService(conn) }
            }
        }

        assertFalse("Untrusted caller MUST NOT bind to CalendarAgentService", bound)
        assertTrue(
            "Expected SecurityException from Android signature-level permission enforcement on Calendar",
            securityExceptionThrown
        )
    }

    @Test
    fun differentlySignedCallerCannotBindToAlarmService() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val intent = Intent(BinderConstants.ACTION_AAP_SERVICE).apply {
            component = ComponentName("com.paos.alarm", "com.paos.alarm.agent.AlarmAgentService")
        }

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }

        var securityExceptionThrown = false
        var bound = false
        try {
            bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            securityExceptionThrown = true
        } finally {
            if (bound) {
                runCatching { context.unbindService(conn) }
            }
        }

        assertFalse("Untrusted caller MUST NOT bind to AlarmAgentService", bound)
        assertTrue(
            "Expected SecurityException from Android signature-level permission enforcement on Alarm",
            securityExceptionThrown
        )
    }
}
