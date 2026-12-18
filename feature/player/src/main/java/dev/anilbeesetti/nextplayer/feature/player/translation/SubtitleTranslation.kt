package dev.anilbeesetti.nextplayer.feature.player.translation

import android.content.Context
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
import dev.anilbeesetti.nextplayer.feature.player.state.CuesState
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class TranslationMode { OFF, ONLINE, OFFLINE, VOICE, VOICE_OFFLINE }

private const val PREFS = "sharp_player_translation"
private const val KEY_MODE = "mode"
private const val TARGET_LANG = "ar"

/**
 * Shared, persisted translation mode. The subtitle (CC) button menu writes
 * it and the overlay reads it, so choosing a mode inside the subtitle menu
 * starts translating immediately.
 */
object TranslationModeStore {
    var mode: TranslationMode by mutableStateOf(TranslationMode.OFF)
        private set

    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        mode = runCatching {
            // Written-subtitle translation modes were removed from the menu;
            // migrate any stored value to OFF.
            when (val stored = TranslationMode.valueOf(prefs.getString(KEY_MODE, TranslationMode.OFF.name)!!)) {
                TranslationMode.ONLINE, TranslationMode.OFFLINE -> TranslationMode.OFF
                else -> stored
            }
        }.getOrDefault(TranslationMode.OFF)
    }

    fun set(context: Context, newMode: TranslationMode) {
        init(context)
        mode = newMode
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, newMode.name).apply()
    }
}

/**
 * Sharp Player subtitle translation overlay.
 *
 * The mode is chosen from the subtitle (CC) button menu; choosing ONLINE or
 * OFFLINE starts translating the currently displayed subtitle cues
 * immediately and keeps translating new cues as they appear. ONLINE uses a
 * free translation endpoint and caches every result locally. OFFLINE uses
 * the cached results first and falls back to the bundled EN/FR/PT -> Arabic
 * dictionary pack.
 */
@Composable
fun SubtitleTranslationOverlay(
    cuesState: CuesState,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    remember { TranslationModeStore.init(context) }
    val mode = TranslationModeStore.mode
    val cueText = cuesState.currentCues?.cues
        ?.mapNotNull { it.text?.toString()?.trim() }
        ?.filter { it.isNotEmpty() }
        ?.joinToString("\n")
        .orEmpty()
    var translated by remember { mutableStateOf("") }

    LaunchedEffect(cueText, mode) {
        if ((mode != TranslationMode.ONLINE && mode != TranslationMode.OFFLINE) || cueText.isBlank()) {
            translated = ""
            return@LaunchedEffect
        }
        translated = withContext(Dispatchers.IO) {
            translateCue(context, cueText, mode)
        }
    }

    Box(modifier.fillMaxSize()) {
        if ((mode == TranslationMode.ONLINE || mode == TranslationMode.OFFLINE) && translated.isNotBlank()) {
            Text(
                text = translated,
                color = Color(0xFFFFE082),
                fontSize = 20.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 110.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
}

internal fun translateCue(context: Context, text: String, mode: TranslationMode): String {
    val clean = text.replace(Regex("<[^>]+>"), "").trim()
    if (clean.isEmpty()) return ""
    val sourceLang = detectLanguage(clean)
    if (sourceLang == TARGET_LANG) return clean

    val cache = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val cacheKey = "cache_${sourceLang}_${clean.hashCode()}"
    cache.getString(cacheKey, null)?.let { return it }

    if (mode == TranslationMode.ONLINE) {
        onlineTranslate(clean, sourceLang)?.let { result ->
            cache.edit().putString(cacheKey, result).apply()
            return result
        }
    }
    return offlineTranslate(clean, sourceLang)
}

private fun onlineTranslate(text: String, sourceLang: String): String? {
    // Primary: free Google Translate endpoint with automatic source detection.
    runCatching {
        val query = URLEncoder.encode(text, "UTF-8")
        val url = URL(
            "https://translate.googleapis.com/translate_a/single" +
                "?client=gtx&sl=auto&tl=$TARGET_LANG&dt=t&q=$query",
        )
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.setRequestProperty("User-Agent", "SharpPlayer/1.0")
        val body = connection.inputStream.bufferedReader().use { it.readText() }
        val segments = org.json.JSONArray(body).getJSONArray(0)
        val translated = buildString {
            for (i in 0 until segments.length()) {
                append(segments.getJSONArray(i).optString(0))
            }
        }
        if (translated.isNotBlank()) return translated
    }
    // Fallback: MyMemory free API (no key, daily quota).
    return runCatching {
        val query = URLEncoder.encode(text, "UTF-8")
        val url = URL(
            "https://api.mymemory.translated.net/get?q=$query&langpair=$sourceLang|$TARGET_LANG",
        )
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.setRequestProperty("User-Agent", "SharpPlayer/1.0")
        val body = connection.inputStream.bufferedReader().use { it.readText() }
        val translated = JSONObject(body)
            .getJSONObject("responseData")
            .getString("translatedText")
        translated.takeIf {
            it.isNotBlank() && !it.contains("QUERY LENGTH LIMIT") &&
                !it.contains("MYMEMORY WARNING")
        }
    }.getOrNull()
}

/** Lightweight stopword-based language detection for subtitle text. */
internal fun detectLanguage(text: String): String {
    val lower = " ${text.lowercase()} "
    if (lower.any { it in '\u0600'..'\u06FF' }) return "ar"
    val scores = mapOf(
        "en" to listOf(" the ", " and ", " you ", " is ", " to ", " of ", " i ", " it ", " that ", " was "),
        "fr" to listOf(" le ", " la ", " les ", " et ", " je ", " tu ", " est ", " que ", " dans ", " pas "),
        "pt" to listOf(" o ", " a ", " e ", " que ", " eu ", " você ", " não ", " de ", " em ", " isso "),
        "es" to listOf(" el ", " la ", " y ", " yo ", " que ", " en ", " es ", " no ", " los ", " del "),
        "de" to listOf(" der ", " die ", " und ", " ich ", " ist ", " nicht ", " das ", " ein ", " zu ", " den "),
        "it" to listOf(" il ", " e ", " che ", " io ", " non ", " di ", " un ", " è ", " le ", " per "),
    )
    return scores.maxByOrNull { (_, words) -> words.count { lower.contains(it) } }
        ?.takeIf { it.value.isNotEmpty() }
        ?.key ?: "en"
}

private fun offlineTranslate(text: String, sourceLang: String): String {
    val dictionary = OfflineDictionary.forLanguage(sourceLang)
    if (dictionary.isEmpty()) return text
    return text.split(Regex("\\s+")).joinToString(" ") { token ->
        val core = token.trim { !it.isLetter() }.lowercase()
        val translated = dictionary[core]
        if (translated == null) token else token.replace(core, translated, ignoreCase = true)
    }
}
