package com.scicc.omega.vision.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scicc.omega.vision.data.AppDatabase
import com.scicc.omega.vision.data.ImageObservation
import com.scicc.omega.vision.data.MediaItem
import com.scicc.omega.vision.data.MediaKind
import com.scicc.omega.vision.data.MediaRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.scicc.omega.vision.data.SettingsStore
import com.scicc.omega.vision.engine.AiAnswer
import com.scicc.omega.vision.engine.GalleryAnalyzer
import com.scicc.omega.vision.engine.GeminiApiClient
import com.scicc.omega.vision.engine.ScanProgress
import com.scicc.omega.vision.engine.WebSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChatMessage(
    val id: Long,
    val fromUser: Boolean,
    val text: String,
    val scope: String,
    val webSearch: Boolean = false,
    val offline: Boolean = false,
    val sources: List<WebSource> = emptyList(),
    val pending: Boolean = false
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val dao = AppDatabase.get(application).imageDao()
    private val settings = SettingsStore(application)
    private val analyzer = GalleryAnalyzer(application, dao)
    private val gemini = GeminiApiClient(application)

    val observations: StateFlow<List<ImageObservation>> =
        dao.observeAll().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val apiKey: StateFlow<String> =
        settings.apiKey.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val useWebSearch: StateFlow<Boolean> =
        settings.useWebSearch.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    private val _images = MutableStateFlow<List<MediaItem>>(emptyList())
    val images: StateFlow<List<MediaItem>> = _images.asStateFlow()
    private val _videos = MutableStateFlow<List<MediaItem>>(emptyList())
    val videos: StateFlow<List<MediaItem>> = _videos.asStateFlow()
    private val _audios = MutableStateFlow<List<MediaItem>>(emptyList())
    val audios: StateFlow<List<MediaItem>> = _audios.asStateFlow()

    fun loadMedia() {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val i = withContext(Dispatchers.IO) { MediaRepository.query(app, MediaKind.IMAGE) }
            _images.value = i
            val v = withContext(Dispatchers.IO) { MediaRepository.query(app, MediaKind.VIDEO) }
            _videos.value = v
            val a = withContext(Dispatchers.IO) { MediaRepository.query(app, MediaKind.AUDIO) }
            _audios.value = a
        }
    }

    private val _selectedCategory = MutableStateFlow<String?>(null)
    val selectedCategory: StateFlow<String?> = _selectedCategory.asStateFlow()

    private val _progress = MutableStateFlow<ScanProgress?>(null)
    val progress: StateFlow<ScanProgress?> = _progress.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _asking = MutableStateFlow(false)
    val asking: StateFlow<Boolean> = _asking.asStateFlow()

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    private var scanJob: Job? = null
    private var nextId = 1L

    fun selectCategory(category: String?) {
        _selectedCategory.value = category
    }

    fun clearStatus() {
        _status.value = null
    }

    fun startScan(forceReanalyze: Boolean) {
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            _scanning.value = true
            loadMedia()
            try {
                val n = analyzer.scan(forceReanalyze) { _progress.value = it }
                _status.value = if (n == 0) "Gallery is up to date" else "Analyzed $n image(s)"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _status.value = "Scan failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                _scanning.value = false
                _progress.value = null
            }
        }
    }

    fun saveSettings(key: String, webSearch: Boolean) {
        viewModelScope.launch {
            settings.setApiKey(key.trim())
            settings.setUseWebSearch(webSearch)
        }
    }

    fun askAllImages(question: String) {
        val q = question.trim()
        if (q.isEmpty() || _asking.value) return
        val scope = "All Images (${observations.value.size})"
        runAsk(q, scope) { key, web -> gemini.askAboutAll(key, web, q, dao.getAll()) }
    }

    fun askAboutImage(obs: ImageObservation, question: String) {
        val q = question.trim()
        if (q.isEmpty() || _asking.value) return
        runAsk(q, obs.displayName) { key, web -> gemini.askAboutImage(key, web, q, obs) }
    }

    private fun runAsk(
        question: String,
        scope: String,
        block: suspend (apiKey: String, useWeb: Boolean) -> AiAnswer
    ) {
        _asking.value = true
        viewModelScope.launch {
            val key = settings.apiKey.first().trim()
            val web = settings.useWebSearch.first()
            val effectiveWeb = key.isNotEmpty() && web
            val userId = nextId++
            val botId = nextId++
            _messages.update {
                it + ChatMessage(userId, true, question, scope) +
                    ChatMessage(botId, false, "", scope, webSearch = effectiveWeb, pending = true)
            }
            val reply = try {
                val a = block(key, web)
                ChatMessage(
                    botId, false, a.text, scope,
                    webSearch = a.usedWebSearch, offline = a.offline, sources = a.sources
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ChatMessage(
                    botId, false,
                    "Something went wrong: ${e.message ?: e.javaClass.simpleName}",
                    scope, webSearch = false
                )
            } finally {
                _asking.value = false
            }
            _messages.update { list -> list.map { if (it.id == botId) reply else it } }
        }
    }
}
