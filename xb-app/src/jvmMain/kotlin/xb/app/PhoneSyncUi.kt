package xb.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// 設定頁的「手機同步（ReX）」區塊：只有桌面版有（伺服器在 xb-sync，JVM）。

@Composable
internal actual fun PhoneSyncSettings(state: AppState, picker: Picker) {
    var pairing by remember { mutableStateOf(false) }
    PhoneSyncSection(state, picker) { pairing = true }
    if (pairing) PairDialog(state) { pairing = false }
}

/** 手機同步：開關伺服器、這台電腦的位址、配對、配過的手機、錄製放哪。 */
@Composable
private fun PhoneSyncSection(state: AppState, picker: Picker, onPair: () -> Unit) {
    val ps = state.phoneSync as PhoneSync
    Section(tr("sync.title"))
    Text(tr("sync.detail"), fontSize = 12.sp, color = Xb.dim, lineHeight = 18.sp)
    Spacer(Modifier.height(6.dp))
    Toggle(tr("sync.on"), tr("sync.on.detail", state.settings.syncPort), ps.running, "syncToggle") { ps.switch(it) }
    ps.error?.let { Text(it, fontSize = 12.sp, color = Xb.bad, lineHeight = 18.sp, modifier = Modifier.testTag("syncError")) }
    if (ps.running) {
        Label(tr("sync.addresses"))
        val addrs = remember { PhoneSync.localAddresses() }
        Value(if (addrs.isEmpty()) tr("sync.addresses.none") else addrs.joinToString("\n") { "$it  :${state.settings.syncPort}" })
        val feed by ps.sync.live.collectAsState()
        feed?.takeIf { it.online }?.let { f ->
            Text(tr("sync.live", f.phone, f.rounds), fontSize = 12.5.sp, color = Xb.accent, modifier = Modifier.testTag("syncLive"))
            Spacer(Modifier.height(6.dp))
        }
    }
    Spacer(Modifier.height(4.dp))
    Label(tr("sync.phones"))
    val changes by ps.sync.changes.collectAsState()
    LaunchedEffect(changes) { ps.refresh() }
    if (ps.phones.isEmpty()) Text(tr("sync.phones.none"), fontSize = 12.5.sp, color = Xb.dim)
    for (p in ps.phones) {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(p.name, fontSize = 13.sp, color = Xb.text, modifier = Modifier.weight(1f))
            Text(tr("sync.rides.count", ps.sync.rides(p).size), fontSize = 12.sp, color = Xb.dim)
            Spacer(Modifier.width(8.dp))
            ToolButton(tr("sync.forget"), tr("sync.forget.hint"), tag = "forget_${p.id}") { ps.forget(p) }
        }
    }
    Spacer(Modifier.height(4.dp))
    ToolButton(tr("sync.pair"), tr("sync.pair.hint"), enabled = ps.running, primary = true, tag = "syncPair") { onPair() }
    Spacer(Modifier.height(10.dp))
    Label(tr("sync.ridesDir"))
    Value(ps.ridesDir.path)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ToolButton(tr("settings.backupDir.choose"), tr("sync.ridesDir.choose.hint"), tag = "ridesDir") {
            picker.chooseFolder(ps.ridesDir.path) { state.settings.ridesDir = it.toString() }
        }
        if (state.settings.ridesDir != null) ToolButton(tr("settings.backupDir.default"), tr("sync.ridesDir.default.hint"), tag = "ridesDirDefault") { state.settings.ridesDir = null }
    }
}

/** 配對碼：手機在 ReX 的「同步到電腦」輸入。配好了就關掉。 */
@Composable
private fun PairDialog(state: AppState, onClose: () -> Unit) {
    val ps = state.phoneSync as PhoneSync
    val window = remember { ps.pair() }
    val open by ps.sync.pairing.collectAsState()
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(1000); now = System.currentTimeMillis() } }
    val paired = open == null && window.done
    val left = ((window.expiresAt - now) / 1000).coerceAtLeast(0)
    AlertDialog(
        onDismissRequest = { ps.sync.cancelPairing(); onClose() },
        confirmButton = { TextButton(onClick = { ps.sync.cancelPairing(); onClose() }, modifier = Modifier.testTag("pairClose")) { Text(tr(if (paired) "common.close" else "common.cancel")) } },
        title = { Text(tr("sync.pair")) },
        text = {
            Column(Modifier.width(440.dp)) {
                if (paired) {
                    Text(tr("sync.pair.done", ps.phones.lastOrNull()?.name ?: ""), fontSize = 14.sp, color = Xb.accent, modifier = Modifier.testTag("pairDone"))
                } else if (!window.open) {
                    Text(tr("sync.pair.expired"), fontSize = 13.sp, color = Xb.warn, modifier = Modifier.testTag("pairExpired"))
                } else {
                    Text(tr("sync.pair.how"), fontSize = 12.5.sp, color = Xb.dim, lineHeight = 18.sp)
                    Spacer(Modifier.height(12.dp))
                    Text(rx.session.sync.SyncCrypto.showCode(window.code), style = Xb.digits(26.sp, FontWeight.SemiBold), color = Xb.text, modifier = Modifier.testTag("pairCode"))
                    Spacer(Modifier.height(6.dp))
                    Text(tr("sync.pair.left", left / 60, (left % 60).toString().padStart(2, '0')), fontSize = 12.sp, color = Xb.dim)
                    Spacer(Modifier.height(10.dp))
                    Text(PhoneSync.localAddresses().joinToString("\n") { "$it  :${state.settings.syncPort}" }, fontSize = 12.5.sp, color = Xb.text)
                }
            }
        },
    )
}
