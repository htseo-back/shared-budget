package com.taxioo.budgetcollector.core

import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import org.json.JSONObject

class ConnectionCode private constructor(val url: String, val key: String, val token: String) {
    override fun toString() = "ConnectionCode(redacted)"
    companion object {
        const val ERROR = "연결 코드 형식이 맞지 않아요. 웹앱에서 만든 수집 폰 연결 코드를 붙여 넣으세요"
        fun parse(input: String): ConnectionCode {
            try {
                require(input.length <= 16384 && input.startsWith("SB1."))
                val encoded = input.removePrefix("SB1.")
                require(encoded.isNotEmpty() && encoded.matches(Regex("[A-Za-z0-9_-]+={0,2}")))
                val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                val json = JSONObject(decoder.decode(ByteBuffer.wrap(Base64.getUrlDecoder().decode(encoded))).toString())
                require(json.get("u") is String && json.get("k") is String && json.get("t") is String)
                val url = json.getString("u")
                val uri = URI(url)
                require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null)
                require(uri.rawQuery == null && uri.rawFragment == null && uri.rawPath in listOf("", "/"))
                require(uri.port == -1) // host only; never send credentials to another port
                fun credential(name: String): String = json.getString(name).also { value ->
                    require(value.isNotEmpty() && value.none { it.isWhitespace() || it.isISOControl() })
                }
                return ConnectionCode(url.trimEnd('/'), credential("k"), credential("t"))
            } catch (_: Exception) {
                // JSON/URI errors may contain the input. Do not retain their causes.
                throw IllegalArgumentException(ERROR)
            }
        }
    }
}
