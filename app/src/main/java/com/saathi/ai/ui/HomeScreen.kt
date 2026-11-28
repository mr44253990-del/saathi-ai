package com.saathi.ai.ui

import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.saathi.ai.data.SecurePrefs
import com.saathi.ai.data.TaskHistory
import com.saathi.ai.live.Phase
import com.saathi.ai.live.SessionState
import com.saathi.ai.ui.theme.jimi
import com.saathi.ai.ui.theme.LocalJimi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * v6 Wave 2 — home, redesigned around the doll.
 *
 * Layout, top → bottom: header (max 3 icons) → one big status card
 * (connection / voice / memory at a glance) → the DollOrb in the centre
 * (tap it to talk) → one big talk button → NowBar → transcript →
 * recent tasks → memory glimpse → simple navigation row.
 *
 * Kept light on purpose: no full-screen glow gradients, no infinite
 * pulsing button, no horizontal capability strip — the idle orb only
 * breathes and blinks (see [DollOrb]). Recent tasks and the memory
 * glimpse load once, off the UI thread.
 */
@Composable
fun HomeScreen(
    state: SessionState,
    configured: Boolean,
    hasMicPermission: Boolean,
    accessibilityOn: Boolean,
    bubbleOn: Boolean,
    hotwordOn: Boolean,
    orbIntensity: Float = 1f,
    // Hoisted so MainActivity's single root BackHandler can close the text panel.
    textOpen: Boolean = false,
    onTextOpenChange: (Boolean) -> Unit = {},
    cameraPreviewView: PreviewView?,
    onStart: () -> Unit,
    onEnd: () -> Unit,
    onToggleMic: () -> Unit,
    onToggleCamera: () -> Unit,
    onSwitchCamera: () -> Unit,
    onToggleScreen: () -> Unit,
    onToggleBubble: () -> Unit,
    onToggleHotword: () -> Unit,
    onSendText: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenMemory: () -> Unit = {},
    onOpenDraw: () -> Unit = {},
    onOpenHub: () -> Unit = {},
    onOpenTasks: () -> Unit = {},
    onNewChat: () -> Unit = {},
    onMinimize: () -> Unit
) {
    val p = jimi
    val theme = LocalJimi.current
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }

    val running = state.phase != Phase.IDLE &&
        state.phase != Phase.ENDED &&
        state.phase != Phase.ERROR

    // Recent tasks + memory glimpse: one IO read each when home appears.
    var recentTasks by remember { mutableStateOf<List<TaskHistory.Record>>(emptyList()) }
    var memoryLines by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            recentTasks = runCatching { TaskHistory(context).recent(5) }.getOrDefault(emptyList())
            memoryLines = runCatching { SecurePrefs(context).recall() }
                .getOrDefault("")
                .lines().filter { it.isNotBlank() }.take(3)
        }
    }

    // One tap on the doll (or the big button) starts talking; without a key
    // or mic permission it goes to Settings instead of failing silently.
    val talk: () -> Unit = {
        if (configured && hasMicPermission) onStart() else onOpenSettings()
    }

    SaathiBackground(glow = false) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
        ) {

            // ------------------------------------------------------------ header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Jimi",
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 2.sp,
                        color = p.textPrimary
                    )
                    Text(
                        text = when {
                            state.model.isBlank() -> theme.bangla + " থিম"
                            else -> state.model
                        },
                        fontSize = 14.sp,
                        color = p.textMuted,
                        letterSpacing = 0.3.sp
                    )
                }

                StatusChip(text = phaseLabel(state.phase), dotColor = phaseColor(state.phase))

                Spacer(Modifier.width(8.dp))

                // Header holds at most 3 options (hub, minimize, settings).
                CircleIcon(SaathiIcons.Games, "হাব") { onOpenHub() }
                Spacer(Modifier.width(6.dp))
                CircleIcon(SaathiIcons.Minimize, "মিনিমাইজ") { onMinimize() }
                Spacer(Modifier.width(6.dp))
                CircleIcon(SaathiIcons.Settings, "সেটিংস") { onOpenSettings() }
            }

            Spacer(Modifier.height(14.dp))

            // ------------------------------------------------------------ status card
            HomeStatusCard(
                phase = state.phase,
                configured = configured,
                hasMicPermission = hasMicPermission,
                hotwordOn = hotwordOn,
                bubbleOn = bubbleOn,
                memoryCount = memoryLines.size
            )

            Spacer(Modifier.height(18.dp))

            // ------------------------------------------------------------ doll stage
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                val orbScale by animateFloatAsState(
                    targetValue = if (running) 1f else 0.96f,
                    animationSpec = tween(600),
                    label = "orbScale"
                )
                DollOrb(
                    phase = state.phase,
                    level = state.level,
                    intensity = orbIntensity,
                    modifier = Modifier
                        .size((272 * orbScale).dp)
                        .clip(CircleShape)
                        .clickable(enabled = !running, onClickLabel = "কথা বলো") { talk() }
                )

                if (state.cameraOn && cameraPreviewView != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(110.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .border(1.5.dp, p.secondary.copy(alpha = 0.55f), RoundedCornerShape(20.dp))
                    ) {
                        AndroidView(factory = { cameraPreviewView }, modifier = Modifier.fillMaxSize())
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(5.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xCC000000))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text("LIVE", color = p.secondary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                if (state.screenOn) {
                    Pill(
                        icon = SaathiIcons.ScreenShare,
                        text = "স্ক্রিন দেখা হচ্ছে",
                        color = p.accent,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(top = 4.dp)
                    )
                }

                if (!accessibilityOn) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color(0x33FFB86B))
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            if (state.phase == Phase.IDLE) "Accessibility বন্ধ — ট্যাপ/স্ক্রল কাজ করবে না"
                            else "Accessibility বন্ধ — কাজ আটকে যেতে পারে",
                            color = Color(0xFFFFC078),
                            fontSize = 14.sp
                        )
                    }
                }
            }

            Spacer(Modifier.height(18.dp))

            // ------------------------------------------------------------ talk / dock
            if (!running) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Static gradient button (no infinite glow animation — lag).
                    GradientButton(
                        text = if (configured) "কথা বলো" else "API Key সেট করো",
                        icon = SaathiIcons.Mic,
                        onClick = talk
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ToggleChip("ফ্লোটিং বাবল", bubbleOn, onToggleBubble)
                        ToggleChip("\"হেই Jimi\"", hotwordOn, onToggleHotword)
                    }
                }
            } else {
                ControlDock(
                    state = state,
                    textOpen = textOpen,
                    text = text,
                    onText = { text = it },
                    onToggleText = { onTextOpenChange(!textOpen) },
                    onSend = {
                        if (text.isNotBlank()) {
                            onSendText(text); text = ""; onTextOpenChange(false)
                        }
                    },
                    onMic = onToggleMic,
                    onCamera = onToggleCamera,
                    onSwitchCamera = onSwitchCamera,
                    onScreen = onToggleScreen,
                    onBubble = onMinimize,
                    onEnd = onEnd
                )
            }

            Spacer(Modifier.height(14.dp))

            // ------------------------------------------------------------ now bar
            // Requirement: whatever Jimi is working on must be visible inside the app
            // too — the same state the bubble renders outside.
            NowBar(state, Modifier.fillMaxWidth())

            Spacer(Modifier.height(12.dp))

            // ------------------------------------------------------------ transcript
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(76.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                AnimatedContent(
                    targetState = when {
                        state.error != null -> state.error!!
                        state.modelText.isNotBlank() -> state.modelText
                        state.userText.isNotBlank() -> state.userText
                        else -> hintFor(state.phase, configured, hasMicPermission)
                    },
                    transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
                    label = "caption"
                ) { shown ->
                    Text(
                        text = shown,
                        color = when {
                            state.error != null -> Color(0xFFFF8A9C)
                            state.userText.isNotBlank() && state.modelText.isBlank() -> p.secondary
                            else -> p.textPrimary.copy(alpha = 0.88f)
                        },
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 4,
                        modifier = Modifier.padding(horizontal = 10.dp)
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            // ------------------------------------------------------------ recent tasks
            SectionHeader(title = "সাম্প্রতিক কাজ", actionLabel = "সব দেখো", onAction = onOpenTasks)
            Spacer(Modifier.height(8.dp))
            if (recentTasks.isEmpty()) {
                Text(
                    "এখনো কোনো কাজের ইতিহাস নেই — কিছু করতে বললেই এখানে দেখাবে।",
                    color = p.textMuted,
                    fontSize = 14.sp,
                    lineHeight = 21.sp
                )
            } else {
                recentTasks.forEach { record ->
                    RecentTaskRow(record = record, onClick = onOpenTasks)
                    Spacer(Modifier.height(8.dp))
                }
            }

            Spacer(Modifier.height(18.dp))

            // ------------------------------------------------------------ memory glimpse
            SectionHeader(title = "মনে রাখা কথা", actionLabel = "মেমরি", onAction = onOpenMemory)
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White.copy(alpha = 0.05f))
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(18.dp))
                    .clickable { onOpenMemory() }
                    .padding(14.dp)
            ) {
                if (memoryLines.isEmpty()) {
                    Text(
                        "এখনো কিছু মনে নেই। কথা বলার সময় Jimi নিজেই মনে রাখার মতো তথ্য সেভ করবে।",
                        color = p.textMuted,
                        fontSize = 14.sp,
                        lineHeight = 21.sp
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        memoryLines.forEach { line ->
                            Text(
                                line,
                                color = p.textPrimary.copy(alpha = 0.88f),
                                fontSize = 14.sp,
                                lineHeight = 21.sp,
                                maxLines = 2
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(18.dp))

            // ------------------------------------------------------------ simple navigation
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                NavTile(SaathiIcons.Brain, "মেমরি", Modifier.weight(1f)) { onOpenMemory() }
                NavTile(SaathiIcons.Task, "কাজের তালিকা", Modifier.weight(1f)) { onOpenTasks() }
                NavTile(SaathiIcons.Games, "হাব", Modifier.weight(1f)) { onOpenHub() }
                NavTile(SaathiIcons.Draw, "আঁকো", Modifier.weight(1f)) { onOpenDraw() }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                NavTile(SaathiIcons.Add, "নতুন চ্যাট", Modifier.weight(1f)) { onNewChat() }
                NavTile(SaathiIcons.Settings, "সেটিংস", Modifier.weight(1f)) { onOpenSettings() }
                Spacer(Modifier.weight(2f))
            }

            Spacer(Modifier.height(26.dp))
        }
    }
}

