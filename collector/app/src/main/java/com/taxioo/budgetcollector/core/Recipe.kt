package com.taxioo.budgetcollector.core

sealed class Step {
    data class Launch(val packageName: String) : Step()
    data class TapLabel(val label: String) : Step()
    data class WaitFor(val text: String, val timeoutMs: Long = 15000) : Step() {
        init { require(timeoutMs in 1..15000) }
    }
    data class FindRow(val previousMonth: String? = null, val maxScrolls: Int = 3) : Step()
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
    const val LOTTE_DETAIL = "결제금액"
    const val LOTTE_END = "단수할인"
    const val NAVER_TAB = "결제"
    const val NAVER_LIST = "전체 결제내역"
    const val NAVER_DETAIL = "주문 상세정보"
    const val NAVER_END = "카드 간편결제"
    const val BAEMIN_TAB = "하단탭바 주문내역탭"
    const val BAEMIN_LIST = "주문상세"
    const val BAEMIN_DETAIL = "주문일시"
    const val BAEMIN_END = "결제방법"
    const val COUPANGEATS_TAB = "주문내역"
    const val COUPANGEATS_LIST = "과거 주문 내역"
    const val COUPANGEATS_DETAIL = "총 결제금액"
    const val COUPANGEATS_END = "총 결제금액"
    const val MAX_RUN_MS = 90000L
    const val MIN_TAP_DELAY_MS = 800L
    const val MAX_TAP_DELAY_MS = 2000L
    fun forStore(source: String): List<Step> = when (source) {
        "lottemart" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(LOTTE_TAB),
            Step.WaitFor(LOTTE_LIST), Step.FindRow(previousMonth = LOTTE_PREVIOUS),
            Step.WaitFor(LOTTE_DETAIL), Step.ReadDetail(LOTTE_END))
        "naverpay" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(NAVER_TAB),
            Step.TapLabel(NAVER_LIST), Step.FindRow(), Step.WaitFor(NAVER_DETAIL), Step.ReadDetail(NAVER_END))
        "baemin" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(BAEMIN_TAB),
            Step.WaitFor(BAEMIN_LIST), Step.FindRow(maxScrolls = 3), Step.WaitFor(BAEMIN_DETAIL), Step.ReadDetail(BAEMIN_END))
        "coupangeats" -> listOf(Step.Launch(StoreMatcher.shop(source).packageName), Step.TapLabel(COUPANGEATS_TAB),
            Step.WaitFor(COUPANGEATS_LIST), Step.FindRow(maxScrolls = 3), Step.WaitFor(COUPANGEATS_DETAIL), Step.ReadDetail(COUPANGEATS_END))
        else -> emptyList()
    }
    fun parser(source: String): ReceiptParser? = when (source) {
        "lottemart" -> LotteMartParser()
        "naverpay" -> NaverPayParser()
        "baemin" -> BaeminParser()
        "coupangeats" -> CoupangEatsParser()
        else -> null
    }
}
