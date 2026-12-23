package com.v2ray.ang.fmt

import com.google.gson.JsonParser
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.net.URI

class FmtBaseTest {

    private val fmt = object : FmtBase() {}

    @Test
    fun queryValueKeepsUnencodedEqualsSigns() {
        val params = fmt.getQueryParam(
            URI("vless://id@example.com:443?type=ws&path=/ws?ed=2048&ech=AEX+/AEE==&security=tls")
        )

        assertEquals("/ws?ed=2048", params["path"])
        assertEquals("AEX+/AEE==", params["ech"])
        assertEquals("tls", params["security"])
    }

    @Test
    fun pairsWithoutValueAreSkipped() {
        val params = fmt.getQueryParam(URI("vless://id@example.com:443?security=tls&&flag&type=ws&"))

        assertEquals(mapOf("security" to "tls", "type" to "ws"), params)
        assertFalse(params.containsKey("flag"))
    }

    @Test
    fun vlessLinkWithTrailingAmpersandIsParsed() {
        val profile = VlessFmt.parse("vless://id@example.com:443?security=tls&type=ws&path=%2Fws&#name")

        assertNotNull(profile)
        assertEquals("tls", profile!!.security)
        assertEquals(NetworkType.WS.type, profile.network)
        assertEquals("/ws", profile.path)
        assertEquals("name", profile.remarks)
    }

    @Test
    fun xhttpH2OptionsRoundTripThroughShareQuery() {
        val source = ProfileItem(
            configType = EConfigType.VLESS,
            network = NetworkType.XHTTP.type,
            xhttpExtra = """{"headers":{"X-Test":"value"}}""",
            h2Browser = "firefox",
            streamChunkPolicy = "chromium"
        )

        val query = fmt.getQueryDic(source)
        val extra = JsonParser.parseString(query["extra"]).asJsonObject
        assertEquals("value", extra.getAsJsonObject("headers")["X-Test"].asString)
        assertEquals("firefox", extra.getAsJsonObject("h2Params")["h2Browser"].asString)
        assertEquals("chromium", extra.getAsJsonObject("h2Params")["streamChunkPolicy"].asString)

        val restored = ProfileItem(configType = EConfigType.VLESS)
        fmt.getItemFormQuery(restored, query)
        assertEquals("firefox", restored.h2Browser)
        assertEquals("chromium", restored.streamChunkPolicy)
    }

    @Test
    fun automaticPolicyIsOmittedFromShareQuery() {
        val source = ProfileItem(
            configType = EConfigType.VLESS,
            network = NetworkType.XHTTP.type,
            h2Browser = "auto",
            streamChunkPolicy = "auto"
        )

        val extra = JsonParser.parseString(fmt.getQueryDic(source)["extra"]).asJsonObject
        val params = extra.getAsJsonObject("h2Params")
        assertEquals("auto", params["h2Browser"].asString)
        assertFalse(params.has("streamChunkPolicy"))

        val restored = ProfileItem(configType = EConfigType.VLESS)
        fmt.getItemFormQuery(restored, fmt.getQueryDic(source))
        assertEquals("auto", restored.h2Browser)
        assertNull(restored.streamChunkPolicy)
    }
}
