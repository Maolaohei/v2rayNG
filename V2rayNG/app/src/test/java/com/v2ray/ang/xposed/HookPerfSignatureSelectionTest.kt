package com.v2ray.ang.xposed

import com.v2ray.ang.xposed.hooks.hidevpnapp.isAppsFilter30Signature
import com.v2ray.ang.xposed.hooks.hidevpnapp.isAppsFilter33PlusSignature
import com.v2ray.ang.xposed.hooks.hidevpnapp.isArchivedPackageInternalSignature
import com.v2ray.ang.xposed.hooks.hidevpnapp.isFilterAppAccessSignature
import com.v2ray.ang.xposed.hooks.hidevpnapp.isPostResolutionFilterSignature
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Method

private class PerfSnapshot
private class PerfSetting
private class PerfTargetState
private class PerfPackageSetting
private class PerfComponent
private class PerfResolveInfo
private class PerfIntent

@Suppress("unused", "UNUSED_PARAMETER")
private class AppsFilterOverloadFixture {
    fun shouldFilterApplication(
        snapshot: PerfSnapshot,
        callingUid: Int,
        callingSetting: Any?,
        targetPkgSetting: PerfTargetState,
        userId: Int,
    ): Boolean = false

    fun shouldFilterApplication(
        callingUid: Int,
        callingSetting: PerfSetting,
        targetPkgSetting: PerfTargetState,
        userId: Int,
    ): Boolean = false

    fun shouldFilterApplication(snapshot: PerfSnapshot, userId: Int): Boolean = false

    fun shouldFilterApplication(
        snapshot: PerfSnapshot,
        callingUid: Long,
        callingSetting: Any?,
        targetPkgSetting: PerfTargetState,
        userId: Int,
    ): Boolean = false
}

@Suppress("unused", "UNUSED_PARAMETER")
private class ArchivedPackageOverloadFixture {
    fun getArchivedPackageInternal(packageName: String, userId: Int): Any? = packageName
    fun getArchivedPackageInternal(userId: Int, packageName: String): Any? = packageName
    fun getArchivedPackageInternal(packageName: String): Any? = packageName
    fun getArchivedPackageInternal(packageName: String, userId: Long): Any? = packageName
}

@Suppress("unused", "UNUSED_PARAMETER")
private class FilterAppAccessOverloadFixture {
    fun filterAppAccessLPr(ps: PerfPackageSetting, callingUid: Int, userId: Int): Boolean = false
    fun filterAppAccessLPr(
        ps: PerfPackageSetting,
        callingUid: Int,
        component: PerfComponent,
        componentType: Int,
        userId: Int,
    ): Boolean = false

    fun filterAppAccessLPr(callingUid: Int, ps: PerfPackageSetting, userId: Int): Boolean = false
    fun filterAppAccessLPr(ps: PerfPackageSetting, callingUid: Long, userId: Int): Boolean = false
}

@Suppress("unused", "UNUSED_PARAMETER")
private class PostResolutionOverloadFixture {
    fun applyPostResolutionFilter(
        resolveInfos: MutableList<PerfResolveInfo>,
        ephemeralPkgName: String?,
        allowDynamicSplits: Boolean,
        filterCallingUid: Int,
        resolveForStart: Boolean,
        userId: Int,
        intent: PerfIntent,
    ): MutableList<PerfResolveInfo> = resolveInfos

    fun applyPostResolutionFilter(
        resolveInfos: MutableList<PerfResolveInfo>,
        ephemeralPkgName: String?,
        allowDynamicSplits: Boolean,
        filterCallingUid: Int,
        userId: Int,
    ): MutableList<PerfResolveInfo> = resolveInfos

    fun applyPostResolutionFilter(
        resolveInfos: MutableList<PerfResolveInfo>,
        ephemeralPkgName: String?,
    ): MutableList<PerfResolveInfo> = resolveInfos

