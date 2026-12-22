package app.handy.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.handy.R
import app.handy.audio.Recorder
import app.handy.bench.BenchResult
import app.handy.core.Languages
import app.handy.core.SAMPLE_RATE
import app.handy.core.Settings
import app.handy.core.Wav
import app.handy.dictation.DictationState
import app.handy.dictation.Notice
import app.handy.models.ImportResult
import app.handy.engine.SpeechEngine
import app.handy.models.SpeechModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun ModelsScreen(ui: Ui) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val store = ui.app.models
    val models by store.models.collectAsStateWithLifecycle()
    val settings by ui.app.settings.flow.collectAsStateWithLifecycle()
    val progress by store.importProgress.collectAsStateWithLifecycle()
    val dictation by ui.app.dictation.state.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf<SpeechModel?>(null) }

    val pick = rememberLauncherForActivityResult(OpenDownload) { uri: Uri? ->
        if (uri != null) ui.app.scope.launch { importModel(ui, context, uri) }
    }

    Group(stringResource(R.string.models_yours)) {
        models.filter(SpeechModel::installed).forEachIndexed { index, model ->
            if (index > 0) Divider()
            val selected = model.id == settings.selectedModel
            ModelRow(
                model, settings,
                Modifier.selectable(selected, enabled = dictation == DictationState.Idle, role = Role.RadioButton) {
                    ui.app.settings.update { it.copy(selectedModel = model.id) }
                },
                lead = { RadioMark(selected) },
            ) {
                if (model.bundled) Tag(stringResource(R.string.models_builtin))
                else SmallIcon(Icons.Rounded.DeleteOutline, stringResource(R.string.models_delete, model.name), enabled = dictation == DictationState.Idle) { deleting = model }
            }
        }
    }

    HandyButton(stringResource(R.string.models_benchmark), Modifier.fillMaxWidth(), ButtonStyle.SECONDARY, icon = Icons.Rounded.Speed) { ui.open(Page.BENCHMARK) }

    Group(stringResource(R.string.models_more)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.models_more_body), style = Type.small, color = colors.ink2)
            val percent = progress
            if (percent != null) {
                Text(stringResource(R.string.models_importing, (percent * 100).roundToInt()), style = Type.small, color = colors.text)
                LinearProgressIndicator({ percent }, Modifier.fillMaxWidth(), color = colors.accent, trackColor = colors.line)
            } else {
                HandyButton(stringResource(R.string.models_import), Modifier.fillMaxWidth(), icon = Icons.Rounded.FileOpen) { pick.launch(arrayOf("*/*")) }
            }
        }
        for (model in models.filterNot(SpeechModel::installed)) {
            Divider()
            ModelRow(model, settings) {
                HandyButton(stringResource(R.string.models_get), style = ButtonStyle.SECONDARY) {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, model.catalog!!.url.toUri()))
                    } catch (_: ActivityNotFoundException) {
                        ui.say(resources.getString(R.string.models_no_browser))
                    }
                }
            }
        }
    }

    deleting?.let { model ->
        AskDialog(stringResource(R.string.models_delete_ask, model.name, Formatter.formatShortFileSize(context, model.size)), stringResource(R.string.delete), { deleting = null }) {
            ui.app.scope.launch {
                ui.app.engine.unload()
                store.delete(model.id)
                if (settings.selectedModel == model.id) {
                    val next = store.defaultModel ?: store.models.value.find(SpeechModel::installed)?.id.orEmpty()
                    ui.app.settings.update { it.copy(selectedModel = next) }
                }
            }
        }
    }
}

/** Opens the file picker where browsers put downloads. */
private object OpenDownload : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent = super.createIntent(context, input).putExtra(
        DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"),
    )
}

private suspend fun importModel(ui: Ui, context: Context, uri: Uri) {
    val result = ui.app.models.import(uri) { file -> runCatching { ui.app.engine.probe(file).isSpeechToText }.getOrDefault(false) }
    ui.say(
        when (result) {
            is ImportResult.Added -> {
                ui.app.settings.update { it.copy(selectedModel = result.id) }
                context.getString(R.string.models_added_hint, result.name)
            }
            ImportResult.NotAModel -> context.getString(R.string.models_not_model)
            ImportResult.NoSpace -> context.getString(R.string.models_no_space)
            ImportResult.Unreadable -> context.getString(R.string.models_unreadable)
        },
    )
}

