package com.v2ray.ang.xposed.hooks.hidevpnapp

import android.content.pm.ResolveInfo
import android.os.Binder
import android.os.Build
import android.os.Process
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.xposed.HookErrorStore
import com.v2ray.ang.xposed.PrivilegeSettingsStore
import com.v2ray.ang.xposed.VpnAppStore
import com.v2ray.ang.xposed.hooks.SafeMethodHook
import com.v2ray.ang.xposed.hooks.XHook
import com.v2ray.ang.xposed.hooks.XposedApi
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private val FALLBACK_PACKAGE_NAME_FIELDS = arrayOf("packageName", "mPackageName", "name", "mName")

/**
 * Caches only immutable reflection metadata (getPackageName resolved per concrete class).
 * Invocation results and non-NoSuchMethodException failures are never cached.
 */
internal class GetPackageNameMethodCache {
    private class Lookup(val method: Method?)
    private val methods = ConcurrentHashMap<Class<*>, Lookup>()

    fun find(clazz: Class<*>): Method? {
        methods[clazz]?.let { return it.method }
        val method = try {
            clazz.getMethod("getPackageName")
        } catch (_: NoSuchMethodException) {
            null
        }
        val created = Lookup(method)
        return (methods.putIfAbsent(clazz, created) ?: created).method
    }
}

private fun Class<*>.isIntParameterType(): Boolean =
    this == Int::class.javaPrimitiveType || this == Int::class.javaObjectType

private fun Class<*>.isBooleanParameterType(): Boolean =
    this == Boolean::class.javaPrimitiveType || this == Boolean::class.javaObjectType

private fun Class<*>.isScalarValueType(): Boolean =
    isPrimitive || Number::class.java.isAssignableFrom(this) ||
        this == Boolean::class.java || this == Boolean::class.javaObjectType ||
        this == Char::class.java || this == Char::class.javaObjectType ||
        this == String::class.java

private fun Method.parameterNamesOrNull(): List<String?>? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
    val params = try {
        parameters
    } catch (_: Throwable) {
        return null
    }
    if (params.size != parameterCount) return null
    var hasUsefulName = false
    val names = params.map { parameter ->
        val raw = try {
            parameter.name
        } catch (_: Throwable) {
            null
        }
        val synthetic = raw.isNullOrBlank() ||
            (raw.startsWith("arg") && raw.length > 3 && raw.substring(3).all { it.isDigit() })
        if (synthetic) {
            null
        } else {
            hasUsefulName = true
            raw
        }
    }
    return if (hasUsefulName) names else null
}

private fun looksLikeCallingUidName(name: String?): Boolean {
    if (name == null) return true
    val lower = name.lowercase(Locale.ROOT)
    return lower.contains("uid") && !lower.contains("userid") && !lower.contains("pid")
}

private fun looksLikeTargetPackageName(name: String?): Boolean {
    if (name == null) return true
    val lower = name.lowercase(Locale.ROOT)
    if (lower == "ps") return true
    if (lower.contains("uid") || lower.contains("userid")) return false
    return lower.contains("package") || lower.contains("pkg") ||
        (lower.contains("target") && (lower.contains("setting") || lower.contains("state")))
}

internal fun isAppsFilter33PlusSignature(method: Method): Boolean {
    if (!method.returnType.isBooleanParameterType()) return false
    val types = method.parameterTypes
    if (types.size != 5) return false
    if (!types[1].isIntParameterType() || !types[4].isIntParameterType()) return false
    if (types[0].isScalarValueType() || types[2].isPrimitive || types[3].isScalarValueType()) return false
    val names = method.parameterNamesOrNull() ?: return true
    return looksLikeCallingUidName(names[1]) && looksLikeTargetPackageName(names[3])
}

internal fun isAppsFilter30Signature(method: Method): Boolean {
    if (!method.returnType.isBooleanParameterType()) return false
    val types = method.parameterTypes
    if (types.size != 4) return false
    if (!types[0].isIntParameterType() || !types[3].isIntParameterType()) return false
    if (types[2].isScalarValueType() || types[2].isPrimitive) return false
    val names = method.parameterNamesOrNull() ?: return true
    return looksLikeCallingUidName(names[0]) && looksLikeTargetPackageName(names[2])
}

internal fun isArchivedPackageInternalSignature(method: Method): Boolean {
    if (method.returnType == Void.TYPE) return false
    val types = method.parameterTypes
    if (types.size != 2 || types[0] != String::class.java || !types[1].isIntParameterType()) return false
    val names = method.parameterNamesOrNull() ?: return true
    val packageName = names[0]?.lowercase(Locale.ROOT)
    return packageName != null && (packageName.contains("package") || packageName.contains("pkg"))
}

