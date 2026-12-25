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

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile

/**
 * Archive staging only. Callers must validate associated metadata and publish
 * into a new workspace without replacing an existing one.
 */
object FilesystemBundle {
    private const val MAX_ENTRIES = 200_000
    private const val MAX_METADATA_BYTES = 16 * 1024 * 1024
    private const val MAX_LINK_BYTES = 4096
    private const val MAX_CENTRAL_BYTES = 64L * 1024 * 1024
    private const val VERSION = "AFFT_FILESYSTEM_BUNDLE_1\n"

    fun write(
        contents: File,
        metadata: Map<String, File>,
        output: File,
        checkCancelled: () -> Unit = {},
    ) {
        val root = contents.toPath()
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw IOException("Root workspace tidak valid")
        val before = snapshot(root, checkCancelled)
        val linkRecords = mutableListOf<Pair<String, String>>()
        var count = 0
        ZipOutputStream(Files.newOutputStream(output.toPath(), StandardOpenOption.CREATE_NEW)).use { zip ->
            fun add(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            add("bundle/version", VERSION.toByteArray(Charsets.UTF_8))
            for ((name, source) in metadata) {
                if (name !in setOf("manifest", "marker", "fs_config", "file_contexts", "fs_options")) {
                    throw IOException("Nama metadata bundle tidak dikenal")
                }
                if (!Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS) || source.length() > MAX_METADATA_BYTES) {
                    throw IOException("Metadata $name tidak valid atau terlalu besar")
                }
                val bytes = Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS).use {
                    readLimited(it, MAX_METADATA_BYTES)
                }
                add("metadata/$name", bytes)
            }
            Files.walk(root).use { paths ->
                paths.forEach { path ->
                    checkCancelled()
                    if (path == root) return@forEach
                    if (++count > MAX_ENTRIES) throw IOException("Terlalu banyak entri workspace")
                    val relative = root.relativize(path).toString().replace(File.separatorChar, '/')
                    safeRelative(relative)
                    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    when {
                        attrs.isSymbolicLink -> {
                            val target = Files.readSymbolicLink(path).toString()
                            if (target.toByteArray(Charsets.UTF_8).size > MAX_LINK_BYTES) throw IOException("Target symlink terlalu panjang")
                            linkRecords.add(relative to target)
                        }
                        attrs.isDirectory -> {
                            zip.putNextEntry(ZipEntry("contents/$relative/"))
                            zip.closeEntry()
                        }
                        attrs.isRegularFile -> {
                            val links = try {
                                (Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as Number).toLong()
                            } catch (e: UnsupportedOperationException) {
                                throw IOException("Tidak dapat memeriksa hard link", e)
                            } catch (e: IllegalArgumentException) {
                                throw IOException("Tidak dapat memeriksa hard link", e)
                            }
                            if (links != 1L) throw IOException("Workspace memiliki hard link yang belum didukung: $relative")
                            zip.putNextEntry(ZipEntry("contents/$relative"))
                            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    checkCancelled()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    zip.write(buffer, 0, n)
                                }
                            }
                            zip.closeEntry()
                            val after = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                            if (!after.isRegularFile || attrs.size() != after.size() ||
                                attrs.lastModifiedTime() != after.lastModifiedTime() || attrs.fileKey() != after.fileKey()
                            ) throw IOException("File berubah selama ekspor: $relative")
                        }
                        else -> throw IOException("Tipe file tidak didukung: $relative")
                    }
                }
                if (before != snapshot(root, checkCancelled)) {
                    throw IOException("Workspace berubah selama ekspor")
                }
            }
            for ((path, target) in linkRecords) {
                val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray(Charsets.UTF_8))
                add("links/$encoded", target.toByteArray(Charsets.UTF_8))
            }
            add("bundle/links.sha256", linkDigest(linkRecords).toByteArray(Charsets.US_ASCII))
            add("bundle/metadata-index", metadataIndex(metadata.keys).toByteArray(Charsets.US_ASCII))
        }
        checkCentralBudget(output)
    }

    fun extract(
        archive: File,
        staging: File,
        checkCancelled: () -> Unit = {},
    ) {
        val root = staging.toPath().toAbsolutePath().normalize()
        val contents = root.resolve("contents")
        Files.createDirectory(contents)
        val centralEntries = readCentralEntries(archive, checkCancelled)
        val links = mutableListOf<Pair<String, String>>()
        val metadataNames = mutableSetOf<String>()
        var linkIndex: String? = null
        var expectedMetadataIndex: String? = null
        val names = mutableSetOf<String>()
        var count = 0
        var versionSeen = false
        ZipInputStream(Files.newInputStream(archive.toPath(), LinkOption.NOFOLLOW_LINKS)).use { zip ->
            while (true) {
                checkCancelled()
                val entry = zip.nextEntry ?: break
                if (++count > MAX_ENTRIES) throw IOException("Terlalu banyak entri bundle")
                val raw = entry.name
                val central = centralEntries.remove(raw) ?: throw IOException("Entri lokal tidak ada di direktori ZIP")
                if (entry.isDirectory != central.directory || entry.method != central.method) {
                    throw IOException("Metadata entri ZIP tidak konsisten")
                }
                val relative = raw.removeSuffix("/")
                safeRelative(relative)
                if (!names.add(relative)) throw IOException("Entri duplikat: $relative")
                when {
                    relative == "bundle" || relative == "metadata" || relative == "links" || relative == "contents" -> {
                        if (!entry.isDirectory) throw IOException("Direktori bundle tidak valid")
                    }
                    relative == "bundle/version" && !entry.isDirectory -> {
                        if (readLimited(zip, 256).toString(Charsets.UTF_8) != VERSION) throw IOException("Versi bundle tidak didukung")
                        versionSeen = true
                    }
                    relative == "bundle/links.sha256" && !entry.isDirectory -> {
                        linkIndex = readLimited(zip, 64).toString(Charsets.US_ASCII)
                    }
                    relative == "bundle/metadata-index" && !entry.isDirectory -> {
                        expectedMetadataIndex = readLimited(zip, 256).toString(Charsets.US_ASCII)
                    }
                    relative.startsWith("metadata/") && !entry.isDirectory -> {
                        val name = relative.removePrefix("metadata/")
                        if (name !in setOf("manifest", "marker", "fs_config", "file_contexts", "fs_options")) {
                            throw IOException("Metadata bundle tidak dikenal")
                        }
                        val dir = root.resolve("metadata")
                        Files.createDirectories(dir)
                        Files.write(dir.resolve(name), readLimited(zip, MAX_METADATA_BYTES), StandardOpenOption.CREATE_NEW)
                        metadataNames.add(name)
                    }
                    relative.startsWith("links/") && !entry.isDirectory -> {
                        val encoded = relative.removePrefix("links/")
                        val decoded = try {
                            String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
                        } catch (e: IllegalArgumentException) {
                            throw IOException("Path symlink tidak valid", e)
                        }
                        safeRelative(decoded)
                        val target = readLimited(zip, MAX_LINK_BYTES).toString(Charsets.UTF_8)
                        if (target.isEmpty() || target.contains('\u0000')) throw IOException("Target symlink tidak valid")
                        links.add(decoded to target)
                    }
                    relative.startsWith("contents/") -> {
                        val item = relative.removePrefix("contents/")
                        safeRelative(item)
                        val target = contents.resolve(item).normalize()
                        if (!target.startsWith(contents)) throw IOException("Path keluar dari workspace")
                        if (entry.isDirectory) {
                            Files.createDirectories(target)
                        } else {
                            Files.createDirectories(target.parent)
                            Files.newOutputStream(target, StandardOpenOption.CREATE_NEW).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    checkCancelled()
                                    val n = zip.read(buffer)
                                    if (n < 0) break
                                    if (staging.usableSpace < n + 1024L * 1024) throw IOException("Ruang impor tidak cukup")
                                    output.write(buffer, 0, n)
                                }
                            }
                        }
                    }
                    else -> throw IOException("Entri bundle tidak dikenal: $relative")
                }
                zip.closeEntry()
                if (entry.size != central.size || entry.crc != central.crc) {
                    throw IOException("Ukuran atau CRC entri ZIP tidak konsisten")
                }
            }
        }
        if (centralEntries.isNotEmpty()) throw IOException("Entri direktori ZIP tidak ditemukan dalam arsip")
        if (!versionSeen) throw IOException("Versi bundle tidak ditemukan")
        if (linkIndex != linkDigest(links)) throw IOException("Catatan symlink hilang atau berubah")
        if (expectedMetadataIndex != metadataIndex(metadataNames)) throw IOException("Daftar metadata bundle tidak cocok")
        for ((relativePath, target) in links) {
            checkCancelled()
            val path = contents.resolve(relativePath)
            if (!path.normalize().startsWith(contents)) throw IOException("Path symlink keluar dari workspace")
            var parent = path.parent
            while (parent != contents) {
                if (parent == null || Files.isSymbolicLink(parent)) throw IOException("Induk symlink tidak valid")
                parent = parent.parent
            }
            if (!Files.isDirectory(path.parent, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Direktori induk symlink hilang; impor dibatalkan")
            }
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("Symlink bertabrakan dengan file")
            Files.createSymbolicLink(path, java.nio.file.Paths.get(target))
        }
    }

    private fun metadataIndex(names: Collection<String>): String =
        names.sorted().joinToString(separator = "\n", postfix = "\n")

    private fun linkDigest(links: List<Pair<String, String>>): String {
        val hash = MessageDigest.getInstance("SHA-256")
        for ((name, target) in links.sortedBy { it.first }) {
            for (value in listOf(name, target)) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                hash.update(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(bytes.size).array())
                hash.update(bytes)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private data class CentralEntry(
        val directory: Boolean,
        val method: Int,
        val size: Long,
        val crc: Long,
    )

    private fun readCentralEntries(archive: File, checkCancelled: () -> Unit): MutableMap<String, CentralEntry> {
        val entries = mutableMapOf<String, CentralEntry>()
        checkCentralBudget(archive)
        ZipFile.builder().setFile(archive).get().use { zip ->
            val all = zip.entries
            while (all.hasMoreElements()) {
                checkCancelled()
                if (entries.size >= MAX_ENTRIES) throw IOException("Terlalu banyak entri bundle")
                val entry = all.nextElement()
                val name = entry.name
                safeRelative(name.removeSuffix("/"))
                if (entry.platform != ZipArchiveEntry.PLATFORM_UNIX && entry.platform != ZipArchiveEntry.PLATFORM_FAT) {
                    throw IOException("Platform entri ZIP tidak didukung")
                }
                val type = entry.unixMode and 0xf000
                if (entry.isUnixSymlink || (type != 0 && type != 0x8000 && type != 0x4000) ||
                    (entry.platform == ZipArchiveEntry.PLATFORM_FAT && (entry.externalAttributes and 0x400L) != 0L)
                ) throw IOException("Symlink atau file khusus dalam ZIP tidak didukung; gunakan catatan links")
                if (!zip.canReadEntryData(entry) || entry.size < 0 || entry.crc < 0 ||
                    (entry.isDirectory && entry.size != 0L)
                ) throw IOException("Metode atau ukuran entri ZIP tidak didukung")
                if (entries.put(name, CentralEntry(entry.isDirectory, entry.method, entry.size, entry.crc)) != null) {
                    throw IOException("Entri ZIP duplikat: $name")
                }
            }
        }
        return entries
    }

    private fun checkCentralBudget(archive: File) {
        if (!Files.isRegularFile(archive.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("Bundle bukan file biasa")
        RandomAccessFile(archive, "r").use { file ->
            val length = file.length()
            val tailSize = minOf(length, 65557L).toInt()
            if (tailSize < 22) throw IOException("Direktori ZIP tidak ditemukan")
            val tail = ByteArray(tailSize)
            file.seek(length - tailSize)
            file.readFully(tail)
            val buffer = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
            var position = tailSize - 22
            while (position >= 0) {
                if (buffer.getInt(position) == 0x06054b50 &&
                    position + 22 + (buffer.getShort(position + 20).toInt() and 0xffff) == tailSize
                ) break
                position--
            }
            if (position < 0) throw IOException("Direktori ZIP tidak ditemukan")
            val eocdOffset = length - tailSize + position
            val disk = buffer.getShort(position + 4).toInt() and 0xffff
            val startDisk = buffer.getShort(position + 6).toInt() and 0xffff
            var diskEntries = (buffer.getShort(position + 8).toInt() and 0xffff).toLong()
            var entries = (buffer.getShort(position + 10).toInt() and 0xffff).toLong()
            var centralSize = buffer.getInt(position + 12).toLong() and 0xffffffffL
            var centralOffset = buffer.getInt(position + 16).toLong() and 0xffffffffL
            if (disk != 0 || startDisk != 0) throw IOException("ZIP multi-disk tidak didukung")
            var endLimit = eocdOffset
            val needsZip64 = diskEntries == 0xffffL || entries == 0xffffL ||
                centralSize == 0xffffffffL || centralOffset == 0xffffffffL
            val locator = ByteArray(20)
            if (eocdOffset >= 20) {
                file.seek(eocdOffset - 20)
                file.readFully(locator)
            }
            val loc = ByteBuffer.wrap(locator).order(ByteOrder.LITTLE_ENDIAN)
            val hasZip64 = eocdOffset >= 20 && loc.getInt(0) == 0x07064b50
            if (needsZip64 && !hasZip64) throw IOException("Locator ZIP64 tidak ditemukan")
            if (hasZip64) {
                val oldDiskEntries = diskEntries
                val oldEntries = entries
                val oldCentralSize = centralSize
                val oldCentralOffset = centralOffset
                val zip64Offset = loc.getLong(8)
                if (loc.getInt(4) != 0 || loc.getInt(16) != 1 ||
                    zip64Offset < 0 || zip64Offset > eocdOffset - 20 - 56
                ) throw IOException("Locator ZIP64 tidak valid")
                val record = ByteArray(56)
                file.seek(zip64Offset)
                file.readFully(record)
                val zip64 = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN)
                val recordSize = zip64.getLong(4)
                if (zip64.getInt(0) != 0x06064b50 || recordSize < 44 ||
                    recordSize > eocdOffset - 20 - zip64Offset - 12 ||
                    zip64.getInt(16) != 0 || zip64.getInt(20) != 0
                ) throw IOException("Header ZIP64 tidak valid")
                diskEntries = zip64.getLong(24)
                entries = zip64.getLong(32)
                centralSize = zip64.getLong(40)
                centralOffset = zip64.getLong(48)
                if ((oldDiskEntries != 0xffffL && oldDiskEntries != diskEntries) ||
                    (oldEntries != 0xffffL && oldEntries != entries) ||
                    (oldCentralSize != 0xffffffffL && oldCentralSize != centralSize) ||
                    (oldCentralOffset != 0xffffffffL && oldCentralOffset != centralOffset)
                ) throw IOException("Direktori ZIP dan ZIP64 tidak konsisten")
                endLimit = zip64Offset
            }
            if (entries < 0 || entries > MAX_ENTRIES || diskEntries != entries ||
                centralSize < 0 || centralSize > MAX_CENTRAL_BYTES || centralOffset < 0 ||
                centralOffset > endLimit || centralSize > endLimit - centralOffset
            ) throw IOException("Ukuran atau jumlah entri direktori ZIP tidak didukung")
            var cursor = centralOffset
            val centralEnd = centralOffset + centralSize
            val header = ByteArray(46)
            repeat(entries.toInt()) {
                if (centralEnd - cursor < header.size) throw IOException("Direktori ZIP terpotong")
                file.seek(cursor)
                file.readFully(header)
                val central = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                if (central.getInt(0) != 0x02014b50) throw IOException("Entri direktori ZIP tidak valid")
                val variableSize =
                    (central.getShort(28).toInt() and 0xffff) +
                        (central.getShort(30).toInt() and 0xffff) +
                        (central.getShort(32).toInt() and 0xffff)
                if (variableSize > centralEnd - cursor - header.size) throw IOException("Entri direktori ZIP terpotong")
                cursor += header.size + variableSize
            }
            if (cursor != centralEnd) throw IOException("Jumlah entri direktori ZIP tidak konsisten")
        }
    }

    private fun safeRelative(value: String) {
        if (value.isEmpty() || value.startsWith('/') || value.contains('\\') || value.contains('\u0000') ||
            value.split('/').any { it.isEmpty() || it == "." || it == ".." }
        ) throw IOException("Path bundle tidak aman: $value")
    }

    private data class EntrySnapshot(
        val type: String,
        val size: Long,
        val modified: java.nio.file.attribute.FileTime,
        val key: Any?,
        val linkTarget: String?,
    )

    private fun snapshot(root: Path, checkCancelled: () -> Unit): Map<String, EntrySnapshot> {
        val result = mutableMapOf<String, EntrySnapshot>()
        Files.walk(root).use { paths ->
            paths.forEach { path ->
                checkCancelled()
                if (path == root) return@forEach
                if (result.size >= MAX_ENTRIES) throw IOException("Terlalu banyak entri workspace")
                val relative = root.relativize(path).toString().replace(File.separatorChar, '/')
                safeRelative(relative)
                val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                val type = when {
                    attrs.isDirectory -> "directory"
                    attrs.isRegularFile -> "file"
                    attrs.isSymbolicLink -> "link"
                    else -> throw IOException("Tipe file tidak didukung: $relative")
                }
                result[relative] = EntrySnapshot(
                    type,
                    attrs.size(),
                    attrs.lastModifiedTime(),
                    attrs.fileKey(),
                    if (attrs.isSymbolicLink) Files.readSymbolicLink(path).toString() else null,
                )
            }
        }
        return result
    }

    private fun readLimited(input: java.io.InputStream, max: Int): ByteArray {
        val result = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (result.size() > max - n) throw IOException("Metadata bundle terlalu besar")
            result.write(buffer, 0, n)
        }
        return result.toByteArray()
    }
}
