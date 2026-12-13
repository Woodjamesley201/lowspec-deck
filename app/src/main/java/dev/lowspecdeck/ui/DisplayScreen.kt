package dev.lowspecdeck.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.lowspecdeck.display.XdotoolCommands
import dev.lowspecdeck.display.XwdFramebuffer
import dev.lowspecdeck.stack.StackController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Shows the guest's Xvfb screen (software rendered) and turns touches into xdotool input:
 * tap = left click, long press = right click, double tap = double click, drag = press-move-release.
 * Frames are read at about 10 per second from the mapped framebuffer file; this is a deliberate low-CPU choice.
 */
@Composable
fun DisplayScreen(controller: StackController, onClose: () -> Unit) {
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("Waiting for the display...") }
    var typed by remember { mutableStateOf("") }
    var srcSize by remember { mutableStateOf(IntSize(1, 1)) }
    val stackState by controller.state.collectAsState()
    val log by controller.log.collectAsState()
    var showLog by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        val fb = XwdFramebuffer(controller.displayServer().framebufferFile)
        try {
            var pixels = IntArray(0)
            while (isActive) {
                if (fb.header == null) {
                    try {
                        val h = withContext(Dispatchers.IO) { fb.open() }
                        pixels = IntArray(h.width * h.height)
                        bitmap = Bitmap.createBitmap(h.width, h.height, Bitmap.Config.ARGB_8888)
                        srcSize = IntSize(h.width, h.height)
                        status = "${h.width}x${h.height} software display"
                    } catch (e: Exception) { status = "Display not ready: ${e.message}"; delay(1000); continue }
                }
                val h = fb.header!!
                withContext(Dispatchers.IO) { fb.readFrame(pixels) }
                bitmap?.setPixels(pixels, 0, h.width, 0, 0, h.width, h.height)
                tick++
                delay(100)
            }
        } finally { fb.close() }
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            var last = remember { longArrayOf(0L) }
            fun map(o: Offset, size: IntSize): Pair<Int, Int> {
                val scale = minOf(size.width.toFloat() / srcSize.width, size.height.toFloat() / srcSize.height)
                val ox = (size.width - srcSize.width * scale) / 2f; val oy = (size.height - srcSize.height * scale) / 2f
                return ((o.x - ox) / scale).toInt().coerceIn(0, srcSize.width - 1) to ((o.y - oy) / scale).toInt().coerceIn(0, srcSize.height - 1)
            }
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(srcSize) {
                        detectTapGestures(
                            onTap = { o -> val (x, y) = map(o, size); controller.send(XdotoolCommands.move(x, y)); controller.send(XdotoolCommands.click(1)) },
                            onDoubleTap = { o -> val (x, y) = map(o, size); controller.send(XdotoolCommands.move(x, y)); controller.send(XdotoolCommands.click(1, 2)) },
                            onLongPress = { o -> val (x, y) = map(o, size); controller.send(XdotoolCommands.move(x, y)); controller.send(XdotoolCommands.click(3)) },
                        )
                    }
                    .pointerInput(srcSize) {
                        detectDragGestures(
                            onDragStart = { o -> val (x, y) = map(o, size); controller.send(XdotoolCommands.move(x, y)); controller.send(XdotoolCommands.mouseDown(1)) },
                            onDrag = { change, _ ->
                                val now = System.nanoTime()
                                if (now - last[0] > 60_000_000L) { last[0] = now; val (x, y) = map(change.position, size); controller.send(XdotoolCommands.move(x, y)) }
                            },
                            onDragEnd = { controller.send(XdotoolCommands.mouseUp(1)) },
                            onDragCancel = { controller.send(XdotoolCommands.mouseUp(1)) },
                        )
                    },
            ) {
                @Suppress("UNUSED_EXPRESSION") tick // read so the canvas redraws when a new frame was written
                val bmp = bitmap ?: return@Canvas
                val scale = minOf(size.width / bmp.width, size.height / bmp.height)
                val w = (bmp.width * scale).toInt(); val h = (bmp.height * scale).toInt()
                drawImage(bmp.asImageBitmap(), dstOffset = IntOffset(((size.width - w) / 2).toInt(), ((size.height - h) / 2).toInt()), dstSize = IntSize(w, h))
            }
        }
        stackState.activity?.let { Text(it, color = Color.White, modifier = Modifier.padding(horizontal = 8.dp)) }
        Text("$status. A black screen means nothing has drawn yet: the program may still be installing or starting, or it may have failed. See the log.", color = Color.LightGray, modifier = Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
        if (showLog && log.isNotEmpty()) Text(log.takeLast(8).joinToString("\n"), color = Color.LightGray, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp))
        TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Hide log" else "Show log") }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((label, key) in listOf("Esc" to "Escape", "Enter" to "Return", "Tab" to "Tab", "Bksp" to "BackSpace", "Up" to "Up", "Down" to "Down", "Left" to "Left", "Right" to "Right", "Space" to "space")) {
                OutlinedButton(onClick = { controller.send(XdotoolCommands.key(key)) }) { Text(label) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(typed, { typed = it }, Modifier.weight(1f), singleLine = true, label = { Text("Type text") })
            Button(onClick = { controller.send(XdotoolCommands.type(typed)); typed = "" }) { Text("Send") }
            OutlinedButton(onClick = onClose) { Text("Close") }
        }
    }
}
