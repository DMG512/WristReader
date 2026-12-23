package com.example.wristreader

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Xml
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

private data class IncomingDocumentRequest(
    val id: Long,
    val uriString: String
)

class MainActivity : ComponentActivity() {
    private var incomingRequest by mutableStateOf<IncomingDocumentRequest?>(null)
    private var nextRequestId = 1L
    private var rotaryZoomHandler: ((Float) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        applyKeepScreenOn(prefs.getBoolean(PREF_KEEP_SCREEN_ON, true))
        if (savedInstanceState == null) {
            handleExternalIntent(intent)
        }
        setContent {
            MaterialTheme {
                WristReaderApp(
                    incomingRequest = incomingRequest,
                    onRegisterRotaryZoom = { handler -> rotaryZoomHandler = handler },
                    onKeepScreenOnChanged = { enabled -> applyKeepScreenOn(enabled) }
                )
            }
        }
    }

    private fun applyKeepScreenOn(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExternalIntent(intent)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val handler = rotaryZoomHandler
        if (
            handler != null &&
            ev.action == MotionEvent.ACTION_SCROLL &&
            ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)
        ) {
            // In Android MotionEvent, clockwise bezel/crown rotation sends negative AXIS_SCROLL.
            val clockwiseDelta = -ev.getAxisValue(MotionEvent.AXIS_SCROLL)
            if (clockwiseDelta != 0f) {
                handler(clockwiseDelta)
            }
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun handleExternalIntent(intent: Intent?) {
        val uri = extractExternalUri(intent) ?: return
        incomingRequest = IncomingDocumentRequest(
            id = nextRequestId++,
            uriString = uri.toString()
        )
    }

    private fun extractExternalUri(intent: Intent?): Uri? {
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

private const val PREFS_NAME = "wrist_reader_prefs"
private const val PREF_LAST_URI = "last_uri"
private const val PREF_LAST_NAME = "last_name"
private const val PREF_KEEP_SCREEN_ON = "keep_screen_on"

private class AnyFilePickerContract(
    private val action: String,
    private val addOpenableCategory: Boolean
) : ActivityResultContract<Unit, Uri?>() {
    override fun createIntent(context: Context, input: Unit): Intent {
        return Intent(action).apply {
            if (addOpenableCategory) {
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            type = "*/*"
        }
    }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? {
        return if (resultCode == Activity.RESULT_OK) intent?.data else null
    }
}

@Composable
private fun WristReaderApp(
    incomingRequest: IncomingDocumentRequest?,
    onRegisterRotaryZoom: (((Float) -> Unit)?) -> Unit,
    onKeepScreenOnChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val preferences = remember(context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    var activeUri by rememberSaveable { mutableStateOf<String?>(null) }
    var activeName by rememberSaveable { mutableStateOf("") }
    var showLocalBrowser by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var keepScreenOn by rememberSaveable {
        mutableStateOf(preferences.getBoolean(PREF_KEEP_SCREEN_ON, true))
    }
    var homeError by rememberSaveable { mutableStateOf<String?>(null) }
    var recentUri by rememberSaveable { mutableStateOf(preferences.getString(PREF_LAST_URI, null)) }
    var recentName by rememberSaveable { mutableStateOf(preferences.getString(PREF_LAST_NAME, null)) }
    var handledRequestId by rememberSaveable { mutableStateOf(0L) }

    val openDocument: (Uri, String?) -> Unit = { uri, explicitName ->
        if (uri.scheme.equals("content", ignoreCase = true)) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Some document providers do not offer persistable URI access.
            } catch (_: UnsupportedOperationException) {
                // Some providers throw UnsupportedOperationException for transient URIs.
            } catch (_: IllegalArgumentException) {
                // Ignore providers that do not support persistable read flags.
            }
        }

        val name = explicitName?.takeIf { it.isNotBlank() }
            ?: queryDisplayName(context, uri)
            ?: "Документ"
        preferences.edit()
            .putString(PREF_LAST_URI, uri.toString())
            .putString(PREF_LAST_NAME, name)
            .apply()
        recentUri = uri.toString()
        recentName = name
        activeUri = uri.toString()
        activeName = name
        showLocalBrowser = false
        showSettings = false
        homeError = null
    }

    LaunchedEffect(incomingRequest?.id) {
        if (incomingRequest != null && incomingRequest.id != handledRequestId) {
            handledRequestId = incomingRequest.id
            openDocument(Uri.parse(incomingRequest.uriString), null)
        }
    }

    // 4-step fallback chain for Wear OS devices with missing/quirky file pickers.
    val openDocOpenable = rememberLauncherForActivityResult(
        contract = AnyFilePickerContract(Intent.ACTION_OPEN_DOCUMENT, addOpenableCategory = true)
    ) { uri -> if (uri != null) openDocument(uri, null) }

    val openDocPlain = rememberLauncherForActivityResult(
        contract = AnyFilePickerContract(Intent.ACTION_OPEN_DOCUMENT, addOpenableCategory = false)
    ) { uri -> if (uri != null) openDocument(uri, null) }

    val getContentOpenable = rememberLauncherForActivityResult(
        contract = AnyFilePickerContract(Intent.ACTION_GET_CONTENT, addOpenableCategory = true)
    ) { uri -> if (uri != null) openDocument(uri, null) }

    val getContentPlain = rememberLauncherForActivityResult(
        contract = AnyFilePickerContract(Intent.ACTION_GET_CONTENT, addOpenableCategory = false)
    ) { uri -> if (uri != null) openDocument(uri, null) }

    val systemPickerLauncherIndex = remember(context) {
        val candidates = listOf(
            Intent.ACTION_OPEN_DOCUMENT to true,
            Intent.ACTION_OPEN_DOCUMENT to false,
            Intent.ACTION_GET_CONTENT to true,
            Intent.ACTION_GET_CONTENT to false
        )
        val pm = context.packageManager
        candidates.indexOfFirst { (action, openable) ->
            val probe = Intent(action).apply {
                if (openable) addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            pm.queryIntentActivities(probe, 0).any {
                val pkg = it.activityInfo.packageName.orEmpty().lowercase()
                val cls = it.activityInfo.name.orEmpty().lowercase()
                !cls.contains("resolveractivity") &&
                    !cls.contains("unsupported") &&
                    pkg != "android"
            }
        }
    }

    val openSystemPicker = {
        val launchers = listOf(openDocOpenable, openDocPlain, getContentOpenable, getContentPlain)
        val startIdx = if (systemPickerLauncherIndex >= 0) systemPickerLauncherIndex else 0
        var launched = false
        for (idx in startIdx until launchers.size) {
            try {
                launchers[idx].launch(Unit)
                launched = true
                break
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        if (!launched) {
            homeError = "На этих часах нет системного выбора файлов"
            showLocalBrowser = true
        }
    }

    BackHandler(enabled = activeUri != null || showLocalBrowser || showSettings) {
        when {
            activeUri != null -> activeUri = null
            showLocalBrowser -> showLocalBrowser = false
            else -> showSettings = false
        }
    }

    when {
        activeUri != null -> {
            ReaderScreen(
                uriString = activeUri!!,
                documentName = activeName,
                onClose = { activeUri = null },
                onRegisterRotaryZoom = onRegisterRotaryZoom
            )
        }
        showLocalBrowser -> {
            LocalFileBrowserScreen(
                onSelect = { uri, name -> openDocument(uri, name) },
                onOpenSystemPicker = openSystemPicker,
                hasSystemPicker = systemPickerLauncherIndex >= 0,
                onBack = { showLocalBrowser = false }
            )
        }
        showSettings -> {
            SettingsScreen(
                keepScreenOn = keepScreenOn,
                onToggleKeepScreenOn = {
                    val next = !keepScreenOn
                    keepScreenOn = next
                    preferences.edit().putBoolean(PREF_KEEP_SCREEN_ON, next).apply()
                    onKeepScreenOnChanged(next)
                },
                onBack = { showSettings = false }
            )
        }
        else -> {
            HomeScreen(
                recentName = recentName,
                error = homeError,
                onOpenFile = {
                    homeError = null
                    showLocalBrowser = true
                },
                onOpenSettings = {
                    homeError = null
                    showSettings = true
                },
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
        }
    }
}

@Composable
private fun SettingsScreen(
    keepScreenOn: Boolean,
    onToggleKeepScreenOn: () -> Unit,
    onBack: () -> Unit
) {
    val scrollState = rememberScrollState()
    val focusRequester = remember { FocusRequester() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .requestFocusOnHierarchyActive()
            .rotaryScrollable(
                behavior = RotaryScrollableDefaults.behavior(scrollState),
                focusRequester = focusRequester
            )
            .verticalScroll(scrollState)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) {
                Text("‹", fontSize = 24.sp)
            }
            Text(
                text = "Настройки",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = onToggleKeepScreenOn,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.Start
            ) {
                Text(
                    text = if (keepScreenOn) "Яркость при отвороте: Вкл" else "Яркость при отвороте: Выкл",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2
                )
                Text(
                    text = if (keepScreenOn) {
                        "Не приглушать экран в читалке"
                    } else {
                        "Обычное поведение часов"
                    },
                    fontSize = 9.sp,
                    color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f),
                    maxLines = 2
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Постоянная яркость увеличивает расход батареи, пока приложение открыто.",
            fontSize = 9.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 6.dp)
        )
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun HomeScreen(
    recentName: String?,
    error: String?,
    onOpenFile: () -> Unit,
    onOpenSettings: () -> Unit,
    onContinue: () -> Unit
) {
    val scrollState = rememberScrollState()
    val focusRequester = remember { FocusRequester() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .requestFocusOnHierarchyActive()
            .rotaryScrollable(
                behavior = RotaryScrollableDefaults.behavior(scrollState),
                focusRequester = focusRequester
            )
            .verticalScroll(scrollState)
            .padding(horizontal = 18.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "Читалка",
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = "PDF · DOCX",
            fontSize = 12.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(10.dp))

        Button(onClick = onOpenFile, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Открыть файл",
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (!recentName.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Продолжить",
                    fontSize = 12.sp,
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
            Spacer(Modifier.height(6.dp))
            Text(error, fontSize = 10.sp, textAlign = TextAlign.Center)
        }

        Spacer(Modifier.height(6.dp))
        Button(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Настройки",
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private sealed class LoadedDocument {
    data class Pdf(val pageCount: Int) : LoadedDocument()
    data class Docx(val session: DocxSession) : LoadedDocument()
}

@Composable
private fun ReaderScreen(
    uriString: String,
    documentName: String,
    onClose: () -> Unit,
    onRegisterRotaryZoom: (((Float) -> Unit)?) -> Unit
) {
    val context = LocalContext.current
    var loadedDocument by remember(uriString) { mutableStateOf<LoadedDocument?>(null) }
    var loading by remember(uriString) { mutableStateOf(true) }
    var loadError by remember(uriString) { mutableStateOf<String?>(null) }

    DisposableEffect(loadedDocument) {
        val current = loadedDocument
        onDispose {
            if (current is LoadedDocument.Docx) {
                current.session.close()
            }
        }
    }

    LaunchedEffect(uriString) {
        loading = true
        loadError = null
        loadedDocument = null
        try {
            val loaded = withContext(Dispatchers.IO) {
                DocumentLoader.load(context, Uri.parse(uriString), documentName)
            }
            loadedDocument = loaded
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: OutOfMemoryError) {
            loadError = "Документ слишком большой для памяти часов"
        } catch (exception: Exception) {
            loadError = exception.message ?: "Не удалось открыть документ"
        } finally {
            loading = false
        }
    }

    when {
        loading -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("Открываю документ…", fontSize = 12.sp, textAlign = TextAlign.Center)
            }
        }

        loadError != null -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = loadError ?: "Ошибка",
                    fontSize = 11.sp,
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
                onClose = onClose,
                modifier = Modifier.fillMaxSize()
            )
        }

        loadedDocument is LoadedDocument.Docx -> {
            DocxReaderContent(
                session = (loadedDocument as LoadedDocument.Docx).session,
                onClose = onClose,
                onRegisterRotaryZoom = onRegisterRotaryZoom,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
private fun PdfReaderContent(
    uriString: String,
    pageCount: Int,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var pageIndex by remember(uriString) { mutableIntStateOf(0) }
    var pageBitmap by remember(uriString) { mutableStateOf<ImageBitmap?>(null) }
    var renderError by remember(uriString) { mutableStateOf<String?>(null) }
    var rendering by remember(uriString) { mutableStateOf(false) }

    val scrollState = rememberScrollState()
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(uriString, pageIndex) {
        rendering = true
        renderError = null
        pageBitmap = null
        try {
            val bitmap = withContext(Dispatchers.IO) {
                PdfDocumentReader.renderPage(context, Uri.parse(uriString), pageIndex)
            }
            pageBitmap = bitmap.asImageBitmap()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            renderError = exception.message ?: "Не удалось отобразить страницу"
        } finally {
            rendering = false
        }
    }

    Box(modifier = modifier.background(Color.White)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .requestFocusOnHierarchyActive()
                .rotaryScrollable(
                    behavior = RotaryScrollableDefaults.behavior(scrollState),
                    focusRequester = focusRequester
                )
                .verticalScroll(scrollState)
                .padding(top = 34.dp, bottom = 28.dp),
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
                    color = Color.DarkGray,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 24.dp)
                )
                renderError != null -> Text(
                    renderError ?: "Ошибка страницы",
                    color = Color.Black,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 4.dp)
                .clip(RoundedCornerShape(19.dp))
                .background(Color(0x66000000))
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(width = 38.dp, height = 38.dp)
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center
            ) {
                Text("‹", color = Color.White, fontSize = 20.sp)
            }
            Box(
                modifier = Modifier
                    .size(width = 38.dp, height = 38.dp)
                    .clickable(enabled = pageIndex > 0) { if (pageIndex > 0) pageIndex-- },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "‹",
                    color = if (pageIndex > 0) Color.White else Color.White.copy(alpha = 0.35f),
                    fontSize = 18.sp
                )
            }
            Text(
                text = "${pageIndex + 1}/$pageCount",
                color = Color.White,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 2.dp)
            )
            Box(
                modifier = Modifier
                    .size(width = 38.dp, height = 38.dp)
                    .clickable(enabled = pageIndex < pageCount - 1) {
                        if (pageIndex < pageCount - 1) pageIndex++
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "›",
                    color = if (pageIndex < pageCount - 1) Color.White else Color.White.copy(alpha = 0.35f),
                    fontSize = 18.sp
                )
            }
        }
    }
}

private sealed class DocxFlowEntry {
    data class Paragraph(val block: DocxBlock.Paragraph) : DocxFlowEntry()
    data class Table(val block: DocxBlock.Table) : DocxFlowEntry()
    data object PageBreak : DocxFlowEntry()
    data class PlainText(val text: String) : DocxFlowEntry()
}

private data class SelectedImage(
    val entryPath: String,
    val crop: CropRect?
)

@Composable
private fun DocxReaderContent(
    session: DocxSession,
    onClose: () -> Unit,
    onRegisterRotaryZoom: (((Float) -> Unit)?) -> Unit,
    modifier: Modifier = Modifier
) {
    var fontSizeSp by rememberSaveable { mutableFloatStateOf(13f) }
    var selectedImage by remember(session) { mutableStateOf<SelectedImage?>(null) }
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    val listFocusRequester = remember { FocusRequester() }

    LaunchedEffect(selectedImage) {
        if (selectedImage == null) {
            try {
                listFocusRequester.requestFocus()
            } catch (_: Exception) {
            }
        }
    }

    val entries = remember(session) {
        val list = mutableListOf<DocxFlowEntry>()
        val sections = session.document.sections
        for (sIdx in sections.indices) {
            if (sIdx > 0 && sections[sIdx].props.sectionType != SectionBreakType.CONTINUOUS) {
                list += DocxFlowEntry.PageBreak
            }
            for (block in sections[sIdx].blocks) {
                when (block) {
                    is DocxBlock.Paragraph -> {
                        if (block.pageBreakBefore && list.isNotEmpty()) {
                            list += DocxFlowEntry.PageBreak
                        }
                        if (block.items.isNotEmpty() || !block.props.listPrefix.isNullOrEmpty()) {
                            list += DocxFlowEntry.Paragraph(block)
                        }
                    }
                    is DocxBlock.Table -> {
                        if (block.rows.isNotEmpty()) list += DocxFlowEntry.Table(block)
                    }
                    DocxBlock.PageBreak -> list += DocxFlowEntry.PageBreak
                }
            }
        }
        if (list.isEmpty()) {
            for (p in session.fallbackParagraphs) {
                list += DocxFlowEntry.PlainText(p)
            }
        }
        list
    }

    val onImageClick: (ParagraphFlowLayout.PlacedElement.ImageItem) -> Unit = remember {
        { img ->
            selectedImage = SelectedImage(entryPath = img.entryPath, crop = img.crop)
        }
    }

    Box(modifier = modifier.background(Color.White)) {
        // One big continuous white page (like Word 2021) scrolled smoothly with the watch bezel.
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val horizontalPadDp = 10.dp
            val contentWidthPx = with(density) {
                (maxWidth - horizontalPadDp * 2).toPx().coerceAtLeast(60f)
            }
            val userFontPx = with(density) { fontSizeSp.sp.toPx() }
            val densityVal = density.density

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (selectedImage == null) {
                            Modifier
                                .requestFocusOnHierarchyActive()
                                .rotaryScrollable(
                                    behavior = RotaryScrollableDefaults.behavior(listState),
                                    focusRequester = listFocusRequester
                                )
                        } else {
                            Modifier
                        }
                    ),
                contentPadding = PaddingValues(
                    start = horizontalPadDp,
                    end = horizontalPadDp,
                    top = 44.dp,
                    bottom = 38.dp
                ),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                itemsIndexed(entries, key = { index, _ -> index }) { _, entry ->
                    when (entry) {
                        is DocxFlowEntry.Paragraph -> {
                            DocxParagraphCanvas(
                                paragraph = entry.block,
                                session = session,
                                maxWidthPx = contentWidthPx,
                                userFontSizePx = userFontPx,
                                density = densityVal,
                                onImageClick = onImageClick
                            )
                        }
                        is DocxFlowEntry.Table -> {
                            DocxTableView(
                                table = entry.block,
                                session = session,
                                maxWidthPx = contentWidthPx,
                                userFontSizePx = userFontPx,
                                density = densityVal,
                                onImageClick = onImageClick
                            )
                        }
                        DocxFlowEntry.PageBreak -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp)
                                    .height(1.dp)
                                    .background(Color(0xFFD0D7DE))
                            )
                        }
                        is DocxFlowEntry.PlainText -> {
                            Text(
                                text = entry.text,
                                color = Color.Black,
                                fontSize = fontSizeSp.sp,
                                lineHeight = (fontSizeSp * 1.3f).sp,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }

        // Single compact translucent floating control pill with generous touch targets.
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 4.dp)
                .clip(RoundedCornerShape(19.dp))
                .background(Color(0x55000000))
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(width = 40.dp, height = 38.dp)
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center
            ) {
                Text("‹", color = Color.White, fontSize = 20.sp)
            }
            Box(
                modifier = Modifier
                    .size(width = 44.dp, height = 38.dp)
                    .clickable(enabled = fontSizeSp > 5f) {
                        fontSizeSp = (fontSizeSp - 1f).coerceAtLeast(5f)
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "A−",
                    color = if (fontSizeSp > 5f) Color.White else Color.White.copy(alpha = 0.4f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Text(
                text = "${fontSizeSp.toInt()}",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 2.dp)
            )
            Box(
                modifier = Modifier
                    .size(width = 44.dp, height = 38.dp)
                    .clickable(enabled = fontSizeSp < 24f) {
                        fontSizeSp = (fontSizeSp + 1f).coerceAtMost(24f)
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "A+",
                    color = if (fontSizeSp < 24f) Color.White else Color.White.copy(alpha = 0.4f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        val imageToShow = selectedImage
        if (imageToShow != null) {
            FullscreenImageViewer(
                session = session,
                image = imageToShow,
                onClose = { selectedImage = null },
                onRegisterRotaryZoom = onRegisterRotaryZoom
            )
        }
    }
}

@Composable
private fun FullscreenImageViewer(
    session: DocxSession,
    image: SelectedImage,
    onClose: () -> Unit,
    onRegisterRotaryZoom: (((Float) -> Unit)?) -> Unit
) {
    BackHandler(enabled = true, onBack = onClose)

    var bitmap by remember(image) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(image) { mutableStateOf(false) }
    var scale by remember(image) { mutableFloatStateOf(1f) }
    var offset by remember(image) { mutableStateOf(Offset.Zero) }
    var showCloseButton by remember(image) { mutableStateOf(false) }
    // Allow closing via counter-clockwise rotation once at 1x, with a short cooldown
    // so inertia ticks from zooming down (3x -> 1x) do not immediately dismiss the image.
    var reachedMinScaleAtMs by remember(image) { mutableStateOf(0L) }

    LaunchedEffect(image) {
        val decoded = withContext(Dispatchers.IO) {
            session.loadBitmap(image.entryPath, maxDimPx = 1280, crop = image.crop)
        }
        if (decoded != null) {
            bitmap = decoded.asImageBitmap()
        } else {
            failed = true
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        val maxW = constraints.maxWidth.toFloat()
        val maxH = constraints.maxHeight.toFloat()

        // Intercept rotary bezel events at Activity dispatch level so zoom works
        // reliably regardless of Compose focus state on Wear OS watches.
        DisposableEffect(image, maxW, maxH) {
            onRegisterRotaryZoom { clockwiseDelta ->
                if (clockwiseDelta < 0f && scale <= 1.01f) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - reachedMinScaleAtMs >= 250L) {
                        onClose()
                    }
                    return@onRegisterRotaryZoom
                }

                val factor = 1.18f.pow(clockwiseDelta.coerceIn(-3f, 3f))
                val nextScale = (scale * factor).coerceIn(1f, 6f)
                if (nextScale <= 1.01f) {
                    if (scale > 1.01f) {
                        reachedMinScaleAtMs = SystemClock.elapsedRealtime()
                    }
                    scale = 1f
                    offset = Offset.Zero
                } else {
                    reachedMinScaleAtMs = 0L
                    scale = nextScale
                    val maxX = maxW * (nextScale - 1f) * 0.6f
                    val maxY = maxH * (nextScale - 1f) * 0.6f
                    offset = Offset(
                        x = offset.x.coerceIn(-maxX, maxX),
                        y = offset.y.coerceIn(-maxY, maxY)
                    )
                }
            }
            onDispose { onRegisterRotaryZoom(null) }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(image) {
                    detectTapGestures {
                        showCloseButton = !showCloseButton
                    }
                }
                .pointerInput(image) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val prevScale = scale
                        val nextScale = (scale * zoom).coerceIn(1f, 6f)
                        if (nextScale <= 1.01f) {
                            if (prevScale > 1.01f) {
                                reachedMinScaleAtMs = SystemClock.elapsedRealtime()
                            }
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            reachedMinScaleAtMs = 0L
                            scale = nextScale
                            val maxX = size.width * (nextScale - 1f) * 0.6f
                            val maxY = size.height * (nextScale - 1f) * 0.6f
                            offset = Offset(
                                x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                y = (offset.y + pan.y).coerceIn(-maxY, maxY)
                            )
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            when {
                bitmap != null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            bitmap = bitmap!!,
                            contentDescription = "Изображение",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color.White)
                        )
                    }
                }
                failed -> Text(
                    text = "Не удалось открыть картинку",
                    color = Color.White,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(16.dp)
                )
                else -> Text(
                    text = "Загрузка…",
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 11.sp
                )
            }
        }

        if (showCloseButton) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 24.dp, end = 24.dp)
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Color(0x887A7A7A))
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "×",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun DocxParagraphCanvas(
    paragraph: DocxBlock.Paragraph,
    session: DocxSession,
    maxWidthPx: Float,
    userFontSizePx: Float,
    density: Float,
    onImageClick: (ParagraphFlowLayout.PlacedElement.ImageItem) -> Unit
) {
    val layout = remember(paragraph, maxWidthPx, userFontSizePx, session.baseFontSizePt) {
        ParagraphFlowLayout.layout(
            paragraph = paragraph,
            maxWidthPx = maxWidthPx,
            userFontSizePx = userFontSizePx,
            baseFontSizePt = session.baseFontSizePt,
            density = density
        )
    }

    var imageVersion by remember(layout) { mutableIntStateOf(0) }
    if (layout.hasImages) {
        LaunchedEffect(layout, session) {
            val loadedAny = withContext(Dispatchers.IO) {
                var changed = false
                for (req in layout.imageRequests) {
                    if (
                        session.getCachedBitmap(req.entryPath, req.maxDimPx, req.crop) == null &&
                        !session.isMissing(req.entryPath, req.maxDimPx, req.crop)
                    ) {
                        session.loadBitmap(req.entryPath, req.maxDimPx, req.crop)
                        changed = true
                    }
                }
                changed
            }
            if (loadedAny) imageVersion++
        }
    }

    if (layout.heightPx <= 0.5f) return

    val heightDp = with(LocalDensity.current) { layout.heightPx.toDp() }
    val spaceBeforeDp = with(LocalDensity.current) {
        (paragraph.props.spaceBeforePt * 0.6f).coerceIn(0f, 10f).dp
    }
    val spaceAfterDp = with(LocalDensity.current) {
        (paragraph.props.spaceAfterPt * 0.6f).coerceIn(0f, 10f).dp
    }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = spaceBeforeDp, bottom = spaceAfterDp)
            .height(heightDp)
            .then(
                if (layout.hasImages) {
                    Modifier.pointerInput(layout) {
                        detectTapGestures { tapOffset ->
                            layout.findImageAt(tapOffset.x, tapOffset.y)?.let(onImageClick)
                        }
                    }
                } else {
                    Modifier
                }
            )
    ) {
        // Read imageVersion so Canvas redraws once async image decode finishes.
        val version = imageVersion
        if (version >= 0) {
            drawIntoCanvas { canvas ->
                layout.draw(canvas.nativeCanvas, size.width, session)
            }
        }
    }
}

@Composable
private fun DocxTableView(
    table: DocxBlock.Table,
    session: DocxSession,
    maxWidthPx: Float,
    userFontSizePx: Float,
    density: Float,
    onImageClick: (ParagraphFlowLayout.PlacedElement.ImageItem) -> Unit
) {
    val colCount = remember(table) {
        max(
            table.gridColWidthsPt.size,
            table.rows.maxOfOrNull { row -> row.cells.sumOf { it.gridSpan } } ?: 1
        ).coerceAtLeast(1)
    }
    val colWeights = remember(table, colCount) {
        if (table.gridColWidthsPt.size == colCount && table.gridColWidthsPt.all { it > 0f }) {
            table.gridColWidthsPt
        } else {
            List(colCount) { 1f }
        }
    }
    val totalWeight = colWeights.sum().coerceAtLeast(1f)
    val cellBorderColor = Color(
        table.borderInsideH?.color ?: table.borderTop?.color ?: 0xFFB0B7C3.toInt()
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .border(0.75.dp, cellBorderColor)
    ) {
        for (row in table.rows) {
            Row(modifier = Modifier.fillMaxWidth()) {
                var colCursor = 0
                for (cell in row.cells) {
                    val span = cell.gridSpan.coerceAtLeast(1)
                    val spanWeight = (colCursor until minOf(colCursor + span, colCount))
                        .sumOf { colWeights[it].toDouble() }
                        .toFloat()
                        .coerceAtLeast(0.5f)
                    colCursor += span

                    val cellWidthPx = (maxWidthPx * (spanWeight / totalWeight) - 8f * density)
                        .coerceAtLeast(24f)
                    val bgColor = cell.shadingColor?.let { Color(it) } ?: Color.Transparent

                    Column(
                        modifier = Modifier
                            .weight(spanWeight)
                            .background(bgColor)
                            .border(0.5.dp, cellBorderColor)
                            .padding(horizontal = 3.dp, vertical = 2.dp)
                    ) {
                        for (block in cell.blocks) {
                            when (block) {
                                is DocxBlock.Paragraph -> {
                                    DocxParagraphCanvas(
                                        paragraph = block,
                                        session = session,
                                        maxWidthPx = cellWidthPx,
                                        userFontSizePx = (userFontSizePx * 0.92f).coerceAtLeast(5f),
                                        density = density,
                                        onImageClick = onImageClick
                                    )
                                }
                                is DocxBlock.Table -> {
                                    DocxTableView(
                                        table = block,
                                        session = session,
                                        maxWidthPx = cellWidthPx,
                                        userFontSizePx = (userFontSizePx * 0.90f).coerceAtLeast(5f),
                                        density = density,
                                        onImageClick = onImageClick
                                    )
                                }
                                DocxBlock.PageBreak -> Unit
                            }
                        }
                    }
                }
            }
        }
    }
}

private object DocumentLoader {
    private const val HEADER_SNIFF_BYTES = 1024

