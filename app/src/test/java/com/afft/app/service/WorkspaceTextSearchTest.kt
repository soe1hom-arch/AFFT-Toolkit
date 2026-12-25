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

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceTextSearchTest {
    @Test
    fun findsAndWrapsInBothDirectionsIgnoringCase() {
        val text = "one TWO one"
        assertEquals(4, WorkspaceTextSearch.find(text, "two", 0, false))
        assertEquals(0, WorkspaceTextSearch.find(text, "one", 9, false))
        assertEquals(8, WorkspaceTextSearch.find(text, "ONE", -1, true))
        assertEquals(0, WorkspaceTextSearch.find(text, "one", 7, true))
    }

    @Test
    fun reportsMissingOrEmptyQueries() {
        assertEquals(-1, WorkspaceTextSearch.find("data", "", 0, false))
        assertEquals(-1, WorkspaceTextSearch.find("data", "missing", 0, true))
        assertEquals(-1, WorkspaceTextSearch.find("data", "xyz", 0, false))
    }
}
