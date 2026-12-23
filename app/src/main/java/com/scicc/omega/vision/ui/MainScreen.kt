package com.scicc.omega.vision.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.scicc.omega.vision.data.ImageObservation
import com.scicc.omega.vision.data.MediaItem
import com.scicc.omega.vision.data.MediaKind
import com.scicc.omega.vision.data.SearchIndex
import com.scicc.omega.vision.data.toMediaItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private class ViewerState(val items: List<MediaItem>, val index: Int)

@Composable
fun MainScreen(vm: MainViewModel = viewModel()) {
    val context = LocalContext.current
    val observations by vm.observations.collectAsState()
    val images by vm.images.collectAsState()
    val videos by vm.videos.collectAsState()
    val audios by vm.audios.collectAsState()
    val selectedCategory by vm.selectedCategory.collectAsState()
    val progress by vm.progress.collectAsState()
    val scanning by vm.scanning.collectAsState()
    val apiKey by vm.apiKey.collectAsState()
    val useWeb by vm.useWebSearch.collectAsState()
    val messages by vm.messages.collectAsState()
    val asking by vm.asking.collectAsState()
    val status by vm.status.collectAsState()
    val aiError by vm.aiError.collectAsState()
    val paused by vm.paused.collectAsState()
    val chatScope by vm.chatScope.collectAsState()
    val failedCount by vm.failedCount.collectAsState()

    val permissions = remember {
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, permissions[0]) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result -> hasPermission = result[permissions[0]] == true }

    // 0 Images, 1 Video, 2 Ask AI, 3 Audio, 4 More
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var imagesSub by rememberSaveable { mutableIntStateOf(0) }
    var viewer by remember { mutableStateOf<ViewerState?>(null) }
    val snackbar = remember { SnackbarHostState() }
    // Ask AI dialog request from any view: scope label + images.
    var askRequest by remember { mutableStateOf<Pair<String, List<String>>?>(null) }

    LaunchedEffect(hasPermission) {
        if (hasPermission) {
            vm.loadMedia()
            vm.startScan(false)
        }
    }
    LaunchedEffect(status) {
        status?.let {
            snackbar.showSnackbar(it)
            vm.clearStatus()
        }
    }

    val geminiActive = apiKey.isNotBlank()
    val obsMap = remember(observations) { observations.associateBy { it.uri } }

    val openMedia: (List<MediaItem>, Int) -> Unit = { items, index ->
        val item = items.getOrNull(index)
        if (item != null) {
            if (item.kind == MediaKind.IMAGE) {
                viewer = ViewerState(items, index)
            } else {
                openExternal(context, item)
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(
                    selected = tab == 0, onClick = { tab = 0 },
                    icon = { Icon(Icons.Default.PhotoLibrary, contentDescription = null) },
                    label = { Text("Images") }
                )
                NavigationBarItem(
                    selected = tab == 1, onClick = { tab = 1 },
                    icon = { Icon(Icons.Default.Videocam, contentDescription = null) },
                    label = { Text("Video") }
                )
                NavigationBarItem(
                    selected = tab == 2, onClick = { tab = 2 },
                    icon = { Icon(Icons.Default.AutoAwesome, contentDescription = null) },
                    label = { Text("Ask AI") }
                )
                NavigationBarItem(
                    selected = tab == 3, onClick = { tab = 3 },
                    icon = { Icon(Icons.Default.MusicNote, contentDescription = null) },
                    label = { Text("Audio") }
                )
                NavigationBarItem(
                    selected = tab == 4, onClick = { tab = 4 },
                    icon = { Icon(Icons.Default.MoreHoriz, contentDescription = null) },
                    label = { Text("More") }
                )
            }
        }
    ) { inner ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(inner)
                .consumeWindowInsets(inner)
                .imePadding()
        ) {
            if (!hasPermission) {
                PermissionCard(onRequest = { permissionLauncher.launch(permissions) })
            } else {
                aiError?.let { ErrorBanner(it, onRetry = { vm.retryAiError() }, onDismiss = { vm.dismissAiError() }) }
                if (scanning) ProgressBanner(progress, paused, onTogglePause = { vm.togglePause() })
                when (tab) {
                    0 -> ImagesTab(
                        images = images,
                        observations = observations,
                        sub = imagesSub,
                        onSub = { imagesSub = it },
                        selected = selectedCategory,
                        scanning = scanning,
                        onSelect = { vm.selectCategory(it) },
                        onReanalyze = { vm.startScan(true) },
                        failedCount = failedCount,
                        onRetryFailed = { vm.startScan(false, retryFailed = true) },
                        onAsk = { label, uris -> askRequest = label to uris },
                        onExpandQuery = { q, cb -> vm.expandQuery(q, cb) },
                        onOpen = openMedia,
                        modifier = Modifier.weight(1f)
                    )
                    1 -> MediaTab(
                        kind = MediaKind.VIDEO,
                        items = videos,
                        emptyText = "No videos found",
                        onOpen = openMedia,
                        modifier = Modifier.weight(1f)
                    )
                    2 -> ChatTab(
                        messages = messages,
                        asking = asking,
                        imageCount = observations.size,
                        geminiActive = geminiActive,
                        webSearch = useWeb,
                        scope = chatScope,
                        onClearScope = { vm.clearChatScope() },
                        onCancel = { vm.cancelAsk() },
                        onSend = { vm.ask(it) },
                        modifier = Modifier.weight(1f)
                    )
                    3 -> MediaTab(
                        kind = MediaKind.AUDIO,
                        items = audios,
                        emptyText = "No audio files found",
                        onOpen = openMedia,
                        modifier = Modifier.weight(1f)
                    )
                    else -> MoreTab(
                        observations = observations,
                        totalImages = images.size,
                        apiKey = apiKey,
                        webSearch = useWeb,
                        scanning = scanning,
                        onScan = { vm.startScan(false) },
                        onReanalyze = { vm.startScan(true) },
                        onSave = { key, web -> vm.saveSettings(key, web) },
                        onOpenCategory = { category ->
                            vm.selectCategory(category)
                            imagesSub = 2
                            tab = 0
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }

    askRequest?.let { (label, uris) ->
        AskAiDialog(
            scopeLabel = label,
            count = uris.size,
            onDismiss = { askRequest = null },
            onSend = { q ->
                vm.askAbout(label, uris, q)
                askRequest = null
                tab = 2
            }
        )
    }

    val v = viewer
    if (v != null) {
        ImageViewer(
            items = v.items,
            startIndex = v.index,
            obsMap = obsMap,
            onDismiss = { viewer = null },
            onAsk = { obs, question ->
                vm.askAboutImage(obs, question)
                viewer = null
                tab = 2
            },
            onAskAll = { uris ->
                viewer = null
                askRequest = "Opened images" to uris
            }
        )
    }
}

private fun openExternal(context: Context, item: MediaItem) {
    try {
        val fallback = if (item.kind == MediaKind.VIDEO) "video/*" else "audio/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(item.uri), item.mime.ifBlank { fallback })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        Toast.makeText(context, "No app found to open this file", Toast.LENGTH_SHORT).show()
    }
}

// ------------------------------------------------------------------ images tab

@Composable
private fun ImagesTab(
    images: List<MediaItem>,
    observations: List<ImageObservation>,
    sub: Int,
    onSub: (Int) -> Unit,
    selected: String?,
    scanning: Boolean,
    onSelect: (String?) -> Unit,
    onReanalyze: () -> Unit,
    failedCount: Int,
    onRetryFailed: () -> Unit,
    onAsk: (String, List<String>) -> Unit,
    onExpandQuery: (String, (List<String>) -> Unit) -> Unit,
    onOpen: (List<MediaItem>, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var query by rememberSaveable { mutableStateOf("") }
    var expansions by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(query) { expansions = emptyList() }
    Column(modifier) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) {
                        Icon(Icons.Default.Close, contentDescription = "Clear")
                    }
                }
            },
            placeholder = { Text("Search by AI keyword, text or name") },
            shape = RoundedCornerShape(28.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        )
        if (query.isNotBlank()) {
            val found = remember(observations, query, expansions) {
                SearchIndex.search(observations, query, expansions)
            }
            val results = remember(found) { found.map { it.toMediaItem() } }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "${results.size} results" + if (expansions.isNotEmpty()) " (+AI terms)" else "",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp
                )
                Row {
                    TextButton(onClick = { onExpandQuery(query.trim()) { expansions = it } }) { Text("Expand with AI") }
                    TextButton(
                        onClick = { onAsk("Search: ${query.trim()}", found.map { it.uri }) },
                        enabled = results.isNotEmpty()
                    ) { Text("Ask AI") }
                }
            }
            ThumbGrid(results, onOpen = { onOpen(results, it) })
        } else {
            SubTabs(listOf("All", "Folders", "AI Categories"), sub, onSelect = onSub)
            when (sub) {
                0 -> if (images.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No photos found", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    MediaCollection(images, MediaKind.IMAGE, onOpen = { onOpen(images, it) })
                }
                1 -> if (images.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No photos found", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    FolderSection(images, MediaKind.IMAGE, onOpen)
                }
                else -> CategoriesView(
                    observations = observations,
                    selected = selected,
                    scanning = scanning,
                    onSelect = onSelect,
                    onReanalyze = onReanalyze,
                    failedCount = failedCount,
                    onRetryFailed = onRetryFailed,
                    onAsk = onAsk,
                    onOpen = onOpen
                )
            }
        }
    }
}

