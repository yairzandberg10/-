package app.dot

import android.content.Context
import android.view.KeyEvent as AKey
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class Screen { Pair, Home, Chat, Tasks, Approvals, Feed, Call }

/** Physical keys (digits, call) are routed from the Activity to whichever screen is active. */
object Keys {
    var handler: ((Int) -> Boolean)? = null
}

object Foreground {
    val active = mutableStateOf(true)
}

@Composable
fun OnKeys(handler: (Int) -> Boolean) {
    val h by rememberUpdatedState(handler)
    DisposableEffect(Unit) {
        val f: (Int) -> Boolean = { h(it) }
        Keys.handler = f
        onDispose { if (Keys.handler === f) Keys.handler = null }
    }
}

private fun now() = System.currentTimeMillis() / 1000.0

/* ================================================================ root */

@Composable
fun DotApp(prefs: Prefs, api: Api, micGranted: Boolean, requestMic: () -> Unit) {
    var screen by remember { mutableStateOf(if (prefs.paired) Screen.Home else Screen.Pair) }
    var state by remember { mutableStateOf(DotState()) }
    val messages = remember { mutableStateListOf<Msg>() }
    var sending by remember { mutableStateOf(false) }
    var live by remember { mutableStateOf("") }       // the reply as it streams in
    var doing by remember { mutableStateOf("") }      // what Claude Code is doing right now
    var newTask by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun refreshSeen(s: DotState) {
        s.notes.maxOfOrNull { it.id }?.let { if (it > prefs.lastNotified) prefs.lastNotified = it }
    }

    // Lightweight polling only while the app is on screen (no model involved, a small JSON).
    LaunchedEffect(screen == Screen.Pair) {
        if (screen == Screen.Pair) return@LaunchedEffect
        runCatching { api.history() }.onSuccess { messages.clear(); messages.addAll(it) }
        while (true) {
            if (!Foreground.active.value) { delay(1000); continue }
            try {
                state = api.state()
                refreshSeen(state)
            } catch (e: AuthError) {
                prefs.forget(); screen = Screen.Pair; return@LaunchedEffect
            } catch (e: Exception) {
                state = state.copy(mood = "offline")
            }
            delay(if (state.mood == "thinking" || sending) 2500 else 5000)
        }
    }

    fun send(text: String) {
        val t = text.trim()
        if (t.isEmpty() || sending) return
        messages.add(Msg("user", t, now()))
        sending = true
        live = ""; doing = ""
        scope.launch {
            try {
                var final = ""
                api.chatStream(t) { e ->
                    when (e.optString("t")) {
                        "delta" -> { live += e.optString("text") }
                        "tool" -> { doing = e.optString("text") }
                        "done" -> { final = e.optString("reply") }
                    }
                }
                messages.add(Msg("dot", final.ifBlank { live }, now()))
            } catch (e: AuthError) {
                prefs.forget(); screen = Screen.Pair
            } catch (e: Exception) {
                messages.add(Msg("dot", "לא הצלחתי להגיע לדוט. בדוק שהמחשב דולק ושאתה באותה רשת.", now(), error = true))
            } finally {
                sending = false; live = ""; doing = ""
                runCatching { api.state() }.onSuccess { state = it }
            }
        }
    }

    BackHandler(enabled = screen != Screen.Home && screen != Screen.Pair) { screen = Screen.Home; newTask = false }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Column(Modifier.fillMaxSize().background(C.bg)) {
            if (screen != Screen.Pair && screen != Screen.Call) {
                Header(state, when (screen) {
                    Screen.Chat -> "שיחה"; Screen.Tasks -> "משימות"; Screen.Approvals -> "אישורים"
                    Screen.Feed -> "יומן"; else -> prefs.name
                })
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (screen) {
                    Screen.Pair -> PairScreen(api) { screen = Screen.Home }
                    Screen.Home -> HomeScreen(state, prefs) { s, nt -> newTask = nt; screen = s }
                    Screen.Chat -> ChatScreen(messages, sending, live, doing, ::send)
                    Screen.Call -> CallScreen(api, micGranted, requestMic) { screen = Screen.Home }
                    Screen.Tasks -> TasksScreen(state, newTask) { goal ->
                        scope.launch { runCatching { api.task(goal) }; runCatching { api.state() }.onSuccess { state = it } }
                    }
                    Screen.Approvals -> ApprovalsScreen(state) { id, yes ->
                        scope.launch {
                            runCatching { api.approve(id, yes) }
                            runCatching { api.state() }.onSuccess { state = it }
                        }
                    }
                    Screen.Feed -> FeedScreen(state, prefs)
                }
            }
        }
    }
}

