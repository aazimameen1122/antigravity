package com.aazim.antigravity.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Diagnostic for the splash ANR ("Antigravity isn't responding" on
 * "Antigravity ready", still present in v1.1.4). Static tracing could not
 * name the exact main-thread block, so this watchdog captures it at
 * runtime: a background thread posts a heartbeat to the main looper every
 * second; if the main thread does not answer within [BLOCK_THRESHOLD_MS],
 * its stack trace is saved and shown on the next launch with a Copy button.
 *
 * Boot stage markers are appended to the same log so the trace can be read
 * against how far startup actually got.
 */
object BootWatchdog {

    private const val TAG = "BootWatchdog"
    private const val PREFS = "boot_watchdog"
    private const val KEY_PENDING_TRACE = "pending_anr_trace"
    private const val BLOCK_THRESHOLD_MS = 2_500L
    private const val MAX_CAPTURES_PER_PROCESS = 3

    private val started = AtomicBoolean(false)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var appContext: Context? = null

    fun start(context: Context) {
        appContext = context.applicationContext
        mark("watchdog start")
        if (!started.compareAndSet(false, true)) return
        val mainHandler = Handler(Looper.getMainLooper())
        Thread({
            var captures = 0
            while (captures < MAX_CAPTURES_PER_PROCESS) {
                val latch = CountDownLatch(1)
                val postedAt = System.currentTimeMillis()
                mainHandler.post { latch.countDown() }
                val answered = try {
                    latch.await(BLOCK_THRESHOLD_MS, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!answered) {
                    captures++
                    captureMainThreadStack(postedAt)
                    // Give the app a chance to recover / be closed before
                    // capturing again, so one freeze yields one trace.
                    try {
                        Thread.sleep(10_000L)
                    } catch (e: InterruptedException) {
                        return@Thread
                    }
                } else {
                    try {
                        Thread.sleep(1_000L)
                    } catch (e: InterruptedException) {
                        return@Thread
                    }
                }
            }
        }, "boot-watchdog").apply { isDaemon = true }.start()
    }

    /** Append a timestamped boot stage marker (cheap, background write). */
    fun mark(stage: String) {
        val ctx = appContext ?: return
        val line = "[${timeFormat.format(Date())}] (${Thread.currentThread().name}) $stage\n"
        Thread({
            try {
                File(ctx.filesDir, "boot-trace.log").appendText(line)
            } catch (e: Exception) {
                Log.w(TAG, "boot-trace write failed: ${e.message}")
            }
        }, "boot-trace").apply { isDaemon = true }.start()
    }

    private fun captureMainThreadStack(postedAt: Long) {
        val ctx = appContext ?: return
        val mainThread = Looper.getMainLooper().thread
        val blockedMs = System.currentTimeMillis() - postedAt
        val trace = buildString {
            appendLine("Main thread blocked > ${blockedMs}ms at ${timeFormat.format(Date())}")
            appendLine("Thread: ${mainThread.name} state=${mainThread.state}")
            for (el in mainThread.stackTrace) {
                appendLine("  at $el")
            }
            appendLine()
            appendLine("--- boot stages ---")
            try {
                val stages = File(ctx.filesDir, "boot-trace.log")
                if (stages.exists()) append(stages.readText().takeLast(2_000))
            } catch (e: Exception) {
                appendLine("(boot-trace unreadable: ${e.message})")
            }
        }
        Log.e(TAG, "Main thread block captured:\n$trace")
        try {
            File(ctx.filesDir, "anr-watchdog.log").appendText(trace + "\n====\n")
        } catch (e: Exception) {
            Log.w(TAG, "anr-watchdog write failed: ${e.message}")
        }
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_PENDING_TRACE, trace).commit()
        } catch (e: Exception) {
            Log.w(TAG, "pending trace save failed: ${e.message}")
        }
    }

    fun pendingTrace(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PENDING_TRACE, null)

    fun clearPendingTrace(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_PENDING_TRACE).apply()
        try {
            File(context.filesDir, "boot-trace.log").delete()
        } catch (e: Exception) {
        }
    }
}
