package com.crema.neoreader

import android.content.*
import android.graphics.*
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.*
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import androidx.room.*
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import com.github.junrar.Archive
import kotlinx.coroutines.*
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile
import android.graphics.Color as AColor

private val imageRegex = Regex(".*\\.(jpg|jpeg|png|webp)$", RegexOption.IGNORE_CASE)

// 1. E Ink
object EInkOptimizer {
    fun applyEInkWindowSettings(activity: ComponentActivity) {
        activity.window.apply {
            setWindowAnimations(0)
            decorView.setBackgroundColor(AColor.WHITE)
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    suspend fun triggerFullRefresh(v: View) {
        v.visibility = View.VISIBLE
        v.setBackgroundColor(AColor.BLACK); delay(60)
        v.setBackgroundColor(AColor.WHITE); delay(60)
        v.visibility = View.GONE
    }
}

// 2. Room
@Entity(tableName = "annotations")
data class AnnotationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookPath: String, val type: String, val pageIndex: Int,
    val selectedText: String?, val noteContent: String?,
    val colorHex: String = "#FFE082", val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "reading_stats")
data class ReadingStatEntity(
    @PrimaryKey val bookPath: String, val totalPages: Int, val currentPage: Int,
    val totalReadTimeSeconds: Long, val lastReadTimestamp: Long
)

@Dao
interface ReaderDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAnnotation(annotation: AnnotationEntity)
    @Delete
    suspend fun deleteAnnotation(annotation: AnnotationEntity)
    @Query("SELECT * FROM annotations WHERE bookPath = :bookPath ORDER BY pageIndex ASC")
    suspend fun getAnnotationsForBook(bookPath: String): List<AnnotationEntity>
    @Upsert
    suspend fun updateReadingStat(stat: ReadingStatEntity)
    @Query("SELECT * FROM reading_stats WHERE bookPath = :bookPath")
    suspend fun getReadingStat(bookPath: String): ReadingStatEntity?
}

@Database(entities = [AnnotationEntity::class, ReadingStatEntity::class], version = 1, exportSchema = false)
abstract class ReaderDatabase : RoomDatabase() {
    abstract fun readerDao(): ReaderDao
    companion object {
        @Volatile private var INSTANCE: ReaderDatabase? = null
        fun getInstance(context: Context): ReaderDatabase = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(context.applicationContext, ReaderDatabase::class.java, "crema_neoreader.db")
                .fallbackToDestructiveMigration().build().also { INSTANCE = it }
        }
    }
}

