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
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioDecoder
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary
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
import java.io.IOException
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
import javax.net.ssl.SSLException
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

/** User-supplied Deepgram API key (alternative online provider). */
object DeepgramKeyStore {
    var version by mutableStateOf(0)
        private set

    fun get(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DEEPGRAM, "").orEmpty().filterNot { it.isWhitespace() }

    fun set(context: Context, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DEEPGRAM, key.filterNot { it.isWhitespace() }).apply()
        version++
    }
}

private const val KEY_DEEPGRAM = "deepgram_api_key"

/** Audio decoding failure with a user-readable Arabic reason. */
private class DecodeException(message: String) : Exception(message)

/** Online provider HTTP failure; message carries provider + code + detail. */
private class ProviderException(
    val provider: String,
    val code: Int,
    detail: String,
) : Exception("$provider HTTP $code $detail")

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
    val keyVersion = GroqKeyStore.version * 1000 + DeepgramKeyStore.version
    var errorNote by remember(uri, mode, keyVersion) { mutableStateOf("") }
    var cues by remember(uri, mode, keyVersion) { mutableStateOf<List<VoiceCue>>(emptyList()) }
    var shown by remember(uri, mode, keyVersion) { mutableStateOf("") }
    var hasShownCue by remember(uri, mode, keyVersion) { mutableStateOf(false) }

    LaunchedEffect(uri, mode, keyVersion) {
        val currentUri = uri ?: return@LaunchedEffect
        val groqKey = GroqKeyStore.get(context)
        val deepgramKey = DeepgramKeyStore.get(context)
        if (mode == TranslationMode.VOICE && groqKey.isBlank() && deepgramKey.isBlank()) {
            errorNote = "حط مفتاح Groq أو Deepgram المجاني من زرار الترجمة"
            delay(12_000)
            errorNote = ""
            return@LaunchedEffect
        }
        withContext(Dispatchers.IO) {
            runVoiceEngine(context, player, currentUri, groqKey, deepgramKey, offline = mode == TranslationMode.VOICE_OFFLINE,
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
    groqKey: String,
    deepgramKey: String,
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
    runVoiceEngineInner(context, player, uri, groqKey, deepgramKey, offline, onError, onCues, onReset)
}

private suspend fun runVoiceEngineInner(
    context: Context,
    player: Player,
    uri: Uri,
    groqKey: String,
    deepgramKey: String,
    offline: Boolean,
    onError: (String) -> Unit,
    onCues: (List<VoiceCue>) -> Unit,
    onReset: () -> Unit,
) {
    var decoder: WindowDecoder? = null
    var preferFfmpeg = false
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
            val dec = decoder ?: run {
                val opened = runCatching { openWindowDecoder(context, uri, preferFfmpeg) }
                val d = opened.getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    onError(e.message ?: "فك صوت الفيديو فشل (${e.javaClass.simpleName})")
                    delay(8_000)
                    null
                } ?: continue
                d.seekTo(pos)
                decoder = d
                d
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
                decoder?.release()
                decoder = null
                if (!preferFfmpeg) {
                    // MediaCodec path failed mid-stream: retry the same
                    // video through the bundled FFmpeg decoder.
                    preferFfmpeg = true
                    onError("فك الصوت العادي وقف، بجرب فك بديل (FFmpeg)")
                    delay(1_000)
                } else {
                    onError(e.message ?: "فك صوت الفيديو وقف (${e.javaClass.simpleName})")
                    delay(8_000)
                }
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
                    Transcribed(null, transcribeOnline(groqKey, deepgramKey, samples16k))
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
                translateSegments(context, groqKey, segments.map { it.third })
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

/** Clear Arabic reason, with provider and code, for a voice failure. */
private fun describeVoiceError(e: Throwable, offline: Boolean): String {
    if (e is DecodeException) return e.message.orEmpty()
    if (e is ProviderException) {
        val detail = e.message.orEmpty().substringAfter("HTTP ${e.code}").trim().take(90)
        return when (e.code) {
            401, 403 -> "${e.provider} رفض المفتاح (${e.code})، اتأكد من المفتاح من زرار الترجمة"
            402, 429 -> "${e.provider}: خلص الرصيد المجاني أو حد الاستخدام (${e.code})"
            400, 413, 415 -> "${e.provider} رفض الصوت (${e.code}) $detail"
            in 500..599 -> "${e.provider} واقع مؤقتا (${e.code})، جرّب بعد شوية"
            else -> "${e.provider} رد بخطأ (${e.code}) $detail"
        }
    }
    return when {
        e is UnknownHostException -> "مفيش نت أو DNS واقف، اتأكد من الاتصال"
        e is ConnectException -> "مش قادر أوصل للموديل، اتأكد من النت"
        e is SocketTimeoutException -> "الموديل ما ردش في الوقت، النت بطيء"
        e is SSLException -> "مشكلة أمان اتصال (SSL) مع الموديل: ${e.javaClass.simpleName}"
        offline -> "مشكلة في موديل الصوت على الجهاز (${e.javaClass.simpleName})"
        e is IOException -> "الاتصال بالموديل انقطع (${e.javaClass.simpleName})"
        else -> "خطأ ترجمة غير متوقع (${e.javaClass.simpleName}: ${e.message.orEmpty().take(80)})"
    }
}

/** POSTs bytes with a fixed length (no chunked encoding) and returns code+body. */
private fun postBytes(
    url: String,
    headers: Map<String, String>,
    contentType: String,
    body: ByteArray,
): Pair<Int, String> {
    val connection = URL(url).openConnection() as HttpURLConnection
    try {
        connection.requestMethod = "POST"
        connection.connectTimeout = 15_000
        connection.readTimeout = 45_000
        connection.doOutput = true
        connection.setFixedLengthStreamingMode(body.size)
        connection.setRequestProperty("Content-Type", contentType)
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", "SharpPlayer/1.0 (Android)")
        headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
        connection.outputStream.use { it.write(body) }
        val code = connection.responseCode
        val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        return code to text
    } finally {
        connection.disconnect()
    }
}

private fun providerError(provider: String, code: Int, body: String): ProviderException {
    val detail = runCatching {
        val json = JSONObject(body)
        json.optJSONObject("error")?.optString("message")
            ?: json.optString("err_msg").ifBlank { null }
            ?: json.optString("message").ifBlank { null }
            ?: body.take(120)
    }.getOrDefault(body.take(120))
    return ProviderException(provider, code, detail.orEmpty())
}

/**
 * Online transcription: Deepgram Nova-3 when its key is set, otherwise
 * Groq Whisper large-v3. One retry on transient network/server failures.
 */
private fun transcribeOnline(
    groqKey: String,
    deepgramKey: String,
    samples16k: FloatArray,
): List<Triple<Long, Long, String>> {
    var lastError: Exception? = null
    repeat(2) { attempt ->
        try {
            return if (deepgramKey.isNotBlank()) {
                transcribeDeepgram(deepgramKey, samples16k)
            } else {
                transcribeGroq(groqKey, samples16k)
            }
        } catch (e: Exception) {
            lastError = e
            val transient = e is SocketTimeoutException || e is IOException ||
                (e is ProviderException && e.code in 500..599)
            if (!transient || attempt == 1) throw e
            Thread.sleep(2_000)
        }
    }
    throw lastError ?: IllegalStateException("transcription failed")
}

/** Groq Whisper large-v3, language auto-detect; (startMs, endMs, text) segments. */
private fun transcribeGroq(key: String, samples16k: FloatArray): List<Triple<Long, Long, String>> {
    val wav = encodeWav16k(samples16k)
    val boundary = "SharpPlayerBoundary${System.nanoTime()}"
    val body = ByteArrayOutputStream().apply {
        fun field(name: String, value: String) {
            write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        field("model", "whisper-large-v3")
        field("response_format", "verbose_json")
        field("temperature", "0")
        write(
            ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; " +
                "filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\n").toByteArray(),
        )
        write(wav)
        write("\r\n--$boundary--\r\n".toByteArray())
    }.toByteArray()
    val (code, text) = postBytes(
        "https://api.groq.com/openai/v1/audio/transcriptions",
        mapOf("Authorization" to "Bearer $key"),
        "multipart/form-data; boundary=$boundary",
        body,
    )
    if (code !in 200..299) throw providerError("Groq", code, text)
    val json = JSONObject(text)
    val segments = json.optJSONArray("segments")
    if (segments == null || segments.length() == 0) {
        val transcript = json.optString("text").trim()
        return if (transcript.isEmpty()) emptyList() else listOf(Triple(0L, WINDOW_MS, transcript))
    }
    return buildList {
        for (i in 0 until segments.length()) {
            val seg = segments.getJSONObject(i)
            val segText = seg.optString("text").trim()
            if (segText.isNotEmpty()) {
                add(
                    Triple(
                        (seg.optDouble("start", 0.0) * 1000).toLong(),
                        (seg.optDouble("end", 0.0) * 1000).toLong(),
                        segText,
                    ),
                )
            }
        }
    }
}

/**
 * Deepgram Nova-3 pre-recorded API (developers.deepgram.com/docs/pre-recorded-audio):
 * POST /v1/listen with Authorization: Token, raw WAV body, language=multi
 * for auto-detection across languages, utterances for timed segments.
 */
private fun transcribeDeepgram(key: String, samples16k: FloatArray): List<Triple<Long, Long, String>> {
    val wav = encodeWav16k(samples16k)
    val (code, text) = postBytes(
        "https://api.deepgram.com/v1/listen?model=nova-3&language=multi&smart_format=true&utterances=true",
        mapOf("Authorization" to "Token $key"),
        "audio/wav",
        wav,
    )
    if (code !in 200..299) throw providerError("Deepgram", code, text)
    val results = JSONObject(text).optJSONObject("results")
    val utterances = results?.optJSONArray("utterances")
    if (utterances != null && utterances.length() > 0) {
        return buildList {
            for (i in 0 until utterances.length()) {
                val utt = utterances.getJSONObject(i)
                val uttText = utt.optString("transcript").trim()
                if (uttText.isNotEmpty()) {
                    add(
                        Triple(
                            (utt.optDouble("start", 0.0) * 1000).toLong(),
                            (utt.optDouble("end", 0.0) * 1000).toLong(),
                            uttText,
                        ),
                    )
                }
            }
        }
    }
    val alternative = results?.optJSONArray("channels")?.optJSONObject(0)
        ?.optJSONArray("alternatives")?.optJSONObject(0)
    val transcript = alternative?.optString("transcript")?.trim().orEmpty()
    return if (transcript.isEmpty()) emptyList() else listOf(Triple(0L, WINDOW_MS, transcript))
}

/** Translates segment lines to Arabic with a strong LLM on the same Groq key. */
private fun translateSegments(context: Context, key: String, lines: List<String>): List<String> {
    if (key.isBlank()) {
        // Deepgram-only setup: translate with the free online translator.
        return lines.map { translateCue(context, it, TranslationMode.ONLINE) }
    }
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

/**
 * Decodes the video's audio track sequentially into mono float windows.
 * Two paths: Android MediaCodec first, and the FFmpeg decoder bundled
 * with the player (nextlib) as a fallback for codecs MediaCodec cannot
 * handle on this device (AC3/EAC3/DTS/Opus/Vorbis/FLAC and friends).
 */
private interface WindowDecoder {
    val nextWindowStartMs: Long
    fun seekTo(positionMs: Long)
    fun readWindow(durationMs: Long): Pair<Long, FloatArray>?
    fun release()
}

private abstract class BaseWindowDecoder(
    protected val extractor: MediaExtractor,
    protected val mime: String,
) : WindowDecoder {
    protected var sampleRate = 44_100
    protected var channels = 2
    override var nextWindowStartMs: Long = 0
        protected set
    private var pending = FloatArray(0)
    private var pendingStartMs: Long = 0

    /** One decode cycle; returns true at end of stream. */
    protected abstract fun pump(collected: ArrayList<Float>): Boolean
    protected abstract fun flushDecoder()

    override fun seekTo(positionMs: Long) {
        extractor.seekTo(positionMs * 1000, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        flushDecoder()
        pending = FloatArray(0)
        val landedMs = extractor.sampleTime / 1000
        pendingStartMs = if (landedMs >= 0) landedMs else positionMs
        nextWindowStartMs = pendingStartMs
    }

    override fun readWindow(durationMs: Long): Pair<Long, FloatArray>? {
        val needed = (sampleRate * durationMs / 1000).toInt().coerceAtLeast(1)
        val collected = ArrayList<Float>(needed + sampleRate)
        pending.forEach { collected.add(it) }
        val windowStart = pendingStartMs
        pending = FloatArray(0)
        var eos = false
        var lastProgressAt = System.currentTimeMillis()
        var lastSize = collected.size
        while (collected.size < needed && !eos) {
            eos = pump(collected)
            if (collected.size != lastSize) {
                lastSize = collected.size
                lastProgressAt = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - lastProgressAt > 12_000) {
                throw DecodeException("فك صوت الفيديو وقف ومبيتقدمش ($mime)")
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

    /** Interleaved PCM of any common encoding -> mono floats. */
    protected fun appendMonoPcm(buffer: ByteBuffer, pcmEncoding: Int, out: ArrayList<Float>) {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val bytesPerSample = when (pcmEncoding) {
            3 -> 1 // ENCODING_PCM_8BIT (unsigned)
            21 -> 3 // ENCODING_PCM_24BIT_PACKED
            22, 4 -> 4 // ENCODING_PCM_32BIT / ENCODING_PCM_FLOAT
            else -> 2 // ENCODING_PCM_16BIT
        }
        val frameSize = bytesPerSample * channels
        if (frameSize <= 0) return
        var offset = buffer.position()
        val limit = buffer.limit()
        while (offset + frameSize <= limit) {
            var sum = 0f
            for (c in 0 until channels) {
                val o = offset + c * bytesPerSample
                sum += when (pcmEncoding) {
                    3 -> ((buffer.get(o).toInt() and 0xFF) - 128) / 128f
                    21 -> {
                        val v = (buffer.get(o).toInt() and 0xFF) or
                            ((buffer.get(o + 1).toInt() and 0xFF) shl 8) or
                            (buffer.get(o + 2).toInt() shl 16)
                        v / 8_388_608f
                    }
                    22 -> buffer.getInt(o) / 2_147_483_648f
                    4 -> buffer.getFloat(o)
                    else -> buffer.getShort(o) / 32768f
                }
            }
            out.add(sum / channels)
            offset += frameSize
        }
    }

    private fun resampleTo16k(input: FloatArray, fromRate: Int): FloatArray {
        if (fromRate == 16_000 || input.isEmpty()) return input
        val outSize = (input.size.toLong() * 16_000 / fromRate).toInt()
        return FloatArray(outSize) { i ->
            val pos = i.toDouble() * fromRate / 16_000
            val idx = pos.toInt().coerceAtMost(input.size - 1)
            val frac = (pos - idx).toFloat()
            val next = input[(idx + 1).coerceAtMost(input.size - 1)]
            input[idx] * (1 - frac) + next * frac
        }
    }

    override fun release() {
        runCatching { extractor.release() }
    }
}

private class MediaCodecWindowDecoder(
    extractor: MediaExtractor,
    mime: String,
    format: MediaFormat,
) : BaseWindowDecoder(extractor, mime) {
    private var codec: MediaCodec
    private var pcmEncoding = 2 // ENCODING_PCM_16BIT
    private var inputEos = false
    private var outputEos = false

    init {
        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        codec = try {
            MediaCodec.createDecoderByType(mime)
        } catch (e: Exception) {
            throw DecodeException("كودك الصوت $mime مش مدعوم على الجهاز")
        }
        try {
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            runCatching { codec.release() }
            throw DecodeException("فك الصوت $mime فشل يبدأ (${e.javaClass.simpleName})")
        }
    }

    override fun flushDecoder() {
        runCatching { codec.flush() }
        inputEos = false
        outputEos = false
    }

    override fun pump(collected: ArrayList<Float>): Boolean {
        if (!inputEos) {
            val inIndex = codec.dequeueInputBuffer(10_000)
            if (inIndex >= 0) {
                val buffer = codec.getInputBuffer(inIndex)
                    ?: throw DecodeException("فك الصوت $mime: مفيش بافر إدخال")
                val sampleSize = extractor.sampleSize
                if (sampleSize > buffer.capacity()) {
                    throw DecodeException("عينة صوت $mime أكبر من بافر فك الصوت")
                }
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
        val info = MediaCodec.BufferInfo()
        val outIndex = codec.dequeueOutputBuffer(info, 10_000)
        when {
            outIndex >= 0 -> {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputEos = true
                val buffer = codec.getOutputBuffer(outIndex)
                if (buffer != null && info.size > 0) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    appendMonoPcm(buffer, pcmEncoding, collected)
                }
                codec.releaseOutputBuffer(outIndex, false)
            }
            outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                val format = codec.outputFormat
                if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                }
                if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
                if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    pcmEncoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                }
            }
        }
        return outputEos
    }

    override fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        super.release()
    }
}

@OptIn(UnstableApi::class)
private class FfmpegWindowDecoder(
    extractor: MediaExtractor,
    mime: String,
    format: MediaFormat,
) : BaseWindowDecoder(extractor, mime) {
    private var decoder: FfmpegAudioDecoder
    private var inputEos = false
    private var outputEos = false

    init {
        if (!FfmpegLibrary.isAvailable() || !FfmpegLibrary.supportsFormat(mime)) {
            throw DecodeException("فك FFmpeg مش بيدعم كودك الصوت $mime")
        }
        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val csd = buildList {
            var i = 0
            while (format.containsKey("csd-$i")) {
                format.getByteBuffer("csd-$i")?.let { buf ->
                    val copy = ByteArray(buf.remaining())
                    buf.duplicate().get(copy)
                    add(copy)
                }
                i++
            }
        }
        val media3Format = Format.Builder()
            .setSampleMimeType(mime)
            .setSampleRate(sampleRate)
            .setChannelCount(channels)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .setInitializationData(csd)
            .build()
        decoder = try {
            FfmpegAudioDecoder(media3Format)
        } catch (e: Exception) {
            throw DecodeException("فك FFmpeg للصوت $mime فشل يبدأ (${e.javaClass.simpleName})")
        }
    }

    override fun flushDecoder() {
        runCatching { decoder.flush() }
        inputEos = false
        outputEos = false
    }

    override fun pump(collected: ArrayList<Float>): Boolean {
        if (!inputEos) {
            val input = decoder.dequeueInputBuffer()
            if (input != null) {
                val sampleSize = extractor.sampleSize
                if (sampleSize < 0) {
                    input.clear()
                    input.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                    decoder.queueInputBuffer(input)
                    inputEos = true
                } else {
                    input.ensureSpaceForWrite(sampleSize.toInt())
                    val size = extractor.readSampleData(input.data!!, 0)
                    if (size < 0) {
                        input.clear()
                        input.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                        decoder.queueInputBuffer(input)
                        inputEos = true
                    } else {
                        input.data!!.position(0)
                        input.data!!.limit(size)
                        input.timeUs = extractor.sampleTime
                        decoder.queueInputBuffer(input)
                        extractor.advance()
                    }
                }
            }
        }
        val output = decoder.dequeueOutputBuffer()
        if (output != null) {
            if (output.isEndOfStream) outputEos = true
            if (decoder.sampleRate > 0) sampleRate = decoder.sampleRate
            if (decoder.channelCount > 0) channels = decoder.channelCount
            val data = output.data
            if (data != null && data.hasRemaining()) {
                appendMonoPcm(data, 2, collected)
            }
            decoder.releaseOutputBuffer(output)
        }
        return outputEos
    }

    override fun release() {
        runCatching { decoder.release() }
        super.release()
    }
}

/**
 * Opens the best audio decoder for this video: every audio track is
 * tried, MediaCodec first (or FFmpeg first when [preferFfmpeg]), and a
 * failure names the exact codec and reason instead of a generic error.
 */
private fun openWindowDecoder(context: Context, uri: Uri, preferFfmpeg: Boolean): WindowDecoder {
    val probe = MediaExtractor()
    val tracks = try {
        try {
            probe.setDataSource(context, uri, null)
        } catch (e: SecurityException) {
            throw DecodeException("مفيش صلاحية وصول للفيديو ده لفك الصوت")
        } catch (e: Exception) {
            throw DecodeException(
                "مش قادر أفتح الفيديو لفك الصوت (${e.javaClass.simpleName})، " +
                    "ممكن صيغة الملف أو رابط النت مش مدعومة",
            )
        }
        buildList {
            for (i in 0 until probe.trackCount) {
                val format = probe.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) add(i to mime)
            }
        }
    } finally {
        probe.release()
    }
    if (tracks.isEmpty()) throw DecodeException("الفيديو ده مفيهوش مسار صوت")

    var lastError: String? = null
    for ((trackIndex, mime) in tracks) {
        val paths = if (preferFfmpeg) listOf("ffmpeg", "mediacodec") else listOf("mediacodec", "ffmpeg")
        for (path in paths) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                extractor.selectTrack(trackIndex)
                val format = extractor.getTrackFormat(trackIndex)
                return if (path == "ffmpeg") {
                    FfmpegWindowDecoder(extractor, mime, format)
                } else {
                    MediaCodecWindowDecoder(extractor, mime, format)
                }
            } catch (e: DecodeException) {
                lastError = e.message
                runCatching { extractor.release() }
            } catch (e: Exception) {
                lastError = "فك الصوت $mime فشل (${e.javaClass.simpleName})"
                runCatching { extractor.release() }
            }
        }
    }
    throw DecodeException(lastError ?: "فك صوت الفيديو فشل")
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
