package cam.frame

import android.Manifest.permission.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.PointF
import android.hardware.camera2.CameraCharacteristics as C
import android.media.*
import android.os.Bundle
import android.view.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.*
import kotlinx.coroutines.*

val lime = Color(0xffc1ff48)
val charcoal = Color(0xff222326)

class MainActivity : ComponentActivity() {
    var cam: Camera? = null
    val lutPicker =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) {
            uri ->
            if (uri != null) cam?.importLut(uri)
        }
    var access by mutableStateOf(false)
    var audio by mutableStateOf(false)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching {
            window.setDecorFitsSystemWindows(false)
            window.attributes =
                window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            window.decorView
            window.insetsController?.apply {
                hide(android.view.WindowInsets.Type.systemBars())
                systemBarsBehavior =
                    android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        setContent {
            MaterialTheme(colors = darkColors(primary = lime)) {
                CompositionLocalProvider(LocalContentColor provides Color.White) {
                    Box(
                        Modifier.fillMaxSize().background(Color.Black),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (access) cam?.let { Screen(it) }
                        else
                            Chip("Allow camera access") {
                                requestPermissions(arrayOf(CAMERA), 1)
                            }
                    }
                }
            }
        }
        if (checkSelfPermission(CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(CAMERA), 1)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == 0) connect()
    }

    override fun onResume() {
        super.onResume()
        connect()
    }

    fun connect() {
        audio = checkSelfPermission(RECORD_AUDIO) == 0
        if (checkSelfPermission(CAMERA) == 0) {
            runCatching {
                    val m = cam ?: Camera(this).also { cam = it }
                    m.pickLut = { lutPicker.launch(arrayOf("*/*")) }
                    access = true
                    m.active = true
                    if (m.device == null && m.view?.isAvailable == true) m.open()
                }
                .onFailure { android.widget.Toast.makeText(this, it.toString(), 1).show() }
        }
    }

    override fun onStop() {
        cam?.let {
            it.active = false
            if (it.stream == null) it.close()
        }
        super.onStop()
    }

    override fun onDestroy() {
        cam?.apply {
            stop()
            close()
        }
        super.onDestroy()
    }
}

@Composable
fun Chip(label: String, on: Boolean = false, enabled: Boolean = true, click: () -> Unit) {
    Box(
        Modifier.padding(3.dp)
            .background(if (on) lime else charcoal, CircleShape)
            .clickable(enabled = enabled, onClick = click)
            .padding(horizontal = 12.dp, vertical = 9.dp)
    ) {
        Text(
            label,
            color = if (on) Color.Black else Color.White,
            fontSize = 13.sp,
        )
    }
}

// Every Text in the app defaults to white (the Material default is black on this dark UI).
@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.White,
    fontSize: TextUnit = TextUnit.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
) = androidx.compose.material.Text(text, modifier, color = color, fontSize = fontSize, maxLines = maxLines)

