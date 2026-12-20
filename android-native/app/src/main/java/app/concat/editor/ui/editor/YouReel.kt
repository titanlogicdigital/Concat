// SPDX-License-Identifier: AGPL-3.0-or-later
// YouReel extras: Smart Trim (speech-only cuts) and Clean (Groq keeps complete takes).

package app.concat.editor.ui.editor

import android.app.Application
import android.content.Context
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
import app.concat.editor.api.CaptionSegment
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.api.JobTracker
import app.concat.editor.api.ProjectView
import app.concat.editor.api.errorMessage
import app.concat.editor.api.wasCancelled
import app.concat.editor.concat
import app.concat.editor.ui.Palette
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import java.net.HttpURLConnection
import java.net.URL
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

data class YouReelSegment(val index: Int, val start: Double, val end: Double, val text: String)

data class YouReelUi(
    val clipId: String? = null,
    val model: String? = null,
    val apiKey: String = "",
    val keySaved: Boolean = false,
    val busy: Boolean = false,
    val stage: String = "",
    val fraction: Float = 0f,
    val error: String? = null,
    val message: String? = null,
    val segments: List<YouReelSegment> = emptyList(),
    val keep: Set<Int>? = null,
)

private data class SpokenWord(val start: Double, val end: Double, val text: String)

private data class Phrase(val start: Double, val end: Double, val text: String)

private data class PendingAction(val clean: Boolean, val clip: Clip, val editor: EditorViewModel)

/**
 * YouReel's two workflow tools over the Concat engine: Auto Trim hears the
 * chosen clip with the engine's speech model, cuts everything that is not
 * speech; Clean sends the spoken phrases to Groq and keeps only the complete
 * takes. Both edit through the editor, one undoable step each.
 */
