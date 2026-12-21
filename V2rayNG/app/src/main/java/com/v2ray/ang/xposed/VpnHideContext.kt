package com.v2ray.ang.xposed

import android.os.Binder
import android.os.Process
import java.util.ArrayDeque

/**
 * Callback / parcel context for hidevpn.
 * During ConnectivityService callback dispatch, Binder calling uid is system_server.
 * Stash the real recipient uid so sanitize hooks still apply.
 */
object VpnHideContext {
    /**
     * Opaque token for one nested [pushTargetUid] frame.
     * Restoring is token-checked, so repeated or stale cleanup cannot pop another frame.
     */
    class TargetUidScope internal constructor()

    private class Frame(
        var uid: Int,
        val scope: TargetUidScope?,
    )

    private val frames = ThreadLocal<ArrayDeque<Frame>>()

    private fun stackForWrite(): ArrayDeque<Frame> {
        var stack = frames.get()
        if (stack == null) {
            stack = ArrayDeque()
            frames.set(stack)
        }
        return stack
    }

    private fun removeIfEmpty(stack: ArrayDeque<Frame>) {
        if (stack.isEmpty()) {
            frames.remove()
        }
    }

    /**
     * Sets the current target uid, preserving the legacy flat set/consume/clear behaviour.
     * Hooks that need nested restoration should use [pushTargetUid] + [restoreTargetUid].
     */
    fun setTargetUid(uid: Int) {
        val stack = stackForWrite()
        val top = stack.peekLast()
        if (top == null) {
            stack.addLast(Frame(uid, null))
        } else {
            top.uid = uid
        }
    }

    /**
     * Pushes a nested target uid and returns its restoration token.
     * Pair with [restoreTargetUid] in a finally block on the same thread.
     */
    fun pushTargetUid(uid: Int): TargetUidScope {
        val scope = TargetUidScope()
        stackForWrite().addLast(Frame(uid, scope))
        return scope
    }

    /**
     * Pops the frame created by [pushTargetUid] when [scope] is the current top frame,
     * restoring the previous nested value or clearing the thread-local at the root.
     * Stale, repeated, out-of-order, or cross-thread restores are no-ops.
     */
    fun restoreTargetUid(scope: TargetUidScope) {
        val stack = frames.get() ?: return
        val top = stack.peekLast() ?: return
        if (top.scope !== scope) return
        stack.removeLast()
        removeIfEmpty(stack)
    }

    fun peekTargetUid(): Int? = frames.get()?.peekLast()?.uid

    /**
     * Returns and removes the current (top) target uid frame.
     * A single legacy set is cleared completely; a nested scope reveals its outer frame.
     */
    fun consumeTargetUid(): Int? {
        val stack = frames.get() ?: return null
        val removed = stack.pollLast() ?: return null
        removeIfEmpty(stack)
        return removed.uid
    }

    /** Clears every target uid frame on the current thread. */
    fun clear() {
        frames.remove()
    }

    fun effectiveCallerUid(binderUid: Int = Binder.getCallingUid()): Int {
        if (binderUid != Process.SYSTEM_UID && binderUid != 0) {
            return binderUid
        }
        return peekTargetUid() ?: binderUid
    }
}
