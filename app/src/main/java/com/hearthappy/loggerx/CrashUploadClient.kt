package com.hearthappy.loggerx

import android.content.Context
import android.util.Log
import com.hearthappy.loggerx.app.BuildConfig
import com.hearthappy.loggerx.model.CrashUploadRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

internal class CrashUploadClient(private val context: Context) {
    suspend fun upload(request: CrashUploadRequest): Boolean {
        if (!BuildConfig.DEBUG) return false
        val config = loadConfig() ?: return false
        val report = try {
            request.reportFile.inputStream().use { input ->
                val result = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (result.size() + count > MAX_REPORT) {
                        Log.w(TAG, "Report exceeds 256 KiB, eventId=${request.eventId}")
                        return false
                    }
                    result.write(buffer, 0, count)
                }
                result.toByteArray()
            }
        } catch (_: IOException) {
            Log.w(TAG, "Cannot read report, eventId=${request.eventId}")
            return false
        }
        for (attempt in 0..2) {
            try {
                when (send(config, request, report)) {
                    Result.ACCEPTED -> return true
                    Result.REJECTED -> return false
                    Result.RETRY -> Unit
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                Log.w(TAG, "Upload deferred, eventId=${request.eventId}, reason=${error.javaClass.simpleName}")
            }
            if (attempt < 2) delay(1000L shl attempt)
        }
        return false
    }

    private fun loadConfig(): Config? {
        val file = File(context.noBackupFilesDir, "hh-crash-debug.json")
        if (!file.isFile) return null
        return runCatching {
            require(file.length() in 1L..8192L)
            val json = JSONObject(file.readText())
            val origin = URL(json.getString("origin").trimEnd('/'))
            require(origin.protocol == "https" || (origin.protocol == "http" && origin.host == "127.0.0.1"))
            require(origin.userInfo == null && origin.query == null && origin.ref == null && origin.path.isEmpty())
            val appKey = json.getString("appKey")
            val deviceId = json.getString("deviceId")
            val token = json.getString("token")
            require(appKey.matches(Regex("[a-f0-9]{32}")) && (deviceId.toLongOrNull() ?: 0) > 0 && token.matches(Regex("[A-Za-z0-9_-]{32,256}")))
            Config(URL(origin, "/api/client/v3/android/crashes"), appKey, deviceId, token)
        }.getOrElse {
            Log.w(TAG, "Invalid crash upload debug settings")
            null
        }
    }

    private fun send(config: Config, request: CrashUploadRequest, report: ByteArray): Result {
        val boundary = "LoggerX-" + UUID.randomUUID()
        val body = ByteArrayOutputStream()
        fun write(text: String) { body.write(text.toByteArray(Charsets.UTF_8)) }
        fun field(name: String, value: String) {
            if (value.isBlank()) return
            write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
        }
        field("eventId", request.eventId)
        field("source", request.source.take(64))
        field("errorType", request.errorType.take(255))
        field("message", request.message.take(2000))
        write("--$boundary\r\nContent-Disposition: form-data; name=\"reportFile\"; filename=\"report.txt\"\r\n")
        write("Content-Type: text/plain; charset=UTF-8\r\n\r\n")
        body.write(report)
        write("\r\n--$boundary--\r\n")

        val bytes = body.toByteArray()
        val connection = config.url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 5000
            connection.readTimeout = 10000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.setRequestProperty("X-App-Key", config.appKey)
            connection.setRequestProperty("X-Device-Id", config.deviceId)
            connection.setRequestProperty("X-Crash-Token", config.token)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val reply = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val content = CharArray(4096)
                var count = 0
                while (count < content.size) {
                    val read = reader.read(content, count, content.size - count)
                    if (read < 0) break
                    count += read
                }
                if (count == 0 || count == content.size) null
                else runCatching { JSONObject(String(content, 0, count)) }.getOrNull()
            }
            val data = reply?.optJSONObject("data")
            val trace = reply?.optString("traceId")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) } ?: "-"
            if (status in 200..299 && data?.optString("eventId") == request.eventId &&
                !data.optString("id").isNullOrBlank() && !data.optString("issueId").isNullOrBlank()
            ) {
                Log.i(TAG, "Report accepted, eventId=${request.eventId}, duplicate=${data.optBoolean("duplicate")}, traceId=$trace")
                return Result.ACCEPTED
            }
            Log.w(TAG, "Report pending, eventId=${request.eventId}, HTTP=$status, traceId=$trace")
            return if (status == 429 || status in 500..599 || status in 200..299) Result.RETRY else Result.REJECTED
        } finally {
            connection.disconnect()
        }
    }

    private data class Config(val url: URL, val appKey: String, val deviceId: String, val token: String)
    private enum class Result { ACCEPTED, REJECTED, RETRY }

    private companion object {
        const val TAG = "LoggerXCrashUpload"
        const val MAX_REPORT = 256 * 1024
    }
}
