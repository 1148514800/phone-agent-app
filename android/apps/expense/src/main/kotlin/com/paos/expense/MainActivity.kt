package com.paos.expense

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.withTransaction
import com.paos.locale.*
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val db = (application as ExpenseApplication).db
        setContent { PaosDesign { Surface(Modifier.fillMaxSize()) { Home(db) } } }
    }
}

@Composable internal fun tr(zh: String, en: String) =
    if (LocalConfiguration.current.locales[0].language == "zh") zh else en

@Composable private fun Category.label() = tr(
    listOf("餐饮","交通","购物","娱乐","居住","日常生活","其他")[ordinal],
    listOf("Food","Transport","Shopping","Entertainment","Housing","Daily living","Other")[ordinal]
)

@Composable private fun Language() {
    var show by remember { mutableStateOf(false) }
    OutlinedButton({ show = true }) { Text(tr("语言 · Language","Language · 语言")) }
    if (show) LanguagePickerDialog(selected = AppLocaleManager.currentOption(), onSelect = {
        show = false
        AppLocaleManager.applyOption(it)
    }, onDismiss = { show = false })
}

@Composable private fun EntrySwitch(dao: Ledger, enabled: Boolean) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().testTag("entry-gate")
            .toggleable(enabled, enabled = !busy, role = Role.Switch) { requested ->
                busy = true
                failed = false
                scope.launch {
                    try {
                        dao.setEntryEnabled(requested)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        busy = false
                    }
                }
            },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(tr("助手记账试点", "Assistant entry pilot"), Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = null, enabled = !busy)
    }
    if (failed) Text(tr("设置未保存，请重试。", "Could not save. Try again."), color = MaterialTheme.colorScheme.error)
    else Text(tr("切换后在手机助手中重新扫描应用。每笔均需确认。",
        "Rescan apps in Phone Agent after switching. Confirm every expense."))
}

