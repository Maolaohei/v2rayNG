package com.v2ray.ang.xposed.hooks

import android.util.Log
import com.v2ray.ang.xposed.HookErrorStore
import io.github.libxposed.api.XposedInterface
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import java.lang.reflect.Executable

class SafeMethodHookTest {
    @BeforeEach
    fun clearErrorsBefore() {
        HookErrorStore.clear()
    }

    @AfterEach
    fun clearErrorsAfter() {
        HookErrorStore.clear()
    }

    @Test
    fun proceedExceptionIsPropagatedOnceWithoutReplayingOriginal() = withMockedAndroidLog {
        val original = IllegalStateException("original failure")
        val chain = FakeChain(failure = original)
        var afterCalls = 0
        var throwableSeenByAfter: Throwable? = null
        val hook = object : SafeMethodHook(SOURCE) {
            override fun afterHook(param: SafeMethodHook.HookParam) {
                afterCalls++
                throwableSeenByAfter = param.throwable
            }
        }

        val thrown = assertThrows(IllegalStateException::class.java) {
            hook.interceptModern(chain)
        }

        assertSame(original, thrown)
        assertSame(original, throwableSeenByAfter)
        assertEquals(1, chain.proceedCalls)
        assertEquals(1, afterCalls)
        assertTrue(HookErrorStore.snapshot().isEmpty())
    }

    @Test
    fun afterHookExceptionDoesNotReplayAndKeepsProceedResult() = withMockedAndroidLog {
        val chain = FakeChain(result = "original-result")
        val afterFailure = IllegalStateException("after failed")
        var afterCalls = 0
        val hook = object : SafeMethodHook(SOURCE) {
            override fun afterHook(param: SafeMethodHook.HookParam) {
                afterCalls++
                param.result = "partial-override"
                throw afterFailure
            }
        }

        val value = hook.interceptModern(chain)

        assertEquals("original-result", value)
        assertEquals(1, chain.proceedCalls)
        assertEquals(1, afterCalls)
        assertEquals(1, HookErrorStore.snapshot().count { it.message.contains("afterHook error #1") })
    }

    @Test
    fun afterHookExceptionAfterProceedFailureKeepsOriginalException() = withMockedAndroidLog {
        val original = IllegalArgumentException("original failure")
        val chain = FakeChain(failure = original)
        var afterCalls = 0
        val hook = object : SafeMethodHook(SOURCE) {
            override fun afterHook(param: SafeMethodHook.HookParam) {
                afterCalls++
                param.result = "partial-override"
                throw IllegalStateException("after failed")
            }
        }

        val thrown = assertThrows(IllegalArgumentException::class.java) {
            hook.interceptModern(chain)
        }

        assertSame(original, thrown)
        assertEquals(1, chain.proceedCalls)
        assertEquals(1, afterCalls)
        assertEquals(1, HookErrorStore.snapshot().count { it.message.contains("afterHook error #1") })
    }

    @Test
    fun beforeHookExceptionFallsBackToOriginalExactlyOnce() = withMockedAndroidLog {
        val chain = FakeChain(result = "original-result")
        var afterCalls = 0
        val beforeFailure = IllegalStateException("before failed")
        val hook = object : SafeMethodHook(SOURCE) {
            override fun beforeHook(param: SafeMethodHook.HookParam) {
                param.result = "partial-early-result"
                throw beforeFailure
            }

            override fun afterHook(param: SafeMethodHook.HookParam) {
                afterCalls++
            }
        }

        val value = hook.interceptModern(chain)

        assertEquals("original-result", value)
        assertEquals(1, chain.noArgProceedCalls)
        assertEquals(0, chain.argsProceedCalls)
        assertEquals(0, afterCalls)
        assertEquals(1, HookErrorStore.snapshot().count { it.message.contains("beforeHook error #1") })
    }

    @Test
    fun normalHookProceedsOnceAndAfterHookCanOverrideResult() = withMockedAndroidLog {
        val chain = FakeChain(result = "original-result")
        var beforeCalls = 0
        var afterCalls = 0
        var resultSeenByAfter: Any? = null
        val hook = object : SafeMethodHook(SOURCE) {
            override fun beforeHook(param: SafeMethodHook.HookParam) {
                beforeCalls++
            }

            override fun afterHook(param: SafeMethodHook.HookParam) {
                afterCalls++
                resultSeenByAfter = param.result
                param.result = "after-override"
            }
        }

        val value = hook.interceptModern(chain)

        assertEquals("after-override", value)
        assertEquals("original-result", resultSeenByAfter)
        assertEquals(1, beforeCalls)
        assertEquals(1, afterCalls)
        assertEquals(1, chain.proceedCalls)
        assertTrue(HookErrorStore.snapshot().isEmpty())
    }

