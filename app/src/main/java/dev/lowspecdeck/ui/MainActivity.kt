package dev.lowspecdeck.ui

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lowspecdeck.config.DeviceClassifier
import dev.lowspecdeck.config.LowSpecConfigGenerator
import dev.lowspecdeck.hardware.AndroidHardwareSource
import dev.lowspecdeck.hardware.HardwareProfiler
import dev.lowspecdeck.model.BackendVersions
import dev.lowspecdeck.model.ConfigRequest
import dev.lowspecdeck.model.DeviceClassification
import dev.lowspecdeck.model.GeneratedConfig
import dev.lowspecdeck.model.HardwareProfile
import dev.lowspecdeck.model.PerformancePreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "LowSpecDeck"

/** Phase 1 screen: shows what was detected and what would be generated. No game launching yet. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    val runtime = (application as dev.lowspecdeck.LowSpecApp).runtime
                    var tab by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(0) }
                    Column(Modifier.fillMaxSize().statusBarsPadding()) {
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = tab == 0, onClick = { tab = 0 }, label = { Text("Runtime") })
                            FilterChip(selected = tab == 1, onClick = { tab = 1 }, label = { Text("Steam") })
                            FilterChip(selected = tab == 2, onClick = { tab = 2 }, label = { Text("Hardware") })
                        }
                        when (tab) {
                            0 -> Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) { RuntimeScreen(runtime) }
                            1 -> {
                                val stack = (application as dev.lowspecdeck.LowSpecApp).stack
                                LaunchedEffect(tab) { stack.refresh() }
                                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) { SteamScreen(stack) }
                            }
                            else -> ProfileScreen()
                        }
                    }
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Log.i(TAG, "onTrimMemory level=$level") // Application.onTrimMemory forwards to the runtime controller
    }
}

private data class Snapshot(val profile: HardwareProfile, val classification: DeviceClassification)

@Composable
private fun ProfileScreen() {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var snapshot by remember { mutableStateOf<Snapshot?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var preset by remember { mutableStateOf<PerformancePreset?>(null) }

    LaunchedEffect(reload) {
        snapshot = null
        error = null
        try {
            // EGL and file reads must stay off the main thread.
            snapshot = withContext(Dispatchers.Default) {
                val profile = HardwareProfiler(AndroidHardwareSource(context)).profile()
                Snapshot(profile, DeviceClassifier.classify(profile))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Hardware profiling failed", e)
            error = "Profiling failed: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Hardware (Phase 1)", style = MaterialTheme.typography.headlineSmall)
        Text("Hardware detection and configuration preview. Generated for assumed upstream versions " +
            "(Box64 ${BackendVersions.VERIFIED_AGAINST.box64}, FEX ${BackendVersions.VERIFIED_AGAINST.fexEmu}, " +
            "DXVK ${BackendVersions.VERIFIED_AGAINST.dxvk}); nothing is installed yet.",
            style = MaterialTheme.typography.bodySmall)
        Button(onClick = { reload++ }) { Text("Re-run detection") }

        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val s = snapshot
        if (s == null && error == null) Text("Detecting hardware...")
        if (s != null) {
            Text("Preset", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (p in PerformancePreset.values()) {
                    FilterChip(selected = preset == p, onClick = { preset = if (preset == p) null else p }, label = { Text(p.name.lowercase()) })
                }
            }
            val config = LowSpecConfigGenerator().generate(
                ConfigRequest(s.profile, s.classification, preset, BackendVersions.VERIFIED_AGAINST),
            )
            Mono(ReportFormatter.profileReport(s.profile, s.classification))
            Mono(ReportFormatter.configReport(config))
        }
    }
}

@Composable
private fun Mono(text: String) {
    Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.fillMaxWidth())
}
