package app.dot

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.view.KeyEvent as AKey
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/* ================================================================ the call engine
 *
 * Half duplex, like a walkie-talkie that knows when you've finished talking:
 *   listening -> (you speak) hearing -> (800ms of silence) thinking -> speaking -> listening ...
 * VAD: a simple energy detector with an adaptive noise floor. No external libraries, light on the CPU.
 * Speech recognition and synthesis happen on the computer (Whisper + neural voices), so the phone doesn't need Google.
 * If the computer has no speech synthesis, the phone speaks with Android's system voice.
 */

private const val RATE = 16_000
private const val FRAME = 320 // 20ms

class CallEngine(private val ctx: Context, private val api: Api) {
    var phase by mutableStateOf("connecting")   // connecting|listening|hearing|thinking|speaking|error
    var level by mutableFloatStateOf(0f)
    var heard by mutableStateOf("")
    var saying by mutableStateOf("")
    var activity by mutableStateOf("")
    var error by mutableStateOf("")
    var speaker by mutableStateOf(false)
    var muted by mutableStateOf(false)
    var turns by mutableIntStateOf(0)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val queue = Channel<Pair<String, File?>>(Channel.UNLIMITED)
    private val pending = AtomicInteger(0)
    private val streamer = Streamer()
    private var player: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val ttsWaiters = HashMap<String, () -> Unit>()
    @Volatile private var turnId = 0
    @Volatile private var running = false
    private var loopJob: Job? = null

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    fun start() {
        if (running) return
        running = true
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        applySpeaker()
        tts = TextToSpeech(ctx) { status ->
            val t = tts
            if (status == TextToSpeech.SUCCESS && t != null) {
                t.setLanguage(Locale.forLanguageTag("he-IL"))
                t.setAudioAttributes(attrs)
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) = finishTts(utteranceId)
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) = finishTts(utteranceId)
                })
                ttsReady = true
            }
        }
        scope.launch { playLoop() }
        loopJob = scope.launch(Dispatchers.IO) { callLoop() }
    }

    fun stop() {
        running = false
        streamer.cancel()
        interruptPlayback()
        scope.cancel()
        runCatching { tts?.shutdown() }
        speaker = false
        applySpeaker()
        audio.mode = AudioManager.MODE_NORMAL
    }

    fun toggleSpeaker() { speaker = !speaker; applySpeaker() }
    fun toggleMute() { muted = !muted }

    /** Interrupt Dot mid-sentence (any key) and go back to listening. */
    fun interrupt() {
        if (phase == "speaking" || phase == "thinking") {
            turnId++
            streamer.cancel()
            interruptPlayback()
        }
    }

    @Suppress("DEPRECATION")
    private fun applySpeaker() { audio.isSpeakerphoneOn = speaker }

    // ---------------------------------------------------------------- main loop
    private suspend fun callLoop() {
        phase = "listening"
        while (running && scope.isActive) {
            val pcm = recordUtterance() ?: continue
            val myTurn = ++turnId
            phase = "thinking"; activity = ""; saying = ""
            try {
                api.voiceTurn(wav(pcm), streamer) { e -> if (myTurn == turnId) onEvent(e) }
                turns++
            } catch (e: AuthError) {
                error = "Pairing expired. Pair again."; phase = "error"; return
            } catch (e: Exception) {
                if (myTurn == turnId && running) { error = "The computer isn't answering."; phase = "error"; delay(2500) }
            }
            // wait for the playback to finish before listening again (half duplex: no echo)
            while (running && pending.get() > 0) delay(60)
            if (running) { phase = "listening"; error = "" }
        }
    }

    private fun onEvent(e: JSONObject) {
        when (e.optString("t")) {
            "heard" -> heard = e.optString("text")
            "tool" -> activity = e.optString("text")
            "error" -> { error = e.optString("text"); phase = "error" }
            "say" -> {
                val text = e.optString("text")
                val b64 = e.optString("audio", "")
                val file = if (b64.isNotEmpty()) {
                    runCatching {
                        File.createTempFile("dot", ".mp3", ctx.cacheDir).apply { writeBytes(Base64.decode(b64, Base64.DEFAULT)) }
                    }.getOrNull()
                } else null
                pending.incrementAndGet()
                queue.trySend(text to file)
            }
        }
    }

    // ---------------------------------------------------------------- playback, sentence by sentence
    private suspend fun playLoop() {
        for ((text, file) in queue) {
            if (!running) { file?.delete(); pending.decrementAndGet(); continue }
            phase = "speaking"; saying = text
            try {
                if (file != null) playFile(file) else speakTts(text)
            } finally {
                file?.delete()
                pending.decrementAndGet()
            }
        }
    }

    private suspend fun playFile(f: File) = suspendCancellableCoroutine<Unit> { cont ->
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(attrs)
            mp.setDataSource(f.absolutePath)
            mp.setOnCompletionListener { it.release(); player = null; if (cont.isActive) cont.resume(Unit) }
            mp.setOnErrorListener { p, _, _ -> p.release(); player = null; if (cont.isActive) cont.resume(Unit); true }
            mp.prepare()
            mp.start()
        } catch (e: Exception) {
            mp.release(); player = null
            if (cont.isActive) cont.resume(Unit)
        }
        cont.invokeOnCancellation { runCatching { mp.release() } }
    }

    private suspend fun speakTts(text: String) {
        val t = tts
        if (!ttsReady || t == null) { delay(400); return }
        val id = "u${System.nanoTime()}"
        suspendCancellableCoroutine<Unit> { cont ->
            synchronized(ttsWaiters) { ttsWaiters[id] = { if (cont.isActive) cont.resume(Unit) } }
            t.speak(text, TextToSpeech.QUEUE_ADD, null, id)
        }
    }

    private fun finishTts(id: String?) {
        val f = synchronized(ttsWaiters) { ttsWaiters.remove(id ?: "") }
        f?.invoke()
    }

    private fun interruptPlayback() {
        player?.let { p -> runCatching { p.stop(); p.release() } }
        player = null
        runCatching { tts?.stop() }
        val waiters = synchronized(ttsWaiters) { ttsWaiters.values.toList().also { ttsWaiters.clear() } }
        waiters.forEach { it() }
        while (true) {
            val r = queue.tryReceive().getOrNull() ?: break
            r.second?.delete()
            pending.decrementAndGet()
        }
    }

    // ---------------------------------------------------------------- recording + VAD
    @SuppressLint("MissingPermission")
    private fun recordUtterance(): ByteArray? {
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(minBuf, RATE))
        } catch (e: Exception) {
            error = "No access to the microphone."; phase = "error"; running = false; return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release(); error = "The microphone isn't available."; phase = "error"; running = false; return null
        }
        val frame = ShortArray(FRAME)
        val out = ByteArrayOutputStream()
        val preroll = ArrayDeque<ShortArray>()
        var floor = 0.0
        var calib = 0
        var voiced = 0
        var silence = 0
        var speaking = false
        var speechFrames = 0
        rec.startRecording()
        try {
            while (running) {
                val n = rec.read(frame, 0, FRAME)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) sum += frame[i] * frame[i].toDouble()
                val rms = sqrt(sum / n)
                level = (rms / 2500.0).coerceIn(0.0, 1.0).toFloat()
                if (muted) { level = 0f; continue }
                if (calib < 15) { floor += rms / 15; calib++; continue }
                val threshold = max(floor * 2.8, 320.0)
                if (!speaking) {
                    preroll.addLast(frame.copyOf(n))
                    if (preroll.size > 15) preroll.removeFirst()
                    if (rms > threshold) voiced++ else { voiced = 0; floor = floor * 0.97 + rms * 0.03 }
                    if (voiced >= 3) {
                        speaking = true; phase = "hearing"
                        preroll.forEach { out.write(pcmBytes(it)) }
                        preroll.clear()
                    }
                } else {
                    out.write(pcmBytes(frame.copyOf(n)))
                    speechFrames++
                    if (rms < threshold * 0.7) silence++ else silence = 0
                    if (silence >= 40 || speechFrames >= 50 * 25) break   // 800ms of silence, or 25 seconds max
                }
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
            level = 0f
        }
        if (!running || speechFrames < 15) { if (running) phase = "listening"; return null }
        return out.toByteArray()
    }

    private fun pcmBytes(s: ShortArray): ByteArray {
        val b = ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        s.forEach { b.putShort(it) }
        return b.array()
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
        h.putInt(RATE); h.putInt(RATE * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(pcm.size)
        return h.array() + pcm
    }
}

