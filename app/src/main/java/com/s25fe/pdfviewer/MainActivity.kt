package com.s25fe.pdfviewer

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Xml
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

enum class DocKind { PDF, WORD, EXCEL, POWERPOINT, UNKNOWN }

data class ExcelSheetData(val name: String, val rows: List<List<String>>)
data class PptxSlideData(val number: Int, val lines: List<String>)

sealed class DocumentContent {
    data class PdfPages(val pages: List<Bitmap>) : DocumentContent()
    data class WordParagraphs(val paragraphs: List<String>) : DocumentContent()
    data class ExcelWorkbook(val sheets: List<ExcelSheetData>) : DocumentContent()
    data class PowerPointSlides(val slides: List<PptxSlideData>) : DocumentContent()
    data class Notice(val message: String) : DocumentContent()
}

private val SUPPORTED_MIME_TYPES = arrayOf(
    "application/pdf",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "text/csv"
)

class MainActivity : ComponentActivity() {
    private var incomingDocUri by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        incomingDocUri = extractDocUri(intent)

        setContent {
            val useDark = isSystemInDarkTheme()
            val colorScheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val context = LocalContext.current
                if (useDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else {
                if (useDark) darkColorScheme() else lightColorScheme()
            }

            MaterialTheme(colorScheme = colorScheme) {
                DocumentReadAndShareScreen(
                    initialUri = incomingDocUri,
                    onUriChanged = { incomingDocUri = it }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        extractDocUri(intent)?.let { incomingDocUri = it }
    }

    private fun extractDocUri(intent: Intent?): Uri? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            else -> null
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocumentReadAndShareScreen(
    initialUri: Uri?,
    onUriChanged: (Uri?) -> Unit
) {
    val context = LocalContext.current
    var content by remember { mutableStateOf<DocumentContent?>(null) }
    var fileName by remember { mutableStateOf("Файл не выбран") }
    var isLoading by remember { mutableStateOf(false) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var selectedSheetIdx by remember { mutableIntStateOf(0) }

    fun setZoomClamped(targetScale: Float) {
        val next = targetScale.coerceIn(1f, 4f)
        zoomScale = next
        if (next <= 1.01f) {
            zoomScale = 1f
            panX = 0f
            panY = 0f
        } else {
            val maxX = (viewportSize.width * (next - 1f)) / 2f
            val maxY = (viewportSize.height * (next - 1f)) / 2f
            panX = panX.coerceIn(-maxX, maxX)
            panY = panY.coerceIn(-maxY, maxY)
        }
    }

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onUriChanged(uri)
        }
    }

    LaunchedEffect(initialUri) {
        val uri = initialUri ?: return@LaunchedEffect
        isLoading = true
        zoomScale = 1f
        panX = 0f
        panY = 0f
        selectedSheetIdx = 0
        fileName = resolveDisplayName(context, uri)
        val mime = context.contentResolver.getType(uri)
        content = loadDocumentContent(context, uri, fileName, mime)
        isLoading = false
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = if (initialUri == null) "PDF Лист" else fileName,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (content != null) {
                            Text(
                                text = "Только чтение · ${(zoomScale * 100).roundToInt()}%",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    if (content != null) {
                        IconButton(onClick = { setZoomClamped(zoomScale - 0.5f) }) {
                            Icon(Icons.Rounded.Remove, contentDescription = "Уменьшить")
                        }
                        TextButton(onClick = { setZoomClamped(1f) }) {
                            Text("${(zoomScale * 100).roundToInt()}%")
                        }
                        IconButton(onClick = { setZoomClamped(zoomScale + 0.5f) }) {
                            Icon(Icons.Rounded.Add, contentDescription = "Увеличить")
                        }
                    }
                    IconButton(onClick = { openDocLauncher.launch(SUPPORTED_MIME_TYPES) }) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = "Открыть файл")
                    }
                }
            )
        },
        bottomBar = {
            if (initialUri != null) {
                Surface(tonalElevation = 3.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { openDocLauncher.launch(SUPPORTED_MIME_TYPES) },
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text("Другой файл")
                        }
                        Button(
                            onClick = {
                                initialUri?.let { shareDocumentToApps(context, it, fileName) }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Переслать файл")
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .clipToBounds()
                .onSizeChanged { viewportSize = it }
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
        ) {
            when {
                isLoading -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
                initialUri == null || content == null -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Description,
                            contentDescription = null,
                            modifier = Modifier.size(56.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "Откройте PDF, Word, Excel или PowerPoint",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Безопасный просмотр без редактирования и быстрая пересылка в Telegram, WhatsApp или по почте.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = { openDocLauncher.launch(SUPPORTED_MIME_TYPES) },
                            modifier = Modifier.height(48.dp)
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Выбрать документ")
                        }
                    }
                }
                else -> {
                    val zoomModifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (zoomScale > 1.1f) setZoomClamped(1f) else setZoomClamped(2.2f)
                                }
                            )
                        }
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                do {
                                    val event = awaitPointerEvent()
                                    val pointerCount = event.changes.count { it.pressed }
                                    if (pointerCount >= 2 || zoomScale > 1.01f) {
                                        val zoomChange = event.calculateZoom()
                                        val panChange = event.calculatePan()
                                        if (zoomChange != 1f || (zoomScale > 1.01f && (panChange.x != 0f || panChange.y != 0f))) {
                                            val nextScale = (zoomScale * zoomChange).coerceIn(1f, 4f)
                                            zoomScale = nextScale
                                            if (nextScale <= 1.01f) {
                                                zoomScale = 1f
                                                panX = 0f
                                                panY = 0f
                                            } else {
                                                val maxX = (viewportSize.width * (nextScale - 1f)) / 2f
                                                val maxY = (viewportSize.height * (nextScale - 1f)) / 2f
                                                panX = (panX + panChange.x).coerceIn(-maxX, maxX)
                                                panY = (panY + panChange.y).coerceIn(-maxY, maxY)
                                            }
                                            event.changes.forEach { it.consume() }
                                        }
                                    }
                                } while (event.changes.any { it.pressed })
                            }
                        }
                        .graphicsLayer(
                            scaleX = zoomScale,
                            scaleY = zoomScale,
                            translationX = panX,
                            translationY = panY
                        )

