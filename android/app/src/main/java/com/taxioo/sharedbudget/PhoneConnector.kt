package com.taxioo.sharedbudget

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import org.json.JSONObject
import org.json.JSONTokener

internal sealed interface PhoneResult {
    object Pending : PhoneResult
    class Code(val value: String) : PhoneResult
    class Failure(val reason: String) : PhoneResult
}

internal object PhoneScript {
    private val code = Regex("""SB1\.[A-Za-z0-9_-]+={0,2}""")

    fun start(id: Long, address: String) = """
        (() => {
          if (location.href !== ${JSONObject.quote(address)}) return 'failed';
          if (typeof window.sharedBudgetPhone?.connect !== 'function') return 'unsupported';
          const slot = { id: $id, result: 'pending' };
          window.__sharedBudgetResult = slot;
          const finish = value => {
            if (window.__sharedBudgetResult === slot) slot.result = value;
          };
          Promise.resolve().then(() => window.sharedBudgetPhone.connect()).then(
            code => finish(typeof code === 'string' && code.startsWith('SB1.') ? code : 'failed'),
            error => finish(error?.message === 'login' ? 'login' : 'failed')
          );
          return 'pending';
        })()
    """.trimIndent()

    fun read(id: Long, address: String) = """
        (() => {
          if (location.href !== ${JSONObject.quote(address)}) return 'failed';
          const slot = window.__sharedBudgetResult;
          if (slot?.id !== $id) return 'failed';
          if (slot.result === 'pending') return 'pending';
          delete window.__sharedBudgetResult;
          return slot.result;
        })()
    """.trimIndent()

    fun clear(id: Long) = "if (window.__sharedBudgetResult?.id === $id) delete window.__sharedBudgetResult;"

    fun parse(raw: String?): PhoneResult {
        val failed = PhoneResult.Failure("failed")
        if (raw == null || raw.length > 16_386 || !raw.startsWith('"')) return failed
        val result = try {
            val reader = JSONTokener(raw)
            val text = reader.nextValue() as? String ?: return failed
            if (reader.nextClean() != '\u0000') return failed
            text
        } catch (_: Exception) { return failed }
        return when (result) {
            "pending" -> PhoneResult.Pending
            "login", "unsupported" -> PhoneResult.Failure(result)
            else -> if (code.matches(result)) PhoneResult.Code(result) else failed
        }
    }
}

internal class PhoneConnector(
    private val ledger: WebView,
    private val app: App,
    private val completed: (Boolean, String) -> Unit,
) {
    private class Attempt(val id: Long) {
        var address: String? = null
        @Volatile var cancelled = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private var serial = 0L
    private var current: Attempt? = null
    private var closed = false
    private val timeout = Runnable { finish("failed") }

    fun connect(ready: Boolean, load: () -> Unit) {
        if (closed || current != null) return
        current = Attempt(++serial)
        if (ready) pageReady() else {
            handler.postDelayed(timeout, 15_000)
            load()
        }
    }

    fun pageReady() {
        val attempt = current ?: return
        if (attempt.address != null) return
        val address = ledger.url
        if (address == null || !LedgerAddress.allows(address)) return finish("failed")
        attempt.address = address
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 20_000)
        evaluate(attempt, PhoneScript.start(attempt.id, address))
    }

    fun pageStarted() {
        // 같은 주소를 새로 불러와도 이전 문서의 연결 결과는 쓰지 않는다.
        if (current?.address != null) finish("failed")
    }

    fun addressChanged(address: String?) {
        val expected = current?.address ?: return
        if (expected != address || !LedgerAddress.allows(address)) finish("failed")
    }

    fun pageFailed() = finish("failed")

    private fun stillCurrent(attempt: Attempt): Boolean {
        if (closed || current !== attempt) return false
        addressChanged(ledger.url)
        return current === attempt
    }

    private fun evaluate(attempt: Attempt, script: String) {
        if (!stillCurrent(attempt)) return
        ledger.evaluateJavascript(script) { raw ->
            if (!stillCurrent(attempt)) return@evaluateJavascript
            when (val result = PhoneScript.parse(raw)) {
                PhoneResult.Pending -> handler.postDelayed({
                    evaluate(attempt, PhoneScript.read(attempt.id, checkNotNull(attempt.address)))
                }, 300)
                is PhoneResult.Failure -> finish(result.reason)
                is PhoneResult.Code -> save(attempt, result.value)
            }
        }
    }

    private fun save(attempt: Attempt, code: String) {
        handler.removeCallbacks(timeout)
        app.worker.execute {
            if (attempt.cancelled) return@execute
            val saved = runCatching { app.store.setConnection(code) }.isSuccess
            if (saved) app.requestSync()
            handler.post {
                if (stillCurrent(attempt)) finish(if (saved) "" else "failed")
            }
        }
    }

    private fun finish(message: String) {
        val attempt = current ?: return
        current = null
        attempt.cancelled = true
        handler.removeCallbacksAndMessages(null)
        if (attempt.address != null && LedgerAddress.allows(ledger.url)) {
            ledger.evaluateJavascript(PhoneScript.clear(attempt.id), null)
        }
        if (!closed) completed(message.isEmpty(), message)
    }

    fun close() {
        closed = true
        finish("failed")
    }
}
