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

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.security.MessageDigest

/**
 * Replaces existing regular workspace files only. Backups are outside image contents
 * and retain host filesystem attributes where the filesystem supports them.
 */
internal class WorkspaceFileReplacement(
    private val contentsRoot: () -> File,
    private val backupsRoot: () -> File,
) {
    fun replace(file: File, input: InputStream, checkCancelled: () -> Unit = {}) {
        replace(file, input, null, checkCancelled)
    }

    private fun replace(file: File, input: InputStream, expectedDigest: String?, checkCancelled: () -> Unit) {
        val path = checkedFile(file)
        val original = saveBackup(path, checkCancelled)
        replaceWithBackup(path, input, original, expectedDigest, checkCancelled)
    }

    fun backup(file: File, checkCancelled: () -> Unit = {}) {
        saveBackup(checkedFile(file), checkCancelled)
    }

    private fun saveBackup(path: Path, checkCancelled: () -> Unit): Snapshot {
        val root = contentsRoot().absoluteFile.toPath().normalize()
        val relative = root.relativize(path).toString()
        val original = snapshot(path, checkCancelled)
        val backupRoot = backupsRoot().toPath()
        Files.createDirectories(backupRoot)
        if (Files.isSymbolicLink(backupRoot)) throw IOException("Direktori backup tidak valid")
        val bucketName = digest(relative.toByteArray(Charsets.UTF_8))
        val bucket = backupRoot.resolve(bucketName)
        Files.createDirectories(bucket)
        if (Files.isSymbolicLink(bucket)) throw IOException("Direktori backup tidak valid")
        val version = allocateVersion(bucket)
        var completed = false
        try {
            val saved = version.resolve("file")
            Files.copy(path, saved, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS)
            verifyAttributes(path, saved)
            if (snapshot(saved, checkCancelled).digest != original.digest) {
                throw IOException("Backup tidak cocok dengan file sumber")
            }
            verifyOriginal(path, original, checkCancelled)
            Files.write(version.resolve("path"), relative.toByteArray(Charsets.UTF_8), StandardOpenOption.CREATE_NEW)
            Files.write(version.resolve("sha256"), original.digest.toByteArray(Charsets.US_ASCII), StandardOpenOption.CREATE_NEW)
            Files.createFile(version.resolve("complete"))
            completed = true
            return original
        } finally {
            if (!completed) {
                Files.deleteIfExists(version.resolve("complete"))
                Files.deleteIfExists(version.resolve("sha256"))
                Files.deleteIfExists(version.resolve("path"))
                Files.deleteIfExists(version.resolve("file"))
                Files.deleteIfExists(version)
            }
        }
    }

    fun restoreLatest(file: File, checkCancelled: () -> Unit = {}) {
        val path = checkedFile(file)
        val root = contentsRoot().absoluteFile.toPath().normalize()
        val relative = root.relativize(path).toString()
        val bucket = backupsRoot().toPath().resolve(digest(relative.toByteArray(Charsets.UTF_8)))
        if (!Files.isDirectory(bucket, LinkOption.NOFOLLOW_LINKS)) throw IOException("Backup file tidak ditemukan")
        val backup = Files.list(bucket).use { versions ->
            versions
                .filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(it.resolve("complete"), LinkOption.NOFOLLOW_LINKS) }
                .filter { it.fileName.toString().matches(Regex("version-[0-9]{19}")) }
                .sorted(compareByDescending<Path> { it.fileName.toString() })
                .findFirst().orElse(null)
        } ?: throw IOException("Backup file tidak ditemukan")
        val pathRecord = backup.resolve("path")
        val hashRecord = backup.resolve("sha256")
        val saved = backup.resolve("file")
        if (!Files.isRegularFile(pathRecord, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(hashRecord, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(saved, LinkOption.NOFOLLOW_LINKS) ||
            Files.size(pathRecord) > 65536 || Files.size(hashRecord) != 64L ||
            String(Files.readAllBytes(pathRecord), Charsets.UTF_8) != relative
        ) throw IOException("Catatan backup tidak valid")
        val expected = String(Files.readAllBytes(hashRecord), Charsets.US_ASCII)
        if (snapshot(saved, checkCancelled).digest != expected) throw IOException("Isi backup berubah atau rusak")
        Files.newInputStream(saved, LinkOption.NOFOLLOW_LINKS).use { replace(file, it, expected, checkCancelled) }
    }

    private fun allocateVersion(bucket: Path): Path {
        var maximum = 0L
        Files.list(bucket).use { versions ->
            versions.forEach { path ->
                val name = path.fileName.toString()
                if (name.startsWith("version-")) {
                    val number = name.removePrefix("version-").toLongOrNull()
                    if (number != null && number > maximum) maximum = number
                }
            }
        }
        while (maximum < Long.MAX_VALUE) {
            maximum++
            val name = "version-" + maximum.toString().padStart(19, '0')
            try {
                return Files.createDirectory(bucket.resolve(name))
            } catch (_: FileAlreadyExistsException) {
                // Another backup reserved this version.
            }
        }
        throw IOException("Jumlah versi backup melebihi batas")
    }

    private fun replaceWithBackup(
        path: Path,
        input: InputStream,
        original: Snapshot,
        expectedDigest: String?,
        checkCancelled: () -> Unit,
    ) {
        val temporary = Files.createTempFile(path.parent, ".afft-replace-", ".tmp")
        try {
            Files.copy(path, temporary, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            val mode = unixValue(path, "mode").toInt()
            Files.setAttribute(temporary, "unix:mode", mode or 0x80, LinkOption.NOFOLLOW_LINKS)
            val inputDigest = expectedDigest?.let { MessageDigest.getInstance("SHA-256") }
            Files.newOutputStream(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkCancelled()
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    inputDigest?.update(buffer, 0, n)
                }
            }
            if (inputDigest != null && hex(inputDigest.digest()) != expectedDigest) {
                throw IOException("Isi backup berubah selama pemulihan")
            }
            Files.setAttribute(temporary, "unix:mode", mode, LinkOption.NOFOLLOW_LINKS)
            verifyAttributes(path, temporary)
            verifyOriginal(checkedFile(path.toFile()), original, checkCancelled)
            checkCancelled()
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                throw IOException("Penggantian atomik tidak didukung; file asli tidak diubah", e)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private data class Snapshot(
        val key: Any?,
        val size: Long,
        val modified: java.nio.file.attribute.FileTime,
        val mode: Long,
        val uid: Long,
        val gid: Long,
        val userAttributes: String?,
        val digest: String,
    )

    private fun snapshot(path: Path, checkCancelled: () -> Unit): Snapshot {
        val before = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!before.isRegularFile) throw IOException("Bukan file biasa: $path")
        val hash = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkCancelled()
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        val after = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (before.fileKey() != after.fileKey() || before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime()) {
            throw IOException("File berubah selama dibaca")
        }
        return Snapshot(
            before.fileKey(),
            before.size(),
            before.lastModifiedTime(),
            unixValue(path, "mode"),
            unixValue(path, "uid"),
            unixValue(path, "gid"),
            userAttributesDigest(path),
            hex(hash.digest()),
        )
    }

    private fun verifyOriginal(path: Path, original: Snapshot, checkCancelled: () -> Unit) {
        if (unixValue(path, "nlink") != 1L || snapshot(path, checkCancelled) != original) {
            throw IOException("File berubah sejak operasi dimulai; penggantian dibatalkan")
        }
    }

    private fun checkedFile(file: File): Path {
        val root = contentsRoot().absoluteFile.toPath().normalize()
        val path = file.absoluteFile.toPath().normalize()
        if (path == root || !path.startsWith(root)) throw IOException("File di luar workspace filesystem")
        var current = root
        if (Files.isSymbolicLink(current)) throw IOException("Root workspace adalah symlink")
        for (part in root.relativize(path)) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) throw IOException("Symlink tidak didukung: $current")
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("Bukan file biasa")
        if (unixValue(path, "nlink") != 1L) throw IOException("File memiliki hard link")
        return path
    }

    private fun unixValue(path: Path, attribute: String): Long =
        (Files.getAttribute(path, "unix:$attribute", LinkOption.NOFOLLOW_LINKS) as Number).toLong()

    private fun userAttributesDigest(path: Path): String? {
        val view = Files.getFileAttributeView(path, UserDefinedFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            ?: return null
        val hash = MessageDigest.getInstance("SHA-256")
        for (name in view.list().sorted()) {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val size = view.size(name)
            if (size > 16 * 1024 * 1024) throw IOException("Atribut tambahan terlalu besar")
            val value = ByteBuffer.allocate(size)
            view.read(name, value)
            hash.update(ByteBuffer.allocate(4).putInt(nameBytes.size).array())
            hash.update(nameBytes)
            hash.update(ByteBuffer.allocate(4).putInt(size).array())
            hash.update(value.array())
        }
        return hex(hash.digest())
    }

    private fun verifyAttributes(source: Path, destination: Path) {
        val first = Files.readAttributes(source, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val second = Files.readAttributes(destination, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (first.owner() != second.owner() || first.group() != second.group() ||
            first.permissions() != second.permissions() || unixValue(source, "mode") != unixValue(destination, "mode")
        ) throw IOException("Izin, pemilik, atau mode tidak dapat dipertahankan")
        val a = Files.getFileAttributeView(source, UserDefinedFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        val b = Files.getFileAttributeView(destination, UserDefinedFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        if (a != null) {
            if (b == null || a.list().sorted() != b.list().sorted()) throw IOException("Atribut tambahan tidak dapat dipertahankan")
            for (name in a.list()) {
                val original = ByteBuffer.allocate(a.size(name))
                val copy = ByteBuffer.allocate(b.size(name))
                a.read(name, original)
                b.read(name, copy)
                if (!original.array().contentEquals(copy.array())) throw IOException("Atribut tambahan $name tidak cocok")
            }
        }
    }

    private fun digest(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
