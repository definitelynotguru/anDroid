package androidx.compose.ui

interface Modifier {
    infix fun then(other: Modifier): Modifier = this

    companion object : Modifier
}
