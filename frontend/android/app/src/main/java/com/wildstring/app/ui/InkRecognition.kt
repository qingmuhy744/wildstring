package com.wildstring.app.ui

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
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

internal class InkRecognition(val language: String = "zh-Hans") : Closeable {
    class ModelUnavailable : IllegalStateException()

    private val model by lazy {
        val id = when (language) {
            "zh-Hans" -> DigitalInkRecognitionModelIdentifier.ZH_HANI_CN
            "en-US" -> DigitalInkRecognitionModelIdentifier.EN_US
            else -> error("Unsupported handwriting language: $language")
        }
        DigitalInkRecognitionModel.builder(id).build()
    }
    private val recognizer = lazy {
        DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(model).setMaxResultCount(1).build())
    }

    suspend fun available(): Boolean = RemoteModelManager.getInstance().isModelDownloaded(model).await()

    suspend fun download() {
        if (!available()) {
            RemoteModelManager.getInstance().download(model, DownloadConditions.Builder().build()).await()
        }
    }

    suspend fun recognize(strokes: List<PdfStroke>, aspect: Float): String {
        val lines = withContext(Dispatchers.Default) { recognitionLines(strokes, aspect) }
        if (lines.isEmpty()) return ""
        if (!available()) throw ModelUnavailable()
        return lines.mapNotNull { line ->
            val result = recognizer.value.recognize(line).await()
            result.candidates.firstOrNull()?.text?.trim()?.takeIf { it.isNotEmpty() }
        }.joinToString("\n")
    }

    override fun close() {
        if (recognizer.isInitialized()) recognizer.value.close()
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        when {
            task.isCanceled -> continuation.cancel()
            task.isSuccessful -> continuation.resume(task.result)
            else -> continuation.resumeWithException(checkNotNull(task.exception))
        }
    }
}

internal fun recognitionLines(strokes: List<PdfStroke>, aspect: Float): List<Ink> {
    class Mark(val index: Int, val stroke: PdfStroke) {
        val top = stroke.points.minOf { it[1] } * aspect
        val bottom = stroke.points.maxOf { it[1] } * aspect
        val center = (top + bottom) / 2
        // A character such as 三 may consist entirely of horizontal strokes.
        val width = stroke.points.maxOf { it[0] } - stroke.points.minOf { it[0] }
        val height = maxOf(bottom - top, width.coerceAtMost(.04f))
    }

    // Tall strokes locate the lines before dots and crossbars are assigned to them.
    val marks = strokes.mapIndexedNotNull { index, stroke ->
        if (stroke.tool == "pen") Mark(index, stroke) else null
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
        for (mark in line.sortedBy { it.index }) {
            val stroke = Ink.Stroke.builder()
            for ((x, y) in mark.stroke.points) stroke.addPoint(Ink.Point.create(x, y * aspect))
            ink.addStroke(stroke.build())
        }
        ink.build()
    }
}
