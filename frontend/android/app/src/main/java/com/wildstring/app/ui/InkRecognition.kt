package com.wildstring.app.ui

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.wildstring.app.data.PdfStroke
import java.io.Closeable
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal data class InkLineInput(val ink: Ink, val bbox: List<Float>)

internal class InkRecognition(val language: String = "zh-Hans") : Closeable {
    class ModelUnavailable(val language: String) : IllegalStateException()

    private val model by lazy { modelForLanguage(language) }
    private val recognizer = lazy {
        DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(model).setMaxResultCount(1).build())
    }

    suspend fun available(): Boolean = RemoteModelManager.getInstance().isModelDownloaded(model).awaitTask()

    suspend fun recognize(
        strokes: List<PdfStroke>,
        aspect: Float,
    ): Pair<String, List<List<Float>>> {
        val decoded = withContext(Dispatchers.Default) {
            strokes.mapNotNull { stroke ->
                if (stroke.tool != "pen") null
                else stroke.tool to InkCodec.samples(stroke, aspect)
            }
        }
        return recognizeSamples(decoded, aspect)
    }

    suspend fun recognizeSamples(
        strokes: List<Pair<String, List<InkSample>>>,
        aspect: Float,
    ): Pair<String, List<List<Float>>> {
        val lines = withContext(Dispatchers.Default) { recognitionLineInputs(strokes, aspect) }
        if (lines.isEmpty()) return "" to emptyList()
        if (!available()) throw ModelUnavailable(language)
        val texts = mutableListOf<String>()
        val boxes = mutableListOf<List<Float>>()
        for (line in lines) {
            val result = recognizer.value.recognize(line.ink).awaitTask()
            val candidate = result.candidates.firstOrNull()?.text?.trim().orEmpty()
            if (candidate.isNotEmpty()) {
                texts.add(candidate)
                boxes.add(line.bbox)
            }
        }
        return texts.joinToString("\n") to boxes
    }

    override fun close() {
        if (recognizer.isInitialized()) recognizer.value.close()
    }
}

internal fun modelForLanguage(language: String): DigitalInkRecognitionModel {
    val id = when (language) {
        "zh-Hans" -> DigitalInkRecognitionModelIdentifier.ZH_HANI_CN
        "en-US" -> DigitalInkRecognitionModelIdentifier.EN_US
        else -> error("Unsupported handwriting language: $language")
    }
    return DigitalInkRecognitionModel.builder(id).build()
}

internal suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        when {
            task.isCanceled -> continuation.cancel()
            task.isSuccessful -> continuation.resume(task.result)
            else -> continuation.resumeWithException(checkNotNull(task.exception))
        }
    }
}

internal fun recognitionLines(
    strokes: List<Pair<String, List<InkSample>>>,
    aspect: Float,
): List<Ink> = recognitionLineInputs(strokes, aspect).map { it.ink }

internal fun recognitionLineInputs(
    strokes: List<Pair<String, List<InkSample>>>,
    aspect: Float,
): List<InkLineInput> {
    class Mark(val index: Int, val samples: List<InkSample>) {
        val left = samples.minOf { it.x }
        val right = samples.maxOf { it.x }
        val rawTop = samples.minOf { it.y }
        val rawBottom = samples.maxOf { it.y }
        val top = rawTop * aspect
        val bottom = rawBottom * aspect
        val center = (top + bottom) / 2
        val width = right - left
        val height = maxOf(bottom - top, width.coerceAtMost(.04f))
    }

    val marks = strokes.mapIndexedNotNull { index, (tool, samples) ->
        if (tool == "pen" && samples.isNotEmpty()) Mark(index, samples) else null
    }
    val lines = mutableListOf<MutableList<Mark>>()
    for (mark in marks.sortedByDescending { it.height }) {
        val line = lines.minByOrNull { abs(it.first().center - mark.center) }
        val anchor = line?.first()
        if (anchor != null && abs(anchor.center - mark.center) <= maxOf(.012f, anchor.height * .85f)) {
            line.add(mark)
        } else {
            lines.add(mutableListOf(mark))
        }
    }

    return lines.sortedBy { it.first().center }.map { line ->
        val ink = Ink.builder()
        var bLeft = 1f
        var bTop = 1f
        var bRight = 0f
        var bBottom = 0f
        for (mark in line.sortedBy { it.index }) {
            bLeft = minOf(bLeft, mark.left)
            bTop = minOf(bTop, mark.rawTop)
            bRight = maxOf(bRight, mark.right)
            bBottom = maxOf(bBottom, mark.rawBottom)
            val stroke = Ink.Stroke.builder()
            for (s in mark.samples) stroke.addPoint(Ink.Point.create(s.x, s.y * aspect, s.timeMs))
            ink.addStroke(stroke.build())
        }
        InkLineInput(ink.build(), listOf(bLeft, bTop, bRight, bBottom))
    }
}
