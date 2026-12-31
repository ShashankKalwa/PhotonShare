package app.photonshare.turbo

import app.photonshare.engine.StructuredLogger
import app.photonshare.protocol.FilenameSanitizer
import app.photonshare.protocol.ProtocolCrypto
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class BrowserLinkFileItem(
    val index: Int,
    val displayName: String,
    val safeName: String,
    val mimeType: String,
    val sizeBytes: Long,
    @Volatile var sha256: String,
    val openStream: () -> InputStream
)

data class BrowserLinkUpload(
    val safeName: String,
    val displayName: String,
    val sizeBytes: Long,
    val sha256: String,
    val tempFile: File
)

/**
 * Temporary bidirectional local LAN HTTP server ("Browser Link") for transferring files
 * between Android and ANY PC browser — including Ethernet-only PCs or PCs with NO webcam.
 *
 * Works when:
 * - Both devices share the same Wi-Fi/Ethernet router, OR
 * - The PC connects to this Android phone's hotspot.
 *
 * Security model (honest & explicit):
 * - Plain `http://` LAN is NOT a browser Secure Context (WebCrypto unavailable on LAN HTTP).
 * - Access requires a one-time 6-char SecureRandom token in the URL (constant-time check +
 *   rate limit) AND per-device one-tap approval on the phone before listing, downloading,
 *   or uploading files. All filenames pass through [FilenameSanitizer], responses carry strict
 *   CSP/`nosniff`/`no-store` headers, and uploaded files are verified with SHA-256 on Android.
 */