// ---------------------------------------------------------------- pieces

/** One big status card: connection, voice and memory at a glance. */
@Composable
private fun HomeStatusCard(
    phase: Phase,
    configured: Boolean,
    hasMicPermission: Boolean,
    hotwordOn: Boolean,
    bubbleOn: Boolean,
    memoryCount: Int
) {
    val p = jimi
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(Color.White.copy(alpha = 0.055f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(22.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        StatusRow(
            dotColor = phaseColor(phase),
            title = "সংযোগ",
            value = when {
                !configured -> "API Key দেওয়া হয়নি"
                else -> phaseLabel(phase)
            }
        )
        StatusRow(
            dotColor = if (hasMicPermission) p.secondary else Color(0xFFFFB86B),
            title = "কণ্ঠ",
            value = when {
                !hasMicPermission -> "মাইক্রোফোনের অনুমতি দরকার"
                hotwordOn -> "\"হেই Jimi\" চালু"
                else -> "মাইক প্রস্তুত — বোতামে চাপ দিয়ে বলো"
            }
        )
        StatusRow(
            dotColor = if (bubbleOn) p.secondary else p.textMuted,
            title = "মেমরি",
            value = if (memoryCount == 0) "এখনো কিছু মনে নেই"
            else "$memoryCount টি মনে রাখা কথা" +
                if (bubbleOn) " · বাবল চালু" else ""
        )
    }
}

@Composable
private fun StatusRow(dotColor: Color, title: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(Modifier.width(10.dp))
        Text(
            title,
            color = jimi.textMuted,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.width(64.dp)
        )
        Text(
            value,
            color = jimi.textPrimary.copy(alpha = 0.92f),
            fontSize = 14.sp,
            maxLines = 2
        )
    }
}

@Composable
private fun SectionHeader(title: String, actionLabel: String, onAction: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            title,
            color = jimi.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f)
        )
        Text(
            actionLabel,
            color = jimi.secondary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .clickable { onAction() }
                .padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun RecentTaskRow(record: TaskHistory.Record, onClick: () -> Unit) {
    val p = jimi
    val dot = when {
        record.status.contains("DONE") -> Color(0xFF34D399)
        record.status.contains("FAILED") || record.status.contains("BLOCKED") -> Color(0xFFFF6B81)
        else -> Color(0xFFFFB86B)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White.copy(alpha = 0.05f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(16.dp))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dot)
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                record.goal.ifBlank { "কাজ" },
                color = p.textPrimary.copy(alpha = 0.92f),
                fontSize = 14.sp,
                maxLines = 1
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "${record.status} · ${record.seconds} সে.",
                color = p.textMuted,
                fontSize = 14.sp,
                maxLines = 1
            )
        }
        Icon(
            SaathiIcons.ArrowRight,
            contentDescription = null,
            tint = p.textMuted,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
private fun NavTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(Color.White.copy(alpha = 0.05f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(18.dp))
            .clickable { onClick() }
            .padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = null, tint = jimi.secondary, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(6.dp))
        Text(label, color = jimi.textPrimary.copy(alpha = 0.9f), fontSize = 14.sp)
    }
}

