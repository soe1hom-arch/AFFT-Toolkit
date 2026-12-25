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

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceFileReplacementTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun replacesBinaryAndRestoresOriginalWithModePreserved() {
        val root = tmp.newFolder("contents")
        val backups = tmp.newFolder("backups")
        val file = root.resolve("vendor/lib/libexample.so").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(0, 1, 2, -1))
        }
        val permissions = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ)
        Files.setPosixFilePermissions(file.toPath(), permissions)
        val manager = WorkspaceFileReplacement({ root }, { backups })
        manager.replace(file, byteArrayOf(9, 0, 8).inputStream())
        assertArrayEquals(byteArrayOf(9, 0, 8), file.readBytes())
        assertEquals(permissions, Files.getPosixFilePermissions(file.toPath()))
        manager.restoreLatest(file)
        assertArrayEquals(byteArrayOf(0, 1, 2, -1), file.readBytes())
        assertEquals(permissions, Files.getPosixFilePermissions(file.toPath()))
        manager.restoreLatest(file)
        assertArrayEquals(byteArrayOf(9, 0, 8), file.readBytes())
    }

    @Test
    fun readFailureLeavesOriginalUntouched() {
        val root = tmp.newFolder("contents")
        val backups = tmp.newFolder("backups")
        val file = root.resolve("file").apply { writeText("original") }
        val manager = WorkspaceFileReplacement({ root }, { backups })
        val input = object : InputStream() {
            override fun read(): Int = throw IOException("source read failure")
        }
        assertThrows(IOException::class.java) { manager.replace(file, input) }
        assertEquals("original", file.readText())
    }

    @Test
    fun refusesChangedFileAndDoesNotOverwriteIt() {
        val root = tmp.newFolder("contents")
        val backups = tmp.newFolder("backups")
        val file = root.resolve("file").apply { writeText("original") }
        val manager = WorkspaceFileReplacement({ root }, { backups })
        val input = object : InputStream() {
            private var changed = false
            override fun read(): Int {
                if (!changed) {
                    file.writeText("other change")
                    changed = true
                }
                return -1
            }
        }
        assertThrows(IOException::class.java) { manager.replace(file, input) }
        assertEquals("other change", file.readText())
    }

    @Test
    fun refusesMetadataChangesDuringReplacement() {
        val root = tmp.newFolder("contents")
        val backups = tmp.newFolder("backups")
        val file = root.resolve("file").apply { writeText("original") }
        val manager = WorkspaceFileReplacement({ root }, { backups })
        val input = object : InputStream() {
            override fun read(): Int {
                Files.setPosixFilePermissions(file.toPath(), setOf(PosixFilePermission.OWNER_READ))
                return -1
            }
        }
        assertThrows(IOException::class.java) { manager.replace(file, input) }
        assertEquals("original", file.readText())
    }

    @Test
    fun rejectsSymlinksHardLinksAndOutsidePaths() {
        val root = tmp.newFolder("contents")
        val backups = tmp.newFolder("backups")
        val outside = tmp.newFile("outside").apply { writeText("outside") }
        val link = root.resolve("link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        val file = root.resolve("file").apply { writeText("hardlink") }
        Files.createLink(root.resolve("hardlink").toPath(), file.toPath())
        val manager = WorkspaceFileReplacement({ root }, { backups })
        for (target in listOf(outside, link, file)) {
            assertThrows(IOException::class.java) { manager.replace(target, "new".byteInputStream()) }
        }
        assertEquals("outside", outside.readText())
        assertEquals("hardlink", file.readText())
    }

    @Test
    fun rejectsDamagedBackupWithoutChangingCurrentFile() {
        val root = tmp.newFolder("contents")
        val backups = tmp.newFolder("backups")
        val file = root.resolve("file").apply { writeText("old") }
        val manager = WorkspaceFileReplacement({ root }, { backups })
        manager.replace(file, "new".byteInputStream())
        val stored = backups.walkTopDown().first { it.name == "file" && it.isFile }
        stored.writeText("damaged")
        assertThrows(IOException::class.java) { manager.restoreLatest(file) }
        assertEquals("new", file.readText())
    }
}