    fun load(context: Context, uri: Uri, displayName: String): LoadedDocument {
        val mimeType = if (uri.scheme.equals("content", ignoreCase = true)) {
            try {
                context.contentResolver.getType(uri)
            } catch (_: SecurityException) {
                null
            }
        } else {
            null
        }
        val isPdfHint = DocumentFormatDetector.isPdfHint(mimeType, displayName, uri.path)
        val isDocxHint = DocumentFormatDetector.isDocxHint(mimeType, displayName, uri.path)

        return openReadableStream(context, uri).use { stream ->
            val header = readHeader(stream)
            when (DocumentFormatDetector.detectByMagicBytes(header)) {
                DocumentKind.EMPTY -> throw IOException("Файл пустой")
                DocumentKind.PDF -> LoadedDocument.Pdf(PdfDocumentReader.pageCount(context, uri))
                DocumentKind.LEGACY_DOC_OR_ENCRYPTED -> throw DocxFormatException(
                    "Старый формат .doc или защищённый паролем .docx не поддерживается"
                )
                DocumentKind.RTF -> throw DocxFormatException(
                    "Формат RTF не поддерживается. Сохраните файл как PDF или DOCX."
                )
                DocumentKind.ZIP_ARCHIVE -> LoadedDocument.Docx(
                    DocxDocumentReader.openSession(
                        cacheDir = context.cacheDir,
                        header = header,
                        remainingStream = stream,
                        looksLikeDocx = isDocxHint
                    )
                )
                DocumentKind.UNKNOWN -> when {
                    isDocxHint -> throw DocxFormatException(
                        "Файл повреждён или это не настоящий DOCX"
                    )
                    isPdfHint -> throw IOException("Файл повреждён или это не настоящий PDF")
                    else -> throw IOException("Формат не поддерживается. Выберите PDF или DOCX.")
                }
            }
        }
    }

