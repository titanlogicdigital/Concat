// SPDX-License-Identifier: AGPL-3.0-or-later
// YouReel extras: Trim Silence (acoustic -30dB silence detection + Groq Whisper word mapping)
// and Clean (Groq LLM keeps complete takes & split halves from the saved backend map).
// All processing runs on audio only — zero extra video files created.

package app.concat.editor.ui.editor

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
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
    val srcStart: Double = 0.0,
    val srcEnd: Double = 0.0,
)

data class YouReelUi(
    val clipId: String? = null,
    val mode: String = "view", // "trim" | "clean" | "view"
    val apiKey: String = "",
    val keySaved: Boolean = false,
    val busy: Boolean = false,
    val stage: String = "",
    val error: String? = null,
    val message: String? = null,
    val segments: List<YouReelSegment> = emptyList(),
    val keep: Set<Int>? = null,
    val logText: String = "",
)

private data class SpokenWord(val start: Double, val end: Double, val text: String)

private data class SpeechRange(val start: Double, val end: Double, val text: String)

private data class ExtractResult(val offsetSec: Double, val sizeBytes: Long)

class YouReelViewModel(application: Application, private val path: String) : AndroidViewModel(application) {
    private val api = application.concat.api
    private val prefs = application.getSharedPreferences("youreel", Context.MODE_PRIVATE)
    private val mapKey = "map_${path.hashCode()}"
    private val logFile = File(application.getExternalFilesDir(null) ?: application.cacheDir, "youreel.log")
    private val logBuf = StringBuilder()

    private val _ui = MutableStateFlow(
        YouReelUi(
            apiKey = prefs.getString("groq_key", "").orEmpty().ifBlank { BuildConfig.GROQ_API_KEY },
            keySaved = !prefs.getString("groq_key", "").isNullOrBlank() || BuildConfig.GROQ_API_KEY.isNotBlank(),
            segments = loadMap(),
            logText = runCatching { if (logFile.exists()) logFile.readText().takeLast(6000) else "" }.getOrDefault(""),
        )
    )
    val ui: StateFlow<YouReelUi> = _ui
    private var work: Job? = null

