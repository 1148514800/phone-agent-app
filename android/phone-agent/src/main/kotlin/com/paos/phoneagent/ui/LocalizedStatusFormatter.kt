package com.paos.phoneagent.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.ExecutionRouteTarget
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolExecutionRecord
import com.paos.gateway.AppConnectionStatus
import com.paos.network.DeviceType
import com.paos.phoneagent.R
import com.paos.phoneagent.localmodel.LocalModelState
import com.paos.phoneagent.session.ChatUiMessage
import com.paos.phoneagent.session.SessionNoticeCode
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect

/**
 * UI-layer localization helpers converting protocol-level enums & structured error codes
 * into user-facing localized labels WITHOUT mutating underlying AAP / JSON-RPC identifiers.
 */
object LocalizedStatusFormatter {

    @Composable
    fun sideEffectLabel(sideEffect: SideEffect): String = when (sideEffect) {
        SideEffect.READ_ONLY -> stringResource(R.string.side_effect_read_only)
        SideEffect.WRITE -> stringResource(R.string.side_effect_write)
        SideEffect.DESTRUCTIVE -> stringResource(R.string.side_effect_destructive)
    }

    @Composable
    fun dataClassificationLabel(cls: DataClassification): String = when (cls) {
        DataClassification.PUBLIC -> stringResource(R.string.data_class_public)
        DataClassification.METADATA -> stringResource(R.string.data_class_metadata)
        DataClassification.PRIVATE_CONTENT -> stringResource(R.string.data_class_private_content)
        DataClassification.SENSITIVE -> stringResource(R.string.data_class_sensitive)
    }

    @Composable
    fun cloudScopeLabel(scope: CloudEgressDataScope): String = when (scope) {
        CloudEgressDataScope.APP_SUMMARY -> stringResource(R.string.cloud_scope_summary)
        CloudEgressDataScope.PRIVATE_CONTENT -> stringResource(R.string.cloud_scope_private_content)
        CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY -> stringResource(R.string.cloud_scope_sensitive)
    }

    @Composable
    fun runStateLabel(state: RunState): String = when (state) {
        RunState.IDLE -> stringResource(R.string.run_state_idle)
        RunState.THINKING -> stringResource(R.string.run_state_thinking)
        RunState.WAITING_APPROVAL -> stringResource(R.string.run_state_waiting_approval)
        RunState.WAITING_HANDOFF -> stringResource(R.string.run_state_waiting_handoff)
        RunState.EXECUTING_TOOL -> stringResource(R.string.run_state_executing_tool)
        RunState.COMPLETED -> stringResource(R.string.run_state_completed)
        RunState.FAILED -> stringResource(R.string.run_state_failed)
        RunState.CANCELLED -> stringResource(R.string.run_state_cancelled)
    }

    /**
     * Resolves the localized string resource ID for a [ToolExecutionRecord].
     * Phase 3.3 Fix 10.1: `SUCCESS_EGRESS_DENIED` MUST be checked BEFORE `cloudEgressBlocked`
     * so committed writes whose return payload was blocked never display as "Cloud Upload Blocked".
     */
    @androidx.annotation.StringRes
    fun resolveToolStatusResId(rec: ToolExecutionRecord): Int = when {
        rec.outcomeUncertain || rec.status == "OUTCOME_UNKNOWN" || rec.status == "TIMEOUT_OUTCOME_UNKNOWN" ->
            R.string.tool_status_outcome_unknown
        rec.status == "BUSINESS_REJECTED" ->
            R.string.tool_status_business_rejected
        rec.status == "SUCCESS_EGRESS_DENIED" ->
            R.string.tool_status_success_egress_denied
        rec.cloudEgressBlocked || rec.status == "CLOUD_EGRESS_DENIED" ->
            R.string.tool_status_egress_blocked
        rec.status == "REPLAYED" ->
            R.string.tool_status_replayed
        rec.status == "SUCCESS" ->
            R.string.tool_status_success
        rec.status == "USER_REJECTED" || rec.status.startsWith("DENIED") ->
            R.string.tool_status_denied
        rec.status == "CANCELLED" ->
            R.string.tool_status_cancelled
        else ->
            R.string.tool_status_failed
    }

