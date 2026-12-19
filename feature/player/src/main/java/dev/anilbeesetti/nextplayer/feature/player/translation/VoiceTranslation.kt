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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import org.json.JSONArray
import org.json.JSONObject

private const val PREFS = "sharp_player_translation"
private const val KEY_GROQ = "groq_api_key"
private const val WINDOW_MS = 20_000L
private const val MAX_AHEAD_MS = 60_000L

/** User-supplied free Groq API key, stored only in the app's private prefs. */
object GroqKeyStore {
    // Bumped on every save so the overlay restarts the engine with the new
    // key even when the mode itself did not change (e.g. replacing a bad key
    // while voice mode was already selected).
    var version by mutableStateOf(0)
        private set

    fun get(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_GROQ, "").orEmpty().filterNot { it.isWhitespace() }

    fun set(context: Context, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_GROQ, key.filterNot { it.isWhitespace() }).apply()
        version++
    }
}

object WhisperNative {
    init { System.loadLibrary("sharpwhisper") }
    external fun nativeInit(modelPath: String): Long
    external fun nativeTranscribe(handle: Long, samples: FloatArray): String
    external fun nativeFree(handle: Long)
}

private data class VoiceCue(val startMs: Long, val endMs: Long, val text: String)

/** Transcription result; [lang] is whisper's detected source language (offline only). */
private data class Transcribed(
    val lang: String?,
    val segments: List<Triple<Long, Long, String>>,
)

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

    // currentMediaItem is not snapshot state: track it with a listener so
    // the engine starts even if the overlay composed before the media was
    // set, and restarts on the next video in a playlist.
    var uri by remember(player) {
        mutableStateOf(player.currentMediaItem?.localConfiguration?.uri)
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                uri = mediaItem?.localConfiguration?.uri
            }
        }
        player.addListener(listener)
        uri = player.currentMediaItem?.localConfiguration?.uri
        onDispose { player.removeListener(listener) }
    }
    val keyVersion = GroqKeyStore.version
    var errorNote by remember(uri, mode, keyVersion) { mutableStateOf("") }
    var cues by remember(uri, mode, keyVersion) { mutableStateOf<List<VoiceCue>>(emptyList()) }
    var shown by remember(uri, mode, keyVersion) { mutableStateOf("") }
    var hasShownCue by remember(uri, mode, keyVersion) { mutableStateOf(false) }

    LaunchedEffect(uri, mode, keyVersion) {
        val currentUri = uri ?: return@LaunchedEffect
        val key = GroqKeyStore.get(context)
        if (mode == TranslationMode.VOICE && key.isBlank()) {
            errorNote = "حط مفتاح Groq المجاني من زرار الترجمة"
            delay(12_000)
            errorNote = ""
            return@LaunchedEffect
        }
        withContext(Dispatchers.IO) {
            runVoiceEngine(context, player, currentUri, key, offline = mode == TranslationMode.VOICE_OFFLINE,
                onError = { msg ->
                    errorNote = msg
                },
                onCues = { new -> cues = (cues + new).takeLast(60) },
                onReset = { cues = emptyList() },
            )
        }
    }

    // Auto-clear the error note, but keep it long enough to actually read.
    LaunchedEffect(errorNote) {
        if (errorNote.isNotBlank()) {
            delay(12_000)
            errorNote = ""
        }
    }

    LaunchedEffect(uri, mode, keyVersion) {
        while (isActive) {
            val pos = player.currentPosition
            // On-device transcription can lag playback; keep a cue visible
            // for a while after its end instead of dropping it unseen.
            shown = cues.lastOrNull { pos >= it.startMs - 500 && pos <= it.endMs + 15_000 }?.text.orEmpty()
            if (shown.isNotBlank()) hasShownCue = true
            delay(200)
        }
    }

    Box(modifier.fillMaxSize()) {
        // Small loading spinner on the side until the first translation
        // appears (covers the offline model download too), then it is gone
        // and only the Arabic translation shows.
        if (!hasShownCue && errorNote.isBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(top = 56.dp, start = 16.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50))
                    .padding(8.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    color = Color.White,
                    strokeWidth = 3.dp,
                )
            }
        }
        if (errorNote.isNotBlank()) {
            Text(
                text = errorNote,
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
    onError: (String) -> Unit,
    onCues: (List<VoiceCue>) -> Unit,
    onReset: () -> Unit,
) = coroutineScope {
    if (offline) {
        // One-time ML Kit model downloads (en/fr/pt -> Arabic) run alongside
        // the whisper model download/transcription instead of blocking it.
        launch(Dispatchers.IO) { OfflineNeuralTranslator.preDownload() }
    }
    runVoiceEngineInner(context, player, uri, key, offline, onError, onCues, onReset)
}

private suspend fun runVoiceEngineInner(
    context: Context,
    player: Player,
    uri: Uri,
    key: String,
    offline: Boolean,
    onError: (String) -> Unit,
    onCues: (List<VoiceCue>) -> Unit,
    onReset: () -> Unit,
) {
    var decoder: AudioWindowDecoder? = null
    var firstWindow = true
    var whisperHandle = 0L
    var lastPos = -1L
    var lastPosAt = 0L
    try {
        if (offline) {
            val model = ensureWhisperModel(context) ?: run {
                onError("موديل الصوت محتاج تنزيل مرة واحدة وانت متصل بالنت")
                return
            }
            whisperHandle = WhisperNative.nativeInit(model.absolutePath)
            if (whisperHandle == 0L) {
                onError("موديل الصوت ما اشتغلش على الجهاز")
                return
            }
        }
        while (true) {
            val pos = withContext(Dispatchers.Main) { player.currentPosition }
            val dec = decoder ?: AudioWindowDecoder(context, uri).also {
                it.seekTo(pos)
                decoder = it
            }
            // A real seek is a discontinuous jump in playback position;
            // merely lagging behind (slow on-device transcription) must not
            // wipe cues that have not been shown yet.
            val now = System.currentTimeMillis()
            val expected = if (lastPos >= 0) lastPos + (now - lastPosAt) else pos
            val jumped = lastPos >= 0 && kotlin.math.abs(pos - expected) > 4_000
            lastPos = pos
            lastPosAt = now
            if (jumped) {
                dec.seekTo(pos)
                onReset()
            } else if (dec.nextWindowStartMs < pos - 25_000) {
                // Too far behind to ever show: skip stale audio, keep cues.
                dec.seekTo(pos)
            }
            if (dec.nextWindowStartMs - pos > MAX_AHEAD_MS) {
                delay(2_000)
                continue
            }
            // First window is short in both modes so the first translation
            // appears after ~8 s of audio instead of waiting for 20 s.
            val windowMs = if (offline || firstWindow) 8_000L else WINDOW_MS
            val window = runCatching { dec.readWindow(windowMs) }.getOrElse { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                onError("مشكلة في فك صوت الفيديو، جرّب فيديو تاني")
                decoder?.release()
                decoder = null
                delay(5_000)
                continue
            } ?: run {
                delay(3_000)
                continue
            }
            val (startMs, samples16k) = window
            if (samples16k.size < 16_000) continue
            val result = runCatching {
                if (offline) {
                    transcribeOffline(whisperHandle, samples16k)
                } else {
                    Transcribed(null, transcribeWindow(key, samples16k))
                }
            }
            val transcribed = result.getOrElse { e ->
                onError(describeVoiceError(e, offline))
                delay(if (e.message?.contains("429") == true) 30_000 else 5_000)
                null
            } ?: continue
            val segments = transcribed.segments
            if (segments.isEmpty()) continue
            firstWindow = false
            val arabic = if (offline) {
                segments.map {
                    OfflineNeuralTranslator.translateToArabic(
                        context, it.third, transcribed.lang,
                    )
                }
            } else {
                translateSegments(context, key, segments.map { it.third })
            }
            onCues(
                segments.mapIndexed { i, (s, e, _) ->
                    VoiceCue(startMs + s, startMs + e, arabic.getOrElse(i) { "" })
                }.filter { it.text.isNotBlank() },
            )
        }
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        onError(describeVoiceError(e, offline))
    } finally {
        if (whisperHandle != 0L) WhisperNative.nativeFree(whisperHandle)
        decoder?.release()
    }
}

/** Clear Arabic reason for a voice-translation failure. */
private fun describeVoiceError(e: Throwable, offline: Boolean): String {
    val msg = e.message.orEmpty()
    return when {
        msg.contains("no audio track") -> "الفيديو ده مفيهوش مسار صوت"
        e is UnknownHostException || e is ConnectException ->
            "مفيش نت، اتأكد من الاتصال وجرّب تاني"
        e is SocketTimeoutException -> "النت بطيء والموديل ما ردش، جرّب تاني"
        msg.contains("401") || msg.contains("403") ->
            "مفتاح Groq غير صالح، غيّره من زرار الترجمة"
        msg.contains("429") -> "وصلت لحد الاستخدام المجاني مؤقتاً، استنى شوية"
        offline -> "مشكلة في موديل الصوت على الجهاز"
        msg.contains("HTTP 4") -> "الموديل رفض الطلب، اتأكد من مفتاح Groq"
        msg.contains("HTTP 5") -> "خدمة الترجمة واقعة مؤقتاً، جرّب بعد شوية"
        else -> "مشكلة في فك صوت الفيديو أو الاتصال بالموديل"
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
        val landedMs = extractor.sampleTime / 1000
        pendingStartMs = if (landedMs >= 0) landedMs else positionMs
        nextWindowStartMs = pendingStartMs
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

private fun transcribeOffline(handle: Long, samples16k: FloatArray): Transcribed {
    val raw = WhisperNative.nativeTranscribe(handle, samples16k)
    if (raw.startsWith("error\t")) error(raw.removePrefix("error\t").trim())
    var lang: String? = null
    val segments = raw.lineSequence().mapNotNull { line ->
        if (line.startsWith("lang\t")) {
            lang = line.removePrefix("lang\t").trim().ifBlank { null }
            return@mapNotNull null
        }
        val parts = line.split("\t", limit = 3)
        if (parts.size < 3) null
        else Triple(parts[0].toLongOrNull() ?: 0L, parts[1].toLongOrNull() ?: 0L, parts[2].trim())
            .takeIf { it.third.isNotEmpty() }
    }.toList()
    return Transcribed(lang, segments)
}

// Multilingual whisper base q5_1 (~60 MB): much stronger than tiny,
// especially French/Portuguese, while still keeping up on a Helio P60.
// (small q5_1 is ~190 MB and measured ~33 s per window on newer Helio-class
// phones, so it would fall steadily behind playback on the OPPO F7.)
private const val WHISPER_MODEL_FILE = "ggml-base-q5_1.bin"
private const val WHISPER_MODEL_MIN_BYTES = 55_000_000L

/** Downloads the multilingual whisper base q5_1 model (~60 MB) once. */
private fun ensureWhisperModel(context: Context): File? {
    // Migration: the old tiny model is no longer used; reclaim its space.
    File(context.filesDir, "ggml-tiny-q5_1.bin").delete()
    File(context.filesDir, "ggml-tiny-q5_1.bin.tmp").delete()
    val file = File(context.filesDir, WHISPER_MODEL_FILE)
    if (file.exists() && file.length() > WHISPER_MODEL_MIN_BYTES) return file
    file.delete() // incomplete/corrupt copy must never be treated as valid
    return runCatching {
        val connection = URL(
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$WHISPER_MODEL_FILE",
        ).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", "SharpPlayer/1.0")
        check(connection.responseCode in 200..299) { "model HTTP ${connection.responseCode}" }
        val total = connection.contentLengthLong
        val tmp = File(context.filesDir, "$WHISPER_MODEL_FILE.tmp")
        tmp.delete()
        try {
            connection.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                    }
                }
            }
            check(tmp.length() > WHISPER_MODEL_MIN_BYTES) { "model download incomplete" }
            check(total <= 0 || tmp.length() == total) { "model download truncated" }
            check(tmp.renameTo(file)) { "model install failed" }
            file
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }.getOrNull()
}

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { if (cont.isActive) cont.resume(it) }
    addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
    addOnCanceledListener { cont.cancel() }
}

