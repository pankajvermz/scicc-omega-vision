package com.scicc.omega.vision.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.filled.CheckCircle

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import com.scicc.omega.vision.data.MediaItem
import com.scicc.omega.vision.data.MediaKind
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** One shared Coil loader that can also decode video frames for thumbnails. */
internal object MediaLoaders {
    @Volatile
    private var loader: ImageLoader? = null

    fun get(context: Context): ImageLoader =
        loader ?: synchronized(this) {
            loader ?: ImageLoader.Builder(context.applicationContext)
                .components { add(VideoFrameDecoder.Factory()) }
                .build()
                .also { loader = it }
        }
}

internal fun formatDuration(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%d:%02d", m, s)
}

// ------------------------------------------------------------------ date grouping

internal sealed class DateEntry(val key: String) {
    class Header(key: String, val title: String, val count: Int) : DateEntry(key)
    class Media(val item: MediaItem, val index: Int) : DateEntry(item.uri)
}

private fun dayStart(cal: Calendar, ms: Long): Long {
    cal.timeInMillis = ms
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    return cal.timeInMillis
}

internal fun buildDateEntries(items: List<MediaItem>): List<DateEntry> {
    val cal = Calendar.getInstance()
    val today = dayStart(cal, System.currentTimeMillis())
    val yesterday = today - 24L * 3600L * 1000L
    val format = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault())
    val result = ArrayList<DateEntry>(items.size + 64)
    var currentDay = Long.MIN_VALUE
    var headerPos = -1
    var count = 0
    items.forEachIndexed { index, item ->
        val day = dayStart(cal, item.dateSec * 1000L)
        if (day != currentDay) {
            if (headerPos >= 0) {
                val old = result[headerPos] as DateEntry.Header
                result[headerPos] = DateEntry.Header(old.key, old.title, count)
            }
            currentDay = day
            count = 0
            headerPos = result.size
            val title = when (day) {
                today -> "Today"
                yesterday -> "Yesterday"
                else -> format.format(Date(day))
            }
            result.add(DateEntry.Header("h$day", title, 0))
        }
        count++
        result.add(DateEntry.Media(item, index))
    }
    if (headerPos >= 0) {
        val old = result[headerPos] as DateEntry.Header
        result[headerPos] = DateEntry.Header(old.key, old.title, count)
    }
    return result
}

@Composable
private fun DateHeader(title: String, count: Int) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(width = 4.dp, height = 22.dp)
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp))
        )
        Spacer(Modifier.width(10.dp))
        Text(
            title,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
            modifier = Modifier.weight(1f)
        )
        Text(count.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    }
}

