package app.dot

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL

/* ---------------------------------------------------------------- models */

data class Approval(val id: Int, val taskId: Int, val action: String, val detail: String, val ts: Double)
data class TaskItem(
    val id: Int, val goal: String, val status: String, val steps: Int, val maxSteps: Int, val result: String?
)
data class Note(val id: Long, val ts: Double, val title: String, val body: String, val priority: Int)
data class Msg(val role: String, val text: String, val ts: Double, val error: Boolean = false)
data class Found(val host: String, val port: Int, val name: String)

data class DotState(
    val mood: String = "offline",
    val pressure: Double = 0.0,
    val week: Double = 0.0,
    val blockedUntil: Double = 0.0,
    val approvals: List<Approval> = emptyList(),
    val tasks: List<TaskItem> = emptyList(),
    val notes: List<Note> = emptyList(),
) {
    val activeTasks get() = tasks.count { it.status in setOf("pending", "running", "waiting_approval") }

    companion object {
        fun parse(j: JSONObject): DotState {
            val u = j.optJSONObject("usage") ?: JSONObject()
            return DotState(
                mood = j.optString("mood", "idle"),
                pressure = u.optDouble("pressure", 0.0),
                week = u.optDouble("week", 0.0),
                blockedUntil = u.optDouble("blocked_until", 0.0),
                approvals = j.optJSONArray("approvals").objects().map {
                    Approval(it.optInt("id"), it.optInt("task_id"), it.optString("action"),
                        it.optString("detail"), it.optDouble("ts"))
                },
                tasks = j.optJSONArray("tasks").objects().map {
                    TaskItem(it.optInt("id"), it.optString("goal"), it.optString("status"),
                        it.optInt("steps"), it.optInt("max_steps", 8),
                        if (it.isNull("result")) null else it.optString("result"))
                },
                notes = j.optJSONArray("notes").objects().map {
                    Note(it.optLong("id"), it.optDouble("ts"), it.optString("title"),
                        it.optString("body"), it.optInt("priority", 1))
                },
            )
        }
    }
}

fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

/* ---------------------------------------------------------------- storage */

class Prefs(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("dot", Context.MODE_PRIVATE)

    var host: String
        get() = p.getString("host", "") ?: ""
        set(v) { p.edit().putString("host", v).apply() }
    var token: String
        get() = p.getString("token", "") ?: ""
        set(v) { p.edit().putString("token", v).apply() }
    var name: String
        get() = p.getString("name", "") ?: ""
        set(v) { p.edit().putString("name", v).apply() }
    var lastNotified: Long
        get() = p.getLong("last_notified", 0L)
        set(v) { p.edit().putLong("last_notified", v).apply() }
    var lastSeenNote: Long
        get() = p.getLong("last_seen_note", 0L)
        set(v) { p.edit().putLong("last_seen_note", v).apply() }

    val paired get() = host.isNotEmpty() && token.isNotEmpty()

    fun forget() { p.edit().remove("token").apply() }
}

/* ---------------------------------------------------------------- network */

class AuthError : IOException("unauthorized")

/** Lets you cut off a call turn mid-way (interrupting Dot) by closing the connection. */
class Streamer {
    @Volatile
    var conn: HttpURLConnection? = null

    fun cancel() {
        runCatching { conn?.disconnect() }
    }
}

class Api(private val prefs: Prefs) {

