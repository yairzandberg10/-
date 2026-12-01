package app.dot

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {

    private val voiceText = mutableStateOf<String?>(null)

    private val voiceLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val t = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!t.isNullOrBlank()) voiceText.value = t
    }

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notifier.channels(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        FeedWorker.schedule(this)

        val prefs = Prefs(this)
        val api = Api(prefs)
        val canVoice = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(packageManager) != null
        setContent { DotApp(prefs, api, if (canVoice) ::startVoice else null, voiceText) }
    }

    private fun startVoice() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "he-IL")
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "דבר עם דוט")
        runCatching { voiceLauncher.launch(i) }
    }

    override fun onResume() {
        super.onResume()
        Foreground.active.value = true
    }

    override fun onPause() {
        Foreground.active.value = false
        super.onPause()
    }

    /** The F22 Pro's physical keypad: digits and the call key reach the active screen. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.repeatCount == 0 && Keys.handler?.invoke(keyCode) == true) return true
        return super.onKeyDown(keyCode, event)
    }
}

/* ---------------------------------------------------------------- background notifications without Google Play */

object Notifier {
    fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel("dot", "דוט", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel("dot_urgent", "דוט · דחוף", NotificationManager.IMPORTANCE_HIGH))
    }

    @SuppressLint("MissingPermission")
    fun post(ctx: Context, n: Note) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(ctx, if (n.priority >= 2) "dot_urgent" else "dot")
            .setSmallIcon(R.drawable.ic_stat_dot)
            .setColor(0xFFFF5A36.toInt())
            .setContentTitle(n.title)
            .setContentText(n.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(n.body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(ctx).notify(n.id.toInt(), b)
    }
}

/** Every 15 minutes (the Android minimum): a small JSON request to the computer, with no model involved. */
class FeedWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        if (!prefs.paired) return Result.success()
        return try {
            val s = Api(prefs).state(prefs.lastNotified)
            val fresh = s.notes.filter { it.id > prefs.lastNotified }.sortedBy { it.id }
            if (prefs.lastNotified == 0L) {
                // first run: don't flood the phone with old history
                prefs.lastNotified = fresh.maxOfOrNull { it.id } ?: 0L
                return Result.success()
            }
            fresh.forEach { Notifier.post(applicationContext, it) }
            fresh.maxOfOrNull { it.id }?.let { prefs.lastNotified = it }
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }

    companion object {
        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<FeedWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("dot-feed", ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
