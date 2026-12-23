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
import com.scicc.omega.vision.engine.GeminiException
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

data class ChatMessage(
    val id: Long,
    val fromUser: Boolean,
    val text: String,
    val scope: String,
    val webSearch: Boolean = false,
    val offline: Boolean = false,
    val sources: List<WebSource> = emptyList(),
    val pending: Boolean = false,
    val error: Boolean = false
)

/** Restricts Ask AI to some images; null scope means the whole gallery. */
data class ChatScope(val label: String, val uris: List<String>)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val dao = AppDatabase.get(application).imageDao()
    private val settings = SettingsStore(application)
    private val analyzer = GalleryAnalyzer(application, dao)
    private val gemini = GeminiApiClient(application)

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

    private val _aiError = MutableStateFlow<String?>(null)
    /** Visible error banner for every AI failure (Ask AI, analysis, search expansion). */
    val aiError: StateFlow<String?> = _aiError.asStateFlow()

    private val _chatScope = MutableStateFlow<ChatScope?>(null)
    val chatScope: StateFlow<ChatScope?> = _chatScope.asStateFlow()

    val paused: StateFlow<Boolean> = GalleryAnalyzer.paused.asStateFlow()

    val failedCount: StateFlow<Int> =
        dao.observeFailedCount().stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    private var askJob: Job? = null
    private var retryAction: (() -> Unit)? = null

    private val _availableUpdate = MutableStateFlow<UpdateInfo?>(null)
    val availableUpdate: StateFlow<UpdateInfo?> = _availableUpdate.asStateFlow()

    private var scanJob: Job? = null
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

    fun startScan(forceReanalyze: Boolean, retryFailed: Boolean = false) {
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            _scanning.value = true
            loadMedia()
            try {
                val n = analyzer.scan(
                    forceReanalyze = forceReanalyze,
                    retryFailed = retryFailed,
                    onAiError = { msg ->
                        _aiError.value = "AI analysis stopped: $msg"
                        retryAction = { startScan(false, retryFailed = true) }
                    }
                ) { _progress.value = it }
                _status.value = if (n == 0) "Gallery is up to date" else "Analyzed $n image(s)"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _aiError.value = "Scan failed: ${e.message ?: e.javaClass.simpleName}"
                retryAction = { startScan(false) }
            } finally {
                _scanning.value = false
                _progress.value = null
            }
        }
    }

    fun togglePause() {
        GalleryAnalyzer.paused.value = !GalleryAnalyzer.paused.value
    }

    fun dismissAiError() {
        _aiError.value = null
    }

    fun retryAiError() {
        val action = retryAction
        _aiError.value = null
        action?.invoke()
    }

    fun cancelAsk() {
        askJob?.cancel()
    }

    fun saveSettings(key: String, webSearch: Boolean) {
        viewModelScope.launch {
            settings.setApiKey(key.trim())
            settings.setUseWebSearch(webSearch)
        }
    }

    fun setChatScope(label: String, uris: List<String>) {
        _chatScope.value = ChatScope(label, uris)
    }

    fun clearChatScope() {
        _chatScope.value = null
    }

    /** Asks in the current chat scope (whole gallery unless a scope was set). */
    fun ask(question: String) {
        val q = question.trim()
        if (q.isEmpty() || _asking.value) return
        val sc = _chatScope.value
        val all = observations.value
        val scopeObs = if (sc == null) all else {
            val set = sc.uris.toHashSet()
            all.filter { it.uri in set }
        }
        val label = sc?.label ?: "All Images (${all.size})"
        if (handleCommand(q, label, sc?.uris?.singleOrNull())) return
        runAsk(q, label) { key, web -> gemini.ask(key, web, q, label, scopeObs, all.size) }
    }

    /** Ask about a group of images (selection, AI category, search matches, viewer list). */
    fun askAbout(label: String, uris: List<String>, question: String) {
        setChatScope(label, uris)
        ask(question)
    }

    fun askAboutImage(obs: ImageObservation, question: String) {
        setChatScope(obs.displayName, listOf(obs.uri))
        ask(question)
    }

    /** Optional AI query expansion for the search box. */
    fun expandQuery(query: String, onResult: (List<String>) -> Unit) {
        viewModelScope.launch {
            val key = settings.apiKey.first().trim()
            if (key.isEmpty()) {
                _aiError.value = "Add a Gemini API key in More > Gemini AI to expand searches with AI."
                retryAction = null
                return@launch
            }
            try {
                onResult(gemini.expandQuery(key, query))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _aiError.value = (e as? GeminiException)?.message ?: "Search expansion failed: ${e.message}"
                retryAction = { expandQuery(query, onResult) }
            }
        }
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
        retryAction = { runAsk(question, scope, block) }
        _aiError.value = null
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
            val reply: ChatMessage
            try {
                val a = block(key, web)
                reply = ChatMessage(
                    botId, false, a.text, scope,
                    webSearch = a.usedWebSearch, offline = a.offline, sources = a.sources
                )
            } catch (e: CancellationException) {
                _messages.update { list ->
                    list.map { if (it.id == botId) ChatMessage(botId, false, "Request cancelled.", scope, error = true) else it }
                }
                throw e
            } catch (e: Exception) {
                val msg = (e as? GeminiException)?.message ?: "Something went wrong: ${e.message ?: e.javaClass.simpleName}"
                _aiError.value = msg
                _messages.update { list ->
                    list.map { if (it.id == botId) ChatMessage(botId, false, msg, scope, error = true) else it }
                }
                return@launch
            } finally {
                _asking.value = false
            }
            _messages.update { list -> list.map { if (it.id == botId) reply else it } }
        }
    }

}
