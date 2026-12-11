package com.rescuesos

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.json.JSONObject

object LegalLibrary {
    data class Item(
        val law: String,
        val section: String,
        val explanation: String,
        val source: String,
        val sourceUrl: String,
        val sourceDate: String,
        val confidence: String
    )

    data class LegalInfo(
        val message: String?,
        val items: List<Item>
    )

    data class Step(val title: String, val description: String)

    private var kb: List<JSONObject>? = null

    private val caseTypeTags = mapOf(
        "sexual_harassment" to listOf("POSH_Act", "sexual_harassment"),
        "workplace_bullying" to listOf("workplace_bullying"),
        "discrimination" to listOf("discrimination"),
        "retaliation" to listOf("workplace_bullying", "discrimination"),
        "general_conflict" to listOf("general_conflict")
    )

    fun topicsFrom(blob: String, groqTopics: List<String> = emptyList()): List<String> {
        val tags = linkedSetOf<String>()
        groqTopics.forEach { if (it.isNotBlank()) tags.add(it) }
        val q = blob.lowercase()
        if (listOf(
                "posh", "sexual", "unwelcome", "internal committee", "internal complaints",
                "pornograph", "inappropriat", "touch", "harass"
            ).any { q.contains(it) }
        ) {
            tags.add("POSH_Act")
            tags.add("sexual_harassment")
        }
        if (listOf("bully", "overtime", "unpaid", "intimidat", "terminat", "hr ").any { q.contains(it) }) {
            tags.add("workplace_bullying")
        }
        if (q.contains("discriminat")) tags.add("discrimination")
        if (tags.isEmpty()) {
            tags.add("POSH_Act")
            tags.add("workplace_bullying")
        }
        return tags.toList()
    }

    fun retrieve(context: Context, topics: List<String>, caseType: String? = null): LegalInfo {
        val wanted = linkedSetOf<String>()
        topics.forEach { wanted.add(it) }
        caseTypeTags[caseType].orEmpty().forEach { wanted.add(it) }
        val entries = load(context)
        val scored = entries.map { entry ->
            val tags = entry.optJSONArray("topic_tags")
            var overlap = 0
            if (tags != null) {
                for (i in 0 until tags.length()) {
                    if (wanted.contains(tags.optString(i))) overlap += 1
                }
            }
            entry to overlap
        }.filter { it.second > 0 }.sortedByDescending { it.second }

        val high = scored.filter { it.first.optString("confidence") == "high" }
        val picked = if (high.isNotEmpty()) high.take(4) else scored.take(2)
        val items = picked.map { (entry, _) ->
            Item(
                law = entry.optString("law"),
                section = entry.optString("section"),
                explanation = entry.optString("plain_language_summary"),
                source = entry.optString("source_title"),
                sourceUrl = entry.optString("source_url"),
                sourceDate = entry.optString("source_date"),
                confidence = entry.optString("confidence")
            )
        }
        val message = when {
            items.isEmpty() ->
                "I don't have a confident, sourced answer for this specific question in my current legal knowledge base, so I don't want to guess. A labour lawyer or your nearest legal aid service would be able to give you a reliable answer here."
            items.any { it.confidence != "high" } && items.none { it.confidence == "high" } ->
                "I can share a general orientation note, but I don't have a confident, section-level answer for this — please treat it as a starting point, not a final answer."
            else -> null
        }
        return LegalInfo(message, items)
    }

    fun defaultPlan(): List<Step> = listOf(
        Step(
            "Write down what happened",
            "Note dates, what was said or done, and who was around, while it's fresh — this can help later even if you're not sure you'll act on it."
        ),
        Step(
            "Identify one person you trust",
            "That could be a friend, family member, or colleague — someone you can talk this through with outside the situation."
        ),
        Step(
            "Look into your options when you're ready",
            "That might include your organisation's HR or Internal Committee, or speaking with a lawyer — no need to decide anything right now."
        )
    )

