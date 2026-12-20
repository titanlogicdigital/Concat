// SPDX-License-Identifier: AGPL-3.0-or-later
// YouReel extras: Smart Trim (speech-only cuts) and Clean (Groq keeps complete takes).
// Both send the clip's audio to Groq: Whisper for word timings, the LLM for cleanup.
// No on-phone speech model download is needed.

package app.concat.editor.ui.editor

import android.app.Application
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.concat.editor.BuildConfig
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectView
import app.concat.editor.concat
import app.concat.editor.ui.Palette
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class YouReelSegment(
    val index: Int,
    val start: Double,
    val end: Double,
    val text: String,
    val group: Int = 0,
    val take: Int = 0,
    val clipId: String? = null,
)

data class YouReelUi(
    val clipId: String? = null,
    val apiKey: String = "",
    val keySaved: Boolean = false,
    val busy: Boolean = false,
    val stage: String = "",
    val error: String? = null,
    val message: String? = null,
    val segments: List<YouReelSegment> = emptyList(),
    val keep: Set<Int>? = null,
)

private data class SpokenWord(val start: Double, val end: Double, val text: String)

private data class Phrase(val start: Double, val end: Double, val text: String)

/**
 * YouReel's two workflow tools over the Concat engine: Auto Trim hears the
 * chosen clip through Groq Whisper and cuts everything that is not speech;
 * Clean sends the spoken phrases to Groq's LLM and keeps only the complete
 * takes. Both edit through the editor, one undoable step each.
 */
class YouReelViewModel(application: Application, private val path: String) : AndroidViewModel(application) {
    private val api = application.concat.api
    private val prefs = application.getSharedPreferences("youreel", Context.MODE_PRIVATE)
    private val mapKey = "map_${path.hashCode()}"
    private val _ui = MutableStateFlow(
        YouReelUi(
            apiKey = prefs.getString("groq_key", "").orEmpty().ifBlank { BuildConfig.GROQ_API_KEY },
            keySaved = !prefs.getString("groq_key", "").isNullOrBlank() || BuildConfig.GROQ_API_KEY.isNotBlank(),
            segments = loadMap(),
        )
    )
    val ui: StateFlow<YouReelUi> = _ui
    private var work: Job? = null

    private fun saveMap(rows: List<YouReelSegment>) {
        val arr = JSONArray()
        for (r in rows) {
            arr.put(
                JSONObject()
                    .put("i", r.index)
                    .put("s", r.start)
                    .put("e", r.end)
                    .put("tx", r.text)
                    .put("g", r.group)
                    .put("t", r.take)
                    .put("cid", r.clipId ?: "")
            )
        }
        prefs.edit().putString(mapKey, arr.toString()).apply()
    }

    private fun loadMap(): List<YouReelSegment> {
        val raw = prefs.getString(mapKey, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { idx ->
                val o = arr.getJSONObject(idx)
                YouReelSegment(
                    index = o.optInt("i", idx),
                    start = o.optDouble("s", 0.0),
                    end = o.optDouble("e", 0.0),
                    text = o.optString("tx", ""),
                    group = o.optInt("g", 0),
                    take = o.optInt("t", 0),
                    clipId = o.optString("cid", "").ifBlank { null },
                )
            }
        }.getOrDefault(emptyList())
    }

