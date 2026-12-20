package com.moxia.studio

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.*
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import android.widget.EditText
import android.widget.FrameLayout
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileInputStream
import java.nio.charset.Charset
import java.util.zip.ZipInputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import android.provider.OpenableColumns
import android.text.InputType
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var lastBackPressTime = 0L
    private var safeTopPx = 0
    private var safeBottomPx = 0
    private var kbHeightPx = 0
    private var pendingSaveBytes: ByteArray? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = result.data!!
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        } ?: data.data?.let { uris.add(it) }
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val saveDocLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { os ->
                    pendingSaveBytes?.let { os.write(it) }
                }
                Toast.makeText(this, "文件已保存成功", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "保存失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
        pendingSaveBytes = null
    }


    private var pendingNativeBookCat: String = "shelf_default"
    private val pendingNativeImports = ConcurrentHashMap<String, String>()
    private val ioExecutor = java.util.concurrent.Executors.newCachedThreadPool()

    private val nativeBookPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK || result.data == null) return@registerForActivityResult
        val data = result.data!!
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        } ?: data.data?.let { uris.add(it) }
        if (uris.isEmpty()) return@registerForActivityResult
        val targetCat = pendingNativeBookCat
        Thread {
            processNativeBookUris(uris, targetCat)
        }.start()
    }

    private val nativeComicPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK || result.data == null) return@registerForActivityResult
        val data = result.data!!
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        } ?: data.data?.let { uris.add(it) }
        if (uris.isEmpty()) return@registerForActivityResult
        Thread {
            processNativeComicUris(uris)
        }.start()
    }

    private fun queryDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Throwable) {}
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "imported_file" } ?: "imported_file"
    }

    private fun evalJsOnUi(script: String) {
        runOnUiThread {
            try {
                if (::webView.isInitialized) webView.evaluateJavascript(script, null)
            } catch (_: Throwable) {}
        }
    }

    private fun notifyJsToast(msg: String) {
        val q = JSONObject.quote(msg)
        evalJsOnUi("if(typeof showToast==='function')showToast($q);")
    }

    private fun promptPdfPasswordBlocking(fileName: String, attempt: Int): String? {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<String?>(null)
        runOnUiThread {
            try {
                val input = EditText(this@MainActivity).apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    hint = if (attempt == 0) "请输入 PDF 打开密码" else "密码错误，请重新输入"
                    isSingleLine = true
                }
                val wrap = FrameLayout(this@MainActivity).apply {
                    val pad = (18 * resources.displayMetrics.density).toInt()
                    setPadding(pad, pad / 2, pad, 0)
                    addView(input)
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("🔒 解密 PDF 文档")
                    .setMessage("《$fileName》受密码保护，输入一次密码后将自动保存无密码副本，以后直接秒开。")
                    .setView(wrap)
                    .setCancelable(false)
                    .setPositiveButton("解密并导入") { _, _ ->
                        resultRef.set(input.text.toString())
                        latch.countDown()
                    }
                    .setNegativeButton("取消") { _, _ ->
                        resultRef.set(null)
                        latch.countDown()
                    }
                    .show()
            } catch (_: Throwable) {
                latch.countDown()
            }
        }
        try { latch.await() } catch (_: InterruptedException) {}
        return resultRef.get()
    }

    private fun countPagesNativePdf(file: File): Int {
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { it.pageCount }
            }
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * Validates, unlocks permission-locked PDFs silently, prompts for password on encrypted PDFs,
     * and repairs malformed PDFs using PDFBox-Android temp-file mode (low RAM even for 500MB PDFs).
     */
    private fun prepareAndUnlockPdfFile(pdfFile: File, displayName: String, allowPasswordPrompt: Boolean): Pair<Int, String?> {
        // Fast path: system PdfRenderer opens clean unencrypted PDF directly in milliseconds
        val fastCount = countPagesNativePdf(pdfFile)
        if (fastCount > 0) return Pair(fastCount, null)

        // Slow/repair path: use PDFBox-Android with disk temp cache
        val tempOut = File(pdfFile.parentFile, pdfFile.name + ".unlocked.tmp")
        var password = ""
        var attempt = 0
        while (attempt < 4) {
            try {
                if (attempt == 0) {
                    notifyJsToast("🔧 正在检测/修复 PDF 结构与权限锁...")
                }
                PDDocument.load(pdfFile, password, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                    val pages = doc.numberOfPages
                    if (pages <= 0) return Pair(0, "该 PDF 页面数为 0 或文件损坏")
                    if (doc.isEncrypted) {
                        doc.setAllSecurityToBeRemoved(true)
                    }
                    doc.save(tempOut)
                    if (tempOut.exists() && tempOut.length() > 0L) {
                        pdfFile.delete()
                        tempOut.renameTo(pdfFile)
                    }
                    val verified = countPagesNativePdf(pdfFile)
                    return Pair(if (verified > 0) verified else pages, null)
                }
            } catch (_: InvalidPasswordException) {
                if (!allowPasswordPrompt) {
                    return Pair(0, "该 PDF 需要打开密码")
                }
                val entered = promptPdfPasswordBlocking(displayName, attempt)
                if (entered == null) {
                    return Pair(0, "已取消解密《$displayName》")
                }
                password = entered
                attempt++
            } catch (e: Throwable) {
                if (tempOut.exists()) tempOut.delete()
                return Pair(0, "PDF 解析失败：${e.message ?: "文件已损坏或格式不支持"}")
            }
        }
        if (tempOut.exists()) tempOut.delete()
        return Pair(0, "密码连续错误，已取消导入")
    }

    private fun openZipFileSafe(file: File): java.util.zip.ZipFile {
        val charsets = listOf(Charsets.UTF_8, Charset.forName("GB18030"), Charsets.ISO_8859_1)
        var lastErr: Throwable? = null
        for (cs in charsets) {
            var zf: java.util.zip.ZipFile? = null
            try {
                zf = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    java.util.zip.ZipFile(file, cs)
                } else {
                    java.util.zip.ZipFile(file)
                }
                val en = zf.entries()
                while (en.hasMoreElements()) { en.nextElement().name }
                return zf
            } catch (t: Throwable) {
                try { zf?.close() } catch (_: Throwable) {}
                lastErr = t
            }
        }
        throw lastErr ?: IllegalStateException("无法打开压缩包")
    }

    private fun parseTxtFileStreaming(file: File, fileName: String): JSONObject? {
        return try {
            val title = fileName.substringBeforeLast('.')
            val chapters = org.json.JSONArray()
            val chapRegex = Regex("^\\s*(第[0-9一二三四五六七八九十百千万零两〇]+[章节回卷集部篇]|Chapter\\s+\\d+).*$", RegexOption.IGNORE_CASE)
            var curTitle = "正文"
            val sb = StringBuilder(16384)
            var totalChars = 0
            fun flushChapter() {
                val txt = sb.toString().trim()
                if (txt.isNotEmpty()) {
                    chapters.put(JSONObject().put("title", curTitle).put("content", txt))
                    totalChars += txt.length
                }
                sb.setLength(0)
            }
            val head = ByteArray(4096)
            val headLen = FileInputStream(file).use { it.read(head) }.coerceAtLeast(0)
            val charset = try {
                val dec = Charsets.UTF_8.newDecoder()
                dec.decode(java.nio.ByteBuffer.wrap(head, 0, headLen))
                Charsets.UTF_8
            } catch (_: Throwable) {
                java.nio.charset.Charset.forName("GB18030")
            }
            java.io.BufferedReader(java.io.InputStreamReader(FileInputStream(file), charset), 65536).use { br ->
                var line = br.readLine()
                var partIdx = 1
                while (line != null) {
                    if (line.length < 60 && chapRegex.matches(line)) {
                        flushChapter()
                        curTitle = line.trim()
                        partIdx = 1
                    } else {
                        sb.append(line).append('\n')
                        if (sb.length >= 16000) {
                            val t = if (partIdx == 1) curTitle else "$curTitle ($partIdx)"
                            val txt = sb.toString().trim()
                            if (txt.isNotEmpty()) {
                                chapters.put(JSONObject().put("title", t).put("content", txt))
                                totalChars += txt.length
                                partIdx++
                            }
                            sb.setLength(0)
                        }
                    }
                    line = br.readLine()
                }
            }
            flushChapter()
            if (chapters.length() == 0) return null
            JSONObject()
                .put("title", title)
                .put("author", "")
                .put("coverUrl", "")
                .put("wordCount", totalChars)
                .put("chapters", chapters)
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseEpubFileStreaming(file: File, fileName: String): JSONObject? {
        return try {
            openZipFileSafe(file).use { zf ->
                val entryMap = HashMap<String, java.util.zip.ZipEntry>()
                val entryLowerMap = HashMap<String, java.util.zip.ZipEntry>()
                run {
                    val en = zf.entries()
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        if (!e.isDirectory) {
                            val norm = e.name.trimStart('/')
                            entryMap[norm] = e
                            entryLowerMap[norm.lowercase()] = e
                        }
                    }
                }
                fun findZipEntry(rawPath: String): java.util.zip.ZipEntry? {
                    val clean = rawPath.substringBefore('#').substringBefore('?')
                    val decoded = try { java.net.URLDecoder.decode(clean.replace("+", "%2B"), "UTF-8") } catch (_: Throwable) { clean }
                    val parts = mutableListOf<String>()
                    for (seg in decoded.replace('\\', '/').split('/')) {
                        if (seg.isEmpty() || seg == ".") continue
                        if (seg == "..") { if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex) }
                        else parts.add(seg)
                    }
                    val norm = parts.joinToString("/")
                    return zf.getEntry(norm) ?: entryMap[norm] ?: entryLowerMap[norm.lowercase()]
                }
                fun readEntryText(name: String, maxBytes: Int = 2_000_000): String? {
                    val entry = findZipEntry(name) ?: return null
                    return zf.getInputStream(entry).use { ins ->
                        val baos = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16384)
                        var total = 0
                        var r = ins.read(buf)
                        while (r > 0 && total < maxBytes) {
                            baos.write(buf, 0, r)
                            total += r
                            r = ins.read(buf)
                        }
                        String(baos.toByteArray(), Charsets.UTF_8)
                    }
                }
                var opfPath = ""
                readEntryText("META-INF/container.xml")?.let { cXml ->
                    Regex("full-path\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(cXml)?.let {
                        opfPath = it.groupValues[1]
                    }
                }
                if (opfPath.isEmpty()) {
                    val en = zf.entries()
                    while (en.hasMoreElements()) {
                        val name = en.nextElement().name
                        if (name.lowercase().endsWith(".opf")) { opfPath = name; break }
                    }
                }
                val baseDir = if (opfPath.contains('/')) opfPath.substringBeforeLast('/') + "/" else ""
                var title = fileName.substringBeforeLast('.')
                var author = ""
                val chapterPaths = mutableListOf<String>()
                if (opfPath.isNotEmpty()) {
                    val opfXml = readEntryText(opfPath) ?: ""
                    Regex("<dc:title[^>]*>([\\s\\S]*?)</dc:title>", RegexOption.IGNORE_CASE).find(opfXml)?.let {
                        val t = it.groupValues[1].replace(Regex("<[^>]+>"), "").trim()
                        if (t.isNotEmpty()) title = t
                    }
                    Regex("<dc:creator[^>]*>([\\s\\S]*?)</dc:creator>", RegexOption.IGNORE_CASE).find(opfXml)?.let {
                        author = it.groupValues[1].replace(Regex("<[^>]+>"), "").trim()
                    }
                    val manifest = mutableMapOf<String, String>()
                    Regex("<item\\b([^>]+)>", RegexOption.IGNORE_CASE).findAll(opfXml).forEach { m ->
                        val attrs = m.groupValues[1]
                        val id = Regex("id\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(1) ?: ""
                        val href = Regex("href\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(1) ?: ""
                        if (id.isNotEmpty() && href.isNotEmpty()) manifest[id] = baseDir + href
                    }
                    Regex("<itemref\\b[^>]*idref\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).findAll(opfXml).forEach { m ->
                        manifest[m.groupValues[1]]?.let { chapterPaths.add(it) }
                    }
                }
                if (chapterPaths.isEmpty()) {
                    val en = zf.entries()
                    while (en.hasMoreElements()) {
                        val name = en.nextElement().name
                        val low = name.lowercase()
                        if (low.endsWith(".xhtml") || low.endsWith(".html") || low.endsWith(".htm")) {
                            chapterPaths.add(name)
                        }
                    }
                    chapterPaths.sort()
                }
                val chapters = org.json.JSONArray()
                var totalChars = 0
                for ((idx, path) in chapterPaths.withIndex()) {
                    val rawHtml = readEntryText(path) ?: continue
                    val chTitle = Regex("<(?:h1|h2|h3|title)[^>]*>([\\s\\S]*?)</(?:h1|h2|h3|title)>", RegexOption.IGNORE_CASE)
                        .find(rawHtml)?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")?.trim()
                        ?.ifBlank { "第 ${idx + 1} 节" } ?: "第 ${idx + 1} 节"
                    val plain = rawHtml
                        .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
                        .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), "")
                        .replace(Regex("</?(?:p|div|br|h[1-6]|li|tr)[^>]*>", RegexOption.IGNORE_CASE), "\n")
                        .replace(Regex("<[^>]+>"), "")
                        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                        .replace(Regex("\n{3,}"), "\n\n")
                        .trim()
                    if (plain.length < 8) continue
                    chapters.put(JSONObject().put("title", chTitle).put("content", plain))
                    totalChars += plain.length
                }
                if (chapters.length() == 0) return null
                JSONObject()
                    .put("title", title)
                    .put("author", author)
                    .put("coverUrl", "")
                    .put("wordCount", totalChars)
                    .put("chapters", chapters)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun processNativeComicUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        try {
            val firstName = queryDisplayName(uris[0])
            val firstExt = firstName.substringAfterLast('.', "").lowercase()
            val cid = "cm_" + java.lang.Long.toString(System.currentTimeMillis(), 36) + "_" + (100..999).random()

            // Case 1: Single CBZ / ZIP archive -> 64KB stream to temp file + ZipFile per-entry extract (Zero OOM, 1GB+ capable!)
            if (uris.size == 1 && (firstExt == "cbz" || firstExt == "zip")) {
                notifyJsToast("🎨 正在流式解压漫画《$firstName》...")
                val tmpDir = File(cacheDir, "comic_import_tmp").apply { mkdirs() }
                val tmpZip = File(tmpDir, "$cid.zip")
                val ins = contentResolver.openInputStream(uris[0])
                if (ins == null) {
                    notifyJsToast("无法读取《$firstName》")
                    return
                }
                ins.use { input ->
                    FileOutputStream(tmpZip).use { fos ->
                        val buf = ByteArray(65536)
                        var r = input.read(buf)
                        while (r > 0) {
                            fos.write(buf, 0, r)
                            r = input.read(buf)
                        }
                    }
                }
                val outDir = File(File(filesDir, "comics"), cid).apply {
                    if (exists()) deleteRecursively()
                    mkdirs()
                }
                val urls = JSONArray()
                try {
                    openZipFileSafe(tmpZip).use { zf ->
                        val imgEntries = mutableListOf<java.util.zip.ZipEntry>()
                        val en = zf.entries()
                        while (en.hasMoreElements()) {
                            val entry = en.nextElement()
                            if (!entry.isDirectory && isSupportedImageName(entry.name)) {
                                imgEntries.add(entry)
                            }
                        }
                        imgEntries.sortWith { a, b -> naturalCompare(a.name, b.name) }
                        imgEntries.forEachIndexed { idx, entry ->
                            val ext = entry.name.substringAfterLast('.', "jpg").lowercase().replace(Regex("[^a-z0-9]"), "").ifEmpty { "jpg" }
                            val outFile = File(outDir, String.format("p_%05d.%s", idx, ext))
                            zf.getInputStream(entry).use { zis ->
                                FileOutputStream(outFile).use { fos ->
                                    val buf = ByteArray(65536)
                                    var r = zis.read(buf)
                                    while (r > 0) {
                                        fos.write(buf, 0, r)
                                        r = zis.read(buf)
                                    }
                                }
                            }
                            urls.put("/comic_page/$cid/$idx")
                        }
                    }
                } finally {
                    try { tmpZip.delete() } catch (_: Throwable) {}
                }
                if (urls.length() == 0) {
                    outDir.deleteRecursively()
                    notifyJsToast("⚠️ 压缩包内未找到支持的图片文件")
                    return
                }
                val payload = JSONObject()
                    .put("id", cid)
                    .put("title", firstName.substringBeforeLast('.'))
                    .put("pageCount", urls.length())
                    .put("coverUrl", "/comic_page/$cid/0")
                    .put("pages", urls)
                val tok = "imp_" + java.lang.Long.toString(System.currentTimeMillis(), 36) + "_" + (1000..9999).random()
                pendingNativeImports[tok] = payload.toString()
                val qTok = JSONObject.quote(tok)
                evalJsOnUi("window.onNativeComicImportedToken && window.onNativeComicImportedToken($qTok);")
                return
            }

            if (uris.size == 1 && (firstExt == "rar" || firstExt == "7z")) {
                notifyJsToast("⚠️ 暂不支持 .$firstExt 压缩包，请转为 .cbz / .zip 或直接多选图片导入")
                return
            }

            // Case 2: Single PDF comic -> redirect to streaming PDF book importer
            if (uris.size == 1 && firstExt == "pdf") {
                processNativeBookUris(uris, "shelf_default")
                return
            }

            // Case 3: Multiple image files -> 64KB stream each image directly to comics/<cid>/
            notifyJsToast("🎨 正在流式导入 ${uris.size} 张漫画图片...")
            val namedUris = uris.map { Pair(queryDisplayName(it), it) }
                .filter { isSupportedImageName(it.first) }
                .sortedWith { a, b -> naturalCompare(a.first, b.first) }
            if (namedUris.isEmpty()) {
                notifyJsToast("⚠️ 请选择 .cbz / .zip 漫画包或图片文件")
                return
            }
            val outDir = File(File(filesDir, "comics"), cid).apply {
                if (exists()) deleteRecursively()
                mkdirs()
            }
            val urls = JSONArray()
            namedUris.forEachIndexed { idx, (name, uri) ->
                val ext = name.substringAfterLast('.', "jpg").lowercase().replace(Regex("[^a-z0-9]"), "").ifEmpty { "jpg" }
                val outFile = File(outDir, String.format("p_%05d.%s", idx, ext))
                contentResolver.openInputStream(uri)?.use { ins ->
                    FileOutputStream(outFile).use { fos ->
                        val buf = ByteArray(65536)
                        var r = ins.read(buf)
                        while (r > 0) {
                            fos.write(buf, 0, r)
                            r = ins.read(buf)
                        }
                    }
                }
                urls.put("/comic_page/$cid/$idx")
            }
            val title = namedUris[0].first.substringBeforeLast('.')
            val payload = JSONObject()
                .put("id", cid)
                .put("title", title)
                .put("pageCount", urls.length())
                .put("coverUrl", "/comic_page/$cid/0")
                .put("pages", urls)
            val tok = "imp_" + java.lang.Long.toString(System.currentTimeMillis(), 36) + "_" + (1000..9999).random()
            pendingNativeImports[tok] = payload.toString()
            val qTok = JSONObject.quote(tok)
            evalJsOnUi("window.onNativeComicImportedToken && window.onNativeComicImportedToken($qTok);")
        } catch (t: Throwable) {
            notifyJsToast("⚠️ 漫画导入失败：${t.message ?: "未知错误"}")
        }
    }

    private fun processNativeBookUris(uris: List<Uri>, targetCat: String) {
        for (uri in uris) {
            val fileName = queryDisplayName(uri)
            val ext = fileName.substringAfterLast('.', "txt").lowercase()
            val blockedExts = setOf("db", "sqlite", "sqlite3", "bin", "exe", "dll", "apk", "so", "dmg", "iso", "mp4", "mkv", "avi", "mov", "mp3", "wav", "flac")
            if (ext in blockedExts) {
                notifyJsToast("⚠️ 不支持将 .$ext 二进制文件作为电子书导入，请导入 PDF/EPUB/TXT/DOCX/MOBI")
                continue
            }
            val bid = "bk_" + java.lang.Long.toString(System.currentTimeMillis(), 36) + "_" + (100..999).random()
            try {
                if (ext == "pdf") {
                    notifyJsToast("📥 正在流式导入《$fileName》...")
                    val dir = File(filesDir, "pdfs").apply { mkdirs() }
                    val outFile = File(dir, "$bid.pdf")
                    val inputStream = contentResolver.openInputStream(uri)
                    if (inputStream == null) {
                        notifyJsToast("无法读取《$fileName》")
                        continue
                    }
                    inputStream.use { ins ->
                        FileOutputStream(outFile).use { fos ->
                            val buf = ByteArray(65536)
                            var r = ins.read(buf)
                            while (r > 0) {
                                fos.write(buf, 0, r)
                                r = ins.read(buf)
                            }
                        }
                    }
                    val (pages, err) = prepareAndUnlockPdfFile(outFile, fileName, true)
                    if (pages <= 0) {
                        if (outFile.exists()) outFile.delete()
                        notifyJsToast(err ?: "PDF 解析失败")
                        continue
                    }
                    val payload = JSONObject()
                        .put("kind", "pdf")
                        .put("bookId", bid)
                        .put("filename", fileName)
                        .put("pdfPages", pages)
                        .put("fileSize", outFile.length())
                        .put("shelfCategory", targetCat)
                    val q = JSONObject.quote(payload.toString())
                    evalJsOnUi("window.onNativeBookImported && window.onNativeBookImported($q);")
                } else if (ext == "epub" || ext == "txt" || ext == "md") {
                    // v148 Zero-OOM Disk-Streaming Parser for 150MB+ EPUB / TXT / MD
                    notifyJsToast("📥 正在流式解析《$fileName》...")
                    val tmpDir = File(cacheDir, "book_import_tmp").apply { mkdirs() }
                    val tmpFile = File(tmpDir, "$bid.$ext")
                    val ins = contentResolver.openInputStream(uri)
                    if (ins == null) {
                        notifyJsToast("无法读取《$fileName》")
                        continue
                    }
                    ins.use { input ->
                        FileOutputStream(tmpFile).use { fos ->
                            val buf = ByteArray(65536)
                            var r = input.read(buf)
                            while (r > 0) {
                                fos.write(buf, 0, r)
                                r = input.read(buf)
                            }
                        }
                    }
                    val parsedJson = try {
                        if (ext == "epub") parseEpubFileStreaming(tmpFile, fileName)
                        else parseTxtFileStreaming(tmpFile, fileName)
                    } finally {
                        try { tmpFile.delete() } catch (_: Throwable) {}
                    }
                    if (parsedJson == null) {
                        notifyJsToast("⚠️ 《$fileName》解析失败或内容为空")
                        continue
                    }
                    val payload = JSONObject()
                        .put("kind", "parsed_book")
                        .put("bookId", bid)
                        .put("filename", fileName)
                        .put("ext", ext)
                        .put("parsed", parsedJson)
                        .put("shelfCategory", targetCat)
                    val tok = "imp_" + java.lang.Long.toString(System.currentTimeMillis(), 36) + "_" + (1000..9999).random()
                    pendingNativeImports[tok] = payload.toString()
                    val qTok = JSONObject.quote(tok)
                    evalJsOnUi("window.onNativeBookImportedToken && window.onNativeBookImportedToken($qTok);")
                    continue
                } else {
                    notifyJsToast("📥 正在解析《$fileName》...")
                    val afdLen = try { contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L } catch (_: Throwable) { -1L }
                    if (afdLen > 80_000_000L) {
                        notifyJsToast("⚠️ .$ext 文件超过 80MB，建议转为 EPUB 或 PDF 后再导入（支持 1GB+ 流式导入）")
                        continue
                    }
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: continue
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    val payload = JSONObject()
                        .put("kind", "generic")
                        .put("bookId", bid)
                        .put("filename", fileName)
                        .put("ext", ext)
                        .put("contentBase64", b64)
                        .put("shelfCategory", targetCat)
                    val tok = "imp_" + java.lang.Long.toString(System.currentTimeMillis(), 36) + "_" + (1000..9999).random()
                    pendingNativeImports[tok] = payload.toString()
                    val qTok = JSONObject.quote(tok)
                    evalJsOnUi("window.onNativeBookImportedToken && window.onNativeBookImportedToken($qTok);")
                }
            } catch (e: Throwable) {
                notifyJsToast("导入《$fileName》失败: ${e.message ?: "内存或权限异常"}")
            }
        }
    }

    private fun enableHighRefreshRate() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val modes = display?.supportedModes ?: return
                val bestMode = modes.maxByOrNull { it.refreshRate } ?: return
                val lp = window.attributes
                lp.preferredDisplayModeId = bestMode.modeId
                lp.preferredRefreshRate = bestMode.refreshRate
                window.attributes = lp
            }
        } catch (_: Exception) {}
    }

    private fun injectSafeAreaInsets() {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val topDp = (safeTopPx / density).toInt()
        val bottomDp = (safeBottomPx / density).toInt()
        val kbDp = (kbHeightPx / density).toInt()
        val isKbOpen = kbDp > 60
        webView.evaluateJavascript(
            "document.documentElement.style.setProperty('--safe-top','${topDp}px');" +
            "document.documentElement.style.setProperty('--safe-bottom','${bottomDp}px');" +
            "document.documentElement.style.setProperty('--kb-height','${kbDp}px');" +
            "document.body.classList.toggle('kb-open', $isKbOpen);" +
            "window.dispatchEvent(new CustomEvent('moxia-ime',{detail:{height:${kbDp},open:$isKbOpen}}));",
            null
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Linear smooth open transition
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.app_open_enter, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.app_open_enter, 0)
        }

        Thread { try { PDFBoxResourceLoader.init(applicationContext) } catch (_: Throwable) {} }.start()
        enableHighRefreshRate()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#F3F5FA"))
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }
        setContentView(webView)

        ViewCompat.setOnApplyWindowInsetsListener(webView) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            safeTopPx = sysBars.top
            safeBottomPx = sysBars.bottom
            kbHeightPx = if (ime.bottom > sysBars.bottom) ime.bottom else 0
            injectSafeAreaInsets()
            insets
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            setSupportZoom(false)
            textZoom = 100
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(MoxiaJsBridge(), "MoxiaAndroid")

        webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            try {
                val guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType).ifBlank { "moxia_export.txt" }
                if (url.startsWith("data:")) {
                    val commaIdx = url.indexOf(',')
                    if (commaIdx > 0) {
                        val meta = url.substring(5, commaIdx)
                        val payload = url.substring(commaIdx + 1)
                        pendingSaveBytes = if (meta.contains(";base64", ignoreCase = true)) {
                            Base64.decode(payload, Base64.DEFAULT)
                        } else {
                            Uri.decode(payload).toByteArray(Charsets.UTF_8)
                        }
                        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = if (mimeType.isNullOrBlank()) "application/octet-stream" else mimeType
                            putExtra(Intent.EXTRA_TITLE, sanitizeFileName(guessedName))
                        }
                        saveDocLauncher.launch(intent)
                        return@setDownloadListener
                    }
                }
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "导出失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val path = request.url.path ?: ""
                if (path.startsWith("/pdf_page/")) {
                    val parts = path.removePrefix("/pdf_page/").split("/")
                    if (parts.size >= 2) {
                        val bookId = parts[0].replace(Regex("[^a-zA-Z0-9_-]"), "")
                        val pageIdx = parts[1].toIntOrNull() ?: 0
                        val zoom = (request.url.getQueryParameter("zoom")?.toFloatOrNull() ?: 1.6f).coerceIn(0.8f, 3.0f)
                        val pngBytes = renderPdfPageToPng(bookId, pageIdx, zoom)
                        if (pngBytes != null) {
                            return WebResourceResponse("image/jpeg", null, ByteArrayInputStream(pngBytes))
                        }
                    }
                }
                if (path.startsWith("/comic_page/")) {
                    val parts = path.removePrefix("/comic_page/").split("/")
                    if (parts.size >= 2) {
                        val cid = parts[0].replace(Regex("[^a-zA-Z0-9_-]"), "")
                        val pidx = parts[1].toIntOrNull() ?: 0
                        val comicFile = findComicPageFile(cid, pidx)
                        if (comicFile != null && comicFile.exists()) {
                            val mime = guessImageMime(comicFile.name)
                            return WebResourceResponse(mime, null, FileInputStream(comicFile))
                        }
                    }
                }
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectSafeAreaInsets()
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                // Auto-recover from Android WebView renderer crash/OOM instead of freezing on a blank screen!
                runOnUiThread {
                    try {
                        Toast.makeText(this@MainActivity, "渲染引擎已自动恢复", Toast.LENGTH_SHORT).show()
                        recreate()
                    } catch (_: Exception) {}
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("墨匣提示")
                    .setMessage(message ?: "")
                    .setPositiveButton("知道了") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("请确认")
                    .setMessage(message ?: "")
                    .setPositiveButton("确定") { _, _ -> result?.confirm() }
                    .setNegativeButton("取消") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsPrompt(
                view: WebView?, url: String?, message: String?,
                defaultValue: String?, result: JsPromptResult?
            ): Boolean {
                val input = EditText(this@MainActivity).apply {
                    setText(defaultValue ?: "")
                    setSelection(text.length)
                    isSingleLine = false
                }
                val wrap = FrameLayout(this@MainActivity).apply {
                    val pad = (18 * resources.displayMetrics.density).toInt()
                    setPadding(pad, pad / 2, pad, 0)
                    addView(input)
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(message ?: "请输入")
                    .setView(wrap)
                    .setPositiveButton("确定") { _, _ -> result?.confirm(input.text.toString()) }
                    .setNegativeButton("取消") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, "选择文件"))
                    true
                } catch (_: Exception) {
                    filePathCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(typeof window.handleAndroidBack === 'function') ? window.handleAndroidBack() : 'exit'"
                ) { res ->
                    if (res?.contains("exit") == true) {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressTime < 2000) {
                            finishWithSmoothAnim()
                        } else {
                            lastBackPressTime = now
                            Toast.makeText(this@MainActivity, "再滑一次退出墨匣", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
        }
    }

    override fun onPause() {
        if (::webView.isInitialized) {
            try {
                webView.evaluateJavascript("window.moxiaFlushAllPendingSaves && window.moxiaFlushAllPendingSaves();", null)
            } catch (_: Exception) {}
            webView.onPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::webView.isInitialized && (level >= TRIM_MEMORY_RUNNING_MODERATE || level == TRIM_MEMORY_UI_HIDDEN)) {
            try {
                webView.clearCache(false)
                evalJsOnUi("window.__moxiaTrimMemory && window.__moxiaTrimMemory();")
            } catch (_: Exception) {}
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        if (::webView.isInitialized) {
            try {
                webView.clearCache(false)
                evalJsOnUi("window.__moxiaTrimMemory && window.__moxiaTrimMemory();")
            } catch (_: Exception) {}
        }
    }

    private fun finishWithSmoothAnim() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, R.anim.app_close_exit)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, R.anim.app_close_exit)
        }
    }

    private fun resolveTargetPackage(target: String): String? {
        return when (target.lowercase()) {
            "wechat" -> "com.tencent.mm"
            "qq" -> "com.tencent.mobileqq"
            "baidu" -> "com.baidu.netdisk"
            "aliyun" -> "com.alicloud.databox"
            "quark" -> "com.quark.browser"
            else -> null
        }
    }

    private fun naturalCompare(a: String, b: String): Int {
        var i = 0; var j = 0
        val la = a.length; val lb = b.length
        while (i < la && j < lb) {
            val ca = a[i]; val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var i2 = i; while (i2 < la && a[i2].isDigit()) i2++
                var j2 = j; while (j2 < lb && b[j2].isDigit()) j2++
                val na = a.substring(i, i2).trimStart('0')
                val nb = b.substring(j, j2).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val cmp = na.compareTo(nb)
                if (cmp != 0) return cmp
                i = i2; j = j2
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                i++; j++
            }
        }
        return la - lb
    }

    private fun guessImageMime(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "avif" -> "image/avif"
            else -> "image/jpeg"
        }
    }

    private fun isSupportedImageName(name: String): Boolean {
        val lower = name.lowercase()
        if (lower.contains("__macosx") || lower.substringAfterLast('/').startsWith(".")) return false
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
               lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".bmp") || lower.endsWith(".avif")
    }

    private fun findComicPageFile(cid: String, pidx: Int): File? {
        val dir = File(File(filesDir, "comics"), cid)
        if (!dir.exists() || !dir.isDirectory) return null
        val prefix = String.format("p_%05d.", pidx)
        dir.listFiles()?.firstOrNull { it.name.startsWith(prefix) }?.let { return it }
        val sorted = dir.listFiles()?.filter { it.isFile }?.sortedWith { f1, f2 -> naturalCompare(f1.name, f2.name) } ?: return null
        return sorted.getOrNull(pidx)
    }

    private fun decodeHtmlEntities(raw: String): String {
        var s = raw
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&mdash;", "—")
            .replace("&hellip;", "…")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")
            .replace("&lsquo;", "‘")
            .replace("&rsquo;", "’")
        s = Regex("&#x([0-9a-fA-F]+);").replace(s) { m ->
            val cp = m.groupValues[1].toIntOrNull(16)
            if (cp != null && cp in 1..0x10FFFF) String(Character.toChars(cp)) else ""
        }
        s = Regex("&#([0-9]+);").replace(s) { m ->
            val cp = m.groupValues[1].toIntOrNull()
            if (cp != null && cp in 1..0x10FFFF) String(Character.toChars(cp)) else ""
        }
        return s
    }

    private fun htmlToCleanPlainText(htmlStr: String): String {
        var s = htmlStr
        s = Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE).replace(s, "")
        s = Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE).replace(s, "")
        s = Regex("<head[\\s\\S]*?</head>", RegexOption.IGNORE_CASE).replace(s, "")
        s = Regex("<!--[\\s\\S]*?-->").replace(s, "")
        s = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE).replace(s, "\n")
        s = Regex("</(?:p|div|h[1-6]|li|tr|blockquote|section|article)>", RegexOption.IGNORE_CASE).replace(s, "\n\n")
        s = Regex("<[^>]+>").replace(s, "")
        s = decodeHtmlEntities(s)
        s = s.replace("\r\n", "\n").replace("\r", "\n")
        s = Regex("\n{3,}").replace(s, "\n\n")
        return s.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    private fun smartDecodeBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        val utf8 = String(bytes, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8
        return try {
            String(bytes, Charset.forName("GB18030"))
        } catch (_: Exception) {
            utf8
        }
    }

    private fun decompressPalmDoc(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size * 2)
        var i = 0
        val n = data.size
        while (i < n) {
            val c = data[i++].toInt() and 0xFF
            when {
                c == 0 -> out.write(0)
                c in 1..8 -> {
                    val count = minOf(c, n - i)
                    out.write(data, i, count)
                    i += count
                }
                c <= 0x7F -> out.write(c)
                c >= 0xC0 -> {
                    out.write(0x20)
                    out.write(c xor 0x80)
                }
                else -> {
                    if (i >= n) break
                    val c2 = data[i++].toInt() and 0xFF
                    val pair = (c shl 8) or c2
                    val dist = (pair shr 3) and 0x7FF
                    val len = (pair and 0x7) + 3
                    val cur = out.toByteArray()
                    val start = cur.size - dist
                    if (dist > 0 && start >= 0) {
                        for (k in 0 until len) {
                            val idx = start + (k % dist)
                            if (idx in cur.indices) out.write(cur[idx].toInt())
                        }
                    }
                }
            }
        }
        return out.toByteArray()
    }

    private fun readZipMap(b64Data: String, maxTotalBytes: Long = 80_000_000L): LinkedHashMap<String, ByteArray> {
        val cleanB64 = if (b64Data.contains(",")) b64Data.substringAfter(",") else b64Data
        val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
        val map = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            val buf = ByteArray(16384)
            while (entry != null) {
                if (!entry.isDirectory) {
                    val baos = ByteArrayOutputStream()
                    var r = zis.read(buf)
                    while (r > 0) {
                        total += r
                        if (total > maxTotalBytes) break
                        baos.write(buf, 0, r)
                        r = zis.read(buf)
                    }
                    map[entry.name.replace("\\", "/")] = baos.toByteArray()
                }
                zis.closeEntry()
                if (total > maxTotalBytes) break
                entry = zis.nextEntry
            }
        }
        return map
    }

    private val pdfLock = Any()

    private fun renderPdfPageToPng(bookId: String, pageIdx: Int, zoom: Float): ByteArray? {
        synchronized(pdfLock) {
            val pdfFile = File(File(filesDir, "pdfs"), "$bookId.pdf")
            if (!pdfFile.exists()) return null
            // Engine 1: Hardware-fast Android PdfRenderer
            try {
                ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        if (renderer.pageCount > 0) {
                            val safeIdx = pageIdx.coerceIn(0, renderer.pageCount - 1)
                            renderer.openPage(safeIdx).use { page ->
                                val w = (page.width * zoom).toInt().coerceIn(300, 1600)
                                val h = (page.height * zoom).toInt().coerceIn(300, 2200)
                                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                try {
                                    val canvas = Canvas(bmp)
                                    canvas.drawColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    val baos = ByteArrayOutputStream()
                                    bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                                    return baos.toByteArray()
                                } finally {
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                // Fall through to PDFBox fallback engine
            }
            // Engine 2: Industrial Apache PDFBox-Android fallback (handles non-standard fonts/color spaces)
            return try {
                PDDocument.load(pdfFile, "", MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                    if (doc.numberOfPages <= 0) return null
                    val safeIdx = pageIdx.coerceIn(0, doc.numberOfPages - 1)
                    val dpi = (72f * zoom).coerceIn(72f, 180f)
                    val bmp = PDFRenderer(doc).renderImageWithDPI(safeIdx, dpi, ImageType.RGB)
                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 88, baos)
                    bmp.recycle()
                    baos.toByteArray()
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

        private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n]+"), "_").trim()
        return if (cleaned.isEmpty()) "moxia_export.txt" else cleaned.take(80)
    }

    private fun triggerPulse(ms: Long, amp: Int) {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            }
            if (vib != null && vib.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createOneShot(ms, amp))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(ms)
                }
            }
        } catch (_: Exception) {}
    }

    inner class MoxiaJsBridge {
        @JavascriptInterface
        fun copyToClipboard(text: String): Boolean {
            return try {
                val cm = getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Moxia", text))
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun haptic() { hapticLight() }

        @JavascriptInterface
        fun hapticLight() {
            runOnUiThread {
                val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1)
                    HapticFeedbackConstants.TEXT_HANDLE_MOVE else HapticFeedbackConstants.KEYBOARD_TAP
                webView.performHapticFeedback(flag)
            }
        }

        @JavascriptInterface
        fun hapticMedium() {
            runOnUiThread {
                val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
                webView.performHapticFeedback(flag)
            }
        }

        @JavascriptInterface
        fun hapticHeavy() {
            runOnUiThread {
                webView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                triggerPulse(22, 160)
            }
        }

        @JavascriptInterface
        fun hapticWarning() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    webView.performHapticFeedback(HapticFeedbackConstants.REJECT)
                }
                triggerPulse(36, 220)
            }
        }

        @JavascriptInterface
        fun setStatusBarDark(darkBg: Boolean) {
            runOnUiThread {
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkBg
                    isAppearanceLightNavigationBars = !darkBg
                }
            }
        }

        @JavascriptInterface
        fun importComicZipBase64(comicId: String, b64Data: String): String {
            return try {
                val safeId = comicId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val dir = File(File(filesDir, "comics"), safeId).apply {
                    if (exists()) deleteRecursively()
                    mkdirs()
                }
                val entries = readZipMap(b64Data, 160_000_000L)
                val imgKeys = entries.keys.filter { isSupportedImageName(it) }.sortedWith { a, b -> naturalCompare(a, b) }
                val urls = JSONArray()
                imgKeys.forEachIndexed { idx, key ->
                    val ext = key.substringAfterLast('.', "jpg").lowercase().replace(Regex("[^a-z0-9]"), "").ifEmpty { "jpg" }
                    val outFile = File(dir, String.format("p_%05d.%s", idx, ext))
                    outFile.writeBytes(entries[key]!!)
                    urls.put("/comic_page/$safeId/$idx")
                }
                JSONObject()
                    .put("ok", true)
                    .put("count", imgKeys.size)
                    .put("coverUrl", if (imgKeys.isNotEmpty()) "/comic_page/$safeId/0" else "")
                    .put("pages", urls)
                    .toString()
            } catch (e: Throwable) {
                JSONObject().put("ok", false).put("error", e.message ?: "漫画压缩包解析失败").toString()
            }
        }

        @JavascriptInterface
        fun saveComicImageBase64(comicId: String, pageIndex: Int, extRaw: String, b64Data: String): String {
            return try {
                val safeId = comicId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val dir = File(File(filesDir, "comics"), safeId).apply { mkdirs() }
                val cleanB64 = if (b64Data.contains(",")) b64Data.substringAfter(",") else b64Data
                val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
                val ext = extRaw.lowercase().replace(Regex("[^a-z0-9]"), "").ifEmpty { "jpg" }
                val outFile = File(dir, String.format("p_%05d.%s", pageIndex, ext))
                outFile.writeBytes(bytes)
                "/comic_page/$safeId/$pageIndex"
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun deleteComicFiles(comicId: String): Boolean {
            return try {
                val safeId = comicId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val dir = File(File(filesDir, "comics"), safeId)
                if (dir.exists()) dir.deleteRecursively()
                val pdfFile = File(File(filesDir, "pdfs"), "comic_$safeId.pdf")
                if (pdfFile.exists()) pdfFile.delete()
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun parseDocxBase64(b64Data: String): String {
            return try {
                val entries = readZipMap(b64Data, 40_000_000L)
                val docBytes = entries["word/document.xml"]
                    ?: entries.entries.firstOrNull { it.key.lowercase().endsWith("document.xml") }?.value
                    ?: return JSONObject().put("ok", false).put("error", "未在 DOCX 中找到正文 XML").toString()
                var xml = smartDecodeBytes(docBytes)
                xml = xml.replace(Regex("<w:tab\\s*/>"), "    ")
                xml = xml.replace(Regex("<w:br[^>]*/>"), "\n")
                val paras = xml.split(Regex("</w:p>"))
                val out = StringBuilder()
                val tRegex = Regex("<w:t[^>]*>([\\s\\S]*?)</w:t>")
                for (p in paras) {
                    val line = StringBuilder()
                    for (m in tRegex.findAll(p)) {
                        line.append(m.groupValues[1])
                    }
                    val clean = decodeHtmlEntities(line.toString()).trim()
                    if (clean.isNotEmpty()) {
                        if (out.isNotEmpty()) out.append("\n\n")
                        out.append(clean)
                    }
                }
                JSONObject().put("ok", true).put("text", out.toString()).toString()
            } catch (e: Throwable) {
                JSONObject().put("ok", false).put("error", e.message ?: "DOCX 解析失败").toString()
            }
        }

        @JavascriptInterface
        fun parseEpubBase64(b64Data: String): String {
            return try {
                val entries = readZipMap(b64Data, 60_000_000L)
                var opfPath = ""
                entries["META-INF/container.xml"]?.let { cBytes ->
                    val cXml = smartDecodeBytes(cBytes)
                    val m = Regex("full-path\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(cXml)
                    if (m != null) opfPath = m.groupValues[1]
                }
                if (opfPath.isEmpty()) {
                    opfPath = entries.keys.firstOrNull { it.lowercase().endsWith(".opf") } ?: ""
                }
                val baseDir = if (opfPath.contains('/')) opfPath.substringBeforeLast('/') + "/" else ""
                var title = ""
                var author = ""
                var coverUrl = ""
                val chapterPaths = mutableListOf<String>()

                if (opfPath.isNotEmpty() && entries.containsKey(opfPath)) {
                    val opfXml = smartDecodeBytes(entries[opfPath]!!)
                    Regex("<dc:title[^>]*>([\\s\\S]*?)</dc:title>", RegexOption.IGNORE_CASE).find(opfXml)?.let {
                        title = decodeHtmlEntities(it.groupValues[1].replace(Regex("<[^>]+>"), "")).trim()
                    }
                    Regex("<dc:creator[^>]*>([\\s\\S]*?)</dc:creator>", RegexOption.IGNORE_CASE).find(opfXml)?.let {
                        author = decodeHtmlEntities(it.groupValues[1].replace(Regex("<[^>]+>"), "")).trim()
                    }
                    val manifest = HashMap<String, String>()
                    var coverId = ""
                    Regex("<meta[^>]+name\\s*=\\s*[\"']cover[\"'][^>]+content\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(opfXml)?.let {
                        coverId = it.groupValues[1]
                    }
                    var coverHref = ""
                    for (m in Regex("<item\\s+([^>]+)>", RegexOption.IGNORE_CASE).findAll(opfXml)) {
                        val attrs = m.groupValues[1]
                        val id = Regex("id\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(1) ?: ""
                        val href = Regex("href\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(1) ?: ""
                        val props = Regex("properties\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(1) ?: ""
                        if (id.isNotEmpty() && href.isNotEmpty()) {
                            manifest[id] = href
                            if (coverHref.isEmpty() && (id == coverId || props.contains("cover-image", true))) {
                                coverHref = href
                            }
                        }
                    }
                    for (m in Regex("<itemref\\s+[^>]*idref\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).findAll(opfXml)) {
                        val idref = m.groupValues[1]
                        val href = manifest[idref] ?: continue
                        val full = (baseDir + href).replace("./", "")
                        if (entries.containsKey(full)) chapterPaths.add(full)
                        else entries.keys.firstOrNull { it.endsWith(href) }?.let { chapterPaths.add(it) }
                    }
                    val covKey = if (coverHref.isNotEmpty()) {
                        val cand = (baseDir + coverHref).replace("./", "")
                        if (entries.containsKey(cand)) cand else entries.keys.firstOrNull { it.endsWith(coverHref) }
                    } else {
                        entries.keys.firstOrNull { isSupportedImageName(it) && it.lowercase().contains("cover") }
                    }
                    if (covKey != null) {
                        val cBytes = entries[covKey]!!
                        if (cBytes.size in 100..900_000) {
                            coverUrl = "data:${guessImageMime(covKey)};base64," + Base64.encodeToString(cBytes, Base64.NO_WRAP)
                        }
                    }
                }

                if (chapterPaths.isEmpty()) {
                    chapterPaths.addAll(
                        entries.keys.filter {
                            val l = it.lowercase()
                            (l.endsWith(".xhtml") || l.endsWith(".html") || l.endsWith(".htm")) && !l.contains("toc")
                        }.sortedWith { a, b -> naturalCompare(a, b) }
                    )
                }

                val chaptersArr = JSONArray()
                var chIdx = 1
                for (p in chapterPaths) {
                    val raw = smartDecodeBytes(entries[p] ?: continue)
                    val hMatch = Regex("<h[1-3][^>]*>([\\s\\S]*?)</h[1-3]>", RegexOption.IGNORE_CASE).find(raw)
                        ?: Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE).find(raw)
                    var chTitle = hMatch?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")?.let { decodeHtmlEntities(it).trim() } ?: ""
                    val cleanText = htmlToCleanPlainText(raw)
                    if (cleanText.length < 2) continue
                    if (chTitle.isEmpty() || chTitle.equals("unknown", true)) {
                        chTitle = cleanText.lineSequence().firstOrNull { it.length in 1..40 } ?: "第 ${chIdx} 章"
                    }
                    chaptersArr.put(JSONObject().put("title", chTitle.take(60)).put("content", cleanText))
                    chIdx++
                }

                JSONObject()
                    .put("ok", chaptersArr.length() > 0)
                    .put("title", title)
                    .put("author", author)
                    .put("coverUrl", coverUrl)
                    .put("chapters", chaptersArr)
                    .toString()
            } catch (e: Throwable) {
                JSONObject().put("ok", false).put("error", e.message ?: "EPUB 解析失败").toString()
            }
        }

        @JavascriptInterface
        fun parseMobiBase64(b64Data: String): String {
            return try {
                val cleanB64 = if (b64Data.contains(",")) b64Data.substringAfter(",") else b64Data
                val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
                if (bytes.size < 96) return JSONObject().put("ok", false).put("error", "MOBI 文件过小或已损坏").toString()
                fun u16(off: Int) = ((bytes[off].toInt() and 0xFF) shl 8) or (bytes[off + 1].toInt() and 0xFF)
                fun u32(off: Int) = ((bytes[off].toInt() and 0xFF) shl 24) or ((bytes[off + 1].toInt() and 0xFF) shl 16) or
                                    ((bytes[off + 2].toInt() and 0xFF) shl 8) or (bytes[off + 3].toInt() and 0xFF)
                val numRecs = u16(76)
                if (numRecs < 2 || 78 + numRecs * 8 > bytes.size) {
                    return JSONObject().put("ok", false).put("error", "不支持的 MOBI 记录格式").toString()
                }
                val offsets = IntArray(numRecs) { i -> u32(78 + i * 8) }
                val rec0Start = offsets[0]
                if (rec0Start + 16 > bytes.size) return JSONObject().put("ok", false).put("error", "MOBI 文件头损坏").toString()
                val compression = u16(rec0Start)
                val textRecCount = u16(rec0Start + 8)
                val encryption = u16(rec0Start + 12)
                if (encryption != 0) {
                    return JSONObject().put("ok", false).put("error", "该 MOBI/AZW 电子书受 DRM 加密保护，请先解除 DRM 或转为 EPUB/TXT").toString()
                }
                if (compression != 1 && compression != 2) {
                    return JSONObject().put("ok", false).put("error", "暂不支持 HUFF/CDIC 高压缩 MOBI，建议转为 EPUB 或 TXT 导入").toString()
                }
                val textBaos = ByteArrayOutputStream()
                val limit = minOf(textRecCount, numRecs - 1)
                for (r in 1..limit) {
                    val s = offsets[r]
                    val e = if (r + 1 < numRecs) offsets[r + 1] else bytes.size
                    if (s < 0 || e <= s || e > bytes.size) continue
                    val slice = bytes.copyOfRange(s, e)
                    if (compression == 1) textBaos.write(slice)
                    else textBaos.write(decompressPalmDoc(slice))
                }
                val rawStr = smartDecodeBytes(textBaos.toByteArray())
                val cleanText = htmlToCleanPlainText(rawStr)
                JSONObject().put("ok", cleanText.isNotEmpty()).put("text", cleanText).toString()
            } catch (e: Throwable) {
                JSONObject().put("ok", false).put("error", e.message ?: "MOBI 解析失败").toString()
            }
        }

        @JavascriptInterface
        fun parseXmindBase64(b64Data: String): String {
            return try {
                val entries = readZipMap(b64Data, 20_000_000L)
                entries["content.json"]?.let {
                    return JSONObject().put("ok", true).put("format", "json").put("content", smartDecodeBytes(it)).toString()
                }
                entries["content.xml"]?.let {
                    return JSONObject().put("ok", true).put("format", "xml").put("content", smartDecodeBytes(it)).toString()
                }
                JSONObject().put("ok", false).put("error", "未在 XMind 文件中找到 content.json / content.xml").toString()
            } catch (e: Throwable) {
                JSONObject().put("ok", false).put("error", e.message ?: "XMind 解析失败").toString()
            }
        }

        @JavascriptInterface
        fun beginPdfUpload(bookId: String): Boolean {
            return try {
                val dir = File(filesDir, "pdfs").apply { mkdirs() }
                val safeId = bookId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val outFile = File(dir, "$safeId.pdf")
                if (outFile.exists()) outFile.delete()
                outFile.createNewFile()
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun appendPdfChunkBase64(bookId: String, b64Chunk: String): Boolean {
            return try {
                val cleanB64 = if (b64Chunk.contains(",")) b64Chunk.substringAfter(",") else b64Chunk
                val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
                val dir = File(filesDir, "pdfs").apply { mkdirs() }
                val safeId = bookId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val outFile = File(dir, "$safeId.pdf")
                java.io.FileOutputStream(outFile, true).use { fos ->
                    fos.write(bytes)
                }
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun consumePendingImport(token: String): String {
            return try {
                pendingNativeImports.remove(token) ?: ""
            } catch (_: Throwable) {
                ""
            }
        }

        @JavascriptInterface
        fun pickNativeComicFiles(): Boolean {
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    nativeComicPickerLauncher.launch(Intent.createChooser(intent, "选择漫画包 (.cbz/.zip) 或图片"))
                } catch (_: Throwable) {
                    val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    nativeComicPickerLauncher.launch(Intent.createChooser(fallback, "选择漫画包 (.cbz/.zip) 或图片"))
                }
            }
            return true
        }

        @JavascriptInterface
        fun pickNativeBookFiles(shelfCategory: String): Boolean {
            pendingNativeBookCat = shelfCategory.ifBlank { "shelf_default" }
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    nativeBookPickerLauncher.launch(Intent.createChooser(intent, "选择书籍或 PDF 资料"))
                } catch (_: Throwable) {
                    val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    try { nativeBookPickerLauncher.launch(Intent.createChooser(fallback, "选择书籍或 PDF 资料")) } catch (_: Throwable) {}
                }
            }
            return true
        }

        @JavascriptInterface
        fun getPdfFileSize(bookId: String): Long {
            return try {
                val safeId = bookId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val f = File(File(filesDir, "pdfs"), "$safeId.pdf")
                if (f.exists()) f.length() else 0L
            } catch (_: Throwable) { 0L }
        }

        @JavascriptInterface
        fun compressPdfBook(bookId: String, mode: String): Boolean {
            val safeId = bookId.replace(Regex("[^a-zA-Z0-9_-]"), "")
            Thread {
                val pdfFile = File(File(filesDir, "pdfs"), "$safeId.pdf")
                if (!pdfFile.exists()) {
                    evalJsOnUi("window.onNativePdfCompressed && window.onNativePdfCompressed(${JSONObject.quote(JSONObject().put("ok", false).put("error", "未找到本地 PDF 文件").toString())});")
                    return@Thread
                }
                val beforeBytes = pdfFile.length()
                val tmpOut = File(pdfFile.parentFile, "$safeId.compress.tmp")
                try {
                    if (mode == "lossless") {
                        notifyJsToast("🗜️ 正在无损清理 PDF 冗余结构...")
                        synchronized(pdfLock) {
                            PDDocument.load(pdfFile, "", MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                                if (doc.isEncrypted) doc.setAllSecurityToBeRemoved(true)
                                doc.save(tmpOut)
                            }
                        }
                    } else {
                        val dpi = if (mode == "compact") 105f else 148f
                        val quality = if (mode == "compact") 0.62f else 0.78f
                        var totalPages = 0
                        PDDocument.load(pdfFile, "", MemoryUsageSetting.setupTempFileOnly()).use { srcDoc ->
                            totalPages = srcDoc.numberOfPages
                            PDDocument(MemoryUsageSetting.setupTempFileOnly()).use { dstDoc ->
                                val renderer = PDFRenderer(srcDoc)
                                for (i in 0 until totalPages) {
                                    if (i == 0 || (i + 1) % 5 == 0 || i == totalPages - 1) {
                                        val pct = ((i + 1) * 100) / totalPages.coerceAtLeast(1)
                                        evalJsOnUi("window.onNativePdfCompressProgress && window.onNativePdfCompressProgress($pct, ${i + 1}, $totalPages);")
                                    }
                                    val srcPage = srcDoc.getPage(i)
                                    val mediaBox = srcPage.mediaBox ?: PDRectangle.A4
                                    val bmp = renderer.renderImageWithDPI(i, dpi, ImageType.RGB)
                                    val pdImg = JPEGFactory.createFromImage(dstDoc, bmp, quality)
                                    bmp.recycle()
                                    val newPage = PDPage(PDRectangle(mediaBox.width, mediaBox.height))
                                    dstDoc.addPage(newPage)
                                    PDPageContentStream(dstDoc, newPage).use { cs ->
                                        cs.drawImage(pdImg, 0f, 0f, mediaBox.width, mediaBox.height)
                                    }
                                }
                                dstDoc.save(tmpOut)
                            }
                        }
                    }
                    synchronized(pdfLock) {
                        val afterBytes = if (tmpOut.exists()) tmpOut.length() else beforeBytes
                        if (tmpOut.exists() && afterBytes > 0L) {
                            if (afterBytes < beforeBytes || mode == "lossless") {
                                pdfFile.delete()
                                tmpOut.renameTo(pdfFile)
                            } else {
                                tmpOut.delete()
                            }
                        }
                        val finalBytes = pdfFile.length()
                        val res = JSONObject()
                            .put("ok", true)
                            .put("bookId", safeId)
                            .put("beforeBytes", beforeBytes)
                            .put("afterBytes", finalBytes)
                            .put("reduced", finalBytes < beforeBytes)
                        evalJsOnUi("window.onNativePdfCompressed && window.onNativePdfCompressed(${JSONObject.quote(res.toString())});")
                    }
                } catch (e: Throwable) {
                    if (tmpOut.exists()) tmpOut.delete()
                    val res = JSONObject().put("ok", false).put("error", e.message ?: "PDF 瘦身压缩失败")
                    evalJsOnUi("window.onNativePdfCompressed && window.onNativePdfCompressed(${JSONObject.quote(res.toString())});")
                }
            }.start()
            return true
        }

        @JavascriptInterface
        fun finalizePdfUpload(bookId: String): Int {
            return try {
                val safeId = bookId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val outFile = File(File(filesDir, "pdfs"), "$safeId.pdf")
                if (!outFile.exists() || outFile.length() == 0L) return 0
                val (pages, _) = prepareAndUnlockPdfFile(outFile, "$safeId.pdf", true)
                pages
            } catch (_: Throwable) {
                0
            }
        }

        @JavascriptInterface
        fun savePdfBase64(bookId: String, b64Data: String): Int {
            return try {
                val cleanB64 = if (b64Data.contains(",")) b64Data.substringAfter(",") else b64Data
                val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
                val dir = File(filesDir, "pdfs").apply { mkdirs() }
                val safeId = bookId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val outFile = File(dir, "$safeId.pdf")
                outFile.writeBytes(bytes)
                ParcelFileDescriptor.open(outFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { it.pageCount }
                }
            } catch (_: Throwable) {
                0
            }
        }

                @JavascriptInterface
        fun shareText(title: String, text: String, targetApp: String): String {
            runOnUiThread {
                try {
                    val pkg = resolveTargetPackage(targetApp)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        putExtra(Intent.EXTRA_TEXT, text)
                        if (pkg != null) setPackage(pkg)
                    }
                    if (pkg != null && intent.resolveActivity(packageManager) != null) {
                        startActivity(intent)
                    } else {
                        if (pkg != null) {
                            Toast.makeText(this@MainActivity, "未检测到该应用，已打开系统分享面板", Toast.LENGTH_SHORT).show()
                        }
                        intent.setPackage(null)
                        startActivity(Intent.createChooser(intent, "分享到"))
                    }
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "分享失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            return "ok"
        }

        @JavascriptInterface
        fun shareFile(filename: String, content: String, mimeType: String, targetApp: String): String {
            runOnUiThread {
                try {
                    val dir = File(cacheDir, "shared_exports").apply { mkdirs() }
                    val safeName = sanitizeFileName(filename)
                    val outFile = File(dir, safeName)
                    outFile.writeText(content, Charsets.UTF_8)

                    val uri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${applicationContext.packageName}.fileprovider",
                        outFile
                    )
                    val pkg = resolveTargetPackage(targetApp)
                    val mime = if (mimeType.isBlank()) "text/plain" else mimeType
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, safeName)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        if (pkg != null) setPackage(pkg)
                    }
                    if (pkg != null && intent.resolveActivity(packageManager) != null) {
                        startActivity(intent)
                    } else {
                        if (pkg != null) {
                            Toast.makeText(this@MainActivity, "未检测到该应用，已为你打开系统分享/网盘列表", Toast.LENGTH_SHORT).show()
                        }
                        intent.setPackage(null)
                        startActivity(Intent.createChooser(intent, "上传或分享文件"))
                    }
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "文件导出分享失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            return "ok"
        }

        @JavascriptInterface
        fun saveFileToDevice(filename: String, content: String, mimeType: String): String {
            runOnUiThread {
                try {
                    pendingSaveBytes = content.toByteArray(Charsets.UTF_8)
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (mimeType.isBlank()) "text/plain" else mimeType
                        putExtra(Intent.EXTRA_TITLE, sanitizeFileName(filename))
                    }
                    saveDocLauncher.launch(intent)
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "无法打开系统保存窗口: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            return "ok"
        }

        @JavascriptInterface
        fun saveFileBase64ToDevice(filename: String, base64Data: String, mimeType: String): String {
            runOnUiThread {
                try {
                    val clean = if (base64Data.contains(",")) base64Data.substringAfter(",") else base64Data
                    pendingSaveBytes = Base64.decode(clean, Base64.DEFAULT)
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (mimeType.isBlank()) "application/octet-stream" else mimeType
                        putExtra(Intent.EXTRA_TITLE, sanitizeFileName(filename))
                    }
                    saveDocLauncher.launch(intent)
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "无法保存二进制文件: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            return "ok"
        }

        @JavascriptInterface
        fun deletePdfFile(bookId: String): Boolean {
            return try {
                val safeId = bookId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val f = File(File(filesDir, "pdfs"), "$safeId.pdf")
                if (f.exists()) f.delete() else false
            } catch (_: Exception) { false }
        }


        @JavascriptInterface
        fun saveVaultFile(subDir: String, filename: String, content: String): String {
            return try {
                val safeSub = subDir.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "notes" }
                val dir = File(File(filesDir, "MoxiaVault"), safeSub).apply { mkdirs() }
                val safeName = sanitizeFileName(filename)
                val outFile = File(dir, safeName)
                outFile.writeText(content, Charsets.UTF_8)
                JSONObject()
                    .put("ok", true)
                    .put("name", safeName)
                    .put("subDir", safeSub)
                    .put("size", outFile.length())
                    .put("lastModified", outFile.lastModified())
                    .toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "保存失败").toString()
            }
        }

        @JavascriptInterface
        fun listVaultFiles(subDir: String): String {
            return try {
                val root = File(filesDir, "MoxiaVault").apply { mkdirs() }
                val arr = org.json.JSONArray()
                val dirs = if (subDir.isBlank() || subDir == "all") {
                    listOf("notes", "exports", "backups", "memos").map { File(root, it) }
                } else {
                    listOf(File(root, subDir.replace(Regex("[^a-zA-Z0-9_-]"), "")))
                }
                for (d in dirs) {
                    if (!d.exists() || !d.isDirectory) continue
                    d.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { f ->
                        if (f.isFile) {
                            arr.put(
                                JSONObject()
                                    .put("name", f.name)
                                    .put("subDir", d.name)
                                    .put("size", f.length())
                                    .put("lastModified", f.lastModified())
                            )
                        }
                    }
                }
                JSONObject().put("ok", true).put("files", arr).toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "读取目录失败").toString()
            }
        }

        @JavascriptInterface
        fun readVaultFile(subDir: String, filename: String): String {
            return try {
                val safeSub = subDir.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "notes" }
                val f = File(File(File(filesDir, "MoxiaVault"), safeSub), sanitizeFileName(filename))
                if (!f.exists()) return JSONObject().put("error", "文件不存在").toString()
                JSONObject().put("ok", true).put("content", f.readText(Charsets.UTF_8)).toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "读取失败").toString()
            }
        }

        @JavascriptInterface
        fun deleteVaultFile(subDir: String, filename: String): String {
            return try {
                val safeSub = subDir.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "notes" }
                val f = File(File(File(filesDir, "MoxiaVault"), safeSub), sanitizeFileName(filename))
                val deleted = if (f.exists()) f.delete() else false
                JSONObject().put("ok", deleted).toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "删除失败").toString()
            }
        }

        @JavascriptInterface
        fun getVaultStats(): String {
            return try {
                val root = File(filesDir, "MoxiaVault").apply { mkdirs() }
                var count = 0
                var bytes = 0L
                root.walkTopDown().forEach {
                    if (it.isFile) { count++; bytes += it.length() }
                }
                val pdfDir = File(filesDir, "pdfs")
                var pdfBytes = 0L
                if (pdfDir.exists()) pdfDir.walkTopDown().forEach { if (it.isFile) pdfBytes += it.length() }
                JSONObject()
                    .put("ok", true)
                    .put("fileCount", count)
                    .put("vaultBytes", bytes)
                    .put("pdfBytes", pdfBytes)
                    .put("vaultPath", root.absolutePath)
                    .toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "统计失败").toString()
            }
        }


        @JavascriptInterface
        fun httpRequestBase64(urlStr: String, method: String, headersJson: String, bodyStr: String): String {
            return try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 25000
                    readTimeout = 90000
                    val hdrs = JSONObject(headersJson)
                    val keys = hdrs.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        setRequestProperty(k, hdrs.optString(k))
                    }
                    if (method != "GET" && method != "DELETE" && bodyStr.isNotEmpty()) {
                        doOutput = true
                        OutputStreamWriter(outputStream, Charsets.UTF_8).use { it.write(bodyStr) }
                    }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val bytes = stream?.readBytes() ?: ByteArray(0)
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                JSONObject()
                    .put("status", code)
                    .put("contentType", conn.contentType ?: "audio/mpeg")
                    .put("base64", b64)
                    .toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "音频请求失败").toString()
            }
        }

        @JavascriptInterface
        fun httpRequestAsync(reqId: String, urlStr: String, method: String, headersJson: String, bodyStr: String) {
            ioExecutor.execute {
                val res = try {
                    httpRequest(urlStr, method, headersJson, bodyStr)
                } catch (t: Throwable) {
                    JSONObject().put("error", t.message ?: "网络请求异常").toString()
                }
                val qId = JSONObject.quote(reqId)
                val qRes = JSONObject.quote(res)
                evalJsOnUi("window.__moxiaHttpDone && window.__moxiaHttpDone($qId, $qRes);")
            }
        }

        @JavascriptInterface
        fun httpRequest(urlStr: String, method: String, headersJson: String, bodyStr: String): String {
            return try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 25000
                    readTimeout = 90000
                    val hdrs = JSONObject(headersJson)
                    val keys = hdrs.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        setRequestProperty(k, hdrs.optString(k))
                    }
                    if (method != "GET" && method != "DELETE" && bodyStr.isNotEmpty()) {
                        doOutput = true
                        OutputStreamWriter(outputStream, Charsets.UTF_8).use { it.write(bodyStr) }
                    }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val respBody = if (stream != null) BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() } else ""
                JSONObject().put("status", code).put("body", respBody).toString()
            } catch (e: Exception) {
                JSONObject().put("error", e.message ?: "网络请求失败").toString()
            }
        }
    }
}
