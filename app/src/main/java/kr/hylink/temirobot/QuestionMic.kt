package kr.hylink.temirobot

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/** 질문 하나에 답 하나. 디스크에 녹음하지 않고, 다음 명령이 오면 녹음과 전송을 모두 취소한다. */
class QuestionMic(
    private val context: Context,
    private val url: String,
    private val notice: (String) -> Unit,
    private val reply: (String, String) -> Unit,
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    @Volatile private var active: String? = null
    @Volatile private var upload: Call? = null

    fun cancel() {
        active = null
        upload?.cancel()
    }

    fun close() {
        cancel()
        worker.shutdown()
    }

    fun listen(id: String) {
        cancel()
        active = id
        worker.execute {
            if (active != id) return@execute
            try {
                val audio = capture(id) ?: return@execute
                if (active != id) return@execute
                main.post { if (active == id) notice("말씀을 확인하고 있어요") }
                val request = Request.Builder().url(url)
                    .header("Authorization", "Bearer ${BuildConfig.TEMI_TOKEN}")
                    .post(audio.toRequestBody("audio/wav".toMediaType())).build()
                val call = http.newCall(request)
                upload = call
                if (active != id) return@execute
                val text = call.execute().use {
                    if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                    JSONObject(it.body?.string().orEmpty()).getString("text").trim()
                }
                main.post {
                    if (active == id) {
                        active = null
                        if (text.isEmpty()) notice("인식된 말이 없습니다") else reply(id, text)
                    }
                }
            } catch (e: IOException) {
                fail(id, "음성 전송 실패", e)
            } catch (e: JSONException) {
                fail(id, "전사 응답 오류", e)
            } catch (e: SecurityException) {
                fail(id, "마이크 권한을 허용해 주세요", e)
            } catch (e: IllegalStateException) {
                fail(id, "마이크를 열지 못했습니다", e)
            } catch (e: IllegalArgumentException) {
                fail(id, "마이크 입력 형식 오류", e)
            } finally {
                upload = null
            }
        }
    }

    private fun fail(id: String, message: String, e: Exception) {
        if (active != id) return
        Log.w(TAG, message, e)
        main.post { if (active == id) notice(message) }
    }

    private fun capture(id: String): ByteArray? {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("RECORD_AUDIO")
        }
        val channel = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val min = AudioRecord.getMinBufferSize(RATE, channel, pcm)
        check(min > 0) { "minBufferSize=$min" }
        val mic = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, channel, pcm, maxOf(min, RATE / 2))
        try {
            check(mic.state == AudioRecord.STATE_INITIALIZED)
            if (active != id) return null
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            main.post { if (active == id) notice("듣고 있어요 · 지금 말씀해 주세요") }
            val data = ShortArray(RATE * 12)
            val deadline = SystemClock.elapsedRealtime() + 12_000
            val frame = RATE / 50
            var count = 0
            var voiced = 0
            var quiet = 0
            var start = 0
            var noise = 100.0
            var peak = 0.0
            while (active == id && count < data.size && SystemClock.elapsedRealtime() < deadline) {
                val n = mic.read(data, count, frame - count % frame, AudioRecord.READ_NON_BLOCKING)
                check(n >= 0) { "read=$n" }
                if (n == 0) {
                    SystemClock.sleep(10)
                    continue
                }
                count += n
                if (count % frame != 0) continue
                var sum = 0.0
                for (i in count - frame until count) sum += data[i].toDouble() * data[i]
                val level = sqrt(sum / frame)
                peak = maxOf(peak, level)
                if (level > maxOf(55.0, noise * 2)) {
                    if (voiced == 0) start = count - frame
                    voiced++
                    quiet = 0
                } else {
                    quiet++
                    if (voiced < 3) noise = noise * 0.85 + level * 0.15
                    if (quiet >= 23 && voiced >= 3) break
                    if (quiet >= 8 && voiced < 3) voiced = 0
                }
                if (voiced >= 3 && count - start >= RATE * 5) break
            }
            if (active != id) return null
            Log.i(TAG, "samples=$count peakRms=${peak.toInt()} voicedMs=${voiced * 20}")
            if (voiced < 3) {
                main.post { if (active == id) notice("말소리가 감지되지 않았습니다") }
                return null
            }
            // 말하기 전 대기 구간은 보내지 않고 첫 음절 앞 0.3초만 남긴다.
            val from = maxOf(0, start - RATE * 3 / 10)
            return wav(data, from, count - from)
        } finally {
            mic.release()
        }
    }

    private fun wav(samples: ShortArray, offset: Int, count: Int): ByteArray {
        val size = count * 2
        return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
            putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(size)
            asShortBuffer().put(samples, offset, count)
        }.array()
    }

    companion object {
        private const val RATE = 16000
        private const val TAG = "QuestionMic"
    }
}