                    when (val doc = content) {
                        is DocumentContent.PdfPages -> {
                            LazyColumn(
                                modifier = zoomModifier,
                                contentPadding = PaddingValues(12.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                itemsIndexed(doc.pages) { index, bitmap ->
                                    Card(
                                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Image(
                                            bitmap = bitmap.asImageBitmap(),
                                            contentDescription = "Страница ${index + 1}",
                                            contentScale = ContentScale.FillWidth,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    }
                                }
                            }
                        }
                        is DocumentContent.WordParagraphs -> {
                            LazyColumn(
                                modifier = zoomModifier,
                                contentPadding = PaddingValues(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                items(doc.paragraphs) { paragraph ->
                                    Text(
                                        text = paragraph,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                        is DocumentContent.ExcelWorkbook -> {
                            Column(modifier = Modifier.fillMaxSize()) {
                                if (doc.sheets.size > 1) {
                                    ScrollableTabRow(selectedTabIndex = selectedSheetIdx.coerceIn(0, doc.sheets.lastIndex)) {
                                        doc.sheets.forEachIndexed { idx, sheet ->
                                            Tab(
                                                selected = selectedSheetIdx == idx,
                                                onClick = { selectedSheetIdx = idx },
                                                text = { Text(sheet.name, maxLines = 1) }
                                            )
                                        }
                                    }
                                }
                                val sheet = doc.sheets.getOrNull(selectedSheetIdx)
                                if (sheet != null) {
                                    LazyColumn(
                                        modifier = zoomModifier.horizontalScroll(rememberScrollState()),
                                        contentPadding = PaddingValues(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        itemsIndexed(sheet.rows) { rIdx, row ->
                                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                row.forEach { cell ->
                                                    Surface(
                                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                                        color = if (rIdx == 0) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface,
                                                        modifier = Modifier.widthIn(min = 96.dp, max = 260.dp)
                                                    ) {
                                                        Text(
                                                            text = cell,
                                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                                            fontSize = 13.sp,
                                                            fontWeight = if (rIdx == 0) FontWeight.SemiBold else FontWeight.Normal
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        is DocumentContent.PowerPointSlides -> {
                            LazyColumn(
                                modifier = zoomModifier,
                                contentPadding = PaddingValues(14.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                items(doc.slides) { slide ->
                                    Card(
                                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(16.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = "Слайд ${slide.number}",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            slide.lines.forEach { line ->
                                                Text(
                                                    text = line,
                                                    style = MaterialTheme.typography.bodyMedium
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        is DocumentContent.Notice -> {
                            Box(modifier = Modifier.fillMaxSize().padding(24.dp)) {
                                Text(
                                    text = doc.message,
                                    modifier = Modifier.align(Alignment.Center),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                            }
                        }
                        null -> Unit
                    }
                }
            }
        }
    }
}

private fun detectDocKind(fileName: String, mimeType: String?): DocKind {
    val lower = fileName.lowercase()
    val mime = (mimeType ?: "").lowercase()
    return when {
        lower.endsWith(".pdf") || mime == "application/pdf" -> DocKind.PDF
        lower.endsWith(".docx") || mime.contains("wordprocessingml") -> DocKind.WORD
        lower.endsWith(".xlsx") || lower.endsWith(".csv") || mime.contains("spreadsheetml") || mime == "text/csv" -> DocKind.EXCEL
        lower.endsWith(".pptx") || mime.contains("presentationml") -> DocKind.POWERPOINT
        else -> DocKind.UNKNOWN
    }
}

private fun resolveDisplayName(context: Context, uri: Uri): String {
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (cursor.moveToFirst() && nameIndex >= 0) {
            return cursor.getString(nameIndex) ?: "document"
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "document"
}

private suspend fun loadDocumentContent(
    context: Context,
    uri: Uri,
    fileName: String,
    mimeType: String?
): DocumentContent = withContext(Dispatchers.IO) {
    try {
        when (detectDocKind(fileName, mimeType)) {
            DocKind.PDF -> DocumentContent.PdfPages(renderPdfPages(context, uri))
            DocKind.WORD -> {
                val paragraphs = parseDocxParagraphs(context, uri)
                if (paragraphs.isEmpty()) DocumentContent.Notice("Документ Word пуст.") else DocumentContent.WordParagraphs(paragraphs)
            }
            DocKind.EXCEL -> {
                val sheets = if (fileName.lowercase().endsWith(".csv")) {
                    parseCsvSheets(context, uri)
                } else {
                    parseXlsxSheets(context, uri)
                }
                if (sheets.isEmpty()) DocumentContent.Notice("Таблица пуста.") else DocumentContent.ExcelWorkbook(sheets)
            }
            DocKind.POWERPOINT -> {
                val slides = parsePptxSlides(context, uri)
                if (slides.isEmpty()) DocumentContent.Notice("Слайды не найдены.") else DocumentContent.PowerPointSlides(slides)
            }
            DocKind.UNKNOWN -> DocumentContent.Notice("Формат файла поддерживается для пересылки. Нажмите «Переслать файл» ниже.")
        }
    } catch (e: Exception) {
        DocumentContent.Notice("Не удалось прочитать файл. Вы можете сразу переслать его кнопкой ниже.")
    }
}

private fun renderPdfPages(context: Context, uri: Uri): List<Bitmap> {
    val result = mutableListOf<Bitmap>()
    val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return result
    pfd.use { descriptor ->
        PdfRenderer(descriptor).use { renderer ->
            val maxWidth = (context.resources.displayMetrics.widthPixels * 1.75f).toInt().coerceIn(1080, 2400)
            for (i in 0 until renderer.pageCount) {
                renderer.openPage(i).use { page ->
                    val scale = maxWidth.toFloat() / page.width.toFloat()
                    val targetHeight = (page.height * scale).toInt().coerceAtLeast(1)
                    val bitmap = Bitmap.createBitmap(maxWidth, targetHeight, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    result.add(bitmap)
                }
            }
        }
    }
    return result
}

private fun readZipEntries(context: Context, uri: Uri): Map<String, ByteArray> {
    val entries = mutableMapOf<String, ByteArray>()
    context.contentResolver.openInputStream(uri)?.use { stream ->
        ZipInputStream(stream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    entries[entry.name] = zis.readBytes()
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }
    return entries
}

private fun parseDocxParagraphs(context: Context, uri: Uri): List<String> {
    val entries = readZipEntries(context, uri)
    val docBytes = entries["word/document.xml"] ?: return emptyList()
    val parser = Xml.newPullParser()
    parser.setInput(ByteArrayInputStream(docBytes), "UTF-8")
    val paragraphs = mutableListOf<String>()
    val current = StringBuilder()
    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        when (event) {
            XmlPullParser.START_TAG -> {
                if (parser.name == "w:p") current.clear()
            }
            XmlPullParser.TEXT -> current.append(parser.text)
            XmlPullParser.END_TAG -> {
                if (parser.name == "w:p") {
                    val line = current.toString().trim()
                    if (line.isNotEmpty()) paragraphs.add(line)
                }
            }
        }
        event = parser.next()
    }
    return paragraphs
}

private fun parseCsvSheets(context: Context, uri: Uri): List<ExcelSheetData> {
    val rows = mutableListOf<List<String>>()
    context.contentResolver.openInputStream(uri)?.use { stream ->
        BufferedReader(InputStreamReader(stream)).useLines { lines ->
            lines.take(400).forEach { line ->
                rows.add(line.split(',', ';'))
            }
        }
    }
    return listOf(ExcelSheetData("CSV", rows))
}

private fun parseXlsxSheets(context: Context, uri: Uri): List<ExcelSheetData> {
    val entries = readZipEntries(context, uri)
    val sharedStrings = mutableListOf<String>()
    entries["xl/sharedStrings.xml"]?.let { ssBytes ->
        val p = Xml.newPullParser()
        p.setInput(ByteArrayInputStream(ssBytes), "UTF-8")
        val sb = StringBuilder()
        var inSi = false
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> if (p.name == "si") { sb.clear(); inSi = true }
                XmlPullParser.TEXT -> if (inSi) sb.append(p.text)
                XmlPullParser.END_TAG -> if (p.name == "si") { sharedStrings.add(sb.toString()); inSi = false }
            }
            ev = p.next()
        }
    }

    val sheetEntries = entries.keys
        .filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }
        .sortedBy { it.filter(Char::isDigit).toIntOrNull() ?: 0 }

    return sheetEntries.mapIndexed { idx, path ->
        val sheetBytes = entries[path]!!
        val p = Xml.newPullParser()
        p.setInput(ByteArrayInputStream(sheetBytes), "UTF-8")
        val rows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        var cellType = ""
        val cellVal = StringBuilder()
        var inV = false
        var inT = false
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "row" -> currentRow = mutableListOf()
                    "c" -> {
                        cellType = p.getAttributeValue(null, "t") ?: ""
                        cellVal.clear()
                    }
                    "v" -> inV = true
                    "t" -> inT = true
                }
                XmlPullParser.TEXT -> if (inV || inT) cellVal.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) {
                    "v" -> inV = false
                    "t" -> inT = false
                    "c" -> {
                        val raw = cellVal.toString()
                        val resolved = if (cellType == "s") {
                            sharedStrings.getOrElse(raw.toIntOrNull() ?: -1) { raw }
                        } else {
                            raw
                        }
                        currentRow.add(resolved)
                    }
                    "row" -> if (currentRow.isNotEmpty() && rows.size < 400) rows.add(currentRow)
                }
            }
            ev = p.next()
        }
        ExcelSheetData("Лист ${idx + 1}", rows)
    }
}

private fun parsePptxSlides(context: Context, uri: Uri): List<PptxSlideData> {
    val entries = readZipEntries(context, uri)
    val slidePaths = entries.keys
        .filter { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }
        .sortedBy { it.filter(Char::isDigit).toIntOrNull() ?: 0 }

    return slidePaths.mapIndexed { idx, path ->
        val p = Xml.newPullParser()
        p.setInput(ByteArrayInputStream(entries[path]!!), "UTF-8")
        val lines = mutableListOf<String>()
        val cur = StringBuilder()
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> if (p.name == "a:p") cur.clear()
                XmlPullParser.TEXT -> cur.append(p.text)
                XmlPullParser.END_TAG -> if (p.name == "a:p") {
                    val txt = cur.toString().trim()
                    if (txt.isNotEmpty()) lines.add(txt)
                }
            }
            ev = p.next()
        }
        PptxSlideData(idx + 1, if (lines.isEmpty()) listOf("(Слайд без текста)") else lines)
    }
}

private fun resolveMimeType(context: Context, uri: Uri, fileName: String): String {
    context.contentResolver.getType(uri)?.let { return it }
    val lower = fileName.lowercase()
    return when {
        lower.endsWith(".pdf") -> "application/pdf"
        lower.endsWith(".docx") -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        lower.endsWith(".xlsx") -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        lower.endsWith(".xls") -> "application/vnd.ms-excel"
        lower.endsWith(".pptx") -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        lower.endsWith(".csv") -> "text/csv"
        else -> "*/*"
    }
}

private fun shareDocumentToApps(context: Context, sourceUri: Uri, fileName: String) {
    try {
        val shareDir = File(context.cacheDir, "shared_docs").apply { mkdirs() }
        shareDir.listFiles()?.forEach { it.delete() }

        val cachedFile = File(shareDir, fileName.ifBlank { "document" })
        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            FileOutputStream(cachedFile).use { output ->
                input.copyTo(output)
            }
        }

        val shareUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            cachedFile
        )

        val mime = resolveMimeType(context, sourceUri, fileName)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, shareUri)
            putExtra(Intent.EXTRA_SUBJECT, fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        context.startActivity(Intent.createChooser(sendIntent, "Переслать файл через"))
    } catch (e: Exception) {
        Toast.makeText(context, "Не удалось подготовить файл для отправки", Toast.LENGTH_SHORT).show()
    }
}
