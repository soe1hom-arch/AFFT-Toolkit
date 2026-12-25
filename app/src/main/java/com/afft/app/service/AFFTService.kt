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

package com.afft.app.service

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.afft.app.core.filesystem.FilesystemRoundTrip
import com.afft.app.core.filesystem.FilesystemBundle
import com.afft.app.core.filesystem.RoundTripMetadataStatus
import com.afft.app.core.parser.AvbInspector
import com.afft.app.model.OperationResult
import com.afft.app.util.BinaryManager
import com.afft.app.util.ShellExecutor
import com.afft.app.util.SparseImage
import com.afft.app.util.deleteTreeNoFollow
import com.afft.app.util.formatFileSize
import com.afft.app.util.parsePayloadProgressLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.FileAlreadyExistsException
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.Properties
import java.nio.file.StandardCopyOption
import kotlin.coroutines.coroutineContext

class AFFTService(
    private val context: Context,
) {
    private val filesystemBundleEnabled = false
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    // Pipeline log (buffer, throttle StateFlow, file log) & operasi file
    // didelegasikan ke class pendamping agar service tetap fokus pada alur kerja.
    private val logManager =
        LogManager(
            prefs = context.getSharedPreferences("afft_log_prefs", Context.MODE_PRIVATE),
            tempDir = ::getTempDir,
            exportDir = ::getExportDir,
            onLogsChanged = { _logs.value = it },
        )

    private val storageManager =
        StorageManager(
            workDir = ::getWorkDir,
            exportDir = ::getExportDir,
            onLog = ::addLog,
            onLiveActivity = ::setLiveActivity,
            filesystemContentsDir = ::getFilesystemContentsDir,
            filesystemWorkspaceDir = ::getFilesystemWorkspaceDir,
        )

    private val workspaceFileReplacement =
        WorkspaceFileReplacement(::getFilesystemContentsDir) { File(context.filesDir, "afft_file_backups") }
    private val workspaceTextEditor =
        WorkspaceTextEditor(
            beforeSave = { file, checkCancelled ->
                val root = getFilesystemContentsDir().absoluteFile.toPath().normalize()
                if (file.absoluteFile.toPath().normalize().startsWith(root)) {
                    workspaceFileReplacement.backup(file, checkCancelled)
                }
            },
            workspaceRoot = ::getFilesystemWorkspaceDir,
        )

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _progressMessage = MutableStateFlow("")
    val progressMessage: StateFlow<String> = _progressMessage.asStateFlow()

    // Progress percentage untuk UI (0-100)
    private val _progressPercent = MutableStateFlow(0)
    val progressPercent: StateFlow<Int> = _progressPercent.asStateFlow()

    // Jumlah total partition yang akan diekstrak
    private val totalPartitions = MutableStateFlow(0)

    // Nama partition saat ini yang sedang diekstrak
    private val _currentPartition = MutableStateFlow("")
    val currentPartition: StateFlow<String> = _currentPartition.asStateFlow()

    fun setLogToFileEnabled(enabled: Boolean) = logManager.setLogToFileEnabled(enabled)

    fun isLogToFileEnabled(): Boolean = logManager.logToFileEnabled

    fun toggleDebug() = logManager.toggleDebug()

    fun isDebugMode(): Boolean = logManager.debugMode

    // Foreground service sudah di-start dari Application.onCreate() dan
    // akan tetap running selama aplikasi aktif. Kita hanya perlu manage
    // wake lock via notifikasi ke service (opsional).
    // Hindari start/stop berulang yang menyebabkan crash Android 14+.
    private fun ensureForegroundRunning() {
        // Start foreground service saat operasi dimulai agar proses tidak dibunuh
        // saat aplikasi di-background. Service di-stop setelah operasi selesai.
        try {
            AFFTExtractService.onFailure = { message ->
                addLog("[ERROR] $message")
                updateProgress(message)
            }
            AFFTExtractService.start(context)
        } catch (e: Exception) {
            android.util.Log.w("AFFTService", "Gagal start foreground service: ${e.message}")
            addLog("[ERROR] Foreground service tidak dapat dimulai: ${e.message}")
            updateProgress("Foreground service tidak dapat dimulai; proses dapat terhenti di background")
        }
    }

    private fun ensureForegroundStopped() {
        // Stop service setelah operasi selesai (hemat baterai; tidak ada lagi
        // foreground service & wake lock seumur hidup aplikasi).
        try {
            AFFTExtractService.stop(context)
        } catch (e: Exception) {
            android.util.Log.w("AFFTService", "Gagal stop foreground service: ${e.message}")
        } finally {
            AFFTExtractService.onFailure = null
        }
    }

    val currentLogFile: File? get() = logManager.currentLogFile

    init {
        // Baca preferensi & buka file log bila aktif (lihat LogManager).
        logManager.init()
    }

    // Parse progress dari stdout payload-dumper-go untuk StateFlow
    private fun parsePayloadProgress(raw: String) {
        // Progress bar: "system (821 MB) [========>       ] 45%"
        parsePayloadProgressLine(raw)?.let {
            _currentPartition.value = it.partition
            _progressPercent.value = it.percent
            return
        }

        // Hapus ANSI escape sequences dari line untuk pengecekan non-progress
        val clean = raw.replace(Regex("\u001b\\[[0-9;]*[a-zA-Z]"), "").trim()
        if (clean.isEmpty()) return

        // "Found partitions: system, product, vendor, ..."
        if (clean.contains("Found partitions:", ignoreCase = true)) {
            val parts =
                clean
                    .substringAfter(":")
                    .split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            if (parts.isNotEmpty()) {
                totalPartitions.value = parts.size
            }
            return
        }

        // "Extracting partition_name" fallback
        Regex("""[Ee]xtracting\s+([a-zA-Z_0-9.-]+)""").find(clean)?.let {
            _currentPartition.value = it.groupValues[1]
        }
    }

    private fun addLog(text: String) = logManager.addLog(text)

    // Publish snapshot log terbaru secara paksa (dipanggil saat operasi selesai)
    private fun flushLogs() = logManager.flush()

    private fun updateProgress(msg: String) {
        _progressMessage.value = msg
        if (logManager.debugMode) addLog("[INFO] $msg")
        android.util.Log.d("AFFTService", msg)
    }

    /**
     * Mulai operasi berat (serialisasi satu-per-satu) + reset indikator
     * progress agar kartu status tidak menampilkan nilai lama. Menolak (false)
     * bila ada operasi lain yang masih berjalan; pemanggil wajib menolak.
     */
    private fun beginOperation(
        opName: String,
        initialMessage: String,
    ): Boolean {
        if (!_isRunning.compareAndSet(expect = false, update = true)) {
            addLog("[WARN] '$opName' dilewati: operasi lain masih berjalan")
            return false
        }
        _progressPercent.value = 0
        _currentPartition.value = ""
        updateProgress(initialMessage)
        return true
    }

    /** Terbitkan pesan aktivitas ke kartu Live Status tanpa log tambahan. */
    private fun setLiveActivity(msg: String) {
        _progressMessage.value = msg
    }

    /**
     * Catat kegagalan ke Live Status lalu kembalikan [OperationResult] gagal.
     * Semua jalur gagal operasi memakai ini agar user melihat error langsung
     * di kartu Live Status (bukan hanya log).
     */
    private fun failResult(
        title: String,
        message: String,
        outputPath: String = "",
    ): OperationResult {
        _progressMessage.value = "\u274C $title gagal: $message"
        return OperationResult(false, title, message, outputPath)
    }

    fun clearLogs() {
        if (!_isRunning.value) {
            _progressMessage.value = ""
            _progressPercent.value = 0
            _currentPartition.value = ""
        }
        logManager.clear()
    }

    suspend fun getLogFiles(): List<File> = logManager.getLogFiles()

    suspend fun getLogContent(logFile: File): String = logManager.getLogContent(logFile)

    fun getLogsDir(): File = logManager.getLogsDir()

    /**
     * Simpan semua log saat ini ke file di Downloads/AFFT/logs/
     */
    suspend fun saveCurrentLogToDownloads(): File? = logManager.saveCurrentLogToDownloads(_logs.value)

    /**
     * Hapus log file lama, sisakan hanya [maxFiles] terbaru
     */
    suspend fun clearOldLogs(maxFiles: Int = 20) = logManager.clearOldLogs(maxFiles)

    fun getFreeSpace(path: String): Long = storageManager.getFreeSpace(path)

    fun checkStorageSpace(
        fileSize: Long,
        destPath: String,
    ): Boolean = storageManager.checkStorageSpace(fileSize, destPath)

    suspend fun deleteFileWithSafety(file: File): Boolean = storageManager.deleteFileWithSafety(file)

    suspend fun createFolder(
        parentDir: File,
        name: String,
    ): Boolean = storageManager.createFolder(parentDir, name)

    suspend fun renameFile(
        file: File,
        newName: String,
    ): Boolean = storageManager.renameFile(file, newName)

    suspend fun copyFileTo(
        src: File,
        destDir: File,
    ): Boolean = storageManager.copyFileTo(src, destDir)

    suspend fun exportFileToDownloads(
        src: File,
        destName: String? = null,
    ): Boolean = storageManager.exportToDownloads(src, destName)

    suspend fun openWorkspaceText(file: File): Result<WorkspaceTextDocument> =
        workspaceTextEditor.open(file)

    internal suspend fun inspectWorkspaceFile(file: File): Result<WorkspaceFileMetadata> =
        withContext(Dispatchers.IO) {
            try {
                Result.success(WorkspaceFileMetadataReader.read(getFilesystemContentsDir(), file))
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: SecurityException) {
                Result.failure(e)
            } catch (e: UnsupportedOperationException) {
                Result.failure(e)
            }
        }

    suspend fun saveWorkspaceText(document: WorkspaceTextDocument, text: String): Result<Unit> =
        workspaceTextEditor.save(document, text)

    suspend fun replaceWorkspaceFile(file: File, uri: Uri): Result<Unit> =
        workspaceFileOperation("Mengganti file workspace") {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("File pengganti tidak dapat dibuka")
            input.use { stream ->
                val job = coroutineContext
                workspaceFileReplacement.replace(file, stream) { job.ensureActive() }
            }
        }

    suspend fun restoreWorkspaceFile(file: File): Result<Unit> =
        workspaceFileOperation("Memulihkan backup file") {
            val job = coroutineContext
            workspaceFileReplacement.restoreLatest(file) { job.ensureActive() }
        }

    private suspend fun workspaceFileOperation(title: String, operation: suspend () -> Unit): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (!beginOperation(title, "$title...")) {
                return@withContext Result.failure(IOException("Operasi lain masih berjalan"))
            }
            try {
                operation()
                updateProgress("$title selesai")
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                failResult(title, e.message ?: "Operasi gagal")
                Result.failure(e)
            } catch (e: SecurityException) {
                failResult(title, e.message ?: "Akses ditolak")
                Result.failure(e)
            } catch (e: UnsupportedOperationException) {
                failResult(title, e.message ?: "Operasi tidak didukung filesystem")
                Result.failure(e)
            } finally {
                _isRunning.value = false
                flushLogs()
            }
        }

    suspend fun moveFileTo(
        src: File,
        destDir: File,
    ): Boolean = storageManager.moveFileTo(src, destDir)

    suspend fun pickAndCopyToInput(uri: Uri): File? = copyPickedFileToInput(uri)

    fun getWorkDir(): File {
        val baseDir = context.getExternalFilesDir(null)
        if (baseDir == null) {
            // Fallback ke internal jika external storage tidak tersedia
            val dir = File(context.filesDir, "afft_work")
            if (!dir.exists()) dir.mkdirs()
            return dir
        }
        val dir = File(baseDir, "afft_work")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getTempDir(): File {
        val dir = File(getWorkDir(), "temp")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getFilesystemWorkspaceDir(): File =
        File(context.filesDir, "afft_work/filesystem").apply { mkdirs() }

    fun getFilesystemContentsDir(): File =
        File(getFilesystemWorkspaceDir(), "contents").apply { mkdirs() }

    fun getFilesystemConfigFile(name: String): File =
        File(File(getFilesystemWorkspaceDir(), "fs_config").apply { mkdirs() }, "$name.txt")

    fun getFilesystemFileContextsFile(name: String): File =
        File(File(getFilesystemWorkspaceDir(), "file_contexts").apply { mkdirs() }, "$name.txt")

    fun getFilesystemFsOptionsFile(name: String): File =
        File(File(getFilesystemWorkspaceDir(), "fs_options").apply { mkdirs() }, "$name.txt")

    private fun getFilesystemMetadataMarker(name: String): File =
        File(File(getFilesystemWorkspaceDir(), "fs_config").apply { mkdirs() }, "$name.required")

    fun getInputDir(): File {
        val dir = File(getWorkDir(), "input")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** Direktori ekspor hasil kerja: Download/AFFT (portabel, tidak hardcoded). */
    fun getExportDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AFFT")

    private fun ensureDirs() {
        getWorkDir()
        getTempDir()
        getInputDir()
        File(getTempDir(), "img").mkdirs()
        File(getTempDir(), "contents").mkdirs()
        getFilesystemContentsDir()
        File(getTempDir(), "repacked").mkdirs()
        File(getTempDir(), "Payload").mkdirs()
        File(getTempDir(), "boot").mkdirs()
        File(getTempDir(), "boot_out").mkdirs()
        File(getTempDir(), "img_src").mkdirs()
        File(getTempDir(), "filesystem_work").mkdirs()
        File(getTempDir(), "logs").mkdirs()
    }

    /**
     * Copy a file picked via SAF (content URI) to the input/ directory.
     * This makes it visible in the File Manager.
     */
    suspend fun copyPickedFileToInput(uri: Uri): File? =
        // Jalankan di NonCancellable agar penyalinan TIDAK terputus saat layar
        // berpindah tab / keluar komposisi (bug: pilih file lalu pindah tab
        // menyebabkan copy dibatalkan dan gagal). Salinan butuh berjalan tuntas.
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                val inputDir = getInputDir()
                val fileName = resolveFileName(uri) ?: "imported_${System.currentTimeMillis()}"
                // Hindari menimpa file dengan nama sama (payload.bin, dll).
                val destFile = storageManager.resolveDestFile(File(fileName), inputDir)
                setLiveActivity("Menyalin file $fileName...")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(destFile).use { output ->
                        storageManager.copyStreamCancellable(input, output)
                    }
                }
                addLog("[OK] File disalin ke input/: $fileName")
                updateProgress("File disalin: $fileName")
                destFile
            } catch (e: Exception) {
                addLog("[ERROR] Gagal menyalin file ke input/: ${e.message}")
                null
            }
        }

    /**
     * Resolve a display name from a content URI.
     */
    private fun resolveFileName(uri: Uri): String? =
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) c.getString(nameIdx) else null
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            uri.lastPathSegment
        }

    /** Konversi sparse->raw dengan hormat terhadap pembatalan coroutine. */
    private suspend fun sparseToRawCancellable(
        src: File,
        dst: File,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val ctx = coroutineContext
            SparseImage.sparseToRaw(src, dst) { !ctx.isActive }
        }

    suspend fun copyUriToFile(
        uri: Uri,
        destFile: File,
    ): Boolean =
        try {
            if (logManager.debugMode) addLog("[INFO] Copying $uri -> ${destFile.absolutePath}")
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Tidak dapat membuka sumber: $uri")
            inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    storageManager.copyStreamCancellable(input, output)
                }
            }
            if (logManager.debugMode) addLog("[OK] Copy selesai: ${destFile.name}")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            addLog("[ERROR] Failed to copy file: ${e.message}")
            false
        }

    suspend fun extractPayload(inputUri: Uri): OperationResult {
        ensureDirs()
        val originalName = resolveFileName(inputUri) ?: "payload_src.bin"
        val payloadFile = File(getTempDir(), originalName)
        if (!copyUriToFile(inputUri, payloadFile)) {
            return failResult("Extract Payload", "Failed to copy input file")
        }
        addLog("[INFO] File sumber: $originalName (${payloadFile.length()} bytes)")
        return extractPayload(payloadFile)
    }

    suspend fun extractPayload(inputFile: File): OperationResult {
        ensureDirs()
        if (!beginOperation("Extract Payload", "Extracting payload, mohon tunggu...")) {
            return failResult("Extract Payload", "Operasi lain masih berjalan, coba lagi nanti")
        }
        clearLogs()
        ensureForegroundRunning()
        addLog("=== Extract payload.bin ===")
        addLog("[INFO] Menggunakan file: ${inputFile.absolutePath}")

        // Scope monitoring progress — dideklarasikan di luar try agar bisa
        // dibatalkan dari `finally` pada semua jalur (termasuk cancellation).
        var monitorJob: Job? = null
        var monitorScope: CoroutineScope? = null
        return try {
            val payloadDumper =
                BinaryManager.getBinaryPath(context, "payload-dumper-go")
                    ?: return failResult("Extract Payload", "payload-dumper-go not found")
            val payloadOutputDir = newPayloadOutputDir()
            addLog("[INFO] Output payload: ${payloadOutputDir.absolutePath}")

            updateProgress("Extracting payload, mohon tunggu...")
            addLog("Running payload-dumper-go...")

            // Deteksi mode eksekusi: dynamic (bisa via linker64) atau static
            val isStaticBinary = !ShellExecutor.isDynamicElf(File(payloadDumper))
            addLog("[INFO] Mode: ${if (isStaticBinary) "static binary" else "dynamic binary (linker64)"}")

            // Set LD_LIBRARY_PATH untuk memastikan liblzma.so.5 ditemukan
            // (dibutuhkan oleh payload-dumper-go yang dynamic link via CGO)
            val nativeLibDir = context.applicationInfo.nativeLibraryDir
            val binDir = BinaryManager.getBinDirectory(context).absolutePath
            val ldLibraryPath = "$nativeLibDir:$binDir"
            addLog("[INFO] LD_LIBRARY_PATH=$ldLibraryPath")

            val cores = Runtime.getRuntime().availableProcessors()
            val concurrency = 1 // sequential (I/O contention fix)
            addLog("[INFO] CPU cores: $cores, concurrency: -c $concurrency")
            // Gunakan nice untuk prioritas CPU lebih tinggi (fallback jika gagal)
            val extractCmd =
                try {
                    val testProcess = Runtime.getRuntime().exec(arrayOf("nice", "-n", "-5", "echo", "test"))
                    testProcess.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
                    if (!testProcess.isAlive && testProcess.exitValue() == 0) {
                        listOf(
                            "nice",
                            "-n",
                            "-5",
                            payloadDumper,
                            "-o",
                            payloadOutputDir.absolutePath,
                            "-c",
                            concurrency.toString(),
                            inputFile.absolutePath,
                        )
                    } else {
                        listOf(
                            payloadDumper,
                            "-o",
                            payloadOutputDir.absolutePath,
                            "-c",
                            concurrency.toString(),
                            inputFile.absolutePath,
                        )
                    }
                } catch (e: Exception) {
                    listOf(
                        payloadDumper,
                        "-o",
                        payloadOutputDir.absolutePath,
                        "-c",
                        concurrency.toString(),
                        inputFile.absolutePath,
                    )
                }
            // Set initial progress state
            _progressPercent.value = 0
            _currentPartition.value = "Initializing..."
            addLog("[INFO] Command: ${extractCmd.joinToString(" ")}")

            // Start directory monitoring for progress tracking.
            // Scope dibatalkan di `finally` agar tidak bocor saat coroutine
            // di-cancel (mis. user meninggalkan screen di tengah ekstraksi).
            monitorScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            monitorJob =
                monitorScope.launch {
                    var lastCount = 0
                    while (isActive) {
                        delay(2000)
                        val imgFiles =
                            payloadOutputDir
                                .listFiles()
                                ?.filter { it.extension == "img" || it.extension == "new" }
                                ?: emptyList()
                        if (imgFiles.isNotEmpty()) {
                            if (imgFiles.size > lastCount) {
                                lastCount = imgFiles.size
                                _currentPartition.value = imgFiles.last().nameWithoutExtension
                            }
                            if (totalPartitions.value > 0) {
                                _progressPercent.value = ((lastCount * 100) / totalPartitions.value).coerceIn(0, 100)
                            } else {
                                _progressPercent.value = lastCount.coerceAtMost(100)
                            }
                        }
                    }
                }

            val result =
                ShellExecutor.executeWithProgress(
                    command = extractCmd,
                    workingDir = getTempDir(),
                    envVars = mapOf("LD_LIBRARY_PATH" to ldLibraryPath),
                    onProgress = { line ->
                        parsePayloadProgress(line)
                        if (logManager.debugMode) {
                            addLog(if (line.startsWith("[ERROR]")) line else "[DEBUG] $line")
                        }
                    },
                    timeoutMillis = 1800000L,
                )

            if (result.isTimeout) {
                addLog("[TIMEOUT] Extract Payload: proses tidak selesai dalam 30 menit, dibatalkan")
                addLog("[TIMEOUT] Perangkat mungkin kekurangan RAM atau sistem membekukan proses")
                updateProgress("Ekstrak payload gagal: timeout")
                return failResult("Extract Payload", "Timeout: proses tidak selesai dalam 30 menit")
            } else if (result.exitCode == 0) {
                if (!result.errorOutput.contains("AFFT_PAYLOAD_EXTRACTION_COMPLETE")) {
                    addLog("[FAIL] Binary payload tidak mengonfirmasi status ekstraksi; hasil mungkin tidak lengkap")
                    return failResult("Extract Payload", "Binary payload tidak kompatibel; perbarui aplikasi")
                }
                val imgFiles = payloadImageFiles(payloadOutputDir)
                if (imgFiles.isEmpty()) {
                    addLog("[FAIL] payload-dumper-go selesai tanpa menghasilkan file .img")
                    updateProgress("Ekstrak payload gagal: tidak ada partisi .img")
                    return failResult("Extract Payload", "Tidak ada file partisi .img yang diekstrak")
                }
                addLog("[OK] Payload extracted successfully (${imgFiles.size} img files)")
                // Set progress to 100% after success
                _progressPercent.value = 100
                val imgCount = imgFiles.size
                _currentPartition.value = "Done ($imgCount img files)"
                updateProgress("Ekstrak payload selesai! ($imgCount img): ${payloadOutputDir.absolutePath}")

                OperationResult(
                    true,
                    "Extract Payload",
                    "Payload extracted successfully ($imgCount img): ${payloadOutputDir.absolutePath}",
                    payloadOutputDir.absolutePath,
                )
            } else {
                addLog("[FAIL] payload-dumper-go exited with code ${result.exitCode}")
                result.errorOutput.forEach { addLog("[ERROR] $it") }

                // Cek apakah error karena missing library
                val linkError =
                    result.errorOutput.any {
                        it.contains("CANNOT LINK", ignoreCase = true) ||
                            it.contains("library.*not found".toRegex())
                    }
                if (linkError) {
                    addLog("[INFO] Mencoba fallback: deploy binary dari assets + LD_LIBRARY_PATH...")
                    addLog("[INFO] Pastikan payload-dumper-go adalah static binary (CGO_ENABLED=0)")
                    addLog("[INFO] atau bundle liblzma.so.5 di nativeLibraryDir")

                    // Coba deploy dan jalankan dari filesDir dengan LD_LIBRARY_PATH
                    val fallbackResult = runPayloadDumperFallback(inputFile)
                    if (fallbackResult != null) return fallbackResult
                }

                OperationResult(
                    false,
                    "Extract Payload",
                    "payload-dumper-go failed (exit ${result.exitCode})",
                )
            }
        } catch (e: CancellationException) {
            // Coroutine cancelled (user left screen), ignore
            addLog("[INFO] Extraction cancelled")
            failResult("Extract Payload", "Cancelled")
        } catch (e: Exception) {
            addLog("[ERROR] ${e.message}")
            failResult("Extract Payload", e.message ?: "Unknown error")
        } finally {
            // Batalkan monitoring progress apa pun jalurnya (sukses, gagal,
            // timeout, ataupun coroutine di-cancel).
            monitorJob?.cancel()
            monitorScope?.cancel()
            // Flush remaining logs
            flushLogs()
            ensureForegroundStopped()
            _isRunning.value = false
        }
    }

    /**
     * Fallback: deploy payload-dumper-go dari assets ke filesDir dan jalankan
     * dengan LD_LIBRARY_PATH yang sesuai.
     */
    private suspend fun runPayloadDumperFallback(inputFile: File): OperationResult? {
        return try {
            val binDir = BinaryManager.getBinDirectory(context)
            val localBinary = File(binDir, "payload-dumper-go-afft-v1")
            val payloadOutputDir = newPayloadOutputDir()
            addLog("[INFO] Output payload fallback: ${payloadOutputDir.absolutePath}")

            // Deploy payload-dumper-go dari assets jika perlu
            if (!localBinary.exists() || !localBinary.canExecute()) {
                try {
                    context.assets.open("bin/payload-dumper-go").use { input ->
                        localBinary.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    localBinary.setExecutable(true, false)
                    localBinary.setReadable(true, false)
                    addLog("[INFO] Deployed payload-dumper-go dari assets ke ${localBinary.absolutePath}")
                } catch (e: Exception) {
                    addLog("[WARN] Gagal deploy dari assets: ${e.message}")
                    return null
                }
            }

            // Juga deploy liblzma.so.5 jika ada di assets/bin/
            val libLzmaFile = File(binDir, "liblzma.so.5")
            if (!libLzmaFile.exists()) {
                try {
                    context.assets.open("bin/liblzma.so.5").use { input ->
                        libLzmaFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    libLzmaFile.setReadable(true, false)
                    addLog("[INFO] Deployed liblzma.so.5 dari assets ke ${libLzmaFile.absolutePath}")
                } catch (e: Exception) {
                    addLog("[WARN] liblzma.so.5 tidak tersedia di assets: ${e.message}")
                }
            }

            if (!localBinary.exists()) {
                addLog("[WARN] Binary tidak tersedia di assets maupun filesDir")
                return null
            }

            // Jalankan dengan LD_LIBRARY_PATH yang mencakup binDir (tempat liblzma.so.5)
            val ldPath = "${context.applicationInfo.nativeLibraryDir}:${binDir.absolutePath}"
            addLog("[INFO] Fallback: menjalankan dari ${localBinary.absolutePath}")
            addLog("[INFO] LD_LIBRARY_PATH=$ldPath")

            val envVars = mapOf("LD_LIBRARY_PATH" to ldPath)
            // Gunakan ShellExecutor.executeBinary() yang memiliki fallback:
            // direct -> linker64 -> sh -c (untuk mengatasi SELinux noexec)
            val cores = Runtime.getRuntime().availableProcessors()
            val concurrency = 1 // sequential (I/O contention fix)
            addLog("[INFO] Fallback concurrency: -c $concurrency")
            val fallbackResult =
                ShellExecutor.executeBinary(
                    binaryPath = localBinary.absolutePath,
                    args =
                        listOf(
                            "-o",
                            payloadOutputDir.absolutePath,
                            "-c",
                            concurrency.toString(),
                            inputFile.absolutePath,
                        ),
                    workingDir = getTempDir(),
                    envVars = envVars,
                    onOutput = { parsePayloadProgress(it) },
                    timeoutMillis = 1800000L,
                )

            if (fallbackResult.isTimeout) {
                addLog("[TIMEOUT] Fallback: proses tidak selesai dalam 30 menit, dibatalkan")
                return failResult("Extract Payload", "Timeout: fallback juga tidak selesai")
            } else if (fallbackResult.exitCode == 0) {
                if (!fallbackResult.errorOutput.contains("AFFT_PAYLOAD_EXTRACTION_COMPLETE")) {
                    addLog("[FAIL] Binary fallback tidak mengonfirmasi status ekstraksi")
                    return failResult("Extract Payload", "Binary payload fallback tidak kompatibel; perbarui aplikasi")
                }
                val imgCount = payloadImageFiles(payloadOutputDir).size
                if (imgCount == 0) {
                    addLog("[FAIL] Fallback selesai tanpa menghasilkan file .img")
                    return failResult("Extract Payload", "Fallback tidak menghasilkan file partisi .img")
                }
                addLog("[OK] Payload extracted (fallback, $imgCount img files)")
                updateProgress("Ekstrak payload selesai! ($imgCount img): ${payloadOutputDir.absolutePath}")
                return OperationResult(
                    true,
                    "Extract Payload",
                    "Payload extracted (fallback, $imgCount img): ${payloadOutputDir.absolutePath}",
                    payloadOutputDir.absolutePath,
                )
            }

            addLog("[FAIL] Fallback juga gagal (exit ${fallbackResult.exitCode})")
            fallbackResult.errorOutput.forEach { addLog("[ERROR] $it") }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            addLog("[WARN] Fallback error: ${e.message}")
            null
        }
    }

    private fun payloadImageFiles(outputDir: File): List<File> =
        outputDir.walkTopDown().filter { it.isFile && it.extension.equals("img", ignoreCase = true) }.toList()

    private fun newPayloadOutputDir(): File =
        Files.createTempDirectory(File(getTempDir(), "Payload").toPath(), "run-").toFile()

    suspend fun unpackSuper(inputUri: Uri): OperationResult {
        ensureDirs()
        val originalName = resolveFileName(inputUri) ?: "super_src.img"
        val superFile = File(getTempDir(), originalName)
        if (!copyUriToFile(inputUri, superFile)) {
            return failResult("Unpack Super", "Failed to copy input file")
        }
        addLog("[INFO] File sumber: $originalName (${superFile.length()} bytes)")
        return unpackSuper(superFile)
    }

    suspend fun unpackSuper(inputFile: File): OperationResult {
        ensureDirs()
        if (!beginOperation("Unpack Super", "Unpacking super.img...")) {
            return failResult("Unpack Super", "Operasi lain masih berjalan, coba lagi nanti")
        }
        clearLogs()
        ensureForegroundRunning()
        addLog("=== Unpack super.img ===")
        addLog("[INFO] Menggunakan file: ${inputFile.absolutePath}")

        return try {
            val lpunpack =
                BinaryManager.getBinaryPath(context, "lpunpack")
                    ?: return failResult("Unpack Super", "lpunpack not found")

            // Konversi super.img ke raw jika sparse (lpunpack butuh raw, simg2img binary gak bisa)
            val actualInput: File
            if (isSparseImage(inputFile)) {
                addLog("[INFO] super.img terdeteksi sparse, konversi ke raw (pure Kotlin)...")
                val rawSuperFile = File(getTempDir(), "super_raw.img")
                updateProgress("Mengkonversi sparse ke raw...")
                val convertOk = sparseToRawCancellable(inputFile, rawSuperFile)
                if (!convertOk || !rawSuperFile.exists() || rawSuperFile.length() == 0L) {
                    rawSuperFile.delete()
                    return failResult("Unpack Super", "Konversi sparse ke raw gagal")
                }
                addLog("[OK] Konversi sparse -> raw selesai: ${rawSuperFile.length()} bytes")
                updateProgress("Konversi sparse ke raw selesai!")
                actualInput = rawSuperFile
            } else {
                actualInput = inputFile
            }
            // Simpan device-size untuk referensi repack nanti
            saveSuperDeviceSize(actualInput.length())
            addLog("[INFO] Menggunakan file: ${actualInput.absolutePath}")

            updateProgress("Unpacking super.img...")
            val imgDir = File(getTempDir(), "img")
            imgDir.mkdirs()
            addLog("Running lpunpack...")
            val result =
                ShellExecutor.executeBinary(
                    binaryPath = lpunpack,
                    args = listOf(actualInput.absolutePath, imgDir.absolutePath),
                    workingDir = getTempDir(),
                    onOutput = { line -> addLog(line) },
                )

            if (result.exitCode == 0) {
                addLog("[OK] Super unpacked successfully")
                val layout = File(getWorkDir(), "super_layout.txt")
                if (layout.exists() && !layout.delete()) {
                    return failResult("Unpack Super", "Tidak dapat menghapus data layout super lama")
                }
                val lpdump = BinaryManager.getBinaryPath(context, "lpdump")
                if (lpdump != null) {
                    val dumpResult =
                        ShellExecutor.executeBinary(
                            binaryPath = lpdump,
                            args = listOf(actualInput.absolutePath),
                            workingDir = getTempDir(),
                            onOutput = { line -> layout.appendText("$line\n") },
                        )
                    if (dumpResult.exitCode == 0 && layout.isFile && layout.length() > 0L) {
                        addLog("[OK] Layout super.img disimpan untuk referensi repack")
                    } else {
                        layout.delete()
                        addLog("[WARN] Layout super.img tidak dapat dibaca; repack lpmake akan menjadi generasi perkiraan")
                    }
                } else {
                    addLog("[WARN] lpdump tidak tersedia; device-size dan grup partition tidak dapat dipastikan")
                }
                // Hapus file raw sementara jika ada
                if (actualInput != inputFile) {
                    actualInput.delete()
                    addLog("[INFO] Temporary raw super.img cleaned up")
                }
                updateProgress("Unpack super selesai!")
                OperationResult(true, "Unpack Super", "Super unpacked to temp/img/", imgDir.absolutePath)
            } else {
                if (actualInput != inputFile) {
                    actualInput.delete()
                }
                addLog("[FAIL] lpunpack failed (exit ${result.exitCode})")
                result.errorOutput.forEach { addLog("[ERROR] $it") }
                failResult("Unpack Super", "lpunpack failed (exit ${result.exitCode})")
            }
        } catch (e: Exception) {
            addLog("[ERROR] ${e.message}")
            failResult("Unpack Super", e.message ?: "Unknown error")
        } finally {
            // Flush remaining logs
            flushLogs()
            ensureForegroundStopped()
            _isRunning.value = false
        }
    }

    suspend fun repackSuper(
        selectedPartitions: List<String>? = null,
        customSourceDir: String? = null,
    ): OperationResult {
        ensureDirs()
        if (!beginOperation("Repack Super", "Repacking super.img...")) {
            return failResult("Repack Super", "Operasi lain masih berjalan, coba lagi nanti")
        }
        clearLogs()
        ensureForegroundRunning()
        addLog("=== Repack super.img ===")

        return try {
            val lpmake =
                BinaryManager.getBinaryPath(context, "lpmake")
                    ?: return failResult("Repack Super", "lpmake not found")

            val imgDir =
                if (customSourceDir != null) {
                    File(customSourceDir).also {
                        addLog("[INFO] Source folder: ${it.absolutePath}")
                    }
                } else {
                    File(getTempDir(), "img")
                }
            if (!imgDir.exists() || imgDir.listFiles().isNullOrEmpty()) {
                return failResult("Repack Super", "No images in ${imgDir.path}/")
            }
            addLog(
                "[INFO] Files in ${imgDir.path}: ${imgDir.listFiles()?.map { it.name }?.joinToString(
                    ", ",
                ) ?: "(empty)"}",
            )

            val repackedDir = File(getTempDir(), "repacked")
            repackedDir.mkdirs()

            addLog("Finding partition images...")
            val allImages =
                imgDir
                    .listFiles()
                    ?.filter { it.isFile }
                    ?.filter { it.name !in setOf("super.img", "super_raw.img") }
                    ?.sortedBy { it.name } ?: emptyList()

            // Filter by selected partitions if provided
            val images =
                if (!selectedPartitions.isNullOrEmpty()) {
                    allImages.filter { img -> selectedPartitions.contains(img.name) }
                } else {
                    allImages
                }

            if (images.isEmpty()) {
                addLog("[FAIL] Tidak ada partition image yang dipilih")
                return failResult("Repack Super", "No partition images selected")
            }

            addLog("Partitions to repack:")
            images.forEach { addLog("  - ${it.name} (${formatFileSize(it.length())})") }

            // Convert sparse images to raw (lpmake butuh raw, lpunpack output mungkin sparse)
            val rawImages = mutableListOf<Pair<String, File>>()
            val tempRawFiles = mutableListOf<File>()
            // Cari converter binary: simg2img static (prioritas), fallback sparseToRaw
            val simg2img = BinaryManager.getBinaryPath(context, "simg2img")
            for (img in images) {
                val partName = img.nameWithoutExtension
                addLog("  [CHECK] ${img.name}: ${formatFileSize(img.length())}")

                // Handle 0-byte files: buat dummy raw image 4KB
                if (img.length() == 0L) {
                    addLog("  [INFO] File 0B, buat dummy 4KB: ${img.name}")
                    val dummyFile = File(repackedDir, "raw_${img.name}")
                    try {
                        dummyFile.outputStream().use { out ->
                            out.write(ByteArray(4096))
                        }
                        tempRawFiles.add(dummyFile)
                        rawImages.add(partName to dummyFile)
                        addLog("  [OK] Dummy 4KB dibuat untuk ${img.name}")
                    } catch (e: Exception) {
                        addLog("  [ERROR] Gagal buat dummy ${img.name}: ${e.message}")
                        for (f in tempRawFiles) {
                            if (f.exists()) f.delete()
                        }
                        return OperationResult(
                            false,
                            "Repack Super",
                            "Gagal buat dummy file: ${img.name}",
                        )
                    }
                    continue
                }

                // Cek apakah file sudah RAW — skip konversi
                if (!SparseImage.isSparseImage(img)) {
                    addLog("  [INFO] File sudah RAW, skip konversi: ${img.name}")
                    rawImages.add(partName to img)
                    continue
                }

                // STEP 1: Coba simg2img binary (static, reliable) — hanya untuk sparse
                val rawFile = File(repackedDir, "raw_${img.name}")
                var convOk = false
                if (simg2img != null) {
                    addLog("  [INFO] Converting via simg2img: ${img.name}")
                    try {
                        val result =
                            ShellExecutor.executeBinary(
                                binaryPath = simg2img,
                                args = listOf(img.absolutePath, rawFile.absolutePath),
                                workingDir = getTempDir(),
                                onOutput = { line -> if (logManager.debugMode) addLog(line) },
                            )
                        convOk = result.exitCode == 0 && rawFile.exists() && rawFile.length() > 0
                        if (convOk) {
                            addLog(
                                "  [OK] simg2img converted: ${img.name} (${formatFileSize(
                                    img.length(),
                                )} -> ${formatFileSize(rawFile.length())})",
                            )
                        } else {
                            addLog("  [WARN] simg2img exit ${result.exitCode}, fallback sparseToRaw")
                        }
                    } catch (e: Exception) {
                        addLog("  [WARN] simg2img error: ${e.message}, fallback sparseToRaw")
                    }
                }

                // STEP 2: Fallback ke sparseToRaw Kotlin
                if (!convOk) {
                    addLog("  [INFO] Converting via sparseToRaw: ${img.name}")
                    try {
                        val converted = sparseToRawCancellable(img, rawFile)
                        convOk = converted && rawFile.exists() && rawFile.length() > 0
                        if (convOk && rawFile.length() != img.length()) {
                            addLog(
                                "  [OK] sparseToRaw converted: ${img.name} (${formatFileSize(
                                    img.length(),
                                )} -> ${formatFileSize(rawFile.length())})",
                            )
                        }
                    } catch (e: Exception) {
                        addLog("  [WARN] sparseToRaw error: ${e.message}")
                    }
                }

                // STEP 3: Final — raw berhasil atau fallback ke original
                if (convOk) {
                    tempRawFiles.add(rawFile)
                    rawImages.add(partName to rawFile)
                } else {
                    addLog("  [WARN] Semua konversi gagal, pakai original: ${img.name}")
                    rawImages.add(partName to img)
                }
            }
            if (rawImages.isEmpty()) {
                return failResult("Repack Super", "No valid images after sparse conversion")
            }

            // Build lpmake command — deteksi device-size otomatis dari super_img_info.txt
            val deviceSize =
                readSavedSuperDeviceSize()
                    ?: calculateSuperDeviceSize(rawImages)
            // Pastikan device-size alignment 4096
            val alignedDeviceSize = (deviceSize + 4095) / 4096 * 4096
            val deviceSizeHex = "0x%x".format(alignedDeviceSize)
            addLog(
                "  [INFO] Total partitions: ${formatFileSize(
                    rawImages.sumOf { (_, f) ->
                        f.length()
                    },
                )}, device-size: $deviceSizeHex ($alignedDeviceSize bytes)",
            )
            val cmd =
                mutableListOf(
                    lpmake,
                    "--device-size=$deviceSizeHex",
                    "--metadata-size=65536",
                    "--super-name=super",
                    "--metadata-slots=2",
                    "--alignment=4096",
                )

            for ((partitionName, rawFile) in rawImages) {
                val alignedSize = (rawFile.length() + 4095) / 4096 * 4096
                cmd.add("--partition=$partitionName:readonly:$alignedSize")
            }

            for ((partitionName, rawFile) in rawImages) {
                cmd.add("--image=$partitionName=${rawFile.absolutePath}")
            }

            val outputFile = File(repackedDir, "super_repack.img")
            cmd.add("--output=${outputFile.absolutePath}")

            updateProgress("Menjalankan lpmake...")
            addLog("Running: lpmake ...")
            if (logManager.debugMode) addLog("[DEBUG] ${cmd.joinToString(" ")}")

            val result =
                ShellExecutor.executeBinary(
                    binaryPath = lpmake,
                    args = cmd.drop(1),
                    workingDir = getTempDir(),
                    onOutput = { line -> addLog(line) },
                )

            // Clean up temp raw files
            for (f in tempRawFiles) {
                if (f.exists()) f.delete()
            }

            if (result.exitCode == 0 && outputFile.exists()) {
                addLog("[OK] super_repack.img created: ${outputFile.length()} bytes")
                updateProgress("Repack super selesai! (${outputFile.length()} bytes)")
                copyResultToDownload(outputFile.absolutePath, "super_repack.img")
                val layout = File(getWorkDir(), "super_layout.txt")
                val layoutStatus =
                    if (layout.isFile && layout.length() > 0L) "LAYOUT_AVAILABLE"
                    else "LAYOUT_NOT_VERIFIED"
                val report = File(outputFile.absolutePath + ".roundtrip-report.txt")
                report.writeText(
                    buildString {
                        appendLine("AFFT Super Repack Diagnostic Report")
                        appendLine("status=DIAGNOSTIC_ONLY")
                        appendLine("source_device_size=${readSavedSuperDeviceSize() ?: "UNKNOWN"}")
                        appendLine("super_layout_status=$layoutStatus")
                        appendLine("super_layout_applied=NO")
                        appendLine("partition_slots=NOT_VERIFIED")
                        appendLine("partition_groups=NOT_VERIFIED")
                        appendLine("avb_status=NOT_PRESERVED_NOT_SIGNED_NOT_VERIFIED")
                        appendLine("flash_status=PROHIBITED")
                    },
                )
                OperationResult(
                    true,
                    "Repack Super",
                    "Repack super selesai secara diagnostik. Layout=$layoutStatus, tidak diterapkan; AVB/vbmeta tidak dipertahankan, ditandatangani, atau diverifikasi. JANGAN FLASH.",
                    outputFile.absolutePath,
                )
            } else {
                addLog("[FAIL] lpmake failed (exit ${result.exitCode})")
                result.errorOutput.forEach { addLog("[ERROR] $it") }
                OperationResult(
                    false,
                    "Repack Super",
                    "lpmake failed (exit ${result.exitCode})",
                )
            }
        } catch (e: Exception) {
            addLog("[ERROR] ${e.message}")
            failResult("Repack Super", e.message ?: "Unknown error")
        } finally {
            flushLogs()
            ensureForegroundStopped()
            _isRunning.value = false
        }
    }

    suspend fun extractFilesystem(inputUri: Uri): OperationResult {
        ensureDirs()
        // Get original filename from URI
        val originalName = resolveFileName(inputUri) ?: "filesystem_src.img"
        val fsFile = File.createTempFile("afft-input-", ".img", getTempDir())
        try {
            if (!copyUriToFile(inputUri, fsFile)) {
                return failResult("Extract Filesystem", "Failed to copy input file")
            }
            addLog("[INFO] File sumber: $originalName (${fsFile.length()} bytes)")
            return withContext(Dispatchers.IO) {
                extractFilesystemOnIo(fsFile, workspaceName = File(originalName).nameWithoutExtension)
            }
        } finally {
            if (!fsFile.delete()) addLog("[WARN] Gagal menghapus salinan input sementara: ${fsFile.name}")
        }
    }

    suspend fun extractFilesystem(inputFile: File): OperationResult =
        withContext(Dispatchers.IO) { extractFilesystemOnIo(inputFile) }

    private suspend fun extractFilesystemOnIo(
        inputFile: File,
        nested: Boolean = false,
        workspaceName: String? = null,
    ): OperationResult {
        ensureDirs()
        val name = workspaceName ?: inputFile.nameWithoutExtension
        if (name.isBlank() || name == "." || name == "..") {
            return failResult("Extract Filesystem", "Nama filesystem tidak valid")
        }
        if (!nested) {
            if (!beginOperation("Extract Filesystem", "Extracting filesystem...")) {
                return failResult("Extract Filesystem", "Operasi lain masih berjalan, coba lagi nanti")
            }
            clearLogs()
            ensureForegroundRunning()
        }
        addLog("=== Extract Filesystem ===")
        addLog("[INFO] Menggunakan file: ${inputFile.absolutePath}")
        addLog("[INFO] File size: ${inputFile.length()} bytes")

        var temporaryRawFile: File? = null
        return try {
            // Check if image is sparse Android format, convert to raw if needed
            updateProgress("Memeriksa format gambar...")
            var workingFile = inputFile

            if (isSparseImage(inputFile)) {
                updateProgress("Mengkonversi sparse ke raw image (pure Kotlin)...")
                addLog("[INFO] Deteksi gambar sparse Android, mengkonversi ke raw...")
                val rawFile = File.createTempFile("afft-raw-", ".img", getTempDir())
                temporaryRawFile = rawFile
                val convertOk = sparseToRawCancellable(inputFile, rawFile)
                if (convertOk && rawFile.exists() && rawFile.length() > 0) {
                    addLog("[OK] Konversi sparse->raw berhasil: ${rawFile.length()} bytes")
                    workingFile = rawFile
                } else {
                    coroutineContext.ensureActive()
                    return failResult("Extract Filesystem", "Konversi sparse ke raw gagal; ekstraksi dibatalkan")
                }
            }

            // Detect filesystem type on the (possibly converted) raw file
            updateProgress("Menganalisis filesystem...")
            addLog("Mengidentifikasi tipe filesystem...")

            // Debug: check first bytes and EROFS magic
            if (logManager.debugMode) {
                try {
                    val debugBytes = ByteArray(16)
                    java.io.RandomAccessFile(workingFile, "r").use { it.readFully(debugBytes) }
                    val hexStr = debugBytes.joinToString(" ") { String.format("%02x", it.toInt() and 0xFF) }
                    addLog("[DEBUG] 16 bytes pertama: $hexStr")

                    val erofsBytes = ByteArray(4)
                    java.io.RandomAccessFile(workingFile, "r").use {
                        it.seek(0x400)
                        it.readFully(erofsBytes)
                    }
                    val erofsHex = erofsBytes.joinToString(" ") { String.format("%02x", it.toInt() and 0xFF) }
                    addLog("[DEBUG] EROFS magic di 0x400: $erofsHex")
                } catch (e: Exception) {
                    addLog("[DEBUG] Gagal baca header: ${e.message}")
                }
            }

            val fsType = detectFilesystemType(workingFile)
            addLog("[INFO] Terdeteksi filesystem: $fsType")

            if (fsType == "gzip") {
                addLog("[INFO] File terkompresi gzip, mencoba dekompresi...")
                val decompressed = File.createTempFile("afft-gzip-", ".img", getTempDir())
                try {
                    GZIPInputStream(workingFile.inputStream().buffered()).use { input ->
                        decompressed.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    addLog("[OK] Dekompresi berhasil, mendeteksi ulang...")
                    return extractFilesystemOnIo(decompressed, nested = true, workspaceName = name)
                } finally {
                    if (!decompressed.delete()) addLog("[WARN] Gagal menghapus file dekompresi sementara")
                }
            }

            val outDir = allocateFilesystemExtractionDir(name)
            val extractionName = outDir.name
            val fsConfigFile = getFilesystemConfigFile(extractionName)
            val metadataMarker = getFilesystemMetadataMarker(extractionName)
            metadataMarker.writeText("incomplete")
            FilesystemRoundTrip.capture(
                workspaceDir = getFilesystemWorkspaceDir(),
                workspaceName = extractionName,
                sourceFile = workingFile,
                sourceFormat = fsType,
                sourceContentsDir = outDir,
                metadataStatus = RoundTripMetadataStatus.INCOMPLETE,
                fileContextsStatus = "UNAVAILABLE",
            )
            addLog("[INFO] Workspace baru: ${outDir.absolutePath}")

            // === EROFS: fast path ===
            if (fsType == "erofs") {
                val extractTool = BinaryManager.getBinaryPath(context, "extract.erofs")
                if (extractTool != null) {
                    return extractErofsWorkspace(
                        tool = extractTool,
                        workingFile = workingFile,
                        outDir = outDir,
                        extractionName = extractionName,
                        metadataMarker = metadataMarker,
                    )
                }
                addLog("[INFO] extract.erofs binary tidak tersedia")
                return failResult("Extract Filesystem", "extract.erofs binary tidak tersedia")
            }

            // === UNKNOWN: try extract.erofs as fallback ===
            if (fsType == "unknown") {
                addLog("[INFO] Tipe filesystem tidak terdeteksi, mencoba EROFS...")
                val fallbackTool = BinaryManager.getBinaryPath(context, "extract.erofs")
                if (fallbackTool != null) {
                    val erofsAttempt = extractErofsWorkspace(
                        tool = fallbackTool,
                        workingFile = workingFile,
                        outDir = outDir,
                        extractionName = extractionName,
                        metadataMarker = metadataMarker,
                    )
                    if (erofsAttempt.ok) return erofsAttempt
                    addLog("[INFO] extract.erofs gagal, mencoba debugfs...")
                } else {
                    addLog("[INFO] extract.erofs tidak tersedia, langsung ke debugfs...")
                }
            }

            // === DEBUGFS: universal fallback (ext4/unknown/erofs-fallback) ===
            val debugfsBin =
                BinaryManager.getBinaryPath(context, "debugfs")
                    ?: return failResult("Extract Filesystem", "debugfs not found (binary tidak ada)")

            updateProgress("Mengekstrak filesystem dengan debugfs...")
            addLog("Menjalankan: debugfs -R 'rdump /' ${workingFile.name} -> $extractionName/")

            val debugfsResult =
                ShellExecutor.executeWithProgress(
                    command = listOf(debugfsBin, "-R", "rdump / ${outDir.absolutePath}", workingFile.absolutePath),
                    workingDir = getTempDir(),
                    envVars = mapOf("AFFT_FS_CONFIG_FILE" to fsConfigFile.absolutePath),
                    onProgress = { logDebugfsOutput(it) },
                )

            val debugfsErrors = debugfsDiagnostics(debugfsResult.errorOutput)
            val badMagicError =
                debugfsErrors.any {
                    it.contains("Bad magic number") || it.contains("Filesystem not open")
                }
            val extractionError =
                debugfsErrors.firstOrNull {
                    !it.contains("Bad magic number") && !it.contains("Filesystem not open")
                }
            if (extractionError != null) {
                val message = "Ekstraksi tidak lengkap; jangan gunakan hasilnya untuk repack atau flash: $extractionError"
                addLog("[FAIL] $message")
                return failResult("Extract Filesystem", message)
            }
            val debugfsFileCount = if (outDir.exists()) outDir.walkTopDown().count() - 1 else 0
            if (debugfsResult.exitCode == 0 && debugfsErrors.isEmpty() && debugfsFileCount > 0 &&
                fsConfigFile.isFile && fsConfigFile.length() > 0L
            ) {
                metadataMarker.writeText("complete")
                FilesystemRoundTrip.capture(
                    workspaceDir = getFilesystemWorkspaceDir(),
                    workspaceName = extractionName,
                    sourceFile = workingFile,
                    sourceFormat = fsType,
                    sourceContentsDir = outDir,
                    metadataStatus = RoundTripMetadataStatus.COMPLETE,
                    fileContextsStatus = if (findFileContexts(outDir) != null) "AVAILABLE" else "UNAVAILABLE",
                )
                addLog("[OK] Filesystem terekstrak ke ${outDir.absolutePath} ($debugfsFileCount item)")
                updateProgress("Ekstrak selesai! $debugfsFileCount item")
                OperationResult(
                    true,
                    "Extract Filesystem",
                    "Filesystem extracted ($debugfsFileCount items)",
                    outDir.absolutePath,
                )
            } else {
                addLog("[FAIL] debugfs rdump gagal (exit ${debugfsResult.exitCode})")
                debugfsResult.errorOutput.forEach { addLog("[ERROR] $it") }
                if (debugfsFileCount > 0) {
                    return failResult("Extract Filesystem", "Ekstraksi debugfs parsial; hasil tidak boleh digunakan")
                }

                // Check if error is "Bad magic" - try EROFS as fallback
                if (badMagicError) {
                    addLog("[INFO] Bad magic number! File mungkin EROFS, coba extract.erofs...")
                    val erofsTool = BinaryManager.getBinaryPath(context, "extract.erofs")
                    if (erofsTool != null) {
                        val erofsAttempt = extractErofsWorkspace(
                            tool = erofsTool,
                            workingFile = workingFile,
                            outDir = outDir,
                            extractionName = extractionName,
                            metadataMarker = metadataMarker,
                        )
                        if (erofsAttempt.ok) return erofsAttempt
                        addLog("[INFO] extract.erofs juga gagal")
                    }
                }

                if (workingFile != inputFile) {
                    addLog("[INFO] Mencoba debugfs dengan file raw...")
                    val rawResult =
                        ShellExecutor.executeWithProgress(
                            command =
                                listOf(
                                    debugfsBin,
                                    "-R",
                                    "rdump / ${outDir.absolutePath}",
                                    workingFile.absolutePath,
                                ),
                            workingDir = getTempDir(),
                            envVars = mapOf("AFFT_FS_CONFIG_FILE" to fsConfigFile.absolutePath),
                            onProgress = { logDebugfsOutput(it) },
                        )
                    val rawFileCount = if (outDir.exists()) outDir.walkTopDown().count() - 1 else 0
                    if (rawResult.exitCode == 0 &&
                        debugfsDiagnostics(rawResult.errorOutput).isEmpty() &&
                        rawFileCount > 0 &&
                        fsConfigFile.isFile &&
                        fsConfigFile.length() > 0L
                    ) {
                        metadataMarker.writeText("complete")
                        FilesystemRoundTrip.capture(
                            workspaceDir = getFilesystemWorkspaceDir(),
                            workspaceName = extractionName,
                            sourceFile = workingFile,
                            sourceFormat = fsType,
                            sourceContentsDir = outDir,
                            metadataStatus = RoundTripMetadataStatus.COMPLETE,
                            fileContextsStatus = if (findFileContexts(outDir) != null) "AVAILABLE" else "UNAVAILABLE",
                        )
                        addLog("[OK] Filesystem terekstrak dari file raw! ($rawFileCount item)")
                        updateProgress("Ekstrak selesai! $rawFileCount item")
                        OperationResult(
                            true,
                            "Extract Filesystem",
                            "Filesystem extracted via raw ($rawFileCount items)",
                            outDir.absolutePath,
                        )
                    } else {
                        addLog("[FAIL] debugfs pada raw juga gagal")
                        rawResult.errorOutput.forEach { addLog("[ERROR] $it") }
                        OperationResult(
                            false,
                            "Extract Filesystem",
                            "debugfs failed (exit ${debugfsResult.exitCode})",
                        )
                    }
                } else {
                    addLog("[INFO] debugfs rdump gagal. Mencoba ls untuk verifikasi...")
                    val lsResult =
                        ShellExecutor.executeWithProgress(
                            command = listOf(debugfsBin, "-R", "ls -l /", workingFile.absolutePath),
                            workingDir = getTempDir(),
                            onProgress = { logDebugfsOutput(it) },
                        )
                    if (lsResult.exitCode == 0) {
                        addLog("[INFO] debugfs ls berhasil! Mencoba rdump dengan path absolut...")
                        val rdumpResult =
                            ShellExecutor.executeWithProgress(
                                command =
                                    listOf(
                                        debugfsBin,
                                        "-R",
                                        "rdump / ${outDir.absolutePath}",
                                        workingFile.absolutePath,
                                    ),
                                workingDir = getTempDir(),
                                envVars = mapOf("AFFT_FS_CONFIG_FILE" to fsConfigFile.absolutePath),
                                onProgress = { logDebugfsOutput(it) },
                            )
                        val rdumpFileCount = if (outDir.exists()) outDir.walkTopDown().count() - 1 else 0
                        if (rdumpResult.exitCode == 0 &&
                            debugfsDiagnostics(rdumpResult.errorOutput).isEmpty() &&
                            rdumpFileCount > 0 &&
                            fsConfigFile.isFile &&
                            fsConfigFile.length() > 0L
                        ) {
                            metadataMarker.writeText("complete")
                            FilesystemRoundTrip.capture(
                                workspaceDir = getFilesystemWorkspaceDir(),
                                workspaceName = extractionName,
                                sourceFile = workingFile,
                                sourceFormat = fsType,
                                sourceContentsDir = outDir,
                                metadataStatus = RoundTripMetadataStatus.COMPLETE,
                                fileContextsStatus = if (findFileContexts(outDir) != null) "AVAILABLE" else "UNAVAILABLE",
                            )
                            addLog("[OK] Ekstrak berhasil dengan rdump!")
                            OperationResult(
                                true,
                                "Extract Filesystem",
                                "Filesystem extracted",
                                outDir.absolutePath,
                            )
                        } else {
                            addLog("[FAIL] Semua metode debugfs gagal")
                            OperationResult(
                                false,
                                "Extract Filesystem",
                                "debugfs failed after all attempts",
                            )
                        }
                    } else {
                        addLog("[FAIL] debugfs tidak dapat membaca image")
                        OperationResult(
                            false,
                            "Extract Filesystem",
                            "debugfs cannot read this image",
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            addLog("[ERROR] ${e.message}")
            e.printStackTrace()
            failResult("Extract Filesystem", e.message ?: "Unknown error")
        } finally {
            temporaryRawFile?.let {
                if (!it.delete()) addLog("[WARN] Gagal menghapus file raw sementara: ${it.name}")
            }
            // Flush remaining logs
            if (!nested) {
                flushLogs()
                ensureForegroundStopped()
                _isRunning.value = false
            }
        }
    }

    private suspend fun extractErofsWorkspace(
        tool: String,
        workingFile: File,
        outDir: File,
        extractionName: String,
        metadataMarker: File,
    ): OperationResult {
        updateProgress("Mengekstrak EROFS filesystem...")
        addLog("Menjalankan: extract.erofs ${workingFile.name} -> $extractionName/")
        val staging = Files.createTempDirectory(getFilesystemWorkspaceDir().toPath(), ".erofs-").toFile()
        try {
        val result =
            ShellExecutor.executeWithProgress(
                command = listOf(
                    tool,
                    "-i",
                    workingFile.absolutePath,
                    "-x",
                    "-o",
                    staging.absolutePath,
                    "-f",
                ),
                workingDir = getTempDir(),
                onProgress = { addLog(it) },
            )
        val extractedCount = staging.walkTopDown().count() - 1
        if (result.exitCode != 0 || extractedCount == 0) {
            addLog("[FAIL] extract.erofs gagal (exit ${result.exitCode}, $extractedCount item)")
            result.errorOutput.forEach { addLog("[ERROR] $it") }
            return failResult(
                "Extract Filesystem",
                result.errorOutput.lastOrNull()?.trim()
                    ?: "extract.erofs gagal (exit ${result.exitCode})",
            )
        }

        val base = workingFile.nameWithoutExtension
        val contentRoot = File(staging, base)
        if (!Files.isDirectory(contentRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return failResult("Extract Filesystem", "Root hasil EROFS tidak ditemukan; ekstraksi dibatalkan.")
        }
        val configDir = File(staging, "config")

        val fsConfigStatus =
            if (installErofsSidecar(File(configDir, "${base}_fs_config"), getFilesystemConfigFile(extractionName))) "AVAILABLE" else "UNAVAILABLE"
        val fileContextsStatus =
            if (installErofsSidecar(File(configDir, "${base}_file_contexts"), getFilesystemFileContextsFile(extractionName))) "AVAILABLE" else "UNAVAILABLE"
        val fsOptionsStatus =
            if (installErofsSidecar(File(configDir, "${base}_fs_options"), getFilesystemFsOptionsFile(extractionName))) "AVAILABLE" else "UNAVAILABLE"

        val children = contentRoot.listFiles()
            ?: return failResult("Extract Filesystem", "Tidak dapat membaca root hasil EROFS.")
        for (child in children) {
            Files.move(child.toPath(), File(outDir, child.name).toPath())
        }

        val metadataStatus = RoundTripMetadataStatus.UNAVAILABLE
        metadataMarker.writeText(metadataStatus.name.lowercase())
        FilesystemRoundTrip.capture(
            workspaceDir = getFilesystemWorkspaceDir(),
            workspaceName = extractionName,
            sourceFile = workingFile,
            sourceFormat = "EROFS",
            sourceContentsDir = outDir,
            metadataStatus = metadataStatus,
            fileContextsStatus = fileContextsStatus,
            fsOptionsStatus = fsOptionsStatus,
        )
        val finalCount = outDir.walkTopDown().count() - 1
        addLog(
            "[OK] EROFS extracted to $extractionName/ ($finalCount items); " +
                "fs_config=$fsConfigStatus, file_contexts=$fileContextsStatus, fs_options=$fsOptionsStatus",
        )
        updateProgress("Ekstrak EROFS selesai! $finalCount item")
        return OperationResult(
            true,
            "Extract Filesystem",
            "EROFS extracted ($finalCount items); fs_config=$fsConfigStatus, " +
                "file_contexts=$fileContextsStatus, fs_options=$fsOptionsStatus; metadata belum diverifikasi, jangan flash",
            outDir.absolutePath,
        )
        } finally {
            deleteTreeNoFollow(staging)
        }
    }

    private fun installErofsSidecar(source: File?, destination: File): Boolean {
        if (source == null || !source.isFile || source.length() <= 0L) return false
        return try {
            destination.parentFile?.mkdirs()
            Files.copy(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                LinkOption.NOFOLLOW_LINKS,
            )
            destination.isFile && destination.length() > 0L
        } catch (e: Exception) {
            addLog("[WARN] Gagal menyimpan sidecar ${source.name}: ${e.message}")
            false
        }
    }

    private fun allocateFilesystemExtractionDir(baseName: String): File {
        val contentsDir = getFilesystemContentsDir()
        var suffix = 0
        while (true) {
            val name = if (suffix == 0) baseName else "${baseName}_$suffix"
            val candidate = File(contentsDir, name)
            if (!Files.exists(getFilesystemConfigFile(name).toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(getFilesystemMetadataMarker(name).toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(getFilesystemFileContextsFile(name).toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(getFilesystemFsOptionsFile(name).toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(FilesystemRoundTrip.manifestFile(getFilesystemWorkspaceDir(), name).toPath(), LinkOption.NOFOLLOW_LINKS)
            ) {
                try {
                    Files.createDirectory(candidate.toPath())
                    return candidate
                } catch (_: FileAlreadyExistsException) {
                    // A previous extraction already owns this name.
                }
            }
            suffix++
        }
    }

    private fun debugfsDiagnostics(lines: List<String>): List<String> =
        lines.map { it.trim() }
            .filter { it.isNotEmpty() && !isDebugfsBanner(it) }

    private fun isDebugfsBanner(line: String): Boolean =
        line.trim().matches(Regex("""debugfs \d+(?:\.\d+)+(?:[-\w.]*) \([^)]*\)"""))

    private fun logDebugfsOutput(line: String) {
        val stderrLine = line.removePrefix("[ERROR] ")
        if (isDebugfsBanner(stderrLine)) {
            addLog("[INFO] $stderrLine")
        } else {
            addLog(line)
        }
    }

    /**
     * Read saved super device-size from unpack phase.
     * File dibuat saat unpackSuper() untuk referensi repack.
     */
    private fun readSavedSuperDeviceSize(): Long? {
        val infoFile = File(getWorkDir(), "super_device_size.txt")
        if (!infoFile.exists()) return null
        return try {
            infoFile.readText().trim().toLongOrNull()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Calculate super device-size from partition sizes + margin.
     * Fallback jika data dari unpack tidak tersedia.
     */
    private fun calculateSuperDeviceSize(partitions: List<Pair<String, File>>): Long {
        val total = partitions.sumOf { (_, f) -> f.length() }
        // total + 20% + 32MB metadata, minimal 11 GB
        return maxOf(total * 12 / 10 + 0x2000000, 0x2C0000000L)
    }

    private fun saveSuperDeviceSize(size: Long) {
        try {
            val infoFile = File(getWorkDir(), "super_device_size.txt")
            infoFile.writeText(size.toString())
        } catch (e: Exception) {
            // Silent fail — tidak kritis
        }
    }

    /**
     * Check if file is an Android sparse image (magic: 0xED26FF3A).
     */
    private fun isSparseImage(file: File): Boolean =
        try {
            val magic = ByteArray(4)
            RandomAccessFile(file, "r").use { it.readFully(magic) }
            magic[0] == 0x3A.toByte() &&
                magic[1] == 0xFF.toByte() &&
                magic[2] == 0x26.toByte() &&
                magic[3] == 0xED.toByte()
        } catch (e: Exception) {
            false
        }

    private fun detectFilesystemType(file: File): String {
        // Delegate to SparseImage for core erofs/ext4/f2fs detection
        val detected = SparseImage.detectFilesystemType(file)
        return when (detected) {
            "unknown" -> {
                if (isGzipFile(file)) "gzip" else detected
            }
            else -> detected
        }
    }

    private fun isGzipFile(file: File): Boolean =
        try {
            val magic = ByteArray(2)
            RandomAccessFile(file, "r").use { it.readFully(magic) }
            magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()
        } catch (e: Exception) {
            false
        }

    suspend fun repackFilesystem(
        dirName: String,
        customSourceDir: String? = null,
    ): OperationResult {
        ensureDirs()
        if (!beginOperation("Repack Filesystem", "Repacking filesystem...")) {
            return failResult("Repack Filesystem", "Operasi lain masih berjalan, coba lagi nanti")
        }
        clearLogs()
        ensureForegroundRunning()
        addLog("=== Repack Filesystem ===")

        return try {
            val srcDir =
                if (customSourceDir != null) {
                    File(customSourceDir).also {
                        addLog("[INFO] Source folder: ${it.absolutePath}")
                    }
                } else {
                    val internalSource = File(getFilesystemContentsDir(), dirName)
                    if (internalSource.exists()) internalSource else File(File(getTempDir(), "contents"), dirName)
                }
            if (!srcDir.exists()) {
                return OperationResult(
                    false,
                    "Repack Filesystem",
                    "Directory not found: ${srcDir.path}",
                )
            }
            if (!srcDir.isDirectory || dirName.isBlank() || dirName == "." || dirName == ".." ||
                dirName.contains('/') || dirName.contains('\\')
            ) {
                return failResult("Repack Filesystem", "Folder atau nama sumber tidak valid")
            }

            // Cari binary dan file_contexts
            val makeExt4 = BinaryManager.getBinaryPath(context, "make_ext4fs")
            val mkfsErofs = BinaryManager.getBinaryPath(context, "mkfs.erofs")
            val fileContextsPath = findFileContexts(srcDir)
            val contentsPath = getFilesystemContentsDir().canonicalFile.toPath()
            val sourcePath = srcDir.canonicalFile.toPath()
            val relativeSource = if (sourcePath.startsWith(contentsPath)) contentsPath.relativize(sourcePath) else null
            val managedName = relativeSource?.takeIf { it.nameCount > 0 && it.toString().isNotEmpty() }?.getName(0)?.toString()
            val managedRoot = managedName != null && relativeSource?.nameCount == 1
            if (!managedRoot || managedName == null) {
                return failResult(
                    "Repack Filesystem",
                    "Pilih folder hasil ekstraksi di workspace internal; folder lain tidak dapat dipasangkan dengan metadata berdasarkan nama saja.",
                )
            }
            val fsConfigFile = getFilesystemConfigFile(managedName)
            val metadataMarker = getFilesystemMetadataMarker(managedName)
            val marker = if (metadataMarker.isFile) metadataMarker.readText().trim() else null
            if ((marker != "complete" && marker != "unavailable") || (marker == "complete" &&
                (!fsConfigFile.isFile || fsConfigFile.length() == 0L))
            ) {
                return failResult(
                    "Repack Filesystem",
                    "Ekstraksi atau metadata UID/GID/mode tidak lengkap; repack dibatalkan",
                )
            }
            val roundTripManifest =
                FilesystemRoundTrip.load(getFilesystemWorkspaceDir(), managedName)
                    ?: return failResult(
                        "Repack Filesystem",
                        "Manifest sumber tidak tersedia; ekstrak ulang image sebelum repack.",
                    )
            if (roundTripManifest.workspaceName != managedName || !roundTripManifest.canPreserveFormat()) {
                return failResult(
                    "Repack Filesystem",
                    "Manifest atau format sumber tidak valid; repack dibatalkan.",
                )
            }
            val expectedStatus =
                if (marker == "complete") RoundTripMetadataStatus.COMPLETE else RoundTripMetadataStatus.UNAVAILABLE
            if (roundTripManifest.metadataStatus != expectedStatus) {
                return failResult("Repack Filesystem", "Status metadata tidak konsisten; repack dibatalkan.")
            }
            val fsConfigPath =
                if (marker == "complete" && fsConfigFile.isFile) fsConfigFile.absolutePath else null
            val metadataWarning =
                if (fsConfigPath == null) {
                    "Metadata UID/GID/mode tidak tersedia."
                } else {
                    fsConfigCoverageWarning(srcDir, fsConfigFile)
                }
            if (metadataWarning != null) addLog("[WARN] $metadataWarning")
            if (fileContextsPath == null) addLog("[WARN] file_contexts tidak tersedia.")
            val safetyWarning =
                "HANYA DIAGNOSTIK - JANGAN FLASH. Metadata SELinux/xattr belum diverifikasi; AVB/vbmeta tidak dipertahankan, ditandatangani, atau diverifikasi."
            addLog("[WARN] $safetyWarning")

            val repackedDir = File(getTempDir(), "repacked")
            if (!repackedDir.isDirectory && !repackedDir.mkdirs()) {
                return failResult("Repack Filesystem", "Tidak dapat membuat direktori repack")
            }
            if (repackedDir.canonicalFile.toPath().startsWith(sourcePath)) {
                return failResult("Repack Filesystem", "Folder output berada di dalam sumber repack")
            }
            val runDir = Files.createTempDirectory(repackedDir.toPath(), "diagnostic-").toFile()
            val outputFile = File(runDir, "${dirName}_DIAGNOSTIC_DO_NOT_FLASH.img")
            suspend fun diagnosticResult(format: String): OperationResult {
                val sparseInfo =
                    if (SparseImage.isSparseImage(outputFile)) {
                        SparseImage.validate(outputFile).also {
                            if (!it.valid) {
                                return failResult("Repack Filesystem", "Output sparse tidak valid; ekspor dibatalkan.")
                            }
                        }
                    } else {
                        null
                    }
                val validationInput =
                    if (sparseInfo != null) {
                        val prefix = File(runDir, "validation-prefix.tmp")
                        if (!SparseImage.sparseToRawPrefix(outputFile, prefix, 4096L)) {
                            return failResult("Repack Filesystem", "Output sparse tidak valid; ekspor dibatalkan.")
                        }
                        prefix
                    } else {
                        outputFile
                    }
                val validation =
                    try {
                        FilesystemRoundTrip.validateOutput(validationInput, roundTripManifest)
                    } finally {
                        if (validationInput != outputFile && !validationInput.delete()) {
                            addLog("[WARN] Gagal menghapus prefix validasi sementara")
                        }
                    }
                val ext4SizeMismatch =
                    roundTripManifest.sourceFormat == "EXT4" &&
                        (sparseInfo?.expectedRawSize ?: outputFile.length()) != roundTripManifest.sourceSize
                val metadataWarnings =
                    listOfNotNull(
                        metadataWarning,
                        if (fileContextsPath == null) "file_contexts tidak tersedia." else null,
                        if (roundTripManifest.sourceFormat == "EXT4") {
                            "make_ext4fs mengatur ulang metadata direktori root."
                        } else {
                            null
                        },
                        if (ext4SizeMismatch) {
                            "Ukuran output EXT4 tidak cocok dengan image sumber."
                        } else {
                            null
                        },
                    )
                FilesystemRoundTrip.writeReport(outputFile, roundTripManifest, validation, metadataWarnings)
                if (!validation.formatMatched || ext4SizeMismatch) {
                    return failResult(
                        "Repack Filesystem",
                        "Format atau ukuran output tidak cocok atau tidak dapat dibaca; ekspor dibatalkan. " +
                            "Laporan: ${outputFile.absolutePath}.roundtrip-report.txt",
                    )
                }
                val exported = copyResultToDownload(outputFile.absolutePath, outputFile.name)
                val exportMessage =
                    if (exported) "Salinan diekspor ke Download/AFFT."
                    else "Ekspor gagal; image tetap tersedia di workspace."
                val validationIssues =
                    validation.issues.joinToString(" ").takeIf { it.isNotBlank() }
                val details =
                    (metadataWarnings + listOfNotNull(validationIssues)).joinToString(" ")
                val message = "$format. $safetyWarning $details $exportMessage Sumber: ${outputFile.absolutePath} " +
                    "Laporan: ${outputFile.absolutePath}.roundtrip-report.txt"
                addLog("[WARN] $message")
                updateProgress("Repack diagnostik selesai - JANGAN FLASH")
                return OperationResult(true, "Repack Filesystem", message, outputFile.absolutePath)
            }

            updateProgress("Repacking filesystem...")

            val sourceFormat = roundTripManifest.sourceFormat

            // Preserve the original filesystem format. Never silently convert
            // EROFS/ext4/f2fs to a different format.
            if (sourceFormat == "EROFS" && mkfsErofs != null) {
                addLog("[INFO] Repack dengan mkfs.erofs -z lz4hc,9 -C 4096 ${outputFile.name} $dirName/")
                var erofsOk =
                    repackErofs(
                        mkfsErofs,
                        outputFile,
                        srcDir,
                        fileContextsPath,
                        fsConfigPath,
                        "lz4hc,9",
                    )
                if (erofsOk) {
                    addLog("[OK] Repacked EROFS: ${outputFile.name} (${outputFile.length()} bytes)")
                    updateProgress("Repack EROFS selesai!")
                    diagnosticResult("Repack EROFS selesai")
                } else {
                    addLog("[INFO] lz4hc gagal, mencoba tanpa kompresi...")
                    if (outputFile.exists()) outputFile.delete()
                    erofsOk =
                        repackErofs(
                            mkfsErofs,
                            outputFile,
                            srcDir,
                            fileContextsPath,
                            fsConfigPath,
                            null,
                        )
                    if (erofsOk) {
                        addLog("[OK] Repacked EROFS (uncompressed): ${outputFile.name}")
                        updateProgress("Repack EROFS selesai!")
                        diagnosticResult("Repack EROFS (uncompressed) selesai")
                    } else {
                        if (outputFile.exists()) outputFile.delete()
                        return failResult(
                            "Repack Filesystem",
                            "mkfs.erofs gagal; fallback ke ext4 tidak diizinkan karena format sumber adalah EROFS.",
                        )
                    }
                }
            } else if (sourceFormat == "EROFS") {
                return failResult(
                    "Repack Filesystem",
                    "mkfs.erofs tidak tersedia; repack format EROFS dibatalkan.",
                )
            } else if (sourceFormat == "EXT4" && makeExt4 != null) {
                if (fsConfigPath == null || metadataWarning != null) {
                    return failResult(
                        "Repack Filesystem",
                        "Repack EXT4 memerlukan fs_config yang sesuai dengan isi folder.",
                    )
                }
                val blockSize = roundTripManifest.blockSize
                val sourceSize = roundTripManifest.sourceSize
                if (blockSize == null || blockSize !in listOf(1024L, 2048L, 4096L) ||
                    sourceSize <= 0L || sourceSize % blockSize != 0L
                ) {
                    return failResult("Repack Filesystem", "Ukuran atau block size EXT4 sumber tidak valid.")
                }
                addLog("[WARN] make_ext4fs mengatur ulang metadata direktori root; hasil hanya untuk diagnostik.")
                val repackOk =
                    repackExt4(makeExt4, outputFile, srcDir, fsConfigPath, fileContextsPath, sourceSize, blockSize)
                if (repackOk) {
                    addLog("[OK] Repacked ext4: ${outputFile.name} (${outputFile.length()} bytes)")
                    updateProgress("Repack ext4 selesai! (${outputFile.length()} bytes)")
                    diagnosticResult("Repack ext4 selesai")
                } else {
                    addLog("[FAIL] make_ext4fs gagal dan tidak ada mkfs.erofs sebagai fallback")
                    OperationResult(
                        false,
                        "Repack Filesystem",
                        "make_ext4fs failed, mkfs.erofs not available",
                    )
                }
            } else if (sourceFormat == "EXT4") {
                return failResult(
                    "Repack Filesystem",
                    "make_ext4fs tidak tersedia; repack format EXT4 dibatalkan.",
                )
            } else if (sourceFormat == "F2FS") {
                return failResult(
                    "Repack Filesystem",
                    "Repack F2FS belum didukung dan tidak akan mengubah format menjadi format lain.",
                )
            } else {
                addLog("[FAIL] Tidak ada binary repack (make_ext4fs, mkfs.erofs)")
                OperationResult(
                    false,
                    "Repack Filesystem",
                    "Tidak ada binary repack yang tersedia",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            addLog("[ERROR] ${e.message}")
            failResult("Repack Filesystem", e.message ?: "Unknown error")
        } finally {
            flushLogs()
            ensureForegroundStopped()
            _isRunning.value = false
        }
    }

    private fun fsConfigCoverageWarning(srcDir: File, fsConfigFile: File): String? {
        val entries = mutableSetOf<String>()
        for (line in fsConfigFile.readLines()) {
            val fields = line.trim().split(Regex("\\s+"))
            if (fields.size != 4 || fields[0].isBlank() ||
                fields[1].toLongOrNull()?.let { it >= 0 } != true ||
                fields[2].toLongOrNull()?.let { it >= 0 } != true ||
                !fields[3].matches(Regex("[0-7]{3,4}")) || !entries.add(fields[0])
            ) {
                return "fs_config tidak valid; metadata UID/GID/mode tidak dapat dipastikan."
            }
        }
        val root = srcDir.toPath()
        val paths = mutableSetOf<String>()
        Files.walk(root).use { stream ->
            stream.forEach { path ->
                paths.add(if (path == root) "/" else root.relativize(path).toString())
            }
        }
        return if (entries == paths) null else
            "fs_config tidak sesuai dengan isi folder; file baru, diubah namanya, atau dihapus tidak memiliki metadata yang terjamin."
    }

    /**
     * Helper untuk menjalankan mkfs.erofs dengan parameter kompresi spesifik.
     * Mengikuti standar Google:
     *   -z lz4hc,9 -C 4096 untuk kompresi tinggi (standar Android modern)
     *   tanpa -z untuk uncompressed EROFS
     *   --file-contexts=<path> untuk menyertakan konteks keamanan
     */
    private suspend fun repackErofs(
        mkfsErofs: String,
        outputFile: File,
        srcDir: File,
        fileContextsPath: String?,
        fsConfigPath: String?,
        compression: String?,
    ): Boolean {
        if (outputFile.exists()) outputFile.delete()

        val cmdArgs = mutableListOf(mkfsErofs)
        if (compression != null) {
            cmdArgs.addAll(listOf("-z", compression))
        }
        cmdArgs.addAll(listOf("-C", "4096"))
        if (fileContextsPath != null) {
            cmdArgs.add("--file-contexts=$fileContextsPath")
        }
        if (fsConfigPath != null) {
            cmdArgs.add("--fs-config-file=$fsConfigPath")
        }
        cmdArgs.add(outputFile.absolutePath)
        cmdArgs.add(srcDir.absolutePath)

        val compressionLabel =
            when (compression) {
                "lz4hc,9" -> "lz4hc level 9"
                null -> "tanpa kompresi"
                else -> compression
            }
        addLog(
            "[INFO] Menjalankan mkfs.erofs ($compressionLabel) dengan flags: ${cmdArgs.drop(1).dropLast(2).joinToString(" ")}",
        )

        val result =
            ShellExecutor.executeBinary(
                binaryPath = cmdArgs.first(),
                args = cmdArgs.drop(1),
                workingDir = getTempDir(),
                onOutput = { line -> addLog(line) },
            )

        if (result.exitCode == 0 && outputFile.exists() && outputFile.length() > 0) {
            addLog("[OK] mkfs.erofs ($compressionLabel) berhasil: ${outputFile.length()} bytes")
            return true
        }
        addLog("[FAIL] mkfs.erofs ($compressionLabel) gagal (exit ${result.exitCode})")
        result.errorOutput.forEach { addLog("[ERROR] $it") }
        return false
    }

    private suspend fun repackExt4(
        makeExt4: String,
        outputFile: File,
        srcDir: File,
        fsConfigPath: String,
        fileContextsPath: String?,
        sourceSize: Long,
        blockSize: Long,
    ): Boolean {
        if (outputFile.exists()) outputFile.delete()

        val args =
            mutableListOf(
                "-s", "-l", sourceSize.toString(), "-b", blockSize.toString(),
                "-a", "/", "-C", fsConfigPath,
            )
        if (fileContextsPath != null) args.addAll(listOf("-S", fileContextsPath))
        args.addAll(listOf(outputFile.absolutePath, srcDir.absolutePath))
        addLog("[INFO] Menjalankan make_ext4fs untuk output EXT4 diagnostik")

        val result =
            ShellExecutor.executeBinary(
                binaryPath = makeExt4,
                args = args,
                workingDir = getTempDir(),
                onOutput = { line -> addLog(line) },
            )

        if (result.exitCode == 0 && outputFile.exists() && outputFile.length() > 0) {
            addLog("[OK] make_ext4fs berhasil: ${outputFile.length()} bytes")
            return true
        }
        addLog("[FAIL] make_ext4fs gagal (exit ${result.exitCode})")
        result.errorOutput.forEach { addLog("[ERROR] $it") }
        return false
    }

    /**
     * Mencari file file_contexts di direktori hasil ekstraksi.
     * file_contexts diperlukan untuk menjaga hak akses (SELinux contexts)
     * saat me-repack dan mem-flash ke perangkat.
     */
    private fun findFileContexts(srcDir: File): String? {
        val managedName = srcDir.name
        val managedFile = getFilesystemFileContextsFile(managedName)
        if (managedFile.isFile && managedFile.length() > 0L) {
            addLog("[INFO] Ditemukan file_contexts workspace: ${managedFile.absolutePath}")
            return managedFile.absolutePath
        }
        val candidates =
            listOf(
                File(srcDir, "file_contexts"),
                File(srcDir, "config/file_contexts"),
                File(srcDir.parentFile, "file_contexts"),
                File(srcDir.parentFile, "config/file_contexts"),
                File(srcDir.parentFile?.parentFile, "file_contexts"),
            )
        for (f in candidates) {
            if (f.exists() && f.isFile) {
                addLog("[INFO] Ditemukan file_contexts: ${f.absolutePath}")
                return f.absolutePath
            }
        }
        addLog("[INFO] file_contexts tidak ditemukan, repo tanpa konteks keamanan")
        return null
    }

    suspend fun inspectAvb(inputFile: File): OperationResult =
        withContext(Dispatchers.IO) {
            try {
                val info = AvbInspector.inspect(inputFile)
                val message =
                    if (info == null) {
                        "Tidak ditemukan header vbmeta atau footer AVB pada image raw ini. " +
                            "Metadata AVB dapat berada di image lain; kepercayaan perangkat tidak diketahui."
                    } else {
                        "Lokasi: ${info.location}; versi libavb: ${info.requiredVersion}; " +
                            "algoritma ID: ${info.algorithm}; rollback index: ${info.rollbackIndex}; " +
                            "lokasi rollback: ${info.rollbackLocation}; flags: ${info.flags}; " +
                            "ukuran image asli: ${info.originalImageSize ?: "tidak tersedia"}. " +
                            "Hanya metadata belum terautentikasi. Tanda tangan, isi partisi, " +
                            "kunci tepercaya, rantai AVB, rollback perangkat, dan kompatibilitas belum diverifikasi."
                    }
                OperationResult(true, "Pemeriksaan AVB", message)
            } catch (e: IOException) {
                failResult("Pemeriksaan AVB", e.message ?: "Image tidak dapat dibaca")
            } catch (e: SecurityException) {
                failResult("Pemeriksaan AVB", "Akses image ditolak: ${e.message}")
            }
        }

    suspend fun createVbmetaDisabledCopy(inputFile: File): OperationResult =
        withContext(Dispatchers.IO) {
            if (!beginOperation("Salinan vbmeta diagnostik", "Memeriksa vbmeta...")) {
                return@withContext OperationResult(
                    false,
                    "Salinan vbmeta diagnostik",
                    "Operasi lain masih berjalan, coba lagi nanti",
                )
            }
            try {
                val output = VbmetaDiagnostic.createDisabledCopy(inputFile, File(getTempDir(), "repacked"))
                updateProgress("Salinan vbmeta diagnostik selesai - jangan flash tanpa verifikasi")
                OperationResult(
                    true,
                    "Salinan vbmeta diagnostik",
                    "Salinan dibuat dengan flag verity dan verifikasi AVB dinonaktifkan. " +
                        "Pada input bertanda tangan, hash dan tanda tangan diperiksa terhadap kunci di dalam image, " +
                        "bukan kunci terpercaya perangkat; perubahan flag dapat membatalkan tanda tangan. " +
                        "AFFT tidak memeriksa status bootloader, kecocokan perangkat, rollback, atau chain vbmeta. " +
                        "Jangan flash tanpa verifikasi independen.",
                    output.absolutePath,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failResult("Salinan vbmeta diagnostik", "Gagal membuat salinan: ${e.message}")
            } finally {
                _isRunning.value = false
            }
        }

    suspend fun unpackBoot(
        inputUri: Uri,
        bootType: String,
    ): OperationResult {
        ensureDirs()
        val bootFile = File(getTempDir(), "boot/$bootType")
        if (!copyUriToFile(inputUri, bootFile)) {
            return failResult("Unpack Boot", "Failed to copy input file")
        }
        return unpackBoot(bootFile, bootType)
    }

    suspend fun unpackBoot(
        inputFile: File,
        bootType: String,
    ): OperationResult {
        ensureDirs()
        if (!beginOperation("Unpack Boot", "Unpacking $bootType...")) {
            return failResult("Unpack Boot", "Operasi lain masih berjalan, coba lagi nanti")
        }
        clearLogs()
        ensureForegroundRunning()
        addLog("=== Unpack $bootType ===")
        addLog("[INFO] Menggunakan file: ${inputFile.absolutePath}")

        return try {
            val magisk =
                BinaryManager.getBinaryPath(context, "magiskboot")
                    ?: return failResult("Unpack Boot", "magiskboot not found (binary tidak ada)")

            val outDir = File(getTempDir(), "boot_out/${bootType}_out")
            outDir.mkdirs()

            // Copy boot image to outDir (magiskboot unpack works in current directory)
            val bootCopy = File(outDir, bootType)
            inputFile.copyTo(bootCopy, overwrite = true)

            updateProgress("Unpacking $bootType...")
            addLog("Running: magiskboot unpack $bootType (in ${outDir.name}/)")

            // Coba unpack dulu dengan -h (header dump) untuk deteksi tipe
            var result =
                ShellExecutor.executeBinary(
                    binaryPath = magisk,
                    args = listOf("unpack", "-h", bootCopy.absolutePath),
                    workingDir = outDir,
                    onOutput = { line -> addLog(line) },
                )

            // magiskboot exit codes: 0=valid, 1=error, 2=chromeos, 3=vendor_boot
            val successCodes = setOf(0, 2, 3)
            val isSuccess = result.exitCode in successCodes

            if (isSuccess) {
                when (result.exitCode) {
                    0 -> addLog("[OK] $bootType unpacked successfully")
                    2 -> addLog("[OK] $bootType unpacked (ChromeOS format)")
                    3 -> addLog("[OK] $bootType unpacked (vendor_boot format)")
                }
            } else if (result.exitCode == 139) {
                addLog("[WARN] magiskboot crash (exit 139) saat unpack $bootType")
                addLog("[WARN] Mungkin header tidak kompatibel, coba raw mode (-n)...")
                // Fallback: unpack tanpa decompress
                result =
                    ShellExecutor.executeBinary(
                        binaryPath = magisk,
                        args = listOf("unpack", "-n", "-h", bootCopy.absolutePath),
                        workingDir = outDir,
                        onOutput = { line -> addLog(line) },
                    )
                if (result.exitCode in successCodes) {
                    addLog("[OK] $bootType unpacked (raw mode, tanpa dekompresi)")
                } else {
                    addLog("[FAIL] Raw unpack juga gagal (exit ${result.exitCode})")
                    result.errorOutput.forEach { addLog("[ERROR] $it") }
                }
            } else {
                addLog("[FAIL] magiskboot unpack failed (exit ${result.exitCode})")
                result.errorOutput.forEach { addLog("[ERROR] $it") }
            }

            // List extracted files
            if (outDir.exists()) {
                val files = outDir.listFiles()?.filter { it.isFile }?.map { it.name } ?: emptyList()
                val excludeList = setOf(bootType, "new-boot.img")
                val extracted = files.filter { it !in excludeList }

                if (extracted.isNotEmpty()) {
                    addLog("--- Extracted files ---")
                    extracted.forEach { addLog("  - $it") }
                    addLog("[OK] $bootType unpacked to $outDir")
                    updateProgress("Unpack $bootType selesai!")
                    OperationResult(
                        true,
                        "Unpack $bootType",
                        "Boot unpacked",
                        outDir.absolutePath,
                    )
                } else if (isSuccess) {
                    // Magiskboot sukses tapi gak ada file tambahan (misal header-only)
                    addLog("[INFO] Tidak ada komponen tambahan yang diekstrak")
                    OperationResult(
                        true,
                        "Unpack $bootType",
                        "Boot unpacked (header only)",
                        outDir.absolutePath,
                    )
                } else {
                    addLog("[FAIL] Tidak ada file yang terekstrak")
                    OperationResult(
                        false,
                        "Unpack $bootType",
                        "magiskboot failed (exit ${result.exitCode})",
                    )
                }
            } else {
                addLog("[FAIL] Output directory tidak ditemukan")
                OperationResult(
                    false,
                    "Unpack $bootType",
                    "magiskboot failed (exit ${result.exitCode})",
                )
            }
        } catch (e: Exception) {
            addLog("[ERROR] ${e.message}")
            failResult("Unpack $bootType", e.message ?: "Unknown error")
        } finally {
            flushLogs()
            ensureForegroundStopped()
            _isRunning.value = false
        }
    }

    suspend fun repackBoot(
        bootType: String,
        customSourceDir: String? = null,
    ): OperationResult {
        ensureDirs()
        if (!beginOperation("Repack Boot", "Repacking $bootType...")) {
            return failResult("Repack Boot", "Operasi lain masih berjalan, coba lagi nanti")
        }
        clearLogs()
        ensureForegroundRunning()
        addLog("=== Repack $bootType ===")

        return try {
            val magisk =
                BinaryManager.getBinaryPath(context, "magiskboot")
                    ?: return failResult("Repack Boot", "magiskboot not found (binary tidak ada)")

            val outDir =
                if (customSourceDir != null) {
                    File(customSourceDir).also {
                        addLog("[INFO] Source folder: ${it.absolutePath}")
                    }
                } else {
                    File(getTempDir(), "boot_out/${bootType}_out")
                }
            if (!outDir.exists()) {
                return failResult(
                    "Repack $bootType",
                    "No unpacked boot found at ${outDir.path}/",
                )
            }

            val repackedDir = File(getTempDir(), "repacked")
            repackedDir.mkdirs()
            val outputFile = File(repackedDir, bootType)

            // Copy the original boot image back if it exists
            val bootCopy = File(outDir, bootType)
            if (!bootCopy.exists()) {
                return failResult(
                    "Repack $bootType",
                    "Original boot image not found, re-extract first",
                )
            }
            if (bootCopy.canonicalFile == outputFile.canonicalFile) {
                return failResult("Repack $bootType", "Folder sumber tidak boleh sama dengan folder hasil repack")
            }

            val newBoot = File(outDir, "new-boot.img")
            if (newBoot.exists()) {
                return failResult(
                    "Repack $bootType",
                    "new-boot.img sudah ada di folder sumber; pindahkan atau ganti namanya sebelum repack",
                )
            }
            updateProgress("Repacking $bootType...")
            addLog("Running: magiskboot repack $bootType")

            // magiskboot repack creates new-boot.img in the working directory
            try {
                val result =
                    ShellExecutor.executeBinary(
                        binaryPath = magisk,
                        args = listOf("repack", bootCopy.absolutePath),
                        workingDir = outDir,
                        onOutput = { line -> addLog(line) },
                    )

                if (result.exitCode != 0) {
                    addLog("[FAIL] magiskboot repack failed (exit ${result.exitCode})")
                    result.errorOutput.forEach { addLog("[ERROR] $it") }
                    return failResult("Repack $bootType", "magiskboot gagal (exit ${result.exitCode})")
                }
                if (!newBoot.isFile || newBoot.length() == 0L) {
                    return failResult("Repack $bootType", "magiskboot tidak menghasilkan image atau hasilnya kosong")
                }
                newBoot.copyTo(outputFile, overwrite = true)
                addLog("[OK] $bootType repacked: ${outputFile.absolutePath}")

                if (bootType == "vbmeta.img") {
                    val message = "Hasil vbmeta belum ditandatangani atau diverifikasi untuk AVB 2.0. Jangan flash."
                    addLog("[WARN] $message")
                    return failResult("Repack $bootType", message, outputFile.absolutePath)
                }

                if (!copyResultToDownload(outputFile.absolutePath, bootType)) {
                    return failResult(
                        "Repack $bootType",
                        "Image dibuat, tetapi gagal disalin ke Download/AFFT",
                        outputFile.absolutePath,
                    )
                }
                val message = "Repack selesai: $bootType. Kompatibilitas dan tanda tangan belum diverifikasi."
                updateProgress(message)
                return OperationResult(
                    true,
                    "Repack $bootType",
                    message,
                    outputFile.absolutePath,
                )
            } finally {
                if (newBoot.exists() && !newBoot.delete()) {
                    addLog("[WARN] Tidak dapat menghapus file sementara ${newBoot.absolutePath}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            addLog("[ERROR] ${e.message}")
            failResult("Repack $bootType", e.message ?: "Unknown error")
        } finally {
            flushLogs()
            ensureForegroundStopped()
            _isRunning.value = false
        }
    }

    fun cleanSelected(selectedDirs: List<String>) {
        val tempDir = getTempDir()
        // Safety: gunakan canonical path untuk cegah symlink traversal
        // Base untuk validasi adalah parent dari tempDir (yaitu workDir)
        val workDir = tempDir.parentFile ?: return
        val canonWork =
            try {
                workDir.canonicalPath
            } catch (e: Exception) {
                workDir.absolutePath
            }
        val canonTemp =
            try {
                tempDir.canonicalPath
            } catch (e: Exception) {
                tempDir.absolutePath
            }
        if (!canonTemp.startsWith(canonWork)) {
            addLog("[ERROR] Safety abort: temp dir is outside work directory!")
            return
        }
        if (!tempDir.exists()) {
            addLog("[WARN] Temp dir does not exist, nothing to clean")
            return
        }
        clearLogs()
        addLog("=== Clean Selected ===")

        var failed = false
        for (dirName in selectedDirs) {
            val dir = File(tempDir, dirName)
            if (dir.exists()) {
                // Double-check path with canonical
                val canonDir =
                    try {
                        dir.canonicalPath
                    } catch (e: Exception) {
                        dir.absolutePath
                    }
                val canonTempSep =
                    try {
                        tempDir.canonicalPath + File.separator
                    } catch (e: Exception) {
                        tempDir.absolutePath +
                            File.separator
                    }
                if (!canonDir.startsWith(canonTempSep)) {
                    addLog("[ERROR] Safety abort: $dirName/ is outside temp dir!")
                    failed = true
                    continue
                }
                try {
                    deleteTreeNoFollow(dir)
                    addLog("Cleaned: $dirName/")
                } catch (e: java.io.IOException) {
                    addLog("[ERROR] Gagal membersihkan $dirName/: ${e.message}")
                    failed = true
                    continue
                }
            } else {
                addLog("[INFO] $dirName/ does not exist, skipping")
            }
            if (dirName == "contents") {
                val filesystemWorkDir = File(context.filesDir, "afft_work/filesystem")
                val filesRoot = context.filesDir.canonicalFile
                val filesystemPath = filesystemWorkDir.canonicalFile
                if (!filesystemPath.path.startsWith(filesRoot.path + File.separator)) {
                    addLog("[ERROR] Safety abort: filesystem work directory is outside internal storage")
                    failed = true
                } else {
                    try {
                        deleteTreeNoFollow(filesystemWorkDir)
                        addLog("Cleaned: internal filesystem contents and metadata")
                    } catch (e: java.io.IOException) {
                        addLog("[ERROR] Tidak dapat membersihkan hasil filesystem internal: ${e.message}")
                        failed = true
                    }
                }
            }
        }
        ensureDirs()

        if (failed) {
            addLog("[ERROR] Clean tidak selesai untuk semua folder yang dipilih")
        } else {
            addLog("[OK] Clean selesai untuk ${selectedDirs.size} folder")
        }
    }

    suspend fun listContentsDirs(): List<String> {
        return getFilesystemContentsDir().listFiles()
            ?.filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()
    }

    suspend fun exportFilesystemBundle(name: String): OperationResult =
        withContext(Dispatchers.IO) {
            if (!beginOperation("Ekspor bundle filesystem", "Mengekspor bundle...")) {
                return@withContext failResult("Ekspor bundle filesystem", "Operasi lain masih berjalan")
            }
            ensureForegroundRunning()
            var staging: File? = null
            try {
                if (!validBundleWorkspaceName(name)) throw IOException("Nama workspace tidak valid")
                val workspace = getFilesystemWorkspaceDir()
                val source = File(getFilesystemContentsDir(), name)
                val marker = getFilesystemMetadataMarker(name)
                val manifestFile = FilesystemRoundTrip.manifestFile(workspace, name)
                val manifest = FilesystemRoundTrip.load(workspace, name)
                    ?: throw IOException("Manifest workspace tidak tersedia")
                val markerText = if (marker.isFile) marker.readText().trim() else ""
                requireBundleMetadata(name, manifest, markerText, getFilesystemConfigFile(name))
                val metadata = mutableMapOf("manifest" to manifestFile, "marker" to marker)
                listOf(
                    "fs_config" to getFilesystemConfigFile(name),
                    "file_contexts" to getFilesystemFileContextsFile(name),
                    "fs_options" to getFilesystemFsOptionsFile(name),
                ).forEach { (key, file) ->
                    if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) metadata[key] = file
                }
                staging = Files.createTempDirectory(getTempDir().toPath(), ".export-").toFile()
                val archive = File(staging, "$name.afft.zip")
                val job = coroutineContext
                FilesystemBundle.write(source, metadata, archive) { job.ensureActive() }
                if (!copyResultToDownload(archive.absolutePath, archive.name)) {
                    return@withContext failResult("Ekspor bundle filesystem", "Gagal menyalin bundle ke Download/AFFT")
                }
                updateProgress("Bundle workspace diekspor")
                OperationResult(
                    true,
                    "Ekspor bundle filesystem",
                    "Bundle disalin ke Download/AFFT. Edit file dalam folder contents; " +
                        "jangan ubah folder bundle atau links. Metadata baru harus ditinjau sebelum repack.",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                failResult("Ekspor bundle filesystem", e.message ?: "Ekspor gagal")
            } catch (e: IllegalArgumentException) {
                failResult("Ekspor bundle filesystem", "Metadata workspace tidak valid: ${e.message}")
            } catch (e: SecurityException) {
                failResult("Ekspor bundle filesystem", "Akses workspace ditolak: ${e.message}")
            } finally {
                try {
                    staging?.let { deleteTreeNoFollow(it) }
                } catch (e: IOException) {
                    addLog("[ERROR] Gagal membersihkan staging ekspor: ${e.message}")
                } catch (e: SecurityException) {
                    addLog("[ERROR] Akses pembersihan staging ekspor ditolak: ${e.message}")
                } finally {
                    ensureForegroundStopped()
                    _isRunning.value = false
                    flushLogs()
                }
            }
        }

    suspend fun importFilesystemBundle(uri: Uri): OperationResult =
        importFilesystemBundleFrom { archive ->
            if (!copyUriToFile(uri, archive)) throw IOException("Gagal membaca bundle yang dipilih")
        }

    internal suspend fun importFilesystemBundle(file: File): OperationResult =
        importFilesystemBundleFrom { archive ->
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Bundle bukan file biasa")
            }
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                archive.outputStream().use { output -> storageManager.copyStreamCancellable(input, output) }
            }
        }

    private suspend fun importFilesystemBundleFrom(copyArchive: suspend (File) -> Unit): OperationResult =
        withContext(Dispatchers.IO) {
            if (!beginOperation("Impor bundle filesystem", "Mengimpor bundle...")) {
                return@withContext failResult("Impor bundle filesystem", "Operasi lain masih berjalan")
            }
            ensureForegroundRunning()
            var staging: File? = null
            var importedDir: File? = null
            val createdMetadata = mutableListOf<File>()
            var published = false
            try {
                val workspace = getFilesystemWorkspaceDir()
                staging = Files.createTempDirectory(workspace.toPath(), ".import-").toFile()
                val archive = File(staging, "input.zip")
                copyArchive(archive)
                val extracted = File(staging, "extracted").apply {
                    if (!mkdir()) throw IOException("Tidak dapat membuat direktori impor")
                }
                val job = coroutineContext
                FilesystemBundle.extract(archive, extracted) { job.ensureActive() }
                val metadataDir = File(extracted, "metadata")
                val sourceManifest = File(metadataDir, "manifest")
                val markerFile = File(metadataDir, "marker")
                if (!sourceManifest.isFile || !markerFile.isFile) throw IOException("Manifest atau marker bundle tidak tersedia")
                val properties = Properties().apply { sourceManifest.inputStream().use { load(it) } }
                val sourceName = properties.getProperty("workspace") ?: throw IOException("Nama workspace tidak tersedia")
                if (!validBundleWorkspaceName(sourceName)) throw IOException("Nama workspace bundle tidak valid")
                val stagedManifest = FilesystemRoundTrip.manifestFile(extracted, sourceName)
                Files.copy(sourceManifest.toPath(), stagedManifest.toPath())
                val manifest = FilesystemRoundTrip.load(extracted, sourceName)
                    ?: throw IOException("Manifest bundle tidak valid")
                val markerText = markerFile.readText().trim()
                val sourceConfig = File(metadataDir, "fs_config")
                requireBundleMetadata(sourceName, manifest, markerText, sourceConfig)

                val prefix = sourceName.take(100).trimEnd { Character.isHighSurrogate(it) }
                importedDir = allocateFilesystemExtractionDir("${prefix}_imported")
                val newName = importedDir.name
                val destinationMarker = getFilesystemMetadataMarker(newName)
                Files.write(destinationMarker.toPath(), "incomplete".toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
                createdMetadata.add(destinationMarker)
                for ((key, destination) in listOf(
                    "fs_config" to getFilesystemConfigFile(newName),
                    "file_contexts" to getFilesystemFileContextsFile(newName),
                    "fs_options" to getFilesystemFsOptionsFile(newName),
                )) {
                    val source = File(metadataDir, key)
                    if (source.isFile) {
                        Files.copy(source.toPath(), destination.toPath())
                        createdMetadata.add(destination)
                    }
                }
                val destinationManifest = FilesystemRoundTrip.manifestFile(workspace, newName)
                Files.createFile(destinationManifest.toPath())
                createdMetadata.add(destinationManifest)
                FilesystemRoundTrip.save(workspace, manifest.copy(workspaceName = newName))
                val children = File(extracted, "contents").listFiles()
                    ?: throw IOException("Isi bundle tidak dapat dibaca")
                for (child in children) {
                    coroutineContext.ensureActive()
                    Files.move(child.toPath(), File(importedDir, child.name).toPath())
                }
                destinationMarker.writeText(markerText)
                published = true
                updateProgress("Bundle diimpor sebagai $newName")
                OperationResult(
                    true,
                    "Impor bundle filesystem",
                    "Diimpor sebagai $newName tanpa menimpa workspace lama. " +
                        "File baru, dihapus, atau diganti nama memerlukan peninjauan fs_config dan SELinux. " +
                        "Metadata bundle tidak diautentikasi; hasil bukan siap flash.",
                    importedDir.absolutePath,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                failResult("Impor bundle filesystem", e.message ?: "Impor gagal")
            } catch (e: IllegalArgumentException) {
                failResult("Impor bundle filesystem", "Manifest bundle tidak valid: ${e.message}")
            } catch (e: SecurityException) {
                failResult("Impor bundle filesystem", "Akses bundle ditolak: ${e.message}")
            } finally {
                try {
                    if (!published) {
                        importedDir?.let { deleteTreeNoFollow(it) }
                        createdMetadata.forEach { Files.deleteIfExists(it.toPath()) }
                    }
                    staging?.let { deleteTreeNoFollow(it) }
                } catch (e: IOException) {
                    addLog("[ERROR] Gagal membersihkan staging impor: ${e.message}")
                } catch (e: SecurityException) {
                    addLog("[ERROR] Akses pembersihan staging impor ditolak: ${e.message}")
                } finally {
                    ensureForegroundStopped()
                    _isRunning.value = false
                    flushLogs()
                }
            }
        }

    private fun validBundleWorkspaceName(name: String): Boolean =
        name.isNotBlank() && name.length <= 128 && name != "." && name != ".." &&
            !name.contains('/') && !name.contains('\\') && !name.contains('\u0000')

    private fun requireBundleMetadata(
        name: String,
        manifest: com.afft.app.core.filesystem.FilesystemRoundTripManifest,
        marker: String,
        config: File,
    ) {
        val expected = when (marker) {
            "complete" -> RoundTripMetadataStatus.COMPLETE
            "unavailable" -> RoundTripMetadataStatus.UNAVAILABLE
            else -> throw IOException("Marker metadata tidak lengkap")
        }
        if (manifest.workspaceName != name || !manifest.canPreserveFormat() ||
            manifest.sourceSize <= 0L || manifest.metadataStatus != expected
        ) throw IOException("Manifest dan marker workspace tidak cocok")
        if (marker == "complete" && (!Files.isRegularFile(config.toPath(), LinkOption.NOFOLLOW_LINKS) || config.length() == 0L)) {
            throw IOException("fs_config wajib tersedia untuk marker complete")
        }
    }

    private fun copyImportedFile(source: File, destination: File) {
        destination.parentFile?.mkdirs()
        if (Files.isSymbolicLink(source.toPath())) {
            Files.createSymbolicLink(destination.toPath(), Files.readSymbolicLink(source.toPath()))
        } else {
            Files.copy(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                LinkOption.NOFOLLOW_LINKS,
            )
        }
    }

    private fun copyImportedTree(source: File, destination: File) {
        if (Files.isSymbolicLink(source.toPath())) {
            destination.parentFile?.mkdirs()
            Files.createSymbolicLink(destination.toPath(), Files.readSymbolicLink(source.toPath()))
            return
        }
        if (source.isDirectory) {
            destination.mkdirs()
            source.listFiles()?.forEach { child ->
                copyImportedTree(child, File(destination, child.name))
            }
        } else if (source.isFile) {
            copyImportedFile(source, destination)
        }
    }

    suspend fun exportFilesystemWorkspace(): OperationResult =
        withContext(Dispatchers.IO) {
            if (!filesystemBundleEnabled) {
                return@withContext failResult(
                    "Export Filesystem Workspace",
                    "Bundle workspace dinonaktifkan: penyimpanan symlink dan metadata belum diverifikasi.",
                )
            }
            ensureDirs()
            val workspace = getFilesystemWorkspaceDir()
            if (!workspace.isDirectory || workspace.listFiles().isNullOrEmpty()) {
                return@withContext failResult(
                    "Export Filesystem Workspace",
                    "Tidak ada workspace filesystem untuk diekspor.",
                )
            }
            try {
                val zip = File(getTempDir(), "filesystem-workspace-${System.currentTimeMillis()}.afft.zip")
                ZipOutputStream(FileOutputStream(zip)).use { output ->
                    Files.walk(workspace.toPath()).use { paths ->
                        paths.forEach { path ->
                            if (path == workspace.toPath()) return@forEach
                            val relative = workspace.toPath().relativize(path).toString().replace(File.separatorChar, '/')
                            if (Files.isSymbolicLink(path)) {
                                val entry = ZipEntry(relative).apply { comment = "AFFT_SYMLINK" }
                                output.putNextEntry(entry)
                                output.write(java.nio.file.Files.readSymbolicLink(path).toString().toByteArray(Charsets.UTF_8))
                                output.closeEntry()
                            } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                                val entry = ZipEntry(relative)
                                output.putNextEntry(entry)
                                Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input -> input.copyTo(output) }
                                output.closeEntry()
                            } else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                                output.putNextEntry(ZipEntry("$relative/"))
                                output.closeEntry()
                            }
                        }
                    }
                }
                val exported = copyResultToDownload(zip.absolutePath, zip.name)
                OperationResult(
                    exported,
                    "Export Filesystem Workspace",
                    if (exported) "Workspace lengkap diekspor bersama manifest dan metadata sidecar."
                    else "Gagal mengekspor workspace.",
                    zip.absolutePath,
                )
            } catch (e: Exception) {
                failResult("Export Filesystem Workspace", "Gagal membuat bundle: ${e.message}")
            }
        }

    suspend fun exportFilesystemWorkspace(workspaceName: String): OperationResult =
        exportFilesystemWorkspace()

    suspend fun importFilesystemWorkspace(uri: Uri): OperationResult {
        if (!filesystemBundleEnabled) {
            return failResult(
                "Import Filesystem Workspace",
                "Impor bundle dinonaktifkan: perlindungan workspace dan metadata belum diverifikasi.",
            )
        }
        ensureDirs()
        val zip = File.createTempFile("afft-import-", ".afft.zip", getTempDir())
        return try {
            if (!copyUriToFile(uri, zip)) {
                failResult("Import Filesystem Workspace", "Gagal menyalin bundle.")
            } else {
                importFilesystemWorkspace(zip)
            }
        } finally {
            if (!zip.delete()) addLog("[WARN] Gagal menghapus bundle impor sementara")
        }
    }

    suspend fun importFilesystemWorkspace(bundle: File): OperationResult =
        withContext(Dispatchers.IO) {
            if (!filesystemBundleEnabled) {
                return@withContext failResult(
                    "Import Filesystem Workspace",
                    "Impor bundle dinonaktifkan: perlindungan workspace dan metadata belum diverifikasi.",
                )
            }
            ensureDirs()
            if (!bundle.isFile || bundle.length() <= 0L) {
                return@withContext failResult("Import Filesystem Workspace", "Bundle tidak valid.")
            }
            val staging = Files.createTempDirectory(getTempDir().toPath(), "afft-import-").toFile()
            try {
                var totalBytes = 0L
                ZipInputStream(bundle.inputStream().buffered()).use { input ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        val safeName = entry.name.replace('\\', '/').trim('/')
                        if (safeName.isBlank() || safeName.startsWith("../") ||
                            safeName.split('/').any { it == ".." }
                        ) {
                            throw IOException("Bundle memiliki path tidak aman: ${entry.name}")
                        }
                        val target = staging.resolve(safeName)
                        val targetPath = target.canonicalFile.toPath()
                        if (!targetPath.startsWith(staging.canonicalFile.toPath())) {
                            throw IOException("Bundle melanggar batas workspace.")
                        }
                        if (entry.isDirectory) {
                            target.mkdirs()
                        } else {
                            target.parentFile?.mkdirs()
                            val sizeLimit = 1L * 1024 * 1024 * 1024
                            if (entry.size > sizeLimit) throw IOException("File dalam bundle terlalu besar.")
                            if (entry.comment == "AFFT_SYMLINK") {
                                val targetText = input.readBytes().decodeToString()
                                if (targetText.isBlank() || targetText.contains("..")) {
                                    throw IOException("Symlink dalam bundle tidak aman.")
                                }
                                Files.createSymbolicLink(target.toPath(), java.nio.file.Paths.get(targetText))
                            } else {
                                target.outputStream().buffered().use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        totalBytes += count
                                        if (totalBytes > 20L * 1024 * 1024 * 1024) {
                                            throw IOException("Ukuran bundle tidak aman.")
                                        }
                                        output.write(buffer, 0, count)
                                    }
                                }
                            }
                        }
                        input.closeEntry()
                    }
                }

                val workspace = getFilesystemWorkspaceDir()
                val contents = File(staging, "contents")
                val roundTrip = File(staging, "roundtrip")
                if (!contents.isDirectory || !roundTrip.isDirectory) {
                    throw IOException("Bundle bukan workspace filesystem AFFT yang lengkap.")
                }
                val importedNames = contents.listFiles()
                    ?.filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
                    ?.map { it.name } ?: emptyList()
                if (importedNames.isEmpty()) throw IOException("Bundle tidak memuat workspace filesystem.")

                importedNames.forEach { name ->
                    val manifest = FilesystemRoundTrip.load(staging, name)
                    val marker = File(staging, "fs_config/$name.required")
                    val config = File(staging, "fs_config/$name.txt")
                    if (manifest == null || marker.isFile.not() ||
                        marker.readText().trim().let { it != "complete" && it != "unavailable" } ||
                        (marker.readText().trim() == "complete" &&
                            (!config.isFile || config.length() <= 0L))
                    ) {
                        throw IOException("Manifest atau metadata workspace '$name' tidak lengkap.")
                    }

                    val destinationContents = File(workspace, "contents/$name")
                    val destinationManifest = File(workspace, "roundtrip")
                    val destinationFsConfig = File(workspace, "fs_config")
                    deleteTreeNoFollow(destinationContents)
                    copyImportedTree(File(staging, "contents/$name"), destinationContents)
                    copyImportedFile(marker, File(destinationFsConfig, marker.name))
                    if (config.isFile) copyImportedFile(config, File(destinationFsConfig, config.name))
                    val fileContexts = File(staging, "file_contexts/$name.txt")
                    if (fileContexts.isFile) copyImportedFile(fileContexts, File(File(workspace, "file_contexts").apply { mkdirs() }, fileContexts.name))
                    val fsOptions = File(staging, "fs_options/$name.txt")
                    if (fsOptions.isFile) copyImportedFile(fsOptions, File(File(workspace, "fs_options").apply { mkdirs() }, fsOptions.name))
                    val manifestFile = File(staging, "roundtrip/$name.properties")
                    if (!manifestFile.isFile) throw IOException("Manifest '$name' tidak ditemukan.")
                    copyImportedFile(manifestFile, File(destinationManifest.apply { mkdirs() }, manifestFile.name))
                }
                OperationResult(
                    true,
                    "Import Filesystem Workspace",
                    "Bundle workspace berhasil diimpor: ${importedNames.joinToString()}",
                    workspace.absolutePath,
                )
            } catch (e: Exception) {
                failResult("Import Filesystem Workspace", "Bundle ditolak: ${e.message}")
            } finally {
                deleteTreeNoFollow(staging)
            }
        }

    suspend fun exportSelectedToDownloads(selectedFolders: List<String>): OperationResult {
        return withContext(Dispatchers.IO) {
            _isRunning.value = true
            clearLogs()
            addLog("=== Export Selected to Downloads ===")
            var result: OperationResult = OperationResult(true, "Export Selected", "")
            try {
                updateProgress("Mengekspor folder terpilih ke Downloads/AFFT/...")
                val tempDir = getTempDir()
                if (!tempDir.exists()) {
                    return@withContext failResult("Export Selected", "Folder temp belum ada")
                }

                var copiedCount = 0
                var failedCount = 0
                for (subdir in selectedFolders) {
                    when (subdir) {
                        "input" -> {
                            val inputDir = getInputDir()
                            if (inputDir.exists()) {
                                val inputFiles = inputDir.listFiles()
                                if (!inputFiles.isNullOrEmpty()) {
                                    if (exportDirectoryToDownloads(inputDir, "input")) {
                                        copiedCount++
                                    } else {
                                        failedCount++
                                    }
                                } else {
                                    addLog("  [INFO] input/ is empty, skipping")
                                }
                            }
                        }
                        "contents" -> {
                            val contents = getFilesystemWorkspaceDir()
                            val entries =
                                contents.listFiles()
                                    ?: throw IOException("Workspace filesystem tidak dapat dibaca")
                            if (entries.isEmpty()) {
                                addLog("  [INFO] contents/ is empty, skipping")
                            } else if (exportDirectoryToDownloads(contents, "filesystem")) {
                                copiedCount++
                            } else {
                                failedCount++
                            }
                        }
                        else -> {
                            if (subdir !in setOf("payload", "img", "repacked", "boot_out")) {
                                addLog("[WARN] Folder ekspor tidak dikenal: $subdir; sumber tetap dipertahankan")
                                failedCount++
                                continue
                            }
                            val src = File(tempDir, subdir)
                            if (src.exists() && src.isDirectory) {
                                val files = src.listFiles()
                                if (!files.isNullOrEmpty()) {
                                    if (exportDirectoryToDownloads(src, subdir)) {
                                        copiedCount++
                                    } else {
                                        failedCount++
                                    }
                                } else {
                                    addLog("  [INFO] $subdir/ is empty, skipping")
                                }
                            } else {
                                addLog("  [INFO] $subdir/ does not exist, skipping")
                            }
                        }
                    }
                }

                if (failedCount > 0) {
                    result =
                        failResult(
                            "Export Selected",
                            "$failedCount folder gagal diekspor; $copiedCount berhasil. " +
                                "Sumber asli tetap dipertahankan; lihat konsol untuk detail.",
                        )
                    addLog("[ERROR] ${result.message}")
                } else if (copiedCount > 0) {
                    addLog("[OK] $copiedCount folder(s) diekspor ke Downloads/AFFT/")
                    updateProgress("Ekspor selesai! $copiedCount folder(s) exported")
                    result =
                        OperationResult(
                            true,
                            "Export Selected",
                            "Diekspor ke Downloads/AFFT/ ($copiedCount folders)",
                            "/storage/emulated/0/Download/AFFT",
                        )
                } else {
                    addLog("[INFO] Tidak ada data untuk diekspor")
                    updateProgress("Tidak ada data untuk diekspor")
                    result = OperationResult(true, "Export Selected", "Tidak ada data untuk diekspor")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                addLog("[ERROR] Export gagal: ${e.message}")
                result = failResult("Export Selected", e.message ?: "Unknown error")
            } finally {
                // Flush remaining logs
                flushLogs()
                _isRunning.value = false
                ensureForegroundStopped()
            }
            result
        }
    }

    suspend fun copyResultToDownload(
        resultPath: String,
        destName: String,
    ): Boolean {
        return try {
            val sourceFile = File(resultPath)
            if (!sourceFile.exists()) {
                if (logManager.debugMode) addLog("[DEBUG] Source file not found: $resultPath")
                return false
            }
            storageManager.exportToDownloads(sourceFile, destName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            addLog("[ERROR] Copy failed: ${e.message}")
            false
        }
    }

    /**
     * List files in the input/ directory.
     */

    private suspend fun exportDirectoryToDownloads(
        srcDir: File,
        subdirName: String,
    ): Boolean {
        addLog("[INFO] Ekspor $subdirName sebagai salinan; sumber tetap disimpan")
        return storageManager.exportToDownloads(srcDir, subdirName)
    }

    suspend fun listInputFiles(): List<File> {
        val inputDir = getInputDir()
        if (!inputDir.exists()) return emptyList()
        return withContext(Dispatchers.IO) {
            inputDir.listFiles()?.sortedBy { it.name } ?: emptyList()
        }
    }

    /**
     * Get the most recently modified file from input/ directory.
     * Used to auto-select files after app restart.
     */
    suspend fun getLatestInputFile(): File? {
        val files = listInputFiles()
        return withContext(Dispatchers.IO) {
            files.maxByOrNull { it.lastModified() }
        }
    }
}
