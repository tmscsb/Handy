package app.handy.core

/** Decides how dictated text joins the text already around the cursor. */
object Spacing {
    private const val NO_SPACE_AFTER = "([{<\"'“‘«„¿¡/\\@#$€£-_"

    /** Scripts written without spaces between words. */
    private fun isUnspaced(c: Char): Boolean = when (Character.UnicodeScript.of(c.code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.THAI, Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER,
        Character.UnicodeScript.MYANMAR, Character.UnicodeScript.TIBETAN -> true
        else -> false
    }

    /** [before] and [after] are null when the app won't say what's there; that side is then left as is. */
    fun join(before: CharSequence?, after: CharSequence?, text: String, smart: Boolean, trailing: Boolean): String {
        if (text.isEmpty()) return text
        val last = before?.lastOrNull()
        val first = text.first()
        val lead = smart && last != null && !last.isWhitespace() && last !in NO_SPACE_AFTER &&
            (first.isLetterOrDigit() || first in "\"“‘«„(¿¡") && !isUnspaced(last) && !isUnspaced(first)
        val next = after?.firstOrNull()
        val tail = trailing || smart && next != null && next.isLetterOrDigit() && !isUnspaced(next) && !isUnspaced(text.last())
        return (if (lead) " " else "") + text + if (tail) " " else ""
    }

    /** Puts [insert] where the selection is. Returns the whole new text and the cursor position. */
    fun splice(text: String, selectionStart: Int, selectionEnd: Int, insert: String): Pair<String, Int> {
        val valid = selectionStart in 0..text.length && selectionEnd in 0..text.length
        val from = if (valid) minOf(selectionStart, selectionEnd) else text.length
        val to = if (valid) maxOf(selectionStart, selectionEnd) else text.length
        return text.replaceRange(from, to, insert) to from + insert.length
    }
}
