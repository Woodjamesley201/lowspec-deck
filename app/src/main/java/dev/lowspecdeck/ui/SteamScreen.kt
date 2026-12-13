package dev.lowspecdeck.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lowspecdeck.runtime.StackAssets
import dev.lowspecdeck.stack.StackController
import dev.lowspecdeck.stack.StackPhase
import dev.lowspecdeck.steam.InstalledGame
import dev.lowspecdeck.steam.SteamCmdProtocol
import dev.lowspecdeck.steam.SteamCmdStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SteamScreen(controller: StackController) {
    val s by controller.state.collectAsState()
    var showDisplay by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    if (showDisplay) {
        DisplayScreen(controller) { showDisplay = false }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Steam and Windows games", style = MaterialTheme.typography.titleMedium)
        Text(
            "Experimental. Runs Windows programs through Box64 and Wine in the Linux runtime with a software-rendered display. " +
                "It has not been tested on a physical device by the author. Expect slow graphics and some games not starting.",
            style = MaterialTheme.typography.bodySmall,
        )
        notice?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        s.activity?.let { Text(it) }

        when (s.phase) {
            StackPhase.NEEDS_RUNTIME -> Text("Install the Linux runtime on the Runtime tab first.")
            StackPhase.NOT_INSTALLED, StackPhase.FAILED -> {
                Text("Installs Box64, Wine 10.12 (WoW64), Steam downloads, X server packages and a Wine prefix: roughly 400 MB of downloads and 2 GB or more of storage.")
                s.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Button(onClick = controller::installStack) { Text(if (s.phase == StackPhase.FAILED) "Retry install" else "Install Windows stack") }
            }
            StackPhase.INSTALLING -> {
                Text(s.message)
                s.progress?.let { p ->
                    Text("${p.assetId}: ${p.stage.name.lowercase()}", style = MaterialTheme.typography.bodySmall)
                    val total = p.bytesTotal
                    if (total != null && total > 0) LinearProgressIndicator(progress = { (p.bytesDone.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } ?: LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Mono(s.log.takeLast(12).joinToString("\n"))
                OutlinedButton(onClick = controller::cancelInstall) { Text("Cancel") }
            }
            StackPhase.READY -> ReadyContent(controller, onShowDisplay = { showDisplay = true }, onNotice = { notice = it })
        }
    }
}

@Composable
private fun ReadyContent(controller: StackController, onShowDisplay: () -> Unit, onNotice: (String?) -> Unit) {
    val s by controller.state.collectAsState()
    val cmd by controller.steamCmd.ui.collectAsState()
    val scope = rememberCoroutineScope()
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") } // plain remember: never written to saved instance state
    var guard by remember { mutableStateOf("") }
    var appId by remember { mutableStateOf("") }
    var raw by remember { mutableStateOf("") }
    var pickFor by remember { mutableStateOf<InstalledGame?>(null) }

    val signedIn = cmd.status == SteamCmdStatus.LOGGED_IN || cmd.status == SteamCmdStatus.BUSY
    val working = cmd.status == SteamCmdStatus.STARTING || cmd.status == SteamCmdStatus.LOGGING_IN
    var showConsole by remember { mutableStateOf(false) }
    val saved = remember { controller.savedUser() }
    var useOther by remember { mutableStateOf(saved == null) }
    if (user.isEmpty() && saved != null && useOther) user = saved

    Text("Sign in to Steam", style = MaterialTheme.typography.titleSmall)
    if (signedIn) {
        Text("Signed in as ${cmd.user}", color = MaterialTheme.colorScheme.primary)
        OutlinedButton(onClick = { scope.launch { controller.steamCmd.stop() } }) { Text("Sign out") }
    } else {
        if (saved != null && !useOther) {
            Button(enabled = !working, modifier = Modifier.fillMaxWidth(), onClick = { controller.signIn(saved, null) }) { Text("Continue as $saved") }
            TextButton(onClick = { useOther = true }) { Text("Use a different account or password") }
        } else {
            OutlinedTextField(user, { user = it.trim() }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Steam account name") })
            OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Password") },
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Button(enabled = !working && SteamCmdProtocol.validUser(user) && SteamCmdProtocol.validPassword(password), modifier = Modifier.fillMaxWidth(), onClick = {
                controller.signIn(user, password); password = ""
            }) { Text("Sign in") }
            if (saved != null) TextButton(onClick = { useOther = false }) { Text("Back to $saved") }
        }
        if (working) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(if (cmd.status == SteamCmdStatus.STARTING) "Starting SteamCMD. The first start downloads Valve's updates and can take several minutes." else "Signing in...", style = MaterialTheme.typography.bodySmall)
        }
        if (cmd.status == SteamCmdStatus.NEEDS_MOBILE_CONFIRM) Text("Approve the sign-in in the Steam mobile app, or enter the code from it below.")
        if (cmd.status == SteamCmdStatus.LOGIN_FAILED) Text("Sign-in did not succeed. Check the name and password, then see Details.", color = MaterialTheme.colorScheme.error)
        Text("Your password goes only to Valve's steamcmd.exe. This app never stores it; only the account name is remembered.", style = MaterialTheme.typography.bodySmall)
    }
    if (cmd.status == SteamCmdStatus.NEEDS_GUARD_CODE) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Steam Guard code") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter the code from your Steam mobile app or email.")
                    OutlinedTextField(guard, { guard = it.trim().uppercase().take(10) }, singleLine = true, label = { Text("Code") })
                }
            },
            confirmButton = { TextButton(enabled = SteamCmdProtocol.validGuardCode(guard), onClick = { controller.steamCmd.submitGuardCode(guard); guard = "" }) { Text("Submit") } },
            dismissButton = { TextButton(onClick = { scope.launch { controller.steamCmd.stop() } }) { Text("Cancel") } },
        )
    }

    Text("Prefer a QR code?", style = MaterialTheme.typography.titleSmall)
    Text(
        "SteamCMD has no QR sign-in, and a QR sign-in done by this app could not be used by SteamCMD to download games. " +
            "The official Steam client does show a QR code on its own sign-in window: start it below, then scan the code on the display with the Steam mobile app. " +
            "It is heavy on 4 to 6 GB devices and may not start.",
        style = MaterialTheme.typography.bodySmall,
    )
    Button(onClick = { onNotice(null); controller.launchSteamClient { onNotice(it) }; onShowDisplay() }) { Text("Sign in with QR (Steam client)") }

    TextButton(onClick = { showConsole = !showConsole }) { Text(if (showConsole) "Hide details" else "Details") }
    if (showConsole) {
        SelectionContainer { Mono(cmd.console.takeLast(25).joinToString("\n")) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(raw, { raw = it }, Modifier.weight(1f), singleLine = true, label = { Text("SteamCMD command") })
            OutlinedButton(enabled = controller.steamCmd.isRunning && raw.isNotBlank(), onClick = { controller.steamCmd.raw(raw); raw = "" }) { Text("Send") }
        }
    }

    Text("Games", style = MaterialTheme.typography.titleSmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(appId, { appId = it.filter(Char::isDigit).take(10) }, Modifier.weight(1f), singleLine = true, label = { Text("Steam App ID") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        Button(enabled = cmd.status == SteamCmdStatus.LOGGED_IN && appId.isNotEmpty(), onClick = { controller.installGame(appId) }) { Text("Install") }
    }
    Text("Installing downloads the Windows build and needs a licence on the signed-in account. Progress shows in the console. Tap Refresh when it finishes.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = controller::refresh) { Text("Refresh list") }
    if (s.games.isEmpty()) Text("No games installed yet.", style = MaterialTheme.typography.bodySmall)
    for (g in s.games) {
        val launch = controller.library.loadLaunch(g)
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text("${g.name} (${g.appId})${if (!g.fullyInstalled) "  - not fully installed" else ""}")
            Text(launch?.let { "Runs ${it.executable}" } ?: "Executable not chosen yet", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = launch != null, onClick = { onNotice(null); controller.launchGame(g, onError = { onNotice(it) }); onShowDisplay() }) { Text("Play") }
                OutlinedButton(enabled = cmd.status == SteamCmdStatus.LOGGED_IN, onClick = {
                    scope.launch {
                        val t = controller.detectLaunchTarget(g)
                        onNotice(if (t == null) "Could not read a Windows launch entry from Steam; choose the executable by hand." else null)
                        controller.refresh()
                    }
                }) { Text("Detect") }
                OutlinedButton(onClick = { pickFor = g }) { Text("Choose") }
            }
        }
    }

    Text("Steam client (optional, heavy)", style = MaterialTheme.typography.titleSmall)
    Text(
        "Runs the official Windows Steam client under Wine for the full sign-in, library and Steam Guard UI. It uses a lot of memory and may " +
            "not work on 4 to 6 GB devices. The flags below are community-reported and Steam ignores flags it does not accept; they are not a guarantee that browser processes are reduced.",
        style = MaterialTheme.typography.bodySmall,
    )
    OutlinedTextField(s.steamClientArgs, controller::setSteamClientArgs, Modifier.fillMaxWidth(), label = { Text("Steam launch flags") })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { onNotice(null); controller.launchSteamClient { onNotice(it) }; onShowDisplay() }) { Text(if (s.steamClientInstalled) "Start Steam client" else "Install and start") }
        OutlinedButton(onClick = onShowDisplay) { Text("Show display") }
    }
    OutlinedButton(onClick = controller::stopEverything) { Text("Stop everything") }

    pickFor?.let { g ->
        var options by remember(g) { mutableStateOf<List<String>?>(null) }
        androidx.compose.runtime.LaunchedEffect(g) { options = withContext(Dispatchers.IO) { controller.library.candidateExecutables(g) } }
        AlertDialog(
            onDismissRequest = { pickFor = null },
            confirmButton = { TextButton(onClick = { pickFor = null }) { Text("Cancel") } },
            title = { Text("Choose executable") },
            text = {
                Column(Modifier.padding(top = 4.dp)) {
                    val o = options
                    if (o == null) Text("Searching...") else if (o.isEmpty()) Text("No .exe files found.")
                    else for (rel in o.take(12)) TextButton(onClick = { controller.saveManualTarget(g, rel); pickFor = null; controller.refresh() }) { Text(rel) }
                }
            },
        )
    }
}

@Composable
private fun Mono(text: String) {
    Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.fillMaxWidth())
}