    @Test
    fun earlyResultSkipsProceedAndAfterHookCanKeepOrOverrideIt() = withMockedAndroidLog {
        val chain = FakeChain(result = "original-result")
        var afterCalls = 0
        val hook = object : SafeMethodHook(SOURCE) {
            override fun beforeHook(param: SafeMethodHook.HookParam) {
                param.result = "early-result"
            }

            override fun afterHook(param: SafeMethodHook.HookParam) {
                afterCalls++
            }
        }

        assertEquals("early-result", hook.interceptModern(chain))
        assertEquals(0, chain.proceedCalls)
        assertEquals(1, afterCalls)

        var afterResult: Any? = null
        val overridingHook = object : SafeMethodHook(SOURCE) {
            override fun beforeHook(param: SafeMethodHook.HookParam) {
                param.result = "early-result"
            }

            override fun afterHook(param: SafeMethodHook.HookParam) {
                param.result = "after-early-override"
                afterResult = param.result
            }
        }

        assertEquals("after-early-override", overridingHook.interceptModern(chain))
        assertEquals("after-early-override", afterResult)
        assertEquals(0, chain.proceedCalls)
    }

    @Test
    fun earlyThrowableSkipsProceedAndIsPropagatedOnce() = withMockedAndroidLog {
        val original = IllegalStateException("early throwable")
        val chain = FakeChain(result = "must-not-run")
        var afterCalls = 0
        var seenByAfter: Throwable? = null
        val hook = object : SafeMethodHook(SOURCE) {
            override fun beforeHook(param: SafeMethodHook.HookParam) {
                param.throwable = original
            }

            override fun afterHook(param: SafeMethodHook.HookParam) {
                afterCalls++
                seenByAfter = param.throwable
            }
        }

        val thrown = assertThrows(IllegalStateException::class.java) {
            hook.interceptModern(chain)
        }

        assertSame(original, thrown)
        assertSame(original, seenByAfter)
        assertEquals(0, chain.proceedCalls)
        assertEquals(1, afterCalls)
    }

    @Test
    fun afterHookCanOverrideProceedFailureWithResult() = withMockedAndroidLog {
        val original = IllegalStateException("original failure")
        val chain = FakeChain(failure = original)
        val hook = object : SafeMethodHook(SOURCE) {
            override fun afterHook(param: SafeMethodHook.HookParam) {
                param.result = "recovered"
            }
        }

        assertEquals("recovered", hook.interceptModern(chain))
        assertEquals(1, chain.proceedCalls)
        assertTrue(HookErrorStore.snapshot().isEmpty())
    }

    @Test
    fun afterHookCanOverrideProceedResultWithThrowable() = withMockedAndroidLog {
        val replacement = IllegalStateException("replacement")
        val chain = FakeChain(result = "original-result")
        val hook = object : SafeMethodHook(SOURCE) {
            override fun afterHook(param: SafeMethodHook.HookParam) {
                param.throwable = replacement
            }
        }

        val thrown = assertThrows(IllegalStateException::class.java) {
            hook.interceptModern(chain)
        }

        assertSame(replacement, thrown)
        assertEquals(1, chain.proceedCalls)
    }

    @Test
    fun argOverrideStillPassesChangedArgsOnce() = withMockedAndroidLog {
        val chain = FakeChain(result = "changed-result", argsList = listOf("original-arg"))
        val hook = object : SafeMethodHook(SOURCE) {
            override fun beforeHook(param: SafeMethodHook.HookParam) {
                param.setArg(0, "changed-arg")
            }
        }

        assertEquals("changed-result", hook.interceptModern(chain))
        assertEquals(0, chain.noArgProceedCalls)
        assertEquals(1, chain.argsProceedCalls)
        assertEquals(listOf("changed-arg"), chain.lastArgs)
    }

    @Test
    fun afterHookFailureKeepsResultEvenWhenErrorLoggingThrows() {
        val chain = FakeChain(result = "original-result")
        val hook = object : SafeMethodHook(SOURCE) {
            override fun afterHook(param: SafeMethodHook.HookParam) {
                throw IllegalStateException("after failed")
            }
        }

        assertEquals("original-result", hook.interceptModern(chain))
        assertEquals(1, chain.proceedCalls)
    }

    private inline fun withMockedAndroidLog(block: () -> Unit) {
        mockStatic(Log::class.java).use { log ->
            log.`when`<String> { Log.getStackTraceString(any()) }.thenReturn("stack")
            block()
        }
    }

    private class FakeChain(
        private val result: Any? = null,
        private val failure: Throwable? = null,
        private val argsList: List<Any?> = emptyList(),
    ) : XposedInterface.Chain {
        var noArgProceedCalls = 0
        var argsProceedCalls = 0
        var lastArgs: List<Any?>? = null
        val proceedCalls: Int get() = noArgProceedCalls + argsProceedCalls

        override fun getExecutable(): Executable = Any::class.java.getDeclaredMethod("toString")

        override fun getThisObject(): Any? = null

        override fun getArgs(): List<Any?> = argsList

        override fun getArg(index: Int): Any? = argsList[index]

        override fun proceed(): Any? {
            noArgProceedCalls++
            failure?.let { throw it }
            return result
        }

        override fun proceed(args: Array<out Any?>): Any? {
            argsProceedCalls++
            lastArgs = args.toList()
            failure?.let { throw it }
            return result
        }

        override fun proceedWith(thisObject: Any): Any? = proceed()

        override fun proceedWith(thisObject: Any, args: Array<out Any?>): Any? = proceed(args)
    }

    private companion object {
        const val SOURCE = "SafeMethodHookTest"
    }
}
