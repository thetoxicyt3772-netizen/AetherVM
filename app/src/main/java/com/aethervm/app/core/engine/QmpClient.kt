package com.aethervm.app.core.engine

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.aethervm.app.core.model.BootLogLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * Lightweight real QEMU Machine Protocol (QMP) client over a local Unix domain socket.
 * Provides Pause (stop), Resume (cont), Status, Migration-to-File Save State, and Shutdown/Quit.
 */
class QmpClient(
    private val socketPath: String,
    private val logBuffer: BootLogBuffer
) {

    suspend fun waitForReady(timeoutMs: Long = 8000L): Result<Unit> = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val socketFile = File(socketPath)
        while (System.currentTimeMillis() < deadline) {
            if (socketFile.exists()) {
                val res = executeRaw(JSONObject().put("execute", "query-status"))
                if (res.isSuccess) return@withContext Result.success(Unit)
            }
            delay(200L)
        }
        Result.failure(IllegalStateException("Timed out waiting for QMP socket at $socketPath"))
    }

    suspend fun pause(): Result<String> = execute("stop")

    suspend fun resume(): Result<String> = execute("cont")

    suspend fun queryStatus(): Result<String> = execute("query-status")

    suspend fun systemPowerdown(): Result<String> = execute("system_powerdown")

    suspend fun quit(): Result<String> = execute("quit")

    /**
     * Saves guest RAM + device state using QEMU's native `migrate` command with `file:` URI
     * (works with raw EDK2 pflash images and requires no /bin/sh on unrooted Android).
     */
    suspend fun saveStateToFile(stateFile: File): Result<String> = withContext(Dispatchers.IO) {
        stateFile.parentFile?.mkdirs()
        val uri = "file:${stateFile.absolutePath}"
        val cmd = JSONObject()
            .put("execute", "migrate")
            .put("arguments", JSONObject().put("uri", uri))
        executeRaw(cmd).map { it.toString() }
    }

    private suspend fun execute(command: String): Result<String> = withContext(Dispatchers.IO) {
        executeRaw(JSONObject().put("execute", command)).map { it.toString() }
    }

    private fun executeRaw(command: JSONObject): Result<JSONObject> = runCatching {
        LocalSocket().use { socket ->
            socket.soTimeout = 5000
            socket.connect(
                LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM)
            )
            val reader = BufferedReader(InputStreamReader(socket.inputStream))
            val writer = BufferedWriter(OutputStreamWriter(socket.outputStream))

            // 1. Read mandatory QMP greeting banner
            val greeting = reader.readLine()
                ?: error("QMP closed before greeting banner.")
            if (!greeting.contains("\"QMP\"")) {
                error("Unexpected QMP greeting: $greeting")
            }

            // 2. Negotiate capabilities
            val capCmd = JSONObject().put("execute", "qmp_capabilities")
            writer.write(capCmd.toString())
            writer.newLine()
            writer.flush()
            readReturnObject(reader)

            // 3. Send actual command
            logBuffer.append(BootLogLevel.QMP, "qmp", "-> $command")
            writer.write(command.toString())
            writer.newLine()
            writer.flush()

            val reply = readReturnObject(reader)
            logBuffer.append(BootLogLevel.QMP, "qmp", "<- $reply")
            if (reply.has("error")) {
                val errObj = reply.optJSONObject("error")
                val desc = errObj?.optString("desc") ?: reply.toString()
                error("QMP error: $desc")
            }
            reply
        }
    }

    /** Skips asynchronous QMP event lines until a command response ("return" or "error") arrives. */
    private fun readReturnObject(reader: BufferedReader): JSONObject {
        while (true) {
            val line = reader.readLine() ?: error("Unexpected EOF from QMP socket.")
            if (line.isBlank()) continue
            val obj = JSONObject(line)
            if (obj.has("return") || obj.has("error")) {
                return obj
            }
            logBuffer.append(BootLogLevel.QMP, "event", line)
        }
    }
}
