package com.starrim.andriodhajimi.feature.rumi

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ParsedKindleClipping(
    val bookTitle: String,
    val quoteText: String,
)

/**
 * KPW6 (Kindle Paperwhite 6) lightweight integration:
 * 1. Outbound: formats a note/idea into clean serif-readable HTML and invokes system email /
 *    Send-to-Kindle share intent pre-addressed to the user's encrypted Send-to-Kindle address.
 * 2. Inbound: parses standard Kindle `My Clippings.txt` exports into deduplicated excerpts.
 */
object KindleHelper {

    fun buildSendToKindleHtml(
        title: String,
        body: String,
        createdAtMillis: Long = System.currentTimeMillis(),
    ): String {
        val safeTitle = escapeHtml(title.ifBlank { "Hajimi 睡前阅读" })
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(createdAtMillis))
        val paragraphs = body.trim()
            .split('\n')
            .filter { it.isNotBlank() }
            .joinToString("\n") { line -> "<p>${escapeHtml(line.trim())}</p>" }

        return """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <title>$safeTitle</title>
              <style>
                body { font-family: serif; line-height: 1.75; margin: 1.5em; color: #1f1f1f; }
                h1 { font-size: 1.35em; margin-bottom: 0.3em; }
                .meta { font-size: 0.85em; color: #666; margin-bottom: 1.2em; }
                p { margin: 0.8em 0; text-indent: 0; }
              </style>
            </head>
            <body>
              <h1>$safeTitle</h1>
              <div class="meta">来自 Hajimi 如蜜 | $dateStr</div>
              $paragraphs
            </body>
            </html>
        """.trimIndent()
    }

    fun launchPushToKindle(
        context: Context,
        title: String,
        content: String,
        kindleEmail: String,
        createdAtMillis: Long = System.currentTimeMillis(),
    ): Result<String> {
        return runCatching {
            val exportDir = File(context.cacheDir, "kindle_export").apply { mkdirs() }
            // Keep export cache tidy (at most 5 recent temp files)
            exportDir.listFiles()
                ?.sortedByDescending { it.lastModified() }
                ?.drop(4)
                ?.forEach { runCatching { it.delete() } }

            val safeName = title.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").take(24).ifBlank { "hajimi_note" }
            val htmlFile = File(exportDir, "${safeName}_${System.currentTimeMillis() % 10000}.html")
            htmlFile.writeText(buildSendToKindleHtml(title, content, createdAtMillis), Charsets.UTF_8)

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                htmlFile,
            )

            val trimmedEmail = kindleEmail.trim()
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/html"
                putExtra(Intent.EXTRA_SUBJECT, title.ifBlank { "Hajimi 睡前阅读" })
                putExtra(Intent.EXTRA_TEXT, "由 Hajimi 如蜜推送至 Kindle Paperwhite。")
                putExtra(Intent.EXTRA_STREAM, uri)
                if (trimmedEmail.isNotBlank()) {
                    putExtra(Intent.EXTRA_EMAIL, arrayOf(trimmedEmail))
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(
                intent,
                if (trimmedEmail.isNotBlank()) "推送至 Kindle ($trimmedEmail)" else "分享到邮件或 Kindle",
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            if (trimmedEmail.isNotBlank()) {
                "已生成阅读文档并预填 $trimmedEmail"
            } else {
                "已生成阅读文档（可在如蜜设置中保存 Send-to-Kindle 邮箱以自动预填）"
            }
        }
    }

    /**
     * Parses standard Kindle `My Clippings.txt` delimited by `==========` into deduplicated excerpts.
     */
    fun parseMyClippings(rawText: String): List<ParsedKindleClipping> {
        val entries = rawText.replace("\r\n", "\n").split("==========")
        val seen = LinkedHashSet<String>()
        val result = ArrayList<ParsedKindleClipping>()

        for (block in entries) {
            val lines = block.lines().map { it.trim().removePrefix("\uFEFF") }.filter { it.isNotBlank() }
            if (lines.size < 3) continue
            val bookTitle = lines[0].take(60)
            // Line 1 is metadata ("- Your Highlight on page..." / "- 您在位置...的标注")
            val quote = lines.drop(2).joinToString("\n").trim()
            if (quote.isBlank()) continue
            val dedupeKey = "${bookTitle.lowercase()}|${quote.lowercase()}"
            if (seen.add(dedupeKey)) {
                result.add(ParsedKindleClipping(bookTitle = bookTitle, quoteText = quote))
            }
        }
        return result
    }

    private fun escapeHtml(raw: String): String {
        return raw
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
