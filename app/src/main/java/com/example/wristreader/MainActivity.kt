package com.example.wristreader

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Xml
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.weight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                WristReaderApp()
            }
        }
    }
}

private const val PREFS_NAME = "wrist_reader_prefs"
private const val PREF_LAST_URI = "last_uri"
private const val PREF_LAST_NAME = "last_name"
private const val MIME_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

@Composable
private fun WristReaderApp() {
    val context = LocalContext.current
    val preferences = remember(context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    var activeUri by rememberSaveable { mutableStateOf<String?>(null) }
    var activeName by rememberSaveable { mutableStateOf("") }
    var homeError by rememberSaveable { mutableStateOf<String?>(null) }
    var recentUri by rememberSaveable { mutableStateOf(preferences.getString(PREF_LAST_URI, null)) }
    var recentName by rememberSaveable { mutableStateOf(preferences.getString(PREF_LAST_NAME, null)) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Some document providers do not offer persistable URI access.
            }

            val name = queryDisplayName(context, uri) ?: "Документ"
            preferences.edit()
                .putString(PREF_LAST_URI, uri.toString())
                .putString(PREF_LAST_NAME, name)
                .apply()
            recentUri = uri.toString()
            recentName = name
            activeUri = uri.toString()
            activeName = name
            homeError = null
        }
    }

    val openPicker = {
        picker.launch(arrayOf("application/pdf", MIME_DOCX))
    }

    BackHandler(enabled = activeUri != null) {
        activeUri = null
    }

    if (activeUri == null) {
        HomeScreen(
            recentName = recentName,
            error = homeError,
            onOpen = openPicker,
            onContinue = {
                val uri = recentUri
                if (uri.isNullOrBlank()) {
                    homeError = "Сначала выберите PDF или DOCX"
                } else {
                    activeUri = uri
                    activeName = recentName ?: "Документ"
                    homeError = null
                }
            }
        )
    } else {
        ReaderScreen(
            uriString = activeUri!!,
            documentName = activeName,
            onClose = { activeUri = null }
        )
    }
}

@Composable
private fun HomeScreen(
    recentName: String?,
    error: String?,
    onOpen: () -> Unit,
    onContinue: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "Читалка",
            fontSize = 23.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(5.dp))
        Text(
            text = "PDF · DOCX",
            fontSize = 13.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(14.dp))
        Button(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
            Text("Открыть файл", fontSize = 14.sp)
        }

        if (!recentName.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Продолжить",
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = recentName,
                fontSize = 10.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (!error.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(error, fontSize = 11.sp, textAlign = TextAlign.Center)
        }
    }
}

private sealed class LoadedDocument {
    data class Pdf(val pageCount: Int) : LoadedDocument()
    data class Docx(val paragraphs: List<String>) : LoadedDocument()
}