/**
 * Real on-device neural translation to Arabic via ML Kit Translate.
 * Each language model (~30 MB) downloads once while online, then works
 * fully offline. Falls back to the bundled dictionary/cache if a model
 * is unavailable, so something still shows.
 */
private object OfflineNeuralTranslator {
    private val translators = mutableMapOf<String, Translator>()
    private val ready = mutableSetOf<String>()

    private fun translatorFor(sourceLang: String): Translator =
        synchronized(translators) {
            translators.getOrPut(sourceLang) {
                Translation.getClient(
                    TranslatorOptions.Builder()
                        .setSourceLanguage(sourceLang)
                        .setTargetLanguage(TranslateLanguage.ARABIC)
                        .build(),
                )
            }
        }

    private suspend fun isDownloaded(lang: String): Boolean = runCatching {
        RemoteModelManager.getInstance()
            .isModelDownloaded(TranslateRemoteModel.Builder(lang).build())
            .awaitTask()
    }.getOrDefault(false)

    /** Ensures source + Arabic models exist; downloads them if online. */
    private suspend fun ensureModels(sourceLang: String, timeoutMs: Long = 180_000): Boolean {
        if (sourceLang in ready) return true
        val ok = withTimeoutOrNull(timeoutMs) {
            runCatching {
                translatorFor(sourceLang)
                    .downloadModelIfNeeded(DownloadConditions.Builder().build())
                    .awaitTask()
                true
            }.getOrDefault(false)
        } ?: false
        if (ok) ready.add(sourceLang)
        return ok
    }

