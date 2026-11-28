package com.saathi.ai.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Everything Jimi remembers, in one place.
 *
 * Three kinds of memory:
 *  • **facts** — "আমার বাসা সাভারে", saved by the `remember` tool
 *  • **preferences** — theme, voice, language, habits
 *  • **reminders** — medicine / tasks with a time, shown on the Memory page
 *
 * The old implementation was a single newline-joined string, which made it
 * impossible to show, edit or delete individual memories. This is a small JSON
 * store with an id + timestamp per entry.
 *
 * Separation rule (v6 Wave 3): this store lives in its own SharedPreferences
 * ("jimi_memory"), apart from chat history ("jimi_chats" in [ChatStore]).
 * A new chat only empties history — it never touches saved memory. Memory
 * reaches the model once per session, at session start, through
 * [SecurePrefs.buildSystemPrompt] → [promptBlock]; mid-chat the model uses
 * the `recall` / `memory_search` tools instead, never a re-injection per turn.
 */
class MemoryStore(context: Context) {

    private val prefs = context.getSharedPreferences("jimi_memory", Context.MODE_PRIVATE)

    data class Entry(
        val id: String,
        val key: String,
        val value: String,
        val createdAt: Long,
        val kind: String = "fact",
        /** Old values this key used to hold, newest last — superseded, never deleted. */
        val history: List<String> = emptyList()
    )

    companion object {
        private const val KEY_FACTS = "facts"
        private const val KEY_REMINDERS = "reminders"
        /** How many facts at most reach the model prompt (relevance-filtered). */
        const val MAX_PROMPT_FACTS = 15
        /** How many superseded values one key keeps. */
        private const val MAX_HISTORY = 10
    }

    // ---------------------------------------------------------------- facts

