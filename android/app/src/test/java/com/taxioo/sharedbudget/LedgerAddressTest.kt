package com.taxioo.sharedbudget

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerAddressTest {
    @Test fun allowsOnlyLedgerDocumentsOnTheHttpsOrigin() {
        for (address in listOf(LedgerAddress.HOME, LedgerAddress.HOME + "index.html?month=12#settings",
            "HTTPS://HTSEO-BACK.GITHUB.IO:443/shared-budget/a/b")) {
            assertTrue(address, LedgerAddress.allows(address))
        }
        for (address in listOf(null, "", "invalid url", "file:///shared-budget/", "javascript:void(0)",
            "http://htseo-back.github.io/shared-budget/", "https://htseo-back.github.io:8443/shared-budget/",
            "https://test@htseo-back.github.io/shared-budget/", "https://@htseo-back.github.io/shared-budget/",
            "https://htseo-back.github.io@example.invalid/shared-budget/", "https://htseo-back.github.io.example.invalid/shared-budget/",
            "https://other.htseo-back.github.io/shared-budget/", "https://htseo-back.github.io/shared-budget",
            "https://htseo-back.github.io/shared-budget-other/", "https://htseo-back.github.io/other/?q=/shared-budget/")) {
            assertFalse(LedgerAddress.allows(address))
        }
    }

    @Test fun traversalAndEncodedPathSeparatorsCannotEscapeTheLedger() {
        for (path in listOf("..", "../other", "sub/../../other", "%2e%2E/other", ".%2e/other",
            "%2e./other", "%252e%252e/other", "..%2Fother", "..%5cother", "..\\other", "%00")) {
            assertFalse(path, LedgerAddress.allows(LedgerAddress.HOME + path))
        }
    }
}
