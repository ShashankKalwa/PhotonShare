package app.photonshare

import app.photonshare.protocol.ProtocolCrypto
import app.photonshare.turbo.BrowserLinkFileItem
import app.photonshare.turbo.BrowserLinkUpload
import app.photonshare.turbo.LocalBrowserLinkServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

class BrowserLinkServerTest {

    @Test(timeout = 15_000)
    fun browserLinkEnforcesTokenPerDeviceApprovalAndDynamicFiles() {
        val dir = Files.createTempDirectory("ps-bl-bidi").toFile()
        val payload = "PhotonShare Browser Link bidirectional payload 123!".toByteArray(Charsets.UTF_8)
        val expectedSha = ProtocolCrypto.sha256Hex(payload)
        val uploaded = AtomicReference<BrowserLinkUpload?>()
        val pendingIp = AtomicReference<String?>()
        val server = LocalBrowserLinkServer(
            uploadTempDir = dir,
            maxUploadBytes = 2 * 1024 * 1024,
            onStatus = {},
            onDownloadProgress = { _, _ -> },
            onPendingDevice = { pendingIp.set(it) },
            onUploadComplete = { uploaded.set(it) }
        )
        try {
            val port = server.start(intArrayOf(0))

            // 1. Bad token rejected with 403
            val bad = URL("http://127.0.0.1:$port/WRONG1").openConnection() as HttpURLConnection
            assertEquals(403, bad.responseCode)
            bad.disconnect()

            // 2. Valid token returns waiting screen with security headers and hides file list
            val page = URL("http://127.0.0.1:$port/${server.token}").openConnection() as HttpURLConnection
            assertEquals(200, page.responseCode)
            assertEquals("nosniff", page.getHeaderField("X-Content-Type-Options"))
            assertEquals("no-store", page.getHeaderField("Cache-Control"))
            val waitHtml = page.inputStream.bufferedReader().readText()
            assertTrue(waitHtml.contains("Waiting for approval"))
            page.disconnect()
            assertEquals("127.0.0.1", pendingIp.get())

            // 3. Add a file dynamically AFTER the browser already connected
            val idx = server.nextIndex()
            server.addSharedFile(
                BrowserLinkFileItem(
                    index = idx,
                    displayName = "sample.txt",
                    safeName = "sample.txt",
                    mimeType = "text/plain",
                    sizeBytes = payload.size.toLong(),
                    sha256 = expectedSha,
                    openStream = { ByteArrayInputStream(payload) }
                )
            )

            // 4. Both download and upload are blocked before per-device approval
            val unapprovedStatus = URL("http://127.0.0.1:$port/${server.token}/status").openConnection() as HttpURLConnection
            val statusJsonBefore = unapprovedStatus.inputStream.bufferedReader().readText()
            assertTrue(statusJsonBefore.contains("\"approved\":false"))
            assertFalse(statusJsonBefore.contains("sample.txt"))
            unapprovedStatus.disconnect()

            val unapprovedDl = URL("http://127.0.0.1:$port/${server.token}/file/$idx").openConnection() as HttpURLConnection
            assertEquals(403, unapprovedDl.responseCode)
            unapprovedDl.disconnect()

            val unapprovedUp = URL("http://127.0.0.1:$port/${server.token}/upload?name=blocked.txt").openConnection() as HttpURLConnection
            unapprovedUp.requestMethod = "POST"
            unapprovedUp.doOutput = true
            unapprovedUp.setFixedLengthStreamingMode(4)
            unapprovedUp.outputStream.use { it.write("test".toByteArray()) }
            assertEquals(403, unapprovedUp.responseCode)
            unapprovedUp.disconnect()

            // 5. Once approved, BOTH download AND upload work inside the same session
            server.approveDevice("127.0.0.1")

            val dl = URL("http://127.0.0.1:$port/${server.token}/file/$idx").openConnection() as HttpURLConnection
            assertEquals(200, dl.responseCode)
            assertEquals(expectedSha, dl.getHeaderField("X-PhotonShare-Sha256"))
            assertTrue(dl.getHeaderField("Content-Disposition").contains("attachment"))
            assertArrayEquals(payload, dl.inputStream.readBytes())
            dl.disconnect()

            val upBytes = ByteArray(128 * 1024 + 33) { (it * 17).toByte() }
            val upSha = ProtocolCrypto.sha256Hex(upBytes)
            val up = URL("http://127.0.0.1:$port/${server.token}/upload?name=..%2F..%2Fevil.txt").openConnection() as HttpURLConnection
            up.requestMethod = "POST"
            up.doOutput = true
            up.setFixedLengthStreamingMode(upBytes.size)
            up.outputStream.use { it.write(upBytes) }
            assertEquals(200, up.responseCode)
            up.disconnect()

            val res = uploaded.get()
            assertNotNull(res)
            assertFalse(res!!.safeName.contains(".."))
            assertFalse(res.safeName.contains("/"))
            assertEquals(upSha, res.sha256)
            assertEquals(upBytes.size.toLong(), res.sizeBytes)
            assertArrayEquals(upBytes, res.tempFile.readBytes())

            // 6. Status endpoint exposes approved file list & valid JSON
            val okStatus = URL("http://127.0.0.1:$port/${server.token}/status").openConnection() as HttpURLConnection
            val statusJsonAfter = okStatus.inputStream.bufferedReader().readText()
            assertTrue(statusJsonAfter.contains("\"approved\":true"))
            assertTrue(statusJsonAfter.contains("sample.txt"))
            okStatus.disconnect()
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }

    @Test(timeout = 15_000)
    fun browserLinkBlocksDeniedDevice() {
        val dir = Files.createTempDirectory("ps-bl-deny").toFile()
        val server = LocalBrowserLinkServer(
            uploadTempDir = dir,
            maxUploadBytes = 1024 * 1024,
            onStatus = {},
            onDownloadProgress = { _, _ -> },
            onPendingDevice = {},
            onUploadComplete = {}
        )
        try {
            val port = server.start(intArrayOf(0))
            server.denyDevice("127.0.0.1")
            val blocked = URL("http://127.0.0.1:$port/${server.token}").openConnection() as HttpURLConnection
            assertEquals(403, blocked.responseCode)
            blocked.disconnect()
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }
}
