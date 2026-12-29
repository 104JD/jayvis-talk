package com.jayvis.talk.core

import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Runs a blocking operation without letting a stuck call occupy the caller's worker forever. */
object BoundedCall {
    class Handle {
        @Volatile var cancelled = false
            private set
        private val actions = mutableListOf<() -> Unit>()

        fun onCancel(action: () -> Unit) {
            val runNow = synchronized(this) {
                if (cancelled) true else {
                    actions.add(action)
                    false
                }
            }
            if (runNow) runBackground(action)
        }

        fun cancel() {
            val pending = synchronized(this) {
                cancelled = true
                actions.toList().also { actions.clear() }
            }
            pending.forEach { runBackground(it) }
        }
    }

    class CancelledException : RuntimeException("Request cancelled")
    class DeadlineException : java.net.SocketTimeoutException("Operation did not finish within the time limit")

    private val local = ThreadLocal<Handle?>()
    private val active = AtomicInteger(0)

    fun current(): Handle? = local.get()

    fun check() {
        if (local.get()?.cancelled == true || Thread.currentThread().isInterrupted) throw CancelledException()
    }

    private fun runBackground(action: () -> Unit) {
        Thread({ try { action() } catch (_: Throwable) {} }, "Jayvis-Cancel").apply {
            isDaemon = true
            start()
        }
    }

    fun <T> run(timeoutMs: Long, onStart: (Handle) -> Unit = {}, block: () -> T): T {
        if (active.get() >= 8) throw DeadlineException()
        val handle = Handle()
        onStart(handle)
        active.incrementAndGet()
        val task = FutureTask<T> {
            local.set(handle)
            try {
                check()
                block()
            } finally {
                local.remove()
            }
        }
        val thread = Thread({
            try { task.run() } finally { active.decrementAndGet() }
        }, "Jayvis-BoundedCall")
        thread.isDaemon = true
        thread.start()
        try {
            return task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            handle.cancel()
            task.cancel(true)
            throw DeadlineException()
        } catch (e: InterruptedException) {
            handle.cancel()
            task.cancel(true)
            Thread.currentThread().interrupt()
            throw CancelledException()
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is Exception) throw cause
            if (cause is Error) throw cause
            throw e
        }
    }
}