    private fun call(path: String, body: JSONObject? = null, readTimeoutMs: Int = 15_000,
                     host: String = prefs.host): String {
        val c = URL("http://$host/api/$path").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 4_000
            c.readTimeout = readTimeoutMs
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (prefs.token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer ${prefs.token}")
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code == 401) throw AuthError()
            if (code !in 200..299) throw IOException("HTTP $code")
            return text
        } finally {
            c.disconnect()
        }
    }

    suspend fun state(since: Long = 0): DotState = withContext(Dispatchers.IO) {
        DotState.parse(JSONObject(call("state?since=$since")))
    }

    suspend fun history(): List<Msg> = withContext(Dispatchers.IO) {
        JSONArray(call("history")).objects().map {
            Msg(if (it.optString("role") == "user") "user" else "dot", it.optString("text"), it.optDouble("ts"))
        }
    }

    /** A conversation can take time (Claude is working), so the read timeout is long. */
    suspend fun chat(text: String): String = withContext(Dispatchers.IO) {
        JSONObject(call("chat", JSONObject().put("text", text), readTimeoutMs = 240_000)).optString("reply")
    }

    suspend fun approve(id: Int, yes: Boolean) = withContext(Dispatchers.IO) {
        call("approve", JSONObject().put("id", id).put("approve", yes))
        Unit
    }

    suspend fun task(goal: String) = withContext(Dispatchers.IO) {
        call("task", JSONObject().put("goal", goal))
        Unit
    }

    /** Streaming: every line is a JSON event (delta / tool / say / heard / done). */
    private fun stream(path: String, body: ByteArray, contentType: String, streamer: Streamer?,
                       onEvent: (JSONObject) -> Unit) {
        val c = URL("http://${prefs.host}/api/$path").openConnection() as HttpURLConnection
        streamer?.conn = c
        try {
            c.connectTimeout = 4_000
            c.readTimeout = 300_000
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", contentType)
            c.setRequestProperty("Authorization", "Bearer ${prefs.token}")
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            if (code == 401) throw AuthError()
            if (code !in 200..299) throw IOException("HTTP $code")
            c.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    if (line.isBlank()) continue
                    val j = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    onEvent(j)
                }
            }
        } finally {
            c.disconnect()
            streamer?.conn = null
        }
    }

    suspend fun chatStream(text: String, onEvent: (JSONObject) -> Unit) = withContext(Dispatchers.IO) {
        stream("chat?stream=1", JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8),
            "application/json; charset=utf-8", null, onEvent)
    }

    /** One turn of a call: WAV in, sentences (with audio) out. Blocking; call it on an IO thread. */
    fun voiceTurn(wav: ByteArray, streamer: Streamer, onEvent: (JSONObject) -> Unit) =
        stream("voice", wav, "audio/wav", streamer, onEvent)

    /** Pairing: a 6-digit PIN -> a permanent token. */
    suspend fun pair(host: String, pin: String): Boolean = withContext(Dispatchers.IO) {
        val saved = prefs.token
        prefs.token = ""
        try {
            val j = JSONObject(call("pair", JSONObject().put("pin", pin), host = host))
            prefs.host = host
            prefs.token = j.optString("token")
            prefs.name = j.optString("name")
            prefs.token.isNotEmpty()
        } catch (e: IOException) {
            prefs.token = saved
            false
        }
    }
}

/** Finds the computer running Dot on the home network: a UDP broadcast "DOT?" and the reply holds the port. */
suspend fun discover(ctx: Context): List<Found> = withContext(Dispatchers.IO) {
    val found = mutableListOf<Found>()
    val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    val lock = wifi?.createMulticastLock("dot-discovery")?.apply { setReferenceCounted(false); acquire() }
    try {
        DatagramSocket().use { s ->
            s.broadcast = true
            s.soTimeout = 500
            val msg = "DOT?".toByteArray()
            val targets = mutableListOf(InetAddress.getByName("255.255.255.255"))
            wifiBroadcast(wifi)?.let { targets.add(it) }
            repeat(3) {
                for (t in targets) runCatching { s.send(DatagramPacket(msg, msg.size, t, 47474)) }
                val end = System.currentTimeMillis() + 700
                while (System.currentTimeMillis() < end) {
                    val buf = ByteArray(512)
                    val pk = DatagramPacket(buf, buf.size)
                    try {
                        s.receive(pk)
                    } catch (e: SocketTimeoutException) {
                        break
                    }
                    val j = runCatching { JSONObject(String(pk.data, 0, pk.length, Charsets.UTF_8)) }.getOrNull()
                        ?: continue
                    val ip = pk.address?.hostAddress ?: continue
                    if (found.none { it.host == ip }) found.add(Found(ip, j.optInt("port", 4747), j.optString("name")))
                }
            }
        }
    } catch (e: Exception) {
    } finally {
        lock?.release()
    }
    found
}

@Suppress("DEPRECATION")
private fun wifiBroadcast(wifi: WifiManager?): InetAddress? {
    val d = wifi?.dhcpInfo ?: return null
    if (d.ipAddress == 0) return null
    val b = (d.ipAddress and d.netmask) or d.netmask.inv()
    val bytes = ByteArray(4) { k -> (b shr (k * 8) and 0xFF).toByte() }
    return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
}