// 3. 렌더링 엔진
class MuPdfEngine(filePath: String) {
    private val doc: Document = Document.openDocument(filePath)
    val totalPages: Int = doc.countPages()
    fun renderPage(pageIndex: Int, scale: Float = 2.0f): Bitmap {
        val page = doc.loadPage(pageIndex.coerceIn(0, maxOf(0, totalPages - 1)))
        val ctm = Matrix(scale, scale)
        val b = page.bounds.transform(ctm)
        val bitmap = Bitmap.createBitmap(maxOf(1, (b.x1 - b.x0).toInt()), maxOf(1, (b.y1 - b.y0).toInt()), Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(AColor.WHITE)
        val dev = AndroidDrawDevice(bitmap, b.x0.toInt(), b.y0.toInt(), 0, 0, bitmap.width, bitmap.height)
        page.run(dev, ctm, null)
        dev.close(); dev.destroy(); page.destroy()
        return bitmap
    }
    fun renderDualPage(pageIndex: Int, isRightToLeft: Boolean = false): Bitmap {
        val a = renderPage(pageIndex, 1.5f)
        if (pageIndex + 1 >= totalPages) return a
        return combineBitmaps(a, renderPage(pageIndex + 1, 1.5f), isRightToLeft)
    }
    fun close() = doc.destroy()
}

class ComicEngine(file: File, cacheDir: File) {
    private val imageFiles: List<File>
    init {
        val dir = File(cacheDir, "comic_${file.nameWithoutExtension}_${file.length()}")
        if (!dir.exists() || dir.listFiles().isNullOrEmpty()) {
            dir.mkdirs()
            if (file.extension.lowercase() == "cbr") {
                Archive(file).use { archive ->
                    var fh = archive.nextFileHeader()
                    while (fh != null) {
                        val name = fh.fileName.replace('\\', '/')
                        if (!fh.isDirectory && name.matches(imageRegex)) {
                            FileOutputStream(File(dir, name.replace('/', '_'))).use { archive.extractFile(fh, it) }
                        }
                        fh = archive.nextFileHeader()
                    }
                }
            } else {
                ZipFile(file).use { zip ->
                    zip.entries().asSequence().filter { !it.isDirectory && it.name.matches(imageRegex) }.forEach { e ->
                        zip.getInputStream(e).use { i -> File(dir, e.name.replace('/', '_')).outputStream().use { o -> i.copyTo(o) } }
                    }
                }
            }
        }
        imageFiles = dir.listFiles()?.sortedBy { it.name } ?: emptyList()
    }
    val totalPages: Int get() = imageFiles.size
    fun getPageBitmap(pageIndex: Int, isDualPage: Boolean, isRightToLeft: Boolean = true, isThumbnail: Boolean = false): Bitmap? {
        if (imageFiles.isEmpty()) return null
        val i = pageIndex.coerceIn(0, imageFiles.size - 1)
        val options = BitmapFactory.Options().apply { inSampleSize = if (isThumbnail) 4 else 1 }
        val a = BitmapFactory.decodeFile(imageFiles[i].absolutePath, options) ?: return null
        if (!isDualPage || isThumbnail || i + 1 >= imageFiles.size) return a
        val b = BitmapFactory.decodeFile(imageFiles[i + 1].absolutePath, options) ?: return a
        return combineBitmaps(a, b, isRightToLeft)
    }
}

class EpubPackageManager(epubFile: File, cacheDir: File) {
    val spineHtmlFiles: List<File>
    init {
        val dir = File(cacheDir, "epub_${epubFile.nameWithoutExtension}_${epubFile.length()}")
        if (!dir.exists() || dir.listFiles().isNullOrEmpty()) {
            dir.mkdirs()
            ZipFile(epubFile).use { zip ->
                zip.entries().asSequence().filter { !it.isDirectory }.forEach { e ->
                    val out = File(dir, e.name)
                    if (out.canonicalPath.startsWith(dir.canonicalPath + File.separator)) {
                        out.parentFile?.mkdirs()
                        zip.getInputStream(e).use { i -> out.outputStream().use { o -> i.copyTo(o) } }
                    }
                }
            }
        }
        spineHtmlFiles = parseSpine(dir)
    }
    private fun parseSpine(root: File): List<File> {
        val opf = root.walkTopDown().firstOrNull { it.extension.equals("opf", true) }
            ?: return root.walkTopDown().filter { it.extension in listOf("xhtml", "html", "htm") }.sortedBy { it.name }.toList()
        val manifest = mutableMapOf<String, String>()
        val spine = mutableListOf<String>()
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        opf.inputStream().use { input ->
            parser.setInput(input, "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) when (parser.name.substringAfter(':')) {
                    "item" -> {
                        val id = parser.getAttributeValue(null, "id")
                        val href = parser.getAttributeValue(null, "href")
                        if (id != null && href != null) manifest[id] = Uri.decode(href)
                    }
                    "itemref" -> parser.getAttributeValue(null, "idref")?.let { spine.add(it) }
                }
                event = parser.next()
            }
        }
        val base = opf.parentFile ?: root
        return spine.mapNotNull { id -> manifest[id]?.let { File(base, it) } }.filter { it.exists() }
    }
}

class TxtPaginationEngine(file: File, private val charsPerPage: Int = 850) {
    private val text: String = file.readText(Charsets.UTF_8)
    val totalPages: Int = maxOf(1, (text.length + charsPerPage - 1) / charsPerPage)
    fun getPageText(pageIndex: Int): String {
        val start = pageIndex.coerceIn(0, totalPages - 1) * charsPerPage
        return text.substring(start, minOf(text.length, start + charsPerPage))
    }
}