    /** Cleans using the saved backend transcript map (without re-transcribing if already mapped). */
    fun runCleanFromMap(editor: EditorViewModel) {
        val now = _ui.value
        if (now.busy) return
        val mapped = now.segments.filter { !it.clipId.isNullOrBlank() && it.text.isNotBlank() }
        if (mapped.isEmpty()) {
            run(editor, clean = true)
            return
        }
        val key = now.apiKey.trim()
        if (key.isBlank()) {
            _ui.update { it.copy(error = "Add your Groq API key first") }
            return
        }
        val view = editor.ui.value.view ?: return
        val liveIds = view.clips.map { it.id }.toSet()
        val liveMapped = mapped.filter { it.clipId in liveIds }
        if (liveMapped.isEmpty()) {
            run(editor, clean = true)
            return
        }
        editor.pause()
        _ui.update { it.copy(busy = true, stage = "AI cleaning from map", error = null, message = null) }
        work = viewModelScope.launch {
            try {
                val phrases = liveMapped.map { Phrase(it.start, it.end, it.text) }
                val keepIdx = withContext(Dispatchers.IO) { groqClean(key, phrases) }.toSet()
                val dropIds = liveMapped.mapIndexedNotNull { i, seg -> if (i !in keepIdx) seg.clipId else null }
                val keepClipIds = liveMapped.mapIndexedNotNull { i, seg -> if (i in keepIdx) seg.clipId else null }.toSet()
                if (dropIds.isNotEmpty()) {
                    _ui.update { it.copy(stage = "removing ${dropIds.size} clips") }
                    editor.edit("Clean") {
                        var fresh = api.get(path)
                        val existing = fresh.clips.map { it.id }.toSet()
                        val toDrop = dropIds.filter { it in existing }
                        if (toDrop.isNotEmpty()) fresh = api.apply(path, Commands.removeClips(toDrop, ripple = true))
                        fresh
                    }
                }
                val newSegs = liveMapped.filter { it.clipId in keepClipIds }
                saveMap(newSegs)
                _ui.update {
                    it.copy(
                        busy = false, stage = "", segments = newSegs,
                        keep = newSegs.indices.toSet(),
                        message = "Kept ${newSegs.size} of ${liveMapped.size} clips",
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(busy = false, stage = "", error = error.message ?: "Clean failed") }
            }
        }
    }

    fun chooseClip(id: String) = _ui.update { if (it.busy || it.clipId == id) it else it.copy(clipId = id, message = null, error = null) }
    fun setKeyDraft(value: String) = _ui.update { it.copy(apiKey = value, keySaved = false) }

    fun saveKey() {
        val key = _ui.value.apiKey.trim()
        prefs.edit().putString("groq_key", key).apply()
        _ui.update { it.copy(apiKey = key, keySaved = key.isNotBlank()) }
    }

    fun cancel() {
        work?.cancel()
        work = null
        _ui.update { it.copy(busy = false, stage = "") }
    }

    fun run(editor: EditorViewModel, clean: Boolean) {
        val now = _ui.value
        if (now.busy) return
        val view = editor.ui.value.view ?: return
        val clip = view.clip(now.clipId) ?: return
        if (clip.kind != ClipKind.Video) return
        val key = now.apiKey.trim()
        if (key.isBlank()) {
            _ui.update { it.copy(error = "Add your Groq API key first") }
            return
        }
        val media = view.mediaOf(clip)
        if (media == null || !File(media.path).exists()) {
            _ui.update { it.copy(error = "This clip's source file is missing") }
            return
        }
        editor.pause()
        _ui.update { it.copy(busy = true, stage = "reading audio", error = null, message = null, segments = emptyList(), keep = null) }
        val temp = File(getApplication<Application>().cacheDir, "youreel-${UUID.randomUUID()}.m4a")
        val sourcePath = media.path
        val speed = if (clip.speed > 0.0) clip.speed else 1.0
        work = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { extractAudio(sourcePath, clip, temp) }
                _ui.update { it.copy(stage = "transcribing with Groq") }
                val words = withContext(Dispatchers.IO) { groqTranscribe(key, temp, clip.duration * speed) }
                val phrases = phrasesFrom(words)
                if (phrases.isEmpty()) {
                    _ui.update { it.copy(busy = false, stage = "", error = "No speech found in this clip") }
                    return@launch
                }
                val keep = if (!clean) {
                    phrases.indices.toList()
                } else {
                    _ui.update { it.copy(stage = "AI cleaning") }
                    withContext(Dispatchers.IO) { groqClean(key, phrases) }
                }
                val chosen = keep.filter { it in phrases.indices }.toSet()
                applyPhrases(clip, editor, phrases, chosen)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(busy = false, stage = "", error = error.message ?: "YouReel failed") }
            } finally {
                runCatching { temp.delete() }
            }
        }
    }

    /** Copies just the audio track of the clip's source range into an .m4a, for Groq. */
    private fun extractAudio(sourcePath: String, clip: Clip, out: File) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(sourcePath)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    track = i
                    format = f
                    break
                }
            }
            if (track < 0 || format == null) throw IllegalStateException("This clip has no audio track")
            extractor.selectTrack(track)
            val speed = if (clip.speed > 0.0) clip.speed else 1.0
            val startUs = (clip.sourceStart * 1_000_000).toLong().coerceAtLeast(0L)
            val endUs = ((clip.sourceStart + clip.duration * speed) * 1_000_000).toLong()
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var written = 0
            try {
                val outTrack = muxer.addTrack(format)
                muxer.start()
                val buffer = ByteBuffer.allocate(256 * 1024)
                val info = MediaCodec.BufferInfo()
                while (true) {
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    val time = extractor.sampleTime
                    if (time >= endUs) break
                    if (time >= startUs - 20_000) {
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = (time - startUs).coerceAtLeast(0L)
                        info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        muxer.writeSampleData(outTrack, buffer, info)
                        written++
                    }
                    if (!extractor.advance()) break
                }
            } finally {
                runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
            if (written == 0) throw IllegalStateException("Could not read this clip's audio")
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun applyPhrases(clip: Clip, editor: EditorViewModel, phrases: List<Phrase>, chosen: Set<Int>) {
        val speed = if (clip.speed > 0.0) clip.speed else 1.0
        val ranges = ArrayList<Pair<Double, Double>>()
        for (i in chosen.sorted()) {
            val phrase = phrases[i]
            val a = (phrase.start / speed - 0.08).coerceAtLeast(0.0)
            val b = (phrase.end / speed + 0.08).coerceAtMost(clip.duration)
            if (b - a < 0.05) continue
            if (ranges.isNotEmpty() && a <= ranges.last().second + 0.04) {
                val last = ranges.removeAt(ranges.size - 1)
                ranges.add(last.first to maxOf(last.second, b))
            } else {
                ranges.add(a to b)
            }
        }
        val rows = groupTakes(phrases).mapIndexed { i, (phrase, grp, tk) ->
            YouReelSegment(i, phrase.start / speed, minOf(phrase.end / speed, clip.duration), phrase.text, grp, tk)
        }
        if (ranges.isEmpty()) {
            _ui.update { it.copy(busy = false, stage = "", error = "Nothing kept", segments = rows, keep = chosen) }
            return
        }
        _ui.update { it.copy(segments = rows, keep = chosen, stage = "cutting") }
        editor.edit("YouReel") {
            var result: ProjectView? = null
            try {
                val fresh = api.get(path)
                val clipNow = fresh.clip(clip.id) ?: throw IllegalStateException("Clip is gone")
                result = applyKeepRanges(fresh, clipNow, ranges)
                val afterClips = result.clips.filter { it.trackId == clipNow.trackId }.sortedBy { it.start }
                val mappedRows = rows.filter { it.index in chosen }.mapIndexed { idx, seg ->
                    seg.copy(clipId = afterClips.getOrNull(idx)?.id)
                }
                saveMap(mappedRows)
                _ui.update { it.copy(busy = false, stage = "", segments = mappedRows, message = "Kept ${chosen.size} of ${phrases.size} clips") }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(busy = false, stage = "", error = error.message ?: "Cut failed") }
                result = runCatching { api.get(path) }.getOrNull()
            }
            result
        }
    }

    /** Cuts every gap of [ranges] (seconds from the clip's start) out of the clip, from the end backwards. */
    private suspend fun applyKeepRanges(initial: ProjectView, clip: Clip, ranges: List<Pair<Double, Double>>): ProjectView {
        var view = initial
        val duration = clip.duration
        val gaps = ArrayList<Pair<Double, Double>>()
        var cursor = 0.0
        for ((a, b) in ranges) {
            if (a - cursor > 0.04) gaps.add(cursor to a)
            cursor = maxOf(cursor, b)
        }
        if (duration - cursor > 0.04) gaps.add(cursor to duration)
        if (gaps.isEmpty()) return view
        val trackId = clip.trackId
        val base = clip.start
        for ((ga, gb) in gaps.sortedByDescending { it.first }) {
            val g0 = base + ga
            val g1 = base + gb
            val cover = view.clips.filter { it.trackId == trackId }.firstOrNull { g0 >= it.start - 0.03 && g0 < it.end - 0.03 } ?: continue
            if (cover.start < g0 - 0.03) {
                view = api.apply(path, Commands.splitClips(listOf(cover.id), g0))
            }
            var piece = view.clips.filter { it.trackId == trackId && kotlin.math.abs(it.start - g0) < 0.09 }
                .minByOrNull { kotlin.math.abs(it.start - g0) } ?: continue
            if (g1 < piece.end - 0.03) {
                view = api.apply(path, Commands.splitClips(listOf(piece.id), g1))
                piece = view.clips.filter { it.trackId == trackId && kotlin.math.abs(it.start - g0) < 0.09 && it.end <= g1 + 0.09 }
                    .minByOrNull { kotlin.math.abs(it.end - g1) } ?: continue
            }
            view = api.apply(path, Commands.removeClips(listOf(piece.id), ripple = true))
        }
        return view
    }

    private companion object {
        const val GROQ_BASE = "https://api.groq.com/openai/v1"
        val TRANSCRIBE_MODELS = listOf("whisper-large-v3", "whisper-large-v3-turbo")
        val CLEAN_MODELS = listOf("openai/gpt-oss-120b", "qwen/qwen3.8-27b", "openai/gpt-oss-20b")
        val FILLER = Regex("^(um+|uh+|ah+|er+|hmm+|like|so|okay|ok|hello|testing|\\s|\\.|,)+$", RegexOption.IGNORE_CASE)
    }

    /** Sends the clip's audio to Groq Whisper and returns its words, seconds into the clip. */
    private fun groqTranscribe(key: String, audio: File, clipSourceDuration: Double): List<SpokenWord> {
        var lastError = "unknown error"
        for (model in TRANSCRIBE_MODELS) {
            val boundary = "----youreel" + UUID.randomUUID().toString().replace("-", "")
            var connection: HttpURLConnection? = null
            try {
                val fields = listOf(
                    "model" to model,
                    "response_format" to "verbose_json",
                    "timestamp_granularities[]" to "word",
                )
                val header = StringBuilder()
                for ((name, value) in fields) {
                    header.append("--").append(boundary).append("\r\n")
                    header.append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n\r\n")
                    header.append(value).append("\r\n")
                }
                header.append("--").append(boundary).append("\r\n")
                header.append("Content-Disposition: form-data; name=\"file\"; filename=\"audio.m4a\"\r\n")
                header.append("Content-Type: audio/mp4\r\n\r\n")
                val headerBytes = header.toString().toByteArray(Charsets.UTF_8)
                val trailerBytes = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
                val conn = (URL("$GROQ_BASE/audio/transcriptions").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 30000
                    readTimeout = 180000
                    doOutput = true
                    setFixedLengthStreamingMode(headerBytes.size.toLong() + audio.length() + trailerBytes.size.toLong())
                    setRequestProperty("Authorization", "Bearer $key")
                    setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    setRequestProperty("User-Agent", "youreel/1.0")
                }
                connection = conn
                conn.outputStream.use { out ->
                    out.write(headerBytes)
                    audio.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                        }
                    }
                    out.write(trailerBytes)
                }
                val code = conn.responseCode
                val reply = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                if (code !in 200..299) {
                    val detail = runCatching { JSONObject(reply).optJSONObject("error")?.optString("message") }.getOrNull()
                    lastError = "Groq HTTP $code" + if (detail.isNullOrBlank()) "" else ": $detail"
                    continue
                }
                val json = JSONObject(reply)
                val words = ArrayList<SpokenWord>()
                val array = json.optJSONArray("words")
                if (array != null) {
                    for (i in 0 until array.length()) {
                        val word = array.optJSONObject(i) ?: continue
                        val text = word.optString("word").trim()
                        if (text.isEmpty()) continue
                        val start = word.optDouble("start", Double.NaN)
                        val end = word.optDouble("end", Double.NaN)
                        if (start.isNaN() || end.isNaN() || end <= start) continue
                        words.add(SpokenWord(start.coerceIn(0.0, clipSourceDuration), end.coerceIn(0.0, clipSourceDuration), text))
                    }
                }
                if (words.isEmpty()) {
                    val segments = json.optJSONArray("segments")
                    if (segments != null) {
                        for (i in 0 until segments.length()) {
                            val segment = segments.optJSONObject(i) ?: continue
                            val text = segment.optString("text").trim()
                            val start = segment.optDouble("start", Double.NaN)
                            val end = segment.optDouble("end", Double.NaN)
                            if (text.isEmpty() || start.isNaN() || end.isNaN() || end <= start) continue
                            words.add(SpokenWord(start.coerceIn(0.0, clipSourceDuration), end.coerceIn(0.0, clipSourceDuration), text))
                        }
                    }
                }
                if (words.isEmpty() && json.optString("text").isNotBlank()) {
                    words.add(SpokenWord(0.0, clipSourceDuration, json.optString("text").trim()))
                }
                return words
            } catch (error: Exception) {
                lastError = error.message ?: "Groq request failed"
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
        throw IllegalStateException("Groq transcription failed: $lastError")
    }

    /** Groq picks which phrases are complete, clean takes (YouReel's Clean prompt). */
    private fun groqClean(key: String, phrases: List<Phrase>): List<Int> {
        val candidates = JSONArray()
        for ((i, phrase) in phrases.withIndex()) {
            val text = phrase.text.trim()
            if (text.isNotEmpty() && !FILLER.matches(text)) candidates.put(JSONObject().put("idx", i).put("text", text))
        }
        if (candidates.length() == 0) return emptyList()
        val prompt =
            "You are Tejas (@isketchyou), an art creator editing your own Hinglish/Hindi/English speaking A-roll.\n" +
                "You often stumble, repeat half-sentences, and do multiple takes of the same line. Apply these STRICT rules:\n" +
                "1. DROP all empty clips, noise, and 1-word stumbles/mic checks (e.g. 'वाटर', 'cheating at').\n" +
                "2. ONLY drop an incomplete/partial phrase if a MORE COMPLETE single-clip version of that same sentence exists in the list.\n" +
                "   - IMPORTANT: Sometimes one complete sentence is SPLIT across 2 separate clips (no single clip has both halves). In that case, DO NOT drop them — KEEP the cleanest take of each half so they form one complete sentence!\n" +
                "   - Example: if no single clip has the full line 'और पहली स्टेप है not to make portraits', KEEP the cleanest first half ('पहली step है') AND the cleanest second half ('not to make portraits').\n" +
                "3. When you have multiple attempts of the SAME idea with differences in completeness or stumbles, KEEP ONLY THE SINGLE MOST COMPLETE, CLEANEST VERSION and DROP all weaker/shorter attempts.\n" +
                "   - Example A: between 'और उसमी भी portraits सीखना बहुत मुश्किल है', 'watercolors और उसमें भी portraits सीखना बहुत मुश्किल है', and 'कलर्स और उसमें भी पोटरेट्स सीखना बहुत मुश्किल' -> KEEP ONLY 'watercolors और उसमें भी portraits सीखना बहुत मुश्किल है'.\n" +
                "   - Example B: between 'मुझे भी लगता था until मेरे class में', 'ऐसा मुझे भी लगता था अंटिल मेरे आर्ट क्लास में फाइनली शुरू कर दिया', and 'मुझे भी लगता था until मेरे art class में finally शुरू कर दिया' -> KEEP ONLY the full one starting with 'ऐसा'.\n" +
                "   - Example C: between 'कुछ charcoal portraits तो बनाए हैं...' (with stumbles) and 'charcoal portraits तो बनाये हैं मैंने but मैं बेसबरी से इंतजार कर रहा था कि कब watercolors में landscape की बाद portraits आएंगे' -> KEEP ONLY the clean full one.\n" +
                "   - Example D: between 'तुमारा पहला assignment है skin tones को समझना' and 'येस, तुम्हारा पहला assignment है skin tones को समझना' -> KEEP ONLY the one starting with 'येस,'.\n" +
                "4. When you have 2 or more IDENTICAL or NEAR-IDENTICAL complete-sentence retakes (word-for-word or nearly identical full lines), KEEP ALL OF THEM so you can compare emotion visually.\n" +
                "   - Example: two takes of \"here's the right way to do it\" -> KEEP BOTH.\n" +
                "   - Example: two takes of 'उसके लिए तुम्हें तीन types के face की study करनी है African, European और Asian' (even if one says American) -> KEEP BOTH.\n" +
                "   - Example: two takes of 'No cheating at all.' -> KEEP BOTH (drop 'cheating at').\n" +
                "5. Reply with ONLY valid JSON: {\"keep\": [idx1, idx2, ...]} in ascending order.\n\n" +
                "Clips:\n" + candidates.toString()
        var lastError = "unknown error"
        for (model in CLEAN_MODELS) {
            var connection: HttpURLConnection? = null
            try {
                val body = JSONObject()
                    .put("model", model)
                    .put("temperature", 0.1)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
                    .toString()
                val conn = (URL("$GROQ_BASE/chat/completions").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 30000
                    readTimeout = 120000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $key")
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("User-Agent", "youreel/1.0")
                }
                connection = conn
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val reply = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                if (code !in 200..299) {
                    val detail = runCatching { JSONObject(reply).optJSONObject("error")?.optString("message") }.getOrNull()
                    lastError = "Groq HTTP $code" + if (detail.isNullOrBlank()) "" else ": $detail"
                    continue
                }
                val content = JSONObject(reply).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content") ?: ""
                val match = Regex("\\{[\\s\\S]*\\}").find(content)
                if (match == null) {
                    lastError = "Groq replied without JSON"
                    continue
                }
                val array = JSONObject(match.value).optJSONArray("keep") ?: JSONArray()
                return (0 until array.length()).mapNotNull { i ->
                    val value = array.optInt(i, -1)
                    value.takeIf { it >= 0 }
                }
            } catch (error: Exception) {
                lastError = error.message ?: "Groq request failed"
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
        throw IllegalStateException("Clean failed: $lastError")
    }

    /** Words grouped into spoken phrases: a pause longer than 0.55s starts a new phrase. */
    private fun phrasesFrom(words: List<SpokenWord>): List<Phrase> {
        if (words.isEmpty()) return emptyList()
        val sorted = words.sortedBy { it.start }
        val out = ArrayList<Phrase>()
        var phraseStart = sorted[0].start
        var phraseEnd = sorted[0].end
        val parts = ArrayList<String>()
        parts.add(sorted[0].text)
        for (i in 1 until sorted.size) {
            val word = sorted[i]
            if (word.start - phraseEnd > 0.55) {
                out.add(Phrase(phraseStart, phraseEnd, parts.joinToString(" ")))
                phraseStart = word.start
                phraseEnd = word.end
                parts.clear()
                parts.add(word.text)
            } else {
                phraseEnd = maxOf(phraseEnd, word.end)
                parts.add(word.text)
            }
        }
        out.add(Phrase(phraseStart, phraseEnd, parts.joinToString(" ")))
        return out.filter { phrase -> phrase.text.any { it.isLetterOrDigit() } }
    }

    /** Tags identical/near-identical takes within a 3-clip window as G1·T1, G1·T2, etc. */
    private fun groupTakes(phrases: List<Phrase>): List<Triple<Phrase, Int, Int>> {
        val groups = IntArray(phrases.size)
        val takes = IntArray(phrases.size)
        var nextGrp = 0
        fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}\\s]"), "").trim()
        fun sim(a: String, b: String): Double {
            if (a == b) return 1.0
            if (a.isEmpty() || b.isEmpty()) return 0.0
            val wa = a.split(Regex("\\s+")).toSet()
            val wb = b.split(Regex("\\s+")).toSet()
            val inter = wa.intersect(wb).size.toDouble()
            return (2.0 * inter) / (wa.size + wb.size)
        }
        for (i in phrases.indices) {
            val ti = norm(phrases[i].text)
            if (ti.isEmpty()) continue
            for (j in maxOf(0, i - 3) until i) {
                val tj = norm(phrases[j].text)
                if (tj.isEmpty()) continue
                val wordsOk = (ti.split(Regex("\\s+")).size >= 2 && tj.split(Regex("\\s+")).size >= 2) || ti == tj
                if (wordsOk && sim(ti, tj) >= 0.62) {
                    if (groups[j] == 0) {
                        nextGrp++
                        groups[j] = nextGrp
                        takes[j] = 1
                    }
                    groups[i] = groups[j]
                    takes[i] = (0 until i).count { groups[it] == groups[i] } + 1
                    break
                }
            }
        }
        return phrases.mapIndexed { i, p -> Triple(p, groups[i], takes[i]) }
    }
}

