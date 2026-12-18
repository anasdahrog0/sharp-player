package dev.anilbeesetti.nextplayer.feature.player.translation

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val PREFS = "sharp_player_translation"
private const val KEY_GROQ = "groq_api_key"
private const val WINDOW_MS = 20_000L
private const val MAX_AHEAD_MS = 60_000L

/** User-supplied free Groq API key, stored only in the app's private prefs. */
object GroqKeyStore {
    fun get(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_GROQ, "").orEmpty().trim()

    fun set(context: Context, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_GROQ, key.trim()).apply()
    }
}

object WhisperNative {
    init { System.loadLibrary("sharpwhisper") }
    external fun nativeInit(modelPath: String): Long
    external fun nativeTranscribe(handle: Long, samples: FloatArray): String
    external fun nativeFree(handle: Long)
}

private data class VoiceCue(val startMs: Long, val endMs: Long, val text: String)

/**
 * Sharp Player voice translation: audio windows from the playing video are
 * sent to Groq's Whisper large-v3 (strong online model, language auto-detect),
 * the transcript segments are translated to Arabic by a strong online LLM on
 * the same key (falling back to the existing online translator), and shown
 * synced to playback. No subtitle file is involved.
 */
@Composable
fun VoiceTranslationOverlay(player: Player, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    remember { TranslationModeStore.init(context) }
    val mode = TranslationModeStore.mode
    if (mode != TranslationMode.VOICE && mode != TranslationMode.VOICE_OFFLINE) return

    val uri = player.currentMediaItem?.localConfiguration?.uri
    var status by remember(uri) { mutableStateOf("") }
    var cues by remember(uri) { mutableStateOf<List<VoiceCue>>(emptyList()) }
    var shown by remember(uri) { mutableStateOf("") }

    LaunchedEffect(uri) {
        if (uri == null) {
            status = "ترجمة الصوت: مفيش فيديو شغال"
            return@LaunchedEffect
        }
        val key = GroqKeyStore.get(context)
        if (mode == TranslationMode.VOICE && key.isBlank()) {
            status = "ترجمة الصوت: حط مفتاح Groq المجاني من زرار CC"
            return@LaunchedEffect
        }
        withContext(Dispatchers.IO) {
            runVoiceEngine(context, player, uri, key, offline = mode == TranslationMode.VOICE_OFFLINE,
                onStatus = { status = it },
                onCues = { new -> cues = (cues + new).takeLast(60) },
                onReset = { cues = emptyList() },
            )
        }
    }

    LaunchedEffect(uri) {
        while (isActive) {
            val pos = player.currentPosition
            shown = cues.lastOrNull { pos >= it.startMs - 500 && pos <= it.endMs + 1_500 }?.text.orEmpty()
            delay(200)
        }
    }

    Box(modifier.fillMaxSize()) {
        if (status.isNotBlank()) {
            Text(
                text = status,
                color = Color.White,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 48.dp, start = 24.dp, end = 24.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
        if (shown.isNotBlank()) {
            Text(
                text = shown,
                color = Color(0xFFFFE082),
                fontSize = 21.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 110.dp)
                    .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
}

private suspend fun runVoiceEngine(
    context: Context,
    player: Player,
    uri: Uri,
    key: String,
    offline: Boolean,
    onStatus: (String) -> Unit,
    onCues: (List<VoiceCue>) -> Unit,
    onReset: () -> Unit,
) {
    var decoder: AudioWindowDecoder? = null
    var whisperHandle = 0L
    try {
        if (offline) {
            val model = ensureWhisperModel(context, onStatus) ?: run {
                onStatus("ترجمة الصوت بدون إنترنت: نزّل الموديل مرة واحدة وانت متصل بالنت")
                return
            }
            onStatus("ترجمة الصوت بدون إنترنت: جارٍ تجهيز الموديل…")
            whisperHandle = WhisperNative.nativeInit(model.absolutePath)
            if (whisperHandle == 0L) {
                onStatus("ترجمة الصوت بدون إنترنت: الموديل ما اشتغلش على الجهاز")
                return
            }
        }
        while (true) {
            val pos = withContext(Dispatchers.Main) { player.currentPosition }
            val dec = decoder ?: AudioWindowDecoder(context, uri).also {
                it.seekTo(pos)
                decoder = it
            }
            if (pos < dec.nextWindowStartMs - WINDOW_MS - 10_000 ||
                pos > dec.nextWindowStartMs + 10_000
            ) {
                dec.seekTo(pos)
                onReset()
            }
            if (dec.nextWindowStartMs - pos > MAX_AHEAD_MS) {
                onStatus("")
                delay(2_000)
                continue
            }
            onStatus(if (offline) "ترجمة الصوت بدون إنترنت: جارٍ الاستماع والترجمة على الجهاز…" else "ترجمة الصوت: جارٍ الاستماع والترجمة بموديل Whisper القوي…")
            val window = dec.readWindow(if (offline) 12_000L else WINDOW_MS) ?: run {
                onStatus("")
                delay(3_000)
                continue
            }
            val (startMs, samples16k) = window
            if (samples16k.size < 16_000) continue
            val result = runCatching { if (offline) transcribeOffline(whisperHandle, samples16k) else transcribeWindow(key, samples16k) }
            val segments = result.getOrElse { e ->
                onStatus(
                    when {
                        e.message?.contains("401") == true ->
                            "ترجمة الصوت: مفتاح Groq غير صالح، غيّره من زرار CC"
                        e.message?.contains("429") == true ->
                            "ترجمة الصوت: وصلت لحد الاستخدام المجاني مؤقتاً، هستنى شوية"
                        else -> "ترجمة الصوت: مشكلة في الاتصال بالموديل، هحاول تاني"
                    },
                )
                delay(if (e.message?.contains("429") == true) 30_000 else 5_000)
                null
            } ?: continue
            if (segments.isEmpty()) {
                onStatus("")
                continue
            }
            val arabic = if (offline) {
                segments.map { translateCue(context, it.third, TranslationMode.OFFLINE) }
            } else {
                translateSegments(context, key, segments.map { it.third })
            }
            onCues(
                segments.mapIndexed { i, (s, e, _) ->
                    VoiceCue(startMs + s, startMs + e, arabic.getOrElse(i) { "" })
                }.filter { it.text.isNotBlank() },
            )
            onStatus("")
        }
    } finally {
        if (whisperHandle != 0L) WhisperNative.nativeFree(whisperHandle)
        decoder?.release()
    }
}

/** Sends one WAV window to Groq Whisper large-v3; returns (startMs, endMs, text) segments. */
private fun transcribeWindow(key: String, samples16k: FloatArray): List<Triple<Long, Long, String>> {
    val wav = encodeWav16k(samples16k)
    val boundary = "SharpPlayerBoundary${System.nanoTime()}"
    val connection = URL("https://api.groq.com/openai/v1/audio/transcriptions")
        .openConnection() as HttpURLConnection
    connection.requestMethod = "POST"
    connection.connectTimeout = 15_000
    connection.readTimeout = 60_000
    connection.doOutput = true
    connection.setRequestProperty("Authorization", "Bearer $key")
    connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
    connection.outputStream.use { out ->
        fun field(name: String, value: String) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        field("model", "whisper-large-v3")
        field("response_format", "verbose_json")
        field("temperature", "0")
        out.write(
            ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; " +
                "filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\n").toByteArray(),
        )
        out.write(wav)
        out.write("\r\n--$boundary--\r\n".toByteArray())
    }
    val code = connection.responseCode
    val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
        ?.bufferedReader()?.use { it.readText() }.orEmpty()
    if (code !in 200..299) error("Groq transcription HTTP $code: ${body.take(200)}")
    val json = JSONObject(body)
    val segments = json.optJSONArray("segments")
    if (segments == null || segments.length() == 0) {
        val text = json.optString("text").trim()
        return if (text.isEmpty()) emptyList() else listOf(Triple(0L, WINDOW_MS, text))
    }
    return buildList {
        for (i in 0 until segments.length()) {
            val s = segments.getJSONObject(i)
            val text = s.optString("text").trim()
            if (text.isNotEmpty()) {
                add(
                    Triple(
                        (s.optDouble("start", 0.0) * 1000).toLong(),
                        (s.optDouble("end", 0.0) * 1000).toLong(),
                        text,
                    ),
                )
            }
        }
    }
}

/** Translates segment lines to Arabic with a strong LLM on the same Groq key. */
private fun translateSegments(context: Context, key: String, lines: List<String>): List<String> {
    val numbered = lines.mapIndexed { i, l -> "${i + 1}. $l" }.joinToString("\n")
    val llm = runCatching {
        val payload = JSONObject()
            .put("model", "openai/gpt-oss-120b")
            .put("temperature", 0.2)
            .put(
                "messages",
                JSONArray()
                    .put(
                        JSONObject().put("role", "system").put(
                            "content",
                            "You translate video speech into natural Arabic subtitles. " +
                                "Reply with exactly the same numbered lines, Arabic only, " +
                                "no explanations.",
                        ),
                    )
                    .put(JSONObject().put("role", "user").put("content", numbered)),
            )
        val connection = URL("https://api.groq.com/openai/v1/chat/completions")
            .openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer $key")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write(payload.toString().toByteArray()) }
        if (connection.responseCode !in 200..299) error("LLM HTTP ${connection.responseCode}")
        val body = connection.inputStream.bufferedReader().use { it.readText() }
        JSONObject(body).getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getString("content")
    }.getOrNull()
    if (llm != null) {
        val parsed = mutableMapOf<Int, String>()
        llm.lineSequence().forEach { line ->
            val m = Regex("""^\s*(\d+)[.)]\s*(.+)$""").find(line)
            if (m != null) parsed[m.groupValues[1].toInt() - 1] = m.groupValues[2].trim()
        }
        if (parsed.size == lines.size) return lines.indices.map { parsed[it].orEmpty() }
    }
    return lines.map { translateCue(context, it, TranslationMode.ONLINE) }
}

private fun encodeWav16k(samples: FloatArray): ByteArray {
    val dataSize = samples.size * 2
    val out = ByteArrayOutputStream(44 + dataSize)
    fun writeIntLE(v: Int) = out.write(byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte()))
    fun writeShortLE(v: Int) = out.write(byteArrayOf(v.toByte(), (v shr 8).toByte()))
    out.write("RIFF".toByteArray()); writeIntLE(36 + dataSize); out.write("WAVE".toByteArray())
    out.write("fmt ".toByteArray()); writeIntLE(16); writeShortLE(1); writeShortLE(1)
    writeIntLE(16_000); writeIntLE(32_000); writeShortLE(2); writeShortLE(16)
    out.write("data".toByteArray()); writeIntLE(dataSize)
    val buffer = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
    samples.forEach { buffer.putShort((it.coerceIn(-1f, 1f) * 32767).toInt().toShort()) }
    out.write(buffer.array())
    return out.toByteArray()
}

/** Decodes the video's audio track sequentially into mono float windows. */
private class AudioWindowDecoder(context: Context, uri: Uri) {
    private val extractor = MediaExtractor()
    private var codec: MediaCodec? = null
    private var sampleRate = 44_100
    private var channels = 2
    private var pcmFloat = false
    var nextWindowStartMs: Long = 0
        private set
    private var pending = FloatArray(0)
    private var pendingStartMs: Long = 0
    private var inputEos = false
    private var outputEos = false

    init {
        extractor.setDataSource(context, uri, null)
        var track = -1
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) { track = i; break }
        }
        check(track >= 0) { "no audio track" }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        codec = MediaCodec.createDecoderByType(mime).apply {
            configure(format, null, null, 0)
            start()
        }
    }

    fun seekTo(positionMs: Long) {
        extractor.seekTo(positionMs * 1000, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        codec?.flush()
        pending = FloatArray(0)
        pendingStartMs = positionMs
        nextWindowStartMs = positionMs
        inputEos = false
        outputEos = false
    }

    /** Returns (windowStartMs, mono samples resampled to 16 kHz), or null at end. */
    fun readWindow(durationMs: Long): Pair<Long, FloatArray>? {
        val needed = (sampleRate * durationMs / 1000).toInt()
        val collected = ArrayList<Float>(needed + sampleRate)
        pending.forEach { collected.add(it) }
        val windowStart = pendingStartMs
        pending = FloatArray(0)
        val info = MediaCodec.BufferInfo()
        val codec = codec ?: return null
        while (collected.size < needed && !outputEos) {
            if (!inputEos) {
                val inIndex = codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val buffer = codec.getInputBuffer(inIndex)!!
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEos = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIndex = codec.dequeueOutputBuffer(info, 10_000)
            when {
                outIndex >= 0 -> {
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputEos = true
                    val buffer = codec.getOutputBuffer(outIndex)!!
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    appendMono(buffer, collected)
                    codec.releaseOutputBuffer(outIndex, false)
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    pcmFloat = format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        format.getInteger(MediaFormat.KEY_PCM_ENCODING) == 4 // ENCODING_PCM_FLOAT
                }
            }
        }
        if (collected.isEmpty()) return null
        val windowSamples: FloatArray
        if (collected.size > needed) {
            windowSamples = FloatArray(needed) { collected[it] }
            pending = FloatArray(collected.size - needed) { collected[needed + it] }
            pendingStartMs = windowStart + durationMs
        } else {
            windowSamples = FloatArray(collected.size) { collected[it] }
            pendingStartMs = windowStart + collected.size * 1000L / sampleRate
        }
        nextWindowStartMs = pendingStartMs
        return windowStart to resampleTo16k(windowSamples, sampleRate)
    }

    private fun appendMono(buffer: ByteBuffer, out: ArrayList<Float>) {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        if (pcmFloat) {
            val floats = buffer.asFloatBuffer()
            var i = 0
            while (i + channels <= floats.remaining()) {
                var sum = 0f
                for (c in 0 until channels) sum += floats.get(i + c)
                out.add(sum / channels)
                i += channels
            }
        } else {
            val shorts = buffer.asShortBuffer()
            var i = 0
            while (i + channels <= shorts.remaining()) {
                var sum = 0f
                for (c in 0 until channels) sum += shorts.get(i + c) / 32768f
                out.add(sum / channels)
                i += channels
            }
        }
    }

    private fun resampleTo16k(input: FloatArray, fromRate: Int): FloatArray {
        if (fromRate == 16_000) return input
        val outSize = (input.size.toLong() * 16_000 / fromRate).toInt()
        return FloatArray(outSize) { i ->
            val pos = i.toDouble() * fromRate / 16_000
            val idx = pos.toInt().coerceAtMost(input.size - 1)
            val frac = (pos - idx).toFloat()
            val next = input[(idx + 1).coerceAtMost(input.size - 1)]
            input[idx] * (1 - frac) + next * frac
        }
    }

    fun release() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { extractor.release() }
    }
}

private fun transcribeOffline(handle: Long, samples16k: FloatArray): List<Triple<Long, Long, String>> {
    val raw = WhisperNative.nativeTranscribe(handle, samples16k)
    return raw.lineSequence().mapNotNull { line ->
        val parts = line.split("\t", limit = 3)
        if (parts.size < 3) null
        else Triple(parts[0].toLongOrNull() ?: 0L, parts[1].toLongOrNull() ?: 0L, parts[2].trim())
            .takeIf { it.third.isNotEmpty() }
    }.toList()
}

/** Downloads the multilingual whisper tiny q5_1 model (~32 MB) once. */
private fun ensureWhisperModel(context: Context, onStatus: (String) -> Unit): File? {
    val file = File(context.filesDir, "ggml-tiny-q5_1.bin")
    if (file.exists() && file.length() > 30_000_000) return file
    return runCatching {
        val connection = URL(
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin",
        ).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", "SharpPlayer/1.0")
        val total = connection.contentLengthLong
        val tmp = File(context.filesDir, "ggml-tiny-q5_1.bin.tmp")
        connection.inputStream.use { input ->
            tmp.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var done = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    done += read
                    if (total > 0) {
                        onStatus("تنزيل موديل الترجمة بدون إنترنت: ${done * 100 / total}%")
                    }
                }
            }
        }
        check(tmp.length() > 30_000_000) { "model download incomplete" }
        tmp.renameTo(file)
        file
    }.getOrNull()
}
