package com.taxioo.sharedbudget.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class ParsingTest {
    private val now = LocalDateTime.of(2026, 11, 2, 18, 0)
    private fun parse(text: String, at: LocalDateTime = now) = Parsing.parseMessage(text, at)!!

    @Test fun bankMessagesAndCheckCardWithdrawalsAreIgnoredEvenWithCardNames() {
        for (line in listOf("신한카드 출금 1,000원 잔액2,000원", "KB국민체크카드출금 1,000원",
            "신한카드 승인 1,000원 자동이체", "카드 대금 1,000원", "체크카드 입금 1,000원",
            "카드결제 1,000원 전자금융출금", "카드결제 1,000원 지급 잔액 2,000원")) {
            assertNull(Parsing.parseMessage(line, now))
        }
    }

    @Test fun decemberMessageReadInJanuary() {
        assertEquals("2026-12-31 23:50", parse("신한카드(1234) 승인 12/31 23:50 1,000원 테스트가게",
            LocalDateTime.of(2027, 1, 2, 9, 0)).occurredAt)
        assertEquals("2026-11-02 18:00", parse("삼성카드 승인 15/99 25:99 1,000원").occurredAt)
        assertEquals("2026-11-01 09:00", parse("삼성카드 승인 11/01 1,000원 09:00").occurredAt)
    }

    @Test fun cardDigitsAndIssuerUseOnlyHeaders() {
        for (text in listOf("삼성1234승인", "삼성카드(1234)", "삼성 카드 1234 승인", "카드 (1234)")) {
            assertEquals("1234", Parsing.cardDigits(text))
        }
        assertNull(Parsing.cardDigits("삼성카드 1234원 승인"))
        assertNull(Parsing.cardDigits("삼성카드 12345678 승인"))
        assertEquals("삼성카드", Parsing.issuer("삼성1234승인"))
        assertEquals("KB국민카드", Parsing.issuer("KB 국민카드(1234)"))
        assertEquals("KB국민체크", Parsing.issuer("국민체크(5678)"))
        assertEquals("BC카드", Parsing.issuer("비씨카드"))
        assertNull(Parsing.issuer("롯데마트"))
        assertEquals("승인 1,000원", Parsing.normalize(" [Web발신]\r 승인\t 1,000원\n"))
        assertTrue(Parsing.isAd("[광고] 승인 1,000원"))
        assertFalse(Parsing.isAd(null))
    }

    @Test fun shinhanSingleLine() {
        val tx = parse("[Web발신]\n신한카드(1234)승인 홍*동 12,345원(일시불)11/02 12:34 테스트카페 누적123,456원")
        assertEquals(12345L, tx.amount)
        assertEquals("테스트카페", tx.counterparty)
        assertEquals("신한카드", tx.method)
    }

    @Test fun merchantWordsThatAlsoNameCardCompaniesSurviveWhitespaceVariants() {
        for (merchant in listOf("우리 가게", "우리가게", "우리 슈퍼", "우리슈퍼", "현대 식당", "현대식당", "하나 가게")) {
            for (message in listOf(
                "신한카드(1234)승인 홍*동 12,000원(일시불)11/02 12:34 $merchant",
                "신한카드(1234)승인 홍*동\n12,000원(일시불)\n11/02 12:34\n$merchant",
            )) {
                assertEquals(message, merchant, parse(message).counterparty)
            }
        }
    }

    @Test fun cardCompanyAndAppHeadersRemainExcludedFromMerchant() {
        for (header in listOf("우리카드(1234)승인", "우리1234승인", "우리\n우리카드(1234)승인",
            "신한 SOL페이\n신한카드(1234)승인", "KB Pay\nKB국민카드(1234)승인")) {
            assertEquals(header, "우리 가게", parse("$header 홍*동 12,000원(일시불)11/02 12:34 우리 가게").counterparty)
            assertNull(header, parse("$header 홍*동 12,000원(일시불)11/02 12:34").counterparty)
        }
    }

    @Test fun samsungMultiline() {
        val tx = parse("삼성1234승인 홍*동\n8,900원 일시불\n11/02 13:05 GS25 테스트점\n누적456,000원")
        assertEquals(Triple(8900L, "GS25 테스트점", "삼성카드"), Triple(tx.amount, tx.counterparty, tx.method))
    }

    @Test fun kbCardPushTitleAndText() {
        val tx = parse("KB국민카드 승인\n홍*동님 32,000원 일시불\n11/02 19:20\n배달의민족\n누적 512,000원")
        assertEquals(32000L to "배달의민족", tx.amount to tx.counterparty)
    }

    @Test fun hyundaiHeaderProductNameIgnored() {
        val tx = parse("현대카드 M 승인\n홍*동\n15,000원 3개월\n11/02 20:00\n쿠팡\n누적 600,000원")
        assertEquals("쿠팡", tx.counterparty)
    }

    @Test fun pushWithoutDatetimeUsesNow() {
        val tx = parse("KB Pay\n카카오T 택시 13,200원 결제되었습니다")
        assertEquals(13200L, tx.amount)
        assertEquals("카카오T 택시", tx.counterparty)
        assertEquals("2026-11-02 18:00", tx.occurredAt)
    }

    @Test fun checkCardSms() {
        val tx = parse("KB국민체크(1234) 홍*동님 11/02 12:34 5,600원 테스트카페 사용")
        assertEquals("KB국민체크" to "테스트카페", tx.method to tx.counterparty)
    }

    @Test fun cancel() {
        val tx = parse("신한카드(1234)승인취소 홍*동 12,345원 11/02 14:00 테스트카페")
        assertTrue(tx.cancel)
        assertTrue(parse("삼성1234취소 홍*동 1,000원").cancel)
        assertNull(Parsing.parseMessage("예약 취소 수수료 1,000원", now))
    }

    @Test fun cumulativeAmountNotTaken() {
        assertEquals(4500L, parse("롯데카드 누적 300,000원\n4,500원 승인\n이디야커피").amount)
    }

    // ---------- 그 밖 ----------
    @Test fun nonTransactionsIgnored() {
        assertNull(Parsing.parseMessage("[Web발신]\n[KB국민은행] 인증번호 [123456]를 입력해주세요", now))
        assertNull(Parsing.parseMessage("", now))
    }

    @Test fun adsAndNoticesIgnored() {
        for (text in listOf(
            "(광고)[신한카드] 이번 달 신한카드로 결제하면 최대 10,000원 캐시백!\n무료수신거부 080-123-4567",
            "[Web발신]\n[광고][현대카드] 카드 결제 시 5,000원 할인 쿠폰 증정",
            "신한 SOL페이\n편의점에서 결제하면 3,000원 캐시백 혜택을 드려요",
            "KB Pay\nKB국민카드 첫 결제 고객께 20,000원 지원 이벤트",
            "[현대카드] 11월 결제예정금액은 12,300원입니다. 결제일 11/12",
            "[IBK카드] 이용대금 14,000원이 11/16 출금될 예정입니다",
            "[신한카드 승인 거절] 홍*동(1234) 거절금액 1,000원",
            "KB Pay\n[KB국민카드]홍*동님 11/16 결제금액 1,000원(11/03기준)",
            "[현대카드] 홍*동님 11/12 결제금액 2,000원(11/01기준) 명세서",
        )) assertNull(Parsing.parseMessage(text, now))
        assertNull(Parsing.parseMessage("삼성카드 승인 999999999999999999999원", now))
        assertEquals(12300L, parse("[신한카드(1234)승인] 홍*동\n- 승인금액: 12,300원(일시불)\n" +
            "- 승인일시: 11/03 21:22\n- 가맹점명: 테스트 가게\n- 누적금액: 20,000원").amount)
    }

    @Test fun discountLineDoesNotHideApproval() {
        val tx = parse("신한카드(1234)승인 홍*동 12,000원(일시불)11/02 12:34 테스트카페\n할인 1,000원")
        assertEquals(12000L to "테스트카페", tx.amount to tx.counterparty)
        assertEquals(13200L, parse("KB Pay\n카카오T 택시 13,200원 결제되었습니다").amount)
    }
}