@Composable
fun Strip(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

fun Float.reading() = "%.2f".format(this)

val balances =
    listOf("Off", "Auto", "Tungsten", "Fluor", "Warm", "Daylight", "Cloudy", "Twilight", "Shade")

@Composable
fun Screen(m: Camera) =
    with(m) {
        var panel by remember { mutableStateOf("") }
        fun show(s: String) {
            panel = if (panel == s) "" else s
        }
        var grid by remember { mutableStateOf(false) }
        var mark by remember { mutableStateOf<PointF?>(null) }
        LaunchedEffect(mark) {
            delay(1300)
            mark = null
        }
        val live = stream != null
        val caps = remember(id) { c }
        val evStep = caps[C.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: 0f
        val names = listOf("ISO", "SPEED", "EV", "FOCUS", "WB", "LOOK", "MIC", "ZOOM")
        val values =
            listOf(
                if (iso == 0) "Auto" else "$iso",
                if (speed == 0L) "Auto" else "1/${1000000000L/speed}",
                "%.1f".format(ev * evStep),
                if (focus < 0) "AF" else focus.reading(),
                balances.getOrNull(wb) ?: "$wb",
                if (lutName != "Off") lutName else if (lookActive) "Edited" else "Off",
                "Meter",
                "%.1f×".format(zoom),
            )
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth > maxHeight
            val content =
                Modifier.fillMaxSize()
                    .displayCutoutPadding()
                    .padding(end = if (wide) 82.dp else 0.dp, bottom = if (wide) 0.dp else 78.dp)
            Box(Modifier.fillMaxSize().clipToBounds()) {
                    AndroidView(
                        factory = {
                            TextureView(it).also { v ->
                                view = v
                                v.surfaceTextureListener = m
                            }
                        },
                        modifier = Modifier.fillMaxSize().scale(if (magnify) 2f else 1f),
                    )
                    if (assist) Peaking(m)
                    Canvas(
                        Modifier.fillMaxSize()
                            .pointerInput(panel, id) {
                                detectTapGestures {
                                    if (panel != "") panel = ""
                                    else if (magnify) magnify = false
                                    else if (
                                        caps[C.CONTROL_AF_AVAILABLE_MODES]?.contains(1) == true
                                    ) {
                                        focus = -1f
                                        mark = PointF(it.x / size.width, it.y / size.height)
                                        val shownSize =
                                            shown(size.width.toFloat(), size.height.toFloat())
                                        val nx =
                                            ((it.x - (size.width - shownSize.first) / 2f) /
                                                    shownSize.first)
                                                .coerceIn(0f, 1f)
                                        val ny =
                                            ((it.y - (size.height - shownSize.second) / 2f) /
                                                    shownSize.second)
                                                .coerceIn(0f, 1f)
                                        update(PointF(nx, ny))
                                    }
                                }
                            }
                            .pointerInput(id) {
                                detectTransformGestures { _, _, z, _ ->
                                    if (z != 1f) {
                                        zoom = limits.clamp(zoom * z)
                                        update()
                                    }
                                }
                            }
                    ) {
                        val w = this.size.width
                        val h = this.size.height
                        if (grid)
                            for (i in 1..2) {
                                drawLine(
                                    Color.White.copy(.35f),
                                    androidx.compose.ui.geometry.Offset(w * i / 3, 0f),
                                    androidx.compose.ui.geometry.Offset(w * i / 3, h),
                                )
                                drawLine(
                                    Color.White.copy(.35f),
                                    androidx.compose.ui.geometry.Offset(0f, h * i / 3),
                                    androidx.compose.ui.geometry.Offset(w, h * i / 3),
                                )
                            }
                        mark?.let {
                            drawCircle(
                                lime,
                                32.dp.toPx(),
                                androidx.compose.ui.geometry.Offset(it.x * w, it.y * h),
                                style = androidx.compose.ui.graphics.drawscope.Stroke(4f),
                            )
                        }
                    }
            }
            Column(content, horizontalAlignment = Alignment.CenterHorizontally) {
                Strip {
                    Chip("⚙") { show("Settings") }
                    Chip("Flash", torch, caps[C.FLASH_INFO_AVAILABLE] == true) {
                        torch = !torch
                        update()
                    }
                    Chip("${size.height}p • $fps") { show("Format") }
                    Chip(
                        "EIS",
                        steady,
                        caps[C.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES]?.contains(1) == true,
                    ) {
                        steady = !steady
                        update()
                    }
                    Chip("Grid", grid) { grid = !grid }
                    Chip(if (live) "● RTSP" else "Network", live) { show("Network") }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    Row(
                        Modifier.align(Alignment.TopStart)
                            .padding(10.dp)
                            .background(Color.Black.copy(.55f), CircleShape)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        val st = stream
                        if (st != null) {
                            var stats by remember(st) { mutableStateOf("") }
                            LaunchedEffect(st) {
                                while (true) {
                                    stats =
                                        "● RTSP   ${st.peers.size} clients   %.1f Mbps"
                                            .format(st.mb)
                                    delay(1000)
                                }
                            }
                            Text(stats, fontSize = 11.sp, color = lime)
                        } else Text(if (ready) "●  STANDBY" else "CONNECTING", fontSize = 11.sp)
                        if (magnify) Text("   2× PREVIEW", fontSize = 11.sp, color = lime)
                    }
                    Column(
                        Modifier.align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .heightIn(max = if (wide) 164.dp else 248.dp)
                            .background(
                                if (panel == "") Color.Transparent else Color.Black.copy(.87f)
                            )
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (panel == "")
                            Strip {
                                listOf(limits.lower, 1f, 2f, 3f, 5f)
                                    .distinct()
                                    .filter { limits.contains(it) }
                                    .forEach { z ->
                                        Chip("%.1f×".format(z), zoom == z) {
                                            zoom = z
                                            update()
                                        }
                                    }
                            }
                        else {
                            val n = names.indexOf(panel)
                            Text(
                                if (n < 0) panel else "$panel   ${values[n]}",
                                color = lime,
                                fontSize = 14.sp,
                            )
                            when (panel) {
                                "ISO",
                                "SPEED" -> {
                                    val ir = caps[C.SENSOR_INFO_SENSITIVITY_RANGE]
                                    val tr = caps[C.SENSOR_INFO_EXPOSURE_TIME_RANGE]
                                    if (!manual || ir == null || tr == null)
                                        Text("Manual sensor control unavailable")
                                    else {
                                        Strip {
                                            Chip("Auto", iso == 0) {
                                                iso = 0
                                                speed = 0
                                                update()
                                            }
                                            Chip("Manual pair", iso > 0) {
                                                exposure()
                                                update()
                                            }
                                            if (panel == "SPEED")
                                                listOf(30, 60, 125, 250, 500, 1000)
                                                    .filter {
                                                        it >= fps && tr.contains(1000000000L / it)
                                                    }
                                                    .forEach { d ->
                                                        Chip("1/$d") {
                                                            if (iso == 0) exposure()
                                                            speed = 1000000000L / d
                                                            update()
                                                        }
                                                    }
                                        }
                                        if (panel == "ISO")
                                            Scale(
                                                max(iso, ir.lower).toFloat(),
                                                ir.lower.toFloat(),
                                                ir.upper.toFloat(),
                                            ) {
                                                if (iso == 0) exposure()
                                                iso = it.roundToInt()
                                                update()
                                            }
                                        else
                                            Scale(
                                                ln(max(speed, tr.lower).toFloat()),
                                                ln(tr.lower.toFloat()),
                                                ln(min(tr.upper, 1000000000L / fps).toFloat()),
                                                false,
                                            ) {
                                                if (iso == 0) exposure()
                                                speed = tr.clamp(exp(it.toDouble()).toLong())
                                                update()
                                            }
                                    }
                                }
                                "EV" -> {
                                    val r = caps[C.CONTROL_AE_COMPENSATION_RANGE]
                                    if (iso != 0) Text("Enable auto exposure first")
                                    else if (caps[C.CONTROL_AE_LOCK_AVAILABLE] == true)
                                        Chip("AE Lock", aeLock) {
                                            aeLock = !aeLock
                                            update()
                                        }
                                    if (r != null && iso == 0 && !aeLock)
                                        Scale(ev.toFloat(), r.lower.toFloat(), r.upper.toFloat()) {
                                            ev = it.roundToInt()
                                            update()
                                        }
                                }
                                "FOCUS" -> {
                                    val limit = near
                                    if (limit <= 0) Text("No manual focus on this camera")
                                    else {
                                        Strip {
                                            Chip("Reset AF", focus < 0) {
                                                focus = -1f
                                                update()
                                            }
                                            Chip("−") {
                                                focus = max(0f, focus - limit / 500)
                                                update()
                                            }
                                            Chip("+") {
                                                focus = min(limit, max(0f, focus) + limit / 500)
                                                update()
                                            }
                                            Text(
                                                if (
                                                    caps[C.LENS_INFO_FOCUS_DISTANCE_CALIBRATION] ==
                                                        0
                                                )
                                                    "Lens units"
                                                else "Dioptres • 0 = ∞"
                                            )
                                        }
                                        Strip {
                                            Chip("Peaking", assist) { assist = !assist }
                                            Chip("2× preview", magnify) { magnify = !magnify }
                                            Chip("Near") {
                                                focus = limit
                                                update()
                                            }
                                            Chip("∞") {
                                                focus = 0f
                                                update()
                                            }
                                        }
                                        Scale(max(0f, focus), 0f, limit) {
                                            focus = it
                                            update()
                                        }
                                    }
                                }
                                "WB" ->
                                    Strip {
                                        caps[C.CONTROL_AWB_AVAILABLE_MODES]
                                            ?.filter { it > 0 }
                                            ?.forEach { i ->
                                                Chip(balances.getOrNull(i) ?: "$i", i == wb) {
                                                    wb = i
                                                    update()
                                                }
                                            }
                                    }
                                "ZOOM" ->
                                    Scale(zoom, limits.lower, limits.upper) {
                                        zoom = it
                                        update()
                                    }
                                "LOOK" -> LookPanel(m)
                                "MIC" -> Meter(ctx as MainActivity)
                                "Settings",
                                "Format" -> {
                                    if (live) Text("Stop streaming to change format")
                                    else {
                                        Strip {
                                            ids.forEach { i ->
                                                val ch = manager.getCameraCharacteristics(i)
                                                Chip(
                                                    "$i • ${ch[C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull()} mm",
                                                    i == id,
                                                ) {
                                                    change(i)
                                                }
                                            }
                                        }
                                        Strip {
                                            sizes.forEach { sz ->
                                                Chip("${sz.height}p", sz == m.size) {
                                                    m.size = sz
                                                    prefs.edit().putInt("height", sz.height).apply()
                                                    configure()
                                                }
                                            }
                                        }
                                        Strip {
                                            rates.forEach { r ->
                                                Chip("${r.upper} fps", fps == r.upper) {
                                                    fps = r.upper
                                                    prefs.edit().putInt("fps", fps).apply()
                                                    update()
                                                }
                                            }
                                            listOf(2, 4, 6, 10, 16, 24).forEach { b ->
                                                Chip("$b Mbps", b == mbps) {
                                                    mbps = b
                                                    prefs.edit().putInt("mb", b).apply()
                                                }
                                            }
                                        }
                                    }
                                }
                                "Network" -> Network(m) { panel = "" }
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().background(Color.Black.copy(.5f)).height(58.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    names.forEachIndexed { i, k ->
                        Column(
                            Modifier.weight(1f).clickable { show(k) }.padding(vertical = 5.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                k,
                                fontSize = 10.sp,
                                color = if (k == panel) lime else Color.White,
                            )
                            Text(
                                values[i],
                                fontSize = 12.sp,
                                color = if (k == panel) lime else Color.White,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            val actions: @Composable () -> Unit = {
                Chip("RTSP", live) { show("Network") }
                Chip("Tele", teleOn, !front && (teleId != null || limits.upper >= 3f)) {
                    telephoto()
                }
                Box(
                    Modifier.size(66.dp)
                        .border(2.dp, Color.White, CircleShape)
                        .padding(5.dp)
                        .background(if (live) Color.Red else lime, CircleShape)
                        .clickable { if (live) stop() else show("Network") },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (live) "STOP" else "LIVE", color = Color.Black, fontSize = 14.sp)
                }
                Chip("⇄", false, !live) {
                    val next =
                        ids.firstOrNull {
                            (manager.getCameraCharacteristics(it)[C.LENS_FACING] == 0) != front
                        }
                    if (next != null) change(next) else message("No other facing camera")
                }
            }
            if (wide)
                Column(
                    Modifier.align(Alignment.CenterEnd).displayCutoutPadding().width(82.dp).fillMaxHeight(),
                    Arrangement.SpaceEvenly,
                    Alignment.CenterHorizontally,
                ) {
                    actions()
                }
            else
                Row(
                    Modifier.align(Alignment.BottomCenter).displayCutoutPadding().height(78.dp).fillMaxWidth(),
                    Arrangement.SpaceEvenly,
                    Alignment.CenterVertically,
                ) {
                    actions()
                }
            ZoomRocker(
                m,
                Modifier.align(Alignment.CenterEnd)
                    .displayCutoutPadding()
                    .padding(end = if (wide) 92.dp else 10.dp),
            )
        }
    }

@Composable
fun ZoomRocker(m: Camera, modifier: Modifier = Modifier) {
    var push by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(m) {
        var last = System.nanoTime()
        while (true) {
            delay(33)
            val now = System.nanoTime()
            val dt = (now - last) / 1e9f
            last = now
            if (push != 0f) {
                val next = m.limits.clamp(m.zoom * exp(1.2f * push * abs(push) * dt))
                if (next != m.zoom) {
                    m.zoom = next
                    m.update()
                }
            }
        }
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("%.1f×".format(m.zoom), fontSize = 12.sp)
        Box(
            Modifier.width(46.dp)
                .height(200.dp)
                .background(Color.Black.copy(.5f), CircleShape)
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val down = awaitFirstDown()
                            val half = size.height / 2f
                            push = ((half - down.position.y) / half).coerceIn(-1f, 1f)
                            down.consume()
                            do {
                                val event = awaitPointerEvent()
                                val p = event.changes.first()
                                push = ((half - p.position.y) / half).coerceIn(-1f, 1f)
                                p.consume()
                            } while (event.changes.any { it.pressed })
                            push = 0f
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Text("+", Modifier.align(Alignment.TopCenter).padding(top = 6.dp))
            Text("−", Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp))
            Box(Modifier.width(18.dp).height(2.dp).background(Color.White.copy(.5f)))
            Box(
                Modifier.offset(y = (-push * 83f).dp)
                    .size(34.dp)
                    .background(if (push == 0f) Color.White else lime, CircleShape)
            )
        }
    }
}

@Composable
fun Scale(v: Float, lo: Float, hi: Float, labels: Boolean = true, change: (Float) -> Unit) {
    if (hi <= lo) {
        Text("Unavailable")
        return
    }
    Row(Modifier.fillMaxWidth(.94f), verticalAlignment = Alignment.CenterVertically) {
        if (labels) Text(lo.reading(), fontSize = 11.sp)
        Slider(
            v.coerceIn(lo, hi),
            change,
            Modifier.weight(1f),
            valueRange = lo..hi,
            colors = SliderDefaults.colors(thumbColor = lime, activeTrackColor = lime),
        )
        if (labels) Text(hi.reading(), fontSize = 11.sp)
    }
}

@Composable
fun Param(name: String, v: Float, lo: Float, hi: Float, change: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth(.94f), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(92.dp), fontSize = 11.sp)
        Slider(
            v.coerceIn(lo, hi),
            change,
            Modifier.weight(1f),
            valueRange = lo..hi,
            colors = SliderDefaults.colors(thumbColor = lime, activeTrackColor = lime),
        )
        Text(v.reading(), Modifier.width(44.dp), fontSize = 11.sp)
    }
}

@Composable
fun LookPanel(m: Camera) =
    with(m) {
        Strip {
            Chip("Reset", false, lookActive) { resetLook() }
            Chip("No LUT", lutName == "Off") { applyLut("Off") }
            Luts.presets.forEach { n -> Chip(n, lutName == n) { applyLut(n) } }
            Chip("Load .cube…", false) { pickLut() }
        }
        if (lutName != "Off") Param("LUT strength", lutMix, 0f, 1f) { lutMix = it }
        Param("Exposure", exposure, -2f, 2f) { exposure = it }
        Param("Contrast", contrast, .5f, 1.5f) { contrast = it }
        Param("Saturation", saturation, 0f, 2f) { saturation = it }
        Param("Temperature", temp, -1f, 1f) { temp = it }
        Param("Tint", tint, -1f, 1f) { tint = it }
        Param("Gamma", gamma, .6f, 1.6f) { gamma = it }
    }

@Composable
fun Network(m: Camera, done: () -> Unit) =
    with(m) {
        val s = stream
        var starting by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        if (s != null) {
            var info by remember { mutableStateOf("") }
            LaunchedEffect(s) {
                while (true) {
                    info = "${s.peers.size} clients • %.1f Mbps".format(s.mb)
                    delay(1000)
                }
            }
            Text(info)
            Chip(s.url + " • Copy") {
                ctx.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("RTSP", s.url))
            }
            Text(if (s.onvif != null) "Discovery enabled • port 8080" else "Discovery off")
            Chip("Stop stream") {
                stop()
                done()
            }
        } else {
            var portText by remember { mutableStateOf(port.toString()) }
            Text("Trusted Wi-Fi only • video only • user: camera", fontSize = 12.sp)
            Row(Modifier.fillMaxWidth(.95f)) {
                TextField(
                    password,
                    { password = it },
                    Modifier.weight(2f),
                    label = { Text("Session password (8+)") },
                    singleLine = true,
                    visualTransformation =
                        androidx.compose.ui.text.input.PasswordVisualTransformation(),
                )
                TextField(
                    portText,
                    { portText = it },
                    Modifier.weight(1f),
                    label = { Text("Port") },
                    singleLine = true,
                )
            }
            Strip {
                Chip("ONVIF beta", discover, !starting) { discover = !discover }
                Chip(
                    if (starting) "Starting…" else "Start RTSP",
                    true,
                    ready &&
                        !starting &&
                        password.length >= 8 &&
                        (portText.toIntOrNull() ?: 0) in 1024..65535,
                ) {
                    port = portText.toInt()
                    prefs.edit().putInt("port", port).apply()
                    starting = true
                    scope.launch {
                        var pending: Stream? = null
                        try {
                            withContext(Dispatchers.IO) {
                                val st = Stream(m)
                                pending = st
                                st.start()
                            }
                            ctx.startForegroundService(Intent(ctx, Broadcast::class.java))
                            stream = pending
                            configure()
                            done()
                        } catch (e: Exception) {
                            pending?.close()
                            message(e.message ?: "Start failed")
                        } finally {
                            starting = false
                        }
                    }
                }
            }
        }
    }

@Composable
fun Meter(a: MainActivity) {
    if (!a.audio) {
        Chip("Allow microphone meter") { a.requestPermissions(arrayOf(RECORD_AUDIO), 2) }
        return
    }
    var level by remember { mutableFloatStateOf(0f) }
    var input by remember { mutableStateOf<AudioDeviceInfo?>(null) }
    var state by remember { mutableStateOf("Monitor only • not transmitted") }
    Strip {
        a.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.type in listOf(15, 7, 11, 22, 3, 26) }
            .forEach { d -> Chip("${d.productName} ${d.id}", input?.id == d.id) { input = d } }
    }
    Text(state)
    LinearProgressIndicator(level, color = lime)
    LaunchedEffect(input) {
        withContext(Dispatchers.IO) {
            var r: AudioRecord? = null
            try {
                val record =
                    AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        44100,
                        16,
                        2,
                        max(16384, AudioRecord.getMinBufferSize(44100, 16, 2)),
                    )
                r = record
                record.preferredDevice = input
                record.startRecording()
                val buf = ShortArray(2048)
                while (isActive) {
                    val n = record.read(buf, 0, buf.size)
                    if (n <= 0) break
                    level = buf.maxOf { abs(it.toInt()) } / 32768f
                    state = "Meter only • ${record.routedDevice?.productName}"
                }
            } catch (e: Exception) {
                state = "Mic unavailable"
            } finally {
                r?.release()
            }
        }
    }
}

// Sample the transformed preview at low resolution. No pixels enter the encoder.
@Composable
fun Peaking(cam: Camera) {
    var mask by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(cam) {
        while (isActive) {
            delay(145)
            val view = cam.view ?: continue
            if (!view.isAvailable || view.width == 0 || view.height == 0) continue
            val width = 360
            val height = (width * view.height / view.width).coerceIn(80, 800)
            val frame = runCatching { view.getBitmap(width, height) }.getOrNull() ?: continue
            mask =
                withContext(Dispatchers.Default) {
                    val pixels = IntArray(width * height)
                    frame.getPixels(pixels, 0, width, 0, 0, width, height)
                    fun gray(i: Int) = (pixels[i] ushr 8) and 255
                    val edges = IntArray(pixels.size)
                    for (i in width + 1 until pixels.size - width - 1) {
                        val contrast =
                            abs(
                                4 * gray(i) -
                                    gray(i - 1) -
                                    gray(i + 1) -
                                    gray(i - width) -
                                    gray(i + width)
                            )
                        if (contrast > 90 && i % width in 1 until width - 1)
                            edges[i] = 0xc0ff3434.toInt()
                    }
                    android.graphics.Bitmap.createBitmap(
                            edges,
                            width,
                            height,
                            android.graphics.Bitmap.Config.ARGB_8888,
                        )
                        .asImageBitmap()
                }
        }
    }
    mask?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
}
