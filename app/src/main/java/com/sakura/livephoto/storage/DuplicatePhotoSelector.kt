package com.sakura.livephoto.storage

data class DuplicateEntry(
    val mediaId: Long,
    val displayName: String,
    val fileSize: Long,
    val sha256: String
)

data class DuplicateSelection(
    val groups: List<DuplicateGroupSelection>,
    val duplicatesToDelete: List<DuplicateEntry>
) {
    val photoCount: Int get() = groups.sumOf { it.entries.size }
}

data class DuplicateGroupSelection(
    val sha256: String,
    val entries: List<DuplicateEntry>
) {
    val keeper: DuplicateEntry get() = entries.first()
    val duplicates: List<DuplicateEntry> get() = entries.drop(1)
}

object DuplicatePhotoSelector {
    /**
     * MediaStore IDs generally increase with insertion order. Keeping the smallest ID
     * preserves the file that appeared first and removes later copies created by repeated runs.
     */
    fun select(entries: List<DuplicateEntry>): DuplicateSelection {
        val groups = entries
            .groupBy { it.sha256 }
            .values
            .asSequence()
            .filter { it.size > 1 }
            .map { group ->
                val ordered = group.sortedWith(
                    compareBy<DuplicateEntry> { it.mediaId }
                        .thenBy { it.displayName }
                )
                DuplicateGroupSelection(ordered.first().sha256, ordered)
            }
            .sortedBy { it.sha256 }
            .toList()
        return DuplicateSelection(
            groups = groups,
            duplicatesToDelete = groups.flatMap(DuplicateGroupSelection::duplicates)
        )
    }
}
