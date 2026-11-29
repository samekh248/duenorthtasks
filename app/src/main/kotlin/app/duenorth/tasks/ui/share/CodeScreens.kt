package app.duenorth.tasks.ui.share

import android.text.format.DateUtils
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.duenorth.tasks.design.components.MetroButton
import app.duenorth.tasks.design.components.MetroDialog
import app.duenorth.tasks.design.components.MetroIcon
import app.duenorth.tasks.design.components.MetroIconGlyph
import app.duenorth.tasks.design.components.MetroLink
import app.duenorth.tasks.design.components.MetroProgressDots
import app.duenorth.tasks.design.components.MetroText
import app.duenorth.tasks.design.theme.MetroDimens
import app.duenorth.tasks.design.theme.MetroTheme
import app.duenorth.tasks.share.CodeState
import app.duenorth.tasks.share.ScanState
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** "share by code" for a list (spec 013 US1): the sharer's phone shows a QR code and waits. */
@Composable
fun CodeShareScreen(onDone: () -> Unit, viewModel: CodeShareViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val title by viewModel.listTitle.collectAsStateWithLifecycle()
    var name by rememberSaveable { mutableStateOf(viewModel.savedName.orEmpty()) }
    var named by rememberSaveable { mutableStateOf(viewModel.savedName != null) }
    if (named) {
        DisposableEffect(Unit) {
            viewModel.start()
            onDispose { viewModel.stop() }
        }
    }
    CodeSharePage(
        state = state,
        listTitle = title,
        nameStep = if (named) {
            null
        } else {
            {
                NameStep(name, { name = it }) {
                    viewModel.saveName(name)
                    named = true
                }
            }
        },
        onAnswer = viewModel::answer,
        onRetry = viewModel::start,
        onDone = onDone
    )
}

/** The page itself, without its view model (for screenshots). */
@Composable
fun CodeSharePage(
    state: CodeState,
    listTitle: String,
    nameStep: (@Composable () -> Unit)? = null,
    onAnswer: (Boolean) -> Unit = {},
    onRetry: () -> Unit = {},
    onDone: () -> Unit = {}
) {
    TapPage("share by code", "DUE NORTH · ${listTitle.uppercase()}") {
        if (nameStep != null) {
            nameStep()
            return@TapPage
        }
        when (state) {
            CodeState.Idle -> MetroProgressDots(Modifier.padding(vertical = 8.dp))
            CodeState.NoWifi -> {
                Big("Connect to Wi-Fi first.")
                Note("The other phone reaches yours over the Wi-Fi you’re both on. Nothing goes to the internet.")
                Spacer(Modifier.height(MetroDimens.Grid))
                MetroButton("try again", onRetry)
            }
            is CodeState.Showing -> {
                Big(
                    if (state.retry) {
                        "That scan broke off. Ask them to scan this new code."
                    } else {
                        "Ask them to scan this with Due North."
                    }
                )
                QrCode(state.code, Modifier.padding(vertical = 12.dp))
                Note(
                    "On their phone: menu › scan code. You both need to be on the same Wi-Fi. " +
                        "The code works once, for the next 5 minutes."
                )
                Lock(
                    "It holds your phone’s public key and a one-time secret. Only the phone that scans it can connect."
                )
            }
            is CodeState.Meeting -> when {
                !state.answered -> {
                    Big("${state.name} scanned your code. Add them to “$listTitle”?")
                    state.tiles?.let {
                        Label("optional check: do ${state.name}’s tiles look like these?")
                        SafetyTiles(it)
                    }
                    Spacer(Modifier.height(MetroDimens.Grid))
                    Row(horizontalArrangement = Arrangement.spacedBy(MetroDimens.Gutter)) {
                        MetroButton("add ${state.name}", { onAnswer(true) }, Modifier.weight(1f), primary = true)
                        MetroButton("cancel", { onAnswer(false) }, Modifier.weight(1f))
                    }
                }
                else -> {
                    Big("Waiting for ${state.name} to say yes.")
                    state.tiles?.let { SafetyTiles(it) }
                    MetroProgressDots(Modifier.padding(vertical = 8.dp))
                }
            }
            is CodeState.Done -> {
                ResultContent(state.result)
                Spacer(Modifier.height(MetroDimens.Grid))
                MetroButton("done", onDone)
            }
        }
    }
}