    @androidx.annotation.StringRes
    fun resolveLiveStepStatusResId(status: String, outcomeUncertain: Boolean, cloudEgressBlocked: Boolean): Int = when {
        outcomeUncertain || status == "OUTCOME_UNKNOWN" || status == "TIMEOUT_OUTCOME_UNKNOWN" ->
            R.string.tool_status_outcome_unknown
        status == "BUSINESS_REJECTED" ->
            R.string.tool_status_business_rejected
        status == "SUCCESS_EGRESS_DENIED" ->
            R.string.tool_status_success_egress_denied
        status == "PREPARED" ->
            R.string.tool_status_prepared
        status == "WAITING_APPROVAL" ->
            R.string.tool_status_waiting_approval
        status == "EXECUTING" ->
            R.string.tool_status_executing
        status == "WAITING_EGRESS" ->
            R.string.tool_status_waiting_egress
        cloudEgressBlocked || status == "CLOUD_EGRESS_DENIED" ->
            R.string.tool_status_egress_blocked
        status == "REPLAYED" ->
            R.string.tool_status_replayed
        status == "SUCCESS" ->
            R.string.tool_status_success
        status == "USER_REJECTED" || status.startsWith("DENIED") ->
            R.string.tool_status_denied
        status == "CANCELLED" ->
            R.string.tool_status_cancelled
        else ->
            R.string.tool_status_failed
    }

    @Composable
    fun toolRecordStatusLabel(rec: ToolExecutionRecord): String =
        stringResource(resolveToolStatusResId(rec))

    @Composable
    fun appStatusLabel(status: AppConnectionStatus): String = when (status) {
        AppConnectionStatus.CONNECTED -> stringResource(R.string.app_status_connected)
        AppConnectionStatus.DISCONNECTED -> stringResource(R.string.app_status_disconnected)
        AppConnectionStatus.IDENTITY_CONFLICT -> stringResource(R.string.app_status_identity_conflict)
        else -> stringResource(R.string.app_status_unavailable)
    }

    @Composable
    fun deviceConnectionStatusLabel(status: String): String = when (status.uppercase()) {
        "ONLINE" -> stringResource(R.string.device_status_online)
        "OFFLINE" -> stringResource(R.string.device_status_offline)
        else -> stringResource(R.string.device_status_paired)
    }

    @Composable
    fun deviceTypeLabel(type: DeviceType): String = when (type) {
        DeviceType.ANDROID_PHONE -> stringResource(R.string.device_type_android)
        DeviceType.MAC_DESKTOP -> stringResource(R.string.device_type_mac)
    }