    private fun readHeader(input: InputStream): ByteArray {
        val buffer = ByteArray(HEADER_SNIFF_BYTES)
        var total = 0
        while (total < buffer.size) {
            val count = input.read(buffer, total, buffer.size - total)
            if (count < 0) break
            total += count
        }
        return if (total == buffer.size) buffer else buffer.copyOf(total)
    }

    fun openReadableStream(context: Context, uri: Uri): InputStream = try {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path ?: throw IOException("Неверный путь к файлу")
            FileInputStream(File(path))
        } else {
            context.contentResolver.openInputStream(uri)
                ?: throw IOException("Не удалось прочитать файл")
        }
    } catch (error: SecurityException) {
        throw IOException(
            "Нет доступа к файлу. Выберите его снова через «Файлы на часах» или «Открыть файл».",
            error
        )
    } catch (error: FileNotFoundException) {
        throw IOException("Файл не найден или был удалён", error)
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
        return try {
            if (uri.scheme.equals("file", ignoreCase = true)) {
                val path = uri.path ?: throw IOException("Неверный путь к файлу")
                ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
            } else {
                context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IOException("Не удалось прочитать файл")
            }
        } catch (error: SecurityException) {
            throw IOException(
                "Нет доступа к файлу. Выберите его снова через «Файлы на часах».",
                error
            )
        } catch (error: FileNotFoundException) {
            throw IOException("Файл не найден или был удалён", error)
        }
    }
}

