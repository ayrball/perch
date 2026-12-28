package com.perch.cam.backup

import android.content.Context
import android.content.Intent
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAccountCredential
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAuthIOException
import com.google.api.client.googleapis.extensions.android.gms.auth.UserRecoverableAuthIOException
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveScopes
import com.google.api.services.drive.model.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.File as JavaFile

/** Outcome of talking to Drive, with the cases the app has to react to differently. */
sealed interface DriveResult<out T> {
    data class Success<T>(val value: T) : DriveResult<T>

    /** The user must (re-)authorize. [consentIntent] opens Google's consent screen when available. */
    data class AuthRequired(val consentIntent: Intent?) : DriveResult<Nothing>

    /** The Drive account has no space left; retrying will not help until space is freed. */
    data class QuotaExceeded(val payloadBytes: Long? = null) : DriveResult<Nothing>

    /** Anything transient (network, 5xx). Worth retrying later. */
    data class Failed(val message: String) : DriveResult<Nothing>
}

data class DriveQuota(val usedBytes: Long, val totalBytes: Long?)

data class DriveAccountInfo(val email: String?, val quota: DriveQuota?)

class DriveApiHelper(private val context: Context) {

    private var driveService: Drive? = null
    private var perchFolderId: String? = null
    private var account = ""
    private val receipts by lazy { context.getSharedPreferences("pending_drive_uploads", Context.MODE_PRIVATE) }
    private fun receiptFor(file: JavaFile) = java.security.MessageDigest.getInstance("SHA-256")
        .digest((account + "\u0000" + file.absolutePath).toByteArray()).joinToString("") { "%02x".format(it) }

    fun acknowledge(file: JavaFile) { receipts.edit().remove(receiptFor(file)).apply() }

    companion object {
        const val FOLDER_NAME = "Perch Recordings"
        private const val CAMERA_ID = "cameraId"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val BINARY = "application/octet-stream"
        private const val FORMAT = "perchFormat"
        private const val ENCRYPTED = "PERCH001"

        /** Builds the credential used both for the account picker and for API calls. */
        fun credential(context: Context): GoogleAccountCredential =
            GoogleAccountCredential.usingOAuth2(context.applicationContext, listOf(DriveScopes.DRIVE_FILE))
    }

    fun initializeWithAccount(accountName: String) {
        account = accountName
        val credential = credential(context).apply { selectedAccountName = accountName }
        driveService = Drive.Builder(NetHttpTransport(), GsonFactory.getDefaultInstance(), credential)
            .setApplicationName("Perch Security Camera")
            .build()
        perchFolderId = null
    }

    val isInitialized: Boolean
        get() = driveService != null

    /**
     * Makes a cheap authenticated call. This is what triggers Google's consent screen the first
     * time, so the Settings screen runs it right after the user picks an account.
     */
    suspend fun verifyAccess(): DriveResult<DriveAccountInfo> = call {
        val about = requireService().about().get()
            .setFields("user(emailAddress),storageQuota(limit,usage)")
            .execute()
        DriveAccountInfo(
            email = about.user?.emailAddress,
            quota = about.storageQuota?.let { q -> q.usage?.let { DriveQuota(it, q.limit) } }
        )
    }

    suspend fun fetchQuota(): DriveResult<DriveQuota?> = call {
        val q = requireService().about().get().setFields("storageQuota(limit,usage)").execute().storageQuota
        q?.usage?.let { DriveQuota(usedBytes = it, totalBytes = q.limit) }
    }

