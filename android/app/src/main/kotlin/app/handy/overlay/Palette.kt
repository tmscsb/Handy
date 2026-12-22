package app.handy.overlay

/** Handy's colors (src/styles/theme.css) as ARGB, shared by the bubble and the app. */
data class Palette(
    val text: Long,
    val background: Long,
    val pink: Long,
    val error: Long,
    val warning: Long,
    val moss: Long,
    val logoStroke: Long,
) {
    /** Secondary text. */
    val ink2: Long get() = alpha(text, 0.6f)
    val ink3: Long get() = 0xFF808080
    val line: Long get() = alpha(ink3, 0.2f)
    val lineStrong: Long get() = alpha(ink3, 0.8f)
    val wash: Long get() = alpha(ink3, 0.1f)

    /** Primary buttons; the same in light and dark. */
    val accent: Long get() = 0xFFDA5893

    companion object {
        val Light = Palette(0xFF0F0F0F, 0xFFFBFBFB, 0xFFFAA2CA, 0xFFDC2626, 0xFFD97706, 0xFF2F7D5B, 0xFF382731)
        val Dark = Palette(0xFFFBFBFB, 0xFF2C2B29, 0xFFF28CBB, 0xFFF87171, 0xFFFBBF24, 0xFF86C9A4, 0xFFFBFBFB)

        fun of(dark: Boolean) = if (dark) Dark else Light

        fun alpha(color: Long, alpha: Float): Long = (color and 0xFFFFFF) or ((alpha * 255).toLong() shl 24)
    }
}