/* ================================================================ home: the screen mirrors the keys under it */

@Composable
fun HomeScreen(state: DotState, prefs: Prefs, go: (Screen, Boolean) -> Unit) {
    val unseen = state.notes.count { it.id > prefs.lastSeenNote }
    OnKeys { k ->
        when (k) {
            AKey.KEYCODE_1 -> go(Screen.Chat, false)
            AKey.KEYCODE_2 -> go(Screen.Tasks, false)
            AKey.KEYCODE_3 -> go(Screen.Approvals, false)
            AKey.KEYCODE_4 -> go(Screen.Feed, false)
            AKey.KEYCODE_5 -> go(Screen.Tasks, true)
            AKey.KEYCODE_6, AKey.KEYCODE_0, AKey.KEYCODE_CALL -> go(Screen.Call, false)
            else -> return@OnKeys false
        }
        true
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 12.dp)) {
        val headline = if (state.mood == "resting" && state.blockedUntil > 0) "נח עד ${hhmm(state.blockedUntil)}."
        else moodWord[state.mood] ?: ""
        BasicText(headline, style = T.display)
        Spacer(Modifier.height(4.dp))
        val parts = buildList {
            if (state.activeTasks > 0) add("${state.activeTasks} משימות פעילות")
            if (state.approvals.isNotEmpty()) add("${state.approvals.size} מחכים לאישור")
        }
        BasicText(
            when {
                state.mood == "offline" -> "המחשב של דוט לא עונה."
                parts.isEmpty() -> "שקט. אעיר אותך כשיהיה משהו."
                else -> parts.joinToString(" · ")
            }, style = T.small
        )
        Spacer(Modifier.height(10.dp))
        Rule()
        Column(Modifier.weight(1f).fillMaxWidth()) {
            state.notes.take(2).forEach { n ->
                Column(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (n.priority >= 2) {
                            Box(Modifier.size(5.dp).clip(CircleShape).background(C.dot)); Spacer(Modifier.width(5.dp))
                        }
                        BasicText(hhmm(n.ts), style = T.mono.copy(fontSize = 11.sp))
                        Spacer(Modifier.width(6.dp))
                        BasicText(n.title, style = T.label.copy(color = C.ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    BasicText(n.body, style = T.small, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        val gap = Arrangement.spacedBy(6.dp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = gap) {
            KeyTile("1", "שיחה", Modifier.weight(1f)) { go(Screen.Chat, false) }
            KeyTile("2", "משימות", Modifier.weight(1f), badge = state.activeTasks) { go(Screen.Tasks, false) }
            KeyTile("3", "אישורים", Modifier.weight(1f), badge = state.approvals.size,
                hot = state.approvals.isNotEmpty()) { go(Screen.Approvals, false) }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = gap) {
            KeyTile("4", "יומן", Modifier.weight(1f), badge = unseen) { go(Screen.Feed, false) }
            KeyTile("5", "משימה +", Modifier.weight(1f)) { go(Screen.Tasks, true) }
            KeyTile("6", "התקשר", Modifier.weight(1f), hot = true) { go(Screen.Call, false) }
        }
    }
}

/* ================================================================ conversation */

@Composable
fun ChatScreen(messages: List<Msg>, sending: Boolean, live: String, doing: String, onSend: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val fr = remember { FocusRequester() }
    LaunchedEffect(messages.size, sending, live.length / 80) { if (messages.isNotEmpty() || sending) list.animateScrollToItem(0) }
    LaunchedEffect(Unit) { delay(150); runCatching { fr.requestFocus() } }

    fun submit() {
        if (text.isNotBlank()) { onSend(text); text = "" }
    }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(), state = list, reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
        ) {
            if (sending) item {
                Column {
                    if (live.isNotBlank()) MessageView(Msg("dot", live, now()))
                    Typing(doing)
                }
            }
            items(messages.asReversed()) { m -> MessageView(m) }
            if (messages.isEmpty() && !sending) item {
                Column(Modifier.padding(top = 30.dp)) {
                    BasicText("מה על הלב?", style = T.display)
                    Spacer(Modifier.height(6.dp))
                    BasicText("כתוב, או לחץ ↑ כדי לגלול. \"משימה:\" פותח עבודה ברקע.", style = T.small)
                }
            }
        }
        Rule()
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.Bottom) {
            BasicTextField(
                value = text, onValueChange = { text = it },
                modifier = Modifier.weight(1f).focusRequester(fr).onPreviewKeyEvent { e ->
                    val c = e.nativeKeyEvent.keyCode
                    if (e.type == KeyEventType.KeyDown && text.isNotBlank() &&
                        (c == AKey.KEYCODE_ENTER || c == AKey.KEYCODE_DPAD_CENTER || c == AKey.KEYCODE_CALL)
                    ) { submit(); true } else false
                },
                textStyle = T.read,
                cursorBrush = SolidColor(C.dot),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submit() }),
                decorationBox = { inner ->
                    Box(Modifier.padding(vertical = 6.dp)) {
                        if (text.isEmpty()) BasicText("כתוב לדוט…", style = T.read.copy(color = C.faint))
                        inner()
                    }
                }
            )
            Spacer(Modifier.width(8.dp))
            Box(Modifier.size(36.dp).dotClick(CircleShape) { submit() }, contentAlignment = Alignment.Center) {
                val on = text.isNotBlank()
                Canvas(Modifier.size(if (on) 13.dp else 10.dp)) { drawCircle(if (on) C.dot else C.faint) }
            }
        }
    }
}

