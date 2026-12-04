package eu.kanade.tachiyomi.ui.reader.setting

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class ReaderSettingsViewModel(
    readerState: StateFlow<ReaderViewModel.State>,
    val onChangeReadingMode: (ReadingMode) -> Unit,
    val onChangeOrientation: (ReaderOrientation) -> Unit,
    private val onChangeUpscaleEnabled: (Boolean) -> Unit,
    private val onChangeAiBackend: (ReaderPreferences.AiBackendMode) -> Unit,
    private val onChangeLocalAiPrefetch: (ReaderPreferences.LocalAiPrefetchMode) -> Unit,
    private val onChangeRemoteAiModel: (ReaderPreferences.RemoteAiModel) -> Unit,
    private val onChangeRemoteAiBatchMode: (ReaderPreferences.RemoteAiBatchMode) -> Unit,
    private val onChangeRemoteAiChapterMode: (ReaderPreferences.RemoteAiChapterMode) -> Unit,
    private val onChangeRemoteAiTargetWidth: (ReaderPreferences.RemoteAiModel, Int) -> Unit,
    val preferences: ReaderPreferences,
) : ViewModel() {

    val viewerFlow = readerState
        .map { it.viewer }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Lazily, null)

    val mangaFlow = readerState
        .map { it.manga }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Lazily, null)

    fun setUpscaleEnabled(enabled: Boolean) {
        onChangeUpscaleEnabled(enabled)
    }

    fun setAiBackendMode(mode: ReaderPreferences.AiBackendMode) {
        onChangeAiBackend(mode)
    }

    fun setLocalAiPrefetchMode(mode: ReaderPreferences.LocalAiPrefetchMode) {
        onChangeLocalAiPrefetch(mode)
    }

    fun setRemoteAiModel(mode: ReaderPreferences.RemoteAiModel) {
        onChangeRemoteAiModel(mode)
    }

    fun setRemoteAiTargetWidth(model: ReaderPreferences.RemoteAiModel, width: Int) {
        onChangeRemoteAiTargetWidth(model, width)
    }

    fun setRemoteAiBatchMode(mode: ReaderPreferences.RemoteAiBatchMode) {
        onChangeRemoteAiBatchMode(mode)
    }

    fun setRemoteAiChapterMode(mode: ReaderPreferences.RemoteAiChapterMode) {
        onChangeRemoteAiChapterMode(mode)
    }
}
