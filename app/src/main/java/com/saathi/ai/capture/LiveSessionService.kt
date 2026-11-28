package com.saathi.ai.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.saathi.ai.MainActivity
import com.saathi.ai.R
import com.saathi.ai.audio.MicStream
import com.saathi.ai.audio.PcmPlayer
import com.saathi.ai.data.SecurePrefs
import com.saathi.ai.live.LiveClient
import com.saathi.ai.live.Phase
import com.saathi.ai.live.SessionHub
import com.saathi.ai.live.ToolExecutor
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Owns the whole realtime pipeline:
 *   mic (16 kHz PCM)  ──►  Gemini Live WebSocket  ──►  speaker (24 kHz PCM)
 *   camera / screen (JPEG ≤1 fps) ──► same WebSocket
 *
 * It is a foreground service so the conversation keeps running while the user
 * opens other apps or shares the screen.
 */
class LiveSessionService : Service(), LiveClient.Listener {

    private lateinit var prefs: SecurePrefs
    private var client: LiveClient? = null
    private var mic: MicStream? = null
    private var player: PcmPlayer? = null
    private var screenSource: ScreenFrameSource? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var toolExecutor: ToolExecutor
    private val toolPool = Executors.newSingleThreadExecutor()

    private var resumeHandle: String? = null

    /**
     * Idle parking: a silent session is closed on purpose and a cheap microphone
     * energy gate ([com.saathi.ai.live.VoiceGate]) waits for speech. The moment
     * someone talks, the session reconnects by itself — that is the
     * "অনেকক্ষণ চুপ থাকলে ডিসকানেক্ট, বললেই আবার অটো কানেক্ট" setting.
     */
    private var parked = false
    private var lastVoiceAt = System.currentTimeMillis()
    private var gate: com.saathi.ai.live.VoiceGate? = null
    private val idleCheck = object : Runnable {
        override fun run() {
            maybePark()
            handler.postDelayed(this, 5000)
        }
    }
    private var reconnectAttempts = 0
    private val handler = Handler(Looper.getMainLooper())
    private var reconnectRunnable: Runnable? = null

    /**
     * v5 রিকানেক্ট মেশিন (অসীম লুপের ফিক্স)।
     *
     * v4-এর সমস্যা: [scheduleReconnect]-এ কোনো সীমা ছিল না — onClosed/
     * onGoAway এলেই আবার connect, delay শুধু 900ms + চেষ্টা×700ms রৈখিক।
     * setup প্রত্যাখ্যাত হলে (ভুল VAD enum — LiveClient দেখো) বা resume
     * handle মেয়াদোত্তীর্ণ হলে একই setup/handle দিয়ে চিরকাল চেষ্টা চলত।
     * এখন: exponential backoff 1s→2s→4s→8s→16s (সর্বোচ্চ 30s), সর্বোচ্চ
     * 5 বার, তারপর থামা + বাংলায় কারণ। [reconnectPending] একই ড্রপে
     * error+close দুটো callback থেকে দুবার গোনা আটকায়।
     * [sessionEstablished] বলে এই চেষ্টায় setupComplete পৌঁছেছিল কি না —
     * না পৌঁছালে resume handle বাসি ধরে ফেলে দেওয়া হয়, পৌঁছালে রাখা হয়।
     */
    private var reconnectPending = false
    private var sessionEstablished = false
    private var connectUsedResume = false
    /** v6 Wave 4 (N3): এই সেশনে কথা হয়েছে কি না — fresh সেশনে প্রসঙ্গ ফিরিয়ে দিতে। */
    private var hadPriorTurns = false
    private var lastFailureReason: String? = null

    /**
     * v6 Wave 1 — compression-পরবর্তী re-inject হুকের কাউন্টার।
     * সার্ভার compression-এর কোনো ইভেন্ট পাঠায় না, তাই turn গুনে
     * প্রতি [TURNS_BEFORE_REINJECT] turn পরপর ভাষা/কণ্ঠের লকটা আবার
     * পাঠানো হয় (LiveClient.sendLanguageReminder)। Heuristic — নিখুঁত
     * ইভেন্ট-ভিত্তিক হুক নয়, আর reminder-টা মডেলের উত্তরে ঢুকে যেতে
     * পারে না (উত্তর না দিতে বলা থাকে)।
     */
    private var turnsSinceInject = 0

