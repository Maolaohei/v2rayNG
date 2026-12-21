package com.v2ray.ang.root

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import java.io.File

/**
 * Minimal root command runner backed by the `su` binary.
 *
 * Scripts are written to the app's private root runtime dir and executed with
 * `su -c sh <file>` so shell quoting stays simple. stderr is merged into stdout to
 * avoid pipe-buffer deadlocks.
 */
object RootShell {

    data class Result(val code: Int, val output: String) {
        val success: Boolean get() = code == 0
    }

    /**
     * Materialize [script] under a unique private filename, run it as root, then remove it.
     * Unique files prevent one caller from truncating or replacing a script that another
     * caller is still executing. Callers remain responsible for serializing conflicting
     * kernel state changes (for example iptables chains).
     */
    fun runScript(context: Context, name: String, script: String): Result {
        val dir = File(context.filesDir, AppConfig.ROOT_RUNTIME_DIR).apply { mkdirs() }
        val safeName = name.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifEmpty { "root" }
        val prefix = "$safeName.".padEnd(3, '_')
        val file = File.createTempFile(prefix, ".sh", dir).apply {
            writeText(script)
            setReadable(true, true)
            setExecutable(true, false)
        }
        val safePath = file.absolutePath.replace("'", "'\\''")
        return try {
            exec("sh '$safePath'; rc=\$?; rm -f '$safePath'; exit \$rc")
        } finally {
            file.delete()
        }
    }

    private fun exec(command: String, timeoutSeconds: Long = 30): Result {
        return try {
            val outcome = RootProcessRunner.run(listOf("su", "-c", command), timeoutSeconds * 1000)
            if (outcome.code == -1) {
                LogUtil.e(AppConfig.TAG, "RootShell: timed out: $command")
                return Result(-1, outcome.output)
            }
            val result = Result(outcome.code, outcome.output)
            if (!result.success) {
                LogUtil.w(AppConfig.TAG, "RootShell: '$command' exited ${result.code}: ${result.output.trim()}")
            }
            result
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            LogUtil.e(AppConfig.TAG, "RootShell: failed to run '$command'", e)
            Result(-1, e.message ?: e.javaClass.simpleName)
        }
    }
}