    /** Pre-downloads en/fr/pt -> Arabic models in the background, once. */
    suspend fun preDownload() {
        for (lang in listOf(
            TranslateLanguage.ENGLISH,
            TranslateLanguage.FRENCH,
            TranslateLanguage.PORTUGUESE,
        )) {
            if (lang !in ready && (!isDownloaded(lang) || !isDownloaded(TranslateLanguage.ARABIC))) {
                ensureModels(lang)
            } else {
                ready.add(lang)
            }
        }
    }

    suspend fun translateToArabic(
        context: Context,
        text: String,
        whisperLang: String?,
    ): String {
        val clean = text.trim()
        if (clean.isEmpty()) return ""
        // Prefer whisper's detected language; fall back to text detection.
        val detected = whisperLang?.let { TranslateLanguage.fromLanguageTag(it) }
            ?: TranslateLanguage.fromLanguageTag(detectLanguage(clean))
            ?: TranslateLanguage.ENGLISH
        if (detected == TranslateLanguage.ARABIC) return clean

        val cache = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cacheKey = "mlkit_${detected}_${clean.hashCode()}"
        cache.getString(cacheKey, null)?.let { return it }

        // Short wait only: if the ML Kit model is still downloading in the
        // background, fall back now instead of stalling every segment.
        if (ensureModels(detected, timeoutMs = 3_000)) {
            val translated = withTimeoutOrNull(30_000) {
                runCatching { translatorFor(detected).translate(clean).awaitTask() }
                    .getOrNull()
            }
            if (!translated.isNullOrBlank()) {
                cache.edit().putString(cacheKey, translated).apply()
                return translated
            }
        }
        // Fallback: cached results + bundled dictionary, so something shows.
        return translateCue(context, clean, TranslationMode.OFFLINE)
    }
}