    /** The only success path compares the exact uploaded payload with Drive's checksum. */
    suspend fun uploadVideoFile(localFile: JavaFile, cameraId: String, cameraName: String,
                                expectedBytes: Long, maxGb: Int, current: () -> Boolean): DriveResult<String> {
        var payloadBytes: Long? = null
        val result = transfer(current) { guard ->
            val service = requireService()
            check(cameraId.isNotBlank() && expectedBytes > 0 && localFile.length() == expectedBytes) {
                "Recording size differs from the index."
            }
            val key = try {
                ProtectionStore.read(context)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw DriveProblem.Protection()
            }
            val temp = JavaFile(context.cacheDir, "drive-upload.perch")
            try {
                guard.checkpoint()
                val payload = if (key == null) localFile else temp
                val (source, proof) = if (key == null) UploadProof.measure(localFile).let { it to it }
                    else UploadProof.encrypt(localFile, temp, expectedBytes, key)
                check(source.size == expectedBytes)
                if (!DriveJanitor.fits(proof.size, maxGb)) throw DriveProblem.SpaceLimit()
                val folder = getOrCreatePerchFolder(service, guard)
                val slot = receiptFor(localFile)
                val previous = receipts.getString(slot, null)?.let(UploadReceipt::decode)
                if (previous != null) {
                    check(previous.source == source) { "Recording changed before the upload retry." }
                    guard.checkpoint()
                    val existing = try {
                        service.files().get(previous.id).setFields("id,size,sha256Checksum,trashed").execute()
                    } catch (e: GoogleJsonResponseException) {
                        if (e.statusCode != 404) throw e
                        null
                    }
                    if (existing != null) {
                        check(existing.trashed == false)
                        return@transfer previous.verify(existing.id, existing.getSize(), existing.sha256Checksum)
                    }
                }
                guard.checkpoint()
                val reservedId = previous?.id ?: service.files().generateIds().setCount(1).setSpace("drive")
                    .execute().ids.single()
                guard.checkpoint()
                val receipt = UploadReceipt(reservedId, source, proof)
                check(receipts.edit().putString(slot, receipt.encode()).commit())
                val metadata = File().apply {
                    id = reservedId
                    parents = listOf(folder)
                    if (key == null) {
                        name = if (cameraName.isBlank()) localFile.name else "$cameraName ${localFile.name.removePrefix("PERCH_")}"
                        appProperties = mapOf(CAMERA_ID to cameraId)
                    } else {
                        name = "${java.util.UUID.randomUUID()}.perch"
                        appProperties = mapOf(CAMERA_ID to cameraId, FORMAT to ENCRYPTED)
                    }
                }
                val mime = if (key == null) "video/mp4" else BINARY
                check(payload.length() == proof.size) { "Upload payload size changed." }
                val uploaded = withUploadContent(payload.inputStream(), mime, proof.size) { content ->
                    val request = service.files().create(metadata, content).setFields("id,size,sha256Checksum")
                    guard.watch(request.mediaHttpUploader)
                    guard.checkpoint()
                    payloadBytes = proof.size
                    request.execute()
                }
                payloadBytes = null
                val id = uploaded.id
                check(!id.isNullOrBlank() && id == reservedId) { "Drive returned an unexpected file ID." }
                val remote = if (uploaded.getSize() == null || uploaded.sha256Checksum.isNullOrBlank()) {
                    guard.checkpoint()
                    service.files().get(id).setFields("id,size,sha256Checksum").execute()
                } else uploaded
                check(id == proof.verify(remote.id, remote.getSize(), remote.sha256Checksum))
                check(source == UploadProof.measure(localFile)) { "Recording changed during upload." }
                id
            } finally {
                key?.fill(0)
                temp.delete()
            }
        }
        return if (result is DriveResult.QuotaExceeded) result.copy(payloadBytes = payloadBytes) else result
    }

    private fun clip(f: File, folder: String): DriveClip {
        val id = f.id
        val size = f.getSize()
        val created = f.createdTime?.value
        check(!id.isNullOrBlank() && size != null && size > 0 && created != null && created > 0)
        val tagged = !f.appProperties?.get(CAMERA_ID).isNullOrBlank()
        val known = f.mimeType == "video/mp4" ||
            (f.mimeType == BINARY && f.appProperties?.get(FORMAT) == ENCRYPTED)
        return DriveClip(id, size, created, tagged && known && f.parents == listOf(folder) &&
            f.ownedByMe == true && f.trashed == false && f.starred == false && f.shared == false, f.version)
    }

    private val clipFields = "id,size,createdTime,appProperties,mimeType,parents,ownedByMe,trashed,starred,shared,version"

    suspend fun listClips(current: () -> Boolean): DriveResult<List<DriveClip>> = transfer(current) { guard ->
        val service = requireService()
        val folder = findFolder(service, guard) ?: return@transfer emptyList<DriveClip>()
        val clips = mutableListOf<DriveClip>()
        val pages = mutableSetOf<String?>()
        var page: String? = null
        do {
            check(pages.add(page))
            guard.checkpoint()
            val result = service.files().list()
                .setQ("'$folder' in parents and trashed = false and 'me' in owners and " +
                    "(mimeType = 'video/mp4' or mimeType = '$BINARY')")
                .setSpaces("drive").setPageSize(1000).setPageToken(page)
                .setFields("nextPageToken,incompleteSearch,files($clipFields)").execute()
            check(result.incompleteSearch != true)
            result.files.orEmpty().filter { !it.appProperties?.get(CAMERA_ID).isNullOrBlank() }
                .forEach { clips.add(clip(it, folder)) }
            page = result.nextPageToken
        } while (page != null)
        check(clips.distinctBy { it.id }.size == clips.size)
        clips
    }

