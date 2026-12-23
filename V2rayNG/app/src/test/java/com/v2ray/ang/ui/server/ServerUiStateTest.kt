package com.v2ray.ang.ui.server

import com.google.gson.JsonParser
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ServerUiStateTest {

    private fun xhttpProfile(extra: String? = null) = ProfileItem(
        configType = EConfigType.VLESS,
        network = NetworkType.XHTTP.type,
        xhttpMode = "stream-one",
        xhttpExtra = extra
    )

    @Test
    fun blankFieldsStayUnsetAndUseAutomaticDefaults() {
        val profile = xhttpProfile()
        val state = ServerUiState.fromProfileItem(profile)

        assertEquals("", state.h2Browser)
        assertEquals("", state.streamChunkPolicy)

        val saved = state.toProfileItem(profile)
        assertNull(saved.h2Browser)
        assertNull(saved.streamChunkPolicy)
        assertNull(saved.xhttpExtra)
    }

    @Test
    fun editorWritesSelectedOptionsIntoExistingExtraJson() {
        val profile = xhttpProfile("""{"headers":{"X-Test":"value"}}""")
        val state = ServerUiState.fromProfileItem(profile)
        state.h2Browser = " Chromium "
        state.streamChunkPolicy = "FULL"

        val saved = state.toProfileItem(profile)

        assertEquals("chromium", saved.h2Browser)
        assertEquals("full", saved.streamChunkPolicy)
        val extra = JsonParser.parseString(saved.xhttpExtra).asJsonObject
        assertEquals("value", extra.getAsJsonObject("headers")["X-Test"].asString)
        val params = extra.getAsJsonObject("h2Params")
        assertEquals("chromium", params["h2Browser"].asString)
        assertEquals("full", params["streamChunkPolicy"].asString)
    }

    @Test
    fun legacyRawOptionsPopulateTheDedicatedFields() {
        val profile = xhttpProfile(
            """{"headers":{"X-Test":"value"},"h2Params":{"h2Browser":"chromium","streamChunkPolicy":"source"}}"""
        )

        val state = ServerUiState.fromProfileItem(profile)

        assertEquals("chromium", state.h2Browser)
        assertEquals("chromium", state.streamChunkPolicy)
        val saved = state.toProfileItem(profile)
        assertEquals("chromium", saved.h2Browser)
        assertEquals("chromium", saved.streamChunkPolicy)
        val params = JsonParser.parseString(saved.xhttpExtra).asJsonObject.getAsJsonObject("h2Params")
        assertEquals("chromium", params["streamChunkPolicy"].asString)
    }

    @Test
    fun clearingFieldsRemovesRawOverridesButKeepsOtherExtraValues() {
        val profile = xhttpProfile(
            """{"headers":{"X-Test":"value"},"h2Params":{"h2Browser":"chromium","streamChunkPolicy":"full","maxReadFrameSize":32768}}"""
        )
        val state = ServerUiState.fromProfileItem(profile)
        state.h2Browser = ""
        state.streamChunkPolicy = ""

        val saved = state.toProfileItem(profile)

        assertNull(saved.h2Browser)
        assertNull(saved.streamChunkPolicy)
        val extra = JsonParser.parseString(saved.xhttpExtra).asJsonObject
        assertEquals("value", extra.getAsJsonObject("headers")["X-Test"].asString)
        val params = extra.getAsJsonObject("h2Params")
        assertFalse(params.has("h2Browser"))
        assertFalse(params.has("streamChunkPolicy"))
        assertEquals(32768, params["maxReadFrameSize"].asInt)

        val reopened = ServerUiState.fromProfileItem(saved)
        assertEquals("", reopened.h2Browser)
        assertEquals("", reopened.streamChunkPolicy)
    }

    @Test
    fun invalidRawJsonIsKeptForExistingValidationToReject() {
        val invalid = "{broken"
        val profile = xhttpProfile(invalid)
        val state = ServerUiState.fromProfileItem(profile)
        state.h2Browser = "chromium"

        val saved = state.toProfileItem(profile)

        assertEquals("chromium", saved.h2Browser)
        assertEquals(invalid, saved.xhttpExtra)
    }
}
