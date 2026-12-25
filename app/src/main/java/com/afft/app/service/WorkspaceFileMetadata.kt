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
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.Locale

internal data class WorkspaceFileMetadata(
    val type: String,
    val mode: String,
    val uid: Long,
    val gid: Long,
    val linkCount: Long,
    val symlinkTarget: String?,
    val userAttributes: List<String>?,
)

internal object WorkspaceFileMetadataReader {
    fun read(rootDir: File, file: File): WorkspaceFileMetadata {
        val root = rootDir.absoluteFile.toPath().normalize()
        val path = file.absoluteFile.toPath().normalize()
        if (path == root || !path.startsWith(root) || Files.isSymbolicLink(root)) {
            throw IOException("File di luar workspace filesystem")
        }
        var current = root
        val parts = root.relativize(path)
        for ((index, part) in parts.withIndex()) {
            current = current.resolve(part)
            if (index < parts.nameCount - 1 && Files.isSymbolicLink(current)) {
                throw IOException("Induk file adalah symlink")
            }
        }
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        fun number(name: String): Long =
            (Files.getAttribute(path, "unix:$name", LinkOption.NOFOLLOW_LINKS) as Number).toLong()
        val view = Files.getFileAttributeView(path, UserDefinedFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        return WorkspaceFileMetadata(
            type = when {
                attrs.isSymbolicLink -> "symlink"
                attrs.isDirectory -> "directory"
                attrs.isRegularFile -> "file"
                else -> "special"
            },
            mode = String.format(Locale.ROOT, "%04o", number("mode") and 0xfff),
            uid = number("uid"),
            gid = number("gid"),
            linkCount = number("nlink"),
            symlinkTarget = if (attrs.isSymbolicLink) Files.readSymbolicLink(path).toString() else null,
            userAttributes = if (attrs.isSymbolicLink) null else view?.list()?.sorted(),
        )
    }
}
