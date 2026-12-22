package io.github.solanachetis.explain.demo

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import io.github.solanachetis.explain.compose.ExplainGateHost
import io.github.solanachetis.explain.compose.rememberExplainGate

class MainActivity : ComponentActivity() {
    private val viewModel: DemoViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Opens the wallet app. It has to be created here, before the activity starts.
        val sender = ActivityResultSender(this)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    DemoScreen(viewModel, sender, screenIsAlive = { !isDestroyed })
                }
            }
        }
    }
}

@Composable
private fun DemoScreen(viewModel: DemoViewModel, sender: ActivityResultSender, screenIsAlive: () -> Boolean) {
    val state by viewModel.state.collectAsState()
    // The two lines a dapp needs: the gate, and the host that shows its sheet.
    val gate = rememberExplainGate(rpcUrl = state.server.rpcUrl)
    ExplainGateHost(gate)

    Column(Modifier.safeDrawingPadding()) {
        Column(
            modifier = Modifier.weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Heading(R.string.first_line)
            Text(stringResource(R.string.intro))

            HorizontalDivider()
            Heading(R.string.wallet_title)
            Text(stringResource(R.string.wallet_note))
            val wallet = state.wallet
            Text(
                if (wallet == null) {
                    stringResource(R.string.not_connected)
                } else {
                    stringResource(R.string.connected, shortened(wallet.base58()))
                },
            )
            Button(onClick = { viewModel.connect(sender) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.connect))
            }
            Button(
                onClick = { viewModel.sendToSelf(gate, sender, screenIsAlive) },
                enabled = !state.busy && wallet != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.send_to_self))
            }

            HorizontalDivider()
            Heading(R.string.examples_title)
            Text(stringResource(R.string.examples_note))
            for (example in Example.entries) {
                OutlinedButton(
                    onClick = { viewModel.openExample(example, gate, sender) },
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(example.label))
                }
            }

            HorizontalDivider()
            Heading(R.string.server_title)
            Text(stringResource(R.string.server_note))
            Column(Modifier.selectableGroup()) {
                for (server in Server.entries) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                            selected = state.server == server,
                            enabled = !state.busy,
                            role = Role.RadioButton,
                            onClick = { viewModel.choose(server) },
                        ),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = state.server == server, onClick = null, enabled = !state.busy)
                        Text(stringResource(server.label))
                    }
                }
            }
        }

        // The last message stays at the bottom of the screen, wherever the list is scrolled.
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.notice?.let { notice ->
            Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                    Text(
                        stringResource(notice.text, notice.detail),
                        modifier = Modifier
                            .heightIn(max = 160.dp)
                            .verticalScroll(rememberScrollState())
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    notice.signature?.let { CopySignatureButton(it) }
                }
            }
        }
    }
}

/** The sentences only show the first and last characters: an explorer needs the whole signature. */
@Composable
private fun CopySignatureButton(signature: String) {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    TextButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("signature", signature)) }) {
        Text(stringResource(R.string.copy_signature))
    }
}

@Composable
private fun Heading(text: Int) {
    val style = MaterialTheme.typography.titleMedium
    Text(stringResource(text), style = style, modifier = Modifier.semantics { heading() })
}
