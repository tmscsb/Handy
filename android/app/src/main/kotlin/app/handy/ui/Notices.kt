package app.handy.ui

import app.handy.R
import app.handy.dictation.Notice

/** The words for each notice, for the bubble and the app. */
val Notice.text: Int
    get() = when (this) {
        Notice.NO_SPEECH -> R.string.notice_no_speech
        Notice.COPIED -> R.string.notice_copied
        Notice.COPIED_OTHER_APP -> R.string.notice_copied_other_app
        Notice.COPIED_PASSWORD -> R.string.notice_copied_password
        Notice.HOLD_TO_TALK -> R.string.notice_hold
        Notice.SNOOZED -> R.string.notice_snoozed
        Notice.MIC_PERMISSION -> R.string.notice_mic_permission
        Notice.MIC_UNAVAILABLE -> R.string.notice_mic_unavailable
        Notice.MIC_SILENT -> R.string.notice_mic_silent
        Notice.MODEL_MISSING -> R.string.notice_model_missing
        Notice.FAILED -> R.string.notice_failed
    }
