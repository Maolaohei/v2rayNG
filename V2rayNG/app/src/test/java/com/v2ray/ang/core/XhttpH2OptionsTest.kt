package com.v2ray.ang.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.JsonUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class XhttpH2OptionsTest {

    private fun h2Params(extra: JsonObject): JsonObject = extra.getAsJsonObject("h2Params")

    @Test
    fun blankOptionsUseAutoAndResolveChromiumForDefaultTlsProfile() {
        val extra = XhttpH2Options.buildOutboundExtra(
            extra = null,
            h2Browser = null,
            streamChunkPolicy = null,
            fingerprint = null,
            tlsEnabled = true
        )
        val params = h2Params(extra)

        assertEquals("auto", params["h2Browser"].asString)
        assertEquals("chromium", params["streamChunkPolicy"].asString)
    }

    @Test
    fun blankOptionsResolveFullForCleartextAndNonChromiumBrowsers() {
        val cleartext = XhttpH2Options.buildOutboundExtra(null, null, null, null, tlsEnabled = false)
        assertEquals("auto", h2Params(cleartext)["h2Browser"].asString)
        assertEquals("full", h2Params(cleartext)["streamChunkPolicy"].asString)

        val firefox = XhttpH2Options.buildOutboundExtra(null, null, null, "firefox", tlsEnabled = true)
        assertEquals("auto", h2Params(firefox)["h2Browser"].asString)
        assertEquals("full", h2Params(firefox)["streamChunkPolicy"].asString)

        val safari = XhttpH2Options.buildOutboundExtra(null, null, null, "safari", tlsEnabled = true)
        assertEquals("full", h2Params(safari)["streamChunkPolicy"].asString)
    }

    @Test
    fun automaticPolicyFollowsExplicitBrowser() {
        val chromium = XhttpH2Options.buildOutboundExtra(
            null, "chromium", "auto", null, tlsEnabled = false
        )
        assertEquals("chromium", h2Params(chromium)["h2Browser"].asString)
        assertEquals("chromium", h2Params(chromium)["streamChunkPolicy"].asString)

        val firefox = XhttpH2Options.buildOutboundExtra(
            null, "firefox", "auto", "firefox", tlsEnabled = true
        )
        assertEquals("firefox", h2Params(firefox)["h2Browser"].asString)
        assertEquals("full", h2Params(firefox)["streamChunkPolicy"].asString)
    }

    @Test
    fun explicitPoliciesArePreservedAndLegacySourceBecomesChromium() {
        val full = XhttpH2Options.buildOutboundExtra(
            null, "chromium", "full", "chrome", tlsEnabled = true
        )
        assertEquals("full", h2Params(full)["streamChunkPolicy"].asString)

        val legacy = XhttpH2Options.buildOutboundExtra(
            null, null, "source", "chrome", tlsEnabled = true
        )
        assertEquals("chromium", h2Params(legacy)["streamChunkPolicy"].asString)
    }

    @Test
    fun outboundKeepsUnrelatedRawFieldsAndStandardH2Params() {
        val raw = """{"headers":{"X-Test":"value"},"xPaddingBytes":"100-200","h2Params":{"maxReadFrameSize":32768}}"""

        val extra = XhttpH2Options.buildOutboundExtra(
            raw, null, null, "chrome", tlsEnabled = true
        )

        assertEquals("value", extra.getAsJsonObject("headers")["X-Test"].asString)
        assertEquals("100-200", extra["xPaddingBytes"].asString)
        assertEquals(32768, h2Params(extra)["maxReadFrameSize"].asInt)
        assertEquals("auto", h2Params(extra)["h2Browser"].asString)
        assertEquals("chromium", h2Params(extra)["streamChunkPolicy"].asString)
    }

    @Test
    fun rawOverridesRemainWhenDedicatedFieldsAreAbsent() {
        val raw = """{"h2Params":{"h2Browser":"firefox","streamChunkPolicy":"full"}}"""

        val extra = XhttpH2Options.buildOutboundExtra(
            raw, null, null, "firefox", tlsEnabled = true
        )

        assertEquals("firefox", h2Params(extra)["h2Browser"].asString)
        assertEquals("full", h2Params(extra)["streamChunkPolicy"].asString)
    }

    @Test
    fun explicitAutoOverridesRawOverrides() {
        val raw = """{"h2Params":{"h2Browser":"chromium","streamChunkPolicy":"full"}}"""

        val extra = XhttpH2Options.buildOutboundExtra(
            raw, "auto", "auto", "chrome", tlsEnabled = true
        )

        assertEquals("auto", h2Params(extra)["h2Browser"].asString)
        assertEquals("chromium", h2Params(extra)["streamChunkPolicy"].asString)
    }

    @Test
    fun topLevelRawBrowserIsCanonicalizedIntoH2Params() {
        val raw = """{"h2Browser":"firefox","h2Params":{"maxReadFrameSize":32768}}"""

        val extra = XhttpH2Options.buildOutboundExtra(
            raw, null, null, "firefox", tlsEnabled = true
        )

        assertFalse(extra.has("h2Browser"))
        assertEquals("firefox", h2Params(extra)["h2Browser"].asString)
        assertEquals("full", h2Params(extra)["streamChunkPolicy"].asString)
        assertEquals(32768, h2Params(extra)["maxReadFrameSize"].asInt)
    }

    @Test
    fun editorPersistenceKeepsOtherRawFieldsAndClearsBlankOverrides() {
        val raw = """{"headers":{"X-Test":"value"},"h2Params":{"h2Browser":"chromium","streamChunkPolicy":"full","maxReadFrameSize":32768}}"""

        val cleared = XhttpH2Options.persistEditor(raw, null, null)!!
        val clearedRoot = JsonParser.parseString(cleared).asJsonObject
        val clearedParams = h2Params(clearedRoot)
        assertEquals("value", clearedRoot.getAsJsonObject("headers")["X-Test"].asString)
        assertFalse(clearedParams.has("h2Browser"))
        assertFalse(clearedParams.has("streamChunkPolicy"))
        assertEquals(32768, clearedParams["maxReadFrameSize"].asInt)

        val auto = XhttpH2Options.persistEditor(raw, "auto", "auto")!!
        val autoParams = h2Params(JsonParser.parseString(auto).asJsonObject)
        assertEquals("auto", autoParams["h2Browser"].asString)
        assertFalse(autoParams.has("streamChunkPolicy"))

        val invalid = "{not-json"
        assertSame(invalid, XhttpH2Options.persistEditor(invalid, "chromium", "chromium"))
    }

    @Test
    fun explicitMergeLeavesUnsetOptionsLossless() {
        val raw = """{"h2Params":{"streamChunkPolicy":"full","maxReadFrameSize":32768}}"""
        assertSame(raw, XhttpH2Options.mergeExplicit(raw, null, null))

        val merged = XhttpH2Options.mergeExplicit(raw, "chromium", null)!!
        val params = h2Params(JsonParser.parseString(merged).asJsonObject)
        assertEquals("chromium", params["h2Browser"].asString)
        assertEquals("full", params["streamChunkPolicy"].asString)
        assertEquals(32768, params["maxReadFrameSize"].asInt)

        assertNull(XhttpH2Options.mergeExplicit(null, null, null))
    }

    @Test
    fun extractReadsBothWireLocationsAndNormalizesLegacyAlias() {
        val nested = XhttpH2Options.extract(
            """{"h2Params":{"h2Browser":" Chromium ","streamChunkPolicy":"source"}}"""
        )
        assertEquals("chromium", nested.h2Browser)
        assertEquals("chromium", nested.streamChunkPolicy)

        val topLevel = XhttpH2Options.extract("""{"h2Browser":"firefox"}""")
        assertEquals("firefox", topLevel.h2Browser)
        assertNull(topLevel.streamChunkPolicy)

        assertEquals(XhttpH2Options.Values(), XhttpH2Options.extract("{broken"))
        assertEquals(XhttpH2Options.Values(), XhttpH2Options.extract(null))
    }

    @Test
    fun profileItemRoundTripsNewFields() {
        val profile = ProfileItem(
            configType = EConfigType.VLESS,
            h2Browser = "auto",
            streamChunkPolicy = "chromium"
        )

        val restored = requireNotNull(JsonUtil.fromJsonSafe(JsonUtil.toJson(profile), ProfileItem::class.java))

        assertEquals("auto", restored.h2Browser)
        assertEquals("chromium", restored.streamChunkPolicy)
        assertEquals(profile, restored)
    }

    @Test
    fun outboundBuilderWiresProfileOptionsIntoXhttpSettings() {
        val profile = ProfileItem(
            configType = EConfigType.VLESS,
            server = "example.com",
            serverPort = "443",
            network = "xhttp",
            xhttpMode = "stream-one",
            xhttpExtra = """{"headers":{"X-Test":"value"},"h2Params":{"maxReadFrameSize":32768}}""",
            h2Browser = "chromium",
            streamChunkPolicy = "auto",
            security = "tls",
            fingerPrint = "chrome"
        )
        val streamSettings = V2rayConfig.OutboundBean.StreamSettingsBean()

        CoreOutboundBuilder.populateTransportSettings(streamSettings, profile)

        val extra = streamSettings.xhttpSettings?.extra as JsonObject
        assertEquals("value", extra.getAsJsonObject("headers")["X-Test"].asString)
        val params = h2Params(extra)
        assertEquals(32768, params["maxReadFrameSize"].asInt)
        assertEquals("chromium", params["h2Browser"].asString)
        assertEquals("chromium", params["streamChunkPolicy"].asString)
    }
}