/** "scan code" (spec 013 US1): opens the scanner, connects, and the invite page takes over. */
@Composable
fun ScanScreen(onDone: () -> Unit, viewModel: ScanViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var name by rememberSaveable { mutableStateOf(viewModel.savedName.orEmpty()) }
    var named by rememberSaveable { mutableStateOf(viewModel.savedName != null) }
    var scannerMissing by rememberSaveable { mutableStateOf(false) }
    val scanner = remember {
        GmsBarcodeScanning.getClient(
            context,
            GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        )
    }
    val scan = {
        viewModel.reset()
        scanner.startScan()
            .addOnSuccessListener { code -> code.rawValue?.let(viewModel::scanned) }
            .addOnFailureListener { scannerMissing = true }
        Unit
    }
    var started by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(named) {
        if (named && !started) {
            started = true
            scan()
        }
    }
    ScanPage(
        state,
        scannerMissing = scannerMissing,
        nameStep = if (named) {
            null
        } else {
            {
                NameStep(name, { name = it }) {
                    viewModel.saveName(name)
                    named = true
                }
            }
        },
        onScan = scan,
        onDone = onDone
    )
}

@Composable
fun ScanPage(
    state: ScanState,
    scannerMissing: Boolean = false,
    nameStep: (@Composable () -> Unit)? = null,
    onScan: () -> Unit = {},
    onDone: () -> Unit = {}
) {
    TapPage("scan code", "DUE NORTH") {
        if (nameStep != null) {
            nameStep()
            return@TapPage
        }
        when (state) {
            ScanState.Connecting -> {
                Big("Connecting over Wi-Fi…")
                MetroProgressDots(Modifier.padding(vertical = 8.dp))
                Lock("Checking that it’s the phone in the code before anything is sent.")
                return@TapPage
            }
            ScanState.NotACode -> {
                Big("That isn’t a Due North code.")
                Note("Ask them to open a list and pick “share by code”.")
            }
            ScanState.Unreachable -> {
                Big("Their phone didn’t answer.")
                Note("You both need to be on the same Wi-Fi, with their code still on screen. Codes last 5 minutes.")
            }
            ScanState.WrongPhone -> {
                Big("Something else answered, so nothing was sent.")
                Note("The phone that replied didn’t hold the keys in the code. Ask for a new code and try again.")
            }
            ScanState.Idle -> {
                Big(if (scannerMissing) "The scanner couldn’t open." else "Point your camera at their code.")
                Note(
                    if (scannerMissing) {
                        "Scanning uses Google Play services. Check it’s up to date, then try again."
                    } else {
                        "On their phone: open the list, then menu › share by code."
                    }
                )
            }
        }
        Spacer(Modifier.height(MetroDimens.Grid))
        Row(horizontalArrangement = Arrangement.spacedBy(MetroDimens.Gutter)) {
            MetroButton("scan", onScan, Modifier.weight(1f), primary = true)
            MetroButton("done", onDone, Modifier.weight(1f))
        }
    }
}

/** A QR code on a flat white square (scanners need dark modules on light), in both themes. */
@Composable
fun QrCode(text: String, modifier: Modifier = Modifier) {
    val matrix = remember(text) { qrMatrix(text) }
    Box(
        modifier
            .background(Color.White)
            .padding(14.dp)
            .semantics { contentDescription = "pairing code" }
            .testTag("qr")
    ) {
        Canvas(Modifier.size(232.dp)) {
            val cell = size.width / matrix.width
            for (y in 0 until matrix.height) {
                for (x in 0 until matrix.width) {
                    if (matrix[x, y]) {
                        drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.6f, cell + 0.6f))
                    }
                }
            }
        }
    }
}

