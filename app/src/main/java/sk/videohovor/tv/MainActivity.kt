package sk.videohovor.tv

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.activity.compose.BackHandler
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import kotlinx.coroutines.delay
import sk.videohovor.tv.call.CallManager
import sk.videohovor.tv.call.Devices
import sk.videohovor.tv.config.ConfigStore
import sk.videohovor.tv.signaling.CallState
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import kotlinx.coroutines.launch

private val BgDark = Color(0xFF101820)
private val BgSidebar = Color(0xFF1B2A41)
private val Accent = Color(0xFF4FC3F7)
private val Selected = Color(0xFF2E4A6B)
private val Ok = Color(0xFF66BB6A)
private val Warn = Color(0xFFFFB74D)
private val Bad = Color(0xFFE57373)

enum class Screen { CALL, CAMERA, LOOPBACK, INFO, LOG }

class MainActivity : ComponentActivity() {

    private val camera = Devices.camera
    private lateinit var mic: MicMeter
    private val permissionsGranted = mutableStateOf(false)

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        DiagLog.i("SYSTEM", "permissions", result.mapKeys { it.key.substringAfterLast('.') })
        permissionsGranted.value = hasPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mic = MicMeter(applicationContext)
        permissionsGranted.value = hasPermissions()
        if (!permissionsGranted.value) requestPermissions()
        setContent {
            AppUi(
                camera = camera,
                mic = mic,
                granted = permissionsGranted.value,
                onRequestPermissions = { requestPermissions() },
            )
        }
    }

    override fun onStart() {
        super.onStart()
        DeviceHealth.start(this)
        CallManager.setForeground(true)
    }

    override fun onStop() {
        // Appka zmizla z obrazovky (Domov, iná appka, uspanie): hovor sa ukončí a zariadenie je „nedostupné“.
        DeviceHealth.stop()
        CallManager.setForeground(false)
        super.onStop()
    }

    override fun onDestroy() {
        camera.stop()
        mic.stop()
        super.onDestroy()
    }

    private fun hasPermissions() = PERMISSIONS.all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissions() = permLauncher.launch(PERMISSIONS)

    companion object {
        private val PERMISSIONS = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    }
}

