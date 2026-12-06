package com.agenticdroid

import com.agenticdroid.ui.YarenAvatar
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.agenticdroid.ui.theme.LocalReducedMotion
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.MetadataChanges
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun FamilyOpenApp(open: () -> Unit) = CepFamilyTheme {
    CepFamilyPage("Yaren", footer = { CepAction("Yaren’i aç", open) }) {
        CepHeading("Cihaz kurulumu ve aile paneli")
    }
}

@Composable
internal fun FamilyEntry(device: FamilyDevice, activity: Activity, signOut: () -> Unit,
    speakAbout: (FamilyLink) -> Unit) = CepFamilyTheme {
    var managing by rememberSaveable(device.uid) { mutableStateOf(false) }
    var pairing by rememberSaveable(device.uid) { mutableStateOf(false) }
    when {
        device.mode == FamilyMode.FAMILY -> FamilyDashboard(device, activity, pairing, { pairing = it }, signOut, speakAbout)
        managing -> {
            BackHandler { managing = false }
            FamilyManagement(device, device.paired, { managing = false }, signOut)
        }
        device.mode == null -> FamilySetup(
            initialFace = device.face,
            onAccount = { managing = true },
            onModeSelected = { mode, face ->
                pairing = mode == FamilyMode.FAMILY
                device.choose(mode, face)
            },
        )
        device.mode?.needsPair == true && device.checked -> InviteCard(device) { managing = true }
        else -> CepFamilyPage("Hesap", onManage = { managing = true }) {
            CepHeading("Aile bağlantısı")
            Text(
                if (device.linkError) "Aile bağlantısı doğrulanamadı. İnternet bağlantınızı kontrol edin."
                else "Aile bağlantısı kontrol ediliyor…",
                color = CepMuted,
            )
        }
    }
}

@Composable
private fun FamilySetup(
    initialFace: CompanionFace,
    onAccount: () -> Unit,
    onModeSelected: (FamilyMode, CompanionFace) -> Unit,
) {
    var personal by rememberSaveable { mutableStateOf(true) }
    var roleStep by rememberSaveable { mutableStateOf(false) }
    var selectedRole by rememberSaveable { mutableStateOf<FamilyMode?>(null) }
    var selectedFace by rememberSaveable(initialFace) { mutableStateOf(initialFace) }
    BackHandler(roleStep) { roleStep = false }
    CepFamilyPage(
        section = "İlk kurulum",
        onBack = if (roleStep) ({ roleStep = false }) else null,
        footer = {
            CepAction("Devam et", enabled = !roleStep || selectedRole != null, onClick = {
                if (roleStep) selectedRole?.let { onModeSelected(it, selectedFace) }
                else if (personal) roleStep = true
                else onModeSelected(FamilyMode.FAMILY, selectedFace)
            })
        },
    ) {
        if (!roleStep) {
            Spacer(Modifier.height(12.dp))
            CompanionPortrait(selectedFace, Modifier.size(146.dp).align(Alignment.CenterHorizontally))
            Spacer(Modifier.height(6.dp))
            CepHeading("Bu cihazı nasıl kullanacaksın?", Modifier.align(Alignment.CenterHorizontally), textAlign = TextAlign.Center)
            Spacer(Modifier.height(5.dp))
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                SetupChoice("Yaren’i ben kullanacağım", personal, { personal = true }, CepMarkType.Person)
                SetupChoice("Bir yakına destek olacağım", !personal, { personal = false }, CepMarkType.Family)
                CepRule()
            }
            CompanionChoice(selectedFace) { selectedFace = it }
            TextButton(onClick = onAccount) { Text("Hesap") }
        } else {
            CepHeading("Yaren’i nasıl kullanacaksın?")
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                SetupChoice(FamilyMode.GENERAL.title, selectedRole == FamilyMode.GENERAL, { selectedRole = FamilyMode.GENERAL },
                    subtitle = "Yaren’i kendi başına kullan.")
                SetupChoice(FamilyMode.CHILD.title, selectedRole == FamilyMode.CHILD, { selectedRole = FamilyMode.CHILD },
                    subtitle = "Bir aile üyesiyle QR kod üzerinden eşleş.")
                SetupChoice(FamilyMode.SENIOR.title, selectedRole == FamilyMode.SENIOR, { selectedRole = FamilyMode.SENIOR },
                    subtitle = "Rutinlerini güvendiğin bir yakınınla paylaş.")
                CepRule()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompanionChoice(selected: CompanionFace, onSelect: (CompanionFace) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(
        onClick = { open = !open },
        modifier = Modifier.semantics { stateDescription = if (open) "Açık" else "Kapalı" },
    ) {
        Text("Yol arkadaşını seç")
        Spacer(Modifier.width(8.dp))
        CepMark(if (open) CepMarkType.Up else CepMarkType.Down, Modifier.size(16.dp))
    }
    if (open) FlowRow(
        Modifier.fillMaxWidth().selectableGroup(), maxItemsInEachRow = 3,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CompanionFace.entries.forEach { face ->
            FilterChip(
                selected = face == selected,
                onClick = { onSelect(face) },
                label = { Text(face.title) },
                leadingIcon = { CompanionPortrait(face, Modifier.size(28.dp)) },
            )
        }
    }
}

@Composable
private fun CompanionPortrait(face: CompanionFace, modifier: Modifier) {
    if (face == CompanionFace.YAREN) YarenAvatar(modifier = modifier, decorative = true)
    else Image(painterResource(face.art), contentDescription = null, modifier = modifier)
}

@Composable
private fun SetupChoice(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    mark: CepMarkType? = null,
    subtitle: String? = null,
) {
    CepRule()
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 56.dp).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        mark?.let { CepMark(it, Modifier.size(24.dp)) }
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = CepMuted)
        }
        RadioButton(selected, onClick = null)
    }
}

