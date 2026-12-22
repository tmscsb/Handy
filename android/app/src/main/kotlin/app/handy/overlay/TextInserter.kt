package app.handy.overlay

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import app.handy.core.InsertMethod
import app.handy.core.Settings
import app.handy.core.Spacing
import app.handy.dictation.Notice
import app.handy.dictation.TextTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Password, PIN and other secret fields: Handy neither shows up on them nor types into them. */
fun isSecret(inputType: Int): Boolean {
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    return when (inputType and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}

/**
 * Puts text at the cursor of whatever field has focus, best way first:
 *
 * 1. The field's own input connection, the same way a keyboard types.
 * 2. Clipboard and the field's Paste action.
 * 3. Leave it on the clipboard and say so.
 */
class TextInserter(
    private val service: AccessibilityService,
    private val settings: () -> Settings,
    private val editor: () -> EditorInfo?,
    private val field: FocusedField,
) {
    private val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    /** Remembers which app the user is dictating into: text must never land in another one. */
    fun target(): TextTarget {
        val app = focusedApp()
        return TextTarget { text -> withContext(Dispatchers.Default) { insert(text, app) } }
    }

    private fun focusedApp(): String? = editor()?.packageName ?: field.find()?.packageName?.toString()

    private suspend fun insert(text: String, app: String?): Notice? {
        val settings = settings()
        val node = field.find()
        val now = focusedApp()
        val notice = when {
            settings.insertMethod == InsertMethod.NONE -> Notice.COPIED
            node?.isPassword == true || editor()?.let { isSecret(it.inputType) } == true -> Notice.COPIED_PASSWORD
            app != null && now != null && now != app -> Notice.COPIED_OTHER_APP
            type(text, node, settings) -> null
            else -> Notice.COPIED
        }
        if (notice != null || settings.copyToClipboard) copy(text)
        return notice
    }

    private suspend fun type(text: String, node: AccessibilityNodeInfo?, settings: Settings): Boolean {
        if (settings.insertMethod == InsertMethod.AUTO && commit(text, settings)) return true
        return node != null && node.isEditable && paste(text, node, settings)
    }

    private fun commit(text: String, settings: Settings): Boolean {
        val connection = service.inputMethod?.currentInputConnection ?: return false
        val info = editor() ?: return false
        if (info.inputType == InputType.TYPE_NULL) return false
        // Null when the app doesn't answer; one character on each side is all this needs to see.
        val around = connection.getSurroundingText(1, 1, 0)
        val before = around?.let { it.text.take(it.selectionStart.coerceIn(0, it.text.length)) }
        val after = around?.let { it.text.drop(it.selectionEnd.coerceIn(0, it.text.length)) }
        connection.commitText(Spacing.join(before, after, text, settings.smartSpacing, settings.trailingSpace), 1, null)
        if (settings.autoSubmit) {
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            val hasAction = info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 &&
                action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED
            if (hasAction) {
                connection.performEditorAction(action)
            } else {
                connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
        }
        return true
    }

    private fun currentText(node: AccessibilityNodeInfo): String =
        if (node.isShowingHintText) "" else node.text?.toString().orEmpty()

    /** The text on either side of the selection. Without a known cursor, new text goes at the end. */
    private fun around(node: AccessibilityNodeInfo, text: String): Pair<String, String> {
        val start = node.textSelectionStart
        val end = node.textSelectionEnd
        if (start !in 0..text.length || end !in 0..text.length) return text to ""
        return text.take(minOf(start, end)) to text.drop(maxOf(start, end))
    }

    private suspend fun paste(text: String, node: AccessibilityNodeInfo, settings: Settings): Boolean {
        node.refresh()
        val current = currentText(node)
        val (before, after) = around(node, current)
        copy(Spacing.join(before, after, text, settings.smartSpacing, settings.trailingSpace))
        if (!node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return false
        delay(300)
        if (!settings.copyToClipboard) clipboard.clearPrimaryClip()
        if (settings.autoSubmit) node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return true
    }

    /** Marked sensitive so Android hides it from clipboard previews and keyboards don't keep it. */
    private fun copy(text: String) {
        val clip = ClipData.newPlainText("Handy", text)
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        clipboard.setPrimaryClip(clip)
    }
}
