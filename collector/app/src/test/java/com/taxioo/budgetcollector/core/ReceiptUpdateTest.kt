package com.taxioo.budgetcollector.core

import java.time.OffsetDateTime
import java.time.YearMonth
import org.junit.Assert.*
import org.junit.Test

class ReceiptUpdateTest {
    private val emart = Fixtures.load("emart-detail")
    private val list = Fixtures.load("emart-list")
    private val payment = Payment("test", 17210, "(주)이마트 가상새싹점", OffsetDateTime.parse("2026-11-08T19:10+09:00"))

    @Test fun coupangDiscountIsNotSubtractedTwice() {
        val root = Fixtures.load("coupang-discount")
        val receipt = CoupangParser().parse(root)!!
        assertEquals(12500, receipt.itemsTotal)
        assertEquals(12500, receipt.paidAmount)
        assertEquals(0, receipt.discountTotal)
        assertEquals("가상 별가루 밀떡", receipt.lines.single().name)
        for ((from, to) in listOf("320 원" to "321 원", "가격12,820" to "가격12,821",
            "일시불12,500" to "일시불12,501", "결제금액12,500" to "결제금액12,499", "배송비0" to "배송비1"))
            assertNull(CoupangParser().parse(Fixtures.text(root, from, to)))
    }

    @Test fun splitPriceQuantityAndInstallmentAreRecognizedOnlyAsAdjacentFields() {
        val root = Fixtures.load("coupang-split")
        val receipt = CoupangParser().parse(root)!!
        assertEquals(ReceiptLine(1, "item", "가상 달빛 조리대", 1286000, 1286000, 1), receipt.lines.single())
        assertNull(CoupangParser().parse(Fixtures.text(root, "1개", "0개")))
        assertNull(CoupangParser().parse(Fixtures.text(root, "1개", "다른 줄")))
        assertNull(CoupangParser().parse(Fixtures.text(root, "6 개월", "모름")))
    }

    @Test fun preparingShipmentAndSeparateArrivalLabelAreNotProductNames() {
        val root = Fixtures.load("coupang-preparing")
        val receipt = CoupangParser().parse(root)!!
        assertEquals(ReceiptLine(1, "item", "가상 바람솔 주전자", 27400, 27400, 1), receipt.lines.single())
        assertNull(CoupangParser().parse(Fixtures.text(root, "상품준비중", "반품완료")))
        assertFalse(Payloads.receipt(receipt).toString().contains("가상와우카드"))
    }

    @Test fun lotteWeightWithSplitBarcodeIsAnItemAndDiscountStaysAttached() {
        val root = Fixtures.load("lottemart-weight")
        val r = LotteMartParser().parse(root)!!
        assertEquals(listOf(41765, 9786, -9, 31970), listOf(r.itemsTotal, r.discountTotal, r.adjustTotal, r.paidAmount))
        assertEquals("가상 닭다리살 640g", r.lines[1].name)
        assertEquals(listOf(2, 4), r.lines.filter { it.kind == "discount" }.map { it.appliesTo })
        assertEquals("가상 딸기", r.lines[5].name)
        assertTrue(r.rawKey.endsWith("38"))
        assertNotNull(MartNavigation.detail(root, "lottemart"))
        assertNull(LotteMartParser().parse(Fixtures.text(root, "640g", "알수없음")))
        assertNull(LotteMartParser().parse(Fixtures.text(root, "13,235", "13,236")))
        assertNull(LotteMartParser().parse(Fixtures.text(root, "스마트영수증 결제", "스마트영수증 환불")))
        val json = Payloads.receipt(r).toString()
        for (s in listOf("0003", "가상회원", "가상카드", "00099", "L.POINT", "01099"))
            assertFalse(s in json)
    }

    @Test fun lotteCanFinishWithoutAnyRoundingLineOnlyAfterTheIdentityAndPayment() {
        var root = Fixtures.load("lottemart-weight")
        for ((from, to) in listOf("단수할인" to "안내", "13,235" to "13,226", "41,765" to "41,756"))
            root = Fixtures.text(root, from, to)
        val read = Recipes.forStore("lottemart").last() as Step.ReadDetail
        assertTrue(root.texts().any { it.contains(read.untilText) })
        val receipt = LotteMartParser().parse(root)!!
        assertEquals(0, receipt.adjustTotal)
        assertFalse(receipt.lines.any { it.kind == "adjust" })
        assertNull(LotteMartParser().parse(Fixtures.text(root, "결제금액", "다른 합계")))
        assertNull(LotteMartParser().parse(Fixtures.text(root, "000000000000000000000000", "")))
    }