@Composable
internal fun ReplayWelcome() {
    val context = LocalContext.current
    TextButton(onClick = { context.startActivity(Intent(context, WelcomeActivity::class.java)) }) {
        Text("Yaren’i tanı")
    }
}

@Composable
private fun InviteCard(device: FamilyDevice, onAccount: () -> Unit) {
    var generation by remember(device) { mutableIntStateOf(0) }
    var payload by remember(device) { mutableStateOf<String?>(null) }
    var message by remember(device) { mutableStateOf("Kod hazırlanıyor…") }
    var busy by remember(device) { mutableStateOf(true) }
    LaunchedEffect(device, generation) {
        payload = null
        busy = true
        message = "Kod hazırlanıyor…"
        try {
            val label = FirebaseAuth.getInstance().currentUser?.takeIf { it.uid == device.uid }?.displayName
            payload = device.invite(label.orEmpty())
            busy = false
            message = "Kod 10 dakika geçerli."
            delay(600_000)
            payload = null
            message = "Kodun süresi doldu."
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            busy = false
            message = "Kod alınamadı. Bağlantınızı kontrol edin."
        }
    }
    CepFamilyPage(
        "Hesap",
        onManage = onAccount,
        footer = { CepAction("Yeni kod al", { generation++ }, enabled = !busy) },
    ) {
        CepHeading("Aile cihazını eşleştir")
        Text(
            "Yakının kodu kendi hesabındaki Aile panelinden okutsun. Eşleşince rutinlerini ve yanıtlarını görebilir.",
            color = CepMuted,
        )
        val reducedMotion = LocalReducedMotion.current
        val progress by animateFloatAsState(
            if (payload == null && !reducedMotion) 0.94f else 1f,
            animationSpec = tween(if (reducedMotion) 0 else 190), label = "QR",
        )
        Box(Modifier.fillMaxWidth().height(224.dp), contentAlignment = Alignment.Center) {
            val current = payload
            if (current == null) {
                CepRoundFrame()
            } else {
                val image = remember(current) {
                    val matrix = QRCodeWriter().encode(current, BarcodeFormat.QR_CODE, 384, 384)
                    val pixels = IntArray(matrix.width * matrix.height) { index ->
                        if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK
                        else android.graphics.Color.WHITE
                    }
                    Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888).asImageBitmap()
                }
                Image(
                    image, "Aile eşleştirme QR kodu", Modifier.size(212.dp).background(Color.White)
                        .graphicsLayer { scaleX = progress; scaleY = progress },
                    filterQuality = FilterQuality.None,
                )
            }
        }
        Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = CepMuted)
    }
}

private data class ObservedFamily(val owner: String, val room: String)
private fun FamilyLink.identity() = ObservedFamily(owner, room)

