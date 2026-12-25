/*
 * Copyright (c) 2026 Wandi (soe1hom-arch)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.afft.app.ui
import com.afft.app.ui.i18n.Text
import com.afft.app.ui.theme.LocalFontFamily
import com.afft.app.ui.theme.LocalIconTint

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.afft.app.R
import com.afft.app.core.coordinator.WorkspaceCoordinator
import com.afft.app.service.AFFTService
import com.afft.app.ui.components.FileManagerPickerDialog
import com.afft.app.ui.components.FilePickerCard
import com.afft.app.ui.components.FileSourceSelectorDialog
import com.afft.app.ui.components.LiveStatusCard
import com.afft.app.ui.components.ProcessingOverlay
import com.afft.app.ui.components.ScreenHeader
import com.afft.app.ui.components.StepSectionTitle
import com.afft.app.ui.components.WorkspaceFileBrowserDialog
import com.afft.app.ui.components.dashboard.FirmwareInspector
import com.afft.app.ui.components.dashboard.FirmwareMetadata
import com.afft.app.ui.components.dashboard.StatusType
import com.afft.app.ui.components.dashboard.emptyFirmwareMetadata
import com.afft.app.ui.components.rememberDoneMessage
import com.afft.app.util.formatFileSize
import com.afft.app.util.stringListSaver
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilesystemScreen(
    workspace: WorkspaceCoordinator,
    afftService: AFFTService,
    logs: List<String>,
    isRunning: Boolean,
) {
    val context = LocalContext.current
    val scope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    var selectedUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var selectedFileName by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedInputFilePath by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedInputFile: File? = selectedInputFilePath?.let { path -> File(path) }
    val workspaceState by workspace.state.collectAsState()
    val progressMessage by afftService.progressMessage.collectAsState()
    val isFsLoading = workspaceState.isAnalyzing && workspaceState.currentFile == selectedInputFile?.name
    val fsInspectorMetadata = workspaceState.firmwareMetadata
    val doneMessage = rememberDoneMessage(progressMessage, isRunning)
    val liveActivity =
        when {
            isRunning -> progressMessage.ifBlank { "Memproses filesystem image..." }
            doneMessage != null -> doneMessage
            isFsLoading -> "Menganalisis ${selectedInputFile?.name ?: "filesystem image"}..."
            progressMessage.isNotBlank() -> progressMessage
            else -> null
        }
    var availableDirs by rememberSaveable(stateSaver = stringListSaver) { mutableStateOf<List<String>>(emptyList()) }
    var selectedDir by rememberSaveable { mutableStateOf<String?>(null) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var extractionResultMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var repackResultMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var workspaceBundleMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var avbInspection by rememberSaveable { mutableStateOf<String?>(null) }

    // Dialogs state
    var showSourceSelector by rememberSaveable { mutableStateOf(false) }
    var showWorkspaceBrowser by rememberSaveable { mutableStateOf(false) }
    var showFileManagerPicker by rememberSaveable { mutableStateOf(false) }
    var browseDir by remember { mutableStateOf(afftService.getInputDir()) }

    // Auto-detect file dari input/ saat screen dimuat (untuk menghindari copy ulang)
    LaunchedEffect(Unit) {
        val latestFile =
            workspace.resumeInputFor("filesystem", afftService.getInputDir())
                ?: workspace.latestInputFor("filesystem", afftService.getInputDir())
        if (latestFile != null) {
            selectedInputFilePath = latestFile.absolutePath
            selectedFileName = latestFile.name
            selectedUri = null
        }
    }

    // Analisis filesystem image via WorkspaceCoordinator (metadata superblock saja).
    LaunchedEffect(selectedInputFile) {
        avbInspection = null
        if (selectedInputFile == null) {
            workspace.clearFileSelection()
            return@LaunchedEffect
        }
        workspace.analyze(selectedInputFile)
    }

    val filePicker =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri: Uri? ->
            uri?.let {
                selectedUri = it
                selectedInputFilePath = null
                try {
                    context.contentResolver.query(it, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val nameIdx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (nameIdx >= 0) selectedFileName = c.getString(nameIdx)
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.w("FilesystemScreen", "Query failed: ${e.message}")
                    selectedFileName = it.lastPathSegment
                }
                scope.launch {
                    selectedInputFilePath = afftService.copyPickedFileToInput(it)?.absolutePath
                }
            }
        }

    val workspaceBundlePicker =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri: Uri? ->
            uri?.let {
                scope.launch {
                    val result = afftService.importFilesystemBundle(it)
                    workspaceBundleMessage = result.message
                    if (result.ok) {
                        availableDirs = afftService.listContentsDirs()
                        selectedDir = File(result.outputPath).name
                    }
                }
            }
        }

    LaunchedEffect(Unit) {
        availableDirs = afftService.listContentsDirs()
    }

    // ── Source Selector Dialog ──
    if (showSourceSelector) {
        FileSourceSelectorDialog(
            onPickFromStorage = {
                filePicker.launch(arrayOf("application/octet-stream", "*/*"))
            },
            onPickFromWorkspace = {
                browseDir = afftService.getInputDir()
                showWorkspaceBrowser = true
            },
            onPickFromFileManager = {
                showFileManagerPicker = true
            },
            onDismiss = { showSourceSelector = false },
            targetLabel = "filesystem .img",
        )
    }

    // ── Workspace Browser Dialog ──
    if (showWorkspaceBrowser) {
        WorkspaceFileBrowserDialog(
            title = "Pilih filesystem .img",
            currentDir = browseDir,
            onNavigate = { dir -> browseDir = dir },
            onFileSelected = { file ->
                selectedInputFilePath = file.absolutePath
                selectedFileName = file.name
                selectedUri = null
                showWorkspaceBrowser = false
            },
            onDismiss = { showWorkspaceBrowser = false },
        )
    }

    // ── File Manager Picker Dialog ──
    if (showFileManagerPicker) {
        FileManagerPickerDialog(
            initialDir = afftService.getInputDir(),
            title = "Pilih file filesystem dari File Manager",
            onFileSelected = { file ->
                selectedInputFilePath = file.absolutePath
                selectedFileName = file.name
                selectedUri = null
                showFileManagerPicker = false
            },
            onDismiss = { showFileManagerPicker = false },
        )
    }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
    ) {
        ScreenHeader(
            iconRes = R.drawable.ic_filesystem,
            title = "Filesystem Operations",
            subtitle = "Extract & repack EROFS/ext4 filesystem images",
            status =
                when {
                    isRunning -> StatusType.RUNNING to "PROCESSING"
                    doneMessage != null -> StatusType.READY to "DONE"
                    else -> null
                },
        )

        Spacer(modifier = Modifier.height(20.dp))

        // ── Langkah 1: Pilih & Analisis ──
        StepSectionTitle(
            step = "01",
            title = "Pilih & Analisis",
            description = "Pilih image filesystem untuk melihat metadata",
        )
        Spacer(modifier = Modifier.height(10.dp))

        FilePickerCard(
            title = "Pilih filesystem .img",
            selectedUri = if (selectedInputFile != null) null else selectedUri,
            selectedFileName = selectedFileName,
            onClick = { showSourceSelector = true },
        )

        Spacer(modifier = Modifier.height(8.dp))

        LiveStatusCard(
            activity = liveActivity,
            idleText = "Idle — pilih image filesystem untuk memulai",
            busy = isRunning || isFsLoading || progressMessage.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(12.dp))

        // Firmware inspector — metadata filesystem dari Workspace (analisis superblock)
        FirmwareInspector(
            metadata =
                when {
                    selectedInputFile == null -> emptyFirmwareMetadata()
                    isFsLoading -> FirmwareMetadata(isLoading = true)
                    else -> fsInspectorMetadata ?: emptyFirmwareMetadata()
                },
            emptyTitle = "No filesystem image selected",
            emptyDescription = "Select a raw EROFS, EXT4, or F2FS image to begin analysis",
            emptyIconRes = R.drawable.ic_filesystem,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                selectedInputFile?.let { file ->
                    scope.launch {
                        val result = afftService.inspectAvb(file)
                        if (selectedInputFilePath == file.absolutePath) avbInspection = result.message
                    }
                }
            },
            enabled = selectedInputFile != null && !isRunning,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Periksa metadata AVB (tanpa mengubah image)") }
        avbInspection?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

        Spacer(modifier = Modifier.height(20.dp))

        // ── Langkah 2: Extract ──
        StepSectionTitle(
            step = "02",
            title = "Extract Filesystem",
            description = "Ekstrak konten image ke penyimpanan internal aplikasi",
        )
        Spacer(modifier = Modifier.height(10.dp))

        Button(
            onClick = {
                selectedInputFile?.let { file ->
                    scope.launch {
                        val t0 = System.currentTimeMillis()
                        val result = afftService.extractFilesystem(file)
                        extractionResultMessage =
                            if (result.ok) "${result.message} — workspace: ${File(result.outputPath).name}" else result.message
                        workspace.recordOperation(
                            title = "Extract Filesystem",
                            ok = result.ok,
                            durationMillis = System.currentTimeMillis() - t0,
                            detail = result.message,
                            resumeTool = "filesystem",
                            resumeStep = if (result.ok) "unpacked" else null,
                            resumeFile = selectedFileName,
                        )
                        if (result.ok) {
                            availableDirs = afftService.listContentsDirs()
                        }
                    }
                } ?: selectedUri?.let { uri ->
                    scope.launch {
                        val t0 = System.currentTimeMillis()
                        val result = afftService.extractFilesystem(uri)
                        extractionResultMessage =
                            if (result.ok) "${result.message} — workspace: ${File(result.outputPath).name}" else result.message
                        workspace.recordOperation(
                            title = "Extract Filesystem",
                            ok = result.ok,
                            durationMillis = System.currentTimeMillis() - t0,
                            detail = result.message,
                            resumeTool = "filesystem",
                            resumeStep = if (result.ok) "unpacked" else null,
                            resumeFile = selectedFileName,
                        )
                        if (result.ok) {
                            availableDirs = afftService.listContentsDirs()
                        }
                    }
                }
            },
            enabled = (selectedUri != null || selectedInputFile != null) && !isRunning,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(painterResource(R.drawable.ic_unarchive), null, tint = LocalIconTint.current)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Extract Filesystem")
        }

        extractionResultMessage?.let { message ->
            Spacer(modifier = Modifier.height(8.dp))
            Text(message, style = MaterialTheme.typography.bodySmall)
        }

        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = {
                    scope.launch {
                        workspaceBundleMessage =
                            selectedDir?.let { afftService.exportFilesystemBundle(it).message }
                    }
                },
                enabled = selectedDir != null && !isRunning,
                modifier = Modifier.weight(1f),
            ) {
                Text("Ekspor terpilih")
            }
            OutlinedButton(
                onClick = {
                    workspaceBundlePicker.launch(arrayOf("application/zip", "*/*"))
                },
                enabled = !isRunning,
                modifier = Modifier.weight(1f),
            ) {
                Text("Impor workspace")
            }
        }
        workspaceBundleMessage?.let { message ->
            Spacer(modifier = Modifier.height(8.dp))
            Text(message, style = MaterialTheme.typography.bodySmall)
        }
        Text(
            "Eksperimental: alur bundle belum diuji pada perangkat Android. Pilih workspace di bawah sebelum ekspor. Dalam bundle, edit folder contents; " +
                "jangan ubah folder bundle atau links. Hard link belum didukung. " +
                "File baru, dihapus, atau diganti nama memerlukan peninjauan metadata sebelum repack.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )

        Spacer(modifier = Modifier.height(20.dp))

        // ── Langkah 3: Repack ──
        StepSectionTitle(
            step = "03",
            title = "Repack Diagnostik",
            description = "Hanya untuk diagnostik, bukan image siap flash",
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            "JANGAN FLASH: metadata SELinux/xattr belum diverifikasi; AVB/vbmeta tidak dipertahankan, ditandatangani, atau diverifikasi.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            "Repack hanya menerima folder internal dengan manifest. Impor bundle membuat workspace baru tanpa menimpa yang lama; metadata dan AVB tetap belum diverifikasi.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "Repack EXT4 memerlukan fs_config yang sesuai; metadata direktori root diatur ulang. Repack F2FS belum didukung.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(10.dp))

        // Preview folder sumber dari hasil ekstraksi.
        val previewDir: File? =
            selectedDir?.let { name -> File(afftService.getFilesystemContentsDir(), name) }
        val previewFiles =
            remember(previewDir) {
                if (previewDir != null && previewDir.exists()) {
                    previewDir.listFiles()?.sortedBy { it.name }?.take(10) ?: emptyList()
                } else {
                    emptyList()
                }
            }
        val totalItems =
            remember(previewDir) {
                if (previewDir != null && previewDir.exists()) {
                    previewDir.listFiles()?.size ?: 0
                } else {
                    0
                }
            }

        if (availableDirs.isNotEmpty()) {
            ExposedDropdownMenuBox(
                expanded = expanded,
                onExpandedChange = { expanded = !expanded },
            ) {
                OutlinedTextField(
                    value = selectedDir ?: "Pilih direktori",
                    onValueChange = {},
                    readOnly = true,
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                    modifier =
                        Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth(),
                )
                ExposedDropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                ) {
                    availableDirs.forEach { dir ->
                        DropdownMenuItem(
                            text = { Text(dir) },
                            onClick = {
                                selectedDir = dir
                                expanded = false
                            },
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        } else {
            Text(
                "Belum ada konten untuk direpack. Extract filesystem terlebih dahulu.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
        }

        if (previewDir != null && previewDir.exists()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors =
                    CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    Text(
                        "Isi folder ${previewDir.name}/ ($totalItems item)",
                        fontSize = 11.sp,
                        fontFamily = LocalFontFamily.current,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    previewFiles.forEach { f ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(f.name, fontSize = 11.sp, fontFamily = LocalFontFamily.current)
                            if (f.isFile) {
                                Text(
                                    formatFileSize(f.length()),
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (totalItems > 10) {
                        Text(
                            "...dan ${totalItems - 10} lainnya",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        Button(
            onClick = {
                val dirName = selectedDir ?: return@Button
                scope.launch {
                    val t0 = System.currentTimeMillis()
                    val result =
                        afftService.repackFilesystem(dirName)
                    repackResultMessage = result.message
                    workspace.recordOperation(
                        title = "Repack Filesystem",
                        ok = result.ok,
                        durationMillis = System.currentTimeMillis() - t0,
                        detail = result.message,
                        resumeTool = "filesystem",
                        resumeStep = if (result.ok) "repacked" else null,
                        resumeFile = selectedFileName,
                    )
                }
            },
            enabled = selectedDir != null && !isRunning,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(painterResource(R.drawable.ic_arrow_forward), null, tint = LocalIconTint.current)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Repack Diagnostik ${selectedDir ?: "Filesystem"}")
        }

        repackResultMessage?.let { message ->
            Spacer(modifier = Modifier.height(8.dp))
            Text(message, style = MaterialTheme.typography.bodySmall)
        }

        if (isRunning) {
            Spacer(modifier = Modifier.height(16.dp))
            ProcessingOverlay(isRunning = true, message = progressMessage.ifBlank { "Memproses filesystem..." })
        }

        // Bottom spacing agar tombol/isi terakhir tidak menempel bottom nav
        Spacer(modifier = Modifier.height(24.dp))
    }
}
