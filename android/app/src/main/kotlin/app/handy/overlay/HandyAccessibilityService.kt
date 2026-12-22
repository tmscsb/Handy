package app.handy.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.content.res.Configuration
import android.graphics.Rect
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import app.handy.HandyApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shows the bubble while a text field has focus and types the transcript into it. It listens only
 * for focus and window changes, and reads a field only at the moment it inserts text.
 */
class HandyAccessibilityService : AccessibilityService() {
    private lateinit var scope: CoroutineScope
    private lateinit var bubble: BubbleController
    private val field = FocusedField(this)

    /** The field being edited, as the app describes it to keyboards. */
    @Volatile private var editor: EditorInfo? = null

    override fun onServiceConnected() {
        val app = application as HandyApp
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val inserter = TextInserter(this, { app.settings.value }, { editor }, field)
        bubble = BubbleController(this, app, inserter, scope).apply { attach() }
        connectedState.value = true
        update()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        field.onEvent(event)
        update()
    }

    override fun onInterrupt() = Unit

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::bubble.isInitialized) bubble.reposition()
    }

    override fun onDestroy() {
        connectedState.value = false
        if (::bubble.isInitialized) {
            bubble.detach()
            scope.cancel()
        }
        super.onDestroy()
    }

    private fun update() {
        if (!::bubble.isInitialized) return
        val keyboard = runCatching { windows }.getOrDefault(emptyList())
            .find { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            ?.let { window -> Rect().also(window::getBoundsInScreen) }
            ?.takeIf { it.height() > 0 }
        bubble.fieldChanged(isEditing(), keyboard?.top)
    }

    private fun isEditing(): Boolean {
        val info = editor ?: return false
        return info.inputType != InputType.TYPE_NULL && !isSecret(info.inputType)
    }

    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            editor = attribute
            update()
        }

        override fun onFinishInput() {
            super.onFinishInput()
            editor = null
            update()
        }
    }

    companion object {
        private val connectedState = MutableStateFlow(false)

        /** Whether the service is on and running. */
        val connected: StateFlow<Boolean> = connectedState.asStateFlow()
    }
}