    @Test fun lotteOpensOnlyPaymentRowsAndLocalTestTakesTheFirstOne() {
        val root = Fixtures.load("lottemart-list")
        val test = MartNavigation.select(root, "lottemart", null)!!
        assertEquals("2026-01-10T18:30:12+09:00", test.purchasedAt.toString())
        for (state in listOf("환불", "반품", "결제취소", "처리중", ""))
            assertNull(MartNavigation.select(Fixtures.text(root, "결제", state), "lottemart", null))
        assertEquals(YearMonth.of(2026, 12), MartNavigation.month(Fixtures.text(root, "1월 구매내역", "12월 구매내역"),
            "lottemart", YearMonth.of(2027, 1)))
        assertEquals("이전달", MartNavigation.previous(root, "lottemart")!!.label)
    }

    @Test fun emartKeepsOnlyItemLinesAndScopedDiscountsBeforeTheFooter() {
        val r = Fixtures.receipt("emart")
        assertTrue(r.valid())
        assertEquals("이마트 가상새싹점", r.storeLabel)
        assertEquals(OffsetDateTime.parse("2026-11-08T18:44+09:00"), r.purchasedAt)
        assertEquals(listOf(20150, 2940, 17210), listOf(r.itemsTotal, r.discountTotal, r.paidAmount))
        assertEquals(ReceiptLine(2, "item", "예시 무항생제닭", 12740, 12740, 1), r.lines[1])
        assertEquals(listOf(2, 4), r.lines.filter { it.kind == "discount" }.map { it.appliesTo })
        assertEquals("가상 과자 행사", r.lines.last().name)
        assertTrue(r.rawKey.endsWith("47"))
        val fakeFooter = Fixtures.text(emart, "가상회원 포인트", "00000000000000000000000052\n가상회원 포인트\n01  가짜 품목")
        assertEquals(r, EmartParser().parse(fakeFooter))
        val safe = EmartParser.safeText(fakeFooter.texts().single { '\n' in it })!!
        assertFalse("가상회원" in safe || "카드결제" in safe || "00000000**" in safe)
        val json = Payloads.receipt(r).toString()
        for (s in listOf("가상회원", "가상사람", "예시로", "T:", "8800000000017", "카드결제", r.rawKey))
            assertFalse(s in json)
    }

    @Test fun emartRejectsReversalsUnsupportedWeightsAndInconsistentTotals() {
        for ((from, to) in listOf("[구 매]" to "[반 품]", "[구 매]" to "[환 불]", "11-08" to "02-30",
            "8800000000017" to "[중량] 489g", "8800000000031" to "기타", "3,260   1" to "3,260   2",
            "-640" to "-639", "계             17,210" to "계             17,211",
            "액                 17,210" to "액                 17,110", "00000000000000000000000047" to ""))
            assertNull(EmartParser().parse(Fixtures.text(emart, from, to)))
    }

    @Test fun emartAdjustsOnlyForAnExplicitMatchingUsageAbovePayment() {
        val reduced = Fixtures.text(emart, "액                 17,210", "액                 16,910")
        val adjusted = Fixtures.text(reduced, "결 제 대 상", "포인트 사용      -300\n결 제 대 상")
        assertEquals(-300, EmartParser().parse(adjusted)!!.adjustTotal)
        assertNull(EmartParser().parse(Fixtures.text(adjusted, "포인트 사용", "포인트 적립")))
        assertNull(EmartParser().parse(Fixtures.text(adjusted, "-300", "-301")))
        assertNull(EmartParser().parse(Fixtures.text(reduced, "가상회원 포인트", "포인트 사용 -300")))
    }

    @Test fun routesRegisterMartsWithoutTurningThemIntoOrderShops() {
        assertEquals("emart", StoreMatcher.storeOf(payment.merchant))
        assertEquals("emart", StoreMatcher.storeOf("이 마 트 예시점"))
        assertEquals(Shop("emart", "이마트", "com.emart.today", true), CollectorSources.source("emart"))
        for (merchant in listOf("이마트24", "이마트 몰", "이마트 에브리데이", "에브리데이", "이마트 트레이더스", "이마트 노브랜드"))
            assertNull(StoreMatcher.storeOf(merchant))
        for (mart in listOf("emart", "lottemart")) {
            assertTrue(hasShopTest(mart))
            assertFalse(isOrderShop(mart))
            assertEquals(90000L, Recipes.maxRunMs(mart))
            assertFalse(Step.VerifyOrderList in Recipes.forStore(mart))
        }
        assertEquals(2, Recipes.MAX_MONTH_STEPS)
        assertTrue(PaymentMatcher.matches(Fixtures.receipt("emart"), payment))
        assertFalse(PaymentMatcher.matches(Fixtures.receipt("emart"), payment.copy(paidAt = payment.paidAt.plusHours(1))))
    }