internal fun qrMatrix(text: String): BitMatrix = QRCodeWriter().encode(
    text,
    BarcodeFormat.QR_CODE,
    0,
    0,
    mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
)

@Composable
private fun Lock(text: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top
    ) {
        MetroIconGlyph(MetroIcon.Lock, size = 18.dp, color = MetroTheme.colors.secondary)
        MetroText(text, MetroTheme.typography.caption, color = MetroTheme.colors.secondary)
    }
}

/** "paired phones" (spec 013 US3): who this phone trusts, the groups it's in, and unpair. */
@Composable
fun PairedPhonesScreen(viewModel: PairedPhonesViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    PairedPhonesPage(state, onUnpair = viewModel::unpair)
}

@Composable
fun PairedPhonesPage(
    state: PairedPhonesState,
    onUnpair: (String) -> Unit = {},
    now: Long = System.currentTimeMillis()
) {
    var unpairing by remember { mutableStateOf<PairedPhone?>(null) }
    TapPage("paired phones", "DUE NORTH") {
        Label("phones")
        if (state.phones.isEmpty()) {
            Note("None yet. Share a list by tap or by code to pair a phone.")
        }
        state.phones.forEach { phone ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("phone-${phone.name}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MetroDimens.Gutter)
            ) {
                MetroIconGlyph(MetroIcon.Lock, size = 20.dp)
                Column(Modifier.weight(1f)) {
                    MetroText(phone.name, MetroTheme.typography.body)
                    MetroText(
                        phoneDetail(phone, now),
                        MetroTheme.typography.caption,
                        color = MetroTheme.colors.secondary
                    )
                }
                MetroLink("unpair", { unpairing = phone })
            }
        }
        if (state.groups.isNotEmpty()) {
            Label("groups")
            Note("Everyone in a group gets every list in it, and nobody else does.")
            state.groups.forEach { group ->
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    MetroText(group.title, MetroTheme.typography.body, color = MetroTheme.accent.text)
                    MetroText(
                        group.lists.joinToString(", "),
                        MetroTheme.typography.caption,
                        color = MetroTheme.colors.foreground
                    )
                    MetroText(
                        group.members.joinToString(" · "),
                        MetroTheme.typography.caption,
                        color = MetroTheme.colors.secondary
                    )
                }
            }
        }
        Label("wi-fi sync")
        Note(
            "Paired phones on the same Wi-Fi catch up by themselves: at once while Due North is open, " +
                "and every 15 minutes in the background on unmetered Wi-Fi. Each sync is end-to-end encrypted, " +
                "and a phone talks only to the phones listed here."
        )
    }
    unpairing?.let { phone ->
        MetroDialog(
            title = "unpair ${phone.name}?",
            message = buildString {
                append("Your phone forgets ${phone.name}’s key and won’t sync with it again. ")
                if (phone.startedByMe.isNotEmpty()) {
                    append("They’re taken out of ${phone.startedByMe.joinToString(" and ")}. ")
                }
                append("What’s already on their phone stays there. To share again, pair afresh.")
            },
            confirmLabel = "unpair",
            onConfirm = {
                onUnpair(phone.id)
                unpairing = null
            },
            onDismiss = { unpairing = null }
        )
    }
}

internal fun phoneDetail(phone: PairedPhone, now: Long): String {
    val groups = if (phone.groups.isEmpty()) "no shared lists" else "in " + phone.groups.joinToString(", ")
    val last = phone.lastSync?.let {
        "synced " + DateUtils.getRelativeTimeSpanString(it, now, DateUtils.MINUTE_IN_MILLIS).toString().lowercase()
    }
    return listOfNotNull(groups, last).joinToString(" · ")
}
