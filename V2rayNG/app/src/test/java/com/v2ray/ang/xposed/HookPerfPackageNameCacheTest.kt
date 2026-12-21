package com.v2ray.ang.xposed

import com.v2ray.ang.xposed.hooks.hidevpnapp.GetPackageNameMethodCache
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private class PerfPackageFirst {
    fun getPackageName(): String = "com.example.first"
}

private class PerfPackageSecond {
    fun getPackageName(): String = "com.example.second"
}

private class PerfPackageWithoutGetter {
    @JvmField
    val packageName: String = "com.example.field"
}

class HookPerfPackageNameCacheTest {

    @Test
    fun cacheIsKeyedByConcreteClassAndDoesNotCacheInvocationValues() {
        val cache = GetPackageNameMethodCache()
        val firstClass = PerfPackageFirst::class.java
        val secondClass = PerfPackageSecond::class.java

        val first = cache.find(firstClass)!!
        val second = cache.find(secondClass)!!
        assertEquals(firstClass, first.declaringClass)
        assertEquals(secondClass, second.declaringClass)
        assertEquals("com.example.first", first.invoke(PerfPackageFirst()))
        assertEquals("com.example.second", second.invoke(PerfPackageSecond()))
        assertNull(cache.find(PerfPackageWithoutGetter::class.java))
    }

    @Test
    fun concurrentLookupsNeverCrossWireClasses() {
        val cache = GetPackageNameMethodCache()
        val executor = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            val futures = (0 until 400).map { index ->
                executor.submit(Callable {
                    start.await()
                    val first = index % 2 == 0
                    val targetClass = if (first) PerfPackageFirst::class.java else PerfPackageSecond::class.java
                    val method = cache.find(targetClass)!!
                    val value = method.invoke(if (first) PerfPackageFirst() else PerfPackageSecond())
                    Triple(targetClass, method.declaringClass, value)
                })
            }
            start.countDown()
            futures.forEachIndexed { index, future ->
                val expectedClass = if (index % 2 == 0) PerfPackageFirst::class.java else PerfPackageSecond::class.java
                val expectedPackage = if (index % 2 == 0) "com.example.first" else "com.example.second"
                val (requestedClass, declaringClass, value) = future.get(10, TimeUnit.SECONDS)
                assertEquals(expectedClass, requestedClass)
                assertEquals(expectedClass, declaringClass)
                assertEquals(expectedPackage, value)
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