    suspend fun deleteClip(candidate: DriveClip, current: () -> Boolean): DriveResult<Unit> = transfer(current) { guard ->
        val service = requireService()
        val folder = checkNotNull(perchFolderId)
        check(candidate.mayDelete && candidate.version != null)
        guard.checkpoint()
        val metadata = service.files().get(candidate.id).setFields(clipFields).execute()
        check(clip(metadata, folder) == candidate) { "Drive clip changed during cleanup." }
        guard.checkpoint()
        service.files().delete(candidate.id).execute()
        Unit
    }

    private fun findFolder(service: Drive, guard: DriveTransferGuard): String? {
        val query = "mimeType = '$FOLDER_MIME' and name = '$FOLDER_NAME' and trashed = false and 'me' in owners"
        guard.checkpoint()
        val result = service.files().list().setQ(query).setSpaces("drive")
            .setFields("nextPageToken,incompleteSearch,files(id,shared)").execute()
        if (result.incompleteSearch == true || result.nextPageToken != null || result.files.orEmpty().size > 1) {
            throw DriveProblem.AmbiguousFolder()
        }
        val folder = result.files?.firstOrNull() ?: return null
        if (folder.shared != false) throw DriveProblem.SharedFolder()
        return checkNotNull(folder.id).also { perchFolderId = it }
    }

    private fun getOrCreatePerchFolder(service: Drive, guard: DriveTransferGuard): String {
        findFolder(service, guard)?.let { return it }
        val folderMetadata = File().apply {
            name = FOLDER_NAME
            mimeType = FOLDER_MIME
        }
        guard.checkpoint()
        val created = service.files().create(folderMetadata).setFields("id").execute()
        perchFolderId = created.id
        return created.id
    }

    private fun requireService(): Drive =
        driveService ?: throw IllegalStateException("DriveApiHelper not initialized with an account")

    private suspend fun <T> transfer(current: () -> Boolean, block: (DriveTransferGuard) -> T): DriveResult<T> {
        val guard = DriveTransferGuard(currentCoroutineContext(), current)
        return call {
            guard.checkpoint()
            block(guard)
        }
    }

    private suspend fun <T> call(block: () -> T): DriveResult<T> = withContext(Dispatchers.IO) {
        try {
            DriveResult.Success(block())
        } catch (e: Exception) {
            classifyDriveFailure(e)
        }
    }
}

// Only app-defined guidance can reach the connection screen and saved backup status.
internal sealed class DriveProblem(val guidance: String) : IllegalStateException() {
    class Protection : DriveProblem("Cannot unlock Drive protection. Restore the recovery code in Settings.")
    class SpaceLimit : DriveProblem("Recording exceeds the Drive space limit. Increase the limit in Settings.")
    class AmbiguousFolder : DriveProblem("Check that Drive has only one Perch Recordings folder.")
    class SharedFolder : DriveProblem("Check that the Perch Recordings folder is private.")
}

internal fun classifyDriveFailure(e: Exception): DriveResult<Nothing> = when (e) {
    is CancellationException -> throw e
    is StaleDriveTransferException -> DriveResult.Failed("Drive backup settings changed.")
    is DriveProblem -> DriveResult.Failed(e.guidance)
    is UserRecoverableAuthIOException -> DriveResult.AuthRequired(e.intent)
    is GoogleAuthIOException -> DriveResult.AuthRequired(null)
    is GoogleJsonResponseException -> when {
        e.statusCode == 401 -> DriveResult.AuthRequired(null)
        e.statusCode == 403 && e.details?.errors?.any { it.reason == "storageQuotaExceeded" } == true ->
            DriveResult.QuotaExceeded()
        e.statusCode == 403 -> DriveResult.Failed("Drive refused the request. Try again later or check Drive access.")
        else -> DriveResult.Failed("Google Drive could not complete the request. Try again later.")
    }
    is IOException -> DriveResult.Failed("Check your internet connection and phone storage, then try again.")
    else -> DriveResult.Failed("Drive backup could not finish. Check backup settings and try again.")
}