    /** মাইক লেভেল throttle (v5 টাস্ক ১১): Hub-এ 100ms-এর বেশি ঘন ঘন নয়। */
    private var lastLevelHubAt = 0L

    @Volatile
    private var ending = false

    @Volatile
    private var wantMic = true

    @Volatile
    private var projectionTypeAdded = false

    @Volatile
    private var cameraTypeAdded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = SecurePrefs(this)
        SessionHub.isServiceRunning = true
        createNotificationChannel()
        startForegroundSafely()

        toolExecutor = ToolExecutor(this)

        SessionHub.cameraFrameSink = { jpeg ->
            ensureCameraType()
            client?.sendVideoFrame(jpeg)
        }
        SessionHub.update { it.copy(model = prefs.model) }

        player = PcmPlayer().also { it.start() }
        mic = MicStream(
            onChunk = { chunk -> client?.sendAudio(chunk) },
            onLevel = { level ->
                // v5 টাস্ক ১১ — দ্বিতীয় স্তরের throttle: MicStream নিজেই
                // 120ms-এ throttle করে; এখানে Hub update-ও 100ms-এর বেশি
                // ঘন ঘন হবে না, যাতে প্রতি অডিও chunk-এ recompose না হয়।
                val now = System.currentTimeMillis()
                if (now - lastLevelHubAt < LEVEL_HUB_THROTTLE_MS && level > 0f) return@MicStream
                lastLevelHubAt = now
                SessionHub.update { st ->
                    if (st.phase == Phase.LISTENING) st.copy(level = level)
                    else st.copy(level = level * 0.6f)
                }
            }
        )