internal fun isFilterAppAccessSignature(method: Method): Boolean {
    if (!method.returnType.isBooleanParameterType()) return false
    val types = method.parameterTypes
    if (types.size != 3 && types.size != 5) return false
    if (!types[1].isIntParameterType() || !types.last().isIntParameterType()) return false
    if (types[0].isScalarValueType() || types[0].isPrimitive) return false
    if (types.size == 5 && (types[2].isPrimitive || !types[3].isIntParameterType())) return false
    val names = method.parameterNamesOrNull() ?: return true
    return looksLikeCallingUidName(names[1]) && looksLikeTargetPackageName(names[0])
}

internal fun isPostResolutionFilterSignature(method: Method): Boolean {
    if (!Collection::class.java.isAssignableFrom(method.returnType)) return false
    val types = method.parameterTypes
    if (types.size != 5 && types.size != 7) return false
    if (!Collection::class.java.isAssignableFrom(types[0])) return false
    if (types[1] != String::class.java) return false
    if (!types[2].isBooleanParameterType() || !types[3].isIntParameterType()) return false
    if (types.size == 5) {
        if (!types[4].isIntParameterType()) return false
    } else {
        if (!types[4].isBooleanParameterType() || !types[5].isIntParameterType() || types[6].isPrimitive) {
            return false
        }
    }
    val names = method.parameterNamesOrNull() ?: return true
    return looksLikeCallingUidName(names[3])
}

class HookPackageManagerGetInstalledPackages(private val classLoader: ClassLoader) : XHook {
    private companion object {
        private const val SOURCE = "HookPMGetInstalledPackages"
        private const val PER_USER_RANGE = 100000
    }

    private val packageNameMethods = GetPackageNameMethodCache()
    private val packageNameFields = ConcurrentHashMap<Class<*>, List<Field>>()

    override fun injectHook() {
        val hooked = ArrayList<String>()
        val sdk = Build.VERSION.SDK_INT
        when {
            // VANILLA_ICE_CREAM
            sdk >= 35 -> {
                hookAppsFilter33Plus(hooked)
                hookArchivedPackageInternal(hooked)
            }
            sdk >= Build.VERSION_CODES.TIRAMISU -> {
                hookAppsFilter33Plus(hooked)
            }
            sdk >= Build.VERSION_CODES.R -> {
                hookAppsFilter30(hooked)
            }
            else -> {
                hookPmsLegacy(hooked)
            }
        }
        if (hooked.isNotEmpty()) {
            HookErrorStore.i(SOURCE, "Hooked hide applist: ${hooked.joinToString()}")
        } else {
            HookErrorStore.w(SOURCE, "Hide applist hook not applied")
        }
    }

