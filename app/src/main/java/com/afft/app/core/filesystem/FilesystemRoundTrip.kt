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

package com.afft.app.core.filesystem

import com.afft.app.core.parser.FilesystemAnalyzer
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Properties

enum class RoundTripMetadataStatus {
    COMPLETE,
    UNAVAILABLE,
    INCOMPLETE,
}

data class FilesystemRoundTripManifest(
    val workspaceName: String,
    val sourceFormat: String,
    val sourceSize: Long,
    val blockSize: Long?,
    val uuid: String?,
    val volumeName: String?,
    val metadataStatus: RoundTripMetadataStatus,
    val fileContextsStatus: String,
    val symlinkCount: Long,
    val hardLinkCount: Long?,
    val unsupportedXattrStatus: String = "UNKNOWN",
    val fsOptionsStatus: String = "UNAVAILABLE",
) {
    fun canPreserveFormat(): Boolean =
        sourceFormat.uppercase() in setOf("EROFS", "EXT4", "F2FS")

    fun formatReport(output: File, outputFormat: String?): String =
        buildString {
            appendLine("AFFT Filesystem Round-Trip Report")
            appendLine("status=DIAGNOSTIC_ONLY")
            appendLine("workspace=$workspaceName")
            appendLine("source_format=$sourceFormat")
            appendLine("source_raw_image_size=$sourceSize")
            appendLine("source_block_size=${blockSize ?: "UNKNOWN"}")
            appendLine("source_uuid=${uuid ?: "UNKNOWN"}")
            appendLine("source_volume=${volumeName ?: "UNKNOWN"}")
            appendLine("uid_gid_mode_capture_status=$metadataStatus")
            appendLine("full_metadata_preservation=NOT_VERIFIED")
            appendLine("file_contexts_at_extraction=$fileContextsStatus")
            appendLine("fs_options_at_extraction=$fsOptionsStatus")
            appendLine("xattr_status=$unsupportedXattrStatus")
            appendLine("extracted_tree_symlink_count=$symlinkCount")
            appendLine("extracted_tree_hard_link_count=${hardLinkCount ?: "UNKNOWN"}")
            appendLine("source_hard_links=NOT_VERIFIED")
            appendLine("output=${output.absolutePath}")
            appendLine("output_format=${outputFormat ?: "UNKNOWN"}")
            appendLine("avb_status=NOT_PRESERVED_NOT_SIGNED_NOT_VERIFIED")
            appendLine("flash_status=PROHIBITED")
        }
}

data class FilesystemRoundTripValidation(
    val formatMatched: Boolean,
    val outputFormat: String?,
    val issues: List<String>,
)

object FilesystemRoundTrip {
    fun manifestDir(workspaceDir: File): File =
        File(workspaceDir, "roundtrip").apply { mkdirs() }

    fun manifestFile(workspaceDir: File, workspaceName: String): File =
        File(manifestDir(workspaceDir), "$workspaceName.properties")

    fun capture(
        workspaceDir: File,
        workspaceName: String,
        sourceFile: File,
        sourceFormat: String,
        sourceContentsDir: File,
        metadataStatus: RoundTripMetadataStatus,
        fileContextsStatus: String,
        fsOptionsStatus: String = "UNAVAILABLE",
    ): FilesystemRoundTripManifest {
        val analysis = FilesystemAnalyzer.analyze(sourceFile)
        val parsed = (analysis as? com.afft.app.core.parser.ParserResult.Success)?.data
        val inventory = inspectSource(sourceContentsDir)
        val manifest =
            FilesystemRoundTripManifest(
                workspaceName = workspaceName,
                sourceFormat = sourceFormat.uppercase(),
                sourceSize = sourceFile.length(),
                blockSize = parsed?.blockSize?.takeIf { it > 0L },
                uuid = parsed?.uuid,
                volumeName = parsed?.volumeName,
                metadataStatus = metadataStatus,
                fileContextsStatus = fileContextsStatus,
                symlinkCount = inventory.symlinks,
                hardLinkCount = inventory.hardLinks,
                fsOptionsStatus = fsOptionsStatus,
            )
        save(workspaceDir, manifest)
        return manifest
    }

    fun save(workspaceDir: File, manifest: FilesystemRoundTripManifest) {
        val properties =
            Properties().apply {
                setProperty("workspace", manifest.workspaceName)
                setProperty("source_format", manifest.sourceFormat)
                setProperty("source_size", manifest.sourceSize.toString())
                setProperty("source_block_size", manifest.blockSize?.toString() ?: "")
                setProperty("source_uuid", manifest.uuid ?: "")
                setProperty("source_volume", manifest.volumeName ?: "")
                setProperty("metadata_status", manifest.metadataStatus.name)
                setProperty("file_contexts_status", manifest.fileContextsStatus)
                setProperty("symlink_count", manifest.symlinkCount.toString())
                setProperty("hard_link_count", manifest.hardLinkCount?.toString() ?: "UNKNOWN")
                setProperty("xattr_status", manifest.unsupportedXattrStatus)
                setProperty("fs_options_status", manifest.fsOptionsStatus)
            }
        manifestFile(workspaceDir, manifest.workspaceName).outputStream().use {
            properties.store(it, "AFFT diagnostic round-trip manifest")
        }
    }

