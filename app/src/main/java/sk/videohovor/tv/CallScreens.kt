package sk.videohovor.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import sk.videohovor.tv.call.CallManager
import sk.videohovor.tv.call.Devices
import sk.videohovor.tv.config.AppConfig
import sk.videohovor.tv.signaling.CallState
import java.net.NetworkInterface

private val CallBg = Color(0xFF0B1A2A)
private val Green = Color(0xFF43A047)
private val Red = Color(0xFFE53935)
private val Orange = Color(0xFFFFB74D)

/** UI7: prichádzajúci hovor cez celú obrazovku — Prijať (predvolené) / Odmietnuť. */
@Composable
fun IncomingCallScreen(name: String) {
    val acceptFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { acceptFocus.requestFocus() } }
    BackHandler { CallManager.reject() }
    Box(Modifier.fillMaxSize().background(CallBg), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("📞", fontSize = 72.sp)
            Spacer(Modifier.height(16.dp))
            Text("Volá $name", color = Color.White, fontSize = 48.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            CameraStatusLine()
            HealthWarnings(modifier = Modifier.padding(top = 12.dp))
            Spacer(Modifier.height(28.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                Box(Modifier.width(260.dp)) {
                    TvButton("✅ Prijať", modifier = Modifier.focusRequester(acceptFocus)) { CallManager.accept() }
                }
                Box(Modifier.width(260.dp)) {
                    TvButton("✖ Odmietnuť") { CallManager.reject() }
                }
            }
        }
    }
}

/** Odchádzajúci hovor: „Volám …“ + Zrušiť. */
@Composable
fun OutgoingCallScreen(ui: CallManager.Ui) {
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { cancelFocus.requestFocus() } }
    BackHandler { CallManager.hangup() }
    val name = ui.info?.peerName ?: "…"
    Box(Modifier.fillMaxSize().background(CallBg), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Volám $name…", color = Color.White, fontSize = 48.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            Text(
                if (ui.state == CallState.OUTGOING_RINGING) "Zvoní" else "Spájam",
                color = Color.LightGray, fontSize = 24.sp,
            )
            Spacer(Modifier.height(16.dp))
            CameraStatusLine()
            HealthWarnings(modifier = Modifier.padding(top = 12.dp))
            Spacer(Modifier.height(28.dp))
            Box(Modifier.width(260.dp)) {
                TvButton("✖ Zrušiť", modifier = Modifier.focusRequester(cancelFocus)) { CallManager.hangup() }
            }
        }
    }
}