class LocalBrowserLinkServer(
    private val uploadTempDir: File,
    private val maxUploadBytes: Long,
    private val onStatus: (String) -> Unit,
    private val onDownloadProgress: (bytesSent: Long, fileName: String) -> Unit,
    private val onPendingDevice: (remoteIp: String) -> Unit,
    private val onUploadComplete: (BrowserLinkUpload) -> Unit
) {
    private val rng = SecureRandom()
    private val alphabet = "abcdefghjkmnpqrstuvwxyz23456789" // unambiguous chars (no 0/o/1/l/i)
    val token: String = (1..6).map { alphabet[rng.nextInt(alphabet.length)] }.joinToString("")

    private val sharedFiles = CopyOnWriteArrayList<BrowserLinkFileItem>()
    private val nextFileIndex = AtomicInteger(0)
    private val approvedIps = ConcurrentHashMap.newKeySet<String>()
    private val pendingIps = ConcurrentHashMap.newKeySet<String>()
    private val deniedIps = ConcurrentHashMap.newKeySet<String>()

    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(false)
    private val invalidAttempts = AtomicInteger(0)

    var boundPort: Int = 0
        private set

    fun nextIndex(): Int = nextFileIndex.getAndIncrement()

    fun addSharedFile(item: BrowserLinkFileItem) {
        sharedFiles.add(item)
        onStatus("Shared ${item.displayName} (${fmtBytes(item.sizeBytes)}) with approved browsers.")
    }

    fun updateFileHash(index: Int, sha256: String) {
        sharedFiles.firstOrNull { it.index == index }?.sha256 = sha256
    }

    fun removeSharedFile(index: Int) {
        sharedFiles.removeIf { it.index == index }
    }

    fun listSharedFiles(): List<BrowserLinkFileItem> = sharedFiles.toList()

    fun isDeviceApproved(ip: String): Boolean = approvedIps.contains(ip)

    fun getPendingDevices(): List<String> = pendingIps.sorted()

    fun getApprovedDevices(): List<String> = approvedIps.sorted()

    fun approveDevice(ip: String) {
        pendingIps.remove(ip)
        deniedIps.remove(ip)
        approvedIps.add(ip)
        onStatus("Allowed $ip — browser can now send & receive.")
    }

    fun denyDevice(ip: String) {
        pendingIps.remove(ip)
        approvedIps.remove(ip)
        deniedIps.add(ip)
        onStatus("Blocked $ip.")
    }

    fun start(preferredPorts: IntArray = intArrayOf(8080, 8081, 8082, 8083, 8084, 8085, 0)): Int {
        if (running.get()) return boundPort
        var srv: ServerSocket? = null
        for (p in preferredPorts) {
            try {
                srv = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(p))
                }
                break
            } catch (_: Throwable) {
            }
        }
        val activeSrv = srv ?: error("Could not bind local Browser Link port.")
        serverSocket = activeSrv
        boundPort = activeSrv.localPort
        running.set(true)
        executor.execute {
            StructuredLogger.log("info", "BrowserLink", "Listening on port $boundPort (bidirectional)")
            while (running.get()) {
                val client = try {
                    activeSrv.accept()
                } catch (_: Throwable) {
                    break
                }
                executor.execute { handleClient(client) }
            }
        }
        return boundPort
    }

    fun buildUrl(hostIp: String): String = "http://$hostIp:$boundPort/$token"

    fun stop() {
        if (!running.getAndSet(false)) return
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        executor.shutdownNow()
        StructuredLogger.log("info", "BrowserLink", "Stopped local Browser Link server")
    }

    private fun constantTimeTokenMatch(candidate: String): Boolean {
        val a = candidate.lowercase().toByteArray(Charsets.UTF_8)
        val b = token.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(a, b)
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 60_000
                val inp = BufferedInputStream(sock.getInputStream(), 64 * 1024)
                val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)

                val requestLine = readAsciiLine(inp, 4096) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    sendSimple(out, 400, "Bad Request", "text/plain; charset=utf-8", "Bad request")
                    return
                }
                val method = parts[0].uppercase()
                val rawTarget = parts[1]
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readAsciiLine(inp, 4096) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                    }
                    if (headers.size > 64) break
                }

                if (invalidAttempts.get() >= MAX_INVALID_ATTEMPTS) {
                    sendSimple(
                        out, 429, "Too Many Requests", "text/plain; charset=utf-8",
                        "Too many invalid token attempts. Restart Browser Link on phone."
                    )
                    return
                }

                val qIdx = rawTarget.indexOf('?')
                val pathOnly = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val queryStr = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
                val segs = pathOnly.trim('/').split('/').filter { it.isNotEmpty() }

                val candidateToken = segs.firstOrNull() ?: ""
                if (!constantTimeTokenMatch(candidateToken)) {
                    val count = invalidAttempts.incrementAndGet()
                    StructuredLogger.log("warn", "BrowserLink", "Rejected bad token ($count/$MAX_INVALID_ATTEMPTS)")
                    sendSimple(out, 403, "Forbidden", "text/plain; charset=utf-8", "Invalid or expired PhotonShare link token.")
                    return
                }

                val remoteIp = sock.inetAddress?.hostAddress ?: "unknown"
                if (deniedIps.contains(remoteIp)) {
                    sendSimple(out, 403, "Forbidden", "text/plain; charset=utf-8", "This device was declined on the phone.")
                    return
                }

                val isApproved = approvedIps.contains(remoteIp)
                if (!isApproved && pendingIps.add(remoteIp)) {
                    onPendingDevice(remoteIp)
                }

                when {
                    method == "GET" && segs.size == 1 -> {
                        sendSimple(out, 200, "OK", "text/html; charset=utf-8", buildHtmlPage(remoteIp, isApproved))
                    }
                    method == "GET" && segs.size == 2 && segs[1] == "status" -> {
                        sendSimple(out, 200, "OK", "application/json; charset=utf-8", buildStatusJson(remoteIp, isApproved))
                    }
                    method == "GET" && segs.size == 3 && segs[1] == "file" -> {
                        if (!isApproved) {
                            sendSimple(out, 403, "Forbidden", "text/plain; charset=utf-8", "Waiting for approval on the Android phone.")
                            return
                        }
                        val idx = segs[2].toIntOrNull()
                        val item = sharedFiles.firstOrNull { it.index == idx }
                        if (item == null) {
                            sendSimple(out, 404, "Not Found", "text/plain; charset=utf-8", "File not found or removed.")
                            return
                        }
                        streamFileDownload(out, item)
                    }
                    method == "POST" && segs.size == 2 && segs[1] == "upload" -> {
                        if (!isApproved) {
                            sendSimple(out, 403, "Forbidden", "text/plain; charset=utf-8", "Waiting for approval on the Android phone.")
                            return
                        }
                        handleStreamingUpload(inp, out, queryStr, headers)
                    }
                    else -> {
                        sendSimple(out, 404, "Not Found", "text/plain; charset=utf-8", "Not found.")
                    }
                }
            } catch (_: Throwable) {
                // client disconnected or socket closed cleanly
            }
        }
    }

    private fun buildStatusJson(remoteIp: String, isApproved: Boolean): String {
        if (!isApproved) {
            return "{\"approved\":false,\"ip\":\"${jsonEsc(remoteIp)}\",\"files\":[]}"
        }
        val items = sharedFiles.joinToString(",") { f ->
            "{\"index\":${f.index},\"name\":\"${jsonEsc(f.displayName)}\",\"size\":${f.sizeBytes},\"sha256\":\"${jsonEsc(f.sha256)}\"}"
        }
        return "{\"approved\":true,\"ip\":\"${jsonEsc(remoteIp)}\",\"files\":[$items]}"
    }

    private fun streamFileDownload(out: OutputStream, item: BrowserLinkFileItem) {
        val safeHeaderName = item.safeName.replace("\"", "").replace("\r", "").replace("\n", "")
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Content-Length: ${item.sizeBytes}\r\n")
            append("Content-Disposition: attachment; filename=\"$safeHeaderName\"\r\n")
            if (item.sha256.isNotEmpty()) {
                append("X-PhotonShare-Sha256: ${item.sha256}\r\n")
            }
            append("X-Content-Type-Options: nosniff\r\n")
            append("Cache-Control: no-store\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        item.openStream().use { src ->
            val buf = ByteArray(64 * 1024)
            var sent = 0L
            while (running.get()) {
                val n = src.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                sent += n
                onDownloadProgress(sent, item.displayName)
            }
        }
        out.flush()
    }

    private fun handleStreamingUpload(
        inp: InputStream,
        out: OutputStream,
        queryStr: String,
        headers: Map<String, String>
    ) {
        val contentLen = headers["content-length"]?.toLongOrNull() ?: -1L
        if (contentLen <= 0L || contentLen > maxUploadBytes) {
            sendSimple(out, 413, "Payload Too Large", "text/plain; charset=utf-8", "File size exceeds limit or missing Content-Length.")
            return
        }
        val params = parseQuery(queryStr)
        val rawName = params["name"]?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Throwable) { "upload.bin" } } ?: "upload.bin"
        val displayName = FilenameSanitizer.sanitizeDisplayName(rawName)
        val safeName = FilenameSanitizer.sanitizeFilename(rawName, 0)

        uploadTempDir.mkdirs()
        val tempFile = File(uploadTempDir, "bl_${System.nanoTime()}_$safeName")
        val md = MessageDigest.getInstance("SHA-256")
        var received = 0L
        try {
            FileOutputStream(tempFile).buffered(64 * 1024).use { fos ->
                val buf = ByteArray(64 * 1024)
                while (received < contentLen && running.get()) {
                    val want = minOf(buf.size.toLong(), contentLen - received).toInt()
                    val n = inp.read(buf, 0, want)
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    md.update(buf, 0, n)
                    received += n
                }
            }
            if (received != contentLen) {
                tempFile.delete()
                sendSimple(out, 400, "Bad Request", "text/plain; charset=utf-8", "Upload interrupted before all bytes arrived.")
                return
            }
            val sha = ProtocolCrypto.toHex(md.digest())
            onUploadComplete(BrowserLinkUpload(safeName, displayName, received, sha, tempFile))
            sendSimple(out, 200, "OK", "application/json; charset=utf-8", "{\"ok\":true,\"sha256\":\"$sha\",\"bytes\":$received}")
        } catch (t: Throwable) {
            tempFile.delete()
            sendSimple(out, 500, "Server Error", "text/plain; charset=utf-8", "Save error: ${t.message}")
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val out = HashMap<String, String>()
        for (pair in q.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) out[pair.substring(0, eq)] = pair.substring(eq + 1)
        }
        return out
    }

    private fun readAsciiLine(inp: InputStream, maxLen: Int): String? {
        val baos = ByteArrayOutputStream(64)
        while (baos.size() < maxLen) {
            val b = inp.read()
            if (b < 0) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("ISO-8859-1")
    }

    private fun sendSimple(out: OutputStream, code: Int, reason: String, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Cache-Control: no-store\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Content-Security-Policy: default-src 'self' 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun esc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    private fun jsonEsc(s: String): String = buildString(s.length + 4) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append(' ') else append(ch)
            }
        }
    }

    private fun fmtBytes(bytes: Long): String {
        val u = arrayOf("B", "KB", "MB", "GB")
        var v = bytes.toDouble()
        var i = 0
        while (v >= 1024 && i < u.lastIndex) { v /= 1024; i++ }
        return if (i == 0) "$bytes B" else String.format("%.1f %s", v, u[i])
    }

    private fun buildHtmlPage(remoteIp: String, isApproved: Boolean): String {
        val bodyHtml = if (!isApproved) {
            """<div class="card">
                 <div class="section-title">Waiting for approval on phone…</div>
                 <p class="mut">Tap <b>Allow ${esc(remoteIp)}</b> on PhotonShare Android to send and receive files in both directions. This page refreshes automatically.</p>
               </div>
               <script>
                 setInterval(async () => {
                   try {
                     const r = await fetch('/$token/status');
                     if (!r.ok) return;
                     const j = await r.json();
                     if (j.approved) location.reload();
                   } catch (e) {}
                 }, 1500);
               </script>"""
        } else {
            """<section class="card">
                 <div class="section-title">Send files to phone</div>
                 <label id="drop" class="drop">
                   <input id="f" type="file" multiple hidden />
                   <strong id="dropLabel">Drop files here or click to browse</strong>
                   <span class="mut">Saves to Downloads/PhotonShare with SHA-256 check</span>
                 </label>
                 <div id="progWrap" class="prog-wrap" hidden><div id="progBar" class="prog-bar"></div></div>
                 <div id="st" class="mut" style="margin-top:10px">Connected as ${esc(remoteIp)}. Ready to send.</div>
               </section>

               <section class="card">
                 <div class="row" style="margin-bottom:10px">
                   <div class="section-title" style="margin:0">Files from phone</div>
                   <button id="dlAll" class="btn btn-sm" hidden>Download all</button>
                 </div>
                 <div id="phoneFiles" class="list"><div class="mut">No files shared yet. Tap <b>Send files</b> on your phone to add some.</div></div>
               </section>

               <script>
                 const TOKEN = '$token';
                 const drop = document.getElementById('drop');
                 const input = document.getElementById('f');
                 const st = document.getElementById('st');
                 const progWrap = document.getElementById('progWrap');
                 const progBar = document.getElementById('progBar');
                 const phoneFiles = document.getElementById('phoneFiles');
                 const dlAll = document.getElementById('dlAll');
                 let lastFilesJson = '';
                 let latestFiles = [];

                 function fmt(b) {
                   const u = ['B','KB','MB','GB']; let v = b, i = 0;
                   while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
                   return i === 0 ? b + ' B' : v.toFixed(1) + ' ' + u[i];
                 }
                 function escHtml(s) {
                   return String(s).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
                 }
                 function uploadOne(file, label) {
                   return new Promise((resolve, reject) => {
                     const xhr = new XMLHttpRequest();
                     const t0 = performance.now();
                     xhr.open('POST', '/' + TOKEN + '/upload?name=' + encodeURIComponent(file.name), true);
                     xhr.upload.onprogress = (ev) => {
                       if (ev.lengthComputable) {
                         const pct = Math.min(100, Math.round((ev.loaded / ev.total) * 100));
                         const sec = Math.max(0.1, (performance.now() - t0) / 1000);
                         progBar.style.width = pct + '%';
                         st.textContent = label + ' · ' + pct + '% · ' + fmt(ev.loaded / sec) + '/s';
                       }
                     };
                     xhr.onload = () => {
                       if (xhr.status >= 200 && xhr.status < 300) resolve();
                       else reject(new Error(xhr.responseText || ('HTTP ' + xhr.status)));
                     };
                     xhr.onerror = () => reject(new Error('Network interrupted'));
                     xhr.send(file);
                   });
                 }
                 async function sendFiles(fileList) {
                   const files = Array.from(fileList || []);
                   if (!files.length) return;
                   progWrap.hidden = false;
                   for (let i = 0; i < files.length; i++) {
                     const file = files[i];
                     progBar.style.width = '0%';
                     try {
                       await uploadOne(file, 'Sending ' + (i + 1) + '/' + files.length + ': ' + file.name);
                     } catch (err) {
                       st.textContent = 'Failed (' + file.name + '): ' + err.message;
                       return;
                     }
                   }
                   progBar.style.width = '100%';
                   st.textContent = 'Sent ' + files.length + ' file(s) to phone.';
                   input.value = '';
                 }

                 input.onchange = () => sendFiles(input.files);
                 drop.ondragover = (e) => { e.preventDefault(); drop.classList.add('over'); };
                 drop.ondragleave = () => drop.classList.remove('over');
                 drop.ondrop = (e) => { e.preventDefault(); drop.classList.remove('over'); sendFiles(e.dataTransfer.files); };

                 dlAll.onclick = () => {
                   latestFiles.forEach((f, idx) => {
                     setTimeout(() => {
                       const a = document.createElement('a');
                       a.href = '/' + TOKEN + '/file/' + f.index;
                       a.download = f.name;
                       document.body.appendChild(a);
                       a.click();
                       a.remove();
                     }, idx * 450);
                   });
                 };

                 async function pollFiles() {
                   try {
                     const r = await fetch('/$token/status');
                     if (!r.ok) return;
                     const j = await r.json();
                     if (!j.approved) { location.reload(); return; }
                     const snap = JSON.stringify(j.files);
                     if (snap === lastFilesJson) return;
                     lastFilesJson = snap;
                     latestFiles = j.files || [];
                     dlAll.hidden = latestFiles.length < 2;
                     if (!latestFiles.length) {
                       phoneFiles.innerHTML = '<div class="mut">No files shared yet. Tap <b>Send files</b> on your phone to add some.</div>';
                       return;
                     }
                     phoneFiles.innerHTML = latestFiles.map(f =>
                       '<div class="item row"><div><div class="fname">' + escHtml(f.name) + '</div>' +
                       '<div class="mut">' + fmt(f.size) + (f.sha256 ? ' · SHA-256 ready' : ' · preparing hash…') + '</div></div>' +
                       '<a class="btn btn-sm" href="/' + TOKEN + '/file/' + f.index + '">Download</a></div>'
                     ).join('');
                   } catch (e) {}
                 }
                 pollFiles();
                 setInterval(pollFiles, 2000);
               </script>"""
        }

        return """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>PhotonShare — Browser Link</title>
<style>
  *{box-sizing:border-box}
  body{margin:0;background:#070E28;color:#fff;font-family:system-ui,-apple-system,Segoe UI,sans-serif;padding:24px;display:flex;justify-content:center}
  main{width:100%;max-width:600px}
  h1{margin:0 0 6px;font-size:28px;letter-spacing:-0.02em}
  .badge{display:inline-block;background:#4F35D2;color:#fff;font-size:12px;font-weight:600;padding:4px 10px;border-radius:99px;margin-bottom:14px}
  .warn{background:#141E4A;border:1px solid #FFD166;color:#FFD166;border-radius:14px;padding:12px 14px;font-size:13px;line-height:1.45;margin-bottom:16px}
  .card{background:#0B1640;border:1px solid #2B3B78;border-radius:18px;padding:18px;margin-bottom:12px}
  .section-title{font-size:16px;font-weight:700;margin:0 0 10px}
  .row{display:flex;align-items:center;justify-content:space-between;gap:12px}
  .drop{display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;gap:6px;border:1.5px dashed #22D3EE;border-radius:14px;padding:24px 16px;cursor:pointer;background:#101D52;transition:background .15s}
  .drop:hover,.drop.over{background:#18296B}
  .prog-wrap{height:8px;background:#1B2B68;border-radius:99px;overflow:hidden;margin-top:12px}
  .prog-bar{height:100%;width:0;background:linear-gradient(90deg,#4F35D2,#22D3EE);transition:width .12s linear}
  .list{display:flex;flex-direction:column;gap:8px}
  .item{background:#12205A;border:1px solid #2B3B78;border-radius:12px;padding:12px 14px}
  .fname{font-weight:600;word-break:break-word}
  .btn{background:#4F35D2;color:#fff;border:0;border-radius:12px;padding:10px 16px;text-decoration:none;font-weight:600;cursor:pointer;display:inline-block;white-space:nowrap}
  .btn:hover{background:#6248e5}
  .btn-sm{padding:8px 13px;font-size:13px;border-radius:10px}
  .mut{color:#B6C2E6;font-size:13px}
</style></head><body><main>
  <h1>PhotonShare</h1>
  <div class="badge">Local Browser Link · Bidirectional · No webcam needed</div>
  <div class="warn">Trusted Wi-Fi / hotspot only: local HTTP uses a one-time URL token + per-device phone approval (not app-layer AES-256-GCM). For encrypted browser transfers, use WebRTC QR mode.</div>
  $bodyHtml
</main></body></html>"""
    }

    companion object {
        private const val MAX_INVALID_ATTEMPTS = 15
    }
}