/* ================================================================ the call screen */

private val phaseWord = mapOf(
    "connecting" to "מתחבר…", "listening" to "מקשיב", "hearing" to "שומע אותך…",
    "thinking" to "חושב…", "speaking" to "מדבר", "error" to "תקלה"
)

@Composable
fun CallScreen(api: Api, micGranted: Boolean, requestMic: () -> Unit, onEnd: () -> Unit) {
    val ctx = LocalContext.current
    val engine = remember { CallEngine(ctx.applicationContext, api) }
    val view = LocalView.current
    var seconds by remember { mutableIntStateOf(0) }

    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false; engine.stop() }
    }
    LaunchedEffect(micGranted) { if (micGranted) engine.start() else requestMic() }
    LaunchedEffect(Unit) { while (true) { delay(1000); seconds++ } }
    BackHandler { onEnd() }
    OnKeys { k ->
        when (k) {
            AKey.KEYCODE_STAR -> engine.toggleSpeaker()
            AKey.KEYCODE_POUND -> engine.toggleMute()
            AKey.KEYCODE_ENDCALL -> onEnd()
            else -> engine.interrupt()
        }
        true
    }

    val mood = if (engine.muted) "muted" else engine.phase
    Column(Modifier.fillMaxSize().background(C.bg).padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText("שיחה עם דוט", style = T.label)
            Spacer(Modifier.weight(1f))
            BasicText("%d:%02d".format(seconds / 60, seconds % 60), style = T.mono)
        }
        Spacer(Modifier.weight(1f))
        Box(Modifier.size(150.dp).dotClick(androidx.compose.foundation.shape.CircleShape) { engine.interrupt() },
            contentAlignment = Alignment.Center) {
            CallOrb(mood, engine.level)
        }
        Spacer(Modifier.height(14.dp))
        BasicText(if (engine.muted) "מושתק" else phaseWord[engine.phase] ?: "", style = T.display.copy(fontSize = 26.sp))
        val sub = when {
            engine.error.isNotEmpty() -> engine.error
            engine.activity.isNotEmpty() && engine.phase == "thinking" -> engine.activity
            !micGranted -> "צריך הרשאת מיקרופון"
            else -> ""
        }
        BasicText(sub, style = T.small.copy(textAlign = TextAlign.Center, color = if (engine.error.isNotEmpty()) C.warn else C.muted),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(12.dp))
        if (engine.heard.isNotEmpty()) {
            BasicText("„${engine.heard}“", style = T.small.copy(textAlign = TextAlign.Center), maxLines = 2,
                overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
        }
        BasicText(engine.saying, style = T.read.copy(textAlign = TextAlign.Center), maxLines = 4,
            overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            KeyTile("*", if (engine.speaker) "רמקול" else "אפרכסת", Modifier.weight(1f), hot = engine.speaker) { engine.toggleSpeaker() }
            KeyTile("#", if (engine.muted) "בטל השתקה" else "השתק", Modifier.weight(1f), hot = engine.muted) { engine.toggleMute() }
            KeyTile("↩", "סיום", Modifier.weight(1f)) { onEnd() }
        }
    }
}