@Composable
fun YouReelSheet(youreel: YouReelViewModel, editor: EditorViewModel, preferClip: String?, onDismiss: () -> Unit) {
    val ui by youreel.ui.collectAsStateWithLifecycle()
    val editorUi by editor.ui.collectAsStateWithLifecycle()
    val view = editorUi.view
    val videos = view?.clips?.filter { it.kind == ClipKind.Video }?.sortedBy { it.start } ?: emptyList()
    LaunchedEffect(preferClip, videos.size) {
        val wanted = preferClip?.takeIf { id -> videos.any { it.id == id } } ?: ui.clipId?.takeIf { id -> videos.any { it.id == id } }
        (wanted ?: videos.maxByOrNull { it.duration }?.id)?.let(youreel::chooseClip)
    }
    val ready = !ui.busy && ui.clipId != null && ui.apiKey.isNotBlank()
    ToolPanel("YouReel", onClose = onDismiss, scroll = false, padding = PaddingValues(0.dp)) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 520.dp).padding(horizontal = 16.dp).imePadding().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (videos.isEmpty()) {
                SectionLabel("Add a video to the timeline first")
            } else {
                SectionLabel("Video clip")
                ChoiceChips(videos.map { it.id }, ui.clipId ?: "", { id ->
                    val clip = videos.first { it.id == id }
                    "${clip.name.ifBlank { "video" }.take(16)} @ ${"%.1f".format(clip.start)}s"
                }, youreel::chooseClip)
            }
            SectionLabel("Groq API key (powers Auto Trim and Clean)")
            OutlinedTextField(
                value = ui.apiKey,
                onValueChange = youreel::setKeyDraft,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("gsk_...") },
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = youreel::saveKey, enabled = !ui.busy) { Text("Save key") }
                if (ui.keySaved) Text("Saved", color = Palette.muted, fontSize = 12.sp)
            }
            ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
            ui.message?.let { Text(it, color = Palette.text, fontSize = 12.sp) }
            if (ui.busy) JobProgress(ui.stage.ifBlank { "working" }, 0f)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { youreel.run(editor, clean = false) }, enabled = ready, modifier = Modifier.weight(1f)) { Text("Trim Silence") }
                Button(onClick = { youreel.runCleanFromMap(editor) }, enabled = ready, modifier = Modifier.weight(1f)) { Text("Clean") }
            }
            if (ui.busy) {
                OutlinedButton(onClick = youreel::cancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
            }
            if (ui.segments.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                SectionLabel(if (ui.keep == null) "Transcript (${ui.segments.size})" else "Kept ${ui.keep?.size ?: 0} of ${ui.segments.size}")
                val keep = ui.keep
                for (segment in ui.segments) {
                    val dropped = keep != null && !keep.contains(segment.index)
                    val grpTag = if (segment.group > 0) "  ·  G${segment.group}·T${segment.take}" else ""
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text("${"%.1f".format(segment.start)}–${"%.1f".format(segment.end)}s$grpTag", color = if (segment.group > 0) ConcatColors.accent else Palette.muted, fontSize = 10.sp)
                        Text(segment.text, color = if (dropped) Palette.muted else Palette.text, fontSize = 12.sp)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
