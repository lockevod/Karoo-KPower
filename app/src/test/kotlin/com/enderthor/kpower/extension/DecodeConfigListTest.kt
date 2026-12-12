package com.enderthor.kpower.extension

import com.enderthor.kpower.data.ConfigData
import com.enderthor.kpower.data.previewConfigData
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

/** A stored "[]" must read as the visible default bike, not an empty list (2026-11-30: est NaN all ride). */
class DecodeConfigListTest {
    @Test fun `empty list falls back to default bike`() =
        assertEquals(previewConfigData, decodeConfigList("[]"))

    @Test fun `non-empty list is kept as is`() {
        val bikes = listOf(ConfigData(7, "Road", true, "9", "0.004", "0.7", "0.3", "2", "", "250"))
        assertEquals(bikes, decodeConfigList(Json.encodeToString(bikes)))
    }
}
