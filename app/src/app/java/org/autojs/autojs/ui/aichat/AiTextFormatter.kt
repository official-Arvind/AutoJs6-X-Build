package org.autojs.autojs.ui.aichat

import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AiTextFormatter {

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    fun formatTime(ts: Long): String = runCatching { timeFormat.format(Date(ts)) }.getOrDefault("")

    fun formatMarkdown(raw: String): CharSequence {
        val sb = SpannableStringBuilder()
        val lines = raw.replace("\r\n", "\n").split("\n")
        var inCodeBlock = false

        for ((idx, rawLine) in lines.withIndex()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```")) {
                inCodeBlock = !inCodeBlock
                continue
            }
            if (sb.isNotEmpty() && idx > 0) sb.append("\n")

            if (inCodeBlock) {
                val start = sb.length
                sb.append(rawLine)
                sb.setSpan(TypefaceSpan("monospace"), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(BackgroundColorSpan(Color.parseColor("#1A808080")), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                continue
            }

            var line = rawLine
            var isHeading = false
            when {
                line.startsWith("### ") -> { line = line.removePrefix("### "); isHeading = true }
                line.startsWith("## ") -> { line = line.removePrefix("## "); isHeading = true }
                line.startsWith("# ") -> { line = line.removePrefix("# "); isHeading = true }
                line.trimStart().startsWith("- ") -> {
                    val indent = line.takeWhile { it == ' ' }
                    line = indent + "• " + line.trimStart().removePrefix("- ")
                }
                line.trimStart().startsWith("* ") -> {
                    val indent = line.takeWhile { it == ' ' }
                    line = indent + "• " + line.trimStart().removePrefix("* ")
                }
            }

            val lineStart = sb.length
            appendInlineMarkdown(sb, line)
            if (isHeading && sb.length > lineStart) {
                sb.setSpan(StyleSpan(Typeface.BOLD), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return sb
    }

    private fun appendInlineMarkdown(sb: SpannableStringBuilder, text: String) {
        var i = 0
        val n = text.length
        while (i < n) {
            // Inline code `...`
            if (text[i] == '`') {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    val start = sb.length
                    sb.append(text.substring(i + 1, end))
                    sb.setSpan(TypefaceSpan("monospace"), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(BackgroundColorSpan(Color.parseColor("#24808080")), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }
            // Bold **...**
            if (i + 1 < n && text[i] == '*' && text[i + 1] == '*') {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    val start = sb.length
                    sb.append(text.substring(i + 2, end))
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }
            sb.append(text[i])
            i++
        }
    }
}