@Composable private fun Home(db: ExpenseDatabase) {
    val dao = remember { db.ledger() }
    val scope = rememberCoroutineScope()
    val book by remember { dao.watch() }.collectAsStateWithLifecycle(Book(id = 0,currency = Money.CNY,zone = "UTC"))
    if (book?.id == 0) return
    val b = book
    if (b == null) {
        var busy by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
            Text(tr("设置账本","Set up your ledger"), style = MaterialTheme.typography.headlineMedium)
            Text(tr("选择固定币种。账本时区为","Choose a permanent currency. Ledger time zone") + " · " + ZoneId.systemDefault().id)
            Money.entries.forEach { currency ->
                Button({
                    busy = true
                    scope.launch { if (dao.book() == null) dao.setup(currency) }
                }, Modifier.fillMaxWidth().height(52.dp), enabled = !busy) { Text(currency.name) }
            }
            Language()
            BackupActions(db,null)
        }
        return
    }
    val zone = ZoneId.of(b.zone)
    var today by remember(zone) { mutableStateOf(LocalDate.now(zone)) }
    LaunchedEffect(zone) {
        while (isActive) {
            today = LocalDate.now(zone)
            delay(Duration.between(Instant.now(), today.plusDays(1).atStartOfDay(zone)).toMillis().coerceIn(500,60000))
        }
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var category by rememberSaveable { mutableStateOf<Category?>(null) }
    var custom by rememberSaveable { mutableStateOf<Pair<String,String>?>(null) }
    var quick by rememberSaveable { mutableIntStateOf(2) }
    val range = custom?.let { Period(LocalDate.parse(it.first), LocalDate.parse(it.second), zone) }
        ?: when (quick) {
            0 -> Period(today,today,zone)
            1 -> Period.week(today,zone)
            else -> Period.month(today,zone)
        }
    var filtering by remember { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<Expense?>(null) }
    var page by remember(range, category, b.version) { mutableIntStateOf(0) }
    val labels = listOf(tr("账本","Ledger"),tr("统计","Insights"),tr("设置","Settings"))
    val icons = listOf(Icons.Outlined.AccountBalanceWallet,Icons.Outlined.BarChart,Icons.Outlined.Settings)
    Scaffold(bottomBar = {
        NavigationBar {
            labels.forEachIndexed { i,label ->
                NavigationBarItem(tab == i, { tab = i }, { Icon(icons[i],null) },
                    modifier = Modifier.testTag("tab-$i"), label = { Text(label) })
            }
        }
    }, floatingActionButton = {
        if (tab == 0) ExtendedFloatingActionButton(onClick = { selected = null; editing = true },
            icon = { Icon(Icons.Outlined.Add,null) }, text = { Text(tr("记一笔","Add expense")) },
            modifier = Modifier.testTag("add"))
    }) { padding ->
        val money = b.currency
        val summary by key(b.version, today, range, category) {
            produceState<List<Stats>?>(null) {
                value = db.withTransaction {
                    val month = Period.month(today,zone)
                    val monthly = dao.stats(month)
                    val filtered = if (range == month && category == null) monthly else dao.stats(range,category)
                    listOf(monthly,dao.stats(Period(today,today,zone)),dao.stats(Period.week(today,zone)),filtered)
                }
            }
        }
        val rows by key(b.version, range, category, page) {
            produceState<List<Expense>?>(null) { value = dao.list(range.start,range.end,category,31,page*30) }
        }
        val scroll = rememberLazyListState()
        LaunchedEffect(tab, range, category, page) { scroll.scrollToItem(0) }
        LazyColumn(Modifier.padding(padding).fillMaxSize().paosPage(tab), state = scroll,
            contentPadding = PaddingValues(20.dp,16.dp,20.dp,102.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text(labels[tab], style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) }
            if (tab == 2) {
                item {
                    Text(tr("固定币种","Ledger currency") + " · $money")
                    Text(tr("账本时区","Ledger time zone") + " · $zone")
                    if (entryPilot) EntrySwitch(dao, b.entrySince > 0L)
                    else Text(tr("数据保存在本机。助手仅可在授权后读取。","Stored on device. Assistant access is read-only and requires permission."))
                    Language()
                    BackupActions(db,b)
                }
                return@LazyColumn
            }
            val totals = summary ?: return@LazyColumn
            if (tab == 0) item {
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xff09574e),contentColor = Color.White)) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(tr("本月支出","This month") + " · $money")
                        Text(money.show(totals[0].total), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                        HorizontalDivider(color = Color.White.copy(alpha = .3f))
                        Text(tr("今天","Today") + "  " + money.show(totals[1].total) + "    ·    " +
                            tr("本周","This week") + "  " + money.show(totals[2].total))
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    listOf(tr("今天","Today"),tr("本周","Week"),tr("本月","Month")).forEachIndexed { i,label ->
                        FilterChip(custom == null && quick == i,{ quick = i; custom = null },{ Text(label) })
                    }
                }
                OutlinedButton({ filtering = true }, Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.Tune,null)
                    Text("  " + (category?.label() ?: tr("全部","All")) + "   ${range.from} – ${range.to}")
                }
            }
            val stats = totals.last()
            item {
                Text("$money ${money.show(stats.total)}  ·  ${stats.count} " + tr("笔","expenses"),style = MaterialTheme.typography.titleLarge)
                if (stats.count == 0) Text(tr("这段时间没有消费记录","No expenses in this range"))
            }
            if (tab == 1 && stats.count > 0) {
                item { Text(tr("分类占比","By category"), fontWeight = FontWeight.Bold) }
                items(stats.categories.entries.sortedByDescending { it.value }) { (cat, amount) ->
                    val percent = stats.percent(amount)
                    Text(cat.label() + "   " + money.show(amount) + "   $percent%")
                    LinearProgressIndicator(progress = { percent.toFloat()/100 }, modifier = Modifier.fillMaxWidth())
                }
                item { Text(tr("每日趋势 · 有消费的日期","Daily trend · active days"), fontWeight = FontWeight.Bold) }
                val peak = stats.days.values.max()
                items(stats.days.entries.toList()) { (day, amount) ->
                    Text("$day     " + money.show(amount))
                    LinearProgressIndicator(progress = { (amount.toDouble()/peak.toDouble()).toFloat() }, modifier = Modifier.fillMaxWidth())
                }
            } else if (tab == 0) {
                val records = rows ?: return@LazyColumn
                fun date(e: Expense) = Instant.ofEpochMilli(e.time).atZone(zone)
                itemsIndexed(records.take(30), key = { _,e -> e.id }) { i,e ->
                    val whenSpent = date(e)
                    if (i == 0 || date(records[i-1]).toLocalDate() != whenSpent.toLocalDate())
                        Text(whenSpent.toLocalDate().toString(), color = MaterialTheme.colorScheme.primary)
                    Row(Modifier.fillMaxWidth().clickable { selected = e; editing = true }.heightIn(min = 56.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(e.title.ifBlank { e.category.label() }, fontWeight = FontWeight.Medium)
                            Text(whenSpent.toLocalTime().toString().take(5) + " · " + e.category.label(),
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Text(money.show(e.minor), Modifier.widthIn(max = 194.dp), fontWeight = FontWeight.Bold)
                    }
                    HorizontalDivider()
                }
                if (page > 0 || records.size > 30) item {
                    Row {
                        TextButton({ page-- }, enabled = page > 0) { Text(tr("上一页","Previous")) }
                        TextButton({ page++ }, enabled = records.size > 30) { Text(tr("下一页","Next")) }
                    }
                }
            }
        }
    }
    if (filtering) RangeDialog(range,category,today,{ filtering = false }) { period,cat ->
        if (period == null) quick = 2
        custom = period?.let { it.from.toString() to it.to.toString() }
        category = cat
        filtering = false
    }
    if (editing) Editor(b,dao,selected) { editing = false }
}