// ------------------------------------------------------------------ thumbnails

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun MediaThumb(
    item: MediaItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    caption: String? = null,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val loader = remember { MediaLoaders.get(context) }
    Box(
        modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context).data(item.uri).size(300).crossfade(true).build(),
            imageLoader = loader,
            contentDescription = item.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        if (selected) {
            Box(Modifier.fillMaxSize().background(Color(0x663B82F6)))
            Icon(
                Icons.Default.CheckCircle,
                contentDescription = "Selected",
                tint = Color.White,
                modifier = Modifier.align(Alignment.TopStart).padding(4.dp).size(22.dp)
            )
        }
        if (item.kind == MediaKind.VIDEO) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(22.dp)
                    .background(Color(0x99000000), RoundedCornerShape(11.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            }
            if (item.durationMs > 0) {
                Text(
                    formatDuration(item.durationMs),
                    color = Color.White,
                    fontSize = 10.sp,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .background(Color(0x99000000), RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                )
            }
        }
        if (caption != null) {
            Text(
                caption,
                color = MaterialTheme.colorScheme.primary,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp)
                    .background(Color(0xCC0B1120), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
internal fun AudioRow(item: MediaItem, onClick: () -> Unit) {
    val time = remember(item) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(item.dateSec * 1000L))
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(52.dp)
                .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.MusicNote, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(item.name, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val extra = if (item.durationMs > 0) "  \u2022  ${formatDuration(item.durationMs)}" else ""
            Text(time + extra, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        }
    }
}

// ------------------------------------------------------------------ collections

/** Items grouped by day. Images and videos as a grid, audio as a list. */
@Composable
internal fun MediaCollection(
    items: List<MediaItem>,
    kind: MediaKind,
    onOpen: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val entries = remember(items) { buildDateEntries(items) }
    if (kind == MediaKind.AUDIO) {
        LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
            items(entries.size, key = { entries[it].key }) { i ->
                when (val e = entries[i]) {
                    is DateEntry.Header -> DateHeader(e.title, e.count)
                    is DateEntry.Media -> AudioRow(e.item, onClick = { onOpen(e.index) })
                }
            }
        }
    } else {
        LazyVerticalGrid(
            columns = GridCells.Fixed(4),
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            items(
                count = entries.size,
                key = { entries[it].key },
                span = { i ->
                    if (entries[i] is DateEntry.Header) GridItemSpan(maxLineSpan) else GridItemSpan(1)
                }
            ) { i ->
                when (val e = entries[i]) {
                    is DateEntry.Header -> DateHeader(e.title, e.count)
                    is DateEntry.Media -> MediaThumb(e.item, onClick = { onOpen(e.index) })
                }
            }
        }
    }
}

/** Folder cards; tapping a folder shows its files grouped by day. */
@Composable
internal fun FolderSection(
    items: List<MediaItem>,
    kind: MediaKind,
    onOpen: (List<MediaItem>, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var open by rememberSaveable(kind.name) { mutableStateOf<String?>(null) }
    BackHandler(enabled = open != null) { open = null }
    val context = LocalContext.current
    val loader = remember { MediaLoaders.get(context) }
    val folders = remember(items) {
        items.groupBy { it.bucket.ifBlank { "Other" } }.entries.sortedByDescending { it.value.size }
    }
    val current = open
    if (current == null) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(count = folders.size, key = { folders[it].key }) { i ->
                val entry = folders[i]
                Box(
                    Modifier
                        .aspectRatio(1.1f)
                        .clip(RoundedCornerShape(22.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable { open = entry.key }
                ) {
                    if (kind == MediaKind.AUDIO) {
                        Icon(
                            Icons.Default.Folder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.align(Alignment.Center).size(48.dp)
                        )
                    } else {
                        AsyncImage(
                            model = ImageRequest.Builder(context).data(entry.value.first().uri).size(400).build(),
                            imageLoader = loader,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        Box(Modifier.fillMaxSize().background(Color(0x66000000)))
                    }
                    Text(
                        entry.key,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.BottomStart).padding(12.dp)
                    )
                    Text(
                        entry.value.size.toString(),
                        color = Color.White,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .background(Color(0x99000000), RoundedCornerShape(10.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }
    } else {
        val list = remember(items, current) { items.filter { it.bucket.ifBlank { "Other" } == current } }
        Column(modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { open = null }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                Text(current, fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${list.size}", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 12.dp))
            }
            MediaCollection(list, kind, onOpen = { onOpen(list, it) })
        }
    }
}

@Composable
internal fun SubTabs(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEachIndexed { index, label ->
            FilterChip(
                selected = selected == index,
                onClick = { onSelect(index) },
                label = { Text(label) }
            )
        }
    }
}

/** All / Folders for videos and audio. */
@Composable
internal fun MediaTab(
    kind: MediaKind,
    items: List<MediaItem>,
    emptyText: String,
    onOpen: (List<MediaItem>, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var sub by rememberSaveable(kind.name) { mutableStateOf(0) }
    Column(modifier) {
        SubTabs(listOf("All", "Folders"), sub, onSelect = { sub = it })
        if (items.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(emptyText, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else if (sub == 0) {
            MediaCollection(items, kind, onOpen = { onOpen(items, it) })
        } else {
            FolderSection(items, kind, onOpen)
        }
    }
}

internal fun uriOf(value: String): Uri = Uri.parse(value)
