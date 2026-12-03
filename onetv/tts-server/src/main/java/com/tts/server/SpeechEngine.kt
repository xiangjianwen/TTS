package com.tts.server

import android.content.Context
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 语音引擎：封装 Android TextToSpeech API。
 * 支持串行队列、停止、切换语音/语速/音量。
 */
class SpeechEngine(private val context: Context) {

    interface Listener {
        fun onStatusChanged(ok: Boolean, voiceCount: Int, currentVoice: String, error: String?)
        fun onSpeak(text: String)
        fun onLog(msg: String)
    }

    private var tts: TextToSpeech? = null
    private var ready = false
    private var voices: List<TextToSpeech.EngineInfo> = emptyList()
    private var engineName: String = ""
    @Volatile private var rate: Float = 1.0f
    @Volatile private var volume: Float = 1.0f
    private var currentText: String = ""
    private var queue = LinkedBlockingQueue<SpeakJob>()
    private var stopRequested = false
    private var listener: Listener? = null
    private val startedAt = System.currentTimeMillis()
    @Volatile private var lastError = ""
    @Volatile private var audioPlaying = false
    private var audioPlayer: MediaPlayer? = null

    fun setListener(l: Listener?) { listener = l }

    fun start() {
        Thread({ loop() }, "tts-worker").start()
        tts = TextToSpeech(context.applicationContext) { status ->
            // 服务可能在初始化回调前被停止，tts 已置空，避免空指针崩溃
            val engine = tts
            if (engine != null) {
                if (status == TextToSpeech.SUCCESS) {
                    ready = true
                    lastError = ""
                    voices = engine.engines
                    val defaultName = try {
                        val v = engine.defaultVoice
                        if (v != null) v.name else "(默认)"
                    } catch (_: Throwable) { "(默认)" }
                    Log.i(TAG, "TTS ready, engines=${voices.size}")
                    listener?.onLog("语音引擎就绪：${voices.size} 个引擎")
                    listener?.onStatusChanged(true, voices.size, defaultName, null)
                } else {
                    ready = false
                    val err = "语音引擎初始化失败：$status"
                    lastError = err
                    Log.e(TAG, err)
                    listener?.onStatusChanged(false, 0, "", err)
                    listener?.onLog(err)
                }
            }
        }
    }

    fun stop() {
        queue.clear()
        stopRequested = true
        stopAudio()
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
    }

    fun setEngine(name: String) {
        engineName = name
        if (ready && name.isNotBlank()) {
            try { tts?.setEngineByPackageName(name) } catch (_: Throwable) {}
        }
    }

    fun setRate(value: Float) { rate = value.coerceIn(0.1f, 3.0f) }
    fun setVolume(value: Float) { volume = value.coerceIn(0f, 1.0f) }

    val allVoices: List<TextToSpeech.EngineInfo> get() = voices

    fun speak(text: String, engine: String = "", r: Float? = null, v: Float? = null): Int {
        queue.put(SpeakJob(text, engine.ifBlank { engineName }, r ?: rate, v ?: volume))
        return queue.size
    }

    fun stopPlayback() {
        queue.clear()
        tts?.stop()
        stopAudio()
    }

    /** 播放手机上传的 wav/mp3 音频（异步）。 */
    fun playAudio(data: ByteArray, ext: String) {
        Thread({
            try {
                stopPlayback()
                val file = File(context.cacheDir, "upload_audio.${ext.ifBlank { "mp3" }}")
                file.writeBytes(data)
                val player = MediaPlayer()
                audioPlayer = player
                player.setOnPreparedListener {
                    audioPlaying = true
                    it.start()
                }
                player.setOnCompletionListener {
                    audioPlaying = false
                    it.release()
                    if (audioPlayer === it) audioPlayer = null
                }
                player.setOnErrorListener { mp, _, _ ->
                    audioPlaying = false
                    mp.release()
                    if (audioPlayer === mp) audioPlayer = null
                    true
                }
                player.setDataSource(file.absolutePath)
                player.prepareAsync()
            } catch (e: Throwable) {
                lastError = "音频播放失败：${e.message}"
                audioPlaying = false
                listener?.onLog(lastError)
            }
        }, "tts-audio").start()
    }

    private fun stopAudio() {
        try {
            audioPlayer?.stop()
            audioPlayer?.release()
        } catch (_: Throwable) {
        }
        audioPlayer = null
        audioPlaying = false
    }

    fun clearQueue(): Int {
        val n = queue.size
        queue.clear()
        return n
    }

    fun status(): Map<String, Any> {
        val defaultName = try {
            tts?.defaultVoice?.name ?: engineName
        } catch (_: Throwable) { engineName }
        return mapOf(
            "ok" to ready,
            "speaking" to (queue.isNotEmpty() || audioPlaying),
            "queued" to queue.size,
            "voice" to defaultName,
            "voice_count" to voices.size,
            "current_text" to currentText,
            "error" to lastError,
            "uptime" to ((System.currentTimeMillis() - startedAt) / 1000).toInt(),
            "version" to BuildConfig.VERSION_NAME
        )
    }

    private fun loop() {
        while (true) {
            stopRequested = false
            val job = queue.poll(1, TimeUnit.SECONDS) ?: continue
            if (stopRequested) continue
            val tt = tts
            if (tt == null || !ready) {
                listener?.onLog("语音引擎未就绪，跳过播报")
                continue
            }
            currentText = job.text
            listener?.onSpeak(job.text)
            listener?.onLog("播报：${job.text.take(30)}${if (job.text.length > 30) "…" else ""}")
            try {
                job.engine.let { if (it.isNotBlank()) tt.setEngineByPackageName(it) }
                tt.setSpeechRate(job.rate)
                val speakOpts = android.os.Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, job.volume)
                }
                val sync = Object()
                synchronized(sync) {
                    tt.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) { synchronized(sync) { sync.notifyAll() } }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) { synchronized(sync) { sync.notifyAll() } }
                    })
                    val done = Object()
                    tt.speak(job.text, TextToSpeech.QUEUE_FLUSH, speakOpts, done.toString())
                    sync.wait(60_000)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "speak failed", e)
                listener?.onLog("播报失败：${e.message}")
            }
            currentText = ""
        }
    }

    private data class SpeakJob(
        val text: String,
        val engine: String,
        val rate: Float,
        val volume: Float
    )

    companion object { private const val TAG = "SpeechEngine" }
}
