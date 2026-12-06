package org.nqmgaming.aneko.presentation.setting

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.nqmgaming.aneko.BuildConfig
import org.nqmgaming.aneko.R
import org.nqmgaming.aneko.core.update.TigerUpdater
import org.nqmgaming.aneko.core.util.extension.openUrl
import org.nqmgaming.aneko.presentation.setting.component.PreferenceContainer
import org.nqmgaming.aneko.presentation.setting.component.PreferenceItem

/** Tiger patch: "Check for updates" button (official app update -> re-patch -> install). */
@Composable
fun TigerUpdateSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<TigerUpdater.CheckResult?>(null) }
    var progress by remember { mutableStateOf<Float?>(null) }

    PreferenceContainer(title = R.string.tiger_section_title, modifier = modifier) {
        PreferenceItem(
            title = if (busy) "Checking…" else "Check for updates",
            summary = "This build: ${BuildConfig.VERSION_NAME} " +
                "(patched from official ${BuildConfig.UPSTREAM_VERSION}). " +
                "Checks the official ANeko, then installs the re-patched version.",
            icon = R.drawable.ic_github_mark,
            onClick = {
                if (!busy) {
                    busy = true
                    scope.launch {
                        runCatching { TigerUpdater.check() }
                            .onSuccess { result = it }
                            .onFailure {
                                Toast.makeText(context, it.message ?: "Update check failed", Toast.LENGTH_LONG).show()
                            }
                        busy = false
                    }
                }
            }
        )
    }

    val res = result ?: return
    val patched = res.patched

    fun close() {
        result = null
        progress = null
    }

    when {
        res.patchedUpdateAvailable && patched != null -> AlertDialog(
            onDismissRequest = { if (progress == null) close() },
            title = { Text("Update available") },
            text = {
                Column {
                    Text(
                        "${patched.versionName} is ready (official ANeko " +
                            "${res.officialVersion ?: "?"}, re-patched with no pet limit " +
                            "and custom pets). Your pets and settings stay."
                    )
                    progress?.let { p ->
                        Spacer(Modifier.height(16.dp))
                        if (p >= 0f) {
                            LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = progress == null,
                    onClick = {
                        if (!TigerUpdater.canInstall(context)) {
                            Toast.makeText(
                                context,
                                "Allow \"Install unknown apps\" for ANeko Tiger, then tap Update again.",
                                Toast.LENGTH_LONG
                            ).show()
                            TigerUpdater.openInstallPermissionSettings(context)
                        } else {
                        progress = -1f
                        scope.launch {
                            runCatching {
                                TigerUpdater.download(context, patched) { p -> progress = p }
                            }.onSuccess { apk ->
                                close()
                                TigerUpdater.install(context, apk)
                            }.onFailure {
                                progress = null
                                Toast.makeText(context, "Download failed: ${it.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                        }
                    }
                ) { Text("Update") }
            },
            dismissButton = {
                TextButton(enabled = progress == null, onClick = { close() }) { Text("Later") }
            }
        )

        res.officialAhead -> AlertDialog(
            onDismissRequest = { close() },
            title = { Text("Official update found") },
            text = {
                Text(
                    "Official ANeko ${res.officialVersion} is out (this build is patched from " +
                        "${BuildConfig.UPSTREAM_VERSION}). GitHub re-patches it automatically " +
                        "every 6 hours. Tap \"Re-patch now\", then \"Run workflow\", and check " +
                        "again in about 10 minutes."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    close()
                    context.openUrl(TigerUpdater.repatchUrl)
                }) { Text("Re-patch now") }
            },
            dismissButton = { TextButton(onClick = { close() }) { Text("OK") } }
        )

        else -> AlertDialog(
            onDismissRequest = { close() },
            title = { Text("Up to date") },
            text = {
                Text(
                    "You have the newest patched build (${BuildConfig.VERSION_NAME}). " +
                        "Latest official ANeko: ${res.officialVersion ?: "couldn't check"}.",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = { TextButton(onClick = { close() }) { Text("OK") } }
        )
    }
}
