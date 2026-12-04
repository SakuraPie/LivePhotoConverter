package com.sakura.livephoto

import com.sakura.livephoto.storage.DuplicateEntry
import com.sakura.livephoto.storage.DuplicatePhotoSelector
import org.junit.Assert.assertEquals
import org.junit.Test

class DuplicatePhotoSelectorTest {
    @Test
    fun keepsSmallestMediaIdAndRemovesOtherCopies() {
        val entries = listOf(
            entry(id = 30, name = "photo_MP (2).jpg", hash = "same"),
            entry(id = 10, name = "photo.jpg", hash = "same"),
            entry(id = 20, name = "photo_MP.jpg", hash = "same"),
            entry(id = 5, name = "unique.jpg", hash = "unique")
        )

        val selection = DuplicatePhotoSelector.select(entries)

        assertEquals(1, selection.groups.size)
        assertEquals(3, selection.photoCount)
        assertEquals(10L, selection.groups.single().keeper.mediaId)
        assertEquals(listOf(20L, 30L), selection.duplicatesToDelete.map { it.mediaId })
    }

    @Test
    fun ignoresUniqueFilesAndGroupsIndependentHashes() {
        val entries = listOf(
            entry(id = 1, name = "a.jpg", hash = "a"),
            entry(id = 2, name = "b.jpg", hash = "b"),
            entry(id = 3, name = "c.jpg", hash = "c"),
            entry(id = 4, name = "d.jpg", hash = "d")
        )

        val selection = DuplicatePhotoSelector.select(entries)

        assertEquals(0, selection.groups.size)
        assertEquals(emptyList<DuplicateEntry>(), selection.duplicatesToDelete)
    }

    private fun entry(id: Long, name: String, hash: String) = DuplicateEntry(
        mediaId = id,
        displayName = name,
        fileSize = 100,
        sha256 = hash
    )
}
