package app.handy.ui

import android.content.ClipData
import android.media.MediaPlayer
import android.text.format.DateUtils
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.handy.R
import app.handy.core.HistoryEntry
import app.handy.core.Languages
import app.handy.core.Retention
import app.handy.core.TextCleanup
import app.handy.core.Wav
import app.handy.dictation.DictationState
import app.handy.dictation.Notice
import app.handy.engine.Transcription
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun HistoryScreen(ui: Ui) {
    val history = ui.app.history
    val entries by history.entries.collectAsStateWithLifecycle()
    val settings by ui.app.settings.flow.collectAsStateWithLifecycle()
    val dictation by ui.app.dictation.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val failed = stringResource(R.string.notice_failed)

    var playing by remember { mutableStateOf<Long?>(null) }
    var retrying by remember { mutableStateOf<Long?>(null) }
    var clearing by remember { mutableStateOf(false) }
    val player = remember { MediaPlayer() }
    DisposableEffect(Unit) { onDispose(player::release) }

    fun play(entry: HistoryEntry) {
        player.reset()
        if (playing == entry.id) {
            playing = null
            return
        }
        val file = history.audioFile(entry) ?: return
        player.setDataSource(file.path)
        player.setOnCompletionListener { playing = null }
        player.prepare()
        player.start()
        playing = entry.id
    }

    fun retry(entry: HistoryEntry) {
        val file = history.audioFile(entry) ?: return
        retrying = entry.id
        // Outlives this screen: leaving History shouldn't throw the work away.
        ui.app.scope.launch {
            ui.app.engine.busy = true
            try {
                val audio = withContext(Dispatchers.IO) { Wav.read(file.inputStream()) }
                val current = ui.app.settings.value
                val result = Transcription(ui.app.engine, current).finish(audio)
                val text = TextCleanup.clean(result.text, result.language, current, result.wordsPrompted)
                if (text.isNotEmpty()) withContext(Dispatchers.IO) { history.updateText(entry.id, text, result.language) }
                else ui.app.dictation.notify(Notice.NO_SPEECH)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ui.say(failed)
            } finally {
                ui.app.engine.busy = false
                retrying = null
            }
        }
    }

    if (entries.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(40.dp), contentAlignment = Alignment.Center) {
            Text(
                stringResource(if (settings.retention == Retention.OFF) R.string.history_off else R.string.history_empty),
                style = Type.body, color = colors.ink2, textAlign = TextAlign.Center,
            )
        }
        return
    }
    LazyColumn(
        Modifier.widthIn(max = 640.dp).fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.nav_history).uppercase(), style = Type.group, color = colors.ink3, modifier = Modifier.weight(1f))
                TextButton(onClick = { clearing = true }) { Text(stringResource(R.string.history_clear), style = Type.small, color = colors.ink2) }
            }
        }
        items(entries, key = HistoryEntry::id) { entry ->
            Column(Modifier.animateItem().fillMaxWidth().border(1.dp, colors.line, RoundedCornerShape(12.dp)).padding(start = 16.dp, end = 6.dp, top = 12.dp, bottom = 2.dp)) {
                SelectionContainer(Modifier.padding(end = 10.dp)) {
                    Text(entry.text, style = Type.body, color = if (retrying == entry.id) colors.ink3 else colors.text)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val now = System.currentTimeMillis()
                    val time = if (now - entry.timestamp * 1000 < DateUtils.MINUTE_IN_MILLIS) stringResource(R.string.history_now)
                    else DateUtils.getRelativeTimeSpanString(entry.timestamp * 1000, now, DateUtils.MINUTE_IN_MILLIS).toString()
                    Text(
                        if (retrying == entry.id) stringResource(R.string.history_working) else listOfNotNull(time, entry.language?.let(Languages::name)).joinToString(" · "),
                        style = Type.small, color = colors.ink3, modifier = Modifier.weight(1f), maxLines = 1,
                    )
                    if (entry.fileName.isNotEmpty()) {
                        val on = playing == entry.id
                        SmallIcon(if (on) Icons.Rounded.Stop else Icons.Rounded.PlayArrow, stringResource(if (on) R.string.history_stop else R.string.history_play)) { play(entry) }
                        SmallIcon(Icons.Rounded.Refresh, stringResource(R.string.history_retry), enabled = retrying == null && dictation == DictationState.Idle) { retry(entry) }
                    }
                    SmallIcon(Icons.Rounded.ContentCopy, stringResource(R.string.history_copy)) {
                        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Handy", entry.text))) }
                    }
                    SmallIcon(
                        if (entry.saved) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                        stringResource(if (entry.saved) R.string.history_unsave else R.string.history_save), if (entry.saved) colors.accent else colors.ink3,
                    ) { scope.launch(Dispatchers.IO) { history.setSaved(entry.id, !entry.saved) } }
                    SmallIcon(Icons.Rounded.DeleteOutline, stringResource(R.string.delete)) { scope.launch(Dispatchers.IO) { history.delete(entry) } }
                }
            }
        }
    }
    if (clearing) {
        AskDialog(stringResource(R.string.history_clear_ask), stringResource(R.string.delete), { clearing = false }) {
            ui.app.scope.launch(Dispatchers.IO) { history.clear() }
        }
    }
}
