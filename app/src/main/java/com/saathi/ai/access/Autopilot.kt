package com.saathi.ai.access

import android.graphics.Rect
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import com.saathi.ai.live.SessionHub

/**
 * Autopilot — the difference between "a tool the model calls" and "an agent that
 * finishes the job".
 *
 * The Live model can call [run_goal], which hands over a plain-language goal. The
 * Autopilot then loops on its own:
 *
 *   observe (read screen) → decide (find the best matching element) → act
 *   (tap / type / scroll / drag) → verify (did the screen change?) → repeat
 *
 * It is deliberately *deterministic* (no network hop per step) so a 20-step task
 * keeps running at human speed even on a slow connection, and it reports every
 * step to the bubble so the user always sees what Jimi is doing.
 */
class Autopilot(
    private val service: JimiAccessibilityService,
    private val gestures: GestureEngine
) {

    /** One visited screen, so we never loop on the same page forever. */
    private data class StepMemory(val fingerprint: Int, var attempts: Int)

    private val history = ArrayDeque<StepMemory>()
    private val maxSteps = 22

    /**
     * Set when a step cannot proceed honestly (e.g. an EditText with no
     * extractable value to type): [run] stops and the verdict is BLOCKED,
     * never a silent "done".
     */
    private var blockedReason: String? = null

    /**
     * Executes a goal. [onStep] is called with a Bangla progress string that the
     * bubble renders, exactly like the assistant's own captions.
     */
    fun run(goal: String, onStep: (String) -> Unit = {}): String {
        val keywords = extractKeywords(goal)
        val log = StringBuilder()
        var idle = 0

        onStep("লক্ষ্য বুঝে নিচ্ছি")

        for (step in 1..maxSteps) {
            val root = service.rootOrNull()
            val fingerprint = screenFingerprint(root)
            if (root == null) {
                log.appendLine("স্ক্রিন পড়া যায়নি")
                break
            }

            // Are we on a screen we keep coming back to? Then we are stuck.
            val last = history.lastOrNull()
            if (last != null && last.fingerprint == fingerprint) {
                last.attempts++
                if (last.attempts > 2) {
                    val nudged = tryAlternative(root, keywords)
                    if (!nudged) {
                        log.appendLine("একই জায়গায় আটকে গেছি")
                        break
                    }
                    continue
                }
            } else {
                history.addLast(StepMemory(fingerprint, 0))
                if (history.size > 6) history.removeFirst()
            }

            val target = pickTarget(root, keywords)
            if (target == null) {
                // Nothing matched: try scrolling to reveal more, twice, then give up.
                if (idle < 2) {
                    idle++
                    onStep("স্ক্রল করে খুঁজছি")
                    gestures.swipeVertical(down = true)
                    log.appendLine("স্ক্রল করেছি")
                    Thread.sleep(420)
                    continue
                }
                log.appendLine("লক্ষণের সাথে মিলে এমন কিছু পাইনি")
                break
            }

            val label = describe(target) ?: "উপাদান"
            onStep("«$label» চাপছি")

            val before = fingerprint
            val acted = actOn(target, keywords, goal)
            if (blockedReason != null) {
                log.appendLine("আটকে: $blockedReason")
                break
            }
            Thread.sleep(if (acted) 620 else 300)
            val after = screenFingerprint(service.rootOrNull())

            log.appendLine("ধাপ $step: $label — ${if (after != before) "হয়েছে" else "পরিবর্তন হয়নি"}")

            if (after == before) {
                idle++
                if (idle >= 3) {
                    log.appendLine("স্ক্রিন বদলাচ্ছে না, থামছি")
                    break
                }
            } else {
                idle = 0
            }
        }

        SessionHub.update { it.copy(lastTool = "") }
        return verdict(goal, keywords, log.toString())
    }

    // ---------------------------------------------------------------- decision

    /** Keyword hints extracted from the goal, tuned for Bangla + English. */
    private fun extractKeywords(goal: String): List<String> {
        val stop = setOf(
            "করো", "কর", "এবং", "তারপর", "এর", "এই", "ওই", "একটা", "একটি", "আমার", "আমাকে",
            "the", "and", "then", "please", "jimi", "for", "with", "into", "from"
        )
        return goal.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length > 1 && it !in stop }
            .distinct()
            .take(14)
    }

    private fun pickTarget(root: AccessibilityNodeInfo, keywords: List<String>): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        walk(root, 0) { node ->
            val label = describe(node)?.lowercase() ?: return@walk
            var score = 0
            for (k in keywords) {
                if (label.contains(k)) score += 3
                if (label.startsWith(k)) score += 2
            }
            if (score == 0) return@walk
            if (node.isClickable) score += 4
            if (node.isEnabled) score += 1
            if (node.className?.contains("EditText") == true) score += 2
            if (score > bestScore) {
                bestScore = score
                best = node
            }
        }
        return if (bestScore >= 3) best else null
    }

    private fun actOn(node: AccessibilityNodeInfo, keywords: List<String>, goal: String): Boolean {
        return try {
            if (node.className?.contains("EditText") == true || node.isEditable) {
                // Password fields are never typed by Jimi — same policy as
                // VisualCore/ActionMapper (sensitive screens stop the run).
                val variation = node.inputType and InputType.TYPE_MASK_VARIATION
                if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                ) {
                    blockedReason = "এই ঘরটি পাসওয়ার্ডের — পাসওয়ার্ড জিমি নিজে টাইপ করে না, " +
                        "তুমি নিজে লিখে নাও"
                    return false
                }
                // Focus, tap, then type the value recovered from the goal.
                // If no value can be recovered, the step is BLOCKED — the old
                // code tapped the field and returned true without typing
                // anything, which looked like success and was not.
                val value = extractTypeValue(goal)
                if (value.isNullOrBlank()) {
                    blockedReason = "এই ঘরে কী লিখতে হবে বুঝতে পারিনি — «${goal.take(80)}» থেকে " +
                        "মান বের করা যায়নি। কী লিখব সেটা স্পষ্ট করে বলো " +
                        "(যেমন: সার্চ বক্সে «ঢাকা» লিখো)"
                    return false
                }
                // v6 Wave 1: এক-পথের typeText নয় — TypingHelper চেইন
                // (SET_TEXT → clipboard+paste → root/Shizuku), প্রতিটা ধাপে
                // ঘরে লেখা গেল কি না যাচাই করে। ব্যর্থ হলে ঠিক কী আটকেছে
                // সেটাই blockedReason হয় — "পারিনা" নয়।
                val typed = TypingHelper.type(service, value, label = describe(target))
                if (!typed.ok) {
                    blockedReason = typed.detail
                    return false
                }
                true
            } else {
                var n: AccessibilityNodeInfo? = node
                var guard = 0
                while (n != null && guard < 5) {
                    if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                    n = n.parent
                    guard++
                }
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                gestures.tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
            }
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * Recovers the text to type from the goal — e.g. «সার্চ বক্সে "ঢাকা" লিখো»
     * or «নাম ঘরে রাকিব লিখো». Quoted text wins; otherwise the words before
     * the write-verb, minus field words ("সার্চ", "বক্সে", "নাম"…), are the
     * value. Returns null when nothing can be recovered — guessing a value
     * into a form would be worse than stopping.
     */
    private fun extractTypeValue(goal: String): String? {
        Regex("[\"“«']([^\"”»']{1,120})[\"”»']").find(goal)?.let {
            return it.groupValues[1].trim().takeIf { s -> s.isNotEmpty() }
        }
        val verb = Regex("(লিখে দাও|টাইপ করে দাও|টাইপ করো|টাইপ করুন|লিখো|লেখো|লিখুন)")
            .find(goal) ?: return null
        val before = goal.substring(0, verb.range.first).trim()
        if (before.isEmpty()) return null
        val fieldWords = setOf(
            "ঘরে", "বক্সে", "বাক্সে", "ফিল্ডে", "খানায়", "জায়গায়", "এখানে", "ওখানে", "মধ্যে",
            "নাম", "সার্চ", "সার্চে", "খুঁজুন", "খুঁজো", "ইমেইল", "ইউজারনেম", "পাসওয়ার্ড",
            "ঠিকানা", "ফোন", "নম্বর", "নাম্বার", "আমার", "এই", "ওই", "টি", "টা"
        )
        val value = before.split(Regex("[\\s,]+"))
            .filter { it.lowercase() !in fieldWords }
            .joinToString(" ").trim()
        return value.ifBlank { null }
    }

    /** When stuck, try a common escape hatch. */
    private fun tryAlternative(root: AccessibilityNodeInfo, keywords: List<String>): Boolean {
        val candidates = listOf("close", "বন্ধ", "back", "ফিরে", "cancel", "বাতিল", "skip", "পরে")
        for (c in candidates) {
            if (service.tapByText(c)) return true
        }
        // fall back to going back once
        return runCatching { service.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK) }
            .getOrDefault(false)
    }

    // ---------------------------------------------------------------- perception

    private fun screenFingerprint(root: AccessibilityNodeInfo?): Int {
        if (root == null) return 0
        val sb = StringBuilder()
        walk(root, 0) { node ->
            describe(node)?.let { if (sb.length < 600) sb.append(it).append('|') }
        }
        return sb.toString().hashCode()
    }

    private fun walk(node: AccessibilityNodeInfo?, depth: Int, visit: (AccessibilityNodeInfo) -> Unit) {
        if (node == null || depth > 28) return
        try {
            if (node.isVisibleToUser) visit(node)
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1, visit)
        } catch (t: Throwable) {
            // stale subtree
        }
    }

    private fun describe(node: AccessibilityNodeInfo): String? {
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val out = if (text.isNotEmpty()) text else desc
        return out.ifBlank { null }?.take(120)
    }

    // ---------------------------------------------------------------- honesty

    /**
     * Builds the final report — and refuses to claim success it cannot prove.
     *
     * The single most damaging failure mode for an assistant is saying "হয়ে গেছে"
     * when nothing happened. So the verdict is derived from evidence only:
     *  • did any step actually change the screen?
     *  • is the goal's own vocabulary now visible on screen?
     *  • did we bail out (stuck / not found / unreadable screen)?
     *
     * If the evidence is missing, the report says so in plain Bangla and tells the
     * user exactly what is left, instead of a cheerful lie.
     */
    private fun verdict(goal: String, keywords: List<String>, log: String): String {
        val changed = log.contains("— হয়েছে")
        val stuck = log.contains("আটকে গেছি") ||
            log.contains("পাইনি") ||
            log.contains("থামছি") ||
            log.contains("পড়া যায়নি")
        // A step that stopped because it honestly could not proceed (e.g. an
        // EditText with no recoverable value) is BLOCKED, not FAILED.
        val blocked = log.contains("আটকে:")

        val screen = runCatching { service.dumpScreen().lowercase() }.getOrDefault("")
        val visible = keywords.filter { it.isNotBlank() && screen.contains(it.lowercase()) }
        val proven = changed && visible.isNotEmpty() && !stuck

        val head = when {
            blocked -> "আটকে: " + (log.lineSequence().firstOrNull { it.startsWith("আটকে:") }
                ?.removePrefix("আটকে:")?.trim() ?: "এই ধাপে কী করতে হবে বুঝতে পারিনি")
            proven -> "সফল: কাজটা সত্যিই হয়েছে — স্ক্রিনে মিল পাওয়া গেছে: ${visible.take(4).joinToString(", ")}"
            changed && !stuck -> "আংশিক: কিছু ধাপ হয়েছে, কিন্তু শেষ ফল স্ক্রিনে নিশ্চিত করতে পারিনি। " +
                "«শেষ» বলছি না — বাকিটা তোমাকে দেখাতে হবে বা আরেকবার চেষ্টা করতে বলো।"
            stuck -> "ব্যর্থ: শেষ হয়নি — মাঝপথে আটকে গেছি। যা করেছি তার রিপোর্ট নিচে।"
            else -> "ব্যর্থ: কিছুই হয়নি — কোনো ধাপে স্ক্রিন বদলায়নি। মিথ্যা বলব না।"
        }

        val next = if (!proven && !blocked) {
            val missing = keywords.filter { it.isNotBlank() && !screen.contains(it.lowercase()) }.take(5)
            if (missing.isEmpty()) "\nআরও যাচাই দরকার।"
            else "\nস্ক্রিনে এখনো নেই: ${missing.joinToString(", ")}"
        } else ""

        return "$head$next\n\nঅটোপাইলট রিপোর্ট:\n$log"
    }
}
