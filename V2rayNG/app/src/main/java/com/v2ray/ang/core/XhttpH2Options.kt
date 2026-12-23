package com.v2ray.ang.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.util.JsonUtil

/**
 * Reads and writes Bray-Core's XHTTP HTTP/2 client options.
 *
 * The profile editor keeps these values as separate fields, while the wire format carries them
 * inside the existing `xhttpExtra.h2Params` object. Keeping that translation here makes editing,
 * sharing and outbound generation agree on the same defaults.
 */
object XhttpH2Options {
    const val AUTO = "auto"
    const val FULL = "full"
    const val CHROMIUM = "chromium"
    const val FIREFOX = "firefox"
    const val GOLANG = "golang"

    private const val SOURCE = "source"
    private const val H2_PARAMS = "h2Params"
    private const val H2_BROWSER = "h2Browser"
    private const val STREAM_CHUNK_POLICY = "streamChunkPolicy"
    private const val DEFAULT_TLS_FINGERPRINT = "chrome"

    val H2_BROWSER_OPTIONS = listOf(AUTO, CHROMIUM, FIREFOX, GOLANG)
    val STREAM_CHUNK_POLICY_OPTIONS = listOf(AUTO, FULL, CHROMIUM)

    data class Values(
        val h2Browser: String? = null,
        val streamChunkPolicy: String? = null
    )

    fun normalizeH2Browser(value: String?): String? =
        value?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /** `source` is the retired alias of the Chromium policy, so editing it upgrades it in place. */
    fun normalizeStreamChunkPolicy(value: String?): String? = when (val normalized = normalizeH2Browser(value)) {
        null -> null
        SOURCE -> CHROMIUM
        else -> normalized
    }

    /** Returns explicitly stored values; absent or malformed JSON yields empty options. */
    fun extract(extra: String?): Values {
        val root = parseObject(extra) ?: return Values()
        val params = root.objectOrNull(H2_PARAMS)
        val browser = params?.stringOrNull(H2_BROWSER) ?: root.stringOrNull(H2_BROWSER)
        val policy = params?.stringOrNull(STREAM_CHUNK_POLICY)
        return Values(
            h2Browser = normalizeH2Browser(browser),
            streamChunkPolicy = normalizeStreamChunkPolicy(policy)
        )
    }

    /**
     * Updates only explicitly supplied options and preserves every other key and unknown field.
     * A null value leaves the corresponding raw JSON entry untouched, which keeps imported
     * profiles lossless until the user edits one of the dedicated fields.
     */
    fun mergeExplicit(extra: String?, h2Browser: String?, streamChunkPolicy: String?): String? =
        update(extra, h2Browser, streamChunkPolicy, clearUnset = false)

    /**
     * Writes the editor's complete option state. Clearing a field removes its raw override so the
     * effective default is automatic matching again; unrelated raw JSON is preserved.
     */
    fun persistEditor(extra: String?, h2Browser: String?, streamChunkPolicy: String?): String? =
        update(extra, h2Browser, streamChunkPolicy, clearUnset = true)

    /**
     * Produces the `extra` object for a VLESS outbound. The core accepts `full`/`chromium` for
     * `streamChunkPolicy` (not the literal `auto`), so automatic policy selection is resolved here
     * from the HTTP/2 browser that the core will select for the active TLS fingerprint.
     */
    fun buildOutboundExtra(
        extra: String?,
        h2Browser: String?,
        streamChunkPolicy: String?,
        fingerprint: String?,
        tlsEnabled: Boolean
    ): JsonObject {
        val root = parseObject(extra) ?: JsonObject()
        val params = root.objectOrNull(H2_PARAMS) ?: JsonObject().also {
            root.removeKeys(H2_PARAMS)
            root.add(H2_PARAMS, it)
        }

        val storedBrowser = params.stringOrNull(H2_BROWSER) ?: root.stringOrNull(H2_BROWSER)
        val browser = normalizeH2Browser(h2Browser)
            ?: normalizeH2Browser(storedBrowser)
            ?: AUTO
        root.removeKeys(H2_BROWSER)
        params.putString(H2_BROWSER, browser)

        val storedPolicy = params.stringOrNull(STREAM_CHUNK_POLICY)
        val requestedPolicy = normalizeStreamChunkPolicy(streamChunkPolicy)
            ?: normalizeStreamChunkPolicy(storedPolicy)
            ?: AUTO
        val policy = if (requestedPolicy == AUTO) {
            automaticStreamChunkPolicy(browser, fingerprint, tlsEnabled)
        } else {
            requestedPolicy
        }
        params.putString(STREAM_CHUNK_POLICY, policy)
        return root
    }