@Composable
private fun CircleIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.07f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, label, tint = jimi.textPrimary.copy(alpha = 0.85f), modifier = Modifier.size(17.dp))
    }
}

@Composable
private fun Pill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(50))
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = color, modifier = Modifier.size(12.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, color = color, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ToggleChip(label: String, on: Boolean, onClick: () -> Unit) {
    val p = jimi
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (on) p.secondary.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.05f))
            .border(
                1.dp,
                if (on) p.secondary.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.08f),
                RoundedCornerShape(50)
            )
            .clickable { onClick() }
            .padding(horizontal = 13.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (on) p.secondary else p.textMuted.copy(alpha = 0.6f))
        )
        Spacer(Modifier.width(7.dp))
        Text(
            label,
            color = if (on) p.secondary else p.textMuted,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun ControlDock(
    state: SessionState,
    textOpen: Boolean,
    text: String,
    onText: (String) -> Unit,
    onToggleText: () -> Unit,
    onSend: () -> Unit,
    onMic: () -> Unit,
    onCamera: () -> Unit,
    onSwitchCamera: () -> Unit,
    onScreen: () -> Unit,
    onBubble: () -> Unit,
    onEnd: () -> Unit
) {
    val p = jimi
    Column(Modifier.fillMaxWidth()) {
        AnimatedVisibility(
            visible = textOpen,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color.White.copy(alpha = 0.07f))
                    .border(1.dp, Color.White.copy(alpha = 0.1f), RoundedCornerShape(24.dp))
                    .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                androidx.compose.foundation.text.BasicTextField(
                    value = text,
                    onValueChange = onText,
                    modifier = Modifier.weight(1f),
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = p.textPrimary, fontSize = 14.sp
                    ),
                    cursorBrush = Brush.verticalGradient(listOf(p.secondary, p.primary)),
                    maxLines = 3,
                    decorationBox = { inner ->
                        if (text.isEmpty()) {
                            Text("লিখে বলো…", color = p.textMuted, fontSize = 14.sp)
                        }
                        inner()
                    }
                )
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Brush.linearGradient(listOf(p.primary, p.secondary)))
                        .clickable { onSend() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(SaathiIcons.Send, "পাঠাও", tint = Color.White, modifier = Modifier.size(17.dp))
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            RoundAction(
                icon = if (state.micOn) SaathiIcons.Mic else SaathiIcons.MicOff,
                label = if (state.micOn) "মাইক" else "মিউট",
                active = state.micOn,
                onClick = onMic
            )
            RoundAction(
                icon = if (state.cameraOn) SaathiIcons.Videocam else SaathiIcons.VideocamOff,
                label = "ক্যামেরা",
                active = state.cameraOn,
                onClick = onCamera
            )
            RoundAction(
                icon = SaathiIcons.ScreenShare,
                label = "স্ক্রিন",
                active = state.screenOn,
                onClick = onScreen
            )
            RoundAction(
                icon = SaathiIcons.Keyboard,
                label = "লিখো",
                active = textOpen,
                onClick = onToggleText
            )
            RoundAction(
                icon = SaathiIcons.Bubble,
                label = "ছোট করো",
                active = false,
                onClick = onBubble
            )
            RoundAction(
                icon = SaathiIcons.StopCircle,
                label = "শেষ",
                tint = Color(0xFFFF8A9C),
                onClick = onEnd
            )
        }

        if (state.cameraOn) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.06f))
                        .clickable { onSwitchCamera() }
                        .padding(horizontal = 14.dp, vertical = 7.dp)
                ) {
                    Text("ক্যামেরা বদলাও", color = p.textPrimary, fontSize = 14.sp)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

// ---------------------------------------------------------------- text helpers

fun phaseLabel(phase: Phase): String = when (phase) {
    Phase.IDLE -> "প্রস্তুত"
    Phase.CONNECTING -> "সংযোগ…"
    Phase.LISTENING -> "শুনছি"
    Phase.THINKING -> "ভাবছি"
    Phase.SPEAKING -> "বলছি"
    Phase.RECONNECTING -> "রিকানেক্ট"
    Phase.ERROR -> "সমস্যা"
    Phase.ENDED -> "শেষ"
}

@Composable
fun phaseColor(phase: Phase): Color = when (phase) {
    Phase.IDLE -> jimi.textMuted
    Phase.CONNECTING, Phase.RECONNECTING -> Color(0xFFFFB86B)
    Phase.LISTENING -> jimi.secondary
    Phase.THINKING -> jimi.primary
    Phase.SPEAKING -> jimi.accent
    Phase.ERROR -> Color(0xFFFF6B81)
    Phase.ENDED -> jimi.textMuted
}

fun toolLabel(tool: String): String = when (tool) {
    "open_app" -> "অ্যাপ খুলছি"
    "open_url" -> "ওয়েবসাইট খুলছি"
    "search_youtube", "play_on_youtube", "open_youtube_and_search_play" -> "ইউটিউবে খুঁজছি"
    "read_screen" -> "স্ক্রিন পড়ছি"
    "screen_tap", "screen_tap_at", "long_press" -> "ট্যাপ করছি"
    "screen_scroll" -> "স্ক্রল করছি"
    "screen_type" -> "লিখছি"
    "screen_zoom" -> "জুম করছি"
    "call_number", "call_contact" -> "কল দিচ্ছি"
    "send_sms" -> "মেসেজ পাঠাচ্ছি"
    "read_recent_sms", "read_call_log", "read_contacts" -> "তথ্য দেখছি"
    "open_camera", "take_photo" -> "ক্যামেরা"
    "latest_photos" -> "ছবি খুঁজছি"
    "upi_pay", "upi_scan" -> "পেমেন্ট"
    "open_weather" -> "আবহাওয়া"
    "share_text" -> "শেয়ার করছি"
    "medicine_reminder" -> "রিমাইন্ডার"
    "remember", "recall" -> "মনে রাখছি"
    else -> "কাজ করছি"
}

private fun hintFor(phase: Phase, configured: Boolean, mic: Boolean): String = when {
    !configured -> "শুরু করতে সেটিংসে তোমার Gemini API Key দাও।"
    !mic -> "কথা বলার জন্য মাইক্রোফোনের অনুমতি দরকার।"
    phase == Phase.IDLE -> "«হেই Jimi» বলো, বা পুতুলটায় চাপ দাও।"
    phase == Phase.LISTENING -> "বলো — ইউটিউবে গান, মাকে ফোন, স্ক্রল করো…"
    phase == Phase.SPEAKING -> "চাইলে মাঝপথে থামিয়ে দিতে পারো।"
    phase == Phase.THINKING -> "কাজ করছি…"
    phase == Phase.RECONNECTING -> "সংযোগ আবার জোড়া লাগাচ্ছি…"
    else -> ""
}
