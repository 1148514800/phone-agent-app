package com.paos.phoneagent.ui

import com.paos.locale.paosChange
import com.paos.locale.paosPress
import com.paos.locale.paosEnter
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.agent.core.RunState
import com.paos.agent.core.ModelRoutingMode
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.PhoneGateway
import com.paos.phoneagent.R
import com.paos.phoneagent.localmodel.LocalModelStatusSnapshot
import com.paos.phoneagent.security.ModelConfigState
import com.paos.protocol.AapErrorType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class HomeCardLoadState {
    LOADING,
    READY,
    NOT_INSTALLED,
    PERMISSION_REQUIRED,
    IDLE,
    UNAVAILABLE
}

data class HomeCardSummary(
    val state: HomeCardLoadState,
    val totalCount: Int = 0,
    val previewLines: List<String> = emptyList()
)

data class HomeDashboardData(
    val todos: HomeCardSummary = HomeCardSummary(HomeCardLoadState.LOADING),
    val calendar: HomeCardSummary = HomeCardSummary(HomeCardLoadState.LOADING),
    val notes: HomeCardSummary = HomeCardSummary(HomeCardLoadState.LOADING)
)

/**
 * Loads real read-only home summaries strictly through PhoneGateway's AAP Binder path.
 * - Zero direct reads of other APPs' databases.
 * - Zero cloud LLM calls.
 * - Never auto-grants missing permissions; reports honest PERMISSION_REQUIRED / NOT_INSTALLED state.
 */
