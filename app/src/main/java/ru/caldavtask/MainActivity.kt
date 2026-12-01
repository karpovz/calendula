package ru.caldavtask

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import ru.caldavtask.protocol.*
import ru.caldavtask.data.*
import ru.caldavtask.notifications.ReminderScheduler
import java.net.URI
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SyncWorker.schedule(applicationContext)
        thread { runCatching { ReminderScheduler.reconcile(applicationContext) } }
        setContent { MaterialTheme { Surface(modifier = Modifier.fillMaxSize()) { Home() } } }
    }
}

data class Item(val resource: DavResource, val task: VTodo?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun Home() {
    var server by remember { mutableStateOf("https://caldav.yandex.ru/") }
    var login by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var client by remember { mutableStateOf<CalDavClient?>(null) }
    var collections by remember { mutableStateOf<List<DavResponse>>(emptyList()) }
    var selected by remember { mutableStateOf<DavResponse?>(null) }
    var items by remember { mutableStateOf<List<Item>>(emptyList()) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var due by remember { mutableStateOf("") }
    var eventEnd by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var location by remember { mutableStateOf("") }
    var eventUrl by remember { mutableStateOf("") }
    var eventMode by remember { mutableStateOf(false) }
    var timedEvent by remember { mutableStateOf(false) }
    var recurrence by remember { mutableStateOf("NONE") }
    var recurrenceMenu by remember { mutableStateOf(false) }
    var recurrenceInterval by remember { mutableStateOf("1") }
    var recurrenceCount by remember { mutableStateOf("") }
    var recurrenceUntil by remember { mutableStateOf("") }
    var recurrenceDays by remember { mutableStateOf<Set<java.time.DayOfWeek>>(emptySet()) }
    var remindBefore by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Item?>(null) }
    var pendingCount by remember { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf<Item?>(null) }
    var excludeOccurrence by remember { mutableStateOf<Item?>(null) }
    var occurrenceDate by remember { mutableStateOf("") }
    var windowMode by remember { mutableStateOf("ALL") }
    var windowDate by remember { mutableStateOf(LocalDate.now().toString()) }
    var conflicts by remember { mutableStateOf<List<SyncConflict>>(emptyList()) }
    var resolving by remember { mutableStateOf<SyncConflict?>(null) }
    var collectionName by remember { mutableStateOf("") }
    var taskCollection by remember { mutableStateOf(false) }
    var editCollection by remember { mutableStateOf<DavResponse?>(null) }
    var deleteCollection by remember { mutableStateOf<DavResponse?>(null) }
    var movingItem by remember { mutableStateOf<Item?>(null) }
    var moves by remember { mutableStateOf<List<PendingMove>>(emptyList()) }
    var stoppingMove by remember { mutableStateOf<PendingMove?>(null) }
    var renameText by remember { mutableStateOf("") }
    val context = LocalContext.current
    val store = remember { LocalStore(context.applicationContext) }
    val vault = remember { AccountVault(context.applicationContext) }
    var accounts by remember { mutableStateOf(runCatching { vault.load() }.getOrDefault(emptyList())) }
    val account = remember(server, login) { server.trimEnd('/') + "|" + login }
    val allowYandexOrganizer = remember(server) { runCatching { URI(server).host.equals("caldav.yandex.ru", ignoreCase = true) }.getOrDefault(false) }
    val handler = remember { Handler(Looper.getMainLooper()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun <T> execute(work: () -> T, done: (T) -> Unit) {
        busy = true; error = ""
        thread {
            try { val result = work(); handler.post { busy = false; done(result) } }
            catch (e: Exception) {
                if (e is java.io.IOException && client != null) runCatching { SyncWorker.requestNow(context.applicationContext) }
                handler.post {
                    busy = false; error = e.message ?: e.javaClass.simpleName
                    if (client != null) {
                        conflicts = runCatching { store.conflicts(account) }.getOrDefault(conflicts)
                        moves = runCatching { store.moves(account) }.getOrDefault(moves)
                        pendingCount = runCatching { store.pending(account).size }.getOrDefault(pendingCount)
                    }
                }
            }
        }
    }
    fun load(c: CalDavClient, collection: DavResponse) {
        items = store.list(account, collection.href).map { Item(it, VTodoReader.read(it.body).firstOrNull()) }
        pendingCount = store.pending(account).size
        conflicts = store.conflicts(account)
        moves = store.moves(account)
        thread { runCatching { ReminderScheduler.reconcile(context.applicationContext) } }
        execute({
            SyncEngine(store, c, account).refresh(collection.href).map { Item(it, VTodoReader.read(it.body).firstOrNull()) }
        }) { items = it; pendingCount = store.pending(account).size; conflicts = store.conflicts(account); moves = store.moves(account); thread { runCatching { ReminderScheduler.reconcile(context.applicationContext) } } }
    }
    movingItem?.let { item ->
        val source = selected!!
        val targets = collections.filter { it.href != source.href && ("VEVENT" in it.components || it.components.intersect(setOf("VEVENT", "VTODO")).isEmpty()) }
        AlertDialog(onDismissRequest = { movingItem = null }, title = { Text(stringResource(R.string.move_choose_calendar)) },
            text = { Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                if (targets.isEmpty()) Text(stringResource(R.string.move_no_calendar))
                targets.forEach { target ->
                    val targetName = target.properties[DavProperty("DAV:", "displayname")].orEmpty()
                    TextButton(enabled = !busy, onClick = {
                        movingItem = null; val c = client!!
                        val sourceName = source.properties[DavProperty("DAV:", "displayname")].orEmpty()
                        // Some servers (including Yandex) address copies by their original
                        // resource name even when they accept a PUT to another name.
                        val sourceNamePart = URI(item.resource.href).rawPath.substringAfterLast('/')
                        require(sourceNamePart.isNotBlank() && sourceNamePart != "." && sourceNamePart != "..")
                        val destination = URI(target.href.trimEnd('/') + "/").resolve("./" + sourceNamePart).toString()
                        execute({
                            require(ICalendarWriter.canDeleteWithoutScheduling(item.resource.body, allowYandexOrganizer)) { "Cannot move an event with participants" }
                            store.enqueueMove(account, source.href, item.resource, target.href, destination, sourceName, targetName, allowYandexOrganizer)
                        }) { load(c, source) }
                    }) { Text(targetName.ifBlank { target.href }) }
                }
            } }, confirmButton = { TextButton(onClick = { movingItem = null }) { Text(stringResource(R.string.cancel)) } })
    }
    stoppingMove?.let { move ->
        AlertDialog(onDismissRequest = { stoppingMove = null }, title = { Text(stringResource(R.string.move_stop)) },
            text = { Text(stringResource(R.string.move_stop_warning)) },
            confirmButton = { TextButton(onClick = {
                stoppingMove = null
                execute({ store.stopMove(account, move.id) }) { moves = store.moves(account); selected?.let { load(client!!, it) } }
            }) { Text(stringResource(R.string.move_stop)) } },
            dismissButton = { TextButton(onClick = { stoppingMove = null }) { Text(stringResource(R.string.cancel)) } })
    }
    resolving?.let { conflict ->
        fun summary(body: String?): String = body?.let { raw -> runCatching {
            val task = VTodoReader.read(raw).firstOrNull()
            val event = if (task == null) EventReader.read(raw) else null
            if (task != null) listOfNotNull(task.summary, task.due, task.status).joinToString(" · ")
            else event?.let { listOfNotNull(it.title, it.start, it.end).joinToString(" · ") }
        }.getOrNull() } ?: context.getString(R.string.conflict_missing)
        AlertDialog(onDismissRequest = { resolving = null }, title = { Text(stringResource(R.string.conflict_title)) },
            text = { Column { Text(stringResource(R.string.conflict_local, summary(conflict.operation.body))); Text(stringResource(R.string.conflict_remote, summary(conflict.remote?.body))) } },
            confirmButton = { TextButton(enabled = conflict.remote?.etag != null && conflict.operation.kind != "CREATE", onClick = {
                resolving = null
                execute({ store.resolve(account, conflict, true) }) { selected?.let { load(client!!, it) } }
            }) { Text(stringResource(R.string.conflict_keep_local)) } },
            dismissButton = { TextButton(onClick = {
                resolving = null
                execute({ store.resolve(account, conflict, false) }) { selected?.let { load(client!!, it) } }
            }) { Text(stringResource(R.string.conflict_use_remote)) } })
    }
    editCollection?.let { collection ->
        AlertDialog(onDismissRequest = { editCollection = null }, title = { Text(stringResource(R.string.rename_collection)) },
            text = { OutlinedTextField(renameText, { renameText = it }, label = { Text(stringResource(R.string.title)) }) },
            confirmButton = { TextButton(enabled = renameText.isNotBlank() && !busy, onClick = {
                val title = renameText; editCollection = null; val c = client!!
                execute({ c.renameCalendar(collection.href, title); c.discover().also { store.saveCollections(account, it) } }) { collections = it }
            }) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton(onClick = { editCollection = null; deleteCollection = collection }) { Text(stringResource(R.string.delete)) } })
    }
    deleteCollection?.let { collection ->
        AlertDialog(onDismissRequest = { deleteCollection = null }, title = { Text(stringResource(R.string.delete_collection)) },
            text = { Text(stringResource(R.string.delete_collection_warning)) },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                deleteCollection = null; val c = client!!
                execute({
                    synchronized(QueueLock) {
                        require(!store.hasPendingInCollection(account, collection.href)) { "Collection has unsynchronized changes or conflicts" }
                        c.deleteCalendar(collection.href)
                        c.discover().also { store.saveCollections(account, it) }
                    }
                }) { collections = it; thread { runCatching { ReminderScheduler.reconcile(context.applicationContext) } } }
            }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { deleteCollection = null }) { Text(stringResource(R.string.cancel)) } })
    }
    excludeOccurrence?.let { item ->
        AlertDialog(onDismissRequest = { excludeOccurrence = null }, title = { Text(stringResource(R.string.exclude_occurrence)) },
            text = { Column { Text(stringResource(R.string.exclude_occurrence_hint)); OutlinedTextField(occurrenceDate, { occurrenceDate = it }, singleLine = true) } },
            confirmButton = { TextButton(enabled = !busy && occurrenceDate.isNotBlank(), onClick = {
                val input = occurrenceDate; excludeOccurrence = null; val c = client ?: return@TextButton; val collection = selected ?: return@TextButton
                execute({
                    val date = LocalDate.parse(input.trim())
                    require(item.resource.etag != null || store.pending(account).any { it.href == item.resource.href && it.kind == "CREATE" }) { "No ETag" }
                    val updated = ICalendarWriter.excludeAllDayOccurrence(item.resource.body, date, allowYandexOrganizer)
                    store.enqueue(account, collection.href, item.resource.copy(body = updated), "UPDATE")
                }) { load(c, collection) }
            }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { excludeOccurrence = null }) { Text(stringResource(R.string.cancel)) } })
    }
    deleting?.let { item ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.confirm_delete_title)) },
            text = { Text(stringResource(R.string.confirm_delete_message)) },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    val c = client ?: return@TextButton
                    val collection = selected ?: return@TextButton
                    execute({
                        require(ICalendarWriter.canDeleteWithoutScheduling(item.resource.body, allowYandexOrganizer)) { "Deleting shared resources is not supported" }
                        require(item.resource.etag != null || store.pending(account).any { it.href == item.resource.href && it.kind == "CREATE" }) { "No ETag" }
                        store.enqueue(account, collection.href, item.resource, "DELETE")
                    }) { load(c, collection) }
                }) { Text(stringResource(R.string.delete)) }
            }, dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } })
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        if (android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            OutlinedButton(onClick = { permission.launch(android.Manifest.permission.POST_NOTIFICATIONS) }) { Text(stringResource(R.string.enable_notifications)) }
        }
        if (android.os.Build.VERSION.SDK_INT >= 31 && !context.getSystemService(android.app.AlarmManager::class.java).canScheduleExactAlarms()) {
            Text(stringResource(R.string.reminder_may_be_delayed))
            TextButton(onClick = { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, android.net.Uri.parse("package:" + context.packageName))) }) { Text(stringResource(R.string.allow_exact_reminders)) }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (client != null && pendingCount > 0) Text(stringResource(R.string.pending_changes, pendingCount))
        if (client != null && conflicts.isNotEmpty()) conflicts.forEach { conflict ->
            OutlinedButton(enabled = !busy, onClick = { resolving = conflict }) { Text(stringResource(R.string.conflict_title)) }
        }
        if (client != null && moves.isNotEmpty()) moves.forEach { move ->
            if (move.state.startsWith("ATTENTION")) {
                Text(stringResource(when (move.state) { "ATTENTION_VERIFY" -> R.string.move_attention_verify; "ATTENTION_SOURCE" -> R.string.move_attention_source; else -> R.string.move_attention }))
                OutlinedButton(enabled = !busy, onClick = { stoppingMove = move }) { Text(stringResource(R.string.move_stop)) }
            } else {
                Text(stringResource(when (move.state) { "VERIFY" -> R.string.move_verifying; "DELETE" -> R.string.move_deleting_source; else -> R.string.move_pending }))
                OutlinedButton(enabled = !busy, onClick = { stoppingMove = move }) { Text(stringResource(R.string.move_stop)) }
            }
        }
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        if (client == null) {
            accounts.forEach { saved ->
                OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                    server = saved.server; login = saved.login
                    val id = saved.server.trimEnd('/') + "|" + saved.login
                    collections = store.collections(id)
                    moves = store.moves(id)
                    client = CalDavClient(saved.server, saved.login, saved.password)
                }) { Text(saved.login + " — " + saved.server) }
            }
            OutlinedTextField(server, { server = it }, label = { Text(stringResource(R.string.server)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(login, { login = it }, label = { Text(stringResource(R.string.login)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(password, { password = it }, label = { Text(stringResource(R.string.password)) }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
            Button(enabled = !busy && login.isNotBlank() && password.isNotBlank(), onClick = {
                val saved = SavedAccount(server, login, password)
                execute({
                    val c = CalDavClient(saved.server, saved.login, saved.password)
                    val found = c.discover()
                    vault.save(saved)
                    store.saveCollections(saved.server.trimEnd('/') + "|" + saved.login, found)
                    c to found
                }) { result -> collections = result.second; client = result.first; accounts = vault.load(); password = "" }
            }) { Text(stringResource(R.string.connect)) }
        } else if (selected == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy, onClick = { val c = client!!; execute({ c.discover().also { store.saveCollections(account, it) } }) { collections = it; thread { runCatching { ReminderScheduler.reconcile(context.applicationContext) } } } }) { Text(stringResource(R.string.refresh)) }
                OutlinedButton(enabled = !busy, onClick = { client = null; collections = emptyList(); items = emptyList() }) { Text(stringResource(R.string.disconnect)) }
            }
            Text(stringResource(R.string.calendars), style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(collectionName, { collectionName = it }, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.collection_name)) })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { taskCollection = false }) { Text(stringResource(R.string.calendar_type)) }
                OutlinedButton(onClick = { taskCollection = true }) { Text(stringResource(R.string.task_list_type)) }
            }
            Text(stringResource(if (taskCollection) R.string.task_list_type else R.string.calendar_type))
            Button(enabled = !busy && collectionName.isNotBlank(), onClick = {
                val c = client!!; val title = collectionName; val isTask = taskCollection
                execute({
                    if (c.calendarHome == null) c.discover()
                    val home = requireNotNull(c.calendarHome)
                    val target = URI(home.trimEnd('/') + "/").resolve(UUID.randomUUID().toString() + "/").toString()
                    c.createCalendar(target, title, isTask)
                    c.discover().also { store.saveCollections(account, it) }
                }) { collections = it; collectionName = "" }
            }) { Text(stringResource(R.string.create)) }
            collections.forEach { collection ->
                val label = collection.properties[DavProperty("DAV:", "displayname")].orEmpty().ifBlank { collection.href }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                    selected = collection
                    eventMode = "VEVENT" in collection.components && "VTODO" !in collection.components
                    editing = null; name = ""; due = ""; eventEnd = ""; description = ""; location = ""; eventUrl = ""
                    load(client!!, collection)
                }) { Text(label + "  " + collection.components.filter { it != "CALENDAR" }.joinToString()) }
                TextButton(enabled = !busy, onClick = { editCollection = collection; renameText = label }) { Text(stringResource(R.string.edit)) }
                }
            }
            if (collections.isEmpty()) Text(stringResource(R.string.no_calendars))
        } else {
            val c = client!!
            val collection = selected!!
            val editingSeries = editing?.let { it.task == null && EventReader.read(it.resource.body)?.recurring == true } == true
            val advertised = collection.components.intersect(setOf("VEVENT", "VTODO"))
            val supportsTasks = advertised.isEmpty() || "VTODO" in advertised
            val supportsEvents = advertised.isEmpty() || "VEVENT" in advertised
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !busy, onClick = { selected = null; items = emptyList(); editing = null }) { Text(stringResource(R.string.back)) }
                Button(enabled = !busy, onClick = { load(c, collection) }) { Text(stringResource(R.string.refresh)) }
            }
            Text(collection.properties[DavProperty("DAV:", "displayname")].orEmpty().ifBlank { collection.href }, style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !busy && editing == null && supportsTasks, onClick = { eventMode = false }) { Text(stringResource(R.string.task_editor)) }
                OutlinedButton(enabled = !busy && editing == null && supportsEvents, onClick = { eventMode = true }) { Text(stringResource(R.string.event)) }
            }
            Text(stringResource(if (eventMode) R.string.event else R.string.task_editor))
            if (eventMode && editing == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { timedEvent = false }) { Text(stringResource(R.string.event)) }
                OutlinedButton(onClick = { timedEvent = true }) { Text(stringResource(R.string.timed_event)) }
            }
            if (eventMode && editing == null) {
                val label = when (recurrence) { "DAILY" -> R.string.repeat_daily; "WEEKLY" -> R.string.repeat_weekly; "MONTHLY" -> R.string.repeat_monthly; "YEARLY" -> R.string.repeat_yearly; else -> R.string.repeat_none }
                Box {
                    OutlinedButton(onClick = { recurrenceMenu = true }) { Text(stringResource(label)) }
                    DropdownMenu(expanded = recurrenceMenu, onDismissRequest = { recurrenceMenu = false }) {
                        listOf("NONE" to R.string.repeat_none, "DAILY" to R.string.repeat_daily, "WEEKLY" to R.string.repeat_weekly, "MONTHLY" to R.string.repeat_monthly, "YEARLY" to R.string.repeat_yearly).forEach { (value, text) ->
                            DropdownMenuItem(text = { Text(stringResource(text)) }, onClick = { recurrence = value; recurrenceMenu = false })
                        }
                    }
                }
                if (recurrence != "NONE") {
                    OutlinedTextField(recurrenceInterval, { recurrenceInterval = it }, label = { Text(stringResource(R.string.repeat_interval)) }, singleLine = true)
                    OutlinedTextField(recurrenceCount, { recurrenceCount = it }, label = { Text(stringResource(R.string.repeat_count)) }, singleLine = true)
                    OutlinedTextField(recurrenceUntil, { recurrenceUntil = it }, label = { Text(stringResource(R.string.repeat_until)) }, singleLine = true)
                    if (recurrence == "WEEKLY") {
                        Text(stringResource(R.string.repeat_weekdays_hint))
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            val dayLabels = listOf(R.string.day_mon, R.string.day_tue, R.string.day_wed, R.string.day_thu, R.string.day_fri, R.string.day_sat, R.string.day_sun)
                            java.time.DayOfWeek.values().forEachIndexed { index, day ->
                                FilterChip(selected = day in recurrenceDays, onClick = { recurrenceDays = if (day in recurrenceDays) recurrenceDays - day else recurrenceDays + day }, label = { Text(stringResource(dayLabels[index])) }, modifier = Modifier.padding(end = 4.dp))
                            }
                        }
                    }
                }
                if (recurrence == "NONE" || !timedEvent) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(checked = remindBefore, onCheckedChange = { remindBefore = it })
                    Text(stringResource(R.string.remind_15))
                }
            }
            if (!eventMode && editing == null) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(checked = remindBefore, onCheckedChange = { remindBefore = it })
                Text(stringResource(R.string.task_reminder))
            }
            OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.title)) }, modifier = Modifier.fillMaxWidth())
            if (editingSeries) Text(stringResource(R.string.series_title_only))
            OutlinedTextField(due, { due = it }, enabled = !editingSeries, label = { Text(stringResource(if (eventMode && timedEvent) R.string.event_time else if (eventMode) R.string.event_day else R.string.due)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            if (eventMode) {
                OutlinedTextField(eventEnd, { eventEnd = it }, enabled = !editingSeries, label = { Text(stringResource(if (timedEvent) R.string.event_end_time else R.string.event_end_day)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(description, { description = it }, enabled = !editingSeries, label = { Text(stringResource(R.string.event_description)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(location, { location = it }, enabled = !editingSeries, label = { Text(stringResource(R.string.event_location)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(eventUrl, { eventUrl = it }, enabled = !editingSeries, label = { Text(stringResource(R.string.event_url)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            }
            Button(enabled = !busy && name.isNotBlank(), onClick = {
                val text = name; val date = due.replace("-", ""); val input = due; val item = editing; val isEvent = eventMode; val timed = timedEvent
                val endInput = eventEnd.trim()
                val rule = recurrence; val intervalInput = recurrenceInterval; val countInput = recurrenceCount; val untilInput = recurrenceUntil; val weekdays = recurrenceDays; val remind = remindBefore; val isSeries = editingSeries
                val eventDescription = description; val eventLocation = location; val url = eventUrl
                execute({
                    if (item == null) {
                        val (uid, payload) = if (isEvent && timed) {
                            val time = LocalDateTime.parse(input.trim(), DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(java.time.format.ResolverStyle.STRICT))
                            val endTime = endInput.takeIf { it.isNotEmpty() }?.let { LocalDateTime.parse(it, DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(java.time.format.ResolverStyle.STRICT)) } ?: time.plusHours(1)
                            ICalendarWriter.createTimedEvent(text, time, ZoneId.systemDefault(), endTime)
                        } else {
                            val end = if (isEvent) (endInput.takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it) } ?: LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE)).plusDays(1).format(DateTimeFormatter.BASIC_ISO_DATE) else ""
                            ICalendarWriter.create(if (isEvent) "VEVENT" else "VTODO", text, date, end)
                        }
                        val target = URI(collection.href.trimEnd('/') + "/").resolve("$uid.ics").toString()
                        require(isEvent || !remind || date.isNotBlank()) { "Task needs a due date for a reminder" }
                        val details = if (isEvent) ICalendarWriter.updateEventDetails(payload, eventDescription, eventLocation, url) else payload
                        val withReminder = if (isEvent && remind && (rule == "NONE" || !timed)) ICalendarWriter.addDisplayReminder(details, 15) else details
                        val finalPayload = if (isEvent && rule != "NONE") ICalendarWriter.addRecurrence(withReminder, rule, intervalInput.toInt(), countInput.takeIf { it.isNotBlank() }?.toInt(), untilInput.takeIf { it.isNotBlank() }?.let { LocalDate.parse(it.trim()) }, if (rule == "WEEKLY") weekdays else emptySet()) else withReminder
                        store.enqueue(account, collection.href, DavResource(target, null, finalPayload), "CREATE", if (!isEvent && remind) 15 else null)
                    } else {
                        val tag = item.resource.etag
                        require(tag != null || store.pending(account).any { it.href == item.resource.href && it.kind == "CREATE" }) { "Server did not return an ETag; update disabled" }
                        val updated = if (item.task == null && isSeries) {
                            ICalendarWriter.renameSeries(item.resource.body, text, allowYandexOrganizer)
                        } else if (item.task == null && timed) {
                            val time = LocalDateTime.parse(input.trim(), DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(java.time.format.ResolverStyle.STRICT))
                            val endTime = endInput.takeIf { it.isNotEmpty() }?.let { LocalDateTime.parse(it, DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(java.time.format.ResolverStyle.STRICT)) }
                            ICalendarWriter.updateUtcEvent(item.resource.body, text, time, ZoneId.systemDefault(), allowYandexOrganizer, endTime)
                        } else if (item.task == null) {
                            val event = requireNotNull(EventReader.read(item.resource.body))
                            val originalStart = LocalDate.parse(event.start, DateTimeFormatter.BASIC_ISO_DATE)
                            val originalEnd = LocalDate.parse(event.end, DateTimeFormatter.BASIC_ISO_DATE)
                            val days = java.time.temporal.ChronoUnit.DAYS.between(originalStart, originalEnd)
                            val newEnd = (endInput.takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it).plusDays(1) } ?: LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE).plusDays(days)).format(DateTimeFormatter.BASIC_ISO_DATE)
                            ICalendarWriter.updateAllDayEvent(item.resource.body, text, date, newEnd, allowYandexOrganizer)
                        } else ICalendarWriter.updateTask(item.resource.body, text, date, item.task.status == "COMPLETED")
                        val finalUpdate = if (item.task == null && !isSeries) ICalendarWriter.updateEventDetails(updated, eventDescription, eventLocation, url, allowYandexOrganizer) else updated
                        store.enqueue(account, collection.href, DavResource(item.resource.href, tag, finalUpdate), "UPDATE")
                    }
                }) { name = ""; due = ""; eventEnd = ""; description = ""; location = ""; eventUrl = ""; editing = null; recurrence = "NONE"; recurrenceInterval = "1"; recurrenceCount = ""; recurrenceUntil = ""; recurrenceDays = emptySet(); remindBefore = false; load(c, collection) }
            }) { Text(stringResource(if (editing == null) R.string.create else R.string.save)) }
            if (editing != null) TextButton(onClick = { editing = null; name = ""; due = "" }) { Text(stringResource(R.string.cancel)) }
            Text(stringResource(R.string.items), style = MaterialTheme.typography.titleMedium)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("ALL" to R.string.view_all, "DAY" to R.string.view_day, "WEEK" to R.string.view_week, "MONTH" to R.string.view_month).forEach { (mode, label) ->
                    FilterChip(selected = windowMode == mode, onClick = { windowMode = mode }, label = { Text(stringResource(label)) })
                }
            }
            val chosenDate = remember(windowDate) { runCatching { LocalDate.parse(windowDate.trim()) }.getOrNull() }
            if (windowMode != "ALL") {
                OutlinedTextField(windowDate, { windowDate = it }, label = { Text(stringResource(R.string.view_date)) }, singleLine = true, isError = chosenDate == null)
            }
            val filtered = remember(items, windowMode, chosenDate) {
                var unknown = 0
                val range = if (windowMode == "ALL" || chosenDate == null) null else when (windowMode) {
                    "DAY" -> chosenDate to chosenDate.plusDays(1)
                    "WEEK" -> chosenDate.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)).let { it to it.plusDays(7) }
                    else -> chosenDate.withDayOfMonth(1).let { it to it.plusMonths(1) }
                }
                val visible = items.filter { item ->
                    if (range == null || item.task != null) true else {
                        val result = EventWindow.overlaps(item.resource.body, range.first, range.second, ZoneId.systemDefault())
                        if (result == null) { unknown++; true } else result
                    }
                }
                visible to unknown
            }
            if (filtered.second > 0) Text(stringResource(R.string.view_unsupported, filtered.second))
            filtered.first.forEach { item ->
                val task = item.task
                Divider()
                if (task != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text((if (task.status == "COMPLETED") "✓ " else "") + (task.summary ?: task.uid.orEmpty()))
                            if (task.due != null) Text(task.due)
                        }
                        TextButton(enabled = !busy && (task.due == null || (task.due.length == 8 && task.dueParameters?.contains("VALUE=DATE", true) == true)), onClick = { eventMode = false; editing = item; name = task.summary.orEmpty(); due = task.due.orEmpty() }) { Text(stringResource(R.string.edit)) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = !busy, onClick = {
                            execute({
                                val tag = item.resource.etag
                                require(tag != null || store.pending(account).any { it.href == item.resource.href && it.kind == "CREATE" }) { "No ETag" }
                                val rawDue = task.due.orEmpty()
                                require(rawDue.isEmpty() || (rawDue.length == 8 && task.dueParameters?.contains("VALUE=DATE", true) == true)) { "Timed due dates are read-only" }
                                store.enqueue(account, collection.href, DavResource(item.resource.href, tag, ICalendarWriter.updateTask(item.resource.body, task.summary.orEmpty(), rawDue, task.status != "COMPLETED")), "UPDATE")
                            }) { load(c, collection) }
                        }) { Text(stringResource(if (task.status == "COMPLETED") R.string.reopen else R.string.complete)) }
                        OutlinedButton(enabled = !busy, onClick = { deleting = item }) { Text(stringResource(R.string.delete)) }
                    }
                } else {
                    val event = EventReader.read(item.resource.body)
                    if (event == null) Text(stringResource(R.string.event_or_other))
                    else Column(Modifier.fillMaxWidth()) {
                        Column {
                            Text(event.title)
                            if (event.start != null) Text(event.start)
                            if (event.recurring) {
                                val preview = remember(item.resource.body) {
                                    runCatching { AllDayRecurrence.occurrences(item.resource.body, LocalDate.now(), LocalDate.now().plusDays(90)) }.getOrNull()
                                }
                                if (preview == null) Text(stringResource(R.string.recurrence_preview_unsupported))
                                else Text(stringResource(R.string.recurrence_preview, preview.take(10).joinToString(", ")))
                            }
                        }
                        val utcEditable = !event.allDay && event.start?.matches(Regex("\\d{8}T\\d{4}00Z")) == true && event.end?.matches(Regex("\\d{8}T\\d{4}00Z")) == true
                        val seriesEditable = event.recurring && item.resource.body.lineSequence().count { it.trimEnd('\r').equals("BEGIN:VEVENT", true) } == 1 && ICalendarWriter.canDeleteWithoutScheduling(item.resource.body, allowYandexOrganizer)
                        Row {
                        TextButton(enabled = !busy && (seriesEditable || (event.allDay && event.start?.length == 8 && event.end?.length == 8) || utcEditable), onClick = {
                            eventMode = true; timedEvent = utcEditable; editing = item; name = event.title
                            description = event.description; location = event.location; eventUrl = event.url
                            due = if (utcEditable) java.time.Instant.from(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssX").parse(event.start)).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")) else event.start.orEmpty()
                            eventEnd = if (utcEditable) java.time.Instant.from(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssX").parse(event.end)).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")) else if (event.allDay && event.end?.length == 8) LocalDate.parse(event.end, DateTimeFormatter.BASIC_ISO_DATE).minusDays(1).toString() else ""
                        }) { Text(stringResource(R.string.edit)) }
                        TextButton(enabled = !busy, onClick = { deleting = item }) { Text(stringResource(R.string.delete)) }
                        TextButton(enabled = !busy && item.resource.etag != null && ICalendarWriter.canDeleteWithoutScheduling(item.resource.body, allowYandexOrganizer), onClick = { movingItem = item }) { Text(stringResource(R.string.move)) }
                        }
                        if (seriesEditable && event.allDay) TextButton(enabled = !busy, onClick = { occurrenceDate = LocalDate.now().toString(); excludeOccurrence = item }) { Text(stringResource(R.string.exclude_occurrence)) }
                    }
                }
            }
        }
    }
}