@Composable
fun MessageView(m: Msg) {
    val dot = m.role != "user"
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp).dotClick(RoundedCornerShape(6.dp)) {}.padding(vertical = 6.dp, horizontal = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (dot) Box(Modifier.size(5.dp).clip(CircleShape).background(C.dot))
            else Box(Modifier.width(10.dp).height(1.dp).background(C.faint))
            Spacer(Modifier.width(6.dp))
            BasicText((if (dot) "דוט" else "אתה") + " · " + hhmm(m.ts), style = T.mono.copy(fontSize = 11.sp))
        }
        Spacer(Modifier.height(3.dp))
        if (dot) BasicText(mdLite(m.text), style = if (m.error) T.body.copy(color = C.warn) else T.read)
        else BasicText(m.text, style = T.body.copy(color = C.muted))
    }
}

@Composable
fun Typing(doing: String = "") {
    Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Orb("thinking", 22.dp)
        Spacer(Modifier.width(8.dp))
        BasicText(doing.ifBlank { "חושב…" }, style = T.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/* ================================================================ tasks */

@Composable
fun TasksScreen(state: DotState, startNew: Boolean, onNew: (String) -> Unit) {
    var adding by remember { mutableStateOf(startNew) }
    var text by remember { mutableStateOf("") }
    val fr = remember { FocusRequester() }
    LaunchedEffect(adding) { if (adding) { delay(150); runCatching { fr.requestFocus() } } }
    OnKeys { k -> if (k == AKey.KEYCODE_5 && !adding) { adding = true; true } else false }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp)) {
        item {
            if (adding) {
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.Bottom) {
                    Field(text, { text = it }, "מה לעשות ברקע?", Modifier.weight(1f).focusRequester(fr),
                        onDone = { if (text.isNotBlank()) { onNew(text.trim()); text = ""; adding = false } })
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.dotClick { if (text.isNotBlank()) { onNew(text.trim()); text = ""; adding = false } }
                        .padding(8.dp)) { BasicText("פתח", style = T.body.copy(color = C.dot, fontWeight = FontWeight.SemiBold)) }
                }
            } else {
                Box(Modifier.fillMaxWidth().dotClick { adding = true }.padding(vertical = 10.dp, horizontal = 2.dp)) {
                    BasicText("+ משימה חדשה   ·  5", style = T.read.copy(color = C.dot))
                }
            }
            Rule()
        }
        items(state.tasks, key = { it.id }) { t -> TaskRow(t) }
        if (state.tasks.isEmpty()) item {
            BasicText("אין משימות פתוחות.", Modifier.padding(top = 24.dp), style = T.read.copy(color = C.faint))
        }
    }
}