    fun load(workspaceDir: File, workspaceName: String): FilesystemRoundTripManifest? {
        val file = manifestFile(workspaceDir, workspaceName)
        if (!file.isFile) return null
        return file.inputStream().use {
            val properties = Properties()
            properties.load(it)
            val metadataStatus =
                try {
                    RoundTripMetadataStatus.valueOf(properties.getProperty("metadata_status", "INCOMPLETE"))
                } catch (_: IllegalArgumentException) {
                    RoundTripMetadataStatus.INCOMPLETE
                }
            FilesystemRoundTripManifest(
                workspaceName = properties.getProperty("workspace", workspaceName),
                sourceFormat = properties.getProperty("source_format", "UNKNOWN").uppercase(),
                sourceSize = properties.getProperty("source_size", "0").toLongOrNull() ?: 0L,
                blockSize = properties.getProperty("source_block_size").takeIf { !it.isNullOrBlank() }?.toLongOrNull(),
                uuid = properties.getProperty("source_uuid").takeIf { !it.isNullOrBlank() },
                volumeName = properties.getProperty("source_volume").takeIf { !it.isNullOrBlank() },
                metadataStatus = metadataStatus,
                fileContextsStatus = properties.getProperty("file_contexts_status", "UNAVAILABLE"),
                symlinkCount = properties.getProperty("symlink_count", "0").toLongOrNull() ?: 0L,
                hardLinkCount = properties.getProperty("hard_link_count")?.toLongOrNull(),
                unsupportedXattrStatus = properties.getProperty("xattr_status", "UNKNOWN"),
                fsOptionsStatus = properties.getProperty("fs_options_status", "UNAVAILABLE"),
            )
        }
    }

    fun validateOutput(output: File, manifest: FilesystemRoundTripManifest): FilesystemRoundTripValidation {
        val issues = mutableListOf<String>()
        val analysis = FilesystemAnalyzer.analyze(output)
        val parsed = (analysis as? com.afft.app.core.parser.ParserResult.Success)?.data
        val outputFormat = parsed?.fsType?.uppercase()
        val formatMatched = parsed?.known == true && parsed.blockSize > 0L && outputFormat == manifest.sourceFormat
        if (!formatMatched) {
            issues.add(
                "Superblock output ${outputFormat ?: "UNKNOWN"} tidak valid atau tidak sama dengan format sumber ${manifest.sourceFormat}",
            )
        }
        if (manifest.metadataStatus != RoundTripMetadataStatus.COMPLETE) {
            issues.add("Metadata UID/GID/mode tidak lengkap")
        }
        if (manifest.fileContextsStatus != "AVAILABLE") {
            issues.add("file_contexts tidak tersedia")
        }
        if (manifest.fsOptionsStatus != "AVAILABLE") {
            issues.add("fs_options tidak tersedia")
        }
        if (manifest.symlinkCount > 0L) {
            issues.add("Workspace memiliki ${manifest.symlinkCount} symlink")
        }
        if (manifest.hardLinkCount != null && manifest.hardLinkCount > 0L) {
            issues.add("Workspace memiliki ${manifest.hardLinkCount} hard link")
        }
        issues.add("Metadata lengkap dan hard link pada image sumber belum diverifikasi")
        if (parsed?.blockSize != null && manifest.blockSize != null && parsed.blockSize != manifest.blockSize) {
            issues.add("Block size output ${parsed.blockSize} berbeda dengan sumber ${manifest.blockSize}")
        }
        return FilesystemRoundTripValidation(formatMatched, outputFormat, issues)
    }

    fun writeReport(
        output: File,
        manifest: FilesystemRoundTripManifest,
        validation: FilesystemRoundTripValidation,
        additionalWarnings: List<String> = emptyList(),
    ) {
        val report = File(output.parentFile, "${output.name}.roundtrip-report.txt")
        report.writeText(
            buildString {
                append(manifest.formatReport(output, validation.outputFormat))
                appendLine("format_matched=${validation.formatMatched}")
                val issues = validation.issues + additionalWarnings
                appendLine("validation_issues=${issues.size}")
                issues.forEach { appendLine("issue=$it") }
            },
        )
    }

    private data class SourceInventory(
        val symlinks: Long,
        val hardLinks: Long?,
    )

    private fun inspectSource(root: File): SourceInventory {
        if (!root.isDirectory) return SourceInventory(0L, 0L)
        var symlinks = 0L
        var hardLinks: Long? = 0L
        Files.walk(root.toPath()).use { paths ->
            paths.forEach { path ->
                if (Files.isSymbolicLink(path)) {
                    symlinks++
                } else {
                    val attrs =
                        Files.readAttributes(
                            path,
                            BasicFileAttributes::class.java,
                            LinkOption.NOFOLLOW_LINKS,
                        )
                    if (attrs.isRegularFile) {
                        val nlink =
                            try {
                                Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as Number
                            } catch (_: UnsupportedOperationException) {
                                null
                            } catch (_: IllegalArgumentException) {
                                null
                            }
                        if (nlink == null) {
                            hardLinks = null
                        } else if (nlink.toLong() > 1L) {
                            hardLinks = hardLinks?.plus(1L)
                        }
                    }
                }
            }
        }
        return SourceInventory(symlinks, hardLinks)
    }
}
