package com.olegsvs.screenoffonphonecall.diag

import android.content.Context
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Rolling log of the last decisions, shown on the diagnostics screen.
 *
 * Lives in the app process, which is also the process the monitoring service runs in, so the
 * service writes here and the screen reads the same list.
 */
object DiagLog {

    private const val MAX_ENTRIES = 20

    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(line: String) {
        val stamp = timeFormat.format(Date())
        entries.addFirst("$stamp  $line")
        while (entries.size > MAX_ENTRIES) {
            entries.removeLast()
        }
    }

    /** Newest first. */
    @Synchronized
    fun snapshot(): List<String> = entries.toList()

    @Synchronized
    fun asText(): String =
        if (entries.isEmpty()) "No decisions recorded yet." else entries.joinToString("\n")

    @Synchronized
    fun clear() = entries.clear()

    /** One tap on the diagnostics screen copies this. */
    fun copyToClipboard(context: Context, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager ?: return
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Screen Off On Call", text))
    }
}