private object DocxDocumentReader {
    fun openSession(
        cacheDir: File,
        header: ByteArray,
        remainingStream: InputStream,
        looksLikeDocx: Boolean
    ): DocxSession {
        cleanupStaleTempFiles(cacheDir)
        val tempFile = File.createTempFile("docx-", ".tmp", cacheDir)
        try {
            copyToFileWithLimit(header, remainingStream, tempFile, DocxParser.MAX_ARCHIVE_BYTES)

            // Parse rich Word 2021 document (images, OMML math, tables, styling).
            val richDoc = try {
                DocxRichParser.parse(tempFile) { Xml.newPullParser() }
            } catch (formatError: DocxFormatException) {
                throw formatError
            } catch (_: Exception) {
                null
            }

            if (richDoc != null && hasVisibleRichContent(richDoc)) {
                val basePt = DocxSession.computeBaseFontSizePt(richDoc)
                return DocxSession(
                    tempFile = tempFile,
                    document = richDoc,
                    baseFontSizePt = basePt,
                    fallbackParagraphs = emptyList()
                )
            }

            // Fall back to plain-text parser if rich structure was empty or non-standard.
            val fallback = DocxParser.readFromFile(
                file = tempFile,
                looksLikeDocx = looksLikeDocx,
                parserFactory = { Xml.newPullParser() }
            )
            return DocxSession(
                tempFile = tempFile,
                document = richDoc ?: DocxDocument(emptyList(), emptySet()),
                baseFontSizePt = 11f,
                fallbackParagraphs = fallback
            )
        } catch (error: Throwable) {
            tempFile.delete()
            throw error
        }
    }