@Composable
private fun ModelRow(model: SpeechModel, settings: Settings, modifier: Modifier = Modifier, lead: @Composable () -> Unit = {}, tail: @Composable () -> Unit) {
    val context = LocalContext.current
    Row(modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        lead()
        Column(Modifier.weight(1f).padding(start = if (model.installed) 14.dp else 0.dp, end = 10.dp)) {
            Text(model.name, style = Type.label, color = colors.text)
            val languages = model.catalog?.languages.orEmpty()
            val facts = listOfNotNull(
                Formatter.formatShortFileSize(context, model.size),
                when {
                    model.catalog == null -> stringResource(R.string.models_custom)
                    languages.size == 1 -> Languages.name(languages[0])
                    else -> stringResource(R.string.models_languages, languages.size)
                },
            )
            Text(facts.joinToString(" · "), style = Type.small, color = colors.ink3)
            model.catalog?.description?.takeIf(String::isNotEmpty)?.let { Text(it, style = Type.small, color = colors.ink2, modifier = Modifier.padding(top = 2.dp)) }
            val missing = settings.preferredLanguages.filterNot(languages::contains)
            if (model.catalog != null && missing.isNotEmpty()) {
                Text(stringResource(R.string.models_not_your_language, missing.joinToString(", ", transform = Languages::name)), style = Type.small, color = colors.error, modifier = Modifier.padding(top = 2.dp))
            }
        }
        tail()
    }
}

@Composable
fun BenchmarkPage(ui: Ui) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val models by ui.app.models.models.collectAsStateWithLifecycle()
    val settings by ui.app.settings.flow.collectAsStateWithLifecycle()
    val dictation by ui.app.dictation.state.collectAsStateWithLifecycle()
    val installed = models.filter(SpeechModel::installed)

    var ownVoice by remember { mutableStateOf(false) }
    var recorded by remember { mutableStateOf<ShortArray?>(null) }
    var reference by remember { mutableStateOf(TextFieldValue()) }
    val picked = remember { mutableStateListOf<String>().apply { addAll(installed.map(SpeechModel::id)) } }
    val results = remember { mutableStateListOf<BenchResult>() }
    var running by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    val recorder = remember { Recorder() }
    var recording by remember { mutableStateOf(false) }
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(recording) {
        while (recording) {
            seconds = recorder.size / SAMPLE_RATE
            delay(200)
        }
    }
    val view = LocalView.current
    DisposableEffect(running != null) {
        view.keepScreenOn = running != null
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(Unit) {
        onDispose {
            recorder.stop()
            if (job?.isActive == true) {
                job?.cancel()
                ui.app.engine.abort()
            }
        }
    }

    fun record() {
        if (recording) {
            recorder.stop()
            recorded = recorder.samples(0)
            recorder.clear()
            recording = false
            return
        }
        if (!hasMic(context)) return ui.say(resources.getString(Notice.MIC_PERMISSION.text))
        runCatching(recorder::start).onSuccess {
            seconds = 0
            recording = true
        }.onFailure { ui.say(resources.getString(Notice.MIC_UNAVAILABLE.text)) }
    }

    fun run() {
        val audio = if (ownVoice) recorded ?: return else Wav.read(resources.openRawResource(R.raw.sample_en))
        results.clear()
        // The sample is English whatever the user speaks.
        val current = if (ownVoice) settings else settings.copy(preferredLanguages = listOf("en"), translateToEnglish = false)
        job = scope.launch {
            try {
                ui.app.benchmark.run(
                    installed.filter { it.id in picked }, audio, if (ownVoice) reference.text else SpeechEngine.SAMPLE_TEXT, current,
                    onStart = { running = it.name }, onResult = { results += it },
                )
            } finally {
                running = null
            }
        }
    }

    Column(
        Modifier.verticalScroll(rememberScrollState()).widthIn(max = 640.dp).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Group(stringResource(R.string.bench_recording)) {
            for (own in listOf(false, true)) {
                if (own) Divider()
                Row(
                    Modifier.fillMaxWidth().selectable(ownVoice == own, enabled = running == null && !recording, role = Role.RadioButton) { ownVoice = own }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioMark(ownVoice == own)
                    Text(stringResource(if (own) R.string.bench_yours else R.string.bench_sample), style = Type.label, color = colors.text, modifier = Modifier.padding(start = 14.dp))
                }
            }
            if (ownVoice) {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        recorded?.takeIf { !recording }?.let { stringResource(R.string.bench_recorded, clock(it.size / SAMPLE_RATE)) } ?: stringResource(R.string.bench_record_hint),
                        style = Type.small, color = colors.ink2,
                    )
                    HandyButton(
                        when {
                            recording -> stringResource(R.string.bench_record_stop, clock(seconds))
                            recorded != null -> stringResource(R.string.bench_record_again)
                            else -> stringResource(R.string.bench_record)
                        },
                        style = ButtonStyle.SECONDARY, enabled = running == null && dictation == DictationState.Idle,
                        icon = if (recording) Icons.Rounded.Stop else Icons.Rounded.Mic, onClick = ::record,
                    )
                    Field(
                        reference, { reference = it }, stringResource(R.string.bench_reference),
                        Modifier.fillMaxWidth().border(1.dp, colors.line, RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 12.dp).heightIn(min = 44.dp),
                        singleLine = false,
                    )
                }
            }
        }
        Group(stringResource(R.string.bench_models)) {
            installed.forEachIndexed { index, model ->
                if (index > 0) Divider()
                val on = model.id in picked
                Row(
                    Modifier.fillMaxWidth().toggleable(on, enabled = running == null, role = Role.Checkbox) { if (it) picked += model.id else picked -= model.id }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(on, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = colors.accent, uncheckedColor = colors.lineStrong, checkmarkColor = Color.White))
                    Text(model.name, style = Type.label, color = colors.text, modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
                    Text(Formatter.formatShortFileSize(context, model.size), style = Type.small, color = colors.ink3)
                }
            }
        }
        HandyButton(
            running?.let { stringResource(R.string.bench_running, it) } ?: stringResource(R.string.bench_run), Modifier.fillMaxWidth(),
            enabled = running == null && !recording && picked.isNotEmpty() && (!ownVoice || recorded != null) && dictation == DictationState.Idle,
            icon = Icons.Rounded.Speed, onClick = ::run,
        )
        if (results.isNotEmpty()) {
            Group(stringResource(R.string.bench_results)) {
                val fastest = results.filterNot(BenchResult::failed).minOfOrNull(BenchResult::transcribeMs)
                results.forEachIndexed { index, result ->
                    if (index > 0) Divider()
                    ResultRow(result, result.transcribeMs == fastest, result.modelId == settings.selectedModel && (result.gpu ?: settings.gpu) == settings.gpu) {
                        ui.app.settings.update { it.copy(selectedModel = result.modelId, gpu = result.gpu ?: it.gpu) }
                    }
                }
            }
        }
    }
}

