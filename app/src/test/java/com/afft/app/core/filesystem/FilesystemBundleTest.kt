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

import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.Zip64Mode

class FilesystemBundleTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun preservesSymlinksWithoutFollowingThem() {
        val source = tmp.newFolder("contents")
        val external = tmp.newFile("outside").apply { writeText("outside") }
        source.resolve("file").writeText("content")
        Files.createSymbolicLink(source.resolve("link").toPath(), external.toPath())
        val metadata = tmp.newFile("manifest").apply { writeText("metadata") }
        val archive = tmp.root.resolve("bundle.zip")
        FilesystemBundle.write(source, mapOf("manifest" to metadata), archive)
        val staging = tmp.newFolder("staging")
        FilesystemBundle.extract(archive, staging)
        assertEquals("content", staging.resolve("contents/file").readText())
        assertEquals(external.toPath(), Files.readSymbolicLink(staging.resolve("contents/link").toPath()))
        assertEquals("outside", external.readText())
        assertEquals("metadata", staging.resolve("metadata/manifest").readText())
    }

    @Test
    fun acceptsEditedAddedDeletedAndRenamedFiles() {
        val archive = tmp.newFile("edited.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            fun add(name: String, data: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data.toByteArray())
                zip.closeEntry()
            }
            add("bundle/version", "AFFT_FILESYSTEM_BUNDLE_1\n")
            add("bundle/links.sha256", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
            add("bundle/metadata-index", "\n")
            add("contents/renamed", "edited")
            add("contents/new/file", "new")
        }
        val staging = tmp.newFolder("staging")
        FilesystemBundle.extract(archive, staging)
        assertEquals("edited", staging.resolve("contents/renamed").readText())
        assertEquals("new", staging.resolve("contents/new/file").readText())
    }

    @Test
    fun editedExportRestoresLinkAndPreservesMetadata() {
        val source = tmp.newFolder("contents")
        val dir = source.resolve("etc").apply { mkdir() }
        dir.resolve("old").writeText("before")
        dir.resolve("deleted").writeText("remove")
        Files.createSymbolicLink(dir.resolve("link").toPath(), java.nio.file.Paths.get("/system/bin"))
        val config = tmp.newFile("fs_config").apply { writeText("/ 0 0 0755") }
        val original = tmp.root.resolve("original.zip")
        val edited = tmp.root.resolve("edited.zip")
        FilesystemBundle.write(source, mapOf("fs_config" to config), original)
        ZipInputStream(original.inputStream()).use { input ->
            ZipOutputStream(edited.outputStream()).use { output ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    if (entry.name == "contents/etc/deleted") continue
                    val name = if (entry.name == "contents/etc/old") "contents/etc/renamed" else entry.name
                    output.putNextEntry(ZipEntry(name))
                    if (entry.name == "contents/etc/old") output.write("after".toByteArray())
                    else input.copyTo(output)
                    output.closeEntry()
                }
                output.putNextEntry(ZipEntry("contents/etc/new"))
                output.write("new".toByteArray())
                output.closeEntry()
            }
        }
        val destination = tmp.newFolder("stage")
        FilesystemBundle.extract(edited, destination)
        assertEquals("after", destination.resolve("contents/etc/renamed").readText())
        assertEquals("new", destination.resolve("contents/etc/new").readText())
        assertTrue(!destination.resolve("contents/etc/deleted").exists())
        assertEquals("/system/bin", Files.readSymbolicLink(destination.resolve("contents/etc/link").toPath()).toString())
        assertEquals("/ 0 0 0755", destination.resolve("metadata/fs_config").readText())
    }

    @Test
    fun rejectsTraversalAndHardLinks() {
        val archive = tmp.newFile("bad.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("contents/../../outside"))
            zip.write(1)
            zip.closeEntry()
        }
        assertThrows(IOException::class.java) { FilesystemBundle.extract(archive, tmp.newFolder("staging")) }
        val contents = tmp.newFolder("contents")
        val first = contents.resolve("first").apply { writeText("same inode") }
        Files.createLink(contents.resolve("second").toPath(), first.toPath())
        assertThrows(IOException::class.java) {
            FilesystemBundle.write(contents, emptyMap(), tmp.root.resolve("hardlink.zip"))
        }
        assertTrue(first.exists())
    }

    @Test
    fun rejectsLinkRecordsThatConflictWithExistingContents() {
        val source = tmp.newFolder("source")
        Files.createSymbolicLink(source.resolve("dir").toPath(), java.nio.file.Paths.get("/outside"))
        val original = tmp.root.resolve("original.zip")
        FilesystemBundle.write(source, emptyMap(), original)
        val archive = tmp.newFile("collision.zip")
        ZipInputStream(original.inputStream()).use { input ->
            ZipOutputStream(archive.outputStream()).use { output ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    output.putNextEntry(ZipEntry(entry.name))
                    input.copyTo(output)
                    output.closeEntry()
                }
                output.putNextEntry(ZipEntry("contents/dir/file"))
                output.write("safe".toByteArray())
                output.closeEntry()
            }
        }
        assertThrows(IOException::class.java) { FilesystemBundle.extract(archive, tmp.newFolder("stage")) }
    }

    @Test
    fun rejectsExternalUnixSymlinkInsteadOfImportingItAsRegularFile() {
        val archive = tmp.newFile("external-symlink.zip")
        ZipArchiveOutputStream(archive).use { zip ->
            val version = ZipArchiveEntry("bundle/version")
            zip.putArchiveEntry(version)
            zip.write("AFFT_FILESYSTEM_BUNDLE_1\n".toByteArray())
            zip.closeArchiveEntry()
            val link = ZipArchiveEntry("contents/link")
            link.unixMode = 0xa1ff
            zip.putArchiveEntry(link)
            zip.write("/system/bin".toByteArray())
            zip.closeArchiveEntry()
        }
        assertThrows(IOException::class.java) { FilesystemBundle.extract(archive, tmp.newFolder("stage")) }
    }

    @Test
    fun supportsZip64ArchivesAndRejectsOversizedCentralDirectoryClaims() {
        val archive = tmp.newFile("zip64.zip")
        ZipArchiveOutputStream(archive).use { zip ->
            zip.setUseZip64(Zip64Mode.Always)
            zip.putArchiveEntry(ZipArchiveEntry("bundle/version"))
            zip.write("AFFT_FILESYSTEM_BUNDLE_1\n".toByteArray())
            zip.closeArchiveEntry()
            zip.putArchiveEntry(ZipArchiveEntry("bundle/links.sha256"))
            zip.write("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855".toByteArray())
            zip.closeArchiveEntry()
            zip.putArchiveEntry(ZipArchiveEntry("bundle/metadata-index"))
            zip.write("\n".toByteArray())
            zip.closeArchiveEntry()
            zip.putArchiveEntry(ZipArchiveEntry("contents/file"))
            zip.write("data".toByteArray())
            zip.closeArchiveEntry()
        }
        val stage = tmp.newFolder("stage")
        FilesystemBundle.extract(archive, stage)
        assertEquals("data", stage.resolve("contents/file").readText())

        val malformed = tmp.newFile("oversized.zip")
        val bytes = archive.readBytes()
        val signature = byteArrayOf(0x50, 0x4b, 0x06, 0x06)
        val offset = bytes.indices.first { index ->
            index + signature.size <= bytes.size && signature.indices.all { bytes[index + it] == signature[it] }
        }
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(offset + 32, 200_001)
        malformed.writeBytes(bytes)
        assertThrows(IOException::class.java) { FilesystemBundle.extract(malformed, tmp.newFolder("bad-stage")) }
    }

    @Test
    fun rejectsWorkspaceChangesDuringExport() {
        val source = tmp.newFolder("changing")
        val file = source.resolve("file").apply { writeText("before") }
        val output = tmp.root.resolve("changing.zip")
        var changed = false
        assertThrows(IOException::class.java) {
            FilesystemBundle.write(source, emptyMap(), output) {
                if (!changed && output.exists()) {
                    file.writeText("modified after scan")
                    changed = true
                }
            }
        }
        assertTrue(changed)
    }

    @Test
    fun rejectsMissingSymlinkRecordsOrSidecars() {
        val source = tmp.newFolder("source")
        Files.createSymbolicLink(source.resolve("link").toPath(), java.nio.file.Paths.get("/system"))
        val config = tmp.newFile("config").apply { writeText("original metadata") }
        val original = tmp.root.resolve("original.zip")
        FilesystemBundle.write(source, mapOf("fs_config" to config), original)
        for ((removedPrefix, filename) in listOf(
            "links/" to "missing-link.zip",
            "metadata/fs_config" to "missing-config.zip",
            "bundle/links.sha256" to "missing-link-index.zip",
            "bundle/metadata-index" to "missing-metadata-index.zip",
        )) {
            val edited = tmp.root.resolve(filename)
            ZipInputStream(original.inputStream()).use { input ->
                ZipOutputStream(edited.outputStream()).use { output ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        if (entry.name.startsWith(removedPrefix)) continue
                        output.putNextEntry(ZipEntry(entry.name))
                        input.copyTo(output)
                        output.closeEntry()
                    }
                }
            }
            assertThrows(IOException::class.java) {
                FilesystemBundle.extract(edited, tmp.newFolder("stage-$filename"))
            }
        }
    }
}