fun combineBitmaps(a: Bitmap, b: Bitmap, isRightToLeft: Boolean): Bitmap {
    val out = Bitmap.createBitmap(a.width + b.width, maxOf(a.height, b.height), Bitmap.Config.RGB_565)
    val canvas = Canvas(out)
    canvas.drawColor(AColor.WHITE)
    val left = if (isRightToLeft) b else a
    val right = if (isRightToLeft) a else b
    canvas.drawBitmap(left, 0f, 0f, null)
    canvas.drawBitmap(right, left.width.toFloat(), 0f, null)
    return out
}

// 4. 세로쓰기 WebView
class EpubVerticalWebView(context: Context, private val onTextSelected: (String) -> Unit) : WebView(context) {
    var vertical = true
    init {
        settings.javaScriptEnabled = true
        settings.allowFileAccess = true
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        addJavascriptInterface(object {
            @JavascriptInterface
            fun onSelection(text: String) {
                if (text.isNotBlank()) post { onTextSelected(text.trim()) }
            }
        }, "CremaBridge")
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectNeoReaderStyles(vertical)
            }
        }
    }
    fun injectNeoReaderStyles(isVerticalJapanese: Boolean, fontSizePx: Int = 22) {
        vertical = isVerticalJapanese
        val mode = if (isVerticalJapanese) "vertical-rl" else "horizontal-tb"
        val css = "html, body { writing-mode: $mode !important; -webkit-writing-mode: $mode !important; " +
            "font-size: ${fontSizePx}px !important; line-height: 1.85 !important; color: #000 !important; " +
            "background: #FFF !important; margin: 0 !important; padding: 16px !important; } " +
            "* { text-shadow: none !important; box-shadow: none !important; } ::selection { background: #FFE082; }"
        evaluateJavascript("""
            (function() {
              var old = document.getElementById('crema-neoreader-style'); if (old) old.remove();
              var s = document.createElement('style'); s.id = 'crema-neoreader-style'; s.textContent = `$css`;
              (document.head || document.documentElement).appendChild(s);
              if (!window.cremaBound) {
                window.cremaBound = true; var t;
                document.addEventListener('selectionchange', function() {
                  clearTimeout(t);
                  t = setTimeout(function() {
                    var sel = window.getSelection();
                    if (sel.rangeCount && sel.toString()) {
                      window.cremaRange = sel.getRangeAt(0).cloneRange();
                      CremaBridge.onSelection(sel.toString());
                    }
                  }, 900);
                });
              }
            })();
        """.trimIndent(), null)
    }
    fun highlightCurrentSelection(colorHex: String = "#FFE082") {
        evaluateJavascript("""
            (function() {
              if (!window.cremaRange) return;
              try { var s = document.createElement('span'); s.style.backgroundColor = '$colorHex';
                window.cremaRange.surroundContents(s); } catch (e) {}
              window.getSelection().removeAllRanges();
            })();
        """.trimIndent(), null)
    }
}

// 5. Activity
class MainActivity : ComponentActivity() {
    private var onNext: (() -> Unit)? = null
    private var onPrev: (() -> Unit)? = null
    private lateinit var refreshOverlay: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EInkOptimizer.applyEInkWindowSettings(this)
        checkStoragePermission()
        refreshOverlay = View(this).apply { visibility = View.GONE }
        setContent {
            Box(Modifier.fillMaxSize()) {
                CremaNeoReaderApp(
                    onBindPageActions = { prev, next -> onPrev = prev; onNext = next },
                    onRequestFullRefresh = { lifecycleScope.launch { EInkOptimizer.triggerFullRefresh(refreshOverlay) } }
                )
                AndroidView(factory = { refreshOverlay }, modifier = Modifier.fillMaxSize())
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> { onNext?.invoke(); true }
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT -> { onPrev?.invoke(); true }
        else -> super.onKeyDown(keyCode, event)
    }

    private fun checkStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            })
        }
    }
}

