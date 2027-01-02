package jp.linkserver.yajudrop.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.transfer.mta.requestMtaPermission
import kotlinx.coroutines.launch

@Composable
internal fun FirstRun(request: suspend () -> Boolean? = ::requestMtaPermission, finish: () -> Unit) {
    val scope = rememberCoroutineScope()
    var requesting by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(28.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
                    Glyph(Symbol.SHARE, Modifier.padding(20.dp).size(36.dp))
                }
                Text(stringResource(R.string.setup_title), style = MaterialTheme.typography.headlineMedium)
                Text(stringResource(R.string.setup_description), style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (unavailable) Text(stringResource(R.string.setup_unavailable),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(4.dp))
                Button(onClick = {
                    requesting = true
                    scope.launch {
                        val result = request()
                        requesting = false
                        if (result == null) unavailable = true else finish()
                    }
                }, enabled = !requesting, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(stringResource(R.string.setup_allow))
                }
                TextButton(onClick = finish, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.setup_later))
                }
            }
        }
    }
}
