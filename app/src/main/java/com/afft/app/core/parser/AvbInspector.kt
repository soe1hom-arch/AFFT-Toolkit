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

package com.afft.app.core.parser

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class AvbInspection(
    val location: String,
    val requiredVersion: String,
    val algorithm: Long,
    val rollbackIndex: String,
    val rollbackLocation: Long,
    val flags: Long,
    val originalImageSize: Long?,
)

/** Reads untrusted AVB header fields only; this is not signature or chain verification. */
object AvbInspector {
    private const val HEADER_SIZE = 256
    private const val FOOTER_SIZE = 64

    fun inspect(file: File): AvbInspection? {
        if (!file.isFile) throw IOException("File image tidak ditemukan")
        return RandomAccessFile(file, "r").use { input ->
            val length = input.length()
            if (length < 4) throw IOException("Image terlalu kecil")
            val first = ByteArray(4)
            input.readFully(first)
            if (first.contentEquals(byteArrayOf(0x3a, 0xff.toByte(), 0x26, 0xed.toByte()))) {
                throw IOException("Image sparse belum didukung; gunakan image raw untuk pemeriksaan AVB")
            }
            if (String(first, Charsets.US_ASCII) == "AVB0") {
                return@use readHeader(input, 0, length, "VBMETA_STANDALONE", null)
            }
            if (length < FOOTER_SIZE) return@use null
            input.seek(length - FOOTER_SIZE)
            val footerBytes = ByteArray(FOOTER_SIZE)
            input.readFully(footerBytes)
            if (String(footerBytes, 0, 4, Charsets.US_ASCII) != "AVBf") return@use null
            val footer = ByteBuffer.wrap(footerBytes).order(ByteOrder.BIG_ENDIAN)
            if (footer.getInt(4) != 1) throw IOException("Versi footer AVB tidak didukung")
            val originalSize = positiveLong(footer.getLong(12), "ukuran image asli")
            val offset = positiveLong(footer.getLong(20), "offset vbmeta")
            val size = positiveLong(footer.getLong(28), "ukuran vbmeta")
            val limit = length - FOOTER_SIZE
            if (originalSize > offset || offset > limit || size > limit - offset || size < HEADER_SIZE) {
                throw IOException("Rentang footer AVB tidak valid")
            }
            readHeader(input, offset, size, "AVB_FOOTER", originalSize)
        }
    }

    private fun readHeader(
        input: RandomAccessFile,
        offset: Long,
        available: Long,
        location: String,
        originalSize: Long?,
    ): AvbInspection {
        if (available < HEADER_SIZE) throw IOException("Header vbmeta terpotong")
        input.seek(offset)
        val bytes = ByteArray(HEADER_SIZE)
        input.readFully(bytes)
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "AVB0") throw IOException("Magic vbmeta tidak valid")
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val major = uint(header.getInt(4))
        val minor = uint(header.getInt(8))
        if (major != 1L) throw IOException("Versi header AVB tidak didukung")
        val authSize = positiveLong(header.getLong(12), "blok autentikasi")
        val auxSize = positiveLong(header.getLong(20), "blok auxiliary")
        if (authSize % 64 != 0L || auxSize % 64 != 0L ||
            authSize > available - HEADER_SIZE || auxSize > available - HEADER_SIZE - authSize
        ) throw IOException("Ukuran blok vbmeta tidak valid")
        for ((start, blockSize) in listOf(32 to authSize, 48 to authSize, 64 to auxSize, 80 to auxSize, 96 to auxSize)) {
            val fieldOffset = positiveLong(header.getLong(start), "offset")
            val fieldSize = positiveLong(header.getLong(start + 8), "ukuran")
            if (fieldOffset > blockSize || fieldSize > blockSize - fieldOffset) {
                throw IOException("Rentang data vbmeta tidak valid")
            }
        }
        return AvbInspection(
            location = location,
            requiredVersion = "$major.$minor",
            algorithm = uint(header.getInt(28)),
            rollbackIndex = java.lang.Long.toUnsignedString(header.getLong(112)),
            rollbackLocation = uint(header.getInt(124)),
            flags = uint(header.getInt(120)),
            originalImageSize = originalSize,
        )
    }

    private fun uint(value: Int): Long = value.toLong() and 0xffffffffL

    private fun positiveLong(value: Long, label: String): Long {
        if (value < 0) throw IOException("$label AVB terlalu besar")
        return value
    }
}