    fun formatSessionNotice(context: Context, code: SessionNoticeCode, detail: String? = null): String = when (code) {
        SessionNoticeCode.CLOUD_GRANT_FAILED -> context.getString(R.string.perm_grant_failed)
        SessionNoticeCode.CLOUD_GRANT_SAVED -> context.getString(R.string.perm_granted)
        SessionNoticeCode.PROVIDER_CHANGED -> context.getString(R.string.session_notice_provider_changed)
        SessionNoticeCode.TASK_ALREADY_RUNNING -> context.getString(R.string.session_notice_already_running)
        SessionNoticeCode.MODEL_NOT_CONFIGURED -> context.getString(R.string.session_notice_model_unconfigured)
        SessionNoticeCode.TASK_STOPPED -> context.getString(R.string.session_notice_task_stopped)
        SessionNoticeCode.RUN_FAILED -> if (!detail.isNullOrBlank()) {
            context.getString(R.string.session_notice_run_failed_detail, detail)
        } else {
            context.getString(R.string.session_notice_run_failed)
        }
        SessionNoticeCode.SAFE_RETRY_REPLAYED -> context.getString(R.string.session_notice_retry_replayed)
        SessionNoticeCode.SAFE_RETRY_SUCCEEDED -> context.getString(R.string.session_notice_retry_succeeded)
        SessionNoticeCode.SAFE_RETRY_FAILED -> context.getString(
            R.string.session_notice_retry_failed,
            detail ?: "FAILED"
        )
        SessionNoticeCode.CANNOT_DISMISS_WHILE_RUNNING -> context.getString(R.string.session_notice_cannot_dismiss_running)
        SessionNoticeCode.HISTORY_REDACTED_ON_REVOCATION -> context.getString(R.string.session_notice_history_redacted)
        SessionNoticeCode.HISTORY_STORAGE_ERROR -> if (!detail.isNullOrBlank()) {
            context.getString(R.string.session_notice_history_error_detail, detail)
        } else {
            context.getString(R.string.session_notice_history_error)
        }
        SessionNoticeCode.BACKGROUND_TASK_RUNNING -> context.getString(
            R.string.session_notice_background_task_running,
            detail ?: ""
        )
        SessionNoticeCode.MEMORY_SECRET_REJECTED -> context.getString(
            R.string.session_notice_memory_secret_rejected,
            detail ?: "SECRET"
        )
        SessionNoticeCode.MEMORY_CANDIDATE_PROMPT -> context.getString(
            R.string.session_notice_memory_candidate_prompt
        )
        SessionNoticeCode.LOCAL_MODEL_UNAVAILABLE -> context.getString(
            R.string.session_notice_local_model_unavailable,
            detail ?: "NOT_READY"
        )
        SessionNoticeCode.LOCAL_FALLBACK_BLOCKED -> context.getString(
            R.string.session_notice_local_fallback_blocked,
            detail ?: "POLICY"
        )
        SessionNoticeCode.CLOUD_AUTH_REVOKED -> context.getString(
            R.string.session_notice_cloud_auth_revoked,
            detail ?: "REVOKED"
        )
        SessionNoticeCode.CLOUD_BLOCKED_BY_MODE -> context.getString(
            R.string.session_notice_cloud_blocked_by_mode,
            detail ?: "POLICY"
        )
        SessionNoticeCode.LOCAL_TASK_UNSUPPORTED -> context.getString(
            R.string.session_notice_local_task_unsupported,
            detail ?: "UNSUPPORTED"
        )
        SessionNoticeCode.CHECKPOINT_SAVE_FAILED -> context.getString(R.string.session_notice_checkpoint_save_failed)
        SessionNoticeCode.CHECKPOINT_UNAVAILABLE -> context.getString(R.string.session_notice_checkpoint_unavailable)
        SessionNoticeCode.CHECKPOINT_RESUME_BLOCKED -> context.getString(
            R.string.session_notice_checkpoint_resume_blocked,
            detail ?: "POLICY"
        )
    }

    @Composable
    fun routingModeLabel(mode: ModelRoutingMode): String = when (mode) {
        ModelRoutingMode.CLOUD -> stringResource(R.string.routing_mode_cloud)
        ModelRoutingMode.LOCAL -> stringResource(R.string.routing_mode_local)
    }

    @Composable
    fun localModelStateLabel(state: LocalModelState): String = when (state) {
        LocalModelState.NOT_INSTALLED -> stringResource(R.string.local_model_state_not_installed)
        LocalModelState.IMPORTING -> stringResource(R.string.local_model_state_importing)
        LocalModelState.INSTALLED -> stringResource(R.string.local_model_state_installed)
        LocalModelState.LOADING -> stringResource(R.string.local_model_state_loading)
        LocalModelState.READY -> stringResource(R.string.local_model_state_ready)
        LocalModelState.GENERATING -> stringResource(R.string.local_model_state_generating)
        LocalModelState.INCOMPATIBLE -> stringResource(R.string.local_model_state_incompatible)
        LocalModelState.FAILED -> stringResource(R.string.local_model_state_failed)
    }

    @Composable
    fun routingTargetLabel(target: ExecutionRouteTarget): String = when (target) {
        ExecutionRouteTarget.LOCAL_RULE -> stringResource(R.string.chat_source_local_rule)
        ExecutionRouteTarget.LOCAL_LLM -> stringResource(R.string.chat_source_local_ai)
        ExecutionRouteTarget.CLOUD_LLM -> stringResource(R.string.chat_source_cloud_ai)
        ExecutionRouteTarget.BLOCKED -> stringResource(R.string.local_model_state_failed)
    }

    fun formatChatMessageText(context: Context, msg: ChatUiMessage): String {
        val code = msg.noticeCode ?: return msg.text
        return formatSessionNotice(context, code, msg.noticeDetail)
    }
}
