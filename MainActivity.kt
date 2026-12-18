package de.kickrvoice

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private lateinit var trainer: TrainerController
    private lateinit var speaker: Speaker
    private lateinit var voice: VoiceListener

    private var heard by mutableStateOf("")
    private var voiceStatus by mutableStateOf("Aus")
    private var voiceOn by mutableStateOf(false)
    private var pendingAction: (() -> Unit)? = null

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result.values.all { it }) pendingAction?.invoke()
            else heard = "Berechtigungen fehlen – bitte in den App-Einstellungen erlauben"
            pendingAction = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        trainer = TrainerController(applicationContext)
        speaker = Speaker(applicationContext) { speaking -> voice.ignoreResults = speaking }
        voice = VoiceListener(this, onTexts = ::handleSpeech, onStatus = { voiceStatus = it })

        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    val s by trainer.state.collectAsState()
                    Screen(
                        s = s,
                        heard = heard,
                        voiceOn = voiceOn,
                        voiceStatus = voiceStatus,
                        onConnect = { withPermissions { trainer.connectToNearestTrainer() } },
                        onDisconnect = { trainer.disconnect() },
                        onVoice = { setVoice(it) },
                        onAdjust = { execute(Command.Adjust(it)) },
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        voice.stop()
        trainer.disconnect()
        speaker.shutdown()
        super.onDestroy()
    }

    // ---------- Berechtigungen ----------

    private fun requiredPermissions(): List<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) {
            list += Manifest.permission.BLUETOOTH_SCAN
            list += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            list += Manifest.permission.ACCESS_FINE_LOCATION
        }
        return list
    }

    private fun withPermissions(action: () -> Unit) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) action()
        else {
            pendingAction = action
            permLauncher.launch(missing.toTypedArray())
        }
    }

    // ---------- Sprache ----------

    private fun setVoice(on: Boolean) {
        if (on) withPermissions {
            voiceOn = true
            voice.start()
        } else {
            voiceOn = false
            voice.stop()
        }
    }

    private fun handleSpeech(candidates: List<String>) {
        for (text in candidates) {
            val cmd = CommandParser.parse(text) ?: continue
            heard = text
            execute(cmd)
            return
        }
        heard = "${candidates.first()} (kein Befehl)"
    }

    private fun execute(cmd: Command) {
        if (!trainer.state.value.connected) {
            speaker.speak("Nicht mit dem Trainer verbunden")
            return
        }
        when (cmd) {
            is Command.SetWatts -> trainer.setTargetWatts(cmd.watts)
            is Command.SetGrade -> trainer.setGrade(cmd.percent)
            is Command.Adjust -> trainer.adjust(cmd.steps)
            Command.Status -> {}
        }
        val s = trainer.state.value
        if (cmd is Command.Status) {
            val p = s.power?.let { "$it Watt" } ?: "keine Leistung"
            val c = s.cadence?.let { ", Trittfrequenz $it" } ?: ""
            speaker.speak("Aktuell $p$c. Ziel ${targetText(s)}")
        } else {
            speaker.speak(targetText(s))
        }
    }
}

@Composable
private fun Screen(
    s: TrainerState,
    heard: String,
    voiceOn: Boolean,
    voiceStatus: String,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onVoice: (Boolean) -> Unit,
    onAdjust: (Int) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("KICKR Voice", style = MaterialTheme.typography.headlineSmall)
        Text(s.status)
        if (s.message.isNotEmpty()) Text(s.message, color = MaterialTheme.colorScheme.error)

        Button(
            onClick = if (s.connected) onDisconnect else onConnect,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (s.connected) "Trennen" else "Mit Trainer verbinden") }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            Metric("Leistung (W)", s.power?.toString() ?: "–")
            Metric("Trittfrequenz (U/min)", s.cadence?.toString() ?: "–")
        }

        Text("Ziel: ${targetText(s)}", style = MaterialTheme.typography.titleLarge)

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { onAdjust(-1) }, enabled = s.connected, modifier = Modifier.weight(1f)) {
                Text("Weniger")
            }
            OutlinedButton(onClick = { onAdjust(1) }, enabled = s.connected, modifier = Modifier.weight(1f)) {
                Text("Mehr")
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = voiceOn, onCheckedChange = onVoice)
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Dauerhaft zuhören")
                Text(voiceStatus, style = MaterialTheme.typography.bodySmall)
            }
        }

        Text("Gehört: ${heard.ifEmpty { "–" }}")
        Text(
            "Beispiele: „200 Watt“, „Steigung 4 Prozent“, „minus 2 Prozent“, " +
                "„mehr“, „etwas weniger“, „viel härter“, „Status“",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun Metric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.displayMedium)
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}
