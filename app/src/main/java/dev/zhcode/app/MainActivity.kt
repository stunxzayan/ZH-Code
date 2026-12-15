package dev.zhcode.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.zhcode.app.guard.GuardService
import dev.zhcode.app.lane.LaneClient
import dev.zhcode.app.lane.LaneStatus
import dev.zhcode.app.termux.TermuxRelay
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ZhHome()
                }
            }
        }
    }
}

@Composable
private fun ZhHome() {
    val context = LocalContext.current
    var lane by remember { mutableStateOf<LaneStatus?>(null) }
    var engineUp by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        while (true) {
            lane = LaneClient.laneStatus()
            engineUp = LaneClient.engineAnswers()
            delay(3000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("ZH Code", style = MaterialTheme.typography.headlineMedium)
        Text("Phone-only coding engine with a guarded egress lane.", style = MaterialTheme.typography.bodyMedium)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Status", style = MaterialTheme.typography.titleMedium)
                StatusRow("Termux lane :41988", if (lane?.ok == true) "up · ${lane?.mode}" else "down")
                StatusRow("Strict mode", if (lane?.strict == true) "on (fail closed)" else "off")
                StatusRow("Lane uptime", "${lane?.uptimeSeconds ?: 0}s · ${lane?.connections ?: 0} connections")
                StatusRow("Engine 127.0.0.1:4096", if (engineUp) "answering" else "not answering")
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Host relay", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Sends the bootstrap command to Termux. Termux must allow external " +
                        "commands (allow-external-apps=true).",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = {
                        val ok = TermuxRelay.startHost(context, password = "replace-with-device-token")
                        message = if (ok) "relay sent" else "relay refused - check Termux RUN_COMMAND permission"
                    }) { Text("Start host") }
                    OutlinedButton(onClick = {
                        termuxRelayStop()
                        message = "stop requested"
                    }) { Text("Pause lane") }
                }
                if (message.isNotEmpty()) {
                    Text(message, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Guard", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { GuardService.start(context) }) { Text("Start guard") }
                    OutlinedButton(onClick = { GuardService.stop(context) }) { Text("Stop guard") }
                }
                Text(
                    "The guard watches for provider usage limits. A free-tier limit is answered " +
                        "with at most two fresh /64 hops; account-wide limits pause until the next " +
                        "00:00 UTC reset instead of pretending an address change helped.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

private fun termuxRelayStop() {
    // Kept as a hook: pausing the lane is done from the host side so the app
    // never has to guess which process owns the tunnel.
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
    }
}
