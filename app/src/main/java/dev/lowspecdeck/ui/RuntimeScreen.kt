package dev.lowspecdeck.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lowspecdeck.runtime.RuntimeController
import dev.lowspecdeck.runtime.RuntimePhase

@Composable
fun RuntimeScreen(controller: RuntimeController) {
    val s by controller.state.collectAsState()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Linux runtime", style = MaterialTheme.typography.titleMedium)
        Text(s.message)
        s.progressFraction?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
        if (s.phase == RuntimePhase.INSTALLING && s.progressFraction == null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (s.phase) {
                RuntimePhase.INSTALLING -> OutlinedButton(onClick = controller::cancelInstall) { Text("Cancel") }
                RuntimePhase.READY -> Button(onClick = controller::runSelfTest, enabled = !s.selfTestRunning) { Text("Run self-test") }
                RuntimePhase.CHECKING -> Unit
                else -> Button(onClick = controller::install) { Text(if (s.phase == RuntimePhase.FAILED) "Retry install" else "Install runtime") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = s.disableSeccompAcceleration, onCheckedChange = controller::setDisableSeccomp)
            Text("Disable PRoot seccomp acceleration (only if the self-test crashes; slower)", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(end = 8.dp))
        }
        if (s.selfTestRunning) Text("Starting guest...")
        s.selfTest?.let { t ->
            Text(if (t.passed) "Self-test passed" else "Self-test failed", color = if (t.passed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            Text(t.summary, style = MaterialTheme.typography.bodySmall)
            SelectionContainer {
                Text(t.output.joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
