package com.taxioo.sharedbudget

import java.net.URI
import java.net.URISyntaxException

internal object LedgerAddress {
    private const val HOST = "htseo-back.github.io"
    private const val ROOT = "/shared-budget/"
    const val HOME = "https://$HOST$ROOT"
    private val encodedSeparator = Regex("%(?:2e|2f|5c|25|00)", RegexOption.IGNORE_CASE)

    fun allows(address: String?): Boolean {
        if (address == null) return false
        val uri = try { URI(address) } catch (_: URISyntaxException) { return false }
        if (!uri.scheme.equals("https", true) || !uri.host.equals(HOST, true) || uri.rawUserInfo != null) return false
        if (!uri.rawAuthority.equals(HOST, true) && !uri.rawAuthority.equals("$HOST:443", true)) return false
        val path = uri.rawPath ?: return false
        return path.startsWith(ROOT) && !encodedSeparator.containsMatchIn(path) &&
            path.split('/').none { it == ".." || it == "." }
    }
}

/** 품목 창의 "쿠팡에서 찾기" 링크. 이 쇼핑몰들의 검색 주소만 휴대폰의 브라우저나 쇼핑 앱으로 넘긴다. */
internal object ShopSearchAddress {
    private val pages = mapOf(
        "m.coupang.com" to "/nm/search",
        "m.search.naver.com" to "/search.naver",
        "search.11st.co.kr" to "/MW/search",
        "m.gmarket.co.kr" to "/n/search",
        "m.auction.co.kr" to "/n/search",
    )

    fun allows(address: String?): Boolean {
        if (address == null) return false
        val uri = try { URI(address) } catch (_: URISyntaxException) { return false }
        return uri.scheme.equals("https", true) && uri.rawAuthority != null &&
            pages[uri.rawAuthority.lowercase()] == uri.rawPath
    }
}