@Composable
private fun ThumbGrid(
    items: List<MediaItem>,
    onOpen: (Int) -> Unit,
    captions: Map<String, String> = emptyMap(),
    selectedUris: Set<String> = emptySet(),
    onLongPress: ((Int) -> Unit)? = null
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        contentPadding = PaddingValues(6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        items(count = items.size, key = { items[it].uri }) { i ->
            val item = items[i]
            MediaThumb(
                item,
                onClick = { onOpen(i) },
                caption = captions[item.uri],
                selected = item.uri in selectedUris,
                onLongClick = onLongPress?.let { f -> { f(i) } }
            )
        }
    }
}

@Composable
private fun CategoriesView(
    observations: List<ImageObservation>,
    selected: String?,
    scanning: Boolean,
    onSelect: (String?) -> Unit,
    onReanalyze: () -> Unit,
    failedCount: Int,
    onRetryFailed: () -> Unit,
    onAsk: (String, List<String>) -> Unit,
    onOpen: (List<MediaItem>, Int) -> Unit
) {
    var selectedUris by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(selected) { selectedUris = emptySet() }
    val selecting = selectedUris.isNotEmpty()
    val counts = remember(observations) {
        observations.flatMap { it.categories() }.groupingBy { it }.eachCount().entries
            .sortedByDescending { it.value }
    }
    val filtered = remember(observations, selected) {
        if (selected == null) observations else observations.filter { selected in it.categories() }
    }
    val items = remember(filtered) { filtered.map { it.toMediaItem() } }
    val captions = remember(filtered) {
        filtered.associate { it.uri to it.categories().joinToString(" + ") }
    }
    Column(Modifier.fillMaxSize()) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                FilterChip(
                    selected = selected == null,
                    onClick = { onSelect(null) },
                    label = { Text("All (${observations.size})") }
                )
            }
            items(counts.size, key = { counts[it].key }) { i ->
                val entry = counts[i]
                FilterChip(
                    selected = selected == entry.key,
                    onClick = { onSelect(entry.key) },
                    label = { Text("${entry.key} (${entry.value})") }
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                if (selecting) "${selectedUris.size} selected" else "${filtered.size} images",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp
            )
            Row {
                TextButton(
                    onClick = { onAsk("AI Category: ${selected ?: "All"}", filtered.map { it.uri }) },
                    enabled = filtered.isNotEmpty()
                ) { Text("Ask AI") }
                if (failedCount > 0) {
                    OutlinedButton(onClick = onRetryFailed, enabled = !scanning) { Text("Retry failed ($failedCount)") }
                    Spacer(Modifier.width(6.dp))
                }
                OutlinedButton(onClick = onReanalyze, enabled = !scanning) {
                    Text("Re-analyze all")
                }
            }
        }
        if (selecting) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.fillMaxWidth()) {
                Row(
                    Modifier.padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("${selectedUris.size} selected", modifier = Modifier.weight(1f), fontSize = 13.sp)
                    TextButton(onClick = { selectedUris = filtered.map { it.uri }.toSet() }) { Text("Select all") }
                    Button(onClick = {
                        onAsk("Selected images", selectedUris.toList())
                        selectedUris = emptySet()
                    }) { Text("Ask AI") }
                    TextButton(onClick = { selectedUris = emptySet() }) { Text("Clear") }
                }
            }
        }
        if (items.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (scanning) "Analyzing your gallery\u2026" else "No analyzed images yet",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            ThumbGrid(
                items,
                onOpen = { i ->
                    if (selecting) {
                        val u = items[i].uri
                        selectedUris = if (u in selectedUris) selectedUris - u else selectedUris + u
                    } else onOpen(items, i)
                },
                captions = captions,
                selectedUris = selectedUris,
                onLongPress = { i -> selectedUris = selectedUris + items[i].uri }
            )
        }
    }
}

