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

    @Test fun shopSearchOpensOnlyTheKnownSearchPages() {
        for (address in listOf("https://m.coupang.com/nm/search?q=%EC%9A%B0%EC%9C%A0",
            "https://m.search.naver.com/search.naver?query=a", "https://search.11st.co.kr/MW/search?searchKeyword=a",
            "https://m.gmarket.co.kr/n/search?keyword=a", "https://m.auction.co.kr/n/search?keyword=a")) {
            assertTrue(address, ShopSearchAddress.allows(address))
            assertFalse(address, LedgerAddress.allows(address))
        }
        for (address in listOf(null, "", "http://m.coupang.com/nm/search?q=a", "https://m.coupang.com/", "https://m.coupang.com/nm/search/../cart",
            "https://m.coupang.com.example.com/nm/search?q=a", "https://user@m.coupang.com/nm/search?q=a",
            "https://m.coupang.com:8443/nm/search?q=a", "intent://m.coupang.com/nm/search#Intent;end", LedgerAddress.HOME))
            assertFalse(address.toString(), ShopSearchAddress.allows(address))
    }
}