    private fun automaticStreamChunkPolicy(
        browser: String,
        fingerprint: String?,
        tlsEnabled: Boolean
    ): String {
        val effectiveBrowser = when (browser) {
            CHROMIUM, FIREFOX, GOLANG -> browser
            AUTO -> resolveAutomaticBrowser(fingerprint, tlsEnabled)
            else -> return FULL
        }
        return if (effectiveBrowser == CHROMIUM) CHROMIUM else FULL
    }

    /** Mirrors Bray-Core's auto browser selection for the ClientHello selected by this profile. */
    private fun resolveAutomaticBrowser(fingerprint: String?, tlsEnabled: Boolean): String {
        if (!tlsEnabled) return GOLANG
        return when (normalizeH2Browser(fingerprint) ?: DEFAULT_TLS_FINGERPRINT) {
            "chrome", "edge", "360", "qq" -> CHROMIUM
            "firefox" -> FIREFOX
            "golang" -> GOLANG
            else -> GOLANG
        }
    }

    private fun update(
        extra: String?,
        h2Browser: String?,
        streamChunkPolicy: String?,
        clearUnset: Boolean
    ): String? {
        val raw = extra?.takeIf { it.isNotBlank() }
        val root = if (raw == null) JsonObject() else parseObject(raw) ?: return extra
        val browser = normalizeH2Browser(h2Browser)
        val policy = normalizeStreamChunkPolicy(streamChunkPolicy)
        val updateBrowser = browser != null || clearUnset
        val updatePolicy = policy != null || clearUnset
        if (!updateBrowser && !updatePolicy) return extra

        var changed = false
        var params = root.objectOrNull(H2_PARAMS)
        if (updateBrowser && root.removeKeys(H2_BROWSER)) changed = true

        fun writableParams(): JsonObject {
            val existing = params
            if (existing != null) return existing
            return JsonObject().also {
                root.removeKeys(H2_PARAMS)
                root.add(H2_PARAMS, it)
                params = it
                changed = true
            }
        }

        if (updateBrowser) {
            if (browser != null) {
                writableParams().putString(H2_BROWSER, browser)
                changed = true
            } else if (params?.removeKeys(H2_BROWSER) == true) {
                changed = true
            }
        }
        if (updatePolicy) {
            if (policy != null && policy != AUTO) {
                writableParams().putString(STREAM_CHUNK_POLICY, policy)
                changed = true
            } else if (params?.removeKeys(STREAM_CHUNK_POLICY) == true) {
                changed = true
            }
        }

        val currentParams = root.objectOrNull(H2_PARAMS)
        if (currentParams != null && currentParams.size() == 0) {
            root.removeKeys(H2_PARAMS)
            changed = true
        }
        if (root.size() == 0) return null
        return if (changed) JsonUtil.toJson(root) else raw
    }

    private fun JsonObject.objectOrNull(key: String): JsonObject? {
        val entry = entrySet().firstOrNull { it.key.equals(key, ignoreCase = true) } ?: return null
        return entry.value.takeIf { it.isJsonObject }?.asJsonObject
    }

    private fun parseObject(raw: String?): JsonObject? {
        if (raw == null) return null
        return try {
            JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject
        } catch (_: Exception) {
            null
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val entry = entrySet().firstOrNull { it.key.equals(key, ignoreCase = true) } ?: return null
        val value = entry.value
        return value.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    }

    private fun JsonObject.removeKeys(key: String): Boolean {
        val matching = keySet().filter { it.equals(key, ignoreCase = true) }
        matching.forEach { remove(it) }
        return matching.isNotEmpty()
    }

    private fun JsonObject.putString(key: String, value: String) {
        removeKeys(key)
        addProperty(key, value)
    }
}
