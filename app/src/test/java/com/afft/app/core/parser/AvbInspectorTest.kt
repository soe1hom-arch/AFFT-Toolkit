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

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AvbInspectorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun header(): ByteArray =
        ByteArray(256).apply {
            "AVB0".toByteArray().copyInto(this)
            ByteBuffer.wrap(this).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(4, 1)
                putLong(112, 42)
                putInt(120, 3)
                putInt(124, 7)
            }
        }

    @Test
    fun readsStandaloneAndFooterWithoutChangingFiles() {
        val standalone = tmp.newFile("vbmeta.img").apply { writeBytes(header()) }
        val standaloneInfo = AvbInspector.inspect(standalone)!!
        assertEquals("VBMETA_STANDALONE", standaloneInfo.location)
        assertEquals("42", standaloneInfo.rollbackIndex)
        assertEquals(7L, standaloneInfo.rollbackLocation)
        assertEquals(3L, standaloneInfo.flags)

        val bytes = ByteArray(512)
        header().copyInto(bytes, 128)
        "AVBf".toByteArray().copyInto(bytes, 448)
        ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(452, 1)
            putLong(460, 100)
            putLong(468, 128)
            putLong(476, 256)
        }
        val image = tmp.newFile("boot.img").apply { writeBytes(bytes) }
        val footerInfo = AvbInspector.inspect(image)!!
        assertEquals("AVB_FOOTER", footerInfo.location)
        assertEquals(100L, footerInfo.originalImageSize)
        assertEquals(bytes.toList(), image.readBytes().toList())
    }

    @Test
    fun rejectsInvalidRangesAndSparseImagesWithoutClaimingNoAvb() {
        val image = tmp.newFile("image.img")
        val invalid = header()
        ByteBuffer.wrap(invalid).order(ByteOrder.BIG_ENDIAN).putLong(12, Long.MAX_VALUE)
        image.writeBytes(invalid)
        assertThrows(IOException::class.java) { AvbInspector.inspect(image) }

        image.writeBytes(byteArrayOf(0x3a, 0xff.toByte(), 0x26, 0xed.toByte()))
        assertThrows(IOException::class.java) { AvbInspector.inspect(image) }
        image.writeBytes(ByteArray(128))
        assertNull(AvbInspector.inspect(image))
    }
}
