package com.sakura.livephoto

import com.sakura.livephoto.ui.ConversionLogStore
import com.sakura.livephoto.ui.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversionLogStoreTest {
    @Test
    fun keepsOnlyTheLatestThousandLines() {
        val store = ConversionLogStore(1000)

        repeat(1050) { index ->
            store.add(LogLevel.INFO, "line-$index")
        }

        val lines = store.lines.value
        assertEquals(1000, lines.size)
        assertEquals("line-50", lines.first().message)
        assertEquals("line-1049", lines.last().message)
        assertTrue(store.snapshotText().lineSequence().count() == 1000)

        store.clear()
        assertTrue(store.lines.value.isEmpty())
        assertEquals("", store.snapshotText())
    }
}
