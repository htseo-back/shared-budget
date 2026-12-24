package com.taxioo.sharedbudget

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal class AppWorker(private val send: () -> Unit) : AutoCloseable {
    @Volatile private var workerThread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "shared-budget").also { workerThread = it }
    }
    private val syncQueued = AtomicBoolean()

    fun execute(action: () -> Unit) {
        // submit은 작업 실패를 Future에 담아 다음 작업과 앱에 전파하지 않는다.
        executor.submit { action() }
    }

    fun requestSync() {
        if (!syncQueued.compareAndSet(false, true)) return
        execute {
            // 전송 중에 온 요청은 같은 줄 맨 뒤에 한 번 더 예약한다.
            syncQueued.set(false)
            send()
        }
    }

    fun await(timeoutMillis: Long = 20_000, action: () -> Unit): Boolean {
        if (Thread.currentThread() === workerThread) {
            action()
            return true
        }
        val task = executor.submit { action() }
        return try {
            task.get(timeoutMillis, TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            task.cancel(false)
            false
        }
    }

    override fun close() = executor.shutdown()
}
