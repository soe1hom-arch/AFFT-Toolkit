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
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceFileMetadataTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun reportsWorkspaceAttributesAndSymlinkWithoutFollowingIt() {
        val root = tmp.newFolder("contents")
        val file = root.resolve("file").apply { writeText("data") }
        Files.setPosixFilePermissions(file.toPath(), setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        val link = root.resolve("link")
        Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get("/outside"))
        val metadata = WorkspaceFileMetadataReader.read(root, file)
        assertEquals("file", metadata.type)
        assertEquals("0600", metadata.mode)
        assertEquals(1L, metadata.linkCount)
        val linkMetadata = WorkspaceFileMetadataReader.read(root, link)
        assertEquals("symlink", linkMetadata.type)
        assertEquals("/outside", linkMetadata.symlinkTarget)
    }

    @Test
    fun rejectsOutsidePathsAndSymlinkParents() {
        val root = tmp.newFolder("contents")
        val outside = tmp.newFolder("outside")
        val file = outside.resolve("file").apply { writeText("data") }
        Files.createSymbolicLink(root.resolve("link").toPath(), outside.toPath())
        assertThrows(IOException::class.java) { WorkspaceFileMetadataReader.read(root, file) }
        assertThrows(IOException::class.java) { WorkspaceFileMetadataReader.read(root, root.resolve("link/file")) }
    }
}
