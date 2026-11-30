package com.stvault.app.core

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

data class LanUploadEvent(
    val fileName: String,
    val status: String, // "imported" | "duplicate" | "skipped" | "error"
    val detail: String,
    val tags: List<String>,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * Ephemeral LAN HTTP server for PC-to-Phone drag-and-drop bulk hoarding.
 * Runs ONLY while LanUploadActivity is open and stops immediately on close.
 */
class LanUploadServer(
    private val appContext: Context,
    private val onFileEvent: (LanUploadEvent) -> Unit
) {

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var boundPort: Int = 0
        private set

    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    fun start(): Int {
        if (isRunning) return boundPort
        val anyAddr = InetAddress.getByName("0.0.0.0")
        for (port in 18920..18929) {
            try {
                val ss = ServerSocket(port, 32, anyAddr)
                serverSocket = ss
                boundPort = port
                isRunning = true
                pool.execute { acceptLoop(ss) }
                return port
            } catch (_: Exception) {
            }
        }
        return -1
    }

    fun stop() {
        isRunning = false
        boundPort = 0
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (isRunning && !ss.isClosed) {
            try {
                val client = ss.accept()
                pool.execute { handleClient(client) }
            } catch (_: Exception) {
                if (!isRunning) break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 120_000
            val inp = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()

            val requestLine = readLine(inp) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullTarget = parts[1]
            val path = fullTarget.substringBefore("?")
            val queryStr = fullTarget.substringAfter("?", "")

            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(inp) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            if (method == "OPTIONS") {
                writeHttp(out, 204, "No Content", "text/plain; charset=utf-8", ByteArray(0))
                return
            }

            if (method == "GET" && (path == "/" || path == "/index.html")) {
                val htmlBytes = WEB_UI_HTML.toByteArray(Charsets.UTF_8)
                writeHttp(out, 200, "OK", "text/html; charset=utf-8", htmlBytes)
                return
            }

            if (method == "POST" && path == "/api/upload") {
                val params = parseQuery(queryStr)
                val rawName = params["name"].orEmpty().trim().ifBlank { "upload_${System.currentTimeMillis()}.json" }
                val cleanName = rawName.substringAfterLast('/').substringAfterLast('\\').ifBlank { rawName }
                val rawTags = params["tags"].orEmpty().trim()
                val tags = if (rawTags.isBlank()) emptyList() else {
                    rawTags.split(Regex("""[\s,，、;；]+"""))
                        .map { it.trim().trimStart('#').trim('/') }
                        .filter { it.isNotBlank() }
                        .distinct()
                }

                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                if (contentLength <= 0) {
                    val err = JSONObject().apply { put("ok", false); put("status", "skipped"); put("message", "空文件") }
                    writeHttp(out, 400, "Bad Request", "application/json; charset=utf-8", err.toString().toByteArray(Charsets.UTF_8))
                    return
                }
                if (contentLength > MAX_UPLOAD_BYTES) {
                    val err = JSONObject().apply { put("ok", false); put("status", "skipped"); put("message", "单文件超过 50MB 限制") }
                    writeHttp(out, 413, "Payload Too Large", "application/json; charset=utf-8", err.toString().toByteArray(Charsets.UTF_8))
                    onFileEvent(LanUploadEvent(cleanName, "skipped", "超过 50MB", tags))
                    return
                }

                val bytes = readExact(inp, contentLength)
                val summary = SmartImportSummary()
                try {
                    SmartImporter.importBytes(
                        context = appContext,
                        bytes = bytes,
                        fileName = cleanName,
                        sourceRef = "lan_upload",
                        extraTags = tags,
                        summary = summary
                    )
                } catch (e: Exception) {
                    val msg = e.message ?: "导入失败"
                    val err = JSONObject().apply { put("ok", false); put("status", "error"); put("message", msg) }
                    writeHttp(out, 500, "Internal Server Error", "application/json; charset=utf-8", err.toString().toByteArray(Charsets.UTF_8))
                    onFileEvent(LanUploadEvent(cleanName, "error", msg, tags))
                    return
                }

                val status = when {
                    summary.totalImported > 0 -> "imported"
                    summary.duplicates > 0 -> "duplicate"
                    else -> "skipped"
                }
                val detail = when (status) {
                    "imported" -> summary.formatMessage()
                    "duplicate" -> "已在库中（重复跳过）"
                    else -> "未识别的酒馆资源"
                }
                if (status == "imported") {
                    AppLogManager.record(
                        appContext,
                        AppLogManager.CAT_INBOX,
                        "入库",
                        cleanName,
                        detail = detail + if (tags.isNotEmpty()) " · 标签：${tags.joinToString(" ")}" else "",
                        source = "电脑局域网"
                    )
                }
                onFileEvent(LanUploadEvent(cleanName, status, detail, tags))

                val resp = JSONObject().apply {
                    put("ok", true)
                    put("status", status)
                    put("message", detail)
                    put("imported", summary.totalImported)
                    put("duplicates", summary.duplicates)
                }
                writeHttp(out, 200, "OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
                return
            }

            writeHttp(out, 404, "Not Found", "text/plain; charset=utf-8", "Not Found".toByteArray(Charsets.UTF_8))
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        val map = HashMap<String, String>()
        if (q.isBlank()) return map
        for (pair in q.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun readLine(inp: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = inp.read()
            if (b == -1) {
                return if (buf.size() == 0) null else String(buf.toByteArray(), Charsets.UTF_8)
            }
            if (b == '\n'.code) {
                val arr = buf.toByteArray()
                val len = if (prev == '\r'.code && arr.isNotEmpty()) arr.size - 1 else arr.size
                return String(arr, 0, len, Charsets.UTF_8)
            }
            buf.write(b)
            prev = b
        }
    }

    private fun readExact(inp: BufferedInputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = inp.read(out, read, length - read)
            if (n <= 0) break
            read += n
        }
        return if (read == length) out else out.copyOf(read)
    }

    private fun writeHttp(out: OutputStream, code: Int, reason: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.UTF_8))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    companion object {
        private const val MAX_UPLOAD_BYTES = 50 * 1024 * 1024

        /**
         * Returns candidate local IPv4 addresses sorted by priority (Wi-Fi LAN first, then Tailscale/other).
         */
        fun detectLocalIpv4Addresses(): List<Pair<String, String>> {
            val results = mutableListOf<Pair<String, String>>()
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                while (ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name.orEmpty().lowercase()
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (ip.startsWith("169.254.") || ip.startsWith("127.")) continue
                            val label = when {
                                name.contains("wlan") || name.contains("wifi") -> "Wi-Fi 局域网"
                                ip.startsWith("100.") -> "Tailscale / 虚拟网"
                                ip.startsWith("192.168.") -> "局域网"
                                else -> name
                            }
                            results.add(label to ip)
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return results.sortedBy { (label, ip) ->
                when {
                    label == "Wi-Fi 局域网" && ip.startsWith("192.168.") -> 0
                    ip.startsWith("192.168.") -> 1
                    ip.startsWith("10.") -> 2
                    ip.startsWith("100.") -> 3
                    else -> 4
                }
            }.distinctBy { it.second }
        }

        private val WEB_UI_HTML = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>酒馆匣 · 电脑传文件</title>
<style>
  :root { --bg:#f7f7f8; --card:#ffffff; --text:#18181b; --muted:#71717a; --border:#e4e4e7; --accent:#18181b; --ok:#16a34a; --dup:#d97706; --err:#dc2626; }
  @media (prefers-color-scheme: dark) {
    :root { --bg:#0f0f12; --card:#18181c; --text:#f4f4f5; --muted:#a1a1aa; --border:#27272a; --accent:#f4f4f5; }
  }
  * { box-sizing: border-box; }
  body { margin:0; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", sans-serif; background:var(--bg); color:var(--text); }
  .wrap { max-width: 760px; margin: 32px auto; padding: 0 20px 48px; }
  h1 { font-size: 22px; margin: 0 0 6px; }
  .sub { color: var(--muted); font-size: 13.5px; margin: 0 0 20px; }
  .card { background: var(--card); border: 1px solid var(--border); border-radius: 16px; padding: 20px; margin-bottom: 16px; }
  .row { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
  label { font-size: 13px; color: var(--muted); display: block; margin-bottom: 6px; }
  input[type="text"] { width: 100%; padding: 10px 12px; border-radius: 10px; border: 1px solid var(--border); background: var(--bg); color: var(--text); font-size: 14px; outline: none; }
  input[type="text"]:focus { border-color: var(--accent); }
  .drop { border: 2px dashed var(--border); border-radius: 16px; padding: 44px 20px; text-align: center; cursor: pointer; transition: 0.15s; background: var(--bg); }
  .drop.over { border-color: var(--accent); opacity: 0.85; }
  .drop-title { font-size: 16px; font-weight: 600; margin-bottom: 8px; }
  .drop-hint { font-size: 13px; color: var(--muted); margin-bottom: 18px; }
  .btn { display: inline-flex; align-items: center; justify-content: center; padding: 9px 16px; border-radius: 10px; border: 1px solid var(--border); background: var(--card); color: var(--text); font-size: 13.5px; font-weight: 600; cursor: pointer; }
  .btn.primary { background: var(--accent); color: var(--bg); border-color: var(--accent); }
  .btn:hover { opacity: 0.88; }
  .stats { display: flex; gap: 16px; font-size: 13px; color: var(--muted); margin-bottom: 12px; flex-wrap: wrap; }
  .stats b { color: var(--text); }
  .list { display: flex; flex-direction: column; gap: 8px; max-height: 420px; overflow-y: auto; }
  .item { display: flex; justify-content: space-between; align-items: center; gap: 12px; padding: 10px 12px; border-radius: 10px; border: 1px solid var(--border); background: var(--bg); font-size: 13px; }
  .fname { font-weight: 600; word-break: break-all; }
  .badge { flex-shrink: 0; font-size: 12px; font-weight: 600; padding: 3px 8px; border-radius: 6px; }
  .b-ok { color: var(--ok); }
  .b-dup { color: var(--dup); }
  .b-err { color: var(--err); }
  .b-wait { color: var(--muted); }
</style>
</head>
<body>
<div class="wrap">
  <h1>酒馆匣 · 电脑批量传文件</h1>
  <p class="sub">电脑 QQ 群文件勾选批量下载后，直接把文件或整个文件夹拖到下面，手机自动分类、去重并打标签入库。</p>

  <div class="card">
    <label for="tags">统一分类标签（可选，多个标签用空格隔开，例如：作者/某某 古风）</label>
    <input id="tags" type="text" placeholder="留空则按默认规则入库" autocomplete="off">
  </div>

  <div class="card">
    <div id="drop" class="drop">
      <div class="drop-title">把文件或整个文件夹拖到这里</div>
      <div class="drop-hint">支持 JSON 美化 / 预设 / 世界书 / 正则 / PNG 角色卡 / ZIP 压缩包 / HTML / TXT</div>
      <div class="row" style="justify-content:center;">
        <button class="btn primary" id="btnFiles" type="button">选择多个文件</button>
        <button class="btn" id="btnDir" type="button">选择整个文件夹</button>
      </div>
      <input id="fileInput" type="file" multiple hidden>
      <input id="dirInput" type="file" webkitdirectory directory multiple hidden>
    </div>
  </div>

  <div class="card" id="resultCard" style="display:none;">
    <div class="stats">
      <span>总计 <b id="sTotal">0</b></span>
      <span>已入库 <b id="sOk" style="color:var(--ok)">0</b></span>
      <span>重复跳过 <b id="sDup" style="color:var(--dup)">0</b></span>
      <span>未识别/失败 <b id="sSkip" style="color:var(--err)">0</b></span>
    </div>
    <div id="list" class="list"></div>
  </div>
</div>
<script>
const drop = document.getElementById('drop');
const fileInput = document.getElementById('fileInput');
const dirInput = document.getElementById('dirInput');
const tagsInput = document.getElementById('tags');
const listEl = document.getElementById('list');
const resultCard = document.getElementById('resultCard');
let cTotal = 0, cOk = 0, cDup = 0, cSkip = 0;

document.getElementById('btnFiles').onclick = (e) => { e.stopPropagation(); fileInput.click(); };
document.getElementById('btnDir').onclick = (e) => { e.stopPropagation(); dirInput.click(); };
drop.onclick = () => fileInput.click();

fileInput.onchange = () => { enqueueFiles(Array.from(fileInput.files)); fileInput.value = ''; };
dirInput.onchange = () => { enqueueFiles(Array.from(dirInput.files)); dirInput.value = ''; };

drop.ondragover = (e) => { e.preventDefault(); drop.classList.add('over'); };
drop.ondragleave = () => drop.classList.remove('over');
drop.ondrop = async (e) => {
  e.preventDefault();
  drop.classList.remove('over');
  const items = Array.from(e.dataTransfer.items || []);
  const files = [];
  async function walkEntry(entry) {
    if (!entry) return;
    if (entry.isFile) {
      await new Promise(res => entry.file(f => { files.push(f); res(); }, () => res()));
    } else if (entry.isDirectory) {
      const reader = entry.createReader();
      await new Promise(res => {
        const readBatch = () => reader.readEntries(async entries => {
          if (!entries.length) return res();
          for (const ent of entries) await walkEntry(ent);
          readBatch();
        }, () => res());
        readBatch();
      });
    }
  }
  if (items.length && items[0].webkitGetAsEntry) {
    for (const it of items) await walkEntry(it.webkitGetAsEntry());
  } else {
    files.push(...Array.from(e.dataTransfer.files || []));
  }
  enqueueFiles(files);
};

function updateStats() {
  document.getElementById('sTotal').textContent = cTotal;
  document.getElementById('sOk').textContent = cOk;
  document.getElementById('sDup').textContent = cDup;
  document.getElementById('sSkip').textContent = cSkip;
}

let queue = [];
let uploading = false;

function enqueueFiles(files) {
  if (!files.length) return;
  resultCard.style.display = 'block';
  const tags = tagsInput.value.trim();
  for (const f of files) {
    if (!f.size) continue;
    cTotal++;
    const row = document.createElement('div');
    row.className = 'item';
    const nameEl = document.createElement('div');
    nameEl.className = 'fname';
    nameEl.textContent = f.name;
    const badge = document.createElement('div');
    badge.className = 'badge b-wait';
    badge.textContent = '排队中...';
    row.appendChild(nameEl);
    row.appendChild(badge);
    listEl.prepend(row);
    queue.push({ file: f, tags, badge });
  }
  updateStats();
  if (!uploading) processQueue();
}

async function processQueue() {
  uploading = true;
  while (queue.length) {
    const job = queue.shift();
    job.badge.textContent = '上传中...';
    try {
      const qs = 'name=' + encodeURIComponent(job.file.name) + '&tags=' + encodeURIComponent(job.tags);
      const resp = await fetch('/api/upload?' + qs, {
        method: 'POST',
        headers: { 'Content-Type': 'application/octet-stream' },
        body: job.file
      });
      const data = await resp.json();
      if (data.status === 'imported') {
        cOk++;
        job.badge.className = 'badge b-ok';
        job.badge.textContent = '✓ ' + (data.message || '已入库');
      } else if (data.status === 'duplicate') {
        cDup++;
        job.badge.className = 'badge b-dup';
        job.badge.textContent = '重复跳过';
      } else {
        cSkip++;
        job.badge.className = 'badge b-err';
        job.badge.textContent = data.message || '已跳过';
      }
    } catch (err) {
      cSkip++;
      job.badge.className = 'badge b-err';
      job.badge.textContent = '网络中断';
    }
    updateStats();
  }
  uploading = false;
}
</script>
</body>
</html>
        """.trimIndent()
    }
}