    private fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts] $msg"
        Log.i("YouReel", line)
        synchronized(logBuf) {
            logBuf.append(line).append('\n')
            if (logBuf.length > 16000) logBuf.delete(0, logBuf.length - 12000)
        }
        runCatching {
            logFile.appendText("$line\n")
            if (logFile.length() > 200_000L) logFile.writeText(logFile.readText().takeLast(80_000))
        }
        runCatching {
            val pub = File("/sdcard/Download/youreel.log")
            pub.appendText("$line\n")
        }
        val snap = synchronized(logBuf) { logBuf.toString() }
        _ui.update { it.copy(logText = snap) }
    }

    private fun clearRunLog(header: String) {
        synchronized(logBuf) { logBuf.setLength(0) }
        runCatching { logFile.writeText("") }
        runCatching { File("/sdcard/Download/youreel.log").writeText("") }
        log("=== $header ===")
    }

    private fun saveMap(rows: List<YouReelSegment>) {
        val arr = JSONArray()
        for (r in rows) {
            arr.put(
                JSONObject()
                    .put("i", r.index)
                    .put("s", r.start)
                    .put("e", r.end)
                    .put("ss", r.srcStart)
                    .put("se", r.srcEnd)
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
                    srcStart = o.optDouble("ss", o.optDouble("s", 0.0)),
                    srcEnd = o.optDouble("se", o.optDouble("e", 0.0)),
                    text = o.optString("tx", ""),
                    group = o.optInt("g", 0),
                    take = o.optInt("t", 0),
                    clipId = o.optString("cid", "").ifBlank { null },
                )
            }
        }.getOrDefault(emptyList())
    }

    fun chooseClip(id: String) = _ui.update { if (it.busy || it.clipId == id) it else it.copy(clipId = id, message = null, error = null) }
    fun setKeyDraft(value: String) = _ui.update { it.copy(apiKey = value, keySaved = false) }
    fun setMode(mode: String) = _ui.update { it.copy(mode = mode) }

    fun saveKey() {
        val key = _ui.value.apiKey.trim()
        prefs.edit().putString("groq_key", key).apply()
        _ui.update { it.copy(apiKey = key, keySaved = key.isNotBlank()) }
        log("Saved custom Groq key (len=${key.length})")
    }

    fun cancel() {
        work?.cancel()
        work = null
        log("Cancelled by user")
        _ui.update { it.copy(busy = false, stage = "") }
    }

    /** Clean using the already-saved backend transcript map (never re-transcribes if mapped). */
    fun runCleanFromMap(editor: EditorViewModel, preferClipId: String? = null) {
        val now = _ui.value
        if (now.busy) return
        val view = editor.ui.value.view ?: return
        val liveClipsById = view.clips.associateBy { it.id }
        val liveMapped = now.segments
            .filter { !it.clipId.isNullOrBlank() && it.clipId in liveClipsById }
            .sortedBy { liveClipsById[it.clipId]!!.start }

        if (liveMapped.isEmpty()) {
            log("No live transcript map found -> running Trim Silence + Clean")
            run(editor, clean = true, preferClipId = preferClipId)
            return
        }

        val key = now.apiKey.trim()
        if (key.isBlank()) {
            _ui.update { it.copy(mode = "clean", error = "Add your Groq API key first") }
            return
        }

        editor.pause()
        clearRunLog("CLEAN FROM MAP (${liveMapped.size} mapped clips)")
        _ui.update { it.copy(mode = "clean", busy = true, stage = "AI cleaning from map", error = null, message = null) }
        work = viewModelScope.launch {
            try {
                for (seg in liveMapped) {
                    log("  MAP[${seg.index}] cid=${seg.clipId} src=${"%.2f".format(seg.srcStart)}-${"%.2f".format(seg.srcEnd)}s g=${seg.group}t=${seg.take} \"${seg.text.take(60)}\"")
                }
                val phrases = liveMapped.map { SpeechRange(it.start, it.end, it.text) }
                val keepIdx = withContext(Dispatchers.IO) { groqClean(key, phrases) }.toSet()
                val dropIds = liveMapped.mapIndexedNotNull { i, seg -> if (i !in keepIdx) seg.clipId else null }
                val keepClipIds = liveMapped.mapIndexedNotNull { i, seg -> if (i in keepIdx) seg.clipId else null }.toSet()
                log("CLEAN DECISION: keep=${keepIdx.sorted()} dropCount=${dropIds.size}")

                if (dropIds.isNotEmpty()) {
                    _ui.update { it.copy(stage = "removing ${dropIds.size} clips") }
                    editor.edit("Clean") {
                        var fresh = api.get(path)
                        val existing = fresh.clips.map { it.id }.toSet()
                        val toDrop = dropIds.filter { it in existing }
                        log("Removing ${toDrop.size} clip(s): $toDrop")
                        if (toDrop.isNotEmpty()) fresh = api.apply(path, Commands.removeClips(toDrop, ripple = true))
                        fresh
                    }
                }
                val newSegs = liveMapped.filter { it.clipId in keepClipIds }
                saveMap(newSegs)
                log("CLEAN DONE: kept ${newSegs.size} of ${liveMapped.size} clips")
                _ui.update {
                    it.copy(
                        busy = false,
                        stage = "",
                        segments = newSegs,
                        keep = newSegs.map { s -> s.index }.toSet(),
                        message = "Kept ${newSegs.size} of ${liveMapped.size} clips",
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log("CLEAN ERROR: ${error.message}")
                _ui.update { it.copy(busy = false, stage = "", error = error.message ?: "Clean failed") }
            }
        }
    }

    fun run(editor: EditorViewModel, clean: Boolean, preferClipId: String? = null) {
        val now = _ui.value
        if (now.busy) return
        val view = editor.ui.value.view ?: return
        val targetId = preferClipId?.takeIf { view.clip(it)?.kind == ClipKind.Video } ?: now.clipId
        val clip = view.clip(targetId)
        if (clip == null || clip.kind != ClipKind.Video) {
            _ui.update { it.copy(mode = if (clean) "clean" else "trim", error = "Select a video clip first") }
            return
        }
        val key = now.apiKey.trim()
        if (key.isBlank()) {
            _ui.update { it.copy(mode = if (clean) "clean" else "trim", error = "Add your Groq API key first") }
            return
        }
        val media = view.mediaOf(clip)
        if (media == null || !File(media.path).exists()) {
            _ui.update { it.copy(mode = if (clean) "clean" else "trim", error = "This clip's source file is missing") }
            return
        }
        editor.pause()
        clearRunLog(if (clean) "TRIM + CLEAN ${clip.name}" else "TRIM SILENCE ${clip.name}")
        _ui.update {
            it.copy(
                clipId = clip.id,
                mode = if (clean) "clean" else "trim",
                busy = true,
                stage = "scanning audio silences (-30dB)",
                error = null,
                message = null,
                segments = emptyList(),
                keep = null,
            )
        }
        val temp = File(getApplication<Application>().cacheDir, "youreel-${UUID.randomUUID()}.m4a")
        val sourcePath = media.path
        val speed = if (clip.speed > 0.0) clip.speed else 1.0
        val clipSrcDur = clip.duration * speed
        log("clip=${clip.id} src=${"%.2f".format(clip.sourceStart)} dur=${"%.2f".format(clip.duration)} speed=$speed path=$sourcePath")

        work = viewModelScope.launch {
            try {
                // Step 1: Real acoustic -30dB silence detection on decoded PCM (matches studio.py silencedetect)
                val acousticRanges = withContext(Dispatchers.IO) {
                    detectSpeechRanges(sourcePath, clip, noiseDb = -30.0, minSilenceSec = 0.55, padSec = 0.08)
                }
                log("ACOUSTIC SPEECH: ${acousticRanges.size} segment(s) (first=${acousticRanges.firstOrNull()}, last=${acousticRanges.lastOrNull()})")

                // Step 2: Audio-only extraction for Groq Whisper
                _ui.update { it.copy(stage = "extracting audio") }
                val ext = withContext(Dispatchers.IO) { extractAudio(sourcePath, clip, temp) }
                log("AUDIO EXTRACTED: ${ext.sizeBytes / 1024} KB, offsetSec=${"%.3f".format(ext.offsetSec)}")
                if (ext.sizeBytes > 24_500_000L) {
                    throw IllegalStateException("Audio is ${(ext.sizeBytes / 1_000_000)} MB (Groq limit is 25 MB). Trim the clip shorter first.")
                }

                // Step 3: Groq Whisper word-level transcription (whisper-large-v3 first for Hinglish)
                _ui.update { it.copy(stage = "transcribing with Groq Whisper") }
                val rawWords = withContext(Dispatchers.IO) { groqTranscribe(key, temp, clipSrcDur) }
                val words = rawWords.map {
                    SpokenWord(
                        (it.start + ext.offsetSec).coerceIn(0.0, clipSrcDur),
                        (it.end + ext.offsetSec).coerceIn(0.0, clipSrcDur),
                        it.text,
                    )
                }
                log("WHISPER WORDS: ${words.size} word(s)")

                // Step 4: Map ONLY words whose midpoint falls inside each acoustic speech chunk
                val mapped = mapWordsToSpeech(acousticRanges, words)
                // Drop tiny 0-word noise bursts (<0.35s) during Trim Silence so clicks don't clutter the timeline
                val usable = mapped.filter { it.text.isNotBlank() || (it.end - it.start) >= 0.35 }
                log("MAPPED SEGMENTS: ${mapped.size} total, ${usable.size} usable (non-empty=${usable.count { it.text.isNotBlank() }})")
                if (usable.isEmpty()) {
                    _ui.update { it.copy(busy = false, stage = "", error = "No speech found in this clip") }
                    return@launch
                }

                // Step 5: Optional AI Clean
                val keepSet = if (!clean) {
                    usable.indices.toSet()
                } else {
                    _ui.update { it.copy(stage = "AI cleaning") }
                    val kept = withContext(Dispatchers.IO) { groqClean(key, usable) }.filter { it in usable.indices }.toSet()
                    log("AI CLEAN KEPT: ${kept.size} / ${usable.size} -> ${kept.sorted()}")
                    kept
                }

                // Step 6: Tag identical/near-identical takes (G1·T1, G1·T2) and apply exact cuts
                val tagged = groupTakes(usable)
                val allRows = tagged.mapIndexed { i, (seg, grp, tk) ->
                    val s = seg.start / speed
                    val e = min(seg.end / speed, clip.duration)
                    YouReelSegment(
                        index = i,
                        start = s,
                        end = e,
                        text = seg.text,
                        group = grp,
                        take = tk,
                        srcStart = clip.sourceStart + seg.start,
                        srcEnd = clip.sourceStart + seg.end,
                    )
                }
                for (r in allRows) {
                    val mark = if (r.index in keepSet) "KEEP" else "DROP"
                    val gStr = if (r.group > 0) " G${r.group}·T${r.take}" else ""
                    log("  [$mark #${r.index}] ${"%.2f".format(r.srcStart)}-${"%.2f".format(r.srcEnd)}s$gStr \"${r.text.take(60)}\"")
                }

                applyRows(clip, editor, allRows, keepSet)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log("RUN ERROR: ${error.message}")
                _ui.update { it.copy(busy = false, stage = "", error = error.message ?: "YouReel failed") }
            } finally {
                runCatching { temp.delete() }
            }
        }
    }

    /** Real acoustic silence detection on decoded PCM (exact mirror of FFmpeg silencedetect=-30dB:d=0.55). */
    private fun detectSpeechRanges(
        sourcePath: String,
        clip: Clip,
        noiseDb: Double = -30.0,
        minSilenceSec: Double = 0.55,
        padSec: Double = 0.08,
    ): List<Pair<Double, Double>> {
        val speed = if (clip.speed > 0.0) clip.speed else 1.0
        val totalSec = (clip.duration * speed).coerceAtLeast(0.0)
        if (totalSec <= 0.1) return listOf(0.0 to totalSec)
        val startUs = (clip.sourceStart * 1_000_000).toLong().coerceAtLeast(0L)
        val endUs = ((clip.sourceStart + totalSec) * 1_000_000).toLong()
        val thresholdAbs = (32768.0 * 10.0.pow(noiseDb / 20.0)).toFloat()

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(sourcePath)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    track = i; format = f; break
                }
            }
            if (track < 0 || format == null) {
                log("detectSpeechRanges: no audio track")
                return listOf(0.0 to totalSec)
            }
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            extractor.selectTrack(track)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val gaps = ArrayList<Pair<Double, Double>>()
            var inSilence = false
            var silStart = 0.0
            var lastRelSec = 0.0

            val winDur = 0.02
            var winSamples = max(1, (sampleRate * winDur).toInt())
            var accSamples = 0
            var winPeak = 0f
            var winStartSec = 0.0

            fun onWindow(wStart: Double, wEnd: Double, peak: Float) {
                val silent = peak < thresholdAbs
                if (silent) {
                    if (!inSilence) {
                        inSilence = true
                        silStart = wStart
                    }
                } else {
                    if (inSilence) {
                        if (wStart - silStart >= minSilenceSec) {
                            gaps.add(silStart to wStart)
                        }
                        inSilence = false
                    }
                }
            }

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = dec.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(buf, 0)
                        val tUs = extractor.sampleTime
                        if (sz < 0 || tUs > endUs + 100_000L) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sz, tUs, extractor.sampleFlags)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = dec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = dec.outputFormat
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    winSamples = max(1, (sampleRate * winDur).toInt())
                } else if (outIdx >= 0) {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                    val buf = dec.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0) {
                        val ptsRel = (info.presentationTimeUs - startUs) / 1_000_000.0
                        if (ptsRel >= -0.05 && ptsRel <= totalSec + 0.05) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            buf.order(ByteOrder.LITTLE_ENDIAN)
                            val ch = max(1, channels)
                            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val fb = buf.asFloatBuffer()
                                val frames = fb.remaining() / ch
                                var f = 0
                                while (f < frames) {
                                    var framePeak = 0f
                                    for (c in 0 until ch) {
                                        val v = abs(fb.get()) * 32768f
                                        if (v > framePeak) framePeak = v
                                    }
                                    if (accSamples == 0) winStartSec = max(0.0, ptsRel + f.toDouble() / sampleRate)
                                    if (framePeak > winPeak) winPeak = framePeak
                                    accSamples++
                                    if (accSamples >= winSamples) {
                                        val wEnd = min(totalSec, winStartSec + accSamples.toDouble() / sampleRate)
                                        onWindow(winStartSec, wEnd, winPeak)
                                        lastRelSec = wEnd
                                        accSamples = 0
                                        winPeak = 0f
                                    }
                                    f++
                                }
                            } else {
                                val sb = buf.asShortBuffer()
                                val frames = sb.remaining() / ch
                                var f = 0
                                while (f < frames) {
                                    var framePeak = 0f
                                    for (c in 0 until ch) {
                                        val v = abs(sb.get().toInt()).toFloat()
                                        if (v > framePeak) framePeak = v
                                    }
                                    if (accSamples == 0) winStartSec = max(0.0, ptsRel + f.toDouble() / sampleRate)
                                    if (framePeak > winPeak) winPeak = framePeak
                                    accSamples++
                                    if (accSamples >= winSamples) {
                                        val wEnd = min(totalSec, winStartSec + accSamples.toDouble() / sampleRate)
                                        onWindow(winStartSec, wEnd, winPeak)
                                        lastRelSec = wEnd
                                        accSamples = 0
                                        winPeak = 0f
                                    }
                                    f++
                                }
                            }
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                }
            }
            if (inSilence && totalSec - silStart >= minSilenceSec) {
                gaps.add(silStart to totalSec)
            }
            log("PCM silence scan done: sr=$sampleRate ch=$channels enc=$pcmEncoding gaps=${gaps.size} lastRel=${"%.2f".format(lastRelSec)}s")
            if (gaps.isEmpty()) return listOf(0.0 to totalSec)

            val keep = ArrayList<Pair<Double, Double>>()
            var cursor = 0.0
            for ((s, e) in gaps) {
                val s2 = min(s + padSec, totalSec)
                val e2 = max(e - padSec, s + padSec)
                if (s2 - cursor > 0.20) keep.add(cursor to s2)
                cursor = max(cursor, e2)
            }
            if (totalSec - cursor > 0.20) keep.add(cursor to totalSec)
            return if (keep.isEmpty()) listOf(0.0 to totalSec) else keep
        } catch (e: Exception) {
            log("detectSpeechRanges fallback (error=${e.message})")
            return listOf(0.0 to totalSec)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Copies just the audio track of the clip's source range into an .m4a, tracking exact start offset. */
    private fun extractAudio(sourcePath: String, clip: Clip, out: File): ExtractResult {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(sourcePath)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    track = i; format = f; break
                }
            }
            if (track < 0 || format == null) throw IllegalStateException("This clip has no audio track")
            extractor.selectTrack(track)
            val speed = if (clip.speed > 0.0) clip.speed else 1.0
            val startUs = (clip.sourceStart * 1_000_000).toLong().coerceAtLeast(0L)
            val endUs = ((clip.sourceStart + clip.duration * speed) * 1_000_000).toLong()
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var written = 0
            var firstSampleUs = -1L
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
                        if (firstSampleUs < 0L) firstSampleUs = time
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = (time - firstSampleUs).coerceAtLeast(0L)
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
            val offsetSec = if (firstSampleUs >= 0L) (firstSampleUs - startUs) / 1_000_000.0 else 0.0
            return ExtractResult(offsetSec = offsetSec, sizeBytes = out.length())
        } finally {
            runCatching { extractor.release() }
        }
    }

    /** Maps ONLY words whose midpoint falls inside each acoustic speech range [s, e]. */
    private fun mapWordsToSpeech(ranges: List<Pair<Double, Double>>, words: List<SpokenWord>): List<SpeechRange> =
        ranges.map { (s, e) ->
            val matched = words.filter { w ->
                val mid = (w.start + w.end) / 2.0
                mid >= s - 0.05 && mid <= e + 0.05
            }.sortedBy { it.start }
            SpeechRange(s, e, matched.joinToString(" ") { it.text }.trim())
        }

    private fun applyRows(clip: Clip, editor: EditorViewModel, allRows: List<YouReelSegment>, chosen: Set<Int>) {
        val ranges = ArrayList<Pair<Double, Double>>()
        for (i in chosen.sorted()) {
            val seg = allRows[i]
            val a = seg.start.coerceAtLeast(0.0)
            val b = seg.end.coerceAtMost(clip.duration)
            if (b - a < 0.05) continue
            if (ranges.isNotEmpty() && a <= ranges.last().second + 0.02) {
                val last = ranges.removeAt(ranges.size - 1)
                ranges.add(last.first to max(last.second, b))
            } else {
                ranges.add(a to b)
            }
        }
        if (ranges.isEmpty()) {
            log("applyRows: nothing kept")
            _ui.update { it.copy(busy = false, stage = "", error = "Nothing kept", segments = allRows, keep = chosen) }
            return
        }
        _ui.update { it.copy(segments = allRows, keep = chosen, stage = "cutting ${ranges.size} clips") }
        editor.edit("YouReel") {
            var result: ProjectView? = null
            try {
                val fresh = api.get(path)
                val clipNow = fresh.clip(clip.id) ?: throw IllegalStateException("Clip is gone")
                result = applyKeepRanges(fresh, clipNow, ranges)

                // Match each kept segment to its REAL clipId by sourceStart (never blind array index!)
                val afterClips = result.clips
                    .filter { it.trackId == clipNow.trackId && it.mediaId == clipNow.mediaId }
                    .sortedBy { it.start }
                val usedIds = HashSet<String>()
                val mappedRows = allRows.filter { it.index in chosen }.map { seg ->
                    val best = afterClips
                        .filter { it.id !in usedIds }
                        .minByOrNull { abs(it.sourceStart - seg.srcStart) }
                    val matched = best?.takeIf { abs(it.sourceStart - seg.srcStart) < 0.55 }
                    if (matched != null) {
                        usedIds.add(matched.id)
                        log("MAP OK #${seg.index}: expSrc=${"%.2f".format(seg.srcStart)} actSrc=${"%.2f".format(matched.sourceStart)} cid=${matched.id}")
                    } else {
                        log("MAP MISS #${seg.index}: expSrc=${"%.2f".format(seg.srcStart)} (best=${best?.sourceStart})")
                    }
                    seg.copy(clipId = matched?.id)
                }
                saveMap(mappedRows)
                log("CUT DONE: ${afterClips.size} clips on track, ${usedIds.size} matched to map")
                _ui.update {
                    it.copy(
                        busy = false,
                        stage = "",
                        segments = mappedRows,
                        keep = mappedRows.map { s -> s.index }.toSet(),
                        message = "Kept ${mappedRows.size} of ${allRows.size} clips",
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log("CUT ERROR: ${error.message}")
                _ui.update { it.copy(busy = false, stage = "", error = error.message ?: "Cut failed") }
                result = runCatching { api.get(path) }.getOrNull()
            }
            result
        }
    }

    /** Cuts every gap outside [ranges] (seconds from the clip's start) from the end backwards. */
    private suspend fun applyKeepRanges(initial: ProjectView, clip: Clip, ranges: List<Pair<Double, Double>>): ProjectView {
        var view = initial
        val duration = clip.duration
        val gaps = ArrayList<Pair<Double, Double>>()
        var cursor = 0.0
        for ((a, b) in ranges) {
            if (a - cursor > 0.04) gaps.add(cursor to a)
            cursor = max(cursor, b)
        }
        if (duration - cursor > 0.04) gaps.add(cursor to duration)
        log("applyKeepRanges: ranges=${ranges.size}, gaps=${gaps.size}")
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
            var piece = view.clips.filter { it.trackId == trackId && abs(it.start - g0) < 0.09 }
                .minByOrNull { abs(it.start - g0) } ?: continue
            if (g1 < piece.end - 0.03) {
                view = api.apply(path, Commands.splitClips(listOf(piece.id), g1))
                piece = view.clips.filter { it.trackId == trackId && abs(it.start - g0) < 0.09 && it.end <= g1 + 0.09 }
                    .minByOrNull { abs(it.end - g1) } ?: continue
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

    private fun groqTranscribe(key: String, audio: File, clipSourceDuration: Double): List<SpokenWord> {
        var lastError = "unknown error"
        for (model in TRANSCRIBE_MODELS) {
            val boundary = "----youreel" + UUID.randomUUID().toString().replace("-", "")
            var connection: HttpURLConnection? = null
            try {
                log("Groq Whisper request: model=$model size=${audio.length()}")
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
                log("Groq Whisper HTTP $code (bytes=${reply.length})")
                if (code !in 200..299) {
                    val detail = runCatching { JSONObject(reply).optJSONObject("error")?.optString("message") }.getOrNull()
                    lastError = "Groq HTTP $code" + if (detail.isNullOrBlank()) "" else ": $detail"
                    log("Groq Whisper error: $lastError")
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
                return words
            } catch (error: Exception) {
                lastError = error.message ?: "Groq request failed"
                log("Groq Whisper exception: $lastError")
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
        throw IllegalStateException("Groq transcription failed: $lastError")
    }

    private fun groqClean(key: String, phrases: List<SpeechRange>): List<Int> {
        val candidates = JSONArray()
        for ((i, phrase) in phrases.withIndex()) {
            val text = phrase.text.trim()
            if (text.isNotEmpty() && !FILLER.matches(text)) candidates.put(JSONObject().put("idx", i).put("text", text))
        }
        log("Groq Clean candidates: ${candidates.length()} of ${phrases.size}")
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
                log("Groq Clean request: model=$model")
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
                log("Groq Clean HTTP $code: ${reply.take(300)}")
                if (code !in 200..299) {
                    val detail = runCatching { JSONObject(reply).optJSONObject("error")?.optString("message") }.getOrNull()
                    lastError = "Groq HTTP $code" + if (detail.isNullOrBlank()) "" else ": $detail"
                    continue
                }
                val content = JSONObject(reply).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content") ?: ""
                log("Groq Clean raw content: $content")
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
                log("Groq Clean exception: $lastError")
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
        throw IllegalStateException("Clean failed: $lastError")
    }

    /** Tags identical/near-identical takes within a 3-clip window as G1·T1, G1·T2, etc. */
    private fun groupTakes(phrases: List<SpeechRange>): List<Triple<SpeechRange, Int, Int>> {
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
            for (j in max(0, i - 3) until i) {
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
    val context = LocalContext.current
    var showLog by remember { mutableStateOf(false) }
    var showKey by remember { mutableStateOf(false) }

    val view = editorUi.view
    val videos = view?.clips?.filter { it.kind == ClipKind.Video }?.sortedBy { it.start } ?: emptyList()
    LaunchedEffect(preferClip, videos.size) {
        val wanted = preferClip?.takeIf { id -> videos.any { it.id == id } } ?: ui.clipId?.takeIf { id -> videos.any { it.id == id } }
        (wanted ?: videos.maxByOrNull { it.duration }?.id)?.let(youreel::chooseClip)
    }

    val title = when (ui.mode) {
        "trim" -> "Trim Silence"
        "clean" -> "Clean (AI)"
        else -> "Transcript Map"
    }

    ToolPanel(title, onClose = onDismiss, scroll = false, padding = PaddingValues(0.dp)) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 520.dp).padding(horizontal = 16.dp).imePadding().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Compact utility row (no duplicate Trim/Clean buttons!)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Hide Log" else "Log", fontSize = 12.sp) }
                TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "Hide Key" else "API Key", fontSize = 12.sp) }
            }

            if (showKey || ui.apiKey.isBlank()) {
                OutlinedTextField(
                    value = ui.apiKey,
                    onValueChange = youreel::setKeyDraft,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Groq API key (gsk_...)") },
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = youreel::saveKey, enabled = !ui.busy) { Text("Save key") }
                    if (ui.keySaved) Text("Ready", color = Palette.muted, fontSize = 12.sp)
                }
            }

            ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
            ui.message?.let { Text(it, color = Palette.text, fontSize = 13.sp) }

            if (ui.busy) {
                JobProgress(ui.stage.ifBlank { "working" }, 0f)
                OutlinedButton(onClick = youreel::cancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
            } else if (ui.mode == "trim" && ui.segments.isNotEmpty()) {
                Button(onClick = { youreel.runCleanFromMap(editor, preferClip) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Clean from this map")
                }
            } else if (ui.mode == "view" && videos.isNotEmpty() && ui.segments.isEmpty()) {
                Button(onClick = { youreel.run(editor, clean = false, preferClipId = preferClip) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Trim Silence")
                }
            }

            if (showLog) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    SectionLabel("Workflow Log")
                    TextButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("youreel.log", ui.logText))
                    }) { Text("Copy", fontSize = 11.sp) }
                }
                Text(
                    ui.logText.ifBlank { "(no logs yet)" },
                    color = Palette.muted,
                    fontSize = 10.sp,
                    modifier = Modifier.fillMaxWidth().background(ConcatColors.well, RoundedCornerShape(8.dp)).padding(8.dp),
                )
            }

            if (ui.segments.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                SectionLabel("Saved Map (${ui.segments.size} clips)")
                for (segment in ui.segments) {
                    val grpTag = if (segment.group > 0) " · G${segment.group}·T${segment.take}" else ""
                    val cidTag = if (segment.clipId != null) " · ✓" else " · ?"
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            "${"%.2f".format(segment.srcStart)}–${"%.2f".format(segment.srcEnd)}s$grpTag$cidTag",
                            color = if (segment.group > 0) ConcatColors.accent else Palette.muted,
                            fontSize = 10.sp,
                        )
                        Text(
                            segment.text.ifBlank { "(no words)" },
                            color = if (segment.text.isBlank()) Palette.muted else Palette.text,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
