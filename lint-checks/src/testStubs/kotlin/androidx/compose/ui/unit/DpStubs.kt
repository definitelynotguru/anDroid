package androidx.compose.ui.unit

@JvmInline
value class Dp(val value: Float) {
    companion object {
        val Unspecified: Dp = Dp(Float.NaN)
    }
}

val Int.dp: Dp get() = Dp(this.toFloat())
