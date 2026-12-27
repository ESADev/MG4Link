package com.andrerinas.openheadunit.utils

import android.content.Context
import android.util.Log
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingDeque

/** App-owned history survives the very noisy BYD system log buffer. Producers never do disk I/O. */
internal object DiagnosticJournal {
    private const val MAX_FILE_BYTES = 1024 * 1024L
    private const val MAX_LINES = 6000
    private const val MAX_BATCH = 256
    private class RawEvent(val timestampMs: Long, val priority: Int, val message: String, val generation: Int)

    private val pending = LinkedBlockingDeque<RawEvent>(2048)
    private val recent = ArrayDeque<String>()
    private val diskLock = Any()
    private val stateLock = Any()
    @Volatile private var directory: File? = null
    @Volatile private var enableGeneration = 0
    /** Off with the logs setting: nothing more is queued for disk. */
    @Volatile var enabled = false
        private set

    fun setEnabled(value: Boolean) {
        synchronized(stateLock) {
            if (enabled == value) return
            synchronized(diskLock) {
                enableGeneration++
                enabled = value
            }
            if (!value) {
                pending.clear()
                synchronized(recent) { recent.clear() }
            }
        }
    }

    private fun formatEvent(ev: RawEvent): List<String> {
        val masked = AppLog.maskPrivate(ev.message)
        val out = ArrayList<String>(4)
        masked.lineSequence().take(40).forEach { raw ->
            val safe = DiagnosticReportRedactor.redact(raw, "", "") ?: return@forEach
            out.add("${ev.timestampMs} [${ev.priority}] $safe")
        }
        return out
    }

    @Synchronized fun init(context: Context) {
        if (directory != null) return
        val dir = File(context.filesDir, "diagnostics")
        directory = dir
        Thread({
            while (true) {
                val first = try { pending.take() } catch (_: InterruptedException) { return@Thread }
                val gen = enableGeneration
                if (!enabled) continue
                // One open/append/close per burst instead of per line: a connection logs dozens of
                // INFO lines at once, and each one was a length check plus a file open on eMMC.
                val rawBatch = ArrayList<RawEvent>(64).apply { add(first) }
                pending.drainTo(rawBatch, MAX_BATCH - 1)
                val lines = ArrayList<String>(rawBatch.size)
                for (ev in rawBatch) {
                    if (ev.generation != gen) continue
                    lines.addAll(formatEvent(ev))
                }
                if (lines.isEmpty() || !enabled || gen != enableGeneration) continue
                synchronized(recent) {
                    if (enabled && gen == enableGeneration) {
                        for (line in lines) {
                            if (recent.size == MAX_LINES) recent.removeFirst()
                            recent.addLast(line)
                        }
                    }
                }
                // Export still has the memory history when storage is full or unavailable.
                runCatching {
                    synchronized(diskLock) {
                        if (!enabled || gen != enableGeneration) return@synchronized
                        dir.mkdirs()
                        val current = File(dir, "current.log")
                        if (current.length() >= MAX_FILE_BYTES) {
                            val previous = File(dir, "previous.log")
                            previous.delete()
                            if (!current.renameTo(previous)) current.writeText("")
                        }
                        current.appendText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
                    }
                }
            }
        }, "MG4Link-diagnostic-journal").apply { isDaemon = true; start() }
    }

    fun record(priority: Int, message: String) {
        if (directory == null || !enabled) return
        val gen = enableGeneration
        if (!enabled) return
        // DEBUG/VERBOSE can be many lines per frame; journaling them stalls the producer path
        // (redact + synchronized deque + disk queue) and shows up as lost FPS on the head unit.
        // Crash/diagnostic exports still get INFO and above, which is what we need.
        if (priority < Log.INFO) return
        // Keep the timestamp before queueing; masking/redaction run on the background writer thread.
        val ev = RawEvent(System.currentTimeMillis(), priority, message, gen)
        if (!pending.offer(ev)) { pending.poll(); pending.offer(ev) }
    }

    /** Called on the export worker, never the UI thread. Include queued lines without a flush wait. */
    fun snapshot(): List<String> {
        val stored = synchronized(diskLock) {
            directory?.let { dir ->
                listOf("previous.log", "current.log").flatMap { name ->
                    runCatching { File(dir, name).readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
                }
            }.orEmpty()
        }
        val memory = synchronized(recent) { recent.toList() }
        val (isOn, gen) = synchronized(stateLock) { enabled to enableGeneration }
        val queued = if (isOn) pending.toList().filter { it.generation == gen }.flatMap { formatEvent(it) } else emptyList()
        return (stored + memory + queued).distinct().takeLast(MAX_LINES)
    }
}
