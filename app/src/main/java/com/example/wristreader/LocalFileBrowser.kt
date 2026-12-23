package com.example.wristreader

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal data class LocalDocEntry(
    val file: File,
    val displayName: String,
    val folderLabel: String,
    val sizeLabel: String
)

@Composable
internal fun LocalFileBrowserScreen(
    onSelect: (Uri, String) -> Unit,
    onOpenSystemPicker: () -> Unit,
    hasSystemPicker: Boolean,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasAllFilesAccess by remember { mutableStateOf(checkAllFilesAccess()) }
    var files by remember { mutableStateOf<List<LocalDocEntry>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var statusError by remember { mutableStateOf<String?>(null) }
    var settingsHint by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAllFilesAccess = checkAllFilesAccess()
                refreshKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(refreshKey, hasAllFilesAccess) {
        scanning = true
        statusError = null
        try {
            files = withContext(Dispatchers.IO) { scanLocalDocuments(context) }
        } catch (error: Exception) {
            statusError = error.message ?: "Не удалось прочитать папки"
        } finally {
            scanning = false
        }
    }

    val listState = rememberLazyListState()
    val focusRequester = remember { FocusRequester() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "‹",
                fontSize = 25.sp,
                modifier = Modifier
                    .size(34.dp)
                    .clickable(onClick = onBack),
                textAlign = TextAlign.Center
            )
            Text(
                text = "Файлы на часах",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .requestFocusOnHierarchyActive()
                .rotaryScrollable(
                    behavior = RotaryScrollableDefaults.behavior(listState),
                    focusRequester = focusRequester
                ),
            contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (!hasAllFilesAccess) {
                item {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                    ) {
                        Text(
                            text = "Для папок Download и Documents нужен доступ к файлам",
                            fontSize = 10.sp,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(6.dp))
                        Button(
                            onClick = {
                                val opened = openAllFilesAccessSettings(context)
                                if (!opened) {
                                    settingsHint = "На часах нет меню выдачи доступа.\n" +
                                        "Вариант 1: положите файлы в Android/data/${context.packageName}/files\n" +
                                        "Вариант 2 (ADB):\n" +
                                        "adb shell appops set --uid ${context.packageName} MANAGE_EXTERNAL_STORAGE allow"
                                } else {
                                    settingsHint = null
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Дать доступ", fontSize = 12.sp)
                        }
                        if (!settingsHint.isNullOrBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = settingsHint.orEmpty(),
                                fontSize = 9.sp,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            if (scanning) {
                item {
                    Text(
                        text = "Ищу PDF и DOCX…",
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 10.dp)
                    )
                }
            } else if (!statusError.isNullOrBlank()) {
                item {
                    Text(
                        text = statusError.orEmpty(),
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                }
            } else if (files.isEmpty()) {
                item {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp)
                    ) {
                        Text(
                            text = "Файлы не найдены",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Скопируйте PDF/DOCX в Download, Documents или Android/data/${context.packageName}/files",
                            fontSize = 10.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                items(files, key = { it.file.absolutePath }) { entry ->
                    Button(
                        onClick = { onSelect(Uri.fromFile(entry.file), entry.displayName) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = entry.displayName,
                                fontSize = 11.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${entry.folderLabel} · ${entry.sizeLabel}",
                                fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.8f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            if (hasSystemPicker) {
                item {
                    Spacer(Modifier.height(4.dp))
                    Button(
                        onClick = onOpenSystemPicker,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Системный выбор",
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

private fun checkAllFilesAccess(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        true
    }

private fun openAllFilesAccessSettings(context: Context): Boolean {
    val candidates = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            add(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
            )
            add(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }
    val pm = context.packageManager
    for (intent in candidates) {
        val resolved = pm.queryIntentActivities(intent, 0)
            .any { !it.activityInfo.name.contains("ResolverActivity", ignoreCase = true) }
        if (!resolved) continue
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return true
        } catch (_: Exception) {
            continue
        }
    }
    return false
}

private val SUPPORTED_EXTS = setOf("pdf", "docx", "docm", "dotx", "dotm")

private fun scanLocalDocuments(context: Context): List<LocalDocEntry> {
    val seenPaths = mutableSetOf<String>()
    val found = mutableListOf<LocalDocEntry>()

    val roots = buildList<Pair<File, String>> {
        context.getExternalFilesDir(null)?.let { add(it to "Приложение") }
        val storage = Environment.getExternalStorageDirectory()
        if (storage != null) {
            add(File(storage, Environment.DIRECTORY_DOWNLOADS) to "Download")
            add(File(storage, Environment.DIRECTORY_DOCUMENTS) to "Documents")
            add(storage to "Память")
        }
    }

    fun walk(dir: File, label: String, depth: Int) {
        if (depth > 4 || found.size >= 300) return
        if (!dir.exists() || !dir.isDirectory || !dir.canRead()) return
        val children = try {
            dir.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: return

        for (child in children) {
            if (found.size >= 300) break
            val name = child.name
            if (name.startsWith(".")) continue
            if (child.isDirectory) {
                if (name.equals("Android", ignoreCase = true) && label == "Память") continue
                walk(child, label, depth + 1)
            } else if (child.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext in SUPPORTED_EXTS) {
                    val canonical = try {
                        child.canonicalPath
                    } catch (_: Exception) {
                        child.absolutePath
                    }
                    if (seenPaths.add(canonical)) {
                        found += LocalDocEntry(
                            file = child,
                            displayName = name,
                            folderLabel = label,
                            sizeLabel = formatFileSize(child.length())
                        )
                    }
                }
            }
        }
    }

    for ((dir, label) in roots) {
        walk(dir, label, 0)
    }

    return found.sortedBy { it.displayName.lowercase(Locale.ROOT) }
}

private fun formatFileSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1f МБ", bytes / (1024f * 1024f))
    bytes >= 1024L -> "${bytes / 1024L} КБ"
    else -> "$bytes Б"
}
