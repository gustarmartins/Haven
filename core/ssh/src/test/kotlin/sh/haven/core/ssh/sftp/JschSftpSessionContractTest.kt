package sh.haven.core.ssh.sftp

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.ssh.ConnectionConfig
import sh.haven.core.ssh.SshClient

/** [SftpSessionContractTest] on the JSch engine — the pre-#58 behaviour pin. */
class JschSftpSessionContractTest : SftpSessionContractTest() {

    private var client: SshClient? = null

    override fun openSession(host: String, port: Int, username: String, password: String): SftpSession {
        val c = SshClient()
        client = c
        runBlocking {
            c.connect(
                ConnectionConfig(
                    host = host,
                    port = port,
                    username = username,
                    authMethod = ConnectionConfig.AuthMethod.Password(password),
                ),
            )
        }
        return c.openSftpSession()
    }

    @Test(timeout = 30_000)
    fun `upload waits for the folder picker to release its channel`() = runBlocking {
        val sftp = session()
        Files.write(root.resolve("entry"), byteArrayOf(1))
        val listingStarted = CountDownLatch(1)
        val releaseListing = CountDownLatch(1)
        val uploadScheduled = CountDownLatch(1)
        val uploadStarted = CountDownLatch(1)
        val bytes = ByteArray(234_199) { it.toByte() }
        val listing = async(Dispatchers.IO) {
            sftp.list("/") {
                listingStarted.countDown()
                check(releaseListing.await(10, TimeUnit.SECONDS))
                ListResult.CONTINUE
            }
        }
        assertTrue(listingStarted.await(10, TimeUnit.SECONDS))
        val upload = async(Dispatchers.IO) {
            uploadScheduled.countDown()
            sftp.upload(bytes.inputStream(), bytes.size.toLong(), "/screenshot.png") { _, _ ->
                uploadStarted.countDown()
            }
        }
        try {
            assertTrue(uploadScheduled.await(5, TimeUnit.SECONDS))
            assertFalse(uploadStarted.await(500, TimeUnit.MILLISECONDS))
        } finally {
            releaseListing.countDown()
        }
        listing.await()
        upload.await()
        assertArrayEquals(bytes, Files.readAllBytes(root.resolve("screenshot.png")))
        assertEquals(bytes.size.toLong(), sftp.stat("/screenshot.png").size)
    }

    @After
    fun closeClient() {
        try { client?.close() } catch (_: Exception) { /* best effort */ }
    }
}
