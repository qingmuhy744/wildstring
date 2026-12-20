package com.wildstring.app.ui

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal sealed interface ModelPackState {
    // A data object generates equals() that checkcasts and discards the value.
    // CodeQL reports that temporary as an unread local (alert 417).
    object Unknown : ModelPackState
    object NotDownloaded : ModelPackState
    object Downloading : ModelPackState
    object Downloaded : ModelPackState
    data class Failed(val message: String) : ModelPackState
}

internal val HANDWRITING_LANGUAGES = listOf("zh-Hans", "en-US")

/** App-scoped ML Kit language pack manager so downloads continue after leaving Settings. */
internal class HandwritingModelManager(private val scope: CoroutineScope) {
    private val mutableStates = MutableStateFlow<Map<String, ModelPackState>>(
        HANDWRITING_LANGUAGES.associateWith { ModelPackState.Unknown }
    )
    val states: StateFlow<Map<String, ModelPackState>> = mutableStates.asStateFlow()

    private val jobs = mutableMapOf<String, Job>()

    fun state(language: String): ModelPackState = mutableStates.value[language] ?: ModelPackState.Unknown

    fun isDownloadingAny(): Boolean = mutableStates.value.values.any { it is ModelPackState.Downloading }

    private fun managerOrNull(): RemoteModelManager? = runCatching { RemoteModelManager.getInstance() }.getOrNull()

    fun refresh(language: String? = null) {
        val targets = if (language != null) listOf(language) else HANDWRITING_LANGUAGES
        val manager = managerOrNull()
        if (manager == null) {
            mutableStates.update { current ->
                current + targets.filter { jobs[it]?.isActive != true }.associateWith { ModelPackState.NotDownloaded }
            }
            return
        }
        targets.forEach { lang ->
            if (jobs[lang]?.isActive == true) return@forEach
            scope.launch {
                val downloaded = try {
                    manager.isModelDownloaded(modelForLanguage(lang)).awaitTask()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (jobs[lang]?.isActive == true) return@launch
                if (downloaded != null) {
                    mutableStates.update { current ->
                        current + (lang to if (downloaded) ModelPackState.Downloaded else ModelPackState.NotDownloaded)
                    }
                }
            }
        }
    }

    fun download(language: String) {
        if (jobs[language]?.isActive == true) return
        val manager = managerOrNull()
        if (manager == null) {
            mutableStates.update { it + (language to ModelPackState.Failed("ML Kit unavailable")) }
            return
        }
        mutableStates.update { it + (language to ModelPackState.Downloading) }
        val job = scope.launch {
            try {
                val model = modelForLanguage(language)
                if (!manager.isModelDownloaded(model).awaitTask()) {
                    manager.download(model, DownloadConditions.Builder().build()).awaitTask()
                }
                mutableStates.update { it + (language to ModelPackState.Downloaded) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableStates.update {
                    it + (language to ModelPackState.Failed(e.localizedMessage.orEmpty()))
                }
            } finally {
                jobs.remove(language)
            }
        }
        jobs[language] = job
    }

    fun remove(language: String) {
        if (jobs[language]?.isActive == true) return
        val manager = managerOrNull()
        if (manager == null) {
            mutableStates.update { it + (language to ModelPackState.Failed("ML Kit unavailable")) }
            return
        }
        scope.launch {
            try {
                manager.deleteDownloadedModel(modelForLanguage(language)).awaitTask()
                mutableStates.update { it + (language to ModelPackState.NotDownloaded) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableStates.update {
                    it + (language to ModelPackState.Failed(e.localizedMessage.orEmpty()))
                }
            }
        }
    }
}
