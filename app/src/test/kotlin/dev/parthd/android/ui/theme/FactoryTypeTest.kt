package dev.parthd.android.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.parthd.android.R
import org.junit.Assert.assertEquals
import org.junit.Test

class FactoryTypeTest {
    private val geist = FontFamily(
        Font(R.font.geist_light, FontWeight(300)),
        Font(R.font.geist_regular, FontWeight(400)),
        Font(R.font.geist_medium, FontWeight(500)),
    )
    private val geistMono = FontFamily(Font(R.font.geist_mono_regular, FontWeight(400)))

    @Test
    fun fontFamiliesMatchBundledFaces() {
        assertEquals(geist, Geist)
        assertEquals(geistMono, GeistMono)
    }

    @Test
    fun typeScaleMatchesSpec() {
        val type = DefaultFactoryType
        assertEquals(TextStyle(fontFamily = geist, fontWeight = FontWeight(500), fontSize = 18.sp, lineHeight = 22.sp, letterSpacing = (-0.01).em), type.title)
        assertEquals(TextStyle(fontFamily = geist, fontWeight = FontWeight(400), fontSize = 15.sp, lineHeight = 24.sp, letterSpacing = (-0.01).em), type.body)
        assertEquals(TextStyle(fontFamily = geist, fontWeight = FontWeight(400), fontSize = 14.sp, lineHeight = 18.sp, letterSpacing = (-0.01).em), type.ui)
        assertEquals(TextStyle(fontFamily = geist, fontWeight = FontWeight(400), fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = (-0.01).em), type.caption)
        assertEquals(TextStyle(fontFamily = geistMono, fontWeight = FontWeight(400), fontSize = 12.sp, lineHeight = 18.6.sp), type.mono)
        // Desktop bundles only Mono Regular, so its nominal 500 label renders at 400 (UI-REFERENCE.md).
        assertEquals(TextStyle(fontFamily = geistMono, fontWeight = FontWeight(400), fontSize = 11.sp, lineHeight = 14.sp), type.label)
    }
}