@Composable
private fun FamilyDashboard(
    device: FamilyDevice,
    activity: Activity,
    pairing: Boolean,
    showPairing: (Boolean) -> Unit,
    signOut: () -> Unit,
    speakAbout: (FamilyLink) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val today = rememberRoutineDay()
    var links by remember(device) { mutableStateOf<List<FamilyLink>?>(null) }
    var selected by remember(device) { mutableStateOf<ObservedFamily?>(null) }
    var history by remember(device) { mutableStateOf<ObservedFamily?>(null) }
    var alerts by remember(device) { mutableStateOf<ObservedFamily?>(null) }
    var awaiting by remember(device) { mutableStateOf<ObservedFamily?>(null) }
    var receiptDelayed by remember(device) { mutableStateOf(false) }
    var busy by remember(device) { mutableStateOf(false) }
    var scanError by remember(device) { mutableStateOf(false) }
    var loadError by remember(device) { mutableStateOf(false) }
    var managing by rememberSaveable(device.uid) { mutableStateOf(false) }
    val reducedMotion = LocalReducedMotion.current
    DisposableEffect(device) {
        val sub = FirebaseFirestore.getInstance().collection("familyLinks").whereEqualTo("guardian", device.uid)
            .addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                loadError = error != null
                links = snapshot?.takeIf { error == null && !it.metadata.isFromCache && !it.metadata.hasPendingWrites() }
                    ?.documents?.mapNotNull { it.familyLink() }
                    ?.sortedWith(compareBy<FamilyLink> { it.label }.thenBy { it.owner })
            }
        onDispose { sub.remove() }
    }
    val observedRooms = links?.map { it.identity() }?.toSet()
    LaunchedEffect(observedRooms) {
        if (observedRooms != null) RoutinePushRegistration.request(activity.applicationContext)
    }
    LaunchedEffect(awaiting, links, reducedMotion) {
        val receipt = awaiting ?: return@LaunchedEffect
        if (links?.any { it.identity() == receipt } == true) {
            selected = receipt
            awaiting = null
            showPairing(false)
            if (!reducedMotion) activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        }
    }
    LaunchedEffect(awaiting) {
        receiptDelayed = false
        if (awaiting != null) {
            delay(12_000)
            receiptDelayed = true
        }
    }

    val verified = links
    val link = if (selected == null) verified?.singleOrNull() else verified?.firstOrNull { it.identity() == selected }
    BackHandler(history != null || alerts != null || managing || (pairing && !busy)) {
        if (alerts != null) alerts = null else if (history != null) history = null else if (managing) managing = false else {
            awaiting = null
            showPairing(false)
        }
    }
    val alertTarget = alerts
    if (alertTarget != null) {
        val signedIn = FirebaseAuth.getInstance().currentUser?.uid == device.uid
        val active = if (signedIn && !loadError) verified?.singleOrNull {
            it.guardian == device.uid && it.identity() == alertTarget
        } else null
        val message = when {
            !signedIn || verified != null && active == null -> "Bu aile bağlantısı artık etkin değil."
            loadError -> "Aile bağlantısı doğrulanamadı. İnternet bağlantısını kontrol et."
            else -> null
        }
        FamilyAlertsPage(active, message, onBack = { alerts = null })
        return
    }
    val historyTarget = history
    if (historyTarget != null) {
        val signedIn = FirebaseAuth.getInstance().currentUser?.uid == device.uid
        val activeHistory = if (signedIn && !loadError) verified?.singleOrNull {
            it.guardian == device.uid && it.identity() == historyTarget
        } else null
        val message = when {
            !signedIn -> "Bu aile bağlantısı artık etkin değil."
            loadError -> "Aile bağlantısı doğrulanamadı. İnternet bağlantısını kontrol et."
            verified != null && activeHistory == null -> "Bu aile bağlantısı artık etkin değil."
            else -> null
        }
        FamilyHistoryPage(activeHistory, today, message, onBack = { history = null })
        return
    }
    if (pairing) {
        val canScan = !busy && awaiting == null
        CepFamilyPage(
            "İlk kurulum",
            onBack = if (busy) null else ({ awaiting = null; showPairing(false) }),
            footer = {
                CepAction("Aile QR kodunu okut", mark = CepMarkType.Scan, enabled = canScan, onClick = {
                    if (busy || awaiting != null) return@CepAction
                    busy = true
                    scanError = false
                    scope.launch {
                        try {
                            val options = GmsBarcodeScannerOptions.Builder()
                                .setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
                            val raw = GmsBarcodeScanning.getClient(activity, options).startScan().await()
                                .rawValue.orEmpty()
                            device.scan(raw)
                            // scan validates the URI and atomically claims its existing invitation.
                            val (owner, room) = Uri.parse(raw).pathSegments
                            awaiting = ObservedFamily(owner, room)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { scanError = true }
                        finally { busy = false }
                    }
                })
            },
        ) {
            Spacer(Modifier.height(14.dp))
            CepHeading("Yakınının kodunu okut.", Modifier.align(Alignment.CenterHorizontally), size = 32,
                textAlign = TextAlign.Center)
            Text(
                "Çocuk veya yaşlı modundaki cihazın ekranını kameraya göster.",
                Modifier.align(Alignment.CenterHorizontally),
                textAlign = TextAlign.Center, color = CepMuted,
            )
            CepRoundFrame(Modifier.padding(vertical = 14.dp).align(Alignment.CenterHorizontally))
            if (awaiting != null) Text(
                if (loadError || receiptDelayed) "Henüz doğrulanmadı. Bağlantıyı aile panelinden kontrol edebilirsin."
                else "Aile bağlantısı doğrulanıyor…",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = CepMuted,
            )
            if (scanError) Text(
                "Eşleşme kurulamadı. Diğer cihazda yeni bir Yaren kodu açıp tekrar deneyin.",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
            )
        }
        return
    }
    if (managing) {
        FamilyManagement(device, link, { managing = false }, signOut) {
            managing = false
            scanError = false
            showPairing(true)
        }
        return
    }
    var editing by remember(link?.identity()) { mutableStateOf<FamilyRoutine?>(null) }
    val addRoutine: (() -> Unit)? = if (link == null) null else ({
        editing = FamilyRoutine("", "", "", 9 * 60, 127)
    })
    CepFamilyPage(
        "Aile ayarları",
        onManage = { managing = true },
        footer = {
            if (addRoutine != null) CepAction("Rutin ekle", addRoutine, CepMarkType.Add)
            else if (verified?.isEmpty() == true) CepAction("Aile QR kodunu okut", { showPairing(true) }, CepMarkType.Scan)
        },
    ) {
        Text(today.format(DateTimeFormatter.ofPattern("d MMMM EEEE", Locale.forLanguageTag("tr-TR"))), color = CepMuted)
        val title = link?.label?.ifBlank { "Aile günü" } ?: "Aile günü"
        val enlargedType = LocalDensity.current.fontScale >= 1.4f
        BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 3.dp, bottom = 13.dp)) {
            if (enlargedType && maxWidth < 420.dp) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CepHeading(title, size = 36)
                    CepPhoto(R.drawable.cep_vapur, Modifier.size(86.dp).align(Alignment.End), tilt = 6f)
                }
            } else Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CepHeading(title, Modifier.weight(1f), size = 39)
                CepPhoto(R.drawable.cep_vapur, Modifier.size(108.dp), tilt = 6f)
            }
        }
        if (verified != null && verified.isNotEmpty() && (verified.size > 1 || link == null)) {
            FamilyPersonChoice(verified, link, onSelect = { selected = it.identity() })
        }
        CepRule()
        when {
            loadError -> Text("Aile bağlantıları alınamadı. İnternet bağlantınızı kontrol edin.", color = CepMuted)
            verified == null -> Text("Aile bağlantıları kontrol ediliyor…", color = CepMuted)
            verified.isEmpty() -> Text(
                "Bir yakınının rutinlerini görmek için cihazında gösterilen Yaren kodunu okut.",
                color = CepMuted,
            )
            link != null -> key(link.identity()) {
                CepAction("Rutinleri sesle yönet", { speakAbout(link) })
                TextButton(onClick = { alerts = link.identity() }) { Text("Aile uyarıları") }
                GuardianRoutinePanel(link, today, onHistory = { history = link.identity() }, onEdit = { editing = it })
            }
        }
    }
    editing?.let { item -> if (link != null) key(item.id) { RoutineEditor(link, item) { editing = null } } }
}

