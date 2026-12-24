package com.taxioo.sharedbudget

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppWorkerTest {
    @Test fun requestsDuringSendAreCombinedAndSurviveAnException() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        AppWorker {
            if (calls.incrementAndGet() == 1) {
                started.countDown()
                release.await(3, TimeUnit.SECONDS)
                error("테스트 오류")
            }
        }.use { worker ->
            worker.requestSync()
            assertTrue(started.await(3, TimeUnit.SECONDS))
            repeat(10) { worker.requestSync() }
            release.countDown()
            assertTrue(worker.await { })
            assertEquals(2, calls.get())
        }
    }

    @Test fun nestedWaitRunsInlineAndExpiredQueuedTaskIsNotRunLater() {
        val release = CountDownLatch(1)
        val calls = mutableListOf<Int>()
        AppWorker {}.use { worker ->
            worker.execute { release.await(3, TimeUnit.SECONDS) }
            assertFalse(worker.await(10) { calls.add(0) })
            release.countDown()
            assertTrue(worker.await {
                calls.add(1)
                assertTrue(worker.await { calls.add(2) })
                calls.add(3)
            })
            assertEquals(listOf(1, 2, 3), calls)
        }
    }
}