// ------------------------------------------------------------------ more tab

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 6.dp)
    )
}

@Composable
private fun MoreTab(
    observations: List<ImageObservation>,
    totalImages: Int,
    apiKey: String,
    webSearch: Boolean,
    scanning: Boolean,
    onScan: () -> Unit,
    onReanalyze: () -> Unit,
    onSave: (String, Boolean) -> Unit,
    onOpenCategory: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var key by remember(apiKey) { mutableStateOf(apiKey) }
    var web by remember(webSearch) { mutableStateOf(webSearch) }
    var visible by remember { mutableStateOf(false) }
    val counts = remember(observations) {
        observations.flatMap { it.categories() }.groupingBy { it }.eachCount().entries
            .sortedByDescending { it.value }
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Text("More", fontWeight = FontWeight.Bold, fontSize = 26.sp)

        SectionTitle("Analysis")
        Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${observations.size} of $totalImages photos analysed")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onScan, enabled = !scanning) { Text("Scan new photos") }
                    OutlinedButton(onClick = onReanalyze, enabled = !scanning) { Text("Re-analyze all") }
                }
            }
        }

        SectionTitle("Analysed image categories")
        Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.fillMaxWidth()) {
                if (counts.isEmpty()) {
                    Text(
                        "No analysed images yet",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
                counts.forEach { entry ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onOpenCategory(entry.key) }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(entry.key, modifier = Modifier.weight(1f))
                        Text(
                            entry.value.toString(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 8.dp)
                        )
                        Icon(
                            Icons.Default.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        SectionTitle("Gemini AI")
        Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    label = { Text("Gemini API key") },
                    singleLine = true,
                    visualTransformation = if (visible) VisualTransformation.None
                    else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { visible = !visible }) {
                            Text(if (visible) "Hide" else "Show")
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Google Search grounding")
                        Text(
                            "Let Gemini use the web for outside facts",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = web, onCheckedChange = { web = it })
                }
                Text(
                    "Leave the key empty to stay fully offline. The key is stored only on this device.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = { onSave(key, web) }) { Text("Save") }
            }
        }

        SectionTitle("About")
        Text(
            "SCICC-OMEGA Vision 1.1.0\nPhotos are analysed on this device only.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp
        )
        Spacer(Modifier.size(24.dp))
    }
}

