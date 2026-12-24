package com.taxioo.sharedbudget

import org.junit.Assert.*
import org.junit.Test

class PhoneScriptTest {
    @Test fun parsesJavascriptStringsAndNeverEchoesUnexpectedValues() {
        assertEquals(PhoneResult.Pending, PhoneScript.parse("\"pending\""))
        assertEquals("SB1.dGVzdA==", (PhoneScript.parse("\"SB1.dGVzdA==\"") as PhoneResult.Code).value)
        assertEquals("SB1.dGVzdA", (PhoneScript.parse("\"SB1\\u002edGVzdA\"") as PhoneResult.Code).value)
        for (message in listOf("login", "unsupported", "failed")) {
            assertEquals(message, (PhoneScript.parse("\"$message\"") as PhoneResult.Failure).reason)
        }
        for (raw in listOf(null, "null", "undefined", "\"\"", "SB1.dGVzdA", "{}", "[]", "1",
            "\"SB1.\"", "\"SB1.space here\"", "\"login\"extra", "\"error SB1.dGVzdA\"",
            "\"SB1." + "A".repeat(16_381) + "\"")) {
            assertEquals("failed", (PhoneScript.parse(raw) as PhoneResult.Failure).reason)
        }
    }

    @Test fun scriptsPinThePageAndClearOnlyTheirOwnResult() {
        val url = LedgerAddress.HOME + "?test=1"
        val start = PhoneScript.start(7, url)
        val read = PhoneScript.read(7, url)
        assertTrue(start.contains("window.sharedBudgetPhone.connect()"))
        assertTrue(start.contains("location.href"))
        assertTrue(start.contains("window.__sharedBudgetResult === slot"))
        assertTrue(read.contains("location.href"))
        assertTrue(read.contains("slot?.id !== 7"))
        assertTrue(read.contains("delete window.__sharedBudgetResult"))
        assertTrue(PhoneScript.clear(7).contains("id === 7"))
        assertFalse(start.contains("console."))
    }
}