        connectFresh()
        startWatcher()
    }

    private fun connect() {
        val apiKey = prefs.apiKey
        if (apiKey.isBlank()) {
            fail(getString(R.string.error_no_key))
            return
        }

        SessionHub.update { it.copy(phase = Phase.CONNECTING, error = null, model = prefs.model) }
        updateNotification(getString(R.string.status_connecting))

        // এই চেষ্টাটা resume দিয়ে হচ্ছে কি না মনে রাখো — setupComplete না
        // পৌঁছালে handle-টা বাসি/ভুল ধরে ফেলে দিতে হবে (নইলে একই handle
        // দিয়ে বারবার ব্যর্থ চেষ্টা চলবে)।
        connectUsedResume = resumeHandle != null
        sessionEstablished = false

        val cfg = LiveClient.Config(
            apiKey = apiKey,
            model = prefs.model,
            voice = prefs.voice,
            systemPrompt = prefs.buildSystemPrompt(),
            resumeHandle = resumeHandle,
            searchGrounding = prefs.searchGrounding,
            enableTools = true,
            // v6 Wave 1: প্রতিটা connect/resume-এ একই voice+language আবার
            // পাঠানো হয় — buildSystemPrompt() আর voice প্রতিবার prefs
            // থেকে নতুন করে নেওয়া হয়। resume handle পুরনো সেশনের setup
            // ফিরিয়ে আনে বলে voice/language বদলে গেলে handle ফেলে দেওয়া
            // হয় (scheduleReconnect দেখো)।
            languageCode = prefs.languageCodeBcp47()
        )

        client?.close()
        client = LiveClient(this).also { it.connect(cfg) }
    }

    /**
     * নতুন এপিসোডের connect — ব্যবহারকারী/সিস্টেমের নতুন উদ্যোগ (প্রথম চালু,
     * পার্ক থেকে ফেরা, Settings থেকে reconnect)। রিকানেক্ট কাউন্টার শূন্য
     * থেকে শুরু হয়। নির্ধারিত রিকানেক্ট runnable এটা ডাকে না — সেটা
     * সরাসরি [connect] ডাকে, নইলে কাউন্টার প্রতিবার মুছে যেত।
     */
    private fun connectFresh() {
        reconnectAttempts = 0
        reconnectPending = false
        lastFailureReason = null
        SessionHub.update { it.copy(reconnectAttempt = 0) }
        connect()
    }

    private fun startWatcher() {
        // Keeps the UI phase in sync with the actual speaker queue.
        handler.postDelayed(object : Runnable {
            override fun run() {
                val p = player ?: return
                SessionHub.update { st ->
                    if (st.phase == Phase.SPEAKING && !p.isSpeaking) {
                        st.copy(phase = Phase.LISTENING, level = 0f)
                    } else st
                }
                handler.postDelayed(this, 300)
            }
        }, 300)
    }

    // ---------------------------------------------------------------- LiveClient.Listener

    override fun onSetupComplete() {
        reconnectAttempts = 0
        reconnectPending = false
        sessionEstablished = true
        lastFailureReason = null
        parked = false
        turnsSinceInject = 0
        // নতুন সেশনে নতুন LiveClient, generation আবার 0 থেকে শুরু হয় —
        // পুরনো generation-এর মান রাখলে নতুন সেশনের সব অডিও বাসি বলে ফেলা যেত।
        acceptedAudioGeneration = -1
        lastVoiceAt = System.currentTimeMillis()
        gate?.stop()
        gate = null
        SessionHub.update { it.copy(phase = Phase.LISTENING, error = null, micOn = wantMic, reconnectAttempt = 0) }
        updateNotification(getString(R.string.status_listening))
        syncMic()
        // v6 Wave 4 (N3) — reconnect-এ context হারানো কমানো: resume handle
        // ছাড়া নতুন সেশন (৫ বার ব্যর্থতার পর / voice বদলে handle ফেলে দেওয়া
        // হলে) আগের কথার কিছুই জানে না — systemPrompt-এ শুধু মেমরি ব্লক
        // আসে, এইমাত্র চলা চ্যাটের লেজ আসে না। ChatStore-এ লেজ আছেই, তাই
        // একবার ছোট সংক্ষেপ সিস্টেম-অনুস্মারক হিসেবে পাঠানো হয় (উত্তর দিতে
        // বলা হয় না — sendLanguageReminder-এর একই পথ)। resume হলে দরকার
        // নেই (সার্ভার-সাইড context ফিরে আসে), প্রথমবারের সেশনেও নেই।
        // সীমা: server-side compression/sliding window এটাও ছাঁটতে পারে —
        // গ্যারান্টি নয়, শুধু হারানো কমানো।
        if (!connectUsedResume && hadPriorTurns) {
            hadPriorTurns = false
            val brief = runCatching {
                com.saathi.ai.data.ContextSummarizer(this).chatBrief()
            }.getOrDefault("")
            if (brief.isNotBlank()) {
                client?.sendLanguageReminder(
                    "আগের কথার সংক্ষেপ (সংযোগ ছিন্ন হয়ে নতুন সেশন খুলেছে বলে মনে করিয়ে দেওয়া হচ্ছে):\n$brief"
                )
            }
        }
        if (prefs.autoReconnectVoice && prefs.idleParkSeconds > 0) {
            handler.removeCallbacks(idleCheck)
            handler.postDelayed(idleCheck, 5000)
        }
    }

    private var currentChatId: String? = null

    override fun onAudio(pcm: ByteArray) {
        player?.enqueue(pcm)
        SessionHub.update { st ->
            if (st.phase != Phase.SPEAKING) st.copy(phase = Phase.SPEAKING) else st
        }
    }

    /**
     * Generation-stamped audio: বাসি generation-এর chunk এলে ফেলে দাও।
     * আসল suppression LiveClient-ই করে (interrupted turn-এর অডিও পাঠায় না);
     * এখানে শুধু ordering guard — নতুন generation-এর chunk গৃহীত হওয়ার পর
     * পুরনো generation-এর chunk আর queue-তে ঢুকতে পারবে না।
     */
    private var acceptedAudioGeneration = -1

    override fun onAudio(pcm: ByteArray, generation: Int) {
        if (generation < acceptedAudioGeneration) return // stale chunk — drop
        acceptedAudioGeneration = generation
        onAudio(pcm)
    }

    override fun onInputTranscript(text: String) {
        lastVoiceAt = System.currentTimeMillis()
        SessionHub.update { st ->
            val merged = merge(st.userText, text)
            st.copy(userText = merged, phase = if (st.phase == Phase.IDLE) Phase.LISTENING else st.phase)
        }
    }

    override fun onOutputTranscript(text: String) {
        SessionHub.update { st -> st.copy(modelText = merge(st.modelText, text)) }
    }

    override fun onTurnComplete() {
        lastVoiceAt = System.currentTimeMillis()
        player?.flush()

        // v6 Wave 1 — ভাষা/কণ্ঠ লক re-inject (compression-হুক)।
        turnsSinceInject++
        if (turnsSinceInject >= TURNS_BEFORE_REINJECT) {
            turnsSinceInject = 0
            client?.sendLanguageReminder(prefs.languageLockReminder())
        }

        // Persist the exchange before clearing it — this is what fills the chat
        // history screen and what "নতুন চ্যাট" starts fresh from.
        val st = SessionHub.state.value
        runCatching {
            val store = com.saathi.ai.data.ChatStore(this)
            val id = currentChatId ?: store.newChat().id.also { currentChatId = it }
            if (st.userText.isNotBlank()) store.append(id, "user", st.userText)
            if (st.modelText.isNotBlank()) store.append(id, "assistant", st.modelText)
            // v6 Wave 4 (N3): এই সেশনে কথা হয়েছে — fresh সেশনে প্রসঙ্গ
            // আবার মনে করিয়ে দেওয়ার জন্য মনে রাখা হয় (onSetupComplete দেখো)।
            if (st.userText.isNotBlank() || st.modelText.isNotBlank()) hadPriorTurns = true
        }

        SessionHub.update { it.copy(phase = Phase.LISTENING, userText = "", modelText = "", level = 0f) }
        updateNotification(getString(R.string.status_listening))
    }

    override fun onInterrupted() {
        player?.flush()
        SessionHub.update { it.copy(phase = Phase.LISTENING) }
    }

    override fun onToolCall(id: String, name: String, args: JSONObject) {
        // Tools can block (sleep while a screen renders), so never run them on
        // the WebSocket reader thread.
        SessionHub.update { it.copy(lastTool = name) }
        toolPool.execute {
            val result = toolExecutor.execute(name, args)
            client?.sendToolResponse(id, name, result)
        }
    }

    override fun onResumptionToken(token: String) {
        resumeHandle = token
    }

    override fun onGoAway() {
        // সার্ভার সকেট ছাড়তে চলেছে (~10 মিনিটের সীমা) — resume handle দিয়ে
        // সীমাবদ্ধ backoff-এ আবার জোড়া লাগাও। handle এখানে ফেলা হয় না:
        // সেশন তৈরি হয়েছিল, তাই handle বৈধ।
        scheduleReconnect("সার্ভার সংযোগ ছাড়ছে")
    }

    override fun onError(message: String) {
        // চলতি সেশনের সাময়িক ত্রুটি (যেমন ভাঙা ফ্রেম) — সেশন এখনো বেঁচে
        // থাকতে পারে, তাই এখানে রিকানেক্ট নয়; শুধু দেখাও। setup-আগের
        // ত্রুটি onSetupFailed-এ যায়, সকেট-ড্রপ onTransportFailure-এ।
        SessionHub.update { it.copy(phase = Phase.ERROR, error = message) }
        updateNotification(getString(R.string.status_error))
    }

    /**
     * Setup-আগের ব্যর্থতা: সার্ভার setup প্রত্যাখ্যান করেছে বা সকেট
     * setupComplete-এর আগেই ভেঙেছে। এই চেষ্টা resume দিয়ে হয়ে থাকলে
     * handle বাসি — ফেলে দাও, পরের চেষ্টা নতুন সেশন হবে। তারপর সীমাবদ্ধ
     * backoff।
     */
    override fun onSetupFailed(message: String) {
        lastFailureReason = message
        dropStaleResumeHandleIfNeverEstablished()
        scheduleReconnect("সেটআপ হয়নি")
    }

    /**
     * চলতি সেশন ভেঙেছে (নেটওয়ার্ক ড্রপ) — resume handle বৈধ, তাই রেখেই
     * সীমাবদ্ধ backoff-এ আবার জোড়া লাগাও।
     */
    override fun onTransportFailure(message: String) {
        lastFailureReason = message
        scheduleReconnect("সংযোগ ছিন্ন হয়েছে")
    }

    override fun onClosed(code: Int, reason: String) {
        player?.flush()
        if (ending) {
            SessionHub.update { it.copy(phase = Phase.ENDED) }
            stopSelf()
            return
        }
        // setupComplete না পৌঁছে বন্ধ হলে (প্রত্যাখ্যাত setup/বাসি handle)
        // handle ফেলে দাও — নইলে একই handle দিয়ে বারবার ব্যর্থ হবে।
        // তৈরি সেশন বন্ধ হলে handle রেখে resume করো।
        dropStaleResumeHandleIfNeverEstablished()
        lastFailureReason = if (reason.isNotBlank()) reason else "সংযোগ বন্ধ (কোড $code)"
        // ~10 minute connection limit বা নেটওয়ার্ক ব্লিপ: সীমাবদ্ধ backoff-এ resume।
        scheduleReconnect(lastFailureReason)
    }

    private fun dropStaleResumeHandleIfNeverEstablished() {
        if (!sessionEstablished && connectUsedResume) {
            resumeHandle = null
            connectUsedResume = false
        }
    }

    /** 1s → 2s → 4s → 8s → 16s; সর্বোচ্চ 30s। চেষ্টা নম্বর 1 থেকে শুরু। */
    private fun backoffDelayMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 5)
        return minOf(1_000L shl shift, MAX_BACKOFF_MS)
    }

    private fun scheduleReconnect(reason: String?) {
        if (ending || parked) return
        if (reason != null) lastFailureReason = reason
        // v6 Wave 1: voice/language বদলে গেলে resume handle বাসি — resume
        // করলে পুরনো সেশনের পুরনো voice/language setup-ই ফিরে আসত, নতুন
        // মান প্রযোজ্য হতো না। তাই handle ফেলে নতুন সেশন খোলা হয়।
        // (Settings থেকে reconnect() এটা আগেই করে — এখানে স্বয়ংক্রিয়
        // reconnect-এর ক্ষেত্রেও একই নিয়ম।)
        if (resumeHandle != null) {
            val c = client
            val voiceChanged = c?.lastSetupVoice != null && prefs.voice != c.lastSetupVoice
            val langChanged = c?.lastSetupLanguageCode != null &&
                prefs.languageCodeBcp47() != c.lastSetupLanguageCode
            if (voiceChanged || langChanged) resumeHandle = null
        }
        // একই ড্রপে onSetupFailed/onClosed/onGoAway একসঙ্গে আসতে পারে —
        // ইতিমধ্যে নির্ধারিত থাকলে দ্বিতীয়বার গোনা হবে না।
        if (reconnectPending) return
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            giveUpReconnecting()
            return
        }
        reconnectAttempts++
        reconnectPending = true
        val delayMs = backoffDelayMs(reconnectAttempts)
        val counter = "আবার যুক্ত হচ্ছি (${bn(reconnectAttempts)}/${bn(MAX_RECONNECT_ATTEMPTS)})"
        SessionHub.update {
            it.copy(
                phase = Phase.RECONNECTING,
                reconnectAttempt = reconnectAttempts,
                reconnectMax = MAX_RECONNECT_ATTEMPTS,
                bubbleMsg = counter
            )
        }
        updateNotification(counter)
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            reconnectPending = false
            if (!ending && !parked) {
                SessionHub.update { it.copy(phase = Phase.CONNECTING) }
                connect()
            }
        }
        reconnectRunnable = r
        handler.postDelayed(r, delayMs)
    }

    /**
     * 5 বার চেষ্টার পর থামো — আর অসীম লুপ নয়। ব্যবহারকারীকে বাংলায়
     * সত্যি কারণ জানাও; নতুন চেষ্টা শুধু ব্যবহারকারীর উদ্যোগে
     * (Settings → reconnect / সার্ভিস আবার চালু)।
     */
    private fun giveUpReconnecting() {
        reconnectPending = false
        val reason = "৫ বার চেষ্টা করেও যুক্ত হওয়া গেল না — নেট বা API কী চেক করো"
        SessionHub.update {
            it.copy(
                phase = Phase.ERROR,
                error = reason,
                reconnectAttempt = MAX_RECONNECT_ATTEMPTS,
                reconnectMax = MAX_RECONNECT_ATTEMPTS,
                bubbleMsg = reason
            )
        }
        updateNotification(getString(R.string.status_error))
    }

    /** সংখ্যাকে বাংলা অঙ্কে — নোটিফিকেশন/বাবল বার্তার জন্য। */
    private fun bn(n: Int): String {
        val digits = "০১২৩৪৫৬৭৮৯"
        return n.toString().map { c ->
            if (c in '0'..'9') digits[c - '0'] else c
        }.joinToString("")
    }

    private fun fail(message: String) {
        SessionHub.update { it.copy(phase = Phase.ERROR, error = message) }
        updateNotification(getString(R.string.status_error))
    }

    // ---------------------------------------------------------------- controls

    fun setMicEnabled(enabled: Boolean) {
        wantMic = enabled
        if (enabled) lastVoiceAt = System.currentTimeMillis()
        syncMic()
    }

    /** Closes an idle connection and starts listening for the first words. */
    private fun maybePark() {
        if (parked || ending) return
        val limit = prefs.idleParkSeconds
        if (!prefs.autoReconnectVoice || limit <= 0) return
        if (System.currentTimeMillis() - lastVoiceAt < limit * 1000L) return
        if (SessionHub.state.value.phase == Phase.SPEAKING) return

        parked = true
        mic?.stop()          // release the mic so the gate can own it
        client?.close()
        client = null
        SessionHub.update {
            it.copy(
                phase = Phase.IDLE, micOn = false, level = 0f,
                bubbleMsg = "চুপ আছি — তুমি বললেই আবার যুক্ত হচ্ছি"
            )
        }
        updateNotification("পার্ক করা · বললেই আবার শুনব")
        gate = com.saathi.ai.live.VoiceGate(this) {
            handler.post { resumeFromPark() }
        }.also { it.start() }
        if (gate?.isRunning != true) {
            // Microphone unavailable — do not pretend to be waiting.
            parked = false
            updateNotification(getString(R.string.status_error))
        }
    }

    /** Re-opens the session the instant speech energy is detected. */
    private fun resumeFromPark() {
        if (!parked || ending) return
        parked = false
        gate?.stop()
        gate = null
        lastVoiceAt = System.currentTimeMillis()
        handler.removeCallbacks(idleCheck)
        SessionHub.update { it.copy(phase = Phase.CONNECTING, error = null) }
        updateNotification(getString(R.string.status_reconnecting))
        connectFresh()
        handler.postDelayed(idleCheck, 8000)
    }

    /**
     * Settings থেকে ডাকা হয়: voice/model বদলালে চলতি সেশন বন্ধ করে
     * prefs-এর নতুন মান দিয়ে আবার connect করে। Resume handle ইচ্ছে করেই
     * ফেলা হয় — পুরনো সেশনের setup (পুরনো voice/model) resume করলে
     * নতুন মান প্রযোজ্য হতো না। Park করা সেশন থাকলে gate থামিয়ে
     * সরাসরি connect করা হয়।
     */
    fun reconnect() {
        if (ending) return
        reconnectAttempts = 0
        reconnectPending = false
        lastFailureReason = null
        SessionHub.update { it.copy(reconnectAttempt = 0) }
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        handler.removeCallbacks(idleCheck)
        gate?.stop()
        gate = null
        parked = false
        player?.flush()
        mic?.stop()
        client?.close()
        client = null
        resumeHandle = null
        lastVoiceAt = System.currentTimeMillis()
        connectFresh()
    }

    /** Called from Settings: toggling the option re-arms or disarms parking. */
    fun setAutoReconnect(enabled: Boolean) {
        if (enabled) {
            lastVoiceAt = System.currentTimeMillis()
            if (client != null && !parked) {
                handler.removeCallbacks(idleCheck)
                handler.postDelayed(idleCheck, 5000)
            } else if (parked) {
                resumeFromPark()
            }
        } else {
            handler.removeCallbacks(idleCheck)
            gate?.stop()
            gate = null
            if (parked) {
                parked = false
                connectFresh()
            }
        }
    }

    private fun syncMic() {
        val enabled = wantMic
        SessionHub.update { it.copy(micOn = enabled) }
        if (enabled) {
            if (client?.isReady == true) mic?.start()
        } else {
            mic?.stop()
            client?.sendAudioStreamEnd()
        }
    }

    fun sendText(text: String) {
        if (text.isBlank()) return
        SessionHub.update { it.copy(userText = text, phase = Phase.THINKING) }
        client?.sendText(text)
    }

    fun startScreenShare(resultCode: Int, data: Intent?): Boolean {
        if (data == null) return false
        ensureProjectionType()
        val source = ScreenFrameSource(this)
        val ok = source.start(
            resultCode,
            data,
            onFrame = { jpeg -> client?.sendVideoFrame(jpeg) },
            onStopped = {
                SessionHub.update { it.copy(screenOn = false) }
                screenSource = null
            }
        )
        if (ok) {
            screenSource = source
            SessionHub.update { it.copy(screenOn = true) }
        }
        return ok
    }

    fun stopScreenShare() {
        screenSource?.stop()
        screenSource = null
        SessionHub.update { it.copy(screenOn = false) }
    }

    fun endSession() {
        ending = true
        teardown()
        SessionHub.update { it.copy(phase = Phase.ENDED, micOn = false, cameraOn = false, screenOn = false) }
        stopSelf()
    }

    private fun teardown() {
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectPending = false
        handler.removeCallbacks(idleCheck)
        handler.removeCallbacksAndMessages(null)
        gate?.stop()
        gate = null
        parked = false
        mic?.stop()
        mic = null
        player?.stop()
        player = null
        screenSource?.stop()
        screenSource = null
        client?.close()
        client = null
        runCatching { toolPool.shutdownNow() }
        SessionHub.cameraFrameSink = null
        SessionHub.isServiceRunning = false
        runCatching { wakeLock?.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        runCatching { teardown() }
        instance = null
        super.onDestroy()
    }

    private fun merge(existing: String, chunk: String): String {
        if (chunk.isEmpty()) return existing
        // Gemini streams transcription deltas; append with a space when needed.
        val needsSpace = existing.isNotEmpty() &&
            !existing.endsWith(" ") && !chunk.startsWith(" ") &&
            !existing.endsWith("\n") && chunk.first().isLetterOrDigit()
        val joined = if (needsSpace) existing + " " + chunk.trimStart() else existing + chunk
        return joined.takeLast(MAX_TRANSCRIPT_CHARS).trimStart()
    }

    // ---------------------------------------------------------------- foreground notification

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel)
                setShowBadge(false)
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun startForegroundSafely() {
        val notification = buildNotification(getString(R.string.status_connecting))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Only declare the microphone type up-front. Projection/camera types are
            // added later by [ensureProjectionType] / [ensureCameraType] — on Android 14+
            // declaring a type before its permission/consent exists throws.
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "saathi:session").apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L)
        }
    }

    private fun updateNotification(text: String) {
        runCatching {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.notify(NOTIF_ID, buildNotification(text))
        }
    }

    /**
     * Add the `mediaProjection` foreground type once the user has actually given
     * consent (required on Android 14+ before a MediaProjection can be created).
     */
    private fun ensureProjectionType() {
        if (projectionTypeAdded) return
        projectionTypeAdded = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                startForeground(
                    NOTIF_ID,
                    buildNotification(getString(R.string.status_listening)),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            }
        }
    }

    /** Add the `camera` foreground type while camera frames are being streamed. */
    private fun ensureCameraType() {
        if (cameraTypeAdded) return
        cameraTypeAdded = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                startForeground(
                    NOTIF_ID,
                    buildNotification(getString(R.string.status_listening)),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                )
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, LiveSessionService::class.java).setAction(ACTION_END),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_stop), stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_END -> endSession()
            ACTION_START -> if (client == null) connectFresh()
            ACTION_MIC_OFF -> setMicEnabled(false)
            ACTION_MIC_ON -> setMicEnabled(true)
            ACTION_SCREEN_STOP -> stopScreenShare()
            ACTION_SCREEN_START -> {
                val code = intent.getIntExtra(EXTRA_SCREEN_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_SCREEN_DATA)
                startScreenShare(code, data)
            }
            ACTION_TEXT -> sendText(intent.getStringExtra(EXTRA_TEXT).orEmpty())
            // A bare start — digital assistant long-press, hotword, bubble tap,
            // Quick Settings tile — carries no action, and it MUST connect by itself.
            null -> if (client == null) connectFresh()
        }
        return START_STICKY
    }

    companion object {
        /** Lets Settings toggle live behaviour (auto-reconnect) without restarting the service. */
        @Volatile
        var instance: LiveSessionService? = null
            private set

        private const val CHANNEL_ID = "saathi_session"
        private const val NOTIF_ID = 4242
        private const val MAX_TRANSCRIPT_CHARS = 1_400
        /** রিকানেক্ট সর্বোচ্চ 5 বার — তারপর থামো, অসীম লুপ নয়। */
        private const val MAX_RECONNECT_ATTEMPTS = 5
        /** Backoff-এর সর্বোচ্চ বিরতি 30s (1s→2s→4s→8s→16s)। */
        private const val MAX_BACKOFF_MS = 30_000L
        /** মাইক লেভেল Hub-এ পাঠানোর সর্বনিম্ন বিরতি (v5 টাস্ক ১১)। */
        private const val LEVEL_HUB_THROTTLE_MS = 100L
        /** v6 Wave 1: ভাষা/কণ্ঠ লক re-inject-এর turn ব্যবধান। */
        private const val TURNS_BEFORE_REINJECT = 20

        const val ACTION_START = "com.saathi.ai.START"
        const val ACTION_END = "com.saathi.ai.END"
        const val ACTION_MIC_ON = "com.saathi.ai.MIC_ON"
        const val ACTION_MIC_OFF = "com.saathi.ai.MIC_OFF"
        const val ACTION_SCREEN_START = "com.saathi.ai.SCREEN_START"
        const val ACTION_SCREEN_STOP = "com.saathi.ai.SCREEN_STOP"
        const val ACTION_TEXT = "com.saathi.ai.TEXT"
        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_SCREEN_CODE = "screen_result_code"
        const val EXTRA_SCREEN_DATA = "screen_data"

        fun start(context: Context) {
            val intent = Intent(context, LiveSessionService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, LiveSessionService::class.java).setAction(ACTION_END))
        }

        fun setMic(context: Context, enabled: Boolean) {
            context.startService(
                Intent(context, LiveSessionService::class.java)
                    .setAction(if (enabled) ACTION_MIC_ON else ACTION_MIC_OFF)
            )
        }

        fun sendText(context: Context, text: String) {
            context.startService(
                Intent(context, LiveSessionService::class.java)
                    .setAction(ACTION_TEXT)
                    .putExtra(EXTRA_TEXT, text)
            )
        }

        fun stopScreen(context: Context) {
            context.startService(
                Intent(context, LiveSessionService::class.java).setAction(ACTION_SCREEN_STOP)
            )
        }

        fun startScreen(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, LiveSessionService::class.java).apply {
                action = ACTION_SCREEN_START
                putExtra(EXTRA_SCREEN_CODE, resultCode)
                putExtra(EXTRA_SCREEN_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
