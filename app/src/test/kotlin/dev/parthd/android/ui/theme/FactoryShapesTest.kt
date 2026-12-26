package dev.parthd.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class FactoryShapesTest {
    @Test
    fun cornerRadiiMatchSpec() {
        val shapes = FactoryShapes()
        assertEquals(RoundedCornerShape(2.dp), shapes.control)
        assertEquals(RoundedCornerShape(4.dp), shapes.surface)
        assertEquals(RoundedCornerShape(8.dp), shapes.card)
        assertEquals(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp), shapes.sheet)
    }
}