// 6. UI
@Composable
fun CremaNeoReaderApp(
    onBindPageActions: (prev: () -> Unit, next: () -> Unit) -> Unit,
    onRequestFullRefresh: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dao = remember { ReaderDatabase.getInstance(context).readerDao() }

    var selectedFile by remember { mutableStateOf<File?>(null) }
    var currentPage by remember { mutableIntStateOf(0) }
    var totalPages by remember { mutableIntStateOf(1) }
    var readSeconds by remember { mutableLongStateOf(0L) }
    var pageTurnCount by remember { mutableIntStateOf(0) }
    var isMenuVisible by remember { mutableStateOf(true) }
    var isThumbnailVisible by remember { mutableStateOf(false) }
    var isAnnotationSheetVisible by remember { mutableStateOf(false) }
    var isDualPage by remember { mutableStateOf(false) }
    var isVerticalJapanese by remember { mutableStateOf(true) }
    var annotations by remember { mutableStateOf<List<AnnotationEntity>>(emptyList()) }
    var pendingSelectedText by remember { mutableStateOf<String?>(null) }
    var noteInput by remember { mutableStateOf("") }
    var epubWebViewRef by remember { mutableStateOf<EpubVerticalWebView?>(null) }

    LaunchedEffect(selectedFile) {
        val file = selectedFile ?: return@LaunchedEffect
        val stat = dao.getReadingStat(file.absolutePath)
        currentPage = stat?.currentPage ?: 0
        readSeconds = stat?.totalReadTimeSeconds ?: 0L
        annotations = dao.getAnnotationsForBook(file.absolutePath)
        while (true) {
            delay(1000)
            readSeconds++
            if (readSeconds % 10 == 0L) dao.updateReadingStat(
                ReadingStatEntity(file.absolutePath, totalPages, currentPage, readSeconds, System.currentTimeMillis())
            )
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            val name = context.contentResolver.query(it, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "book_${System.currentTimeMillis()}"
            val temp = File(context.cacheDir, name.replace('/', '_'))
            context.contentResolver.openInputStream(it)?.use { i -> temp.outputStream().use { o -> i.copyTo(o) } }
            selectedFile = temp
        }
    }

    val movePage: (Int) -> Unit = { delta ->
        val next = (currentPage + delta).coerceIn(0, maxOf(0, totalPages - 1))
        if (next != currentPage) {
            currentPage = next
            pageTurnCount++
            if (pageTurnCount % 5 == 0) onRequestFullRefresh()
        }
    }
    LaunchedEffect(totalPages, currentPage, isDualPage) {
        val step = if (isDualPage) 2 else 1
        onBindPageActions({ movePage(-step) }, { movePage(step) })
    }

    Box(Modifier.fillMaxSize().background(Color.White)) {
        if (selectedFile == null) {
            Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                Text("Crema NeoReader", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                Spacer(Modifier.height(8.dp))
                Text("크레마 팔레트 Android 14 최적화 뷰어", fontSize = 14.sp, color = Color.DarkGray)
                Spacer(Modifier.height(24.dp))
                OutlinedButton(onClick = { filePicker.launch(arrayOf("*/*")) }) {
                    Text("전자책 열기 (EPUB / PDF / CBZ / CBR / ZIP / TXT)", color = Color.Black)
                }
            }
        } else {
            val file = selectedFile!!
            val ext = file.extension.lowercase()
            when (ext) {
                "pdf", "cbz", "cbr", "zip" -> {
                    var bitmap by remember(file) { mutableStateOf<Bitmap?>(null) }
                    LaunchedEffect(file, currentPage, isDualPage) {
                        withContext(Dispatchers.IO) {
                            if (ext == "pdf") {
                                val engine = MuPdfEngine(file.absolutePath)
                                totalPages = engine.totalPages
                                bitmap = if (isDualPage) engine.renderDualPage(currentPage) else engine.renderPage(currentPage)
                                engine.close()
                            } else {
                                val engine = ComicEngine(file, context.cacheDir)
                                totalPages = engine.totalPages
                                bitmap = engine.getPageBitmap(currentPage, isDualPage, isRightToLeft = true)
                            }
                        }
                    }
                    bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                }
                "txt" -> {
                    val engine = remember(file) { TxtPaginationEngine(file) }
                    totalPages = engine.totalPages
                    if (isDualPage) Row(Modifier.fillMaxSize().padding(16.dp)) {
                        Text(engine.getPageText(currentPage), color = Color.Black, fontSize = 16.sp, modifier = Modifier.weight(1f).padding(end = 8.dp))
                        Box(Modifier.width(1.dp).fillMaxHeight().background(Color.LightGray))
                        Text(if (currentPage + 1 < totalPages) engine.getPageText(currentPage + 1) else "", color = Color.Black, fontSize = 16.sp, modifier = Modifier.weight(1f).padding(start = 8.dp))
                    } else Text(engine.getPageText(currentPage), color = Color.Black, fontSize = 19.sp, lineHeight = 30.sp, modifier = Modifier.fillMaxSize().padding(20.dp))
                }
                "epub" -> {
                    val epub = remember(file) { EpubPackageManager(file, context.cacheDir) }
                    totalPages = maxOf(1, epub.spineHtmlFiles.size)
                    val target = epub.spineHtmlFiles.getOrNull(currentPage)
                    val vertical = isVerticalJapanese
                    AndroidView(
                        factory = { ctx -> EpubVerticalWebView(ctx) { pendingSelectedText = it }.also { epubWebViewRef = it } },
                        update = { web ->
                            web.vertical = vertical
                            val url = target?.let { Uri.fromFile(it).toString() }
                            if (url != null && web.tag != url) { web.tag = url; web.loadUrl(url) }
                            else web.injectNeoReaderStyles(vertical)
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
                else -> Text("지원하지 않는 형식입니다: ${file.name}", color = Color.Black, modifier = Modifier.align(Alignment.Center))
            }

            val step = if (isDualPage) 2 else 1
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.width(65.dp).fillMaxHeight().clickable(remember { MutableInteractionSource() }, null) { movePage(-step) })
                val center = Modifier.weight(1f).fillMaxHeight()
                Box(if (ext == "epub") center else center.clickable(remember { MutableInteractionSource() }, null) { isMenuVisible = !isMenuVisible })
                Box(Modifier.width(65.dp).fillMaxHeight().clickable(remember { MutableInteractionSource() }, null) { movePage(step) })
            }

            if (isMenuVisible) {
                Row(
                    Modifier.fillMaxWidth().background(Color.White).border(1.dp, Color.Black)
                        .padding(horizontal = 12.dp, vertical = 8.dp).align(Alignment.TopCenter),
                    Arrangement.SpaceBetween, Alignment.CenterVertically
                ) {
                    TextButton(onClick = { selectedFile = null }) { Text("< 서재", color = Color.Black) }
                    Text(file.name, color = Color.Black, maxLines = 1, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
                    if (ext == "epub") TextButton(onClick = { isVerticalJapanese = !isVerticalJapanese }) {
                        Text(if (isVerticalJapanese) "세로쓰기" else "가로쓰기", color = Color.Black)
                    }
                    TextButton(onClick = {
                        scope.launch {
                            dao.insertAnnotation(AnnotationEntity(bookPath = file.absolutePath, type = "BOOKMARK", pageIndex = currentPage, selectedText = "Page ${currentPage + 1} 북마크", noteContent = null))
                            annotations = dao.getAnnotationsForBook(file.absolutePath)
                        }
                    }) { Text("북마크+", color = Color.Black, fontWeight = FontWeight.Bold) }
                }
                Column(Modifier.fillMaxWidth().background(Color.White).border(1.dp, Color.Black).padding(12.dp).align(Alignment.BottomCenter)) {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                        val percent = if (totalPages > 0) (currentPage + 1) * 100 / totalPages else 0
                        Text("진행률: ${currentPage + 1} / $totalPages ($percent%)", color = Color.Black, fontWeight = FontWeight.Bold)
                        Text("독서 시간: ${readSeconds / 60}분 ${readSeconds % 60}초", color = Color.Black)
                    }
                    Slider(
                        value = (currentPage + 1).toFloat(),
                        onValueChange = { currentPage = (it.toInt() - 1).coerceIn(0, maxOf(0, totalPages - 1)) },
                        valueRange = 1f..maxOf(1f, totalPages.toFloat()),
                        colors = SliderDefaults.colors(thumbColor = Color.Black, activeTrackColor = Color.Black)
                    )
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
                        OutlinedButton(onClick = { isThumbnailVisible = !isThumbnailVisible; isAnnotationSheetVisible = false }) { Text("썸네일", color = Color.Black) }
                        OutlinedButton(onClick = { isAnnotationSheetVisible = !isAnnotationSheetVisible; isThumbnailVisible = false }) { Text("메모(${annotations.size})", color = Color.Black) }
                        OutlinedButton(onClick = { isDualPage = !isDualPage }) { Text(if (isDualPage) "단일면" else "이중면", color = Color.Black) }
                        OutlinedButton(onClick = onRequestFullRefresh) { Text("잔상제거", color = Color.Black) }
                    }
                }
            }

            pendingSelectedText?.let { selected ->
                val dismiss = { pendingSelectedText = null; noteInput = "" }
                AlertDialog(
                    onDismissRequest = dismiss, containerColor = Color.White,
                    title = { Text("하이라이트 및 메모", color = Color.Black) },
                    text = {
                        Column {
                            Text("\"$selected\"", color = Color.DarkGray, maxLines = 3)
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(value = noteInput, onValueChange = { noteInput = it }, label = { Text("메모 입력 (선택사항)") })
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            epubWebViewRef?.highlightCurrentSelection()
                            val note = noteInput.ifBlank { null }
                            scope.launch {
                                dao.insertAnnotation(AnnotationEntity(bookPath = file.absolutePath, type = if (note == null) "HIGHLIGHT" else "NOTE", pageIndex = currentPage, selectedText = selected, noteContent = note))
                                annotations = dao.getAnnotationsForBook(file.absolutePath)
                                dismiss()
                            }
                        }) { Text("저장", color = Color.Black, fontWeight = FontWeight.Bold) }
                    },
                    dismissButton = { TextButton(onClick = dismiss) { Text("취소", color = Color.Black) } }
                )
            }

            if (isAnnotationSheetVisible) Column(
                Modifier.fillMaxWidth().fillMaxHeight(0.55f).background(Color.White).border(1.dp, Color.Black).padding(12.dp).align(Alignment.BottomCenter)
            ) {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                    Text("북마크 / 하이라이트 / 메모", fontWeight = FontWeight.Bold, color = Color.Black)
                    TextButton(onClick = { isAnnotationSheetVisible = false }) { Text("닫기", color = Color.Black) }
                }
                LazyColumn {
                    items(annotations) { item ->
                        Column(Modifier.fillMaxWidth().clickable { currentPage = item.pageIndex; isAnnotationSheetVisible = false }.padding(vertical = 8.dp)) {
                            Text("[${item.type}] Page ${item.pageIndex + 1}", fontWeight = FontWeight.Bold, color = Color.Black)
                            item.selectedText?.let { Text(it, color = Color.DarkGray, maxLines = 2) }
                            item.noteContent?.let { Text("메모: $it", color = Color.Black) }
                            HorizontalDivider(color = Color.LightGray)
                        }
                    }
                }
            }

            if (isThumbnailVisible) Column(
                Modifier.fillMaxWidth().fillMaxHeight(0.6f).background(Color.White).border(1.dp, Color.Black).padding(8.dp).align(Alignment.BottomCenter)
            ) {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                    Text("페이지 썸네일", fontWeight = FontWeight.Bold, color = Color.Black, modifier = Modifier.padding(8.dp))
                    TextButton(onClick = { isThumbnailVisible = false }) { Text("닫기", color = Color.Black) }
                }
                LazyVerticalGrid(columns = GridCells.Fixed(3)) {
                    items(totalPages) { index ->
                        var thumb by remember(file, index) { mutableStateOf<Bitmap?>(null) }
                        LaunchedEffect(file, index) {
                            withContext(Dispatchers.IO) {
                                thumb = when (ext) {
                                    "pdf" -> MuPdfEngine(file.absolutePath).let { e -> e.renderPage(index, 0.35f).also { e.close() } }
                                    "cbz", "cbr", "zip" -> ComicEngine(file, context.cacheDir).getPageBitmap(index, false, isThumbnail = true)
                                    else -> null
                                }
                            }
                        }
                        Column(
                            Modifier.padding(4.dp).aspectRatio(0.7f).border(if (index == currentPage) 2.dp else 1.dp, Color.Black)
                                .clickable { currentPage = index; isThumbnailVisible = false },
                            Arrangement.Center, Alignment.CenterHorizontally
                        ) {
                            thumb?.let { Image(it.asImageBitmap(), null, Modifier.weight(1f).fillMaxWidth(), contentScale = ContentScale.Fit) }
                            Text("${index + 1}", color = Color.Black, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}
