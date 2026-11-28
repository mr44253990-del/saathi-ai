package com.saathi.ai.bubble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.saathi.ai.MainActivity
import com.saathi.ai.R

/**
 * Owns the floating Jimi orb. The visual lives in [JimiBubble]; this service keeps
 * it alive while the user is in other apps and exposes it through a normal
 * foreground notification with two actions (open / dismiss).
 */
class BubbleService : Service() {

    private var bubble: JimiBubble? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundSafely()
        // v5 Wave 4: a minimized wake asked for the dot state before the
        // service existed — onCreate has no Intent, so the flag rides along
        // in the companion (set by show(context, minimized=true)).
        val startMinimized = pendingMinimized.also { pendingMinimized = false }
        bubble = JimiBubble(this).also { it.show(minimized = startMinimized) }
        publishShowing()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Minimized wake while the bubble is already showing: shrink it.
        if (intent?.action == null && intent?.getBooleanExtra(EXTRA_MINIMIZED, false) == true) {
            bubble?.minimizeToDot()
            // v6 Wave 4 (N2): চলতি সার্ভিসে মিনিমাইজড ওয়েক এলে ফ্ল্যাগ
            // এখানেই শেষ — নইলে পরের রিস্টার্টে বাসি true পড়ত।
            pendingMinimized = false
        }
        when (intent?.action) {
            ACTION_HIDE -> {
                bubble?.hide()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CAPTION -> {
                intent.getStringExtra(EXTRA_TEXT)?.let { bubble?.setCaption(it) }
            }
            ACTION_TASK -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                val progress = intent.getIntExtra(EXTRA_PROGRESS, -1)
                ensureBubble()
                bubble?.setTask(text, progress)
            }
            // Background work started: the bubble comes back on its own.
            ACTION_AUTO_SHOW -> {
                autoHidden = false
                ensureBubble()
                intent.getStringExtra(EXTRA_TEXT)?.let { bubble?.setCaption(it) }
            }
            // The app is in front of the user: get out of the way.
            ACTION_AUTO_HIDE -> {
                autoHidden = true
                bubble?.hide()
            }
        }
        if (!autoHidden) ensureBubble()
        publishShowing()
        return START_STICKY
    }

    /** Mirrors the view state into the companion flag. */
    private fun publishShowing() {
        showing = !autoHidden && bubble?.isShowing == true
    }

    /** Shows the bubble unless the user (or the open app) has asked it to stay away. */
    private fun ensureBubble() {
        if (bubble?.isShowing != true) {
            bubble = JimiBubble(this).also { it.show() }
        }
    }

    override fun onDestroy() {
        bubble?.hide()
        bubble = null
        showing = false
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Jimi ফ্লোটিং বাবল",
                    NotificationManager.IMPORTANCE_MIN
                ).apply { setShowBadge(false) }
            )
        }
    }

    private fun startForegroundSafely() {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val dismiss = PendingIntent.getService(
            this, 1,
            Intent(this, BubbleService::class.java).setAction(ACTION_HIDE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Jimi হাতের কাছে")
            .setContentText("ট্যাপ করো অ্যাপে ফিরতে")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(open)
            .addAction(R.drawable.ic_notification, "বন্ধ", dismiss)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        private const val CHANNEL_ID = "jimi_bubble"
        private const val NOTIF_ID = 4343
        const val ACTION_HIDE = "com.jimi.bubble.HIDE"
        const val ACTION_CAPTION = "com.jimi.bubble.CAPTION"
        const val ACTION_TASK = "com.jimi.bubble.TASK"
        const val ACTION_AUTO_SHOW = "com.jimi.bubble.AUTO_SHOW"
        const val ACTION_AUTO_HIDE = "com.jimi.bubble.AUTO_HIDE"
        const val EXTRA_TEXT = "text"
        const val EXTRA_PROGRESS = "progress"
        /** Minimized-wake flag: open the bubble as a small dot, not the full panel. */
        const val EXTRA_MINIMIZED = "minimized"

        /**
         * v5 Wave 4: set by [show] before the service starts, read once in
         * [onCreate] (which receives no Intent). Volatile: the caller may be
         * any thread; the service reads it on the main thread.
         */
        @Volatile
        var pendingMinimized = false

        /**
         * True while the app itself is in the foreground: the bubble steps aside so it
         * does not cover Jimi's own UI, and comes back the moment background work starts.
         */
        @Volatile
        var autoHidden = false
            private set

        /**
         * Real visibility of the bubble view (not just the service being alive),
         * published so the dashboard, KillSwitch and the model never guess.
         */
        @Volatile
        var showing = false
            private set

        /**
         * Starts the bubble service. Returns true when the service was started
         * (or was already running); false when the start was rejected — e.g. the
         * overlay permission is missing — so the caller can tell the user instead
         * of silently dropping to the background.
         *
         * v5 Wave 4: [minimized] opens the bubble as a small dot (assistant /
         * tile wake) instead of the full panel.
         */
        fun show(context: Context, minimized: Boolean = false): Boolean {
            // v6 Wave 4 (N2): আগে শুধু true হলে ফ্ল্যাগ বসত, false হলে
            // বসত না — সার্ভিস চলতে থাকা অবস্থায় show(minimized=true)
            // এলে onStartCommand ডট করত ঠিকই, কিন্তু ফ্ল্যাগ থেকে যেত;
            // পরের বার সার্ভিস নতুন করে উঠলে (onDestroy-এর পর) কেউ না
            // চাইলেও ডট হয়ে খুলত। এখন মানটা যেমন আসে তেমনই বসে।
            pendingMinimized = minimized
            val intent = Intent(context, BubbleService::class.java)
                .putExtra(EXTRA_MINIMIZED, minimized)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (t: Throwable) {
                // overlay permission missing / background-start rejected
                false
            }
        }

        fun hide(context: Context) {
            runCatching {
                context.startService(Intent(context, BubbleService::class.java).setAction(ACTION_HIDE))
            }
        }

        fun caption(context: Context, text: String) {
            runCatching {
                context.startService(
                    Intent(context, BubbleService::class.java)
                        .setAction(ACTION_CAPTION)
                        .putExtra(EXTRA_TEXT, text)
                )
            }
        }

        /** Background task progress line + ring. */
        fun task(context: Context, text: String, progress: Int) {
            runCatching {
                context.startService(
                    Intent(context, BubbleService::class.java)
                        .setAction(ACTION_TASK)
                        .putExtra(EXTRA_TEXT, text)
                        .putExtra(EXTRA_PROGRESS, progress)
                )
            }
        }

        /**
         * Called when background work starts. Uses startForegroundService because the
         * caller is usually a service itself and the app may be in the background,
         * where a plain startService is rejected on Android 8+.
         */
        fun autoShow(context: Context, text: String? = null) {
            val intent = Intent(context, BubbleService::class.java).setAction(ACTION_AUTO_SHOW)
            if (text != null) intent.putExtra(EXTRA_TEXT, text)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
            }
        }

        /** Called from MainActivity.onResume — hide while the user is looking at the app. */
        fun autoHide(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, BubbleService::class.java).setAction(ACTION_AUTO_HIDE)
                )
            }
        }
    }
}
