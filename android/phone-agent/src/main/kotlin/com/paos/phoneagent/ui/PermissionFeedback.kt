package com.paos.phoneagent.ui

import com.paos.locale.paosEnter
import com.paos.locale.paosChange
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.TrustedAppIdentity
import com.paos.memory.MemoryGrant
import com.paos.memory.MemoryGrantScope
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.phoneagent.R
import com.paos.phoneagent.security.AutonomousLedgerState
import com.paos.phoneagent.security.LedgerHealth
import com.paos.phoneagent.session.SessionNoticeCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class PermissionOperation(val progress: Int, val success: Int?, val failure: Int) {
    GRANT(R.string.perm_granting, R.string.perm_granted, R.string.perm_grant_failed),
    REVOKE(R.string.perm_revoking, R.string.perm_revoked, R.string.perm_revoke_failed),
    AUTHORITY(R.string.perm_updating, R.string.perm_authority_changed, R.string.perm_authority_failed),
    DISMISS(R.string.perm_updating, null, R.string.perm_notice_failed)
}

/** Lives above navigation and lazy items: scrolling a row away must not cancel a revocation. */
internal class PermissionActions(private val app: PhoneAgentApplication, private val scope: CoroutineScope) {
    var running by mutableStateOf<PermissionOperation?>(null)
        private set
    var message by mutableStateOf<Int?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    fun clear() { message = null }

    fun change(granted: Boolean, action: suspend PhoneAgentApplication.() -> Result<Unit>) =
        submit(if (granted) PermissionOperation.GRANT else PermissionOperation.REVOKE, action)

    fun submit(operation: PermissionOperation, action: suspend PhoneAgentApplication.() -> Result<*>) {
        if (running != null) return
        running = operation
        clear()
        scope.launch {
            try {
                // Never infer success from a switch or an intermediate store emission.
                failed = withContext(Dispatchers.IO) { app.action() }.isFailure
                message = if (failed) operation.failure else operation.success
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
                message = operation.failure
            } finally {
                running = null
            }
        }
    }
}

/** Both a backing grant and the current ledger decision are required for an active switch. */
internal data class PermissionUi(
    val app: PhoneAgentApplication,
    val actions: PermissionActions,
    val health: LedgerHealth,
    val state: AutonomousLedgerState,
    val authority: ExecutionAuthorityLevel,
    val authorityError: Boolean
) {
    val ready get() = health == LedgerHealth.READY
    val idle get() = actions.running == null && health != LedgerHealth.MUTATING
    val canGrant get() = idle && ready

    fun localAllowed(identity: TrustedAppIdentity, permission: String) = ready &&
        app.autonomousGrantLedger.allowsLocal(identity, permission, authority == ExecutionAuthorityLevel.FULL_AUTONOMOUS)

    fun effectiveLocalGrants(apps: List<DiscoveredApp>, stored: Map<String, Set<String>>) =
        apps.associate { discovered ->
            val identity = discovered.identity
            identity.grantScopeKey to stored[identity.grantScopeKey].orEmpty()
                .filterTo(mutableSetOf()) { localAllowed(identity, it) }
        }

    fun cloudAllowed(grants: Set<String>, scopeKey: String, fp: String, scope: CloudEgressDataScope) =
        ready && CloudEgressGrantKey(scopeKey, fp, scope).storageKey in grants &&
            app.autonomousGrantLedger.allowsPersistentCloud(scopeKey, fp, scope)

    fun memoryAllowed(grant: MemoryGrant) = ready && grant.enabled && !grant.oneTimeOnly &&
        grant.scope == MemoryGrantScope.FOREGROUND_CLOUD &&
        app.autonomousGrantLedger.allowsPersistentMemory(grant.memoryId, grant.memoryRevision, grant.providerFingerprint)
}

internal val LocalPermissions = compositionLocalOf<PermissionUi> { error("PermissionHost required") }

@Composable
internal fun PermissionHost(app: PhoneAgentApplication, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val actions = remember(app, scope) { PermissionActions(app, scope) }
    val health by app.autonomousGrantLedger.health.collectAsState()
    val state by app.autonomousGrantLedger.state.collectAsState()
    val authority by app.themeSettingsStore.authorityLevel.collectAsState()
    val error by app.themeSettingsStore.authorityPersistenceError.collectAsState()
    val ui = PermissionUi(app, actions, health, state, authority, error != null)
    CompositionLocalProvider(LocalPermissions provides ui) {
        Column {
            PermissionFeedback(Modifier.statusBarsPadding())
            content()
        }
    }
}

@Composable
internal fun PermissionFeedback(modifier: Modifier = Modifier) {
    val ui = LocalPermissions.current
    val actions = ui.actions
    val session = ui.app.sessionController
    val cloudNotice by session.cloudGrantNotice.collectAsState()
    val warning = when (ui.health) {
        LedgerHealth.CLEANUP_PENDING -> R.string.perm_cleanup_pending
        LedgerHealth.MIGRATION_PENDING -> R.string.perm_migration_pending
        LedgerHealth.RECOVERY_REQUIRED, LedgerHealth.PERSISTENCE_UNCERTAIN -> R.string.perm_uncertain
        else -> if (ui.authorityError) R.string.perm_authority_degraded else null
    }
    val progress = actions.running?.progress ?: R.string.perm_updating.takeIf { ui.health == LedgerHealth.MUTATING }
    val message = actions.message
    LaunchedEffect(message) {
        if (message != null && !actions.failed) {
            delay(3500)
            actions.clear()
        }
    }
    LaunchedEffect(cloudNotice) {
        if (cloudNotice == SessionNoticeCode.CLOUD_GRANT_SAVED) {
            delay(3500)
            session.clearCloudGrantNotice()
        }
    }
    if (warning == null && progress == null && message == null && cloudNotice == null) return
    Column(modifier.paosEnter()) {
        if (warning != null) PermissionBanner(warning, "banner_authority_error", error = true)
        if (progress != null) {
            PermissionBanner(progress, "banner_permission_feedback")
        } else if (message != null && (actions.failed || ui.ready)) {
            PermissionBanner(message, "banner_permission_feedback", actions.failed, actions::clear)
        }
        cloudNotice?.let { notice ->
            val failed = notice == SessionNoticeCode.CLOUD_GRANT_FAILED
            if (failed || ui.ready) {
                PermissionBanner(
                    if (failed) R.string.perm_grant_failed else R.string.perm_granted,
                    "banner_cloud_grant_feedback", failed, session::clearCloudGrantNotice
                )
            }
        }
    }
}

@Composable
private fun PermissionBanner(label: Int, tag: String, error: Boolean = false, dismiss: (() -> Unit)? = null) {
    Surface(
        color = if (error) paosDangerContainerColor() else paosInfoContainerColor(),
        modifier = Modifier.fillMaxWidth().paosChange(label).testTag(tag).semantics { liveRegion = LiveRegionMode.Polite }
    ) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(label), style = MaterialTheme.typography.bodySmall,
                color = if (error) paosDangerContentColor() else paosInfoContentColor(),
                modifier = Modifier.weight(1f).padding(vertical = 8.dp)
            )
            if (dismiss != null) TextButton(onClick = dismiss) { Text(stringResource(R.string.action_dismiss)) }
        }
    }
}