@Composable
fun AppUi(camera: UvcCameraController, mic: MicMeter, granted: Boolean, onRequestPermissions: () -> Unit) {
    var screen by remember { mutableStateOf(Screen.CAMERA) }
    var fullscreen by remember { mutableStateOf(false) }
    var loopback by remember { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }
    val callUi by CallManager.ui.collectAsState()
    val config by ConfigStore.config.collectAsState()
    val links by CallManager.links.collectAsState()
    val inCallFlow = callUi.state != CallState.IDLE && callUi.state != CallState.ENDED
    LaunchedEffect(fullscreen, loopback, inCallFlow) {
        if (!fullscreen && !loopback && !inCallFlow) runCatching { firstFocus.requestFocus() }
    }

    // Hovor prerušil test → po jeho skončení sa test (so živým mikrofónom) nesmie sám znova spustiť.
    LaunchedEffect(inCallFlow) {
        if (inCallFlow) { loopback = false; fullscreen = false }
    }

    MaterialTheme(colorScheme = darkColorScheme()) {
        // TV nesmie zaspať počas hovoru a testov — v menu áno (inak by pri otvorenej appke svietila donekonečna).
        KeepScreenOn(inCallFlow || loopback || fullscreen || (screen == Screen.CAMERA && granted))

        // ---- hovor má prednosť pred všetkým (UI7, UI8)
        if (inCallFlow) {
            // Kamera beží už od spájania/zvonenia (NFR6: chyba kamery sa ukáže pred prijatím hovoru).
            if (granted) CameraLifecycle(camera, null)
            when (callUi.state) {
                CallState.INCOMING_RINGING -> IncomingCallScreen(callUi.info?.peerName ?: "?")
                CallState.IN_CALL -> InCallScreen()
                else -> if (callUi.info?.outgoing == true) OutgoingCallScreen(callUi) else IncomingCallScreen(callUi.info?.peerName ?: "…")
            }
            return@MaterialTheme
        }

        // Kamera beží, kým je vybraný Test kamery — aj pri prepnutí na celú obrazovku.
        if (screen == Screen.CAMERA && granted) CameraLifecycle(camera, mic)
        if (loopback && granted) CameraLifecycle(camera, null)

        if (loopback) {
            LoopbackScreen(camera) { loopback = false }
            return@MaterialTheme
        }

        if (fullscreen) {
            FullscreenPreview(camera) { fullscreen = false }
            return@MaterialTheme
        }

        // Bezpečná zóna TV: ~5 % okraj (48 dp vodorovne, 27 dp zvisle), niektoré TV kraje orežú.
        Row(Modifier.fillMaxSize().background(BgDark).padding(horizontal = 48.dp, vertical = 27.dp)) {
            // ------------------------------------------------ SIDEBAR (UI1, UI9)
            Column(
                Modifier.width(230.dp).fillMaxHeight().clip(RoundedCornerShape(16.dp)).background(BgSidebar).padding(16.dp)
            ) {
                Text("Videohovor", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(20.dp))
                // UI1/UI5: tlačidlo pre každý kontakt z konfigurácie (EXT1)
                if (config.contacts.isEmpty()) {
                    SidebarItem("Volať…", screen == Screen.CALL) { screen = Screen.CALL }
                } else {
                    config.contacts.forEach { c ->
                        val link = links[c.id]
                        val (sub, subColor) = when {
                            link?.up == true -> "● pripojené" to Ok
                            link?.reason?.startsWith("version") == true -> "⚠ iná verzia appky" to Warn
                            link?.reason?.startsWith("unknown") == true -> "⚠ nespárované" to Warn
                            else -> "○ nedostupné" to Color.Gray
                        }
                        SidebarItem("Volať ${c.label}", false, subtitle = sub, subtitleColor = subColor) {
                            CallManager.call(c.id)
                        }
                    }
                }
                SidebarItem("Test kamery", screen == Screen.CAMERA, Modifier.focusRequester(firstFocus)) {
                    screen = Screen.CAMERA
                }
                SidebarItem("Info o zariadení", screen == Screen.INFO) { screen = Screen.INFO }
                SidebarItem("Zrkadlový hovor", screen == Screen.LOOPBACK) { screen = Screen.LOOPBACK }
                SidebarItem("Diagnostika", screen == Screen.LOG) { screen = Screen.LOG }
                Spacer(Modifier.weight(1f))
                Text("verzia ${BuildConfig.VERSION_NAME}", color = Color.Gray, fontSize = 16.sp)
            }
            // ------------------------------------------------ STRED
            Box(Modifier.weight(1f).fillMaxHeight().padding(start = 24.dp)) {
                when (screen) {
                    Screen.CALL -> CallPlaceholder()
                    Screen.CAMERA -> CameraTestScreen(camera, mic, granted, onRequestPermissions) { fullscreen = true }
                    Screen.INFO -> InfoScreen()
                    Screen.LOG -> LogScreen()
                    Screen.LOOPBACK -> LoopbackIntro(granted) { loopback = true }
                }
                EndBanner(callUi) // až po obsahu → kreslí sa navrchu
            }
        }
    }
}

@Composable
fun SidebarItem(
    text: String, selected: Boolean, modifier: Modifier = Modifier,
    subtitle: String? = null, subtitleColor: Color = Color.Gray,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                when {
                    focused -> Accent
                    selected -> Selected
                    else -> Color.Transparent
                }
            )
            .clickable(interactionSource = interaction, indication = null) { onClick() }
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Column {
            Text(text, color = if (focused) Color.Black else Color.White, fontSize = 20.sp,
                fontWeight = if (focused || selected) FontWeight.Bold else FontWeight.Normal)
            if (subtitle != null) {
                Text(subtitle, color = if (focused) Color.Black else subtitleColor, fontSize = 15.sp)
            }
        }
    }
}

