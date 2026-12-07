package com.jiarui.photosplat.data

import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

private const val TAG = "PhotoSplat"

/**
 * SHARP 重建服务客户端：上传照片 -> 轮询状态 -> 下载 _core.ply。
 * PLY 可以直接交给 PICO Spatial SDK 的 GaussianSplattingResource 加载，不用在设备上转 spz。
 */
object SharpClient {
    const val BASE_URL = "http://192.168.5.61:8765"

    /** 上传 JPEG，返回任务 id。 */
    fun generate(jpeg: ByteArray): Result<String> = runCatching {
        val conn = (URL("$BASE_URL/v1/generate").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 120_000
            setRequestProperty("Content-Type", "image/jpeg")
            setFixedLengthStreamingMode(jpeg.size)
        }
        conn.outputStream.use { it.write(jpeg) }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        Log.i(TAG, "generate http=$code body=${body.take(300)}")
        if (code !in 200..299) error("HTTP $code: ${body.take(120)}")
        parseId(body)
    }

    /** 轮询直到完成，[onProgress] 会拿到状态文本。 */
    fun waitReady(
        id: String,
        timeoutMs: Long = 10 * 60 * 1000,
        onProgress: (String) -> Unit,
    ): Result<Unit> = runCatching {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val body = get("$BASE_URL/v1/status/$id")
            val json = runCatching { JSONObject(body) }.getOrNull()
            val state = json?.optString("status")
                ?: json?.optString("state")
                ?: body
            Log.i(TAG, "status=$state body=${body.take(200)}")
            onProgress(state)

            when {
                state.contains("fail", true) || state.contains("error", true) ->
                    error("重建失败：$state")
                state.contains("done", true) || state.contains("complete", true) ||
                    state.contains("success", true) || state.contains("ready", true) ||
                    json?.optBoolean("done") == true -> return@runCatching
            }
            Thread.sleep(2000)
        }
        error("重建超时")
    }

    /** 下载 _core.ply 到本地。 */
    fun download(id: String, dest: File): Result<File> = runCatching {
        val conn = (URL("$BASE_URL/v1/models/${id}_core.ply").openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 120_000
        }
        val code = conn.responseCode
        if (code !in 200..299) error("下载失败 HTTP $code")
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".part")
        conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
        if (!tmp.renameTo(dest)) {
            dest.delete()
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        Log.i(TAG, "downloaded $dest (${dest.length()} bytes)")
        dest
    }

    private fun get(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 30_000
        }
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun parseId(body: String): String {
        val json = runCatching { JSONObject(body) }.getOrNull()
        val id = json?.optString("id")
            ?.takeIf { it.isNotBlank() }
            ?: json?.optString("task_id")?.takeIf { it.isNotBlank() }
            ?: json?.optString("model_id")?.takeIf { it.isNotBlank() }
            ?: json?.optString("job_id")?.takeIf { it.isNotBlank() }
        return id ?: error("响应里没有任务 id: ${body.take(120)}")
    }
}
