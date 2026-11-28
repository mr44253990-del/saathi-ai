package com.saathi.ai.access

import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo

/**
 * v6 Wave 1 — নির্ভরযোগ্য টাইপিং চেইন।
 *
 * Root cause: এতদিন টাইপিং একটাই পথে নির্ভর করত — ফোকাসড ঘরে
 * `ACTION_SET_TEXT` ([JimiAccessibilityService.typeText])। যে ঘর IME
 * ইনজেকশন ব্লক করে (ব্যাংকিং অ্যাপ, কিছু WebView ফর্ম, সিকিওর ফিল্ড),
 * সেখানে সেটা নীরবে false ফিরত, আর কলার "হয়নি" ছাড়া আর কিছু জানত
 * না — কোন ঘর, কোন অনুমতি, কোন ধাপ আটকাল, কিছুই না। `fillField`-এ
 * রুট/পেস্ট ফলব্যাক ছিল, কিন্তু যাচাই ছাড়া: রুট `input text` সফল
 * বললেও ঘরে আসলেই লেখা গেছে কি না কেউ দেখত না।
 *
 * চেইন (প্রতিটা ধাপে যাচাই — ঘরে লেখা গেল কি না পড়ে দেখা হয়):
 *   (ক) [AccessibilityNodeInfo.ACTION_SET_TEXT] — ফোকাসড/লেবেল-মেলা
 *       এডিটেবল ঘরে সরাসরি সেট করা।
 *   (খ) না হলে focus + clipboard + paste — [AccessibilityNodeInfo.ACTION_PASTE],
 *       না খুললে long-press → "Paste"/"পেস্ট" মেনু।
 *   (গ) না হলে root/Shizuku `input text` (স্পেস `%s`-এ এস্কেপ করা —
 *       খেয়াল করো: [RootBridge.inputText] নিজে স্পেস এস্কেপ করে না,
 *       তাই এখানেই করা হয়, নইলে শুধু প্রথম শব্দ টাইপ হতো)।
 *
 * সব ব্যর্থ হলে "পারিনা" নয় — ঠিক কী আটকেছে (কোন অনুমতি/কোন ঘর
 * পাওয়া যায়নি/কোন ধাপে থেমেছে) বাংলায় ফেরে, সঙ্গে ঘরটা ট্যাপ করে
 * দিতে বলা হয়। পাসওয়ার্ডের ঘরে কখনো টাইপ করা হয় না।
 */
object TypingHelper {

    data class Result(val ok: Boolean, val method: String, val detail: String) {
        fun toBangla(label: String?): String = if (ok) {
            "ফিল্ডে লিখেছি ($method)${if (label.isNullOrBlank()) "" else " — «$label»"}"
        } else {
            detail
        }
    }

    /**
     * [label] মেলা ঘরে (খালি থাকলে ফোকাসড/প্রথম এডিটেবল ঘরে) [text] লেখে।
     * ঘর ট্যাপ করে ফোকাস করাও এই ফাংশনের ভেতরেই হয় — কলারকে আলাদা
     * করে ট্যাপ করতে হয় না।
     */
    fun type(service: JimiAccessibilityService, text: String, label: String? = null): Result {
        if (text.isBlank()) return Result(false, "", "কী লিখবে সেটা বলো — লেখাটা খালি")
        val a11yOff = Result(
            false, "",
            "টাইপ করা গেল না — Accessibility বন্ধ আছে। " +
                "সেটিংস → Accessibility → Downloaded services → Jimi চালু করো, " +
                "তারপর আবার বলো।"
        )
        val root = service.rootOrNull() ?: return a11yOff

        val node = findField(root, label)
            ?: return Result(
                false, "",
                if (label.isNullOrBlank()) {
                    "স্ক্রিনে কোনো লেখার ঘর পাওয়া যায়নি — ঘরটা একবার ট্যাপ করে দাও, " +
                        "তারপর আবার বলো কী লিখব।"
                } else {
                    "«$label» নামের ঘর স্ক্রিনে পাওয়া যায়নি। screen_look বা read_screen " +
                        "দিয়ে দেখে ঠিক লেবেল বলো, অথবা ঘরটা একবার ট্যাপ করে দাও।"
                }
            )
        if (isPassword(node)) {
            return Result(
                false, "",
                "এই ঘরটি পাসওয়ার্ডের — পাসওয়ার্ড জিমি নিজে টাইপ করে না, তুমি নিজে লিখে নাও।"
            )
        }

        // ---- (ক) ACTION_SET_TEXT
        focus(service, node)
        if (setText(node, text) && verify(service, text, label)) {
            return Result(true, "অ্যাক্সেসিবিলিটি টাইপ", "ঘরে লেখা গেছে (অ্যাক্সেসিবিলিটি টাইপ)")
        }

        // ---- (খ) clipboard + paste
        val pasted = pasteInto(service, text, label)
        if (pasted.ok) return pasted

        // ---- (গ) root / Shizuku input text
        val privileged = privilegedInput(service, text)
        if (privileged.ok && verify(service, text, label)) {
            return Result(
                true, "রুট/Shizuku ইনপুট",
                "ফিল্ডে লিখেছি (রুট/Shizuku ইনপুট দিয়ে) — সাধারণ টাইপিং আর পেস্ট দুটোই ব্লক ছিল"
            )
        }
        if (privileged.ok) {
            return Result(
                false, "",
                "রুট/Shizuku দিয়ে ইনপুট পাঠিয়েছি, কিন্তু ঘরে লেখা দেখা যাচ্ছে না — " +
                    "হয়তো ঘরটি ফোকাস হারিয়েছে। ঘরটা একবার ট্যাপ করে দাও, তারপর আবার বলো।"
            )
        }

        // ---- সব ব্যর্থ: ঠিক কী আটকেছে
        val blockers = mutableListOf<String>()
        blockers += "অ্যাক্সেসিবিলিটি টাইপ (ACTION_SET_TEXT) নেয়নি"
        blockers += "পেস্ট মেনুও খোলেনি"
        if (!RootBridge.available()) blockers += "রুট নেই"
        if (!shizukuUsable(service)) blockers += "Shizuku সংযুক্ত নয়"
        return Result(
            false, "",
            "এই ঘরে লেখা গেল না — " + blockers.joinToString(", ") + "। " +
                "ঘরটা একবার ট্যাপ করে দাও, তারপর আবার বলো কী লিখব; " +
                "তাও না হলে ক্লিপবোর্ডে লেখা রেখেছি, তুমি চেপে ধরে Paste চাপো।"
        )
    }