    fun applyPostResolutionFilter(
        resolveInfos: MutableList<PerfResolveInfo>,
        ephemeralPkgName: String?,
        allowDynamicSplits: Boolean,
        filterCallingUid: Long,
        resolveForStart: Boolean,
        userId: Int,
        intent: PerfIntent,
    ): MutableList<PerfResolveInfo> = resolveInfos
}

class HookPerfSignatureSelectionTest {

    private fun overloads(
        fixture: Class<*>,
        methodName: String,
        parameterTypes: List<Class<*>>,
    ): Method = fixture.declaredMethods.singleOrNull { method ->
        method.name == methodName && method.parameterTypes.toList() == parameterTypes
    } ?: error("fixture overload not found: $fixture.$methodName$parameterTypes")

    private fun appsFilterOverloads() = AppsFilterOverloadFixture::class.java.declaredMethods
        .filter { it.name == "shouldFilterApplication" }

    @Test
    fun appsFilterSelectorsAcceptOnlyKnownArgumentLayouts() {
        val modern = overloads(
            AppsFilterOverloadFixture::class.java,
            "shouldFilterApplication",
            listOf(
                PerfSnapshot::class.java,
                Int::class.javaPrimitiveType!!,
                Any::class.java,
                PerfTargetState::class.java,
                Int::class.javaPrimitiveType!!,
            ),
        )
        val legacy = overloads(
            AppsFilterOverloadFixture::class.java,
            "shouldFilterApplication",
            listOf(
                Int::class.javaPrimitiveType!!,
                PerfSetting::class.java,
                PerfTargetState::class.java,
                Int::class.javaPrimitiveType!!,
            ),
        )
        val short = overloads(
            AppsFilterOverloadFixture::class.java,
            "shouldFilterApplication",
            listOf(PerfSnapshot::class.java, Int::class.javaPrimitiveType!!),
        )
        val wrongUidType = overloads(
            AppsFilterOverloadFixture::class.java,
            "shouldFilterApplication",
            listOf(
                PerfSnapshot::class.java,
                java.lang.Long.TYPE,
                Any::class.java,
                PerfTargetState::class.java,
                Int::class.javaPrimitiveType!!,
            ),
        )

        assertEquals(4, appsFilterOverloads().size)
        assertTrue(isAppsFilter33PlusSignature(modern))
        assertFalse(isAppsFilter30Signature(modern))
        assertTrue(isAppsFilter30Signature(legacy))
        assertFalse(isAppsFilter33PlusSignature(legacy))
        assertFalse(isAppsFilter33PlusSignature(short))
        assertFalse(isAppsFilter30Signature(short))
        assertFalse(isAppsFilter33PlusSignature(wrongUidType))
        assertFalse(isAppsFilter30Signature(wrongUidType))
    }

    @Test
    fun archivedPackageSelectorAcceptsOnlyStringIntOverload() {
        val valids = ArchivedPackageOverloadFixture::class.java.declaredMethods
            .filter { isArchivedPackageInternalSignature(it) }
        assertEquals(1, valids.size)
        assertEquals(
            listOf(String::class.java, Int::class.javaPrimitiveType!!),
            valids.single().parameterTypes.toList(),
        )
    }

    @Test
    fun legacyFilterSelectorAcceptsKnownThreeAndFiveArgOverloads() {
        val valids = FilterAppAccessOverloadFixture::class.java.declaredMethods
            .filter { isFilterAppAccessSignature(it) }
        assertEquals(setOf(3, 5), valids.map { it.parameterCount }.toSet())
        assertEquals(2, valids.size)
    }

    @Test
    fun postResolutionSelectorSkipsShortAndWrongUidOverloads() {
        val valids = PostResolutionOverloadFixture::class.java.declaredMethods
            .filter { isPostResolutionFilterSignature(it) }
        assertEquals(setOf(5, 7), valids.map { it.parameterCount }.toSet())
        assertEquals(2, valids.size)
        assertTrue(valids.all { it.parameterTypes[3] == Int::class.javaPrimitiveType })
    }
}