@Composable private fun Categories(current: Category?, choose: (Category?) -> Unit, allowAll: Boolean, enabled: Boolean = true) {
    Column {
        val options = if (allowAll) listOf(null) + Category.entries else Category.entries
        for (line in options.chunked(3)) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (item in line) FilterChip(selected = current == item, enabled = enabled, onClick = { choose(item) },
                label = { Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    val icon = when (item) {
                        Category.food -> Icons.Outlined.Restaurant
                        Category.transport -> Icons.Outlined.DirectionsBus
                        Category.shopping -> Icons.Outlined.ShoppingBag
                        Category.entertainment -> Icons.Outlined.Movie
                        Category.housing -> Icons.Outlined.Home
                        Category.daily -> Icons.Outlined.LocalLaundryService
                        Category.other -> Icons.Outlined.MoreHoriz
                        null -> Icons.Outlined.Apps
                    }
                    Icon(icon,null,Modifier.size(20.dp))
                    Text(item?.label() ?: tr("全部","All"),style = MaterialTheme.typography.labelSmall)
                } }, modifier = Modifier.weight(1f))
        }
    }
}

@Composable private fun RangeDialog(range: Period, initial: Category?, today: LocalDate, close: () -> Unit,
                                    apply: (Period?,Category?) -> Unit) {
    var from by rememberSaveable { mutableStateOf(range.from.toString()) }
    var to by rememberSaveable { mutableStateOf(range.to.toString()) }
    var category by rememberSaveable { mutableStateOf(initial) }
    val valid = runCatching { Period(LocalDate.parse(from),LocalDate.parse(to),range.zone) }.getOrNull()
    AlertDialog(onDismissRequest = close, title = { Text(tr("筛选","Filter")) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Categories(category, { category = it }, true)
            Row {
                TextButton({ apply(Period(today,today,range.zone),category) }) { Text(tr("今天","Today")) }
                TextButton({ apply(Period.week(today,range.zone),category) }) { Text(tr("本周","Week")) }
                TextButton({ apply(null,category) }) { Text(tr("本月","Month")) }
            }
            OutlinedTextField(from,{ from = it },label = { Text(tr("起始日期","From") + " YYYY-MM-DD") })
            if (valid == null) Text(tr("请核对日期及先后顺序","Check both dates and their order"),color = MaterialTheme.colorScheme.error)
            OutlinedTextField(to,{ to = it },label = { Text(tr("结束日期","Through") + " YYYY-MM-DD") })
        }
    }, confirmButton = { Button({ apply(valid,category) }, enabled = valid != null) { Text(tr("应用","Apply")) } },
        dismissButton = { TextButton(close) { Text(tr("取消","Cancel")) } })
}