    @Test fun nativeDialogOnlyAllowsTheExactCloseButton() {
        val root = Fixtures.load("emart-dialog")
        val close = MartNavigation.alertClose(root)!!
        assertEquals("닫기", close.label)
        assertFalse(close.checkable)
        assertNull(MartNavigation.tab(root, "emart"))
        assertNull(MartNavigation.alertClose(Fixtures.text(root, "닫기", "레이어 닫기")))
        assertNull(MartNavigation.alertClose(Fixtures.map(root) {
            if (it.label == "닫기") ScreenNode(cls = "Button", text = "닫기", clickable = true, checkable = true) else it
        }))
        val home = MartNavigation.topWeb(root)!!
        assertEquals("영수증", MartNavigation.tab(home, "emart")!!.label)
        assertNull(MartNavigation.alertClose(home))
    }

    @Test fun noticeInsideTheTopWebPageIsClosedButACoveredPageIsNot() {
        val native = Fixtures.load("emart-dialog")
        val alert = native.children.last()
        fun screen(vararg pages: ScreenNode) = ScreenNode(cls = "FrameLayout", children = pages.toList())
        val covered = ScreenNode(cls = "WebView", bounds = native.children.first().bounds,
            children = native.children.first().children + alert)
        assertEquals("닫기", MartNavigation.alertClose(screen(covered))!!.label)
        assertNull(MartNavigation.tab(screen(covered), "emart"))
        val home = native.children.first()
        assertNull(MartNavigation.alertClose(screen(covered, home)))
        assertEquals("영수증", MartNavigation.tab(screen(covered, home), "emart")!!.label)
    }

    @Test fun fixedBarMayCoverACardButNothingMayCoverTheTab() {
        val home = Fixtures.load("emart-dialog").children.first()
        val tab = MartNavigation.tab(home, "emart")!!
        val bar = MartNavigation.emartBar(home)!!
        assertFalse(SafeTap.coordinateAllowed(tab, home, home)) // the card behind the bar
        assertTrue(SafeTap.coordinateAllowed(tab, bar, bar))
        fun page(vararg extra: ScreenNode) = ScreenNode(cls = home.cls, bounds = home.bounds, children = home.children + extra)
        val cover = ScreenNode(cls = "Button", text = "가상 안내", clickable = true, bounds = tab.bounds)
        assertNull(MartNavigation.tab(page(cover), "emart"))
        assertNotNull(MartNavigation.tab(page(ScreenNode(cls = "Button", text = "가상 안내", clickable = true,
            bounds = Bounds(600, 100, 700, 200))), "emart"))
        assertNull(MartNavigation.tab(Fixtures.map(home) { if (it.viewId == "ern-bottom")
            ScreenNode(cls = it.cls, bounds = it.bounds, children = it.children) else it }, "emart"))
    }

    @Test fun repeatsAMartTapOnlyWhileThePreviousPageIsStillOpen() {
        val steps = Recipes.forStore("emart")
        val wait = steps.indexOfFirst { it is Step.WaitFor }
        val home = Fixtures.load("emart-dialog").children.first()
        assertEquals(wait - 1, MartNavigation.repeatStep(home, "emart", steps, wait))
        assertNull(MartNavigation.repeatStep(list, "emart", steps, wait))
        assertEquals(wait + 1, MartNavigation.repeatStep(list, "emart", steps, wait + 2))
        assertNull(MartNavigation.repeatStep(emart, "emart", steps, wait + 2))
        assertNull(MartNavigation.repeatStep(home, "emart", steps, wait - 1))
        val lotte = Recipes.forStore("lottemart")
        assertEquals(1, MartNavigation.repeatStep(Fixtures.load("lottemart-list"), "lottemart", lotte, 2))
        assertNull(MartNavigation.repeatStep(Fixtures.load("lottemart-detail"), "lottemart", lotte, 4))
    }

    @Test fun monthNavigationWaitsForTheExpectedHeaderAndUsesOnlyOneTestFallback() {
        val now = YearMonth.of(2032, 3)
        val feb = now.minusMonths(1)
        val jan = now.minusMonths(2)
        fun action(shown: YearMonth, steps: Int, test: Boolean = false, empty: Boolean = false) =
            MartNavigation.monthAction(shown, jan, now, steps, if (steps == 0) null else now.minusMonths(steps.toLong()), test, empty)
        assertEquals(MartNavigation.MonthAction.PREVIOUS, action(now, 0))
        assertEquals(MartNavigation.MonthAction.WAIT, action(now, 1))
        assertEquals(MartNavigation.MonthAction.PREVIOUS, action(feb, 1))
        assertEquals(MartNavigation.MonthAction.WAIT, action(feb, 2))
        assertEquals(MartNavigation.MonthAction.SELECT, action(jan, 2))
        assertEquals(MartNavigation.MonthAction.STOP,
            MartNavigation.monthAction(jan, jan.minusMonths(1), now, 2, jan, false, true))
        assertEquals(MartNavigation.MonthAction.SELECT, action(now, 0, test = true))
        assertEquals(MartNavigation.MonthAction.PREVIOUS, action(now, 0, test = true, empty = true))
        assertEquals(MartNavigation.MonthAction.SELECT, action(feb, 1, test = true))
        assertEquals(MartNavigation.MonthAction.STOP, action(feb, 1, test = true, empty = true))
        assertTrue(MartNavigation.noPurchases(Fixtures.text(list, "카드결제", "환불"), "emart"))
        assertTrue(MartNavigation.noPurchases(ScreenNode(text = "총 0건"), "lottemart"))
    }

