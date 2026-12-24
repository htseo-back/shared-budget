package com.taxioo.budgetcollector.core

import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class OrderParserTest {
    private val midnight = OffsetDateTime.parse("2027-01-09T00:00+09:00")
    private val coupang = Fixtures.load("coupang-detail")
    private val gmarket = Fixtures.load("gmarket-detail")

    /** Insert payment labels next to their real siblings without changing the receipt structure. */
    private fun before(root: ScreenNode, anchor: String, vararg extra: String): ScreenNode {
        var found = false
        val changed = Fixtures.map(root) { parent ->
            val i = parent.children.indexOfFirst { it.label == anchor }
            if (i < 0) parent else {
                check(!found)
                found = true
                val children = parent.children.toMutableList()
                children.addAll(i, extra.map { ScreenNode(cls = "View", text = it) })
                ScreenNode(parent.cls, parent.text, parent.desc, parent.viewId, parent.clickable, parent.scrollable,
                    parent.checkable, parent.editable, children, parent.bounds, parent.visible)
            }
        }
        check(found)
        return changed
    }

    @Test fun coupangReadsOnlyShipmentProductsAndUsesTheCardAmount() {
        val r = CoupangParser().parse(coupang)!!
        assertTrue(r.valid())
        assertEquals("coupang", r.source)
        assertEquals("쿠팡", r.storeLabel)
        assertEquals(midnight, r.purchasedAt)
        assertEquals("20270109000077", r.rawKey)
        assertEquals(listOf(
            ReceiptLine(1, "item", "별빛 종이컵, 파랑, 1개", 5180, 2590, 2),
            ReceiptLine(2, "item", "달빛 냄비받침, 원형, 1개", 7640, 7640, 1),
            ReceiptLine(3, "delivery", "배송비", 1300)
        ), r.lines)
        assertEquals(12820, r.itemsTotal)
        assertEquals(1300, r.deliveryFee)
        assertEquals(0, r.adjustTotal)
        assertEquals(0, r.discountTotal)
        assertEquals(14120, r.paidAmount)
    }

    @Test fun coupangUsesUnitPricesOnlyWhenTheWholeOrderReconciles() {
        val unit = Fixtures.text(coupang, "5,180 원2개", "2,590 원2개")
        assertEquals(CoupangParser().parse(coupang), CoupangParser().parse(unit))
        assertNull(CoupangParser().parse(Fixtures.text(unit, "2,590 원2개", "2,591 원2개")))
        val name = Fixtures.text(coupang, "별빛 종이컵", "ROCKET_FRESH 별빛 종이컵")
        assertEquals("별빛 종이컵, 파랑, 1개", CoupangParser().parse(name)!!.lines.first().name)
    }

    @Test fun coupangSeparatesDiscountsCashAndFutureRewardsOnAnInstallmentPayment() {
        val reduced = Fixtures.text(Fixtures.text(coupang, "일시불14,120", "3개월11,720"),
            "총 결제금액14,120 원", "총 결제금액12,720 원")
        val mixed = before(reduced, "총 결제금액12,720 원", "쿠폰 할인-1,200 원", "즉시 할인200 원",
            "쿠팡캐시 사용-750 원", "쿠페이 머니250 원", "기타0 원")
        val r = CoupangParser().parse(mixed)!!
        assertEquals(11720, r.paidAmount)
        assertEquals(1400, r.discountTotal)
        assertEquals(-1000, r.adjustTotal)
        assertEquals(listOf(-1200, -200), r.lines.filter { it.kind == "discount" }.map { it.amount })
        assertEquals(listOf(-750, -250), r.lines.filter { it.kind == "adjust" }.map { it.amount })
        assertNull(CoupangParser().parse(Fixtures.text(mixed, "쿠팡캐시 사용", "다른수단")))
        assertNull(CoupangParser().parse(Fixtures.text(mixed, "12,720 원", "11,720 원")))
        assertNull(CoupangParser().parse(Fixtures.text(mixed, "250 원", "251 원")))
    }

    @Test fun coupangRejectsUnknownOrDuplicateTenderAndAnyMismatchedTotal() {
        for (line in listOf("알 수 없는 금액19 원", "다른 결제-19 원", "별도카드 / 일시불14,120 원", "배송비0 원"))
            assertNull(CoupangParser().parse(before(coupang, "총 결제금액14,120 원", line)))
        for ((from, to) in listOf("12,820" to "12,821", "배송비1,300" to "배송비1,301",
            "일시불14,120" to "일시불14,121", "총 결제금액14,120" to "총 결제금액14,121",
            "5,180 원2개" to "5,180 원0개", "20270109000077" to "없는번호",
            "2027. 1. 9 주문" to "2027. 2. 30 주문", "카드영수증 보기" to "알 수 없음",
            "주문 내역 삭제" to "화면 일부"))
            assertNull(CoupangParser().parse(Fixtures.text(coupang, from, to)))
    }

    @Test fun gmarketKeepsNetItemLinesAndRemovesOnlyAnActualSellerPrefix() {
        val r = GmarketParser().parse(gmarket)!!
        assertTrue(r.valid())
        assertEquals("gmarket", r.source)
        assertEquals("G마켓", r.storeLabel)
        assertEquals(midnight, r.purchasedAt)
        assertEquals("7000000011", r.rawKey)
        assertEquals(listOf(
            ReceiptLine(1, "item", "아침 주방솔", 6430, 3215, 2),
            ReceiptLine(2, "item", "구름 앞치마", 8270, 8270, 1)
        ), r.lines)
        assertEquals(14700, r.itemsTotal)
        assertEquals(0, r.discountTotal)
        assertEquals(0, r.deliveryFee)
        assertEquals(0, r.adjustTotal)
        assertEquals(14700, r.paidAmount)
    }

    @Test fun gmarketAllowsOnlyRecognizedCashUseToCoverTheCardDifference() {
        val mixed = before(gmarket, "가상카드 (일시불)", "스마일캐시 사용", "870원", "포인트-330원")
        // Only the card amount changes. The order's 총 결제 금액 remains gross of cash use.
        val reduced = Fixtures.map(mixed) { n ->
            if (n.text == "14,700원" && n.bounds != null) ScreenNode(cls = "TextView", text = "13,500원") else n
        }
        val r = GmarketParser().parse(reduced)!!
        assertEquals(13500, r.paidAmount)
        assertEquals(14700, r.itemsTotal)
        assertEquals(-1200, r.adjustTotal)
        assertEquals(listOf(-870, -330), r.lines.filter { it.kind == "adjust" }.map { it.amount })
        assertNull(GmarketParser().parse(mixed))
        assertNull(GmarketParser().parse(Fixtures.text(reduced, "스마일캐시 사용", "상품권")))
        assertNull(GmarketParser().parse(Fixtures.text(reduced, "870원", "871원")))
    }

    @Test fun gmarketRequiresExplicitDeliveryToReconcileWithTheNetItems() {
        val withFee = Fixtures.text(gmarket, "택배 수령 (0원)", "택배 수령 (2,750원)")
        assertNull(GmarketParser().parse(withFee))
        val r = GmarketParser().parse(Fixtures.text(withFee, "14,700원", "17,450원"))!!
        assertEquals(17450, r.paidAmount)
        assertEquals(2750, r.deliveryFee)
        assertEquals(ReceiptLine(3, "delivery", "배송비", 2750), r.lines.last())
    }

    @Test fun gmarketRejectsUnknownPaymentDuplicateCardBadDateAndBrokenSums() {
        for (line in listOf("다른 수단", "가상카드 (일시불)"))
            assertNull(GmarketParser().parse(before(gmarket, "결제방식", line, "135원")))
        assertNull(GmarketParser().parse(before(gmarket, "가상카드 (일시불)", "다른 수단", "135원")))
        assertNull(GmarketParser().parse(before(gmarket, "주문일", "기타135원")))
        assertNull(GmarketParser().parse(before(gmarket, "가상카드 (일시불)", "다른카드 (일시불)", "14,700원")))
        for ((from, to) in listOf("6,430원" to "6,431원", "14,700원" to "14,701원", "-220원" to "-221원",
            "16,000원" to "16,001원", "-1,300원" to "-1,301원", "7000000011" to "??",
            "2027.01.09" to "2027.02.29", "배송정보" to "경계 없음", "2개6,430원" to "0개6,430원",
            "은하상회아침 주방솔" to "", "가상카드" to "다른 수단"))
            assertNull(GmarketParser().parse(Fixtures.text(gmarket, from, to)))
    }

    @Test fun anyCancelledOrReturnedGroupRejectsTheEntireOrderButActionButtonsDoNot() {
        for ((parser, root) in listOf(CoupangParser() to coupang, GmarketParser() to gmarket)) {
            assertNotNull(parser.parse(root))
            for (status in listOf("주문취소", "반품완료", "취소 요청중")) {
                var seen = 0
                val changed = Fixtures.map(root) { node ->
                    if (node.text == "배송완료" && ++seen == 2) ScreenNode(cls = "TextView", text = status) else node
                }
                assertEquals(2, seen)
                assertNull(parser.parse(changed))
            }
        }
    }

    @Test fun privateAndRewardBlocksNeverBecomeLinesEvenWhenTheyLookLikeAmounts() {
        for ((parser, root) in listOf(CoupangParser() to coupang, GmarketParser() to gmarket)) {
            val changed = Fixtures.text(root, "홍길동", "취소완료 결제금액 / 2개8,765원")
            assertEquals(parser.parse(root), parser.parse(changed))
            val payload = Payloads.receipt(parser.parse(root)!!).toString()
            for (secret in listOf("홍길동", "010-0000-0000", "가상시", "예시로", "가상보관함", "0000-****",
                "가상카드", "은하상회", "쿠팡캐시 적립예정", "주문번호", "장바구니번호"))
                assertFalse(payload.contains(secret))
        }
    }
}
