package com.saathi.ai.live

import kotlinx.coroutines.flow.MutableStateFlow

enum class Phase { IDLE, CONNECTING, LISTENING, THINKING, SPEAKING, RECONNECTING, ERROR, ENDED }

data class SessionState(
    val phase: Phase = Phase.IDLE,
    val micOn: Boolean = false,
    val cameraOn: Boolean = false,
    val screenOn: Boolean = false,
    val level: Float = 0f,
    val userText: String = "",
    val modelText: String = "",
    val error: String? = null,
    val model: String = "",
    val lastTool: String = "",
    val bubbleMsg: String = "",
    /**
     * রিকানেক্ট কাউন্টার — UI-তে "আবার যুক্ত হচ্ছি (২/৫)" দেখানোর জন্য।
     * [reconnectAttempt] 0 মানে এখন রিকানেক্ট চলছে না; সফল setup-এ 0-তে ফেরে।
     */
    val reconnectAttempt: Int = 0,
    val reconnectMax: Int = 5,
    /** Live line from the background task runner, shown inside the bubble. */
    val taskText: String = "",
    /** 0..100 progress across the whole to-do board. */
    val taskProgress: Int = 0
) {
    /**
     * The single live-action line — one pattern everywhere (in-app banner,
     * bubble panel, minimized dot). Task step first (the TaskBoard's current
     * step, fed via [taskText]), then what Jimi is saying/hearing/doing.
     * Blank = nothing is running, so the banner/dot line hides.
     */
    val currentAction: String
        get() = when {
            phase == Phase.ERROR -> error ?: "সমস্যা হয়েছে"
            taskText.isNotBlank() -> taskText
            phase == Phase.SPEAKING -> modelText.ifBlank { "বলছি…" }
            phase == Phase.LISTENING -> userText.ifBlank { "শুনছি — বলো" }
            phase == Phase.THINKING -> lastTool.ifBlank { modelText }.ifBlank { "ভাবছি…" }
            // v5 Wave 4: RECONNECTING-এ কাউন্টারসহ — "আবার যুক্ত হচ্ছি (২/৫)".
            // এটাই NowBar (Components) আর বাবলের ছোট-ডট লাইনের একমাত্র উৎস।
            phase == Phase.RECONNECTING && reconnectAttempt > 0 ->
                "আবার যুক্ত হচ্ছি (${bn(reconnectAttempt)}/${bn(reconnectMax)})"
            phase == Phase.CONNECTING || phase == Phase.RECONNECTING -> "সেশন খোলা হচ্ছে…"
            // v6 Wave 4 — স্ক্রিন/ভিডিও দেখা হচ্ছে (ScreenFrameSource
            // screenOn=true করে): কথা/ভাবনা না চললে এই লাইন দেখায়, যাতে
            // NowBar/বাবল ডটে "ভিডিও দেখছি" বোঝা যায়। SPEAKING/LISTENING/
            // THINKING-এর ওপরে নয় — সেগুলো বেশি জরুরি।
            screenOn -> "ভিডিও দেখছি…"
            else -> ""
        }
}

/** সংখ্যাকে বাংলা অঙ্কে — রিকানেক্ট কাউন্টার ("২/৫") দেখানোর জন্য। */
private fun bn(n: Int): String {
    val digits = "০১২৩৪৫৬৭৮৯"
    return n.toString().map { c ->
        if (c in '0'..'9') digits[c - '0'] else c
    }.joinToString("")
}

/**
 * Single source of truth shared by the foreground service and the Compose UI.
 */
object SessionHub {

    val state = MutableStateFlow(SessionState())

    /** Set by the running service so the camera can push JPEG frames into the live session. */
    @Volatile
    var cameraFrameSink: ((ByteArray) -> Unit)? = null

    @Volatile
    var isServiceRunning: Boolean = false

    fun sendCameraFrame(jpeg: ByteArray) {
        cameraFrameSink?.invoke(jpeg)
    }

    fun update(block: (SessionState) -> SessionState) {
        state.value = block(state.value)
    }

    /**
     * v6 Wave 1 — বাইরে প্রভাব ফেলে এমন অ্যাকশনের আগে বাংলায় এক লাইনে
     * পরিকল্পনা। [SessionState.currentAction] প্রথমে `taskText` দেখে, তাই
     * এখানে বসানো মানই বাবল/NowBar/নোটিফিকেশনে দেখায় — ব্যবহারকারী ৩
     * সেকেন্ডের মধ্যে থামাতে পারে (ToolExecutor দেখো)। কাজ শেষ হলে
     * [clearPlan] ডাকতে হয়, নইলে পুরনো পরিকল্পনা লাইনেই আটকে থাকবে।
     */
    fun announcePlan(plan: String) {
        update { it.copy(taskText = plan, lastTool = plan) }
    }

    fun clearPlan() {
        update { it.copy(taskText = "", lastTool = "") }
    }

    fun reset() {
        state.value = SessionState()
    }
}