@Composable
private fun FamilyPersonChoice(links: List<FamilyLink>, current: FamilyLink?, onSelect: (FamilyLink) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val labels = links.map { it.label.ifBlank { "Eşleşmiş kullanıcı" } }
    Box {
        TextButton(onClick = { open = true }) {
            Text("Yakın seç")
            Spacer(Modifier.width(8.dp))
            CepMark(CepMarkType.Family, Modifier.size(18.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            links.forEachIndexed { index, link ->
                val label = labels[index]
                val duplicated = labels.count { it == label } > 1
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(label)
                            if (duplicated) Text("Aile bağlantısı " + (index + 1), color = CepMuted)
                            if (current?.identity() == link.identity()) Text("Seçili", color = CepMuted)
                        }
                    },
                    onClick = { open = false; onSelect(link) },
                )
            }
        }
    }
    if (current == null) Text("Rutinlerini görmek istediğin yakını seç.", color = CepMuted)
}

@Composable
private fun CepRoundFrame(modifier: Modifier = Modifier) {
    Box(
        modifier.size(178.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(20.dp)),
        contentAlignment = Alignment.Center,
    ) { CepMark(CepMarkType.Scan, Modifier.size(124.dp), CepMuted) }
}

@Composable
internal fun FamilyHome(device: FamilyDevice) {
    if (device.mode?.needsPair != true) return
    CepFamilyTheme {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            val link = device.paired
            if (link == null) {
                Text("Aile bağlantısı kontrol ediliyor…", color = CepMuted)
            } else key(link.identity()) {
                EnableRoutineNotifications()
                RoutinePanel(link)
            }
        }
    }
}

