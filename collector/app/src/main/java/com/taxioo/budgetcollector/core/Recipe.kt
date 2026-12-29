package com.taxioo.budgetcollector.core

sealed class Step {
    data class Launch(val packageName: String) : Step()
    data class TapLabel(val label: String) : Step()
    data class WaitFor(val text: String, val timeoutMs: Long = 15000) : Step() {
        init { require(timeoutMs in 1..15000) }
    }
    data class FindRow(val previousMonth: String? = null, val maxScrolls: Int = 3) : Step()
    data object VerifyOrderList : Step()
    data object OpenCoupangDetail : Step()
    data class ScrollForward(val max: Int) : Step() { init { require(max in 1..5) } }
    data class ReadDetail(val untilText: String) : Step()
    data object FlexScheduleTab : Step()
    data object ReadFlexSchedule : Step()
    data object FlexWorkRow : Step()
    data class ReadFlexPeriod(val maxScrolls: Int = 8) : Step() { init { require(maxScrolls in 0..8) } }
    data object Back : Step()
}
/** A separate route: no payment row matching or receipt parsing in flex. */
object FlexRecipe {
    val steps: List<Step> = listOf(Step.Launch(CollectorSources.FLEX_PACKAGE), Step.FlexScheduleTab,
        Step.WaitFor(FlexScreen.MINE), Step.ReadFlexSchedule, Step.FlexWorkRow, Step.WaitFor("주기"),
        Step.ReadFlexPeriod(), Step.Back, Step.Back)
}
object Recipes {
    // All app-specific navigation labels live here for device calibration.
    const val LOTTE_TAB = "스마트영수증"
    const val LOTTE_LIST = "구매내역"
    const val LOTTE_PREVIOUS = "이전달"
    const val LOTTE_DETAIL = "스마트영수증 결제"
    const val LOTTE_END = "결제금액"
    const val EMART_TAB = "영수증"
    const val EMART_LIST = "모바일 영수증"
    const val EMART_PREVIOUS = "이전달 보기"
    const val EMART_DETAIL = "모바일영수증"
    const val EMART_END = "결제대상금액"
    const val NAVER_TAB = "마이쇼핑"
    const val NAVER_LIST = "주문/배송내역"
    const val NAVER_HEADER = "마이쇼핑 주문/배송내역"
    const val NAVER_DETAIL = "상세보기"
    const val NAVER_END = "포인트 혜택"
    const val ELEVEN_TAB = "나의11번가"
    const val ELEVEN_MY = "나의 11번가"
    const val ELEVEN_LIST = "주문/배송"
    const val ELEVEN_DETAIL = "주문상세 or 상품상세로 이동"
    const val ELEVEN_EMPTY = "주문/배송 내역이 없습니다."
    const val BAEMIN_TAB = "하단탭바 주문내역탭"
    const val BAEMIN_LIST = "주문상세"
    const val BAEMIN_DETAIL = "주문일시"
    const val BAEMIN_END = "결제방법"
    const val COUPANGEATS_TAB = "주문내역"
    const val COUPANGEATS_LIST = "과거 주문 내역"
    const val COUPANGEATS_DETAIL = "총 결제금액"
    const val COUPANGEATS_END = "총 결제금액"
    const val COUPANG_TAB = "마이쿠팡"
    const val GMARKET_TAB = "마이 지"
    const val ORDER_LIST = "주문내역"
    const val COUPANG_MANAGE = "배송 · 주문 관리"
    const val COUPANG_OPEN_DETAIL = "주문 상세보기"
    /** Several products in one delivery are folded; this button unfolds them in place. */
    val COUPANG_UNFOLD = Regex("[1-9]\\d*개 상품 모두 보기")
    const val ORDER_DETAIL = "주문상세"
    const val COUPANG_END = "주문 내역 삭제"
    const val GMARKET_END = "배송정보"
    const val MAX_RUN_MS = 90000L
    const val MAX_ORDER_RUN_MS = 180000L
    const val MAX_PHOTO_MS = 40000L // Included in the order deadline.
    const val MAX_MONTH_STEPS = 2
    private const val ORDER_SCROLLS = 12
    fun maxRunMs(source: String) = if (isOrderShop(source)) MAX_ORDER_RUN_MS else MAX_RUN_MS
    const val WEB_SETTLE_MS = 2500L
    const val WEB_REPEAT_MS = 4000L
    const val MIN_TAP_DELAY_MS = 800L
    const val MAX_TAP_DELAY_MS = 2000L
    fun forStore(source: String): List<Step> = when (source) {
        "lottemart" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(LOTTE_TAB),
            Step.WaitFor(LOTTE_LIST), Step.FindRow(previousMonth = LOTTE_PREVIOUS),
            Step.WaitFor(LOTTE_DETAIL), Step.ReadDetail(LOTTE_END))
        "emart" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(EMART_TAB),
            Step.WaitFor(EMART_LIST), Step.FindRow(previousMonth = EMART_PREVIOUS),
            Step.WaitFor(EMART_DETAIL), Step.ReadDetail(EMART_END))
        "naverpay" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(NAVER_TAB),
            Step.TapLabel(NAVER_LIST), Step.VerifyOrderList, Step.FindRow(maxScrolls = ORDER_SCROLLS),
            Step.WaitFor(ORDER_DETAIL), Step.ReadDetail("결제정보"))
        "11st" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(ELEVEN_TAB),
            Step.WaitFor(ELEVEN_MY), Step.TapLabel(ELEVEN_LIST), Step.VerifyOrderList, Step.FindRow(maxScrolls = ORDER_SCROLLS),
            Step.WaitFor(ORDER_DETAIL), Step.ReadDetail("최종 결제금액"))
        "baemin" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(BAEMIN_TAB),
            Step.WaitFor(BAEMIN_LIST), Step.FindRow(maxScrolls = 3), Step.WaitFor(BAEMIN_DETAIL), Step.ReadDetail(BAEMIN_END))
        "coupangeats" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(COUPANGEATS_TAB),
            Step.WaitFor(COUPANGEATS_LIST), Step.FindRow(maxScrolls = 6), Step.WaitFor(COUPANGEATS_DETAIL), Step.ReadDetail(COUPANGEATS_END))
        "coupang" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(COUPANG_TAB),
            Step.TapLabel(ORDER_LIST), Step.VerifyOrderList, Step.FindRow(maxScrolls = ORDER_SCROLLS), Step.OpenCoupangDetail,
            Step.WaitFor(ORDER_DETAIL), Step.ReadDetail(COUPANG_END))
        "gmarket" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(GMARKET_TAB),
            Step.TapLabel(ORDER_LIST), Step.VerifyOrderList, Step.FindRow(maxScrolls = ORDER_SCROLLS),
            Step.WaitFor(ORDER_DETAIL), Step.ReadDetail(GMARKET_END))
        else -> emptyList()
    }
    /** Delivery apps: an early tab tap can be ignored. While the tab is still there and its page is not, tap it again. */
    fun repeatTab(root: ScreenNode, steps: List<Step>, index: Int): Int? {
        val tab = steps.getOrNull(index - 1) as? Step.TapLabel ?: return null
        val page = steps.getOrNull(index) as? Step.WaitFor ?: return null
        if (root.texts().any { it.contains(page.text) } || SafeTap.labelTarget(root, tab.label) == null) return null
        return index - 1
    }
    fun parser(source: String): ReceiptParser? = when (source) {
        "lottemart" -> LotteMartParser()
        "emart" -> EmartParser()
        "naverpay" -> NaverPayParser()
        "11st" -> ElevenStParser()
        "baemin" -> BaeminParser()
        "coupangeats" -> CoupangEatsParser()
        "coupang" -> CoupangParser()
        "gmarket" -> GmarketParser()
        else -> null
    }
}