    fun fillLegal(host: LinearLayout, info: LegalInfo?) {
        host.removeAllViews()
        val context = host.context
        val density = context.resources.displayMetrics.density
        if (info == null) {
            host.addView(quiet(context, context.getString(R.string.legal_empty)))
            return
        }
        host.addView(lede(context, context.getString(R.string.legal_lede)))
        if (!info.message.isNullOrBlank()) {
            host.addView(note(context, info.message, density))
        }
        info.items.forEachIndexed { index, item ->
            if (index > 0) host.addView(rule(context, density))
            host.addView(strong(context, item.law, 16f))
            if (item.section.isNotBlank() && item.section != "n/a") {
                val section = TextView(context)
                section.text = item.section
                section.setTextColor(ContextCompat.getColor(context, R.color.chat_clay))
                section.textSize = 13f
                section.setTypeface(section.typeface, Typeface.BOLD)
                host.addView(section)
            }
            val expl = TextView(context)
            expl.text = item.explanation
            expl.setTextColor(ContextCompat.getColor(context, R.color.chat_ink))
            expl.textSize = 14.5f
            expl.setLineSpacing(0f, 1.15f)
            expl.setPadding(0, (8 * density).toInt(), 0, (6 * density).toInt())
            host.addView(expl)
            val source = TextView(context)
            val dateBit = if (item.sourceDate.isNotBlank() && item.sourceDate != "null") " · ${item.sourceDate}" else ""
            source.text = "Source: ${item.source}$dateBit"
            source.setTextColor(ContextCompat.getColor(context, R.color.chat_quiet))
            source.textSize = 12.5f
            if (item.sourceUrl.isNotBlank() && item.sourceUrl != "null") {
                source.setTextColor(ContextCompat.getColor(context, R.color.chat_sage_deep))
                source.setOnClickListener {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.sourceUrl)))
                    } catch (_: Exception) {
                    }
                }
            }
            host.addView(source)
        }
        val disc = TextView(context)
        disc.text = context.getString(R.string.legal_disclaimer)
        disc.setTextColor(ContextCompat.getColor(context, R.color.chat_quiet))
        disc.textSize = 12.5f
        disc.setLineSpacing(0f, 1.15f)
        disc.setPadding(0, (16 * density).toInt(), 0, 0)
        host.addView(disc)
    }

    fun fillPlan(host: LinearLayout, steps: List<Step>) {
        host.removeAllViews()
        val context = host.context
        val density = context.resources.displayMetrics.density
        if (steps.isEmpty()) {
            host.addView(quiet(context, context.getString(R.string.plan_empty)))
            return
        }
        host.addView(lede(context, context.getString(R.string.plan_lede)))
        steps.forEachIndexed { index, step ->
            if (index > 0) host.addView(rule(context, density))
            host.addView(strong(context, step.title, 16f))
            val body = TextView(context)
            body.text = step.description
            body.setTextColor(ContextCompat.getColor(context, R.color.chat_ink))
            body.textSize = 14.5f
            body.setLineSpacing(0f, 1.15f)
            body.setPadding(0, (6 * density).toInt(), 0, (8 * density).toInt())
            host.addView(body)
        }
    }

    private fun load(context: Context): List<JSONObject> {
        kb?.let { return it }
        val raw = context.assets.open("legal_knowledge.json").bufferedReader().readText()
        val arr = JSONObject(raw).optJSONArray("entries")
        val list = mutableListOf<JSONObject>()
        if (arr != null) {
            for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
        }
        kb = list
        return list
    }

    private fun lede(context: Context, text: String): TextView {
        val view = TextView(context)
        view.text = text.uppercase()
        view.setTextColor(ContextCompat.getColor(context, R.color.chat_clay))
        view.textSize = 13f
        view.setTypeface(view.typeface, Typeface.BOLD)
        val density = context.resources.displayMetrics.density
        view.setPadding(0, 0, 0, (12 * density).toInt())
        return view
    }

    private fun quiet(context: Context, text: String): TextView {
        val view = TextView(context)
        view.text = text
        view.setTextColor(ContextCompat.getColor(context, R.color.chat_quiet))
        view.textSize = 14f
        view.setLineSpacing(0f, 1.2f)
        return view
    }

    private fun note(context: Context, text: String, density: Float): TextView {
        val view = TextView(context)
        view.text = text
        view.setTextColor(ContextCompat.getColor(context, R.color.chat_ink))
        view.textSize = 14.5f
        view.setLineSpacing(0f, 1.15f)
        view.setBackgroundResource(R.drawable.bg_chat_banner)
        val pad = (12 * density).toInt()
        view.setPadding(pad, pad, pad, pad)
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        params.bottomMargin = (14 * density).toInt()
        view.layoutParams = params
        return view
    }

    private fun strong(context: Context, text: String, size: Float): TextView {
        val view = TextView(context)
        view.text = text
        view.setTextColor(ContextCompat.getColor(context, R.color.chat_ink))
        view.textSize = size
        view.setTypeface(view.typeface, Typeface.BOLD)
        return view
    }

    private fun rule(context: Context, density: Float): View {
        val view = View(context)
        view.setBackgroundColor(ContextCompat.getColor(context, R.color.chat_line))
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (1 * density).toInt()
        )
        params.topMargin = (14 * density).toInt()
        params.bottomMargin = (14 * density).toInt()
        view.layoutParams = params
        return view
    }
}