/** Drží obrazovku zapnutú, len kým je [active]. */
@Composable
fun KeepScreenOn(active: Boolean) {
    val view = LocalView.current
    DisposableEffect(active) {
        view.keepScreenOn = active
        onDispose { view.keepScreenOn = false }
    }
}

/**
 * Zavolá [action] hneď, ako appka zmizne z obrazovky. Pozor: prekreslenie Compose je vtedy pozastavené,
 * takže čo má skončiť okamžite (kamera, mikrofón, hovor), musí sa ukončiť priamo tu, nie zmenou stavu UI.
 */
@Composable
fun OnAppStop(action: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val current by rememberUpdatedState(action)
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) current() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

@Composable
fun TvButton(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (focused) Accent else Selected)
            .clickable(enabled = enabled, interactionSource = interaction, indication = null) { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(text, color = when {
            !enabled -> Color.Gray
            focused -> Color.Black
            else -> Color.White
        }, fontSize = 18.sp)
    }
}

@Composable
fun CallPlaceholder() {
    Column {
        Text("Kontakty nie sú nastavené", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text(
            "Konfigurácia (komu sa dá volať) sa nahráva na diaľku cez ADB.\n" +
                "Kým nie je nahratá, appka hovory neprijíma ani neuskutočňuje.",
            color = Color.LightGray, fontSize = 20.sp,
        )
    }
}

@Composable
fun CameraTestScreen(
    camera: UvcCameraController,
    mic: MicMeter,
    granted: Boolean,
    onRequestPermissions: () -> Unit,
    onFullscreen: () -> Unit,
) {
    if (!granted) {
        Column {
            Text("Chýba povolenie pre kameru a mikrofón.", color = Warn, fontSize = 20.sp)
            Spacer(Modifier.height(12.dp))
            Box(Modifier.width(260.dp)) { TvButton("Povoliť", onClick = onRequestPermissions) }
        }
        return
    }

    val cs by camera.status.collectAsState()
    val ms by mic.status.collectAsState()
    val scope = rememberCoroutineScope()
    var stressText by remember { mutableStateOf("") }
    var stressRunning by remember { mutableStateOf(false) }

    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        // ---------------------------------------------- živý náhľad (UI2)
        Column(Modifier.weight(1f)) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
                CameraPreview(camera, Modifier.fillMaxSize())
                if (cs.state != UvcCameraController.State.STREAMING) {
                    Text(
                        cs.message.ifEmpty { stateText(cs.state) },
                        color = Color.White, fontSize = 20.sp,
                        modifier = Modifier.align(Alignment.Center).background(Color(0xAA000000)).padding(12.dp),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            // ------------------------------------------ mikrofón (UI3)
            MicBar(ms)
            HealthWarnings(modifier = Modifier.padding(top = 10.dp))
        }

        // ---------------------------------------------- stav + tlačidlá
        Column(Modifier.width(270.dp)) {
            Text("Kamera", color = Accent, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Stat("Stav", stateText(cs.state), when (cs.state) {
                UvcCameraController.State.STREAMING -> Ok
                UvcCameraController.State.ERROR -> Bad
                else -> Warn
            })
            Stat("Zariadenie", cs.device)
            Stat("Formát", cs.size)
            Stat("Snímky/s", "%.1f".format(cs.fps), if (cs.fps >= 28f) Ok else if (cs.fps > 0) Warn else Color.White)
            Stat("Štart kamery", if (cs.firstFrameMs >= 0) "${cs.firstFrameMs} ms" else "-")
            Stat("Zotavení", cs.recoveries.toString(), if (cs.recoveries == 0) Color.White else Warn)
            Spacer(Modifier.height(12.dp))
            TvButton("⛶ Na celú obrazovku", onClick = onFullscreen)
            TvButton(
                if (cs.fpsLocked) "Režim: Plynulosť (30 fps)" else "Režim: Jas (fps môže klesnúť)"
            ) { camera.setFpsLocked(!cs.fpsLocked) }
            TvButton(
                when (cs.powerLine) { 1 -> "Proti blikaniu: 50 Hz"; 2 -> "Proti blikaniu: 60 Hz"; else -> "Proti blikaniu: vyp." }
            ) { camera.cyclePowerLine() }
            TvButton("🔊 Testovací tón") { TestTone.play() }
            TvButton(if (stressRunning) "Záťažový test beží…" else "Záťažový test 30×", enabled = !stressRunning) {
                stressRunning = true
                scope.launch {
                    stressText = camera.stressTest(30) { stressText = it }
                    stressRunning = false
                }
            }
            if (stressText.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(stressText, color = Color.LightGray, fontSize = 16.sp)
            }
        }
    }
}

/** Spúšťa/zastavuje kameru a mikrofón podľa toho, či je appka na obrazovke. */
@Composable
fun CameraLifecycle(camera: UvcCameraController, mic: MicMeter?) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> { camera.start(); mic?.start() }
                Lifecycle.Event.ON_STOP -> { camera.stop(); mic?.stop() }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            camera.stop()
            mic?.stop()
        }
    }

}

