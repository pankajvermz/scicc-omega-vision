package com.scicc.omega.vision.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scicc.omega.vision.BuildConfig
import com.scicc.omega.vision.data.AiCategoryStore
import com.scicc.omega.vision.data.AppDatabase
import com.scicc.omega.vision.data.ImageObservation
import com.scicc.omega.vision.data.MediaItem
import com.scicc.omega.vision.data.MediaKind
import com.scicc.omega.vision.data.MediaRepository
import com.scicc.omega.vision.data.RemoteRulesStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.scicc.omega.vision.data.SettingsStore
import com.scicc.omega.vision.engine.AiAnswer
import com.scicc.omega.vision.engine.GalleryAnalyzer
import com.scicc.omega.vision.engine.GeminiApiClient
import com.scicc.omega.vision.engine.DeepAnalyzer
import com.scicc.omega.vision.engine.GeminiCore
import com.scicc.omega.vision.engine.GeminiException
import kotlinx.coroutines.yield
import com.scicc.omega.vision.engine.ScanProgress
import com.scicc.omega.vision.engine.UpdateChecker
import com.scicc.omega.vision.engine.UpdateInfo
import com.scicc.omega.vision.engine.WebSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import com.scicc.omega.vision.data.CategoryRules
import com.scicc.omega.vision.data.CategoryRulesStore
import com.scicc.omega.vision.data.KeywordRule
import com.scicc.omega.vision.engine.CategoryClassifier
import com.scicc.omega.vision.engine.CategoryCommand
import com.scicc.omega.vision.engine.CategoryCommands
import com.scicc.omega.vision.engine.CategoryOrganizer
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DeepProgress(val done: Int, val total: Int, val currentName: String, val paused: Boolean = false)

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
    private val core = GeminiCore()
    private val gemini = GeminiApiClient(application, core)
    private val deepAnalyzer = DeepAnalyzer(application, core)

    private val rulesStore = CategoryRulesStore(application)
    private val remoteRules = RemoteRulesStore(application)
    private val aiStore = AiCategoryStore(application)

    private val rawObservations: StateFlow<List<ImageObservation>> =
        dao.observeAll().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Order matters: published rules first, online AI picks next, the user's own changes always win. */
    private fun effective(
        rules: CategoryRules,
        remote: List<KeywordRule>,
        ai: Map<String, String>
    ): CategoryRules = rules.copy(
        keywordRules = remote + rules.keywordRules,
        overrides = ai.filterValues { it.isNotBlank() } + rules.overrides
    )

    /** Analysis results after rules, AI picks, user corrections and small-category clean-up. */
    val observations: StateFlow<List<ImageObservation>> =
        combine(rawObservations, rulesStore.rules, remoteRules.rules, aiStore.map) { raw, rules, remote, ai ->
            CategoryOrganizer.organize(raw, effective(rules, remote, ai))
        }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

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

    private val _availableUpdate = MutableStateFlow<UpdateInfo?>(null)
    val availableUpdate: StateFlow<UpdateInfo?> = _availableUpdate.asStateFlow()

    private var scanJob: Job? = null
    private var deepJob: Job? = null
    private var deepPaused = false
    private var askJob: Job? = null
    private var expandJob: Job? = null

    private val _deep = MutableStateFlow<DeepProgress?>(null)
    val deepProgress: StateFlow<DeepProgress?> = _deep.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _expansion = MutableStateFlow<Pair<String, List<String>>?>(null)
    val expansion: StateFlow<Pair<String, List<String>>?> = _expansion.asStateFlow()

    fun dismissError() {
        _error.value = null
    }
    private var nextId = 1L

    init {
        checkForUpdates()
    }

    fun dismissUpdate() {
        _availableUpdate.value = null
    }

    /** Quietly refreshes the published category rules and looks for a newer app build. */
    private fun checkForUpdates() {
        viewModelScope.launch {
            try {
                remoteRules.refreshIfStale()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // rules stay as they were
            }
            _availableUpdate.value = UpdateChecker.check(BuildConfig.BUILD_NUMBER)
        }
    }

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
                val prefs = getApplication<Application>()
                    .getSharedPreferences("classifier", android.content.Context.MODE_PRIVATE)
                val migrate = !prefs.getBoolean("v4_done", false)
                val n = analyzer.scan(forceReanalyze || migrate) { _progress.value = it }
                prefs.edit().putBoolean("v4_done", true).apply()
                _status.value = if (n == 0) "Gallery is up to date" else "Analyzed $n image(s)"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _status.value = "Scan failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                _scanning.value = false
                _progress.value = null
            }
            startDeep()
        }
    }

    /** Starts (or continues) the Gemini deep analysis of every photo that is new, outdated or failed. */
    fun startDeep(retryFailed: Boolean = false) {
        if (deepJob?.isActive == true) return
        deepPaused = false
        deepJob = viewModelScope.launch { runDeep(retryFailed) }
    }

    fun pauseDeep() {
        deepPaused = true
        deepJob?.cancel()
        deepJob = null
        _deep.update { it?.copy(paused = true) ?: DeepProgress(0, 0, "", true) }
    }

    fun resumeDeep() = startDeep()

    fun retryFailedDeep() = startDeep(true)

    private suspend fun runDeep(retryFailed: Boolean) {
        val key = settings.apiKey.first().trim()
        if (key.isEmpty() || !settings.deepAnalysis.first()) {
            _deep.value = null
            return
        }
        try {
            if (retryFailed) dao.resetFailedDeep()
            val todo = dao.getNeedingDeep(MAX_DEEP_ATTEMPTS, DeepAnalyzer.VERSION)
            if (todo.isEmpty()) return
            val known = observations.value.map { it.category }.distinct()
            var done = 0
            var failed = 0
            _deep.value = DeepProgress(0, todo.size, "")
            for (o in todo) {
                yield()
                _deep.value = DeepProgress(done, todo.size, o.displayName)
                try {
                    val r = deepAnalyzer.analyze(key, o, known)
                    val ocr = if (r.ocrText.length >= o.ocrText.length) r.ocrText else o.ocrText
                    dao.saveDeep(
                        o.uri, r.summary, r.keywords, r.objectsAndScenes, r.category, r.confidence,
                        System.currentTimeMillis(), DeepAnalyzer.VERSION, ocr
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GeminiException) {
                    if (e.stopsBatch) {
                        _error.value = "Deep analysis stopped after $done of ${todo.size}: ${e.message}"
                        return
                    }
                    dao.markDeepFailed(o.uri, System.currentTimeMillis())
                    failed++
                } catch (e: Exception) {
                    dao.markDeepFailed(o.uri, System.currentTimeMillis())
                    failed++
                }
                done++
            }
            _status.value = "AI analysis finished: ${done - failed} analysed" +
                if (failed > 0) ", $failed failed (will retry)" else ""
        } finally {
            if (!deepPaused) _deep.value = null
        }
    }

    /** Optional AI query expansion for search; result arrives through [expansion]. */
    fun expandSearch(query: String) {
        expandJob?.cancel()
        expandJob = viewModelScope.launch {
            val key = settings.apiKey.first().trim()
            if (key.isEmpty()) {
                _expansion.value = null
                return@launch
            }
            _expansion.value = query to gemini.expandQuery(key, query)
        }
    }

    fun saveSettings(key: String, webSearch: Boolean) {
        viewModelScope.launch {
            settings.setApiKey(key.trim())
            settings.setUseWebSearch(webSearch)
            startDeep()
        }
    }

    fun askAllImages(question: String) =
        askScope("All Images (${observations.value.size})", observations.value.map { it.uri }, question)

    fun askAboutImage(obs: ImageObservation, question: String) =
        askScope(obs.displayName, listOf(obs.uri), question)

    /** Ask AI about any set of photos: one, selected, a whole category, search results. */
    fun askScope(label: String, uris: List<String>, question: String) {
        val q = question.trim()
        if (q.isEmpty() || _asking.value) return
        val set = uris.toSet()
        val imgs = observations.value.filter { it.uri in set }
        val scope = if (imgs.size == 1 || label.startsWith("All Images")) label else "$label (${imgs.size})"
        if (handleCommand(q, scope, imgs.singleOrNull()?.uri)) return
        runAsk(q, scope) { key, web -> gemini.ask(key, web, q, scope, imgs) }
    }

    fun cancelAsk() {
        askJob?.cancel()
    }

    private fun postLocal(question: String, scope: String, answer: String) {
        val userId = nextId++
        val botId = nextId++
        _messages.update {
            it + ChatMessage(userId, true, question, scope) +
                ChatMessage(botId, false, answer, scope, offline = true)
        }
    }

    private fun currentRules(): CategoryRules =
        effective(rulesStore.rules.value, remoteRules.rules.value, aiStore.map.value)

    /** Category-editing requests ("move dog photos to Pets") are handled on the device. */
    private fun handleCommand(question: String, scope: String, currentUri: String?): Boolean {
        val existing = observations.value.flatMap { it.categories() }.distinct()
        val cmd = CategoryCommands.parse(question, existing) ?: return false
        val reply: String = when (cmd) {
            is CategoryCommand.MoveKeyword -> {
                rulesStore.update { r ->
                    r.copy(keywordRules = r.keywordRules + cmd.keywords.map { KeywordRule(it, cmd.category) })
                }
                val n = CategoryOrganizer.organize(rawObservations.value, currentRules())
                    .count { it.category == cmd.category }
                "Done. Photos matching ${cmd.keywords.joinToString(", ") { "\"$it\"" }} now go to " +
                    "\"${cmd.category}\" ($n photo(s) in it now). New photos follow this rule too. " +
                    "Say \"undo category changes\" to revert."
            }
            is CategoryCommand.MoveCategory -> {
                rulesStore.update { r -> r.copy(renames = r.renames + (cmd.from to cmd.to)) }
                val n = CategoryOrganizer.organize(rawObservations.value, currentRules())
                    .count { it.category == cmd.to }
                "Done. \"${cmd.from}\" is now \"${cmd.to}\" ($n photo(s))."
            }
            is CategoryCommand.MoveThis -> {
                if (currentUri == null) {
                    "Open a photo first, then tell me where it belongs (for example: move this to Family)."
                } else {
                    rulesStore.update { r -> r.copy(overrides = r.overrides + (currentUri to cmd.category)) }
                    "Done. This photo is now in \"${cmd.category}\"."
                }
            }
            CategoryCommand.Reset -> {
                rulesStore.update { CategoryRules() }
                aiStore.clear()
                "All your category changes were removed. Categories are back to the automatic ones."
            }
            CategoryCommand.ShowRules -> {
                val r = rulesStore.rules.value
                if (r.isEmpty()) "You have no category changes yet."
                else buildString {
                    r.keywordRules.forEach { append("- \"${it.keyword}\" -> ${it.category}\n") }
                    r.renames.forEach { append("- category ${it.key} -> ${it.value}\n") }
                    if (r.overrides.isNotEmpty()) append("- ${r.overrides.size} photo(s) moved one by one\n")
                }.trim()
            }
        }
        postLocal(question, scope, reply)
        return true
    }

    private fun runAsk(
        question: String,
        scope: String,
        block: suspend (apiKey: String, useWeb: Boolean) -> AiAnswer
    ) {
        _asking.value = true
        askJob = viewModelScope.launch {
            val key = settings.apiKey.first().trim()
            val web = settings.useWebSearch.first()
            val effectiveWeb = key.isNotEmpty() && web
            val userId = nextId++
            val botId = nextId++
            _messages.update {
                it + ChatMessage(userId, true, question, scope) +
                    ChatMessage(botId, false, "", scope, webSearch = effectiveWeb, pending = true)
            }
            fun replace(m: ChatMessage) = _messages.update { list -> list.map { if (it.id == botId) m else it } }
            try {
                val a = block(key, web)
                replace(
                    ChatMessage(
                        botId, false, a.text, scope,
                        webSearch = a.usedWebSearch, offline = a.offline, sources = a.sources
                    )
                )
            } catch (e: CancellationException) {
                replace(ChatMessage(botId, false, "Cancelled.", scope))
                throw e
            } catch (e: GeminiException) {
                _error.value = e.message
                replace(ChatMessage(botId, false, "Could not get an answer: ${e.message}", scope))
            } catch (e: Exception) {
                val m = "Something went wrong: ${e.message ?: e.javaClass.simpleName}"
                _error.value = m
                replace(ChatMessage(botId, false, m, scope))
            } finally {
                _asking.value = false
            }
        }
    }

    private companion object {
        const val MAX_DEEP_ATTEMPTS = 3
    }
}
