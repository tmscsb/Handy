package app.handy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.handy.R
import app.handy.core.Activation
import app.handy.core.BubbleMode
import app.handy.core.Languages
import app.handy.core.SoundTheme
import app.handy.core.Spacing
import app.handy.dictation.DictationState
import app.handy.dictation.TextTarget
import app.handy.overlay.HandyAccessibilityService

@Composable
fun GeneralScreen(ui: Ui) {
    val settings by ui.app.settings.flow.collectAsStateWithLifecycle()
    val update = ui.app.settings::update
    val models by ui.app.models.models.collectAsStateWithLifecycle()
    val bubbleOn by HandyAccessibilityService.connected.collectAsStateWithLifecycle()

    if (!bubbleOn || !hasMic(LocalContext.current)) PermissionRows()
    TryIt(ui, bubbleOn && settings.bubbleMode != BubbleMode.NEVER)

    Group(stringResource(R.string.group_bubble)) {
        ChoiceRow(
            stringResource(R.string.activation), settings.activation,
            listOf(
                Activation.HOLD_OR_TOGGLE to stringResource(R.string.activation_auto),
                Activation.PUSH_TO_TALK to stringResource(R.string.activation_hold),
                Activation.TOGGLE to stringResource(R.string.activation_toggle),
            ),
            stringResource(
                when (settings.activation) {
                    Activation.HOLD_OR_TOGGLE -> R.string.activation_auto_body
                    Activation.PUSH_TO_TALK -> R.string.activation_hold_body
                    Activation.TOGGLE -> R.string.activation_toggle_body
                },
            ),
        ) { value -> update { it.copy(activation = value) } }
        Divider()
        ChoiceRow(
            stringResource(R.string.bubble_mode), settings.bubbleMode,
            listOf(
                BubbleMode.TEXT_FIELD to stringResource(R.string.bubble_mode_text_field),
                BubbleMode.KEYBOARD to stringResource(R.string.bubble_mode_keyboard),
                BubbleMode.ALWAYS to stringResource(R.string.bubble_mode_always),
                BubbleMode.NEVER to stringResource(R.string.bubble_mode_never),
            ),
        ) { value -> update { it.copy(bubbleMode = value) } }
    }

    Group(stringResource(R.string.group_languages)) {
        val languages = settings.preferredLanguages.joinToString(", ") { Languages.name(it) }.ifEmpty { stringResource(R.string.preferred_any) }
        SettingRow(stringResource(R.string.preferred_languages), Modifier.clickable { ui.open(Page.LANGUAGES) }, languages) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.ink3)
        }
        Divider()
        // A file of the user's own isn't in the catalog; the engine ignores the switch if it can't translate.
        val model = models.find { it.id == settings.selectedModel }
        val translates = model?.catalog?.translate ?: true
        ToggleRow(
            stringResource(R.string.translate), settings.translateToEnglish && translates,
            stringResource(if (translates) R.string.translate_body else R.string.translate_unavailable), enabled = translates,
        ) { value -> update { it.copy(translateToEnglish = value) } }
    }

    Group(stringResource(R.string.group_sound)) {
        ToggleRow(stringResource(R.string.haptics), settings.haptics, stringResource(R.string.haptics_body)) { value -> update { it.copy(haptics = value) } }
        Divider()
        ChoiceRow(
            stringResource(R.string.sound_theme), settings.soundTheme,
            listOf(
                SoundTheme.OFF to stringResource(R.string.sound_off),
                SoundTheme.MARIMBA to stringResource(R.string.sound_marimba),
                SoundTheme.POP to stringResource(R.string.sound_pop),
            ),
        ) { value -> update { it.copy(soundTheme = value) } }
        Divider()
        ToggleRow(stringResource(R.string.pause_media), settings.muteWhileRecording, stringResource(R.string.pause_media_body)) { value ->
            update { it.copy(muteWhileRecording = value) }
        }
    }
}