/** The dot in a call: a ring that grows with your voice, orbiting while it thinks, pulsing while it speaks. */
@Composable
fun CallOrb(phase: String, level: Float) {
    val lv by animateFloatAsState(level, tween(90), label = "lv")
    val inf = rememberInfiniteTransition(label = "call")
    val t by inf.animateFloat(0f, 1f, infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart), label = "t")
    Canvas(Modifier.size(140.dp)) {
        val c = center
        val r = size.minDimension / 2
        val w = 1.5.dp.toPx()
        when (phase) {
            "listening" -> {
                drawCircle(C.line2, r * 0.62f, c, style = Stroke(w))
                drawCircle(C.dot, r * (0.13f + 0.02f * sin(t * 6.283f)), c)
            }
            "hearing" -> {
                drawCircle(C.dotSoft, r * (0.4f + 0.55f * lv), c)
                drawCircle(C.dot, r * (0.62f + 0.3f * lv), c, style = Stroke(w))
                drawCircle(C.dot, r * (0.16f + 0.1f * lv), c)
            }
            "thinking" -> {
                drawCircle(C.dot.copy(alpha = 0.2f), r * 0.62f, c, style = Stroke(w))
                val a = t * 6.283f
                drawCircle(C.dot, r * 0.09f, Offset(c.x + r * 0.62f * cos(a), c.y + r * 0.62f * sin(a)))
                drawCircle(C.faint, r * 0.1f, c)
            }
            "speaking" -> {
                val p = 0.5f + 0.5f * sin(t * 6.283f * 2)
                drawCircle(C.dotSoft, r * (0.55f + 0.2f * p), c)
                drawCircle(C.dot, r * (0.3f + 0.05f * p), c)
            }
            "muted" -> {
                drawCircle(C.faint, r * 0.3f, c, style = Stroke(w))
                drawLine(C.faint, Offset(c.x - r * 0.25f, c.y + r * 0.25f), Offset(c.x + r * 0.25f, c.y - r * 0.25f), w)
            }
            "error" -> drawCircle(C.warn, r * 0.16f, c, style = Stroke(w * 1.5f))
            else -> drawCircle(C.faint, r * 0.14f, c, style = Stroke(w))
        }
    }
}
