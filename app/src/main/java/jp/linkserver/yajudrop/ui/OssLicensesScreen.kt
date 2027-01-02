package jp.linkserver.yajudrop.ui

import android.content.res.AssetManager
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import jp.linkserver.pyrite.screen.PyriteBackButton
import jp.linkserver.pyrite.screen.PyriteScreenScaffold
import jp.linkserver.yajudrop.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal data class OssEntry(
    val title: String,
    val coordinate: String,
    val license: String,
    val url: String,
    val body: String
) {
    val key get() = coordinate.ifBlank { title }
}

internal fun loadOssEntries(assets: AssetManager): List<OssEntry> {
    fun text(file: String) = assets.open("licenses/$file").bufferedReader().use { it.readText() }
    val index = JSONArray(text("index.json"))
    val bodies = mutableMapOf<String, String>()
    return List(index.length()) { i ->
        val item = index.getJSONObject(i)
        val license = item.getString("license")
        val body = bodies.getOrPut(license) {
            text(if (license == "BSD-3-Clause") "protobuf.txt" else "$license.txt")
        }
        OssEntry(item.getString("title"), item.getString("coordinate"), license, item.getString("url"), body)
    }
}

@Composable
internal fun OssLicensesScreen(back: () -> Unit) {
    val context = LocalContext.current
    val handler = LocalUriHandler.current
    val entries by produceState<List<OssEntry>?>(null, context) {
        value = withContext(Dispatchers.IO) {
            try {
                val credit = OssEntry(
                    title = "sm27392251",
                    coordinate = "",
                    license = "",
                    url = "https://commons.nicovideo.jp/works/sm27392251",
                    body = ""
                )
                listOf(credit) + loadOssEntries(context.assets)
            } catch (_: java.io.IOException) {
                emptyList()
            } catch (_: org.json.JSONException) {
                emptyList()
            }
        }
    }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    PyriteScreenScaffold(stringResource(R.string.about_oss_title),
        navigationIcon = { PyriteBackButton(back, stringResource(R.string.back)) }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            val list = entries
            when {
                list == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                list.isEmpty() -> Text(stringResource(R.string.oss_load_failed), Modifier.padding(16.dp))
                else -> LazyColumn(
                    modifier = Modifier.widthIn(max = 960.dp).fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(16.dp)
                ) {
                    items(list, key = { it.key }) { entry ->
                        OssEntryCard(entry, onShowText = { selected = entry.key }, onOpenUrl = {
                            try {
                                handler.openUri(entry.url)
                            } catch (_: IllegalArgumentException) {
                                Toast.makeText(context, R.string.oss_open_failed, Toast.LENGTH_SHORT).show()
                            }
                        })
                    }
                }
            }
        }
    }

    entries?.firstOrNull { it.key == selected }?.let { entry ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(entry.title) },
            text = {
                Text(entry.body, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall)
            },
            confirmButton = {
                TextButton(onClick = { selected = null }) { Text(stringResource(android.R.string.ok)) }
            }
        )
    }
}

@Composable
private fun OssEntryCard(entry: OssEntry, onShowText: () -> Unit, onOpenUrl: () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(entry.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            if (entry.license.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(entry.license, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (entry.coordinate.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(entry.coordinate, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenUrl, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.oss_button_open_url))
                }
                if (entry.body.isNotBlank()) {
                    OutlinedButton(onClick = onShowText, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.oss_button_show_text))
                    }
                }
            }
        }
    }
}
