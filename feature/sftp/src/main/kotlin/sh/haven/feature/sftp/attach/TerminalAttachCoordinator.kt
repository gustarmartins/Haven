package sh.haven.feature.sftp.attach

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.rclone.RcloneClient
import sh.haven.core.security.posixShellQuote as shellQuote
import sh.haven.feature.sftp.transport.TransportSelector
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "AttachCoordinator"

/**
 * Mediates the terminal's "attach (paperclip)" flow:
 *
 *  1. The terminal screen launches a (multi-select) SAF picker, then calls
 *     [attach] with the resulting files. [attach] suspends and publishes a
 *     [pendingRequest] so the SFTP screen can render a folder-picker mode.
 *  2. The user navigates to a destination folder and confirms via
 *     [confirmFolder], or backs out via [cancel].
 *  3. On confirm, [attach] uploads the files (SSH or rclone) and returns
 *     their shell-quoted references (absolute paths or share URLs) for the
 *     terminal to inject at the cursor. On cancel, [attach] returns null.
 *
 * Singleton-scoped so the SFTP and terminal screens — which live in
 * separate ViewModels — both observe the same [pendingRequest] state.
 */
@Singleton
class TerminalAttachCoordinator @Inject constructor(
    private val transportSelector: TransportSelector,
    private val rcloneClient: RcloneClient,
    private val connectionRepository: ConnectionRepository,
    @ApplicationContext private val appContext: Context,
    private val notifications: TerminalUploadNotifications,
) {

    /** One picked file to upload. */
    data class AttachFile(
        val sourceUri: Uri,
        val fileName: String,
        val fileSize: Long,
    )

    /** Single attach in flight (one or more files); null when no picker is active. */
    data class AttachRequest(
        val files: List<AttachFile>,
        /** Profile to pre-select in the picker (the terminal's active session). */
        val initialProfileId: String?,
        internal val deferred: CompletableDeferred<DestinationChoice?>,
    ) {
        /** Banner label: the file's name, or every picked name comma-joined. */
        val fileName: String get() = files.joinToString(", ") { it.fileName }
    }

    /** What the picker resolved to. */
    data class DestinationChoice(
        val profileId: String,
        val isRclone: Boolean,
        /** Non-null iff [isRclone]. The rclone backend name (e.g. "gdrive"). */
        val rcloneRemote: String?,
        val folderPath: String,
    )

    enum class Stage { CONNECTING, PREPARING, UPLOADING, FINISHING }

    /** Actual transport progress, shared by Files, Terminal and notifications. */
    data class Progress(
        val fileName: String,
        val totalBytes: Long,
        val transferredBytes: Long,
        val stage: Stage = Stage.UPLOADING,
        val fileIndex: Int = 1,
        val fileCount: Int = 1,
    )

    data class UploadFailure(val fileName: String, val reason: String)

    private val _failures = MutableStateFlow<List<UploadFailure>>(emptyList())
    val failures: StateFlow<List<UploadFailure>> = _failures.asStateFlow()
    fun dismissFailures() { _failures.value = emptyList() }

    private val attachMutex = Mutex()

    private fun publish(progress: Progress) {
        _progress.value = progress
        notifications.update(progress)
    }

    private val _pendingRequest = MutableStateFlow<AttachRequest?>(null)
    val pendingRequest: StateFlow<AttachRequest?> = _pendingRequest.asStateFlow()

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    /**
     * Run the picker → upload pipeline. The destination folder is picked once
     * for the whole batch; files upload one after another into it. Returns the
     * shell-quoted references of the files that uploaded, space-separated in
     * pick order, or null if the user cancelled or nothing uploaded. A failed
     * file is logged and skipped so it doesn't cost the rest of the batch.
     */
    suspend fun attach(
        files: List<AttachFile>,
        initialProfileId: String?,
    ): String? = attachMutex.withLock {
        if (files.isEmpty()) return@withLock null
        val deferred = CompletableDeferred<DestinationChoice?>()
        val request = AttachRequest(files, initialProfileId, deferred)
        _pendingRequest.value = request
        val choice = try {
            deferred.await()
        } finally {
            _pendingRequest.value = null
        } ?: return@withLock null
        val references = mutableListOf<String>()
        val failed = mutableListOf<UploadFailure>()
        dismissFailures()
        try {
            files.forEachIndexed { index, file ->
                // Publish before connecting: DNS/authentication can itself be
                // slow on LTE, and the user has already pressed Upload.
                publish(Progress(file.fileName, file.fileSize, 0, Stage.CONNECTING, index + 1, files.size))
                try {
                    references += performUpload(choice, file.fileName, file.sourceUri, file.fileSize)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failed += UploadFailure(file.fileName, error.localizedMessage?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName)
                    Log.e(TAG, "Upload failed for ${file.fileName}", error)
                }
            }
            _failures.value = failed.toList()
            notifications.finish(references.size, failed.size)
        } catch (cancelled: CancellationException) {
            notifications.cancelled()
            throw cancelled
        } finally {
            _progress.value = null
        }
        references.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    /** Called by the SFTP screen when the user taps "Use this folder". */
    fun confirmFolder(profileId: String, isRclone: Boolean, rcloneRemote: String?, folderPath: String) {
        val req = _pendingRequest.value ?: return
        req.deferred.complete(DestinationChoice(profileId, isRclone, rcloneRemote, folderPath))
    }

    /** Called by the SFTP screen when the user backs out of pick mode. */
    fun cancel() {
        val req = _pendingRequest.value ?: return
        req.deferred.complete(null)
    }

    /**
     * Read the display name + size for a SAF URI. Falls back to the URI's
     * last segment when the provider doesn't supply a [OpenableColumns]
     * cursor.
     */
    fun queryFileInfo(uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                if (nameIdx >= 0) name = cursor.getString(nameIdx)
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }
        val resolvedName = name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "upload"
        return resolvedName to size
    }

    private suspend fun performUpload(
        choice: DestinationChoice,
        fileName: String,
        sourceUri: Uri,
        fileSize: Long,
    ): String = withContext(Dispatchers.IO) {
        val destPath = choice.folderPath.trimEnd('/') + "/" + fileName
        if (choice.isRclone) {
            val remote = choice.rcloneRemote
                ?: error("Rclone destination missing remote name")
            uploadToRclone(remote, destPath, fileName, sourceUri, fileSize)
        } else {
            uploadToSsh(choice.profileId, destPath, fileName, sourceUri, fileSize)
        }
    }

    private suspend fun uploadToSsh(
        profileId: String,
        destPath: String,
        fileName: String,
        sourceUri: Uri,
        fileSize: Long,
    ): String {
        val profile = connectionRepository.getById(profileId)
            ?: error("Profile not found: $profileId")
        val resolution = transportSelector.resolve(profile)
            ?: error("Transport unavailable for ${profile.label}")
        val input = appContext.contentResolver.openInputStream(sourceUri)
            ?: error("Cannot read source $sourceUri")
        try {
            resolution.transport.upload(input, fileSize, destPath) { transferred, total ->
                val stage = if (total >= 0 && transferred >= total) Stage.FINISHING else Stage.UPLOADING
                _progress.value?.let { publish(it.copy(totalBytes = total, transferredBytes = transferred, stage = stage)) }
            }
        } finally {
            runCatching { input.close() }
        }
        return shellQuote(destPath)
    }

    private fun uploadToRclone(
        remote: String,
        destPath: String,
        fileName: String,
        sourceUri: Uri,
        fileSize: Long,
    ): String {
        // rclone copyfile takes a srcFs/srcRemote pair. For a SAF URI we
        // first stage the bytes to the cache dir so the local filesystem
        // backend can address it as <cacheDir>/<fileName>.
        val tempFile = File(appContext.cacheDir, "attach_${System.currentTimeMillis()}_$fileName")
        try {
            _progress.value?.let { publish(it.copy(stage = Stage.PREPARING)) }
            appContext.contentResolver.openInputStream(sourceUri)?.use { input ->
                tempFile.outputStream().use { input.copyTo(it) }
            } ?: error("Cannot read source $sourceUri")
            // copyFile has no byte callback: remain indeterminate rather than
            // displaying local staging bytes as network-upload progress.
            _progress.value?.let { publish(it.copy(stage = Stage.UPLOADING, totalBytes = -1)) }
            rcloneClient.copyFile(tempFile.parent!!, tempFile.name, remote, destPath)
            _progress.value?.let { publish(it.copy(stage = Stage.FINISHING)) }
        } finally {
            tempFile.delete()
        }

        val supportsLink = runCatching { rcloneClient.getCapabilities(remote).publicLink }
            .getOrDefault(false)
        if (supportsLink) {
            runCatching { rcloneClient.publicLink(remote, destPath) }
                .onSuccess { return shellQuote(it) }
                .onFailure { Log.w(TAG, "publicLink($remote, $destPath) failed", it) }
        }
        return shellQuote("$remote:$destPath")
    }
}