class YouReelViewModel(application: Application, private val path: String) : AndroidViewModel(application) {
    private val api = application.concat.api
    private val prefs = application.getSharedPreferences("youreel", Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(YouReelUi(apiKey = prefs.getString("groq_key", "") ?: "", keySaved = !prefs.getString("groq_key", "").isNullOrBlank()))
    val ui: StateFlow<YouReelUi> = _ui
    private val tracker = JobTracker("captions", ::handle)
    private var pending: PendingAction? = null
    private var work: Job? = null

    init {
        viewModelScope.launch { api.rawEvents.collect { tracker.offer(it) } }
    }

    fun chooseClip(id: String) = _ui.update { if (it.busy || it.clipId == id) it else it.copy(clipId = id, segments = emptyList(), keep = null, message = null, error = null) }
    fun chooseModel(id: String) = _ui.update { if (it.busy) it else it.copy(model = id) }
    fun setKeyDraft(value: String) = _ui.update { it.copy(apiKey = value, keySaved = false) }

    fun saveKey() {
        val key = _ui.value.apiKey.trim()
        prefs.edit().putString("groq_key", key).apply()
        _ui.update { it.copy(apiKey = key, keySaved = key.isNotBlank()) }
    }

    fun cancel() {
        work?.cancel()
        work = null
        pending = null
        val job = tracker.job
        _ui.update { it.copy(busy = false, stage = "", fraction = 0f) }
        if (job == null) {
            tracker.stop()
            return
        }
        viewModelScope.launch { runCatching { api.captionsCancel(job) } }
    }

    fun run(editor: EditorViewModel, clean: Boolean) {
        val now = _ui.value
        if (now.busy) return
        val clip = editor.ui.value.view?.clip(now.clipId) ?: return
        val model = now.model ?: return
        if (clip.kind != ClipKind.Video) return
        if (clean && now.apiKey.isBlank()) {
            _ui.update { it.copy(error = "Add your Groq API key first") }
            return
        }
        editor.pause()
        pending = PendingAction(clean, clip, editor)
        _ui.update { it.copy(busy = true, stage = "starting", fraction = 0f, error = null, message = null, segments = emptyList(), keep = null) }
        tracker.expect()
        viewModelScope.launch {
            try {
                tracker.start(api.captionsTranscribe(path, clip.id, model, null))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                tracker.stop()
                pending = null
                _ui.update { it.copy(busy = false, stage = "", error = error.message ?: "Could not start transcription") }
            }
        }
    }

    private fun handle(event: JSONObject) {
        when (event.optString("event")) {
            "captions.progress" -> _ui.update { it.copy(stage = event.optString("stage"), fraction = event.optDouble("fraction", 0.0).toFloat()) }
            "captions.done" -> {
                tracker.stop()
                val action = pending ?: return
                pending = null
                val phrases = phrasesFrom(CaptionSegment.list(event.optJSONArray("segments")))
                if (phrases.isEmpty()) {
                    _ui.update { it.copy(busy = false, stage = "", error = "No speech found in this clip") }
                    return
                }
                val editor = action.editor
                viewModelScope.launch {
                    try {
                        val keep = if (!action.clean) {
                            phrases.indices.toList()
                        } else {
                            _ui.update { it.copy(stage = "AI cleaning", fraction = 0f) }
                            withContext(Dispatchers.IO) { groqClean(_ui.value.apiKey.trim(), phrases) }
                        }
                        val chosen = keep.filter { it in phrases.indices }.toSet()
                        applyPhrases(action, editor, phrases, chosen)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        _ui.update { it.copy(busy = false, stage = "", error = error.message ?: "Clean failed") }
                    }
                }.also { work = it }
            }
            "captions.failed" -> {
                tracker.stop()
                pending = null
                _ui.update {
                    it.copy(
                        busy = false,
                        stage = "",
                        fraction = 0f,
                        error = if (event.wasCancelled()) null else event.errorMessage("Transcription failed"),
                    )
                }
            }
        }
    }

    private fun applyPhrases(action: PendingAction, editor: EditorViewModel, phrases: List<Phrase>, chosen: Set<Int>) {
        val clip = action.clip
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
        val rows = phrases.mapIndexed { i, phrase -> YouReelSegment(i, phrase.start / speed, phrase.end / speed, phrase.text) }
        if (ranges.isEmpty()) {
            _ui.update { it.copy(busy = false, stage = "", error = "Nothing kept", segments = rows, keep = chosen) }
            return
        }
        _ui.update { it.copy(segments = rows, keep = chosen, stage = "cutting", fraction = 0f) }
        editor.edit("YouReel") {
            var result: ProjectView? = null
            try {
                val fresh = api.get(path)
                val clipNow = fresh.clip(clip.id) ?: throw IllegalStateException("Clip is gone")
                result = applyKeepRanges(fresh, clipNow, ranges)
                _ui.update { it.copy(busy = false, stage = "", message = "Kept ${chosen.size} of ${phrases.size} clips") }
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
        const val GROQ_URL = "https://api.groq.com/openai/v1/chat/completions"
        val CLEAN_MODELS = listOf("openai/gpt-oss-120b", "qwen/qwen3.8-27b", "openai/gpt-oss-20b")
        val FILLER = Regex("^(um+|uh+|ah+|er+|hmm+|like|so|okay|ok|hello|testing|\\s|\\.|,)+$", RegexOption.IGNORE_CASE)
    }

    /** Words grouped into spoken phrases: a pause longer than 0.55s starts a new phrase. */
    private fun phrasesFrom(segments: List<CaptionSegment>): List<Phrase> {
        val words = ArrayList<SpokenWord>()
        for (segment in segments) {
            val array = segment.words
            if (array != null && array.length() > 0) {
                for (i in 0 until array.length()) {
                    val word = array.optJSONObject(i) ?: continue
                    val text = word.optString("text").trim()
                    if (text.isEmpty()) continue
                    val start = word.optDouble("start", Double.NaN)
                    val end = word.optDouble("end", Double.NaN)
                    if (start.isNaN() || end.isNaN() || end <= start) continue
                    words.add(SpokenWord(start, end, text))
                }
            } else {
                val text = segment.text.trim()
                if (text.isNotEmpty() && segment.end > segment.start) words.add(SpokenWord(segment.start, segment.end, text))
            }
        }
        if (words.isEmpty()) return emptyList()
        words.sortBy { it.start }
        val out = ArrayList<Phrase>()
        var phraseStart = words[0].start
        var phraseEnd = words[0].end
        val parts = ArrayList<String>()
        parts.add(words[0].text)
        for (i in 1 until words.size) {
            val word = words[i]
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
            try {
                val body = JSONObject()
                    .put("model", model)
                    .put("temperature", 0.1)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
                    .toString()
                val connection = (URL(GROQ_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 30000
                    readTimeout = 120000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $key")
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("User-Agent", "youreel/1.0")
                }
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val reply = (if (code in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                connection.disconnect()
                if (code !in 200..299) {
                    lastError = "Groq HTTP $code"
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
            }
        }
        throw IllegalStateException("Clean failed: $lastError")
    }
}

@Composable
fun YouReelSheet(youreel: YouReelViewModel, editor: EditorViewModel, preferClip: String?, onDismiss: () -> Unit) {
    val ui by youreel.ui.collectAsStateWithLifecycle()
    val editorUi by editor.ui.collectAsStateWithLifecycle()
    val store = editor.models
    val models by store.state.collectAsStateWithLifecycle()
    val view = editorUi.view
    val videos = view?.clips?.filter { it.kind == ClipKind.Video }?.sortedBy { it.start } ?: emptyList()
    LaunchedEffect(Unit) { store.refresh() }
    LaunchedEffect(preferClip, videos.size) {
        val wanted = preferClip?.takeIf { id -> videos.any { it.id == id } } ?: ui.clipId?.takeIf { id -> videos.any { it.id == id } }
        (wanted ?: videos.maxByOrNull { it.duration }?.id)?.let(youreel::chooseClip)
    }
    LaunchedEffect(models.info.transcribers) {
        if (ui.model == null || models.info.transcribers.none { it.id == ui.model && it.downloaded }) {
            models.info.transcribers.firstOrNull { it.downloaded }?.let { youreel.chooseModel(it.id) }
        }
    }
    val ready = !ui.busy && ui.clipId != null && ui.model != null && models.info.transcribers.any { it.id == ui.model && it.downloaded }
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
            SectionLabel("Speech model (downloads once)")
            ModelPicker(models.info.transcribers, ui.model, models.downloads, { youreel.chooseModel(it.id) }, store::download)
            SectionLabel("Groq API key (for Clean)")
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
            if (ui.busy) JobProgress(ui.stage.ifBlank { "working" }, ui.fraction)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { youreel.run(editor, clean = false) }, enabled = ready, modifier = Modifier.weight(1f)) { Text("Auto Trim") }
                Button(onClick = { youreel.run(editor, clean = true) }, enabled = ready && ui.apiKey.isNotBlank(), modifier = Modifier.weight(1f)) { Text("Clean (AI)") }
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
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text("${"%.1f".format(segment.start)}–${"%.1f".format(segment.end)}s", color = Palette.muted, fontSize = 10.sp)
                        Text(segment.text, color = if (dropped) Palette.muted else Palette.text, fontSize = 12.sp)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