    fun all(): List<Entry> {
        val raw = prefs.getString(KEY_FACTS, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Entry(
                    id = o.optString("id"),
                    key = o.optString("key"),
                    value = o.optString("value"),
                    createdAt = o.optLong("ts"),
                    kind = o.optString("kind", "fact"),
                    // Old JSON has no "history" — default keeps it readable.
                    history = o.optJSONArray("history")?.let { h ->
                        (0 until h.length()).map { h.optString(it) }
                    } ?: emptyList()
                )
            }
        }.getOrDefault(emptyList())
    }

    fun remember(key: String, value: String, kind: String = "fact"): Entry {
        val list = all().toMutableList()
        // Same key replaces the old value — but the old one moves into history
        // instead of vanishing, so a correction can always be traced back.
        val old = list.firstOrNull { it.key.equals(key, ignoreCase = true) }
        list.removeAll { it.key.equals(key, ignoreCase = true) }
        val history = if (old == null) emptyList() else {
            (old.history + "${old.value} (${humanDate(old.createdAt)})").takeLast(MAX_HISTORY)
        }
        val entry = Entry(
            id = System.currentTimeMillis().toString(36) + (0..999).random(),
            key = key.trim().take(60),
            value = value.trim().take(400),
            createdAt = System.currentTimeMillis(),
            kind = kind,
            history = history
        )
        list.add(entry)
        save(list)
        return entry
    }

    /** Saved places (kind="location") — see LocationTools for the writer. */
    fun locations(): List<Entry> = all().filter { it.kind == "location" }

    fun forget(id: String) {
        save(all().filterNot { it.id == id })
    }

    fun forgetAll() {
        prefs.edit().remove(KEY_FACTS).apply()
    }

    private fun save(list: List<Entry>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("key", it.key)
                    .put("value", it.value)
                    .put("ts", it.createdAt)
                    .put("kind", it.kind)
                    .put("history", JSONArray(it.history))
            )
        }
        prefs.edit().putString(KEY_FACTS, arr.toString()).apply()
    }

    /**
     * Prompt block handed to the model at session start — relevance-filtered,
     * at most [maxFacts] facts, never the whole notebook.
     *
     *  • [query] given: only facts matching it (same substring scoring as
     *    MemorySearch — exact phrase, then word overlap), best first; the rest
     *    are left out for `recall` / `memory_search`.
     *  • [query] null/blank (the session-start call from
     *    [SecurePrefs.buildSystemPrompt]): the most recent facts, but the
     *    newest preferences and saved places are always kept in — they are
     *    durable (নাম/পছন্দ/ঠিকানা) and must not be crowded out by a run of
     *    recent one-off facts. Each line carries its kind ([fact] / পছন্দ /
     *    জায়গা / শেখা) so the model can weigh it.
     * No-arg callers keep the old behaviour (recent 15, kind-balanced).
     *
     * Called once per session, never per turn — mid-chat memory comes from
     * the `recall` tool, not from re-injecting this block.
     */
    fun promptBlock(query: String? = null, maxFacts: Int = MAX_PROMPT_FACTS): String {
        val facts = all()
        if (facts.isEmpty()) return ""
        val picked = if (query.isNullOrBlank()) {
            // Durable kinds first (newest of each), then the most recent rest.
            val durable = (facts.filter { it.kind == "preference" }
                .sortedByDescending { it.createdAt }.take(3) +
                facts.filter { it.kind == "location" }
                    .sortedByDescending { it.createdAt }.take(3))
            val recent = facts.sortedByDescending { it.createdAt }
            (durable + recent).distinctBy { it.id }.take(maxFacts)
        } else {
            val q = query.trim().lowercase()
            val words = q.split(Regex("[\\s,।;?]+")).filter { it.length > 2 }.toSet()
            facts.map { e ->
                val hay = "${e.key} ${e.value}".lowercase()
                var s = 0
                if (hay.contains(q)) s += 8
                words.forEach { if (hay.contains(it)) s += 2 }
                e to s
            }.filter { it.second > 0 }
                .sortedWith(
                    compareByDescending<Pair<Entry, Int>> { it.second }
                        .thenByDescending { it.first.createdAt }
                )
                .map { it.first }
                .take(maxFacts)
        }
        if (picked.isEmpty()) return ""
        val lines = picked.joinToString("\n") { "• [${kindLabel(it.kind)}] ${it.key}: ${it.value}" }
        return "\n\nব্যবহারকারীর সম্পর্কে যা তুমি আগে মনে রেখেছ:\n$lines"
    }

    /** Bengali kind tag shown in the prompt block and on the Memory screen. */
    fun kindLabel(kind: String): String = when (kind) {
        "preference" -> "পছন্দ"
        "location" -> "জায়গা"
        "learned" -> "শেখা"
        else -> "তথ্য"
    }

    /**
     * Write-back from a finished task (TaskEngine calls this only on DONE).
     *
     * Only lines the report explicitly marks with "শেখা:" are saved — nothing
     * else from a task is smuggled into memory. Each becomes a kind="learned"
     * fact; lines mentioning passwords, OTPs, card numbers or PINs are skipped.
     * Returns a Bangla summary, or "" when there was nothing safe to learn.
     */
    fun learnFromTask(title: String, report: String): String {
        val lines = report.lines()
            .map { it.trim() }
            .filter { it.startsWith("শেখা:") }
            .map { it.removePrefix("শেখা:").trim() }
            .filter { it.length > 3 }
            .filterNot { l ->
                val low = l.lowercase()
                listOf("পাসওয়ার্ড", "password", "otp", "ওটিপি", "কার্ড নম্বর", "card number", "cvv", "পিন নম্বর")
                    .any { low.contains(it) }
            }
            .distinct()
        if (lines.isEmpty()) return ""
        var saved = 0
        lines.forEach { line ->
            if (all().any { it.value.equals(line, ignoreCase = true) }) return@forEach
            remember(key = "শেখা: ${line.take(50)}", value = line, kind = "learned")
            saved++
        }
        return if (saved > 0) "টাস্ক থেকে শেখা সেভ হয়েছে: $saved টি («${title.take(40)}»)" else ""
    }

    // ---------------------------------------------------------------- reminders

    data class Reminder(val id: String, val text: String, val time: String, val createdAt: Long)

    fun reminders(): List<Reminder> {
        val raw = prefs.getString(KEY_REMINDERS, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Reminder(
                    o.optString("id"),
                    o.optString("text"),
                    o.optString("time"),
                    o.optLong("ts")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun addReminder(text: String, time: String) {
        val list = reminders().toMutableList()
        list.add(
            Reminder(
                System.currentTimeMillis().toString(36),
                text.trim().take(120),
                time.trim().take(30),
                System.currentTimeMillis()
            )
        )
        saveReminders(list)
    }

    fun removeReminder(id: String) {
        saveReminders(reminders().filterNot { it.id == id })
    }

    private fun saveReminders(list: List<Reminder>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id).put("text", it.text)
                    .put("time", it.time).put("ts", it.createdAt)
            )
        }
        prefs.edit().putString(KEY_REMINDERS, arr.toString()).apply()
    }

    // ---------------------------------------------------------------- niceties

    fun humanDate(ts: Long): String =
        SimpleDateFormat("d MMM, hh:mm a", Locale("bn", "BD")).format(Date(ts))

    fun count(): Int = all().size + reminders().size
}