@Composable
private fun ReaderScreen(
    uriString: String,
    documentName: String,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    var loadedDocument by remember(uriString) { mutableStateOf<LoadedDocument?>(null) }
    var loading by remember(uriString) { mutableStateOf(true) }
    var loadError by remember(uriString) { mutableStateOf<String?>(null) }

    LaunchedEffect(uriString) {
        loading = true
        loadError = null
        loadedDocument = null
        try {
            loadedDocument = withContext(Dispatchers.IO) {
                DocumentLoader.load(context, Uri.parse(uriString), documentName)
            }
        } catch (exception: Exception) {
            loadError = exception.message ?: "Не удалось открыть документ"
        } finally {
            loading = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "‹",
                fontSize = 25.sp,
                modifier = Modifier
                    .size(38.dp)
                    .clickable(onClick = onClose),
                textAlign = TextAlign.Center
            )
            Text(
                text = documentName,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }

        when {
            loading -> {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Открываю документ…", fontSize = 12.sp, textAlign = TextAlign.Center)
                }
            }

            loadError != null -> {
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = loadError ?: "Ошибка",
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = onClose) { Text("Назад") }
                }
            }

            loadedDocument is LoadedDocument.Pdf -> {
                PdfReaderContent(
                    uriString = uriString,
                    pageCount = (loadedDocument as LoadedDocument.Pdf).pageCount,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            }

            loadedDocument is LoadedDocument.Docx -> {
                DocxReaderContent(
                    (loadedDocument as LoadedDocument.Docx).paragraphs,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun PdfReaderContent(uriString: String, pageCount: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var pageIndex by remember(uriString) { mutableIntStateOf(0) }
    var pageBitmap by remember(uriString) { mutableStateOf<ImageBitmap?>(null) }
    var renderError by remember(uriString) { mutableStateOf<String?>(null) }
    var rendering by remember(uriString) { mutableStateOf(false) }

    LaunchedEffect(uriString, pageIndex) {
        rendering = true
        renderError = null
        pageBitmap = null
        try {
            val bitmap = withContext(Dispatchers.IO) {
                PdfDocumentReader.renderPage(context, Uri.parse(uriString), pageIndex)
            }
            pageBitmap = bitmap.asImageBitmap()
        } catch (exception: Exception) {
            renderError = exception.message ?: "Не удалось отобразить страницу"
        } finally {
            rendering = false
        }
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { if (pageIndex > 0) pageIndex-- },
                enabled = pageIndex > 0,
                modifier = Modifier.size(42.dp)
            ) { Text("‹", fontSize = 18.sp) }

            Text(
                text = "${pageIndex + 1} / $pageCount",
                fontSize = 12.sp,
                textAlign = TextAlign.Center
            )

            Button(
                onClick = { if (pageIndex < pageCount - 1) pageIndex++ },
                enabled = pageIndex < pageCount - 1,
                modifier = Modifier.size(42.dp)
            ) { Text("›", fontSize = 18.sp) }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopCenter
        ) {
            when {
                pageBitmap != null -> Image(
                    bitmap = pageBitmap!!,
                    contentDescription = "Страница PDF ${pageIndex + 1}",
                    modifier = Modifier.fillMaxWidth(),
                    contentScale = ContentScale.FillWidth
                )
                rendering -> Text(
                    "Загружаю страницу…",
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 18.dp)
                )
                renderError != null -> Text(
                    renderError ?: "Ошибка страницы",
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }
    }
}

@Composable
private fun DocxReaderContent(paragraphs: List<String>, modifier: Modifier = Modifier) {
    var fontSize by rememberSaveable { mutableFloatStateOf(15f) }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { fontSize = (fontSize - 1f).coerceAtLeast(11f) },
                enabled = fontSize > 11f,
                modifier = Modifier.size(42.dp)
            ) { Text("A−", fontSize = 12.sp) }
            Text("Размер ${fontSize.toInt()}", fontSize = 11.sp)
            Button(
                onClick = { fontSize = (fontSize + 1f).coerceAtMost(21f) },
                enabled = fontSize < 21f,
                modifier = Modifier.size(42.dp)
            ) { Text("A+", fontSize = 12.sp) }
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            itemsIndexed(paragraphs) { _, paragraph ->
                Text(
                    text = paragraph,
                    fontSize = fontSize.sp,
                    lineHeight = (fontSize * 1.35f).sp,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

private object DocumentLoader {
    fun load(context: Context, uri: Uri, displayName: String): LoadedDocument {
        val mimeType = context.contentResolver.getType(uri).orEmpty()
        val isPdf = mimeType.equals("application/pdf", ignoreCase = true) ||
            displayName.endsWith(".pdf", ignoreCase = true)
        val isDocx = mimeType.equals(MIME_DOCX, ignoreCase = true) ||
            displayName.endsWith(".docx", ignoreCase = true)

        return when {
            isPdf -> LoadedDocument.Pdf(PdfDocumentReader.pageCount(context, uri))
            isDocx -> LoadedDocument.Docx(DocxTextReader.read(context, uri))
            else -> throw IOException("Формат не поддерживается. Выберите PDF или DOCX.")
        }
    }
}

private object PdfDocumentReader {
    fun pageCount(context: Context, uri: Uri): Int {
        val descriptor = openDescriptor(context, uri)
        descriptor.use { fileDescriptor ->
            PdfRenderer(fileDescriptor).use { renderer ->
                if (renderer.pageCount <= 0) throw IOException("В PDF нет страниц")
                return renderer.pageCount
            }
        }
    }

    fun renderPage(context: Context, uri: Uri, pageIndex: Int): Bitmap {
        val descriptor = openDescriptor(context, uri)
        descriptor.use { fileDescriptor ->
            PdfRenderer(fileDescriptor).use { renderer ->
                if (pageIndex !in 0 until renderer.pageCount) {
                    throw IOException("Страница не найдена")
                }
                val page = renderer.openPage(pageIndex)
                page.use {
                    // Bound both dimensions to avoid huge allocations on long PDF pages.
                    val scale = minOf(
                        900f / it.width.toFloat(),
                        1800f / it.height.toFloat()
                    )
                    val targetWidth = (it.width * scale).roundToInt().coerceAtLeast(1)
                    val targetHeight = (it.height * scale).roundToInt().coerceAtLeast(1)
                    val bitmap = Bitmap.createBitmap(
                        targetWidth,
                        targetHeight,
                        Bitmap.Config.ARGB_8888
                    )
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    val transform = Matrix().apply {
                        setScale(
                            targetWidth.toFloat() / it.width,
                            targetHeight.toFloat() / it.height
                        )
                    }
                    it.render(
                        bitmap,
                        null,
                        transform,
                        PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
                    )
                    return bitmap
                }
            }
        }
    }

    private fun openDescriptor(context: Context, uri: Uri): ParcelFileDescriptor {
        return context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("Не удалось прочитать файл")
    }
}

private object DocxTextReader {
    private const val MAX_XML_BYTES = 30 * 1024 * 1024

    fun read(context: Context, uri: Uri): List<String> {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Не удалось открыть DOCX")
        val documentXml = input.use { stream ->
            ZipInputStream(stream).use { zip ->
                var found: ByteArray? = null
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == "word/document.xml") {
                        found = readEntryWithLimit(zip, MAX_XML_BYTES)
                        break
                    }
                    zip.closeEntry()
                }
                found ?: throw IOException("В DOCX не найден основной текст")
            }
        }

        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(ByteArrayInputStream(documentXml), "UTF-8")

        val paragraphs = mutableListOf<String>()
        var paragraph = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name.substringAfter(':')) {
                        "p" -> paragraph = StringBuilder()
                        "t" -> paragraph.append(parser.nextText())
                        "tab" -> paragraph.append(' ')
                        "br", "cr" -> paragraph.append('\n')
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name.substringAfter(':') == "p") {
                        val text = paragraph.toString().trim()
                        if (text.isNotEmpty()) paragraphs += text
                    }
                }
            }
            event = parser.next()
        }

        if (paragraphs.isEmpty()) throw IOException("В DOCX не найден текст")
        return paragraphs
    }

    private fun readEntryWithLimit(zip: ZipInputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val count = zip.read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw IOException("DOCX слишком большой для часов")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    var cursor: Cursor? = null
    return try {
        cursor = context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )
        if (cursor?.moveToFirst() == true) {
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0) cursor.getString(index) else null
        } else {
            null
        }
    } catch (_: Exception) {
        null
    } finally {
        cursor?.close()
    }
}