private fun clock(seconds: Int) = "%d:%02d".format(seconds / 60, seconds % 60)

@Composable
private fun ResultRow(result: BenchResult, fastest: Boolean, inUse: Boolean, onUse: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val place = result.gpu?.let { stringResource(if (it) R.string.bench_gpu else R.string.bench_cpu) }
        Text(listOfNotNull(result.name, place).joinToString(" · "), style = Type.label, color = colors.text)
        if (result.failed) {
            Text(stringResource(R.string.bench_failed), style = Type.small, color = colors.error)
            return@Column
        }
        Row(Modifier.fillMaxWidth()) {
            Stat(stringResource(R.string.bench_time, "%.2f".format(result.transcribeMs / 1000f)), stringResource(R.string.bench_time_label), Modifier.weight(1f), if (fastest) colors.moss else colors.text)
            Stat(stringResource(R.string.bench_speed, "%.1f".format(result.timesRealTime)), stringResource(R.string.bench_speed_label), Modifier.weight(1f))
            if (result.errorRate != null) {
                Stat(stringResource(R.string.bench_mistakes, (result.errorRate * 100).roundToInt()), stringResource(R.string.bench_mistakes_label), Modifier.weight(1f), if (result.errorRate == 0f) colors.moss else colors.text)
            }
            Stat(stringResource(R.string.bench_time, "%.1f".format(result.loadMs / 1000f)), stringResource(R.string.bench_load_label), Modifier.weight(1f))
            Stat(stringResource(R.string.bench_memory, result.memoryMb), stringResource(R.string.bench_memory_label), Modifier.weight(1.1f))
        }
        Text(
            result.text.ifEmpty { stringResource(R.string.bench_nothing) }, style = Type.small, color = colors.ink2,
            modifier = Modifier.fillMaxWidth().background(colors.wash, RoundedCornerShape(8.dp)).padding(10.dp),
        )
        if (inUse) Text(stringResource(R.string.bench_in_use), style = Type.small, color = colors.moss)
        else HandyButton(stringResource(R.string.bench_use), style = ButtonStyle.SECONDARY, onClick = onUse)
    }
}

@Composable
private fun Stat(value: String, label: String, modifier: Modifier, tint: Color = colors.text) = Column(modifier) {
    Text(value, style = Type.label, color = tint, maxLines = 1)
    Text(label, style = Type.group.copy(letterSpacing = androidx.compose.ui.unit.TextUnit.Unspecified), color = colors.ink3, maxLines = 1)
}
