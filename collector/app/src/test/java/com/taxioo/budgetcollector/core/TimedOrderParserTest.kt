package com.taxioo.budgetcollector.core

import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class TimedOrderParserTest {
    private val naver = NaverPayParser()
    private val eleven = ElevenStParser()
    private val option = Fixtures.load("naver-detail-option")
    private val two = Fixtures.load("naver-detail-two")
    private val card = Fixtures.load("11st-detail-card")

    private fun replace(root: ScreenNode, old: String, vararg labels: String) = Fixtures.map(root) { node ->
        if (node.label != old) node else ScreenNode(children = labels.map { ScreenNode(cls = "TextView", text = it) })
    }

    @Test fun detailIdentityDoesNotDependOnANativeTitle() {
        for ((source, page, markers) in listOf(
            Triple("naverpay", option, listOf("주문번호", "주문상품", "2032.03.16. 14:12:24")),
            Triple("11st", card, listOf("주문번호", "배송정보", "결제정보")))) {
            assertTrue(ShopNavigation.title(page, source, Recipes.ORDER_DETAIL))
            for (marker in markers) {
                val changed = Fixtures.text(page, marker, "누락")
                assertFalse(ShopNavigation.title(changed, source, Recipes.ORDER_DETAIL))
                assertNull(Recipes.parser(source)!!.parse(changed))
            }
        }
    }

    @Test fun naverReadsSeparateOptionQuantityAndOriginalLineTotalWithShippingDiscount() {
        val receipt = naver.parse(option)!!
        assertTrue(receipt.valid())
        assertEquals("종이별 가상점", receipt.storeLabel)
        assertEquals(OffsetDateTime.parse("2032-03-16T14:12:24+09:00"), receipt.purchasedAt)
        assertEquals(ReceiptLine(1, "item", "별가루 종이", 9110, null, 6), receipt.lines.first())
        assertEquals(listOf("별가루 종이", "쿠폰할인", "배송비", "배송비할인"), receipt.lines.map { it.name })
        assertEquals(listOf(9110, 2280, 1340, 8170),
            listOf(receipt.itemsTotal, receipt.discountTotal, receipt.deliveryFee, receipt.paidAmount))
        assertNull(naver.parse(replace(option, "6", "0")))
        assertNull(naver.parse(Fixtures.text(option, "-1,340원", "-1,339원")))
        assertNull(naver.parse(Fixtures.text(option, "9,110원", "9,109원")))
    }

    @Test fun naverKeepsFirstSellerAndAllProductsWithJoinedPrices() {
        val receipt = naver.parse(two)!!
        assertEquals("별그릇 가상점", receipt.storeLabel)
        assertEquals(listOf("별무늬 접시", "초승달 머그", "[추가상품] 구름 받침"), receipt.lines.map { it.name })
        assertEquals(listOf(3450, 2230, 610), receipt.lines.map { it.amount })
        assertEquals(listOf(3, 1, 1), receipt.lines.map { it.quantity })
        assertEquals(6290, receipt.paidAmount)
        assertNull(naver.parse(Fixtures.text(two, "상품가격610원", "상품가격611원")))
    }

    private fun leaf(cls: String, text: String) = ScreenNode("android.$cls", text = text)
    private fun insert(root: ScreenNode, before: String, added: List<ScreenNode>) = Fixtures.map(root) { node ->
        val at = node.children.indexOfFirst { it.label == before }
        if (at < 0) node else ScreenNode(node.cls, node.text, node.desc, node.viewId, node.clickable, node.scrollable,
            node.checkable, node.editable, node.children.take(at) + added + node.children.drop(at), node.bounds, node.visible)
    }

    @Test fun naverDoesNotMistakeAnOptionCalledProductNameForAnotherItem() {
        val named = insert(Fixtures.text(option, "색상 은하색", "상품명: 은하색"), "상품명: 은하색", listOf(leaf("widget.TextView", "옵션")))
        assertEquals(naver.parse(option), naver.parse(named))
    }

    @Test fun naverReadsGiftCardOrdersWithoutTheirRecipientOrTheAdsBelow() {
        val coupon = insert(option, "상품가격", listOf(leaf("widget.TextView", "교환권 상태사용완료")))
        assertEquals(naver.parse(option), naver.parse(coupon))
        assertNull(naver.parse(insert(option, "상품가격", listOf(leaf("view.View", "교환완료")))))
        val gift = Fixtures.text(coupon, "배송지", "수신자정보")
        assertEquals(naver.parse(option), naver.parse(gift))
        assertTrue(gift.orderFields("naverpay").size < gift.nodes().count { it.label.isNotBlank() })
        val ads = insert(gift, Recipes.NAVER_END, listOf(leaf("widget.Button", "다음 주문 시 최대 10원 받을 수 있는 충전결제 사용하기"),
            leaf("widget.TextView", "배송비"), leaf("widget.TextView", "2,500원")))
        assertEquals(naver.parse(option), naver.parse(ads))
    }

    @Test fun naverRefusesEvenOneReversedItemOrRefundSectionButIgnoresActionButtons() {
        val cancelled = Fixtures.load("naver-detail-cancel")
        assertNull(naver.parse(cancelled))
        assertNull(naver.parse(Fixtures.text(cancelled, "취소완료", "배송완료")))
        assertNotNull(naver.parse(option))
        for (status in listOf("취소완료", "취소요청", "반품요청", "반품완료", "교환요청", "교환중", "환불완료"))
            assertNull(naver.parse(Fixtures.text(two, "배송중", status)))
    }

    @Test fun elevenUsesTheCardTimestampAndOnlyNetOrderItems() {
        val receipt = eleven.parse(card)!!
        assertTrue(receipt.valid())
        assertEquals("11st", receipt.source)
        assertEquals("가상 나무상점", receipt.storeLabel)
        assertEquals("8500000000000023", receipt.rawKey)
        assertEquals(OffsetDateTime.parse("2032-03-16T19:36:42+09:00"), receipt.purchasedAt)
        assertEquals(listOf(ReceiptLine(1, "item", "무지개 주걱", 4910, 2455, 2),
            ReceiptLine(2, "item", "물결 젓가락", 1630, 1630, 1)), receipt.lines)
        assertEquals(6540, receipt.paidAmount)
        assertEquals(0, receipt.discountTotal)
        assertEquals("11번가", eleven.parse(Fixtures.text(card, "판매자", "판매처"))?.storeLabel)
        assertEquals(receipt, eleven.parse(Fixtures.text(card, "82,222원", "999,999원")))
        assertNull(eleven.parse(Fixtures.text(card, "4,910원", "4,911원")))
        assertNull(eleven.parse(Fixtures.text(card, "신용카드", "상품권")))
        assertNull(eleven.parse(Fixtures.load("11st-detail-point")))
        for (status in listOf("취소완료", "반품요청", "반품완료", "교환중", "환불완료")) {
            assertNull(eleven.parse(Fixtures.text(card, "구매확정", status)))
            assertNull(eleven.parse(Fixtures.text(card, "배송완료", status)))
        }
    }

    @Test fun elevenGrossItemsUseOneDiscountAndKnownAdjustmentsCoverTheCardDifference() {
        val gross = Fixtures.text(card, "4,910원", "6,260원")
        val mixed = replace(gross, "신용카드", "별 포인트", "710원", "별머니", "320원", "캐시", "40원", "별카드")
        val reduced = Fixtures.map(mixed) { block ->
            if (block.children.none { it.label == "가상카드 ****" }) block
            else Fixtures.text(block, "6,540원", "5,470원")
        }
        val receipt = eleven.parse(reduced)!!
        assertEquals(7890, receipt.itemsTotal)
        assertEquals(1350, receipt.discountTotal)
        assertEquals(-1070, receipt.adjustTotal)
        assertEquals(5470, receipt.paidAmount)
        assertEquals(listOf(-710, -320, -40), receipt.lines.filter { it.kind == "adjust" }.map { it.amount })
        assertNull(eleven.parse(mixed))
        assertNull(eleven.parse(Fixtures.text(reduced, "별머니", "미확인 수단")))
        assertNull(eleven.parse(Fixtures.text(reduced, "710원", "711원")))
    }

    @Test fun elevenValidatesShippingZeroDiscountAndCardDetails() {
        val point = Fixtures.load("11st-detail-point")
        val fields = point.children.takeWhile { it.label != "최종 결제금액" }
        val shipped = ScreenNode(children = fields + listOf("배송비", "260원", "최종 결제금액", "7,610원", "신용카드",
            "7,610원", "결제정보", "가상카드", "2032-03-16 12:28:04").map { ScreenNode(cls = "TextView", text = it) })
        assertEquals(260, eleven.parse(shipped)?.deliveryFee)
        assertNull(eleven.parse(Fixtures.text(shipped, "260원", "259원")))
        assertNull(eleven.parse(replace(card, "신용카드", "추가카드", "1원", "신용카드")))
        assertNull(eleven.parse(replace(card, "신용카드", "기타수단", "1원", "신용카드")))
        assertNotNull(eleven.parse(replace(card, "신용카드", "기타수단", "0원", "신용카드")))
        assertNull(eleven.parse(replace(card, "가상카드 ****")))
        assertNull(eleven.parse(Fixtures.text(card, "2032-03-16 19:36:42", "")))
        assertNull(eleven.parse(Fixtures.text(card, "2032-03-16", "2032-02-31")))
        assertNull(eleven.parse(Fixtures.text(card, "-1,350원", "1,350원")))
    }

    @Test fun neitherShopExposesPrivateFieldsOrSubstitutesTheBankTime() {
        for ((source, root) in listOf("naverpay" to option, "11st" to card)) {
            val parser = Recipes.parser(source)!!
            val receipt = parser.parse(root)!!
            val payload = Payloads.receipt(receipt).toString()
            for (privateText in listOf("가상수령인", "가상주소", "배송메모", "가상카드", "추천 가상상품", receipt.rawKey))
                assertFalse(payload.contains(privateText))
            assertTrue(root.orderFields(source).none { it.label == "가상주소" || it.label == "가상수령인" })
            assertEquals(receipt, parser.parse(Fixtures.text(root, "가상주소", "상품명 잘못된 품목")))
            val paid = Payment("test", receipt.paidAmount, receipt.storeLabel, receipt.purchasedAt.plusHours(1))
            assertTrue(PaymentMatcher.matches(receipt, paid))
            assertSame(receipt, PaymentMatcher.forLedger(receipt, paid))
            assertFalse(PaymentMatcher.matches(receipt, paid.copy(paidAt = paid.paidAt.plusSeconds(1))))
            assertFalse(PaymentMatcher.matches(receipt, paid.copy(amount = paid.amount + 1)))
        }
    }
}