object HomeDashboardLoader {
    suspend fun load(
        gateway: PhoneGateway,
        apps: List<DiscoveredApp>,
        grants: Map<String, Set<String>>
    ): HomeDashboardData = withContext(Dispatchers.IO) {
        val todoSummary = async {
            loadAppReadSummary(
                gateway = gateway,
                app = apps.singleOrNull { it.appId == "paos.todo" && it.status != AppConnectionStatus.IDENTITY_CONFLICT },
                grants = grants,
                requiredPerm = "todo.read",
                toolName = "todo.list",
                args = buildJsonObject {
                    put("status", "pending")
                    put("limit", 2)
                }
            ) { payload ->
                val items = payload["todos"]?.jsonArray ?: payload["items"]?.jsonArray ?: JsonArray(emptyList())
                val total = payload["totalCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: items.size
                val lines = items.take(2).mapNotNull { el ->
                    val obj = el.jsonObject
                    val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()
                    val prio = obj["priority"]?.jsonPrimitive?.contentOrNull
                    title?.let { if (!prio.isNullOrBlank() && prio != "normal") "$it ($prio)" else it }
                }
                total to lines
            }
        }

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val rangeStart = today.atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val rangeEnd = today.plusDays(1).atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val calSummary = async {
            loadAppReadSummary(
                gateway = gateway,
                app = apps.singleOrNull { it.appId == "paos.calendar" && it.status != AppConnectionStatus.IDENTITY_CONFLICT },
                grants = grants,
                requiredPerm = "calendar.read",
                toolName = "calendar.list",
                args = buildJsonObject {
                    put("rangeStart", rangeStart)
                    put("rangeEnd", rangeEnd)
                    put("limit", 2)
                    put("offset", 0)
                }
            ) { payload ->
                val items = payload["events"]?.jsonArray ?: payload["items"]?.jsonArray ?: JsonArray(emptyList())
                val total = payload["totalCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: items.size
                val lines = items.take(2).mapNotNull { el ->
                    val obj = el.jsonObject
                    val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()
                    val startAt = obj["startAt"]?.jsonPrimitive?.contentOrNull
                    val hhmm = startAt?.let { raw ->
                        runCatching {
                            OffsetDateTime.parse(raw)
                                .atZoneSameInstant(zone)
                                .format(DateTimeFormatter.ofPattern("HH:mm"))
                        }.getOrNull() ?: raw.substringAfter("T", "").take(5)
                    }
                    title?.let { if (!hhmm.isNullOrBlank()) "$hhmm · $it" else it }
                }
                total to lines
            }
        }

        val notesSummary = async {
            loadAppReadSummary(
                gateway = gateway,
                app = apps.singleOrNull { it.appId == "paos.notes" && it.status != AppConnectionStatus.IDENTITY_CONFLICT },
                grants = grants,
                requiredPerm = "notes.read",
                toolName = "notes.list",
                args = buildJsonObject { put("limit", 2) }
            ) { payload ->
                val items = payload["notes"]?.jsonArray ?: payload["items"]?.jsonArray ?: JsonArray(emptyList())
                val total = payload["totalCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: items.size
                val lines = items.take(2).mapNotNull { el ->
                    el.jsonObject["title"]?.jsonPrimitive?.contentOrNull?.trim()
                }
                total to lines
            }
        }

        HomeDashboardData(todos = todoSummary.await(), calendar = calSummary.await(), notes = notesSummary.await())
    }

    private suspend fun loadAppReadSummary(
        gateway: PhoneGateway,
        app: DiscoveredApp?,
        grants: Map<String, Set<String>>,
        requiredPerm: String,
        toolName: String,
        args: JsonObject,
        parser: (JsonObject) -> Pair<Int, List<String>>
    ): HomeCardSummary {
        if (app == null) {
            return HomeCardSummary(HomeCardLoadState.NOT_INSTALLED)
        }
        val appGrants = grants[app.identity.grantScopeKey].orEmpty()
        if (requiredPerm !in appGrants) {
            return HomeCardSummary(HomeCardLoadState.PERMISSION_REQUIRED)
        }
        if (app.status == AppConnectionStatus.DISCONNECTED) return HomeCardSummary(HomeCardLoadState.IDLE)
        if (app.status != AppConnectionStatus.CONNECTED) return HomeCardSummary(HomeCardLoadState.UNAVAILABLE)
        return try {
            val result = gateway.callTool(
                appId = app.appId,
                toolName = toolName,
                arguments = args
            )
            val err = result.envelope.error
            if (err != null) {
                return when (err.code) {
                    AapErrorType.PERMISSION_DENIED.code -> HomeCardSummary(HomeCardLoadState.PERMISSION_REQUIRED)
                    AapErrorType.APP_UNAVAILABLE.code -> HomeCardSummary(HomeCardLoadState.UNAVAILABLE)
                    else -> HomeCardSummary(HomeCardLoadState.UNAVAILABLE)
                }
            }
            val resultObj = result.envelope.result?.jsonObject
                ?: return HomeCardSummary(HomeCardLoadState.READY, 0, emptyList())
            val output = resultObj["output"]?.jsonObject ?: resultObj
            val (count, lines) = parser(output)
            HomeCardSummary(HomeCardLoadState.READY, count, lines)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            HomeCardSummary(HomeCardLoadState.UNAVAILABLE)
        }
    }
}

@Composable
fun ChatHomeDashboard(
    gateway: PhoneGateway,
    apps: List<DiscoveredApp>,
    grants: Map<String, Set<String>>,
    modelState: ModelConfigState,
    localModelStatus: LocalModelStatusSnapshot,
    runState: RunState,
    showFirstLaunchOnboardingCard: Boolean = false,
    onStartOnboarding: () -> Unit = {},
    onSkipOnboarding: () -> Unit = {},
    onSelectPrompt: (String) -> Unit,
    onOpenApps: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPermissions: () -> Unit
) {
    val simpleMode = LocalSimpleMode.current
    var refreshNonce by remember { mutableIntStateOf(0) }
    // Drop the old previews immediately if an app identity or its permissions change.
    val sources = remember(apps) { apps.map { Triple(it.appId, it.identity.grantScopeKey, it.status) } }
    var dashboard by remember(gateway, sources, grants, simpleMode) { mutableStateOf(HomeDashboardData()) }
    LaunchedEffect(gateway, refreshNonce) {
        if (refreshNonce > 0 && !simpleMode) {
            val eligible = apps.filter { app ->
                app.appId in setOf("paos.notes", "paos.todo", "paos.calendar") &&
                    "${app.appId.removePrefix("paos.")}.read" in grants[app.identity.grantScopeKey].orEmpty() &&
                    app.status != AppConnectionStatus.CONNECTED
            }.mapTo(mutableSetOf()) { it.appId }
            if (eligible.isNotEmpty()) runCatching { gateway.ensureApps(eligible) }
        }
    }
    LaunchedEffect(gateway, sources, grants, refreshNonce, simpleMode) {
        if (!simpleMode) dashboard = HomeDashboardLoader.load(gateway, apps, grants)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .testTag("chat_home_dashboard"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (simpleMode) {
            Text(
                stringResource(R.string.chat_simple_welcome_prompt),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 24.dp, bottom = 10.dp)
            )
        } else {
            val needsModel = !modelState.isReady && !localModelStatus.isInstalled &&
                localModelStatus.config.routingMode != ModelRoutingMode.LOCAL
            DashboardHeader(
                onConfigure = if (needsModel) onOpenSettings else null,
                status = if (needsModel) stringResource(R.string.chat_banner_configure_model) else stringResource(
                    R.string.home_status_line,
                    LocalizedStatusFormatter.runStateLabel(runState),
                    LocalizedStatusFormatter.routingModeLabel(localModelStatus.config.routingMode)
                ),
                onRefresh = { refreshNonce++ }
            )
        }
        if (showFirstLaunchOnboardingCard) {
            Surface(
                modifier = Modifier.fillMaxWidth().testTag("card_first_launch_onboarding"),
                shape = MaterialTheme.shapes.medium,
                color = paosCardContainerColor()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f).padding(end = 6.dp)) {
                        Text(
                            stringResource(R.string.home_onboarding_card_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            stringResource(R.string.home_onboarding_card_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(
                        onClick = onStartOnboarding,
                        modifier = Modifier.testTag("btn_start_onboarding")
                    ) { Text(stringResource(R.string.home_onboarding_btn_start)) }
                    IconButton(
                        onClick = onSkipOnboarding,
                        modifier = Modifier.testTag("btn_dismiss_onboarding")
                    ) {
                        Icon(Icons.Default.Close, stringResource(R.string.onboarding_btn_skip))
                    }
                }
            }
        }

        PromptShortcuts(onSelectPrompt)
        if (simpleMode) return

        if (listOf(dashboard.todos, dashboard.calendar, dashboard.notes).all {
                it.state == HomeCardLoadState.NOT_INSTALLED
            }
        ) {
            ConnectAppsCard(onOpenApps)
            return
        }

        HomeSummaryCard(
            tag = "card_home_todos",
            icon = { Icon(Icons.Default.Checklist, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = stringResource(R.string.home_card_todos_title),
            summary = dashboard.todos,
            emptyText = stringResource(R.string.home_card_todos_empty),
            countFormatRes = R.string.home_card_todos_count,
            onOpenApps = onOpenApps,
            onOpenPermissions = onOpenPermissions
        )

        HomeSummaryCard(
            tag = "card_home_calendar",
            icon = { Icon(Icons.Default.CalendarMonth, contentDescription = null, tint = MaterialTheme.colorScheme.secondary) },
            title = stringResource(R.string.home_card_calendar_title),
            summary = dashboard.calendar,
            emptyText = stringResource(R.string.home_card_calendar_empty),
            countFormatRes = R.string.home_card_calendar_count,
            onOpenApps = onOpenApps,
            onOpenPermissions = onOpenPermissions
        )

        HomeSummaryCard(
            tag = "card_home_notes",
            icon = { Icon(Icons.Default.Description, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary) },
            title = stringResource(R.string.home_card_notes_title),
            summary = dashboard.notes,
            emptyText = stringResource(R.string.home_card_notes_empty),
            countFormatRes = R.string.home_card_notes_count,
            onOpenApps = onOpenApps,
            onOpenPermissions = onOpenPermissions
        )

        // Dynamic Connected APP Pills
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .testTag("row_home_apps"),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val connectedApps = apps.filter {
                it.status == AppConnectionStatus.CONNECTED || it.status == AppConnectionStatus.DISCONNECTED
            }
            if (connectedApps.isEmpty()) {
                AssistChip(
                    onClick = onOpenApps,
                    label = { Text(stringResource(R.string.home_no_apps_chip)) },
                    leadingIcon = { Icon(Icons.Default.Apps, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
            } else {
                connectedApps.forEach { app ->
                    val hasAnyGrant = app.status == AppConnectionStatus.CONNECTED && grants[app.identity.grantScopeKey].orEmpty().isNotEmpty()
                    AssistChip(
                        onClick = onOpenApps,
                        label = { Text(app.appName) },
                        leadingIcon = {
                            Icon(
                                imageVector = if (hasAnyGrant) Icons.Default.CheckCircle else Icons.Default.Shield,
                                contentDescription = null,
                                tint = if (hasAnyGrant) paosSuccessContentColor() else paosWarningContentColor(),
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectAppsCard(onOpenApps: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth().testTag("row_home_apps"),
        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.home_connect_hint), style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth()) {
                val titles = listOf(R.string.home_card_todos_title, R.string.home_card_calendar_title, R.string.home_card_notes_title)
                val tags = listOf("card_home_todos", "card_home_calendar", "card_home_notes")
                val icons = listOf(Icons.Default.Checklist, Icons.Default.CalendarMonth, Icons.Default.Description)
                val tints = listOf(colors.primary, colors.secondary, colors.tertiary)
                for (index in titles.indices) {
                    Column(
                        modifier = Modifier.weight(1f).testTag(tags[index]),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(shape = MaterialTheme.shapes.small, color = tints[index].copy(alpha = 0.1f)) {
                            Icon(icons[index], null, Modifier.padding(10.dp), tint = tints[index])
                        }
                        Text(stringResource(titles[index]), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            OutlinedButton(onClick = onOpenApps, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.home_no_apps_chip))
            }
        }
    }
}

@Composable
private fun DashboardHeader(status: String, onConfigure: (() -> Unit)?, onRefresh: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("card_home_status"),
        shape = MaterialTheme.shapes.large
    ) {
        Row(
            modifier = Modifier
                .background(Brush.linearGradient(listOf(palette.primaryContainer, palette.secondaryContainer)))
                .drawBehind {
                    val center = Offset(size.width - 30.dp.toPx(), size.height * 0.5f)
                    for (radius in 36..68 step 16) {
                        drawCircle(palette.secondary.copy(alpha = 0.13f), radius.dp.toPx(), center, style = Stroke(1.dp.toPx()))
                    }
                }
                .padding(start = 18.dp, end = 8.dp, top = 16.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    stringResource(R.string.chat_welcome_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold, color = palette.onSurface
                )
                Text(status, style = MaterialTheme.typography.bodySmall, color = palette.onSurface)
                if (onConfigure != null) {
                    Button(onClick = onConfigure, modifier = Modifier.testTag("btn_chat_go_settings")) {
                        Icon(Icons.Default.Settings, null, Modifier.size(17.dp))
                        Text(stringResource(R.string.home_chip_configure_model), Modifier.padding(start = 8.dp))
                    }
                }
            }
            IconButton(onClick = onRefresh, modifier = Modifier.paosPress().testTag("btn_refresh_home_dashboard")) {
                Icon(Icons.Default.Refresh, stringResource(R.string.home_cd_refresh), tint = palette.onSecondaryContainer)
            }
        }
    }
}

@Composable
private fun PromptShortcuts(onSelect: (String) -> Unit) {
    val prompts = listOf(
        stringResource(R.string.home_example_prompt_todo),
        stringResource(R.string.home_example_prompt_calendar),
        stringResource(R.string.home_example_prompt_notes),
        stringResource(R.string.home_example_prompt_summary)
    )
    val labels = listOf(
        stringResource(R.string.shortcut_todos), stringResource(R.string.shortcut_calendar),
        stringResource(R.string.shortcut_notes), stringResource(R.string.shortcut_summary)
    )
    val icons = listOf(Icons.Default.Checklist, Icons.Default.CalendarMonth, Icons.Default.Description, Icons.Default.AutoAwesome)
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("section_home_prompts"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.home_examples_title),
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant
        )
        for (row in 0..1) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (index in row * 2..row * 2 + 1) {
                    Surface(
                        onClick = { onSelect(prompts[index]) },
                        modifier = Modifier.weight(1f).paosPress().testTag("chip_home_prompt_$index"),
                        shape = MaterialTheme.shapes.medium,
                        color = paosCardContainerColor()
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(icons[index], null, Modifier.size(20.dp), tint = when (index) {
                                1 -> colors.secondary
                                2 -> colors.tertiary
                                else -> colors.primary
                            })
                            Text(labels[index], style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeSummaryCard(
    tag: String,
    icon: @Composable () -> Unit,
    title: String,
    summary: HomeCardSummary,
    emptyText: String,
    countFormatRes: Int,
    onOpenApps: () -> Unit,
    onOpenPermissions: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth().paosChange(summary.state).testTag(tag),
        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor())
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    icon()
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                if (summary.state == HomeCardLoadState.READY) {
                    Text(
                        text = stringResource(countFormatRes, summary.totalCount),
                        modifier = Modifier.paosChange(summary.totalCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            when (summary.state) {
                HomeCardLoadState.LOADING -> {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Text(
                            stringResource(R.string.home_card_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                HomeCardLoadState.NOT_INSTALLED -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(R.string.home_card_not_installed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenApps) {
                            Text(stringResource(R.string.nav_apps))
                        }
                    }
                }
                HomeCardLoadState.PERMISSION_REQUIRED -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(R.string.home_card_permission_needed),
                            style = MaterialTheme.typography.bodySmall,
                            color = paosWarningContentColor(),
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenPermissions) {
                            Text(stringResource(R.string.home_btn_authorize))
                        }
                    }
                }
                HomeCardLoadState.IDLE -> Text(stringResource(R.string.app_preview_idle))
                HomeCardLoadState.UNAVAILABLE -> {
                    Text(
                        stringResource(R.string.home_card_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                HomeCardLoadState.READY -> {
                    if (summary.previewLines.isEmpty()) {
                        Text(
                            emptyText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        summary.previewLines.forEach { line ->
                            Text(
                                text = "• $line",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Structured failure guidance & safe-only retry bar (Phase 3.8 Section 5.4).
 * Never offers direct retry when an unresolved or already-dispatched write exists.
 */
@Composable
fun ChatFailureRecoveryCard(
    errorText: String,
    canSafeRetry: Boolean,
    onSafeRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPermissions: () -> Unit
) {
    Surface(
        color = paosDangerContainerColor(),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .paosEnter().testTag("card_chat_error_recovery")
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(
                    Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = paosDangerContentColor(),
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = errorText,
                    style = MaterialTheme.typography.bodySmall,
                    color = paosDangerContentColor()
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canSafeRetry) {
                    OutlinedButton(
                        onClick = onSafeRetry,
                        modifier = Modifier.testTag("btn_chat_safe_retry_prompt")
                    ) {
                        Text(stringResource(R.string.chat_btn_safe_retry_read))
                    }
                }
                TextButton(onClick = onOpenSettings) {
                    Text(stringResource(R.string.nav_settings))
                }
                TextButton(onClick = onOpenPermissions) {
                    Text(stringResource(R.string.settings_permission_center_short))
                }
            }
        }
    }
}