/** Živý náhľad z kamery (TextureView; každé prekreslenie = jeden snímok pre počítadlo fps). */
@Composable
fun CameraPreview(camera: UvcCameraController, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = camera.setSurface(st)
                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        camera.surfaceDestroyed(st)
                        return true
                    }
                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = camera.onFrame()
                }
            }
        },
        modifier = modifier,
    )
}

/** Kamera na celú obrazovku; návrat tlačidlom Späť alebo OK. */
@Composable
fun FullscreenPreview(camera: UvcCameraController, onExit: () -> Unit) {
    val cs by camera.status.collectAsState()
    val focus = remember { FocusRequester() }
    var showHint by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        runCatching { focus.requestFocus() }
        delay(4000)
        showHint = false
    }
    BackHandler(onBack = onExit)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focus)
            .focusable()
            .onKeyEvent { e ->
                val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
                if (ok && e.type == KeyEventType.KeyUp) onExit()
                ok
            }
    ) {
        CameraPreview(camera, Modifier.fillMaxSize())
        // Malý ukazovateľ v bezpečnej zóne (pre testovanie).
        Text(
            "%.0f fps · %s".format(cs.fps, if (cs.fpsLocked) "plynulosť" else "jas"),
            color = Color.White, fontSize = 16.sp,
            modifier = Modifier.align(Alignment.TopEnd).padding(horizontal = 48.dp, vertical = 27.dp)
                .background(Color(0x88000000)).padding(horizontal = 8.dp, vertical = 4.dp),
        )
        if (showHint) {
            Text(
                "Späť alebo OK = návrat",
                color = Color.White, fontSize = 20.sp,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 40.dp)
                    .background(Color(0xAA000000)).padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        if (cs.state != UvcCameraController.State.STREAMING) {
            Text(
                cs.message.ifEmpty { stateText(cs.state) },
                color = Color.White, fontSize = 22.sp,
                modifier = Modifier.align(Alignment.Center).background(Color(0xAA000000)).padding(12.dp),
            )
        }
    }
}

@Composable
fun MicBar(ms: MicStatus) {
    val fraction = ((ms.levelDb + 60f) / 60f).coerceIn(0f, 1f)
    val label = when {
        !ms.running -> ms.message.ifEmpty { "Mikrofón nebeží" }
        !ms.receivingData -> "Žiadne dáta z mikrofónu!"
        ms.levelDb > -50f -> "Prijíma zvuk"
        else -> "Ticho"
    }
    val color = when {
        !ms.running || !ms.receivingData -> Bad
        ms.levelDb > -50f -> Ok
        else -> Color.Gray
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("🎤", fontSize = 20.sp)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f).height(16.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF2A3A50))) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(color))
        }
        Spacer(Modifier.width(10.dp))
        Text("$label  (%.0f dB)".format(ms.levelDb), color = color, fontSize = 18.sp)
    }
    Text("Mikrofón: ${ms.device}", color = Color.Gray, fontSize = 15.sp)
}