@Composable
internal fun FamilyAccountOptions(device: FamilyDevice) {
    val link = device.paired
    if (device.mode?.needsPair == true && link != null) {
        key(link.identity()) { FamilyRiskSharingSetting(link) }
        CepRule()
        Disconnect(device, link)
    } else if (device.mode != null && (device.mode?.needsPair != true || device.checked)) {
        ChangeDeviceMode(device)
    }
}

@Composable
private fun FamilyManagement(
    device: FamilyDevice,
    link: FamilyLink?,
    back: () -> Unit,
    signOut: () -> Unit,
    newLink: (() -> Unit)? = null,
) = CepFamilyPage("Hesap", onBack = back) {
    CepHeading("Hesap ve aile")
    device.mode?.let { Text(it.title, color = CepMuted) }
    CepRule()
    if (newLink != null) {
        TextButton(onClick = newLink) { Text("Bir yakın eşleştir") }
        if (link != null) {
            if (link.label.isNotBlank()) Text(link.label, fontWeight = FontWeight.SemiBold)
            Disconnect(device, link)
        }
        ChangeDeviceMode(device)
    } else {
        FamilyAccountOptions(device)
    }
    ReplayWelcome()
    CepRule()
    FirebaseAuth.getInstance().currentUser?.takeIf { it.uid == device.uid }?.let { AccountSettings(it, signOut) }
}

@Composable
private fun ChangeDeviceMode(device: FamilyDevice) {
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    TextButton(enabled = !busy, onClick = {
        busy = true
        error = false
        scope.launch {
            try { device.chooseAgain() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }) { Text("Cihaz seçimine dön") }
    if (error) Text("Cihaz modu değiştirilemedi. Aile bağlantısını kontrol edin.", color = MaterialTheme.colorScheme.error)
}

@Composable
private fun Disconnect(device: FamilyDevice, link: FamilyLink) {
    var confirm by remember(link.identity()) { mutableStateOf(false) }
    var error by remember(link.identity()) { mutableStateOf(false) }
    var busy by remember(link.identity()) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    TextButton(enabled = !busy, onClick = { confirm = true }) { Text("Aile bağlantısını kaldır") }
    if (confirm) AlertDialog(
        onDismissRequest = { if (!busy) confirm = false },
        title = { Text("Bağlantı kaldırılsın mı?") },
        text = { Text("Aile üyesinin bu bağlantının rutinlerine, yanıtlarına ve uyarılarına erişimi sona erecek.") },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                busy = true
                error = false
                scope.launch {
                    try { device.unlink(link); confirm = false }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { confirm = false; error = true }
                    finally { busy = false }
                }
            }) { Text("Bağlantıyı kaldır") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { confirm = false }) { Text("Vazgeç") } },
    )
    if (error) Text("Bağlantı kaldırılamadı. Tekrar deneyin.", color = MaterialTheme.colorScheme.error)
}
