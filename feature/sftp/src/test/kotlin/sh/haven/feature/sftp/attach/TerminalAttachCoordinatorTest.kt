package sh.haven.feature.sftp.attach

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.feature.sftp.transport.RemoteFileTransport
import sh.haven.feature.sftp.transport.TransportSelector
import java.io.ByteArrayInputStream

/**
 * Terminal paperclip → "Send file" with a multi-select picker: the user picks
 * the destination folder ONCE for the whole batch, every file is uploaded into
 * it, and all the shell-quoted paths are pasted together in pick order.
 */
class TerminalAttachCoordinatorTest {

    private val transport = mockk<RemoteFileTransport>()
    private val transportSelector = mockk<TransportSelector>()
    private val connectionRepository = mockk<ConnectionRepository>()
    private val resolver = mockk<ContentResolver>()
    private val context = mockk<Context>()
    private val profile = ConnectionProfile(label = "Server", host = "server.example.com", username = "u")
    private lateinit var coordinator: TerminalAttachCoordinator
    private val notifications = mockk<TerminalUploadNotifications>(relaxed = true)

    @Before
    fun setUp() {
        every { context.contentResolver } returns resolver
        every { resolver.openInputStream(any()) } answers { ByteArrayInputStream(ByteArray(3)) }
        coEvery { connectionRepository.getById("p1") } returns profile
        every { transportSelector.resolve(profile) } returns TransportSelector.Resolution(transport)
        coEvery { transport.upload(any(), any(), any(), any()) } just runs
        coordinator = TerminalAttachCoordinator(transportSelector, mockk(relaxed = true), connectionRepository, context, notifications)
    }

    private fun file(name: String) =
        TerminalAttachCoordinator.AttachFile(mockk<Uri>(relaxed = true), name, 3L)

    /** Start [files] attaching, wait for the folder picker, pick [folder] (or cancel). */
    private suspend fun kotlinx.coroutines.CoroutineScope.attachInto(
        files: List<TerminalAttachCoordinator.AttachFile>,
        folder: String?,
        onRequest: (TerminalAttachCoordinator.AttachRequest) -> Unit = {},
    ): String? {
        val result = async { coordinator.attach(files, initialProfileId = "p1") }
        val request = coordinator.pendingRequest.first { it != null }!!
        onRequest(request)
        if (folder == null) coordinator.cancel()
        else coordinator.confirmFolder("p1", isRclone = false, rcloneRemote = null, folderPath = folder)
        return result.await()
    }

    @Test
    fun `batch uploads every file into the one chosen folder and pastes all paths`() = runTest {
        val pasted = attachInto(listOf(file("a.png"), file("b c.txt")), "/tmp/up/")

        assertEquals("'/tmp/up/a.png' '/tmp/up/b c.txt'", pasted)
        coVerifyOrder {
            transport.upload(any(), 3L, "/tmp/up/a.png", any())
            transport.upload(any(), 3L, "/tmp/up/b c.txt", any())
        }
    }

    @Test
    fun `folder banner names every picked file`() = runTest {
        var banner: String? = null
        attachInto(listOf(file("a.png"), file("b.txt")), "/tmp") { banner = it.fileName }

        assertEquals("a.png, b.txt", banner)
    }

    @Test
    fun `a single file still pastes just its own path`() = runTest {
        var banner: String? = null
        val pasted = attachInto(listOf(file("photo.jpg")), "/tmp") { banner = it.fileName }

        assertEquals("photo.jpg", banner)
        assertEquals("'/tmp/photo.jpg'", pasted)
    }

    @Test
    fun `a failed file is skipped and the rest are still pasted`() = runTest {
        coEvery { transport.upload(any(), any(), "/tmp/bad.bin", any()) } throws java.io.IOException("disk full")

        val pasted = attachInto(listOf(file("a.png"), file("bad.bin"), file("c.txt")), "/tmp")

        assertEquals("'/tmp/a.png' '/tmp/c.txt'", pasted)
        assertEquals(listOf(TerminalAttachCoordinator.UploadFailure("bad.bin", "disk full")), coordinator.failures.value)
        coordinator.dismissFailures()
        assertEquals(emptyList<TerminalAttachCoordinator.UploadFailure>(), coordinator.failures.value)
        verify { notifications.finish(uploaded = 2, failed = 1) }
    }

