package app.handy.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Password
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.handy.BuildConfig
import app.handy.R
import app.handy.core.InsertMethod
import app.handy.core.Retention
import app.handy.core.ThemeMode
import app.handy.core.UnloadTimeout
import app.handy.engine.GpuState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Composable
fun AdvancedScreen(ui: Ui) {
    val settings by ui.app.settings.flow.collectAsStateWithLifecycle()
    val update = ui.app.settings::update

    Group(stringResource(R.string.group_output)) {
        ChoiceRow(
            stringResource(R.string.insert_method), settings.insertMethod,
            listOf(
                InsertMethod.AUTO to stringResource(R.string.insert_auto),
                InsertMethod.PASTE to stringResource(R.string.insert_paste),
                InsertMethod.NONE to stringResource(R.string.insert_none),
            ),
            stringResource(R.string.insert_body),
        ) { value -> update { it.copy(insertMethod = value) } }
        Divider()
        ToggleRow(stringResource(R.string.copy_too), settings.copyToClipboard, stringResource(R.string.copy_too_body)) { value -> update { it.copy(copyToClipboard = value) } }
        Divider()
        ToggleRow(stringResource(R.string.smart_spacing), settings.smartSpacing, stringResource(R.string.smart_spacing_body)) { value -> update { it.copy(smartSpacing = value) } }
        Divider()
        ToggleRow(stringResource(R.string.trailing_space), settings.trailingSpace, stringResource(R.string.trailing_space_body)) { value -> update { it.copy(trailingSpace = value) } }
        Divider()
        ToggleRow(stringResource(R.string.auto_submit), settings.autoSubmit, stringResource(R.string.auto_submit_body)) { value -> update { it.copy(autoSubmit = value) } }
    }

    Group(stringResource(R.string.group_transcription)) {
        SettingRow(
            stringResource(R.string.custom_words), Modifier.clickable { ui.open(Page.WORDS) },
            settings.customWords.joinToString(", ").ifEmpty { stringResource(R.string.custom_words_body) },
        ) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.ink3) }
        Divider()
        ToggleRow(stringResource(R.string.filler_words), settings.fillerWordRemoval, stringResource(R.string.filler_words_body)) { value -> update { it.copy(fillerWordRemoval = value) } }
        Divider()
        ToggleRow(stringResource(R.string.vad), settings.vad, stringResource(R.string.vad_body)) { value -> update { it.copy(vad = value) } }
        Divider()
        val gpu by ui.app.engine.gpu.collectAsStateWithLifecycle()
        val body = when (gpu) {
            GpuState.MISSING -> R.string.gpu_missing
            GpuState.SLOW -> R.string.gpu_slow
            GpuState.FAILED -> R.string.gpu_failed
            GpuState.LATER -> R.string.gpu_later
            GpuState.UNKNOWN, GpuState.READY -> R.string.gpu_body
        }
        ToggleRow(
            stringResource(R.string.gpu), settings.gpu && gpu != GpuState.MISSING && gpu != GpuState.FAILED,
            stringResource(body), enabled = gpu != GpuState.MISSING,
        ) { value ->
            ui.app.scope.launch {
                if (value && gpu == GpuState.FAILED) ui.app.engine.retryGpu()
                update { it.copy(gpu = value) }
                if (value) ui.app.prepareGpu()
            }
        }
        Divider()
        ChoiceRow(
            stringResource(R.string.unload), settings.unloadTimeout,
            listOf(
                UnloadTimeout.IMMEDIATELY to stringResource(R.string.unload_now),
                UnloadTimeout.MIN2 to stringResource(R.string.unload_2),
                UnloadTimeout.MIN5 to stringResource(R.string.unload_5),
                UnloadTimeout.MIN15 to stringResource(R.string.unload_15),
                UnloadTimeout.NEVER to stringResource(R.string.unload_never),
            ),
        ) { value -> update { it.copy(unloadTimeout = value) } }
    }

    Group(stringResource(R.string.group_history)) {
        // The limit and the period are one question to the user.
        val limits = listOf(5, 20, 100)
        val options = listOf((Retention.OFF to 0) to stringResource(R.string.retention_off)) +
            limits.map { (Retention.LIMIT to it) to stringResource(R.string.retention_limit, it) } +
            listOf(
                (Retention.DAYS3 to 0) to stringResource(R.string.retention_3d),
                (Retention.WEEKS2 to 0) to stringResource(R.string.retention_2w),
                (Retention.MONTHS3 to 0) to stringResource(R.string.retention_3m),
                (Retention.FOREVER to 0) to stringResource(R.string.retention_forever),
            )
        val current = settings.retention to if (settings.retention == Retention.LIMIT) settings.historyLimit else 0
        ChoiceRow(stringResource(R.string.retention), current, options, stringResource(R.string.retention_body)) { (retention, limit) ->
            update { it.copy(retention = retention, historyLimit = if (retention == Retention.LIMIT) limit else it.historyLimit) }
            ui.app.scope.launch(Dispatchers.IO) { ui.app.history.prune(ui.app.settings.value) }
        }
        Divider()
        ToggleRow(
            stringResource(R.string.keep_audio), settings.keepAudio, stringResource(R.string.keep_audio_body), enabled = settings.retention != Retention.OFF,
        ) { value -> update { it.copy(keepAudio = value) } }
    }

    Group(stringResource(R.string.group_app)) {
        ChoiceRow(
            stringResource(R.string.theme), settings.theme,
            listOf(
                ThemeMode.SYSTEM to stringResource(R.string.theme_system),
                ThemeMode.LIGHT to stringResource(R.string.theme_light),
                ThemeMode.DARK to stringResource(R.string.theme_dark),
            ),
        ) { value -> update { it.copy(theme = value) } }
    }
}

@Composable
fun AboutScreen(ui: Ui) {
    val context = LocalContext.current
    // Asked of Android rather than claimed: a modified build would show up here.
    val online = remember { context.checkSelfPermission(Manifest.permission.INTERNET) == PackageManager.PERMISSION_GRANTED }

    Group(stringResource(R.string.about_private)) {
        if (online) Fact(Icons.Rounded.Warning, R.string.about_has_internet, R.string.about_has_internet_body, colors.error)
        else Fact(Icons.Rounded.WifiOff, R.string.about_no_internet, R.string.about_no_internet_body)
        Divider()
        Fact(Icons.Rounded.MicOff, R.string.about_audio, R.string.about_audio_body)
        Divider()
        Fact(Icons.Rounded.CloudOff, R.string.about_backup, R.string.about_backup_body)
        Divider()
        Fact(Icons.Rounded.Password, R.string.about_passwords, R.string.about_passwords_body)
    }
    Group(stringResource(R.string.nav_about)) {
        SettingRow(stringResource(R.string.about_version), body = stringResource(R.string.about_source)) { Text(BuildConfig.VERSION_NAME, style = Type.small, color = colors.ink2) }
        Divider()
        SettingRow(stringResource(R.string.about_engine)) { Text("transcribe.cpp ${BuildConfig.ENGINE_VERSION}", style = Type.small, color = colors.ink2) }
        Divider()
        SettingRow(stringResource(R.string.about_licenses), body = stringResource(R.string.about_licenses_body))
    }
}

@Composable
private fun Fact(icon: ImageVector, title: Int, body: Int, tint: Color = colors.moss) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = tint)
        SettingRow(stringResource(title), body = stringResource(body))
    }
}