@Composable
fun TaskRow(t: TaskItem) {
    Column(Modifier.fillMaxWidth().dotClick(RoundedCornerShape(6.dp)) {}.padding(vertical = 10.dp, horizontal = 2.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            StatusDot(t.status, Modifier.padding(top = 8.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                BasicText(t.goal, style = T.read.copy(fontSize = 16.sp, lineHeight = 22.sp), maxLines = 3, overflow = TextOverflow.Ellipsis)
                BasicText("${statusWord[t.status] ?: t.status} · ${t.steps}/${t.maxSteps}", style = T.mono.copy(fontSize = 11.sp))
                if (!t.result.isNullOrBlank()) BasicText(t.result, style = T.small, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    Rule()
}

@Composable
fun StatusDot(status: String, modifier: Modifier = Modifier) {
    Canvas(modifier.size(9.dp)) {
        val r = size.minDimension / 2
        val w = 1.5.dp.toPx()
        when (status) {
            "running" -> drawCircle(C.dot, r)
            "done" -> drawCircle(C.ink, r)
            "waiting_approval" -> { drawCircle(C.dotSoft, r * 1.6f); drawCircle(C.dot, r - w / 2, style = Stroke(w)) }
            "failed" -> drawCircle(C.warn, r)
            else -> drawCircle(C.faint, r - w / 2, style = Stroke(w))
        }
    }
}

/* ================================================================ approvals: 1 = approve (press twice), 3 = reject */

@Composable
fun ApprovalsScreen(state: DotState, onDecide: (Int, Boolean) -> Unit) {
    val a = state.approvals.firstOrNull()
    var armed by remember(a?.id) { mutableStateOf(false) }
    LaunchedEffect(armed) { if (armed) { delay(3000); armed = false } }
    OnKeys { k ->
        if (a == null) return@OnKeys false
        when (k) {
            AKey.KEYCODE_1 -> {
                if (armed) { onDecide(a.id, true) } else { armed = true }
                true
            }
            AKey.KEYCODE_3 -> { onDecide(a.id, false); true }
            else -> false
        }
    }
    if (a == null) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally) {
            Orb("idle", 44.dp)
            Spacer(Modifier.height(12.dp))
            BasicText("אין על מה לחתום.", style = T.title)
            BasicText("דוט לא שולח, מוחק או משלם בלי שתגיד כן.", style = T.small.copy(textAlign = TextAlign.Center))
        }
        return
    }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        val more = if (state.approvals.size > 1) " · 1 מתוך ${state.approvals.size}" else ""
        BasicText("משימה #${a.taskId} · ${hhmm(a.ts)}$more", style = T.mono.copy(fontSize = 11.sp))
        Spacer(Modifier.height(6.dp))
        BasicText(a.action, style = T.title)
        Spacer(Modifier.height(10.dp))
        Box(
            Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(C.surface)
                .border(1.dp, C.line, RoundedCornerShape(8.dp)).verticalScroll(rememberScrollState()).padding(10.dp)
        ) { BasicText(a.detail.ifBlank { "—" }, style = T.mono.copy(color = C.ink)) }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            KeyTile("1", if (armed) "שוב לאישור" else "אשר", Modifier.weight(1f), hot = armed) {
                if (armed) { onDecide(a.id, true) } else { armed = true }
            }
            KeyTile("3", "דחה", Modifier.weight(1f)) { onDecide(a.id, false) }
        }
    }
}

/* ================================================================ feed */

@Composable
fun FeedScreen(state: DotState, prefs: Prefs) {
    LaunchedEffect(state.notes.firstOrNull()?.id) {
        state.notes.maxOfOrNull { it.id }?.let { if (it > prefs.lastSeenNote) prefs.lastSeenNote = it }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp)) {
        items(state.notes, key = { it.id }) { n ->
            Column(Modifier.fillMaxWidth().dotClick(RoundedCornerShape(6.dp)) {}.padding(vertical = 9.dp, horizontal = 2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(if (n.priority >= 2) C.dot else C.line2))
                    Spacer(Modifier.width(6.dp))
                    BasicText(hhmm(n.ts), style = T.mono.copy(fontSize = 11.sp))
                }
                BasicText(n.title, style = T.label.copy(color = C.ink, fontSize = 13.sp))
                BasicText(n.body, style = T.small)
            }
            Rule()
        }
        if (state.notes.isEmpty()) item {
            BasicText("עוד לא קרה כלום ששווה לספר.", Modifier.padding(top = 24.dp), style = T.read.copy(color = C.faint))
        }
    }
}

/* ================================================================ pairing: discovery + a 6-digit PIN (easy on T9) */