    private fun selectHookMethods(
        clazz: Class<*>,
        methodName: String,
        priority: (Method) -> Int,
    ): List<Method> {
        val candidates = LinkedHashSet<Method>()
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (method.name == methodName && !method.isSynthetic && !method.isBridge) {
                    candidates.add(method)
                }
            }
            current = current.superclass
        }
        return candidates
            .mapNotNull { method ->
                val methodPriority = priority(method)
                if (methodPriority > 0) method to methodPriority else null
            }
            .sortedWith(
                compareByDescending<Pair<Method, Int>> { it.second }
                    .thenBy { it.first.parameterCount },
            )
            .map { it.first }
    }

    private fun hookSelectedMethods(
        clazz: Class<*>,
        methodName: String,
        label: String,
        hooked: MutableList<String>,
        priority: (Method) -> Int,
        callback: SafeMethodHook,
    ) {
        val methods = try {
            selectHookMethods(clazz, methodName, priority)
        } catch (e: Throwable) {
            HookErrorStore.w(SOURCE, "Skip $label: method scan failed: ${e.message}", e)
            return
        }
        if (methods.isEmpty()) {
            HookErrorStore.w(SOURCE, "Skip $label: no compatible overload found")
            return
        }
        var installed = 0
        for (method in methods) {
            try {
                XposedApi.hookMethod(method, callback)
                installed++
            } catch (e: Throwable) {
                HookErrorStore.w(
                    SOURCE,
                    "Skip $label overload (${method.parameterTypes.joinToString { it.simpleName }}): ${e.message}",
                    e,
                )
            }
        }
        if (installed > 0) {
            hooked.add(label)
            if (installed != methods.size) {
                HookErrorStore.w(SOURCE, "Partially hooked $label: $installed/${methods.size}")
            }
        }
    }

    private fun hookAppsFilter33Plus(hooked: MutableList<String>) {
        val cls = XposedApi.findClassIfExists("com.android.server.pm.AppsFilterImpl", classLoader)
        if (cls == null) {
            HookErrorStore.e(SOURCE, "Class com.android.server.pm.AppsFilterImpl not found")
            return
        }
        val callback = object : SafeMethodHook(SOURCE) {
            override fun beforeHook(param: SafeMethodHook.HookParam) {
                val callingUid = param.args.getOrNull(1) as? Int ?: return
                val callerPackages = getCallerPackages(callingUid) ?: return
                val target = param.args.getOrNull(3) ?: return
                val targetPackage = extractPackageName(target) ?: return
                if (shouldHidePackage(callingUid, callerPackages, targetPackage)) {
                    param.result = true
                }
            }
        }
        hookSelectedMethods(
            cls,
            "shouldFilterApplication",
            "AppsFilterImpl.shouldFilterApplication",
            hooked,
            { method -> if (isAppsFilter33PlusSignature(method)) 100 else 0 },
            callback,
        )
    }

    private fun hookAppsFilter30(hooked: MutableList<String>) {
        val cls = XposedApi.findClassIfExists("com.android.server.pm.AppsFilter", classLoader)
        if (cls == null) {
            HookErrorStore.e(SOURCE, "Class com.android.server.pm.AppsFilter not found")
            return
        }
        val callback = object : SafeMethodHook(SOURCE) {
            override fun beforeHook(param: SafeMethodHook.HookParam) {
                val callingUid = param.args.getOrNull(0) as? Int ?: return
                val callerPackages = getCallerPackages(callingUid) ?: return
                val target = param.args.getOrNull(2) ?: return
                val targetPackage = extractPackageName(target) ?: return
                if (shouldHidePackage(callingUid, callerPackages, targetPackage)) {
                    param.result = true
                }
            }
        }
        hookSelectedMethods(
            cls,
            "shouldFilterApplication",
            "AppsFilter.shouldFilterApplication",
            hooked,
            { method -> if (isAppsFilter30Signature(method)) 100 else 0 },
            callback,
        )
    }

    private fun hookArchivedPackageInternal(hooked: MutableList<String>) {
        val cls = XposedApi.findClassIfExists("com.android.server.pm.PackageManagerService", classLoader)
        if (cls == null) {
            HookErrorStore.e(SOURCE, "Class com.android.server.pm.PackageManagerService not found")
            return
        }
        val callback = object : SafeMethodHook(SOURCE) {
            override fun beforeHook(param: SafeMethodHook.HookParam) {
                val callingUid = Binder.getCallingUid()
                val callerPackages = getCallerPackages(callingUid) ?: return
                val targetPackage = param.args.getOrNull(0) as? String ?: return
                if (shouldHidePackage(callingUid, callerPackages, targetPackage)) {
                    param.result = null
                }
            }
        }
        hookSelectedMethods(
            cls,
            "getArchivedPackageInternal",
            "PackageManagerService.getArchivedPackageInternal",
            hooked,
            { method -> if (isArchivedPackageInternalSignature(method)) 100 else 0 },
            callback,
        )
    }

    private fun hookPmsLegacy(hooked: MutableList<String>) {
        val cls = XposedApi.findClassIfExists("com.android.server.pm.PackageManagerService", classLoader)
        if (cls == null) {
            HookErrorStore.e(SOURCE, "Class com.android.server.pm.PackageManagerService not found")
            return
        }
        val filterCallback = object : SafeMethodHook(SOURCE) {
            override fun beforeHook(param: SafeMethodHook.HookParam) {
                val callingUid = param.args.getOrNull(1) as? Int ?: return
                val callerPackages = getCallerPackages(callingUid) ?: return
                val target = param.args.getOrNull(0) ?: return
                val targetPackage = extractPackageName(target) ?: return
                if (shouldHidePackage(callingUid, callerPackages, targetPackage)) {
                    param.result = true
                }
            }
        }
        hookSelectedMethods(
            cls,
            "filterAppAccessLPr",
            "PackageManagerService.filterAppAccessLPr",
            hooked,
            { method ->
                if (!isFilterAppAccessSignature(method)) {
                    0
                } else if (method.parameterCount == 5) {
                    100
                } else {
                    90
                }
            },
            filterCallback,
        )

        val resolutionCallback = object : SafeMethodHook(SOURCE) {
            override fun afterHook(param: SafeMethodHook.HookParam) {
                val callingUid = param.args.getOrNull(3) as? Int ?: return
                val callerPackages = getCallerPackages(callingUid) ?: return
                val rawResult = param.result ?: return
                when (rawResult) {
                    is MutableCollection<*> -> {
                        val iterator = rawResult.iterator()
                        while (iterator.hasNext()) {
                            val info = iterator.next() as? ResolveInfo ?: continue
                            val targetPackage = resolvePackageName(info)
                            if (targetPackage != null &&
                                shouldHidePackage(callingUid, callerPackages, targetPackage)
                            ) {
                                iterator.remove()
                            }
                        }
                    }
                    is List<*> -> {
                        val filtered = rawResult.filterNot { item ->
                            val info = item as? ResolveInfo ?: return@filterNot false
                            val targetPackage = resolvePackageName(info) ?: return@filterNot false
                            shouldHidePackage(callingUid, callerPackages, targetPackage)
                        }
                        param.result = filtered
                    }
                }
            }
        }
        hookSelectedMethods(
            cls,
            "applyPostResolutionFilter",
            "PackageManagerService.applyPostResolutionFilter",
            hooked,
            { method ->
                if (!isPostResolutionFilterSignature(method)) {
                    0
                } else if (method.parameterCount == 7) {
                    100
                } else {
                    90
                }
            },
            resolutionCallback,
        )
    }

    private fun resolvePackageName(info: ResolveInfo): String? = with(info) {
        activityInfo?.packageName
            ?: serviceInfo?.packageName
            ?: providerInfo?.packageName
            ?: resolvePackageName
    }

    private fun getCallerPackages(callingUid: Int): List<String>? {
        if (callingUid < Process.FIRST_APPLICATION_UID) {
            return null
        }
        if (!PrivilegeSettingsStore.shouldHideUid(callingUid)) {
            return null
        }
        val packages = VpnAppStore.getPackagesForUid(callingUid)
        if (packages.isEmpty()) {
            return null
        }
        if (packages.contains(BuildConfig.APPLICATION_ID)) {
            return null
        }
        return packages
    }

    private fun shouldHidePackage(
        callingUid: Int,
        callerPackages: List<String>,
        targetPackage: String,
    ): Boolean {
        if (callerPackages.contains(targetPackage)) {
            return false
        }
        // Optional Apps role: hide THIS client from hide-target observers only.
        if (isSelfClientPackage(targetPackage)) {
            if (!PrivilegeSettingsStore.isEnabled() || !PrivilegeSettingsStore.shouldHideSelfPackage()) {
                return false
            }
            val callerSelected = PrivilegeSettingsStore.isUidSelected(callingUid) ||
                callerPackages.any { PrivilegeSettingsStore.isPackageSelected(it) }
            return callerSelected
        }
        val userId = callingUid / PER_USER_RANGE
        if (!VpnAppStore.isVpnPackage(targetPackage, userId)) {
            return false
        }
        // Other VPN-manager packages: only while hidevpn master switch is on.
        return PrivilegeSettingsStore.isEnabled()
    }

    private fun isSelfClientPackage(packageName: String): Boolean {
        return packageName == BuildConfig.APPLICATION_ID ||
            packageName == "com.v2ray.ang" ||
            packageName == "com.v2ray.ang.fdroid"
    }

    private fun extractPackageName(arg: Any?): String? {
        if (arg == null) return null
        val argClass = arg.javaClass
        try {
            val method = packageNameMethods.find(argClass)
            if (method != null) {
                val result = method.invoke(arg) as String?
                if (!result.isNullOrEmpty()) {
                    return result
                }
            }
        } catch (e: Throwable) {
            HookErrorStore.w(SOURCE, "extractPackageName via getPackageName() failed for ${argClass.name}", e)
        }
        for (field in fallbackPackageNameFields(argClass)) {
            try {
                val result = field.get(arg) as String?
                if (!result.isNullOrEmpty()) {
                    return result
                }
            } catch (e: Throwable) {
                HookErrorStore.w(SOURCE, "extractPackageName via field ${field.name} failed for ${argClass.name}", e)
            }
        }
        HookErrorStore.w(SOURCE, "extractPackageName failed for ${argClass.name}")
        return null
    }

    private fun fallbackPackageNameFields(argClass: Class<*>): List<Field> {
        packageNameFields[argClass]?.let { return it }
        val found = ArrayList<Field>(FALLBACK_PACKAGE_NAME_FIELDS.size)
        for (name in FALLBACK_PACKAGE_NAME_FIELDS) {
            XposedApi.findFieldIfExists(argClass, name)?.let { found.add(it) }
        }
        if (found.isEmpty()) return emptyList()
        val immutable = found.toList()
        return packageNameFields.putIfAbsent(argClass, immutable) ?: immutable
    }
}