    private fun hasVisibleRichContent(doc: DocxDocument): Boolean {
        for (section in doc.sections) {
            for (block in section.blocks) {
                when (block) {
                    is DocxBlock.Paragraph -> {
                        if (block.items.any {
                                when (it) {
                                    is ParagraphItem.Text -> it.value.isNotBlank()
                                    is ParagraphItem.Image -> true
                                    is ParagraphItem.Math -> it.node != MathNode.Empty
                                    else -> false
                                }
                            }
                        ) return true
                    }
                    is DocxBlock.Table -> if (block.rows.isNotEmpty()) return true
                    DocxBlock.PageBreak -> Unit
                }
            }
        }
        return false
    }

    private fun cleanupStaleTempFiles(cacheDir: File) {
        val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
        cacheDir.listFiles { f ->
            f.isFile && f.name.startsWith("docx-") && f.name.endsWith(".tmp") && f.lastModified() < cutoff
        }?.forEach { it.delete() }
    }

    private fun copyToFileWithLimit(
        header: ByteArray,
        remainingStream: InputStream,
        target: File,
        limitBytes: Long
    ) {
        FileOutputStream(target).use { output ->
            var total = header.size.toLong()
            if (total > limitBytes) {
                throw DocxFormatException("DOCX слишком большой для часов")
            }
            output.write(header)

            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = remainingStream.read(buffer)
                if (count < 0) break
                total += count
                if (total > limitBytes) {
                    throw DocxFormatException("DOCX слишком большой для часов")
                }
                output.write(buffer, 0, count)
            }
        }
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    if (uri.scheme.equals("file", ignoreCase = true)) {
        return uri.lastPathSegment?.takeIf { it.isNotBlank() }
    }
    var cursor: Cursor? = null
    val fromProvider = try {
        cursor = context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )
        if (cursor?.moveToFirst() == true) {
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0) cursor.getString(index)?.takeIf { it.isNotBlank() } else null
        } else {
            null
        }
    } catch (_: Exception) {
        null
    } finally {
        cursor?.close()
    }
    if (!fromProvider.isNullOrBlank()) return fromProvider

    return uri.lastPathSegment
        ?.substringAfterLast('/')
        ?.substringAfterLast(':')
        ?.takeIf { it.isNotBlank() }
}