/** A place to dictate without leaving the app. Works before Accessibility is on, too. */
@Composable
private fun TryIt(ui: Ui, bubble: Boolean) {
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    val state by ui.app.dictation.state.collectAsStateWithLifecycle()
    Group(stringResource(R.string.try_title)) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Field(
                field, { field = it }, stringResource(if (bubble) R.string.try_hint else R.string.try_hint_no_bubble),
                Modifier.weight(1f).heightIn(min = 44.dp), singleLine = false,
            )
            if (!bubble) {
                val recording = state is DictationState.Recording
                Box(
                    Modifier.padding(start = 8.dp).size(44.dp).clip(CircleShape).background(colors.pink)
                        .clickable(state != DictationState.Working, role = Role.Button) {
                            ui.app.dictation.toggle(TextTarget { text ->
                                val before = field.text.take(field.selection.min)
                                val after = field.text.drop(field.selection.max)
                                val (full, cursor) = Spacing.splice(field.text, field.selection.min, field.selection.max, Spacing.join(before, after, text, smart = true, trailing = false))
                                field = TextFieldValue(full, TextRange(cursor))
                                null
                            })
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (state == DictationState.Working) CircularProgressIndicator(Modifier.size(20.dp), color = Color(0xFF382731), strokeWidth = 2.dp)
                    else Icon(if (recording) Icons.Rounded.Stop else Icons.Rounded.Mic, stringResource(R.string.try_mic), tint = Color(0xFF382731))
                }
            }
        }
    }
}

@Composable
fun Field(value: TextFieldValue, onChange: (TextFieldValue) -> Unit, hint: String, modifier: Modifier = Modifier, singleLine: Boolean = true, onDone: (() -> Unit)? = null) {
    BasicTextField(
        value, onChange, modifier,
        singleLine = singleLine, textStyle = Type.body.copy(color = colors.text), cursorBrush = SolidColor(colors.accent),
        keyboardOptions = if (onDone != null) KeyboardOptions(imeAction = ImeAction.Done) else KeyboardOptions.Default,
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.text.isEmpty()) Text(hint, style = Type.body, color = colors.ink3)
                inner()
            }
        },
    )
}

@Composable
private fun BoxedField(value: TextFieldValue, onChange: (TextFieldValue) -> Unit, hint: String, modifier: Modifier = Modifier, onDone: (() -> Unit)? = null) =
    Field(
        value, onChange, hint,
        modifier.fillMaxWidth().border(1.dp, colors.line, RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 12.dp), onDone = onDone,
    )

@Composable
fun LanguagesPage(ui: Ui) {
    val settings by ui.app.settings.flow.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf(TextFieldValue()) }
    // Picked ones first, but only as of opening the page, so rows don't jump under the finger.
    val order = remember {
        val picked = ui.app.settings.value.preferredLanguages
        Languages.all.entries.sortedBy { it.key !in picked }.map { it.key to it.value }
    }
    val shown = order.filter { it.second.contains(query.text.trim(), ignoreCase = true) || it.first == query.text.trim().lowercase() }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.preferred_languages_body), style = Type.small, color = colors.ink2)
        BoxedField(query, { query = it }, stringResource(R.string.preferred_search))
        LazyColumn(Modifier.fillMaxSize()) {
            items(shown, key = { it.first }) { (code, name) ->
                val on = code in settings.preferredLanguages
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).toggleable(on, role = Role.Checkbox) { add ->
                        ui.app.settings.update { it.copy(preferredLanguages = if (add) it.preferredLanguages + code else it.preferredLanguages - code) }
                    }.padding(horizontal = 4.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(on, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = colors.accent, uncheckedColor = colors.lineStrong, checkmarkColor = Color.White))
                    Text(name, style = Type.body, color = colors.text, modifier = Modifier.padding(start = 12.dp))
                }
            }
        }
    }
}

@Composable
fun WordsPage(ui: Ui) {
    val settings by ui.app.settings.flow.collectAsStateWithLifecycle()
    var word by remember { mutableStateOf(TextFieldValue()) }
    val add = {
        val clean = word.text.trim().replace(Regex("\\s+"), " ")
        if (clean.isNotEmpty() && settings.customWords.none { it.equals(clean, ignoreCase = true) }) {
            ui.app.settings.update { it.copy(customWords = it.customWords + clean) }
        }
        word = TextFieldValue()
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.custom_words_body), style = Type.small, color = colors.ink2)
        BoxedField(word, { word = it }, stringResource(R.string.custom_words_add), onDone = add)
        LazyColumn(Modifier.fillMaxSize()) {
            items(settings.customWords.reversed(), key = { it }) { item ->
                Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(item, style = Type.body, color = colors.text, modifier = Modifier.weight(1f))
                    SmallIcon(Icons.Rounded.Close, stringResource(R.string.custom_words_remove, item)) {
                        ui.app.settings.update { it.copy(customWords = it.customWords - item) }
                    }
                }
            }
        }
    }
}
