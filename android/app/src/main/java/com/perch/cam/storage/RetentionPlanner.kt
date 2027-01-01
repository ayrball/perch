package com.perch.cam.storage

import com.perch.cam.data.RecordingItem
import com.perch.cam.data.UploadStatus

data class RetentionPolicy(
    /** Maximum bytes of recordings kept on the phone. */
    val limitBytes: Long,
    /** Free device space that must remain available for the OS and the next segment. */
    val minFreeBytes: Long,
    /** Remove local copies as soon as they are safely in Google Drive. */
    val deleteAfterUpload: Boolean
)

/**
 * Pure decision logic for which local recordings to delete.
 *
 * Remove recordings with Drive copies first. If storage limits still require space,
 * remove unbacked recordings oldest first. Never remove an upload in progress.
 */
object RetentionPlanner {

    fun plan(local: List<RecordingItem>, freeBytes: Long, policy: RetentionPolicy): List<RecordingItem> {
        val candidates = local.filter { it.localAvailable }.sortedBy { it.createdAtTimestamp }
        val (backedUp, unbacked) = candidates.partition { it.hasDriveCopy }
        val toDelete = LinkedHashSet<RecordingItem>()

        if (policy.deleteAfterUpload) {
            toDelete.addAll(backedUp)
        }

        // Every removed byte counts toward both targets. Avoid rescanning all clips per eviction.
        val target = maxOf(
            candidates.sumOf { it.fileSizeBytes } - policy.limitBytes,
            policy.minFreeBytes - freeBytes
        )
        var freed = toDelete.sumOf { it.fileSizeBytes }

        val evictionOrder = backedUp + unbacked.filter { it.uploadStatus != UploadStatus.UPLOADING }

        for (item in evictionOrder) {
            if (freed >= target) break
            if (toDelete.add(item)) freed += item.fileSizeBytes
        }
        return toDelete.toList()
    }
}
