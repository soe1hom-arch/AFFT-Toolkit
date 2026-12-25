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

internal object WorkspaceTextSearch {
    fun find(text: String, query: String, start: Int, backwards: Boolean): Int {
        if (query.isEmpty() || query.length > text.length) return -1
        val lastStart = text.length - query.length
        return if (backwards) {
            val index = start.coerceIn(-1, lastStart)
            (if (index >= 0) text.lastIndexOf(query, index, ignoreCase = true) else -1)
                .takeIf { it >= 0 } ?: text.lastIndexOf(query, lastStart, ignoreCase = true)
        } else {
            val index = start.coerceIn(0, text.length)
            text.indexOf(query, index, ignoreCase = true)
                .takeIf { it >= 0 } ?: text.indexOf(query, 0, ignoreCase = true)
        }
    }
}
