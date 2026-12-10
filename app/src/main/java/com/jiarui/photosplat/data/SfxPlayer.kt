package com.jiarui.photosplat.data

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log
import org.json.JSONObject

/** 音效名 → res/raw 文件名（不带后缀）的配置，读 assets/audio_config.json。 */
private const val AUDIO_CONFIG_ASSET = "audio_config.json"
private const val TAG = "PhotoSplat"

/**
 * 极简音效播放器：SoundPool + assets 配置 + getIdentifier 动态取 resId。
 *
 * 设计目标：音效是可选资源。res/raw 里没有对应文件、JSON 缺失、SoundPool 创建失败
 * 都只打警告日志，不影响任何业务流程。
 */
object SfxPlayer {
    private var soundPool: SoundPool? = null
    /** 配置里的逻辑名 → SoundPool 的 soundId。 */
    private val soundIds = mutableMapOf<String, Int>()
    /** 已经加载完成的 soundId，用来在日志里区分「没资源」和「还没加载好」。 */
    private val readyIds = mutableSetOf<Int>()
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        initialized = true

        val appContext = context.applicationContext
        val pool = runCatching {
            SoundPool.Builder()
                .setMaxStreams(4)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .build()
        }.onFailure {
            Log.w(TAG, "sfx: SoundPool create failed: ${it.message}")
        }.getOrNull() ?: return

        pool.setOnLoadCompleteListener { _, sampleId, status ->
            if (status == 0) {
                readyIds += sampleId
            } else {
                Log.w(TAG, "sfx: load failed sampleId=$sampleId status=$status")
            }
        }
        soundPool = pool

        val config = readConfig(appContext)
        if (config.isEmpty()) {
            Log.w(TAG, "sfx: $AUDIO_CONFIG_ASSET empty or unreadable, skip loading")
            return
        }
        config.forEach { (name, file) ->
            val resId = runCatching {
                appContext.resources.getIdentifier(file, "raw", appContext.packageName)
            }.getOrDefault(0)
            if (resId == 0) {
                // 只有 JSON 配置、还没放 raw 文件时会走到这里：不影响使用
                Log.w(TAG, "sfx: res/raw/$file not found, '$name' disabled")
                return@forEach
            }
            val sampleId = runCatching { pool.load(appContext, resId, 1) }.getOrDefault(0)
            if (sampleId <= 0) {
                Log.w(TAG, "sfx: load '$file' failed")
                return@forEach
            }
            soundIds[name] = sampleId
            Log.i(TAG, "sfx: '$name' queued (sampleId=$sampleId)")
        }
    }

    /** 播放配置里注册过的音效；没加载到就静默跳过。 */
    fun play(name: String) {
        val pool = soundPool ?: return
        val sampleId = soundIds[name]
        if (sampleId == null) {
            Log.w(TAG, "sfx: '$name' not configured/loaded")
            return
        }
        if (sampleId !in readyIds) {
            Log.w(TAG, "sfx: '$name' not ready yet, skipped")
            return
        }
        runCatching { pool.play(sampleId, 1f, 1f, 1, 0, 1f) }
            .onFailure { Log.w(TAG, "sfx: play '$name' failed: ${it.message}") }
    }

    /** Stage 销毁时释放；下一次 init 会重新建池。 */
    fun release() {
        runCatching { soundPool?.release() }
        soundPool = null
        soundIds.clear()
        readyIds.clear()
        initialized = false
    }

    private fun readConfig(context: Context): Map<String, String> = runCatching {
        val text = context.assets.open(AUDIO_CONFIG_ASSET).bufferedReader().use { it.readText() }
        val json = JSONObject(text)
        val out = mutableMapOf<String, String>()
        json.keys().forEach { key -> out[key] = json.optString(key) }
        out
    }.onFailure {
        Log.w(TAG, "sfx: read $AUDIO_CONFIG_ASSET failed: ${it.message}")
    }.getOrDefault(emptyMap())
}