@Composable
fun PairScreen(api: Api, onPaired: () -> Unit) {
    val ctx: Context = LocalContext.current
    val scope = rememberCoroutineScope()
    var found by remember { mutableStateOf<List<Found>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val pinFocus = remember { FocusRequester() }

    fun search() {
        if (searching) return
        searching = true
        scope.launch {
            found = discover(ctx)
            searching = false
            if (found.size == 1 && host.isBlank()) {
                host = "${found[0].host}:${found[0].port}"
                runCatching { pinFocus.requestFocus() }
            }
        }
    }

    fun connect() {
        if (host.isBlank() || pin.length < 6 || busy) return
        busy = true; error = ""
        scope.launch {
            val h = if (":" in host) host.trim() else "${host.trim()}:4747"
            if (api.pair(h, pin)) onPaired() else { error = "הקוד שגוי, שפג תוקפו, או שהמחשב לא זמין."; pin = "" }
            busy = false
        }
    }

    LaunchedEffect(Unit) { search() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Orb(if (searching || busy) "thinking" else "idle", 40.dp)
        Spacer(Modifier.height(6.dp))
        BasicText("דוט", style = T.display.copy(fontSize = 36.sp))
        BasicText("חבר את הטלפון למחשב שמריץ את דוט.", style = T.small)
        Spacer(Modifier.height(18.dp))

        BasicText("1 · מחשב", style = T.label)
        Spacer(Modifier.height(4.dp))
        found.forEach { f ->
            val addr = "${f.host}:${f.port}"
            Row(Modifier.fillMaxWidth().dotClick { host = addr; runCatching { pinFocus.requestFocus() } }
                .padding(vertical = 8.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(10.dp)) {
                    if (host == addr) drawCircle(C.dot) else drawCircle(C.faint, style = Stroke(1.5.dp.toPx()))
                }
                Spacer(Modifier.width(8.dp))
                BasicText(f.name.ifBlank { f.host }, Modifier.weight(1f), style = T.body)
                BasicText(f.host, style = T.mono)
            }
        }
        if (found.isEmpty()) {
            BasicText(if (searching) "מחפש ברשת הביתית…" else "לא נמצא אוטומטית. הקלד את הכתובת שמופיעה במחשב:",
                style = T.small)
        }
        Field(host, { host = it }, "192.168.1.20:4747", Modifier.fillMaxWidth(), KeyboardType.Uri)
        Box(Modifier.dotClick { search() }.padding(vertical = 8.dp, horizontal = 2.dp)) {
            BasicText(if (searching) "מחפש…" else "חפש שוב", style = T.small.copy(color = C.dot))
        }

        Spacer(Modifier.height(14.dp))
        BasicText("2 · קוד מהמחשב  (חיבור טלפון)", style = T.label)
        Spacer(Modifier.height(8.dp))
        PinField(pin, Modifier.focusRequester(pinFocus)) {
            pin = it.filter(Char::isDigit).take(6)
            if (pin.length == 6) connect()
        }
        if (error.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            BasicText(error, style = T.small.copy(color = C.warn))
        }
    }
}

@Composable
fun Field(
    value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier,
    type: KeyboardType = KeyboardType.Text, onDone: (() -> Unit)? = null,
) {
    BasicTextField(
        value = value, onValueChange = onChange, singleLine = true,
        modifier = modifier,
        textStyle = T.read,
        cursorBrush = SolidColor(C.dot),
        keyboardOptions = KeyboardOptions(keyboardType = type, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
        decorationBox = { inner ->
            Column {
                Box(Modifier.padding(vertical = 6.dp)) {
                    if (value.isEmpty()) BasicText(hint, style = T.read.copy(color = C.faint))
                    inner()
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(C.line2))
            }
        }
    )
}

@Composable
fun PinField(pin: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    BasicTextField(
        value = pin, onValueChange = onChange, singleLine = true, modifier = modifier,
        textStyle = T.mono.copy(color = C.bg.copy(alpha = 0f)),
        cursorBrush = SolidColor(C.bg.copy(alpha = 0f)),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
        decorationBox = { inner ->
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Box {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (i in 0 until 6) {
                            val ch = pin.getOrNull(i)?.toString() ?: ""
                            val current = i == pin.length
                            Box(
                                Modifier.size(width = 38.dp, height = 46.dp).clip(RoundedCornerShape(8.dp))
                                    .background(C.surface)
                                    .border(if (current) 1.5.dp else 1.dp, if (current) C.dot else C.line, RoundedCornerShape(8.dp)),
                                contentAlignment = Alignment.Center
                            ) { BasicText(ch, style = T.mono.copy(fontSize = 22.sp, color = C.ink)) }
                        }
                    }
                    Box(Modifier.size(1.dp)) { inner() }
                }
            }
        }
    )
}
