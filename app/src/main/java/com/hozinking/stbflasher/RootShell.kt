package com.hozinking.stbflasher

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/** Hasil eksekusi perintah shell. */
data class ShellResult(val exitCode: Int, val stdout: String, val stderr: String)

/**
 * Eksekusi perintah lewat root (su). Dipakai untuk: cek root, chmod node
 * USB, baca daftar block device, dd ke microSD, ekstrak .tar.gz.
 * Semua pemakaian su dicatat di log aplikasi.
 */
object RootShell {
    fun isRooted(): Boolean {
        return try {
            val r = runSu("id")
            r.exitCode == 0 && r.stdout.contains("uid=0")
        } catch (e: Exception) {
            false
        }
    }

    fun runSu(command: String, timeoutMs: Long = 30_000): ShellResult =
        run(arrayOf("su", "-c", command), timeoutMs)

    fun run(command: Array<String>, timeoutMs: Long = 30_000): ShellResult {
        val process = ProcessBuilder(*command)
            .redirectErrorStream(false)
            .start()
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val outThread = Thread {
            BufferedReader(InputStreamReader(process.inputStream)).use { r ->
                var line: String?
                while (r.readLine().also { line = it } != null) stdout.appendLine(line)
            }
        }
        val errThread = Thread {
            BufferedReader(InputStreamReader(process.errorStream)).use { r ->
                var line: String?
                while (r.readLine().also { line = it } != null) stderr.appendLine(line)
            }
        }
        outThread.start()
        errThread.start()
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) process.destroyForcibly()
        outThread.join(2000)
        errThread.join(2000)
        return ShellResult(
            exitCode = if (finished) process.exitValue() else -1,
            stdout = stdout.toString(),
            stderr = stderr.toString()
        )
    }

    /** Jalankan perintah root dengan callback tiap baris stderr (untuk progres dd). */
    fun runSuStreaming(command: String, onStderrLine: (String) -> Unit, timeoutMs: Long = 600_000): Int {
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(false)
            .start()
        val errThread = Thread {
            BufferedReader(InputStreamReader(process.errorStream)).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    onStderrLine(line)
                }
            }
        }
        // stdout dibuang (dd tidak menulis ke stdout).
        val outThread = Thread {
            try { process.inputStream.readBytes() } catch (e: Exception) { }
        }
        errThread.start()
        outThread.start()
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) process.destroyForcibly()
        errThread.join(2000)
        outThread.join(2000)
        return if (finished) process.exitValue() else -1
    }
}