    @Test fun onlyLastNestedWebIsUsedEvenIfThePageBehindMatches() {
        val top = MartNavigation.topWeb(list)!!
        assertEquals("receipt_list", MartNavigation.list(top, "emart")?.viewId)
        assertNull(MartNavigation.tab(list, "emart"))
        val login = ScreenNode(cls = "WebView", children = listOf(ScreenNode(text = "로그인")))
        val stale = ScreenNode(children = listOf(list, ScreenNode(cls = "WebView", children = listOf(login))))
        assertSame(login, MartNavigation.topWeb(stale))
        assertNull(MartNavigation.list(stale, "emart"))
        assertNull(MartNavigation.select(stale, "emart", payment))
        assertEquals(StoreState.LOGIN, AttemptPolicy().classify(MartNavigation.emartScreen(stale), ""))
        assertNotNull(MartNavigation.detail(emart, "emart"))
        assertNull(MartNavigation.detail(list, "emart"))
        assertNull(EmartParser().parse(ScreenNode(children = listOf(emart, login))))
    }

    @Test fun emartMatchesLeftHandCardRowsByMonthDayAndAmount() {
        val row = RowFinder.find(list, "emart", payment)!!
        assertTrue(row.target.clickable && row.target.label.startsWith("이마트 가상새싹점"))
        assertSame(row.row.children.first(), row.target)
        assertSame(row.target, MartNavigation.select(list, "emart", null)!!.target)
        assertTrue(SafeTap.coordinateAllowed(row.target, row.row, MartNavigation.topWeb(list)!!))
        assertEquals("이전달 보기", MartNavigation.previous(list, "emart")?.label)
        for (p in listOf(payment.copy(amount = 1), payment.copy(paidAt = payment.paidAt.plusDays(1)),
            payment.copy(paidAt = payment.paidAt.plusYears(1)))) assertNull(RowFinder.find(list, "emart", p))
        for (bad in listOf("환불", "카드결제 취소", "반품")) assertNull(RowFinder.find(
            Fixtures.text(list, "카드결제", bad), "emart", payment))
        assertNull(RowFinder.find(Fixtures.text(list, "모바일 영수증", "다른 화면"), "emart", payment))
        assertNull(RowFinder.find(Fixtures.text(list, "2026.11", "2026.10"), "emart", payment))
        val same = Fixtures.text(list, "19,460원", "17,210원")
        val guard = CandidateGuard()
        val first = MartNavigation.select(same, "emart", payment, 0, guard)!!
        assertNotSame(first.target, MartNavigation.select(same, "emart", payment, 1, guard)!!.target)
        assertSame(first.target, MartNavigation.select(same, "emart", payment, 2, guard)!!.target)
        assertNull(MartNavigation.select(list, "emart", payment, 2, guard))
    }

    @Test fun deliveryTabIsTappedAgainOnlyWhileItsPageIsMissing() {
        val steps = Recipes.forStore("coupangeats")
        val tab = ScreenNode(cls = "android.widget.TextView", text = "주문내역", clickable = true)
        val home = ScreenNode(children = listOf(ScreenNode(text = "예시 가게"), tab))
        val opened = ScreenNode(children = listOf(ScreenNode(text = "과거 주문 내역"), tab))
        val notice = ScreenNode(children = listOf(ScreenNode(cls = "android.widget.Button", desc = "닫기", clickable = true)))
        assertEquals(1, Recipes.repeatTab(home, steps, 2))
        assertNull(Recipes.repeatTab(opened, steps, 2))
        assertNull(Recipes.repeatTab(notice, steps, 2))
        assertNull(Recipes.repeatTab(home, steps, 4)) // the receipt page follows a row, not a tab
    }

    @Test fun coupangReadsEveryKnownShipmentState() {
        val root = Fixtures.load("coupang-preparing")
        val expected = CoupangParser().parse(root)!!.lines
        for (state in shipmentStates)
            assertEquals(state, expected, CoupangParser().parse(Fixtures.text(root, "상품준비중", state))?.lines)
        assertNull(CoupangParser().parse(Fixtures.text(root, "상품준비중", "주문취소")))
        assertNull(CoupangParser().parse(Fixtures.text(root, "상품준비중", "알 수 없는 상태")))
    }
}