@Composable internal fun Editor(
    book: Book, dao: Ledger, old: Expense?,
    reviewed: Expense? = null, saving: Boolean = false, send: ((Expense) -> Unit)? = null,
    close: () -> Unit
) {
    val initial = old ?: reviewed
    val zone = ZoneId.of(book.zone)
    val draft = rememberSaveable { java.util.UUID.randomUUID().toString() }
    val instant = Instant.ofEpochMilli(rememberSaveable { initial?.time ?: System.currentTimeMillis() })
    val focus = remember { FocusRequester() }
    val formatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(java.time.format.ResolverStyle.STRICT)
    val original = formatter.format(instant.atZone(zone))
    var date by rememberSaveable { mutableStateOf(original) }
    var category by rememberSaveable { mutableStateOf(initial?.category ?: Category.food) }
    var amount by rememberSaveable { mutableStateOf(initial?.let { book.currency.show(it.minor) }.orEmpty()) }
    var title by rememberSaveable { mutableStateOf(initial?.title.orEmpty()) }
    var note by rememberSaveable { mutableStateOf(initial?.note.orEmpty()) }
    var deleting by remember { mutableStateOf(false) }
    var localBusy by remember { mutableStateOf(false) }
    val busy = localBusy || saving
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val minor = runCatching { book.currency.parse(amount) }.getOrNull()
    val time = runCatching {
        if (date == original) instant.toEpochMilli() else {
            val local = LocalDateTime.parse(date, formatter)
            local.toInstant(zone.rules.getValidOffsets(local).single()).toEpochMilli()
        }
    }.getOrNull()?.takeIf { reviewed == null ||
        Instant.ofEpochMilli(it).atZone(zone).toLocalDate() <= LocalDate.now(zone) }
    val allowed = reviewed == null || validText(note,500) && validText(title,100)
    fun commit() {
        if (busy) return
        if (reviewed != null) {
            requireNotNull(send)(reviewed.copy(minor=checkNotNull(minor),category=category,
                time=checkNotNull(time),title=title.trim(),note=note.trim()))
            return
        }
        localBusy = true
        scope.launch {
            try {
                if (deleting) dao.delete(checkNotNull(old))
                else dao.save(old,checkNotNull(minor),category,checkNotNull(time),title.trim(),note.trim(),draft)
                close()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true; localBusy = false }
        }
    }
    val compact = LocalConfiguration.current.screenHeightDp < 480
    AlertDialog(onDismissRequest = { if (!busy) close() },
        properties = androidx.compose.ui.window.DialogProperties(decorFitsSystemWindows = false, usePlatformDefaultWidth = false),
        modifier = Modifier.safeDrawingPadding().imePadding().padding(start = 12.dp,end = 12.dp,bottom = if (compact) 26.dp else 8.dp).widthIn(max = 460.dp),
        title = if (compact && !deleting) null else ({
        Text(if (deleting) tr("确认删除这笔消费？","Delete this expense?") else if (old == null)
            tr("记一笔","Add expense") else tr("消费详情","Expense details"))
    }), text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (reviewed != null) Text(tr("来自核对过的票据，保存后才会记入账本。",
                "From your reviewed receipt. Tap Save to add it to the ledger."))
            if (!deleting) {
                OutlinedTextField(amount,{ amount = it },enabled = !busy,singleLine = true,label = { Text(book.currency.name) },
                    isError = amount.isNotEmpty() && minor == null, modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("amount"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                if (initial == null && !compact) LaunchedEffect(Unit) { focus.requestFocus() }
                if (amount.isNotEmpty() && minor == null) Text(tr("请输入正金额，最多 ${book.currency.scale} 位小数。","Enter a positive amount with up to ${book.currency.scale} decimal places."),color = MaterialTheme.colorScheme.error)
                Categories(category,{ category = checkNotNull(it) },false,enabled = !busy)
                OutlinedTextField(date,{ date = it },enabled = !busy,label = { Text("YYYY-MM-DD HH:mm · $zone") }, isError = time == null, modifier = Modifier.fillMaxWidth())
                if (time == null) Text(tr("请核对日期、时间及账本时区","Check the date, time and ledger time zone"),color = MaterialTheme.colorScheme.error)
                OutlinedTextField(title,{ title = it.take(100) },enabled = !busy,modifier = Modifier.fillMaxWidth(),label = { Text(tr("标题","Title")) })
                OutlinedTextField(note,{ note = it.take(500) },enabled = !busy,modifier = Modifier.fillMaxWidth(),label = { Text(tr("备注","Notes")) })
                if (old != null) {
                    Text(tr("创建","Created") + " · " + formatter.format(Instant.ofEpochMilli(old.created).atZone(zone)),
                        style = MaterialTheme.typography.bodySmall)
                    Text(tr("更新","Updated") + " · " + formatter.format(Instant.ofEpochMilli(old.updated).atZone(zone)),
                        style = MaterialTheme.typography.bodySmall)
                    TextButton({ deleting = true },enabled = !busy) { Text(tr("删除","Delete"),color = MaterialTheme.colorScheme.error) }
                }
            }
            if (!allowed) Text(tr("请移除标题或备注中的控制字符。","Remove control characters from the title or note."),
                color = MaterialTheme.colorScheme.error)
            if (failed) Text(tr("保存失败，输入已保留。重试或重新打开已变更的记录。","Save failed. Retry or reopen a changed entry."),color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = { Button({ commit() },enabled = !busy && (deleting || minor != null && time != null && allowed),
        modifier = Modifier.testTag("commit")) { Text(if (deleting) tr("删除","Delete") else if (failed) tr("重试","Retry") else tr("保存","Save")) } },
        dismissButton = { TextButton(close,enabled = !busy,modifier = Modifier.testTag("expense_cancel")) {
            Text(tr("取消","Cancel"))
        } })
}