// ------------------------------------------------------------------ full-screen viewer

@Composable
private fun ImageViewer(
    items: List<MediaItem>,
    startIndex: Int,
    obsMap: Map<String, ImageObservation>,
    onDismiss: () -> Unit,
    onAsk: (ImageObservation, String) -> Unit,
    onAskAll: (List<String>) -> Unit
) {
    val pager = rememberPagerState(initialPage = startIndex.coerceIn(0, items.lastIndex)) { items.size }
    var showInfo by remember { mutableStateOf(false) }
    val current = items.getOrNull(pager.currentPage)
    val obs = current?.let { obsMap[it.uri] }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
                ZoomableImage(items[page])
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .background(Color(0x66000000))
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
                }
                Text(
                    "${pager.currentPage + 1} / ${items.size}",
                    color = Color.White,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { showInfo = !showInfo }) {
                    Icon(
                        Icons.Default.Info,
                        contentDescription = "Info",
                        tint = if (showInfo) MaterialTheme.colorScheme.primary else Color.White
                    )
                }
            }
            if (current != null) {
                if (showInfo) {
                    InfoPanel(
                        item = current,
                        obs = obs,
                        relatedCount = items.size,
                        onAsk = onAsk,
                        onAskAll = { onAskAll(items.map { it.uri }) },
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                } else {
                    val cats = obs?.categories()?.joinToString(" + ")
                    Text(
                        cats ?: "Not analysed yet",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(12.dp)
                            .background(Color(0xAA000000), RoundedCornerShape(12.dp))
                            .clickable { showInfo = true }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoPanel(
    item: MediaItem,
    obs: ImageObservation?,
    relatedCount: Int,
    onAsk: (ImageObservation, String) -> Unit,
    onAskAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    var question by rememberSaveable(item.uri) { mutableStateOf("") }
    val date = remember(item) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(item.dateSec * 1000L))
    }
    val all = remember(obs) { obs?.labelList() ?: emptyList() }
    val keywords = all.filter { !it.startsWith("Why: ") }
    val reasons = all.filter { it.startsWith("Why: ") }.map { it.removePrefix("Why: ") }

    Surface(
        color = Color(0xEE0B1120),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        modifier = modifier.fillMaxWidth().heightIn(max = 460.dp)
    ) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(item.name, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            InfoRow("Folder", item.bucket.ifBlank { "-" })
            InfoRow("Date", date)
            if (obs == null) {
                Text(
                    "This photo has not been analysed yet. Use More > Scan new photos.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp
                )
            } else {
                InfoRow("Categories", obs.categories().joinToString(", "), highlight = true)
                InfoRow("Resolution", "${obs.width} x ${obs.height}")
                InfoRow("Analysis", obs.analysisStatus + if (obs.analysisSource == ImageObservation.SOURCE_GEMINI) " (AI)" else " (on-device)")
                if (obs.analysisError.isNotBlank()) {
                    Text(obs.analysisError, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }

                if (obs.summary.isNotBlank()) {
                    Text("Summary", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.secondary)
                    SelectionContainer { Text(obs.summary, fontSize = 13.sp) }
                }

                Text("AI keywords", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.secondary)
                val kw = obs.keywordList().ifEmpty { keywords }
                if (kw.isEmpty()) {
                    Text("No keywords above the confidence threshold", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                } else {
                    Text(kw.joinToString(", "), fontSize = 13.sp)
                }

                if (reasons.isNotEmpty()) {
                    Text("Why this category", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.secondary)
                    reasons.forEach { Text("\u2022 $it", fontSize = 13.sp) }
                }

                Text("Extracted text (OCR)", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.secondary)
                if (obs.ocrText.isBlank()) {
                    Text("No text detected", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                } else {
                    SelectionContainer { Text(obs.ocrText, fontSize = 13.sp) }
                }

                Text("Ask AI about this image", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("e.g. What is shown here?") },
                    maxLines = 3
                )
                Button(
                    onClick = { onAsk(obs, question) },
                    enabled = question.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Ask")
                }
                if (relatedCount > 1) {
                    OutlinedButton(onClick = onAskAll, modifier = Modifier.fillMaxWidth()) {
                        Text("Ask AI about all $relatedCount related images")
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoomableImage(item: MediaItem) {
    val context = LocalContext.current
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = {
                    if (scale > 1f) {
                        scale = 1f
                        offset = Offset.Zero
                    } else {
                        scale = 2.5f
                    }
                })
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val zoom = event.calculateZoom()
                        val pan = event.calculatePan()
                        if (event.changes.size > 1 || scale > 1f) {
                            val newScale = (scale * zoom).coerceIn(1f, 5f)
                            val maxX = size.width * (newScale - 1f) / 2f
                            val maxY = size.height * (newScale - 1f) / 2f
                            offset = if (newScale > 1f) {
                                Offset(
                                    (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    (offset.y + pan.y).coerceIn(-maxY, maxY)
                                )
                            } else {
                                Offset.Zero
                            }
                            scale = newScale
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context).data(item.uri).crossfade(true).build(),
            contentDescription = item.name,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y
                )
        )
    }
}
