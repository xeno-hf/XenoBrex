package xb.app

import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okio.Path
import rx.defs.AfrLimits
import xb.calui.AfrCellsPage
import xb.calui.AfrLoad
import xb.calui.AfrRide
import xb.container.RideFile
import xb.link.AfrTables

/** 讀一份騎乘紀錄（.loga、.xbl、XTune 分享的 ZIP）。在背景做；[check] 在取消時丟例外。 */
internal fun readAfrRide(file: Path, check: () -> Unit = {}): AfrLoad =
    AfrRide.load(file.name) { feed -> RideFile.readLoga(file, check, feed) }

/**
 * 每格空燃比（[AfrCellsPage]）：蓋滿整個視窗的對話框，開著的時候鍵盤與滑鼠不會動到後面的表格。
 * 只看紀錄，不改調校檔、不送任何東西到 ECU。[onRead]＝檔案讀完了，之後不再用到。軸用現在開著的調校檔的油圖；沒開檔用內建預設軸。
 */
@Composable
fun RideAfrDialog(state: AppState, file: Path, onOpen: () -> Unit, onRead: () -> Unit, onClose: () -> Unit) {
    var load by remember(file) { mutableStateOf<AfrLoad>(AfrLoad.Loading(file.name)) }
    LaunchedEffect(file) { try { load = withContext(ioDispatcher) { readAfrRide(file) { ensureActive() } } } finally { onRead() } }
    var limits by remember { mutableStateOf(AfrLimits(state.settings.afrLow, state.settings.afrHigh, state.settings.afrMinSeconds)) }
    val tables = remember(state.tune, state.revision) { state.tune?.let(AfrTables::of).orEmpty() }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().xbBackground().padding(8.dp).testTag("rideAfr")) {
            AfrCellsPage(
                load, tables, state.session?.path?.name ?: "", calLang(), xbCalColors(), limits,
                onLimits = { l -> limits = l; state.settings.afrLow = l.low; state.settings.afrHigh = l.high; state.settings.afrMinSeconds = l.minSeconds },
                onBack = onClose,
                scrollbars = { h, v ->
                    VerticalScrollbar(rememberScrollbarAdapter(v), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    HorizontalScrollbar(rememberScrollbarAdapter(h), Modifier.align(Alignment.BottomCenter).fillMaxWidth())
                },
            ) { ToolButton(tr("ride.openOther"), tr("bar.ride.hint"), tag = "rideOpen") { onOpen() } }
        }
    }
}
