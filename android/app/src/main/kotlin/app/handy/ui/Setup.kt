package app.handy.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.handy.HandyApp
import app.handy.R
import app.handy.overlay.HandyAccessibilityService

/** The two switches Handy needs. Used by onboarding, and by General until both are on. */
@Composable
fun PermissionRows(onState: (ready: Boolean) -> Unit = {}) {
    val context = LocalContext.current
    var checks by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        checks++
        onPauseOrDispose {}
    }
    val mic = remember(checks) { hasMic(context) }
    val access by HandyAccessibilityService.connected.collectAsStateWithLifecycle()
    SideEffect { onState(mic && access) }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        checks++
        // Denied twice: Android no longer asks, so only its own settings can change it.
        if (!granted && !(context as androidx.activity.ComponentActivity).shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) openAppInfo(context)
    }
    var explain by rememberSaveable { mutableStateOf(false) }
    var visited by rememberSaveable { mutableStateOf(false) }

    Group {
        SettingRow(stringResource(R.string.setup_mic), body = stringResource(R.string.setup_mic_body)) {
            if (mic) OnMark() else HandyButton(stringResource(R.string.setup_allow)) { ask.launch(Manifest.permission.RECORD_AUDIO) }
        }
        Divider()
        SettingRow(stringResource(R.string.setup_access), body = stringResource(R.string.setup_access_body)) {
            if (access) OnMark() else HandyButton(stringResource(R.string.setup_turn_on)) { explain = true }
        }
        // Only after a failed attempt.
        if (visited && !access) {
            Divider()
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.setup_restricted), style = Type.small, color = colors.ink2)
                HandyButton(stringResource(R.string.setup_app_info), style = ButtonStyle.SECONDARY) { openAppInfo(context) }
            }
        }
    }

    if (explain) {
        AlertDialog(
            onDismissRequest = { explain = false },
            title = { Text(stringResource(R.string.access_explain_title), style = Type.heading) },
            text = { Text(stringResource(R.string.access_explain_body), style = Type.body, color = colors.ink2, modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                HandyButton(stringResource(R.string.access_explain_continue)) {
                    explain = false
                    visited = true
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            },
            dismissButton = { TextButton(onClick = { explain = false }) { Text(stringResource(R.string.cancel), style = Type.label, color = colors.ink2) } },
            shape = RoundedCornerShape(16.dp),
        )
    }
}

fun hasMic(context: Context) = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun openAppInfo(context: Context) =
    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))

@Composable
private fun OnMark() = Row(verticalAlignment = Alignment.CenterVertically) {
    Icon(Icons.Rounded.CheckCircle, null, Modifier.size(18.dp), tint = colors.moss)
    Text(stringResource(R.string.setup_on), style = Type.label, color = colors.moss, modifier = Modifier.padding(start = 6.dp))
}

@Composable
fun Onboarding(app: HandyApp) {
    var ready by remember { mutableStateOf(false) }
    val finish = { app.settings.update { it.copy(onboardingCompleted = true) } }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
    ) {
        Column(Modifier.widthIn(max = 480.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Image(painterResource(R.drawable.mascot), null, Modifier.size(132.dp))
            Text(stringResource(R.string.setup_title), style = Type.title, color = colors.text, textAlign = TextAlign.Center)
            Text(stringResource(R.string.setup_body), style = Type.body, color = colors.ink2, textAlign = TextAlign.Center)
            Gap(8)
            PermissionRows { ready = it }
            Gap(4)
            HandyButton(
                stringResource(if (ready) R.string.setup_start else R.string.setup_later), Modifier.fillMaxWidth(),
                style = if (ready) ButtonStyle.PRIMARY else ButtonStyle.GHOST, onClick = finish,
            )
        }
    }
}