    @Test
    fun `nothing is pasted when every upload fails`() = runTest {
        coEvery { transport.upload(any(), any(), any(), any()) } throws java.io.IOException("offline")

        assertNull(attachInto(listOf(file("a.png"), file("b.png")), "/tmp"))
        verify { notifications.finish(uploaded = 0, failed = 2) }
    }

    @Test
    fun `cancelling the folder pick uploads nothing`() = runTest {
        assertNull(attachInto(listOf(file("a.png"), file("b.png")), folder = null))
        coVerify(exactly = 0) { transport.upload(any(), any(), any(), any()) }
    }

    @Test
    fun `connection phase is already visible while the transport is resolving`() = runTest {
        every { transportSelector.resolve(profile) } answers {
            assertEquals(TerminalAttachCoordinator.Stage.CONNECTING, coordinator.progress.value?.stage)
            assertEquals("photo.png", coordinator.progress.value?.fileName)
            TransportSelector.Resolution(transport)
        }
        assertEquals("'/tmp/photo.png'", attachInto(listOf(file("photo.png")), "/tmp"))
    }

    @Test
    fun `real byte progress remains visible and full byte count is not premature success`() = runTest {
        val sendLastByte = CompletableDeferred<Unit>()
        val acknowledgeUpload = CompletableDeferred<Unit>()
        coEvery { transport.upload(any(), any(), any(), any()) } coAnswers {
            // A suspend call also receives a Continuation after its declared
            // parameters; address the byte callback explicitly.
            val progress = arg<(Long, Long) -> Unit>(3)
            progress(2, 3)
            sendLastByte.await()
            progress(3, 3)
            acknowledgeUpload.await()
        }
        val result = async { coordinator.attach(listOf(file("photo.png")), "p1") }
        coordinator.pendingRequest.first { it != null }
        coordinator.confirmFolder("p1", false, null, "/tmp")
        val sending = coordinator.progress.first { it?.transferredBytes == 2L }!!
        assertEquals(3L, sending.totalBytes)
        assertEquals(TerminalAttachCoordinator.Stage.UPLOADING, sending.stage)
        sendLastByte.complete(Unit)
        coordinator.progress.first { it?.stage == TerminalAttachCoordinator.Stage.FINISHING }
        verify(exactly = 0) { notifications.finish(any(), any()) }
        acknowledgeUpload.complete(Unit)
        assertEquals("'/tmp/photo.png'", result.await())
        assertNull(coordinator.progress.value)
        verify { notifications.finish(1, 0) }
    }

    @Test
    fun `cancelling an active batch clears progress without reporting success or uploading its next file`() = runTest {
        val started = CompletableDeferred<Unit>()
        coEvery { transport.upload(any(), any(), any(), any()) } coAnswers {
            started.complete(Unit)
            awaitCancellation()
        }
        val result = async { coordinator.attach(listOf(file("a.png"), file("b.png")), "p1") }
        coordinator.pendingRequest.first { it != null }
        coordinator.confirmFolder("p1", false, null, "/tmp")
        started.await()
        result.cancelAndJoin()
        assertNull(coordinator.progress.value)
        verify { notifications.cancelled() }
        verify(exactly = 0) { notifications.finish(any(), any()) }
        coVerify(exactly = 0) { transport.upload(any(), any(), "/tmp/b.png", any()) }
    }

    @Test
    fun `a second attach cannot replace the first pending folder choice`() = runTest {
        val first = async { coordinator.attach(listOf(file("a.png")), "p1") }
        val originalRequest = coordinator.pendingRequest.first { it != null }
        val second = async { coordinator.attach(listOf(file("b.png")), "p1") }
        yield()
        assertSame(originalRequest, coordinator.pendingRequest.value)
        coordinator.confirmFolder("p1", false, null, "/first")
        assertEquals("'/first/a.png'", first.await())
        coordinator.pendingRequest.first { it?.fileName == "b.png" }
        coordinator.confirmFolder("p1", false, null, "/second")
        assertEquals("'/second/b.png'", second.await())
    }
}
