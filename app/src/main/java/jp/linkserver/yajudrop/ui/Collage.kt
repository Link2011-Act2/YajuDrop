package jp.linkserver.yajudrop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun SelectionCollage(sources: List<Source>, first: FilePreview.Collage, large: Boolean) {
    val pages = collagePageCount(sources.size)
    val frame = Modifier.fillMaxWidth().height(if (large) 268.dp else if (sources.size <= 3) 154.dp else 188.dp)
        .clip(MaterialTheme.shapes.medium)
    if (pages == 1) {
        PreviewCollage(first, frame)
        return
    }
    key(sources) {
        val pager = rememberPagerState { pages }
        val context = LocalContext.current
        Box(frame) {
            HorizontalPager(pager, Modifier.fillMaxSize(), pageSpacing = 6.dp) { page ->
                if (page == 0) PreviewCollage(first, Modifier.fillMaxSize())
                else {
                    // Only the first page is kept by the session. Swiping away cancels provider work.
                    val loaded by produceState<FilePreview.Collage?>(null, sources, page) {
                        value = withContext(Dispatchers.IO) {
                            Previews(context) { ensureActive() }.sourcePage(sources, page)
                        }
                    }
                    val preview = loaded
                    if (preview != null) PreviewCollage(preview, Modifier.fillMaxSize())
                    else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp))
                    }
                }
            }
            BadgeText(stringResource(R.string.preview_page, pager.currentPage + 1, pages))
        }
    }
}

@Composable
private fun BoxScope.BadgeText(label: String) {
    Text(label, Modifier.align(Alignment.BottomEnd).padding(6.dp)
        .background(Color.Black.copy(alpha = .68f), CircleShape).padding(horizontal = 9.dp, vertical = 3.dp),
        color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1)
}

@Composable
internal fun PreviewCollage(collage: FilePreview.Collage, modifier: Modifier, total: Int = collage.tiles.size) {
    val tiles = collage.tiles
    val gap = Arrangement.spacedBy(3.dp)
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        when (tiles.size) {
            1, 2 -> Row(Modifier.fillMaxSize(), horizontalArrangement = gap) {
                tiles.forEach { Tile(it, Modifier.weight(1f).fillMaxHeight()) }
            }
            3 -> Row(Modifier.fillMaxSize(), horizontalArrangement = gap) {
                Tile(tiles[0], Modifier.weight(1.35f).fillMaxHeight())
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = gap) {
                    Tile(tiles[1], Modifier.weight(1f).fillMaxWidth())
                    Tile(tiles[2], Modifier.weight(1f).fillMaxWidth())
                }
            }
            else -> Column(Modifier.fillMaxSize(), verticalArrangement = gap) {
                val split = tiles.size / 2
                repeat(2) { row ->
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = gap) {
                        val indices = if (row == 0) 0 until split else split until tiles.size
                        for (i in indices) Tile(tiles[i], Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
        }
        if (total > tiles.size) BadgeText(stringResource(R.string.preview_more, total - tiles.size))
    }
}

@Composable
private fun Tile(tile: FilePreview.Collage.Tile, modifier: Modifier) {
    val frame = modifier.clip(RoundedCornerShape(5.dp))
    when (val preview = tile.preview) {
        is FilePreview.Image -> Photo(preview.bitmap, tile.name, frame)
        is FilePreview.Clipboard -> ClipboardPreview(preview.text,
            frame.background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(6.dp))
        else -> Column(frame.background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .semantics { contentDescription = tile.name }.padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
            Glyph(Symbol.FILE, Modifier.size(22.dp), MaterialTheme.colorScheme.onSurfaceVariant)
            val ext = fileExtension(tile.name)
            Text(if (ext == null) stringResource(R.string.file) else stringResource(R.string.file_type, ext),
                style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