/** UI8: druhá strana cez celú TV, vlastný obraz v rohu, Ukončiť hore v strede. Šípka hore = štatistiky, iná = presunúť vlastný obraz. */
@Composable
fun InCallScreen() {
    val media by CallManager.media.collectAsState()
    val m = media ?: return
    val stats by m.stats.collectAsState()
    var local by remember { mutableStateOf<TextureViewRenderer?>(null) }
    var remote by remember { mutableStateOf<SurfaceViewRenderer?>(null) }
    var showStats by remember { mutableStateOf(false) }
    val endFocus = remember { FocusRequester() }
    val context = LocalContext.current
    var corner by remember { mutableStateOf(SelfViewCorner.load(context)) }
    /** Presúvanie vlastného obrazu: šípky menia roh, OK/Späť ukončí presúvanie (nie hovor). */
    var moving by remember { mutableStateOf(false) }

    LaunchedEffect(local, remote) {
        val l = local
        val r = remote
        if (l != null && r != null) CallManager.attachRenderers(l, r)
    }
    LaunchedEffect(Unit) { runCatching { endFocus.requestFocus() } }
    BackHandler { if (moving) moving = false else CallManager.hangup() }
    // Poistka: ak hovor skončil skôr, než si médiá renderery prevzali, uvoľníme ich tu (volanie navyše neškodí).
    DisposableEffect(Unit) {
        onDispose {
            runCatching { local?.release() }
            runCatching { remote?.release() }
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { e ->
            val dir = when (e.key) {
                Key.DirectionLeft -> SelfViewCorner.Dir.LEFT
                Key.DirectionRight -> SelfViewCorner.Dir.RIGHT
                Key.DirectionUp -> SelfViewCorner.Dir.UP
                Key.DirectionDown -> SelfViewCorner.Dir.DOWN
                else -> null
            }
            val firstPress = e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0
            when {
                moving && dir != null -> {
                    if (firstPress) {
                        // hore z horného rohu = späť na Ukončiť (je hore v strede)
                        if (dir == SelfViewCorner.Dir.UP && !corner.bottom) moving = false
                        else corner = corner.move(dir).also { SelfViewCorner.save(context, it) }
                    }
                    true
                }
                // OK zjeme celé (stlačenie aj pustenie), inak by sa dostalo k tlačidlu Ukončiť a zložilo hovor
                moving && e.key in OK_KEYS -> { if (e.type == KeyEventType.KeyUp) moving = false; true }
                dir == SelfViewCorner.Dir.UP -> { if (firstPress) showStats = !showStats; true }
                dir != null -> { if (firstPress) moving = true; true }
                else -> false
            }
        }
    ) {
        AndroidView(
            factory = { ctx ->
                SurfaceViewRenderer(ctx).apply {
                    init(m.eglBase.eglBaseContext, null)
                    setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                    remote = this
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        AndroidView(
            factory = { ctx -> TextureViewRenderer(ctx).apply { init(m.eglBase.eglBaseContext); local = this } },
            modifier = Modifier.align(corner.alignment()).padding(horizontal = 48.dp, vertical = 27.dp)
                .width(256.dp).height(144.dp),
        )
        if (moving) {
            // rámik je samostatný prvok nad obrazom, aby sa video plocha nemusela prekresľovať
            Box(
                Modifier.align(corner.alignment()).padding(horizontal = 48.dp, vertical = 27.dp)
                    .width(256.dp).height(144.dp).border(4.dp, Color.White),
                contentAlignment = Alignment.BottomCenter,
            ) {
                Text(
                    "Šípky = presunúť · OK = hotovo", color = Color.White, fontSize = 14.sp,
                    modifier = Modifier.padding(bottom = 8.dp).background(Color(0xAA000000)).padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
        if (showStats) {
            Column(
                Modifier.align(Alignment.TopStart).padding(start = 48.dp, top = if (corner == SelfViewCorner.TOP_LEFT) 180.dp else 100.dp)
                    .background(Color(0x99000000)).padding(10.dp)
            ) {
                Text("Spojenie: ${stats.ice} · RTT %.0f ms".format(stats.rttMs), color = Color.White, fontSize = 16.sp)
                Text("Odosielam ${stats.sendRes} @ %.0f fps · %d kb/s".format(stats.sendFps, stats.sendKbps), color = Color.White, fontSize = 16.sp)
                Text("Prijímam ${stats.recvRes} @ %.0f fps · %d kb/s".format(stats.recvFps, stats.recvKbps), color = Color.White, fontSize = 16.sp)
                Text("Kóder ${stats.encoder} · dekodér ${stats.decoder} · obmedzenie ${stats.qualityLimit}", color = Color.LightGray, fontSize = 15.sp)
                Text("AEC3: ERL %.0f dB · ERLE %.0f dB · oneskorenie %.0f ms".format(stats.erl, stats.erle, stats.aecDelayMs), color = Color.LightGray, fontSize = 15.sp)
            }
        }
        IceStatus(stats.ice, Modifier.align(Alignment.Center))
        // Vlastná kamera nebeží → povedať to (druhá strana by inak videla zamrznutý obraz a nevedeli by sme prečo).
        Box(Modifier.align(if (corner == SelfViewCorner.BOTTOM_LEFT) Alignment.BottomEnd else Alignment.BottomStart).padding(horizontal = 48.dp, vertical = 27.dp)) {
            CameraStatusLine(onlyProblems = true)
        }
        HealthWarnings(
            peerName = CallManager.ui.collectAsState().value.info?.peerName ?: "Druhá strana",
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (corner.bottom) 184.dp else 72.dp), // nad stavom kamery / vlastným obrazom
        )
        HangupButton(
            Modifier.align(Alignment.TopCenter).padding(top = 22.dp).focusRequester(endFocus),
            selected = !moving,
        ) { CallManager.hangup() }
    }
}

private val OK_KEYS = setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)

private fun SelfViewCorner.alignment() = when (this) {
    SelfViewCorner.TOP_LEFT -> Alignment.TopStart
    SelfViewCorner.TOP_RIGHT -> Alignment.TopEnd
    SelfViewCorner.BOTTOM_LEFT -> Alignment.BottomStart
    SelfViewCorner.BOTTOM_RIGHT -> Alignment.BottomEnd
}

/**
 * Malé „Ukončiť“ bez podkladu, aby nezakrývalo obraz. [selected] = OK teraz zloží hovor → červený
 * rámik; inak je vybraný vlastný obraz a tlačidlo je stlmené. Svetlý okraj drží čierny text čitateľný aj na tmavom obraze.
 */
@Composable
private fun HangupButton(modifier: Modifier = Modifier, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier
            .alpha(if (selected) 1f else 0.45f)
            .border(3.dp, if (selected) Red else Color.Transparent, RoundedCornerShape(12.dp))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onClick() }
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Image(painterResource(R.drawable.ic_call_end), contentDescription = null, modifier = Modifier.size(26.dp))
        Text(
            "Ukončiť", color = Color.Black, fontSize = 14.sp,
            style = TextStyle(shadow = Shadow(Color.White, Offset.Zero, blurRadius = 8f)),
        )
    }
}

/** Kým obraz a zvuk nejdú, povedať to — inak je na TV len čierna alebo zamrznutá obrazovka bez vysvetlenia. */
@Composable
private fun IceStatus(ice: String, modifier: Modifier = Modifier) {
    val (text, color) = when (ice) {
        "CONNECTED", "COMPLETED" -> return
        "FAILED" -> "Obraz a zvuk sa nepodarilo spojiť — ukončite hovor a zavolajte znova" to Red
        "DISCONNECTED" -> "Spojenie vypadlo — obnovujem…" to Orange
        else -> "Spájam obraz a zvuk…" to Color.White
    }
    Text(
        text, color = color, fontSize = 28.sp, textAlign = TextAlign.Center,
        modifier = modifier.background(Color(0xCC000000)).padding(horizontal = 24.dp, vertical = 14.dp),
    )
}

/** Stav vlastnej kamery jedným riadkom (NFR6: keď kamera nejde, appka to jasne povie). */
@Composable
fun CameraStatusLine(onlyProblems: Boolean = false) {
    val cs by Devices.camera.status.collectAsState()
    val (text, color) = when (cs.state) {
        UvcCameraController.State.STREAMING -> "Kamera pripravená" to Green
        UvcCameraController.State.WAITING_DEVICE -> "Kamera nie je pripojená" to Orange
        UvcCameraController.State.RECOVERING, UvcCameraController.State.ERROR ->
            cs.message.ifEmpty { "Kamera neodpovedá" } to Red
        else -> "Kamera sa spúšťa…" to Color.LightGray
    }
    if (onlyProblems && cs.state == UvcCameraController.State.STREAMING) return
    Text(
        text, color = color, fontSize = 18.sp,
        modifier = Modifier.background(Color(0x99000000)).padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/**
 * Veľké varovanie, ktoré človek pri TV vie vyriešiť sám (zakrytá kamera, nefunkčný mikrofón).
 * [peerName] != null → počas hovoru aj stav druhej strany (prečo ich nevidíme / nepočujeme).
 */
@Composable
fun HealthWarnings(peerName: String? = null, modifier: Modifier = Modifier) {
    val h by DeviceHealth.state.collectAsState()
    val peer by CallManager.peerStatus.collectAsState()
    val lines = buildList {
        if (h.cameraCovered) add(DeviceHealth.TEXT_COVERED)
        if (h.micMissing) add(DeviceHealth.TEXT_MIC)
        val p = peer
        if (peerName != null && p != null) {
            if (p.cameraCovered) add(DeviceHealth.peerCoveredText(peerName))
            if (p.micMissing) add(DeviceHealth.peerMicText(peerName))
        }
    }
    if (lines.isEmpty()) return
    Column(modifier.background(Color(0xEEB71C1C)).padding(horizontal = 24.dp, vertical = 14.dp)) {
        lines.forEach { Text("⚠ $it", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold) }
    }
}

/** Krátka správa po skončení hovoru (napr. „Nikto neprijal“), zmizne po 6 s. */
@Composable
fun EndBanner(ui: CallManager.Ui) {
    val msg = ui.endMessage ?: return
    var visible by remember(ui.endAt) { mutableStateOf(System.currentTimeMillis() - ui.endAt < 6000) }
    LaunchedEffect(ui.endAt) {
        delay(6000)
        visible = false
    }
    if (!visible) return
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Text(
            msg, color = Color.White, fontSize = 22.sp, textAlign = TextAlign.Center,
            modifier = Modifier.background(Color(0xDD333333)).padding(horizontal = 20.dp, vertical = 12.dp),
        )
    }
}

/** Riadky do „Info o zariadení“: konfigurácia hovorov a IP adresy (tailnet 100.x). Bez kľúčov. */
fun callConfigLines(cfg: AppConfig): List<String> {
    val ips = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { ni -> ni.inetAddresses.toList().filter { it.address.size == 4 }.map { "${ni.name} ${it.hostAddress}" } }
    }.getOrDefault(emptyList())
    return listOf(
        "— Hovory —",
        "Toto zariadenie: ${cfg.displayName} (id ${cfg.deviceId}), čaká na porte ${cfg.listenPort}",
        "Kontakty: " + (cfg.contacts.joinToString {
            if (it.host.isBlank()) "${it.label} (čakáme, kým sa pripojí)" else "${it.label} → ${it.host}:${it.port}"
        }.ifEmpty { "(žiadne)" }),
        "IP adresy: " + ips.joinToString(", "),
        "",
    )
}