@Composable
fun Stat(name: String, value: String, color: Color = Color.White) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(name, color = Color.Gray, fontSize = 17.sp, modifier = Modifier.width(125.dp))
        Text(value, color = color, fontSize = 17.sp)
    }
}

fun stateText(s: UvcCameraController.State) = when (s) {
    UvcCameraController.State.STOPPED -> "Zastavená"
    UvcCameraController.State.WAITING_DEVICE -> "Čakám na kameru"
    UvcCameraController.State.OPENING -> "Otváram kameru…"
    UvcCameraController.State.STREAMING -> "Beží"
    UvcCameraController.State.RECOVERING -> "Obnovujem…"
    UvcCameraController.State.ERROR -> "Chyba"
}

@Composable
fun InfoScreen() {
    val ctx = LocalContext.current
    val cfg by ConfigStore.config.collectAsState()
    val lines = remember(cfg) { (callConfigLines(cfg) + DeviceInfo.collect(ctx).lines()) }
    TextLines("Info o zariadení", lines)
}

@Composable
fun LogScreen() {
    val recent by DiagLog.recent.collectAsState()
    TextLines("Diagnostika (posledné udalosti)", recent.reversed())
}

/** Zoznam riadkov, ktorým sa dá na TV listovať šípkami (každý riadok je fokusovateľný). */
@Composable
fun TextLines(title: String, lines: List<String>) {
    Column {
        Text(title, color = Accent, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        LazyColumn {
            items(lines) { line ->
                val interaction = remember { MutableInteractionSource() }
                val focused by interaction.collectIsFocusedAsState()
                Text(
                    line,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (focused) Selected else Color.Transparent)
                        .focusable(interactionSource = interaction)
                        .padding(vertical = 1.dp),
                )
            }
        }
    }
}

