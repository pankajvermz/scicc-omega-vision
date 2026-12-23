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
import com.scicc.omega.vision.engine.OnlineCategorizer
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
    val pending: Boolean = false
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val dao = AppDatabase.get(application).imageDao()
    private val settings = SettingsStore(application)
    private val analyzer = GalleryAnalyzer(application, dao)
    private val gemini = GeminiApiClient(application)
    private val onlineCategorizer = OnlineCategorizer(application)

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
    private var aiJob: Job? = null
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
            classifyOnline()
        }
    }

    /**
     * When a Gemini key is saved and the phone is online, photos still in Uncategorized get an
     * online second opinion (a small batch per scan). Each result is validated before it is used.
     */
    private fun classifyOnline() {
        if (aiJob?.isActive == true) return
        aiJob = viewModelScope.launch {
            val key = settings.apiKey.first().trim()
            if (key.isEmpty()) return@launch
            val uncategorized = CategoryClassifier.UNCATEGORIZED
            val known = observations.value.map { it.category }.filter { it != uncategorized }.distinct()
            val todo = observations.value
                .filter { it.category == uncategorized && aiStore.map.value[it.uri] == null }
                .take(AI_BATCH)
            var sorted = 0
            var failures = 0
            for (o in todo) {
                val suggestion = try {
                    onlineCategorizer.suggest(key, o, known)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (suggestion == null) {
                    failures++
                    if (failures >= 3) break
                    continue
                }
                failures = 0
                if (suggestion.equals(uncategorized, ignoreCase = true)) {
                    aiStore.put(o.uri, "")
                } else {
                    aiStore.put(o.uri, suggestion)
                    sorted++
                }
            }
            if (sorted > 0) _status.value = "Online AI sorted $sorted more photo(s)"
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
        if (handleCommand(q, scope, null)) return
        runAsk(q, scope) { key, web -> gemini.askAboutAll(key, web, q, observations.value) }
    }

    fun askAboutImage(obs: ImageObservation, question: String) {
        val q = question.trim()
        if (q.isEmpty() || _asking.value) return
        if (handleCommand(q, obs.displayName, obs.uri)) return
        runAsk(q, obs.displayName) { key, web -> gemini.askAboutImage(key, web, q, obs) }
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

    private companion object {
        const val AI_BATCH = 25
    }
}
