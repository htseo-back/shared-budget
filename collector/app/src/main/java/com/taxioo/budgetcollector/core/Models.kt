package com.taxioo.budgetcollector.core

import java.security.MessageDigest
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneId

val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")

data class Shop(val id: String, val label: String, val packageName: String, val supported: Boolean)
object StoreMatcher {
    val stores = listOf(
        Shop("lottemart", "롯데마트", "com.lottemart.lmscp", true),
        Shop("emart", "이마트", "com.emart.today", true),
        Shop("coupang", "쿠팡", "com.coupang.mobile", true),
        Shop("naverpay", "네이버플러스 스토어", "com.navercorp.navershopping", true),
        Shop("11st", "11번가", "com.elevenst", true),
        Shop("gmarket", "G마켓", "com.ebay.kr.gmarket", true),
        Shop("auction", "옥션", "com.ebay.kr.auction", false),
        Shop("baemin", "배달의민족", "com.sampleapp", true),
        Shop("coupangeats", "쿠팡이츠", "com.coupang.mobile.eats", true),
    )
    fun storeOf(merchant: String): String? {
        val s = compact(merchant).lowercase(java.util.Locale.ROOT)
        return when {
            listOf("이마트24", "이마트몰", "에브리데이", "트레이더스", "노브랜드").any { it in s } -> null
            "이마트" in s -> "emart"
            "롯데마트" in s -> "lottemart"
            "쿠팡이츠" in s || "coupangeats" in s -> "coupangeats"
            "쿠팡" in s || "coupang" in s -> "coupang"
            listOf("네이버", "naver", "npay").any { it in s } -> "naverpay"
            "11번가" in s || "11st" in s || "십일번가" in s -> "11st"
            listOf("지마켓", "g마켓", "gmarket").any { it in s } -> "gmarket"
            "옥션" in s || "auction" in s -> "auction"
            listOf("배달의민족", "우아한형제들", "배민", "baemin", "woowa").any { it in s } -> "baemin"
            else -> null
        }
    }
    fun shop(id: String) = stores.first { it.id == id }
}

data class Payment(val id: String, val amount: Int, val merchant: String, val paidAt: OffsetDateTime) {
    override fun toString() = "Payment(redacted)"
}

data class ReceiptLine(
    val lineNo: Int, val kind: String, val name: String, val amount: Int,
    val unitPrice: Int? = null, val quantity: Int? = null, val appliesTo: Int? = null,
) { override fun toString() = "ReceiptLine(redacted)" }

data class Receipt(
    val source: String, val storeLabel: String, val purchasedAt: OffsetDateTime,
    val lines: List<ReceiptLine>, val itemsTotal: Int, val discountTotal: Int,
    val deliveryFee: Int, val adjustTotal: Int, val paidAmount: Int, val rawKey: String,
) {
    fun valid(): Boolean {
        if (StoreMatcher.stores.none { it.id == source } || storeLabel.isBlank() || storeLabel.length > 100 ||
            rawKey.isBlank() || lines.size !in 1..200 || paidAmount <= 0 ||
            itemsTotal < 0 || discountTotal < 0 || deliveryFee < 0) return false
        val items = lines.filter { it.kind == "item" }.map { it.lineNo }.toSet()
        if (items.isEmpty()) return false
        for ((i, line) in lines.withIndex()) {
            if (line.lineNo != i + 1 || line.name.isBlank() || line.name.length > 200 ||
                line.name.any { it.isISOControl() } || line.kind !in setOf("item", "discount", "delivery", "adjust")) return false
            if (line.kind in setOf("item", "delivery") && line.amount < 0) return false
            if (line.kind == "discount" && line.amount > 0) return false
            if (line.kind != "item" && (line.quantity != null || line.unitPrice != null)) return false
            if (line.quantity != null && line.quantity !in 1..9999 || line.unitPrice != null && line.unitPrice < 0) return false
            if (line.kind != "discount" && line.appliesTo != null) return false
            if (line.appliesTo != null && (line.appliesTo !in items || line.appliesTo >= line.lineNo)) return false
            if (line.quantity != null && line.unitPrice != null && line.quantity.toLong() * line.unitPrice != line.amount.toLong()) return false
        }
        fun total(kind: String) = lines.filter { it.kind == kind }.sumOf { it.amount.toLong() }
        return lines.sumOf { it.amount.toLong() } == paidAmount.toLong() &&
            total("item") == itemsTotal.toLong() && -total("discount") == discountTotal.toLong() &&
            total("delivery") == deliveryFee.toLong() && total("adjust") == adjustTotal.toLong()
    }
    override fun toString() = "Receipt(redacted)"
}

internal fun isDateOnlyShop(source: String) = source == "coupang" || source == "gmarket"

fun isOrderShop(source: String) = isDateOnlyShop(source) || source == "naverpay" || source == "11st"
fun isMart(source: String) = source == "lottemart" || source == "emart"
fun hasShopTest(source: String) = isOrderShop(source) || isMart(source)

object PaymentMatcher {
    fun matches(receipt: Receipt, payment: Payment): Boolean {
        if (receipt.paidAmount != payment.amount) return false
        return if (isDateOnlyShop(receipt.source)) {
            receipt.purchasedAt.atZoneSameInstant(SEOUL).toLocalDate() == payment.paidAt.atZoneSameInstant(SEOUL).toLocalDate()
        } else Duration.between(receipt.purchasedAt, payment.paidAt).abs() <= Duration.ofMinutes(60)
    }
    /** These order pages show only a day, but the ledger compares times: send that day's card approval time. */
    fun forLedger(receipt: Receipt, payment: Payment): Receipt =
        if (isDateOnlyShop(receipt.source) && matches(receipt, payment)) receipt.copy(purchasedAt = payment.paidAt) else receipt
}
object ReceiptKey {
    fun of(source: String, rawKey: String): String = MessageDigest.getInstance("SHA-256")
        .digest("$source:$rawKey".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
}
