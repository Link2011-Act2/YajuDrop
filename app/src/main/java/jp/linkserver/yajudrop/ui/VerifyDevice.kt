package jp.linkserver.yajudrop.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.transfer.lan.verificationIcons

@Composable
internal fun VerifyDevice(code: String) {
    var open by remember(code) { mutableStateOf(false) }
    TextButton({ open = true }) { Text(stringResource(R.string.verify_device)) }
    if (!open) return
    var mode by remember(code) { mutableIntStateOf(0) }
    AlertDialog(onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.verify_device)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                PairButtons(listOf(stringResource(R.string.verify_icons), stringResource(R.string.verify_text)),
                    mode, reduced = true) { mode = it }
                if (mode == 0) IconGrid(code)
                else SelectionContainer { Text(code, fontFamily = FontFamily.Monospace) }
                Text(stringResource(R.string.verify_device_hint))
            }
        }, confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.close)) } })
}

@Composable
private fun IconGrid(code: String) {
    val rows = remember(code) { verificationIcons(code).chunked(4) }
    val font = remember { FontFamily(Font(R.font.verification_icons)) }
    // These are pictograms, independent of the system text scale.
    val size = with(LocalDensity.current) { 32.dp.toSp() }
    Column(Modifier.fillMaxWidth().clearAndSetSemantics {}, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        rows.forEach { row ->
            Row(Modifier.widthIn(max = 240.dp).fillMaxWidth()) {
                row.forEach { icon ->
                    Text(icon, Modifier.weight(1f), fontFamily = font, fontSize = size, lineHeight = size,
                        textAlign = TextAlign.Center, maxLines = 1)
                }
            }
        }
    }
}