@Composable
fun LoopbackIntro(granted: Boolean, onStart: () -> Unit) {
    Column {
        Text("Zrkadlový hovor (test)", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text(
            "Obraz z kamery prejde celou cestou hovoru — hardvérové kódovanie, WebRTC spojenie, " +
                "dekódovanie — a vráti sa na túto TV. Meria výkon Shieldu a oneskorenie pri 1080p.\n" +
                "Zvuk sa v tomto teste neprenáša.",
            color = Color.LightGray, fontSize = 18.sp,
        )
        Spacer(Modifier.height(16.dp))
        Box(Modifier.width(320.dp)) {
            TvButton("▶ Spustiť zrkadlový hovor", enabled = granted, onClick = onStart)
        }
    }
}

/** Zrkadlový hovor na celú obrazovku: prijatý obraz cez celú TV, vlastný v rohu (UI8), štatistiky. */
@Composable
fun LoopbackScreen(camera: UvcCameraController, onExit: () -> Unit) {
    val context = LocalContext.current
    val call = remember { LoopbackCall(context.applicationContext, camera) }
    val stats by call.stats.collectAsState()
    val cs by camera.status.collectAsState()
    val exitFocus = remember { FocusRequester() }
    var local by remember { mutableStateOf<TextureViewRenderer?>(null) }
    var remote by remember { mutableStateOf<SurfaceViewRenderer?>(null) }

    BackHandler(onBack = onExit)
    LaunchedEffect(local, remote) {
        val l = local
        val r = remote
        if (l != null && r != null) call.start(l, r)
    }
    LaunchedEffect(Unit) { runCatching { exitFocus.requestFocus() } }
    DisposableEffect(Unit) { onDispose { call.stop() } }
    // Na pozadí by inak ďalej snímal mikrofón a púšťal váš hlas do reproduktorov.
    OnAppStop {
        call.stop()
        onExit()
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                SurfaceViewRenderer(ctx).apply {
                    init(call.eglBase.eglBaseContext, null)
                    setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                    remote = this
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        AndroidView(
            factory = { ctx ->
                TextureViewRenderer(ctx).apply {
                    init(call.eglBase.eglBaseContext)
                    local = this
                }
            },
            modifier = Modifier.align(Alignment.BottomEnd).padding(horizontal = 48.dp, vertical = 27.dp)
                .width(256.dp).height(144.dp),
        )
        // Štatistiky v bezpečnej zóne
        Column(
            Modifier.align(Alignment.TopStart).padding(horizontal = 48.dp, vertical = 27.dp)
                .background(Color(0x99000000)).padding(10.dp)
        ) {
            val ok = stats.recvFps >= 25
            Text("Zrkadlový hovor · ${stats.state}", color = Accent, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text("Odoslané ${stats.sendRes} @ %.0f fps · %d kb/s".format(stats.sendFps, stats.bitrateKbps), color = Color.White, fontSize = 16.sp)
            Text("Prijaté ${stats.recvRes} @ %.0f fps".format(stats.recvFps), color = if (ok) Ok else Warn, fontSize = 16.sp)
            Text("Kodek ${stats.codec.removePrefix("video/")} · kóder ${stats.encoder}", color = Color.White, fontSize = 15.sp)
            Text("Dekodér ${stats.decoder}", color = Color.White, fontSize = 15.sp)
            Text("Kódovanie %.0f ms · buffer %.0f ms · dekódovanie %.0f ms ⇒ ~%.0f ms".format(
                stats.encodeMs, stats.jitterMs, stats.decodeMs, stats.pipelineMs), color = Color.White, fontSize = 15.sp)
            Text("Zvuk ${stats.audioCodec.removePrefix("audio/")} %d kb/s · mikrofón %.2f · prehrávanie %.2f · buffer %.0f ms · AEC3 ERL %.0f / ERLE %.0f dB · onesk. %.0f ms".format(
                stats.audioKbps, stats.micLevel, stats.playLevel, stats.audioJbMs, stats.erl, stats.erle, stats.aecDelayMs), color = Color.White, fontSize = 15.sp)
            Text("CPU appky %.0f %% jadra · obmedzenie: %s · zahodené snímky %d · kamera %.0f fps".format(
                stats.cpuPercent, stats.qualityLimit, stats.framesDropped, cs.fps), color = Color.LightGray, fontSize = 15.sp)
        }
        // Dva riadky tlačidiel (obrazovka má na šírku len 960 dp)
        Column(
            Modifier.align(Alignment.BottomCenter).padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (stats.recording || stats.lastRecording.isNotEmpty()) {
                Text(
                    if (stats.recording) "⏺ Nahrávam zvuk…" else "Nahrané: ${stats.lastRecording}",
                    color = if (stats.recording) Bad else Color.LightGray, fontSize = 15.sp,
                    modifier = Modifier.background(Color(0x99000000)).padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(Modifier.width(250.dp)) {
                    TvButton(if (stats.aecOn) "Potlač. ozveny: zap." else "Potlač. ozveny: VYP.") { call.toggleAec() }
                }
                Box(Modifier.width(310.dp)) {
                    TvButton("Zvuk ${NativeAec.PROFILE_NAMES[stats.audioProfile]}") { call.cycleAudioProfile() }
                }
                Box(Modifier.width(250.dp)) {
                    TvButton("⏺ Nahrať 12 s (test)", enabled = !stats.recording) { call.recordDiagnostics(12, "tlacidlo") }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(Modifier.width(220.dp)) {
                    TvButton("■ Ukončiť", modifier = Modifier.focusRequester(exitFocus), onClick = onExit)
                }
                Box(Modifier.width(280.dp)) {
                    TvButton(if (stats.audioOn) "🔊 Zvuk v zrkadle: zap." else "🔇 Zvuk v zrkadle: vyp.") { call.toggleAudio() }
                }
            }
        }
    }
}