    /** ফোকাসড ঘরে লেখে (screen_type-এর পথ — লেবেল নেই)। */
    fun typeIntoFocused(service: JimiAccessibilityService, text: String): Result =
        type(service, text, label = null)

    /**
     * ক্লিপবোর্ডের লেখা [label] মেলা ঘরে বসায়। [text] দিলে সেটাই
     * ক্লিপবোর্ডে রেখে পেস্ট করা হয় (fillField-এর ভেতরের পথ)।
     */
    fun paste(
        service: JimiAccessibilityService,
        label: String? = null,
        text: String? = null
    ): Result {
        val clipText = text ?: service.clipboardText()
        if (clipText.isBlank()) {
            return Result(
                false, "",
                "পেস্ট করা গেল না — ক্লিপবোর্ড খালি। আগে লেখাটা কপি করো, " +
                    "তারপর আবার বলো।"
            )
        }
        return pasteInto(service, clipText, label)
    }

    // ------------------------------------------------------------------ chain

    private fun pasteInto(
        service: JimiAccessibilityService,
        text: String,
        label: String?
    ): Result {
        val root = service.rootOrNull()
            ?: return Result(false, "", "টাইপ করা গেল না — Accessibility বন্ধ আছে।")
        val node = findField(root, label)
            ?: return Result(
                false, "",
                if (label.isNullOrBlank()) "স্ক্রিনে কোনো লেখার ঘর পাওয়া যায়নি — ঘরটা একবার ট্যাপ করে দাও।"
                else "«$label» নামের ঘর স্ক্রিনে পাওয়া যায়নি — ঘরটা একবার ট্যাপ করে দাও।"
            )
        if (isPassword(node)) {
            return Result(false, "", "এই ঘরটি পাসওয়ার্ডের — পাসওয়ার্ড জিমি নিজে টাইপ/পেস্ট করে না।")
        }
        if (!service.copyToClipboard(text)) {
            return Result(false, "", "ক্লিপবোর্ডে লেখা রাখা গেল না — তাই পেস্টও হবে না।")
        }
        focus(service, node)
        // সরাসরি ACTION_PASTE — মেনু খোলার দরকার নেই।
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }
        Thread.sleep(350)
        if (verify(service, text, label)) {
            return Result(true, "পেস্ট (ACTION_PASTE)", "পেস্ট করে বসিয়েছি")
        }
        // মেনু পথ: long-press → Paste/পেস্ট চাপা।
        val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
        service.gestures.longPress(bounds.centerX().toFloat(), bounds.centerY().toFloat(), 720)
        Thread.sleep(700)
        val tapped = service.tapByText("Paste") || service.tapByText("পেস্ট") ||
            service.tapByText("Paste as plain text")
        Thread.sleep(350)
        if (tapped && verify(service, text, label)) {
            return Result(true, "পেস্ট (মেনু)", "পেস্ট মেনু থেকে বসিয়েছি")
        }
        return Result(
            false, "",
            if (tapped) "পেস্ট চেপেছি, কিন্তু ঘরে লেখা দেখা যাচ্ছে না — ঘরটা একবার ট্যাপ করে দাও, তারপর আবার বলো।"
            else "পেস্ট মেনু খোলেনি (ACTION_PASTE-ও নেয়নি) — লেখাটা ক্লিপবোর্ডে আছে, " +
                "তুমি ঘরটা চেপে ধরে Paste চাপো।"
        )
    }

    private fun privilegedInput(service: JimiAccessibilityService, text: String): Result {
        // `input text` স্পেসকে %s হিসেবে চায় — সরাসরি স্পেস দিলে শুধু
        // প্রথম শব্দ যেত। RootBridge.inputText নিজে এটা করে না, তাই এখানে।
        val safe = text.replace("'", "").replace(" ", "%s")
        if (RootBridge.available()) {
            val r = RootBridge.inputText(safe)
            return Result(r.ok, "root", if (r.ok) "রুট ইনপুট পাঠানো হয়েছে" else "রুট ইনপুট ব্যর্থ: ${r.err.take(120)}")
        }
        if (shizukuUsable(service)) {
            val r = ShizukuBridge.exec("input text '$safe'")
            return Result(r.ok, "shizuku", if (r.ok) "Shizuku ইনপুট পাঠানো হয়েছে" else "Shizuku ইনপুট ব্যর্থ: ${r.err.take(120)}")
        }
        return Result(false, "", "রুটও নেই, Shizuku-ও সংযুক্ত নয় — প্রিভিলেজড ইনপুটের পথ নেই")
    }

    // ---------------------------------------------------------------- verify

    /**
     * ঘরে আসলেই লেখা গেল কি না — নতুন root নিয়ে এডিটেবল ঘরের লেখা পড়ে
     * মেলানো হয়। পাসওয়ার্ড ঘরে লেখা মাস্কড থাকে বলে সেখানে যাচাই হয় না
     * (আর পাসওয়ার্ড ঘরে টাইপ করিই না)।
     */
    private fun verify(service: JimiAccessibilityService, expected: String, label: String?): Boolean {
        val root = service.rootOrNull() ?: return false
        val node = findField(root, label) ?: return false
        if (isPassword(node)) return false
        val got = runCatching { node.text?.toString().orEmpty() }.getOrDefault("")
        if (got.isBlank()) return false
        // পুরো লেখা মিলতে হবে (লম্বা লেখায় প্রথম ২০ অক্ষর মিললেও চলবে —
        // কিছু ঘর লেখা ছেঁটে দেয়)। আংশিক মিল (যেমন শুধু "ঢা") গোনা হয় না।
        return got.contains(expected) ||
            (expected.length > 20 && got.contains(expected.take(20)))
    }

    // ---------------------------------------------------------------- find

    private fun focus(service: JimiAccessibilityService, node: AccessibilityNodeInfo) {
        runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        Thread.sleep(260)
        runCatching {
            val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            service.gestures.tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        }
        Thread.sleep(260)
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        return try {
            val args = Bundle()
            args.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
            )
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (t: Throwable) {
            false
        }
    }

    private fun isPassword(node: AccessibilityNodeInfo): Boolean {
        val variation = node.inputType and InputType.TYPE_MASK_VARIATION
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    }

    private fun shizukuUsable(service: JimiAccessibilityService): Boolean {
        return try {
            ShizukuBridge.attach(service)
            val st = ShizukuBridge.state(service)
            st == ShizukuBridge.State.READY_ADB || st == ShizukuBridge.State.READY_ROOT
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * লেবেল মেলা ঘর খোঁজে (টেক্সট/contentDescription-এ লেবেল থাকা,
     * এডিটেবল ঘর অগ্রাধিকার)। লেবেল না থাকলে ফোকাসড ইনপুট, তারপর
     * প্রথম দৃশ্যমান এডিটেবল ঘর।
     */
    private fun findField(root: AccessibilityNodeInfo, label: String?): AccessibilityNodeInfo? {
        if (!label.isNullOrBlank()) {
            var best: AccessibilityNodeInfo? = null
            walk(root, 0) { node ->
                val hay = ((node.text?.toString().orEmpty()) + " " +
                    (node.contentDescription?.toString().orEmpty())).lowercase()
                if (hay.contains(label.lowercase())) {
                    if (node.isEditable && node.isVisibleToUser) best = node
                    else if (best == null && node.isVisibleToUser) best = node
                }
            }
            if (best != null) return best
            // লেবেল মিলল না — হয়তো ঘরটা প্লেসহোল্ডার ছাড়া; ফোকাসড/প্রথম
            // এডিটেবলে ফিরে যাওয়া নয়, ভুল ঘরে লেখার চেয়ে "পাওয়া যায়নি"
            // বলা ভালো।
            return null
        }
        val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (focused != null && focused.isEditable) return focused
        var editable: AccessibilityNodeInfo? = null
        walk(root, 0) { node ->
            if (editable == null && node.isEditable && node.isVisibleToUser) editable = node
        }
        return editable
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
}
