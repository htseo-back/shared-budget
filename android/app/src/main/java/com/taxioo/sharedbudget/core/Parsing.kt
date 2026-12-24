package com.taxioo.sharedbudget.core

import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class Parsed(
    val amount: Long,
    val counterparty: String?,
    val method: String,
    val occurredAt: String,
    val cancel: Boolean,
)

object Parsing {
    private val HEADER_TAG_RE = Regex("""\[(?:Web발신|웹발신|국외발신|국제발신|광고)\]""")
    private val DT_RE = Regex("""(?<!\d)(\d{1,2})/(\d{1,2})\s*(\d{1,2}):(\d{2})(?::\d{2})?(?!\d)""")
    private val DATE_RE = Regex("""(?<!\d)(\d{1,2})/(\d{1,2})(?!\d)""")
    private val TIME_RE = Regex("""(?<!\d)(\d{1,2}):(\d{2})(?::\d{2})?(?!\d)""")
    private val BALANCE_RE = Regex("""잔액\s*[:：]?\s*(-?[\d,]+)\s*원?""")
    private val WON_RE = Regex("""(?<![\d,.])(\d{1,3}(?:,\d{3})+|\d+)\s*원""")
    private val BANK_RE = Regex("""입금|출금|이체|인출|송금|카드\s*대금|자동\s*납부""")

    // 광고·안내는 거래가 아니다. 카드사 앱 알림·문자에도 금액과 '카드·결제'가 들어 있어 따로 거른다.
    private val AD_RE = Regex("""[(\[<]\s*광고\s*[)\]>]|무료\s*수신\s*거부|수신\s*거부""")
    // 승인 거절, 결제 예정·청구 안내 ('11/16 결제금액 …(11/03기준)')
    private val NOTICE_RE = Regex("""거절|결제\s*예정|청구\s*(?:금액|예정)|명세서|이용\s*대금|결제일|납부\s*(?:예정|안내)|미납|연체|\d{1,2}/\d{1,2}\s*기준""")
    // 실제 결제 흔적이 없을 때만 안내로 보는 문구 (혜택 광고, 결제할 금액 안내)
    private val PROMO_RE = Regex("""할인|캐시백|이벤트|혜택|쿠폰|증정|응모|당첨|프로모션|드려요|드립니다|받으세요|받아\s*가세요|신청|가입|최대|무이자|%|EVENT|결제\s*금액|출금\s*예정""")
    private val DONE_RE = Regex("""승인|일시불|할부|누적|취소|결제\s*(?:되었|됐|완료)|사용\s*(?:되었|됐|완료)|이용\s*(?:되었|됐|완료)""")

    private const val CARD_CO = "(KB\\s*국민|NH\\s*농협|IBK\\s*기업|SC\\s*제일|신한|삼성|국민|현대|롯데|하나|우리|BC|비씨|" +
        "NH|농협|씨티|카카오뱅크|케이뱅크|토스|IBK|기업|수협|신협|우체국|광주|전북|부산|대구|경남|제주)"
    private val CARD_CO_WORD_RE = Regex(CARD_CO)
    private val CARD_CO_RE = Regex(CARD_CO + """\s*(체크카드|신용카드|카드|체크)\s*(?:\(\s*\d{3,4}\s*\)|\d{4})?""")
    private val CARD_NO_RE = Regex(CARD_CO + """\s*\(?\s*\d{4}\s*\)?(?=\s*(?:승인|취소|사용|결제))""")
    private val CARD_DIGITS_RE = Regex(CARD_CO + """\s*(?:체크카드|신용카드|카드|체크)?\s*\(?\s*(\d{4})\s*\)?(?![\d,.:원])""")
    private val PAREN_DIGITS_RE = Regex("""\(\s*(\d{4})\s*\)""")
    private val CARD_CO_NAMES = mapOf(
        "KB국민" to "KB국민", "국민" to "KB국민", "NH농협" to "NH농협", "NH" to "NH농협", "농협" to "NH농협",
        "IBK기업" to "IBK기업", "IBK" to "IBK기업", "기업" to "IBK기업", "SC제일" to "SC제일", "비씨" to "BC",
    )

    private val MERCHANT_NOISE = listOf(
        Regex("""(누적|잔액|한도|잔여|이용가능(?:한도)?|포인트|할인)\s*(?:금액)?\s*[:：]?\s*-?[\d,]+\s*원?"""),
        WON_RE, DT_RE, DATE_RE, TIME_RE,
        Regex("""\d{1,2}\s*개월"""),
        Regex("""\(\s*\d{3,4}\s*\)"""),
        Regex("""\d{4}[-*]+[\d*-]*"""),
        Regex("""\*{2,}\d{2,4}"""),
        Regex("""[가-힣A-Za-z]\*+[가-힣A-Za-z*]{0,3}\s*님?"""),
        Regex("""[가-힣]{2,4}\s*님"""),
        Regex("""(가맹점명?|사용처|이용처|승인처|이용금액|결제금액|승인금액|금액|이용일시|승인일시|일시|할부)\s*[:：]"""),
    )

    // 알림 머리말·거래 조각. 카드사 단어는 가게명의 일부인지 guessMerchant에서 구분한다.
    private val STOP_WORD_RE = Regex(
        "(?:승인|취소|사용|결제|이용|일시불|할부|해외|국내|알림|안내|내역|체크|신용|카드|님|원|고객|완료|됨|" +
            "되었습니다|됐습니다|했습니다|하였습니다|입니다|Pay|PAY|pay|페이|SOL|쏠|앱|KB|NH|BC|신한|삼성|국민|" +
            "현대|롯데|하나|우리|비씨|농협|씨티|IBK|기업|토스|카카오뱅크)+"
    )

    // 기존 장보기 분류에서 마트보다 먼저 걸러지던 업종만 남긴다.
    private val BEFORE_MART = listOf(
        "스타벅스", "STARBUCKS", "커피", "카페", "COFFEE", "CAFE", "투썸", "이디야", "메가MGC", "메가커피",
        "빽다방", "컴포즈", "폴바셋", "블루보틀", "할리스", "엔제리너스", "파스쿠찌", "공차", "베이커리", "파리바게뜨", "뚜레쥬르",
        "배달의민족", "배민", "우아한형제들", "요기요", "쿠팡이츠", "위대한상상",
        "GS25", "지에스25", "CU", "씨유", "비지에프", "세븐일레븐", "코리아세븐", "이마트24", "미니스톱",
        "택시", "TAXI", "카카오T", "카카오모빌리티", "티머니", "코레일", "KTX", "SRT", "에스알", "지하철", "버스",
        "주유", "충전소", "GS칼텍스", "SK에너지", "S-OIL", "에쓰오일", "오일뱅크", "하이패스", "도로공사", "주차", "쏘카", "타다",
        "넷플릭스", "NETFLIX", "유튜브", "YOUTUBE", "스포티파이", "SPOTIFY", "멜론", "디즈니", "DISNEY", "티빙", "TVING",
        "웨이브", "왓챠", "쿠팡와우", "네이버플러스", "APPLE.COM", "애플", "GOOGLE", "구글", "OPENAI", "CHATGPT", "ANTHROPIC", "CLAUDE",
        "SKT", "SK텔레콤", "KT ", "케이티", "LGU", "LG U+", "유플러스", "알뜰폰",
    )
    private val MART = listOf("이마트", "홈플러스", "롯데마트", "코스트코", "COSTCO", "노브랜드", "하나로마트", "트레이더스", "킴스클럽")

    internal fun isMart(name: String?): Boolean {
        val hay = name.orEmpty().uppercase() + " "
        return MART.any { it in hay } && BEFORE_MART.none { it.uppercase() in hay }
    }

    private val FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** 줄 단위로 정리하고 [Web발신] 같은 꼬리표를 지운다. */
    fun normalize(text: String?): String {
        val t = HEADER_TAG_RE.replace((text ?: "").replace('\r', '\n').replace(' ', ' ').replace("​", ""), " ")
        return t.split('\n').map { it.replace(Regex("[ \t]+"), " ").trim() }.filter { it.isNotEmpty() }.joinToString("\n")
    }

    fun parseMessage(text: String?, now: LocalDateTime = LocalDateTime.now(SharedRules.SEOUL)): Parsed? {
        if (isAd(text)) return null
        val clean = normalize(text)
        // 체크카드 출금 문자에도 카드사와 금액이 함께 찍힌다.
        if (BANK_RE.containsMatchIn(clean) || ("지급" in clean && BALANCE_RE.containsMatchIn(clean))) return null
        if (isNotice(clean)) return null
        if (!Regex("승인|카드|체크|결제").containsMatchIn(clean) && !CARD_NO_RE.containsMatchIn(clean)) return null
        return parseCard(clean, now)
    }

    /** (광고)·[광고] 표시나 수신거부 안내가 있는 문자·알림. normalize가 [광고]를 지우므로 원문으로 본다. */
    fun isAd(text: String?): Boolean = AD_RE.containsMatchIn(text ?: "")

    /** 결제 예정·청구 안내이거나, 혜택 문구만 있고 실제 결제 흔적(승인·일시불·누적·결제 완료·시각)이 없는 카드사 알림. */
    private fun isNotice(clean: String): Boolean = NOTICE_RE.containsMatchIn(clean) ||
        (PROMO_RE.containsMatchIn(clean) && !DONE_RE.containsMatchIn(clean) && !DT_RE.containsMatchIn(clean))

    fun issuer(text: String?): String? {
        val clean = normalize(text)
        val match = CARD_CO_RE.find(clean) ?: CARD_NO_RE.find(clean)
        if (match == null) return when {
            clean.startsWith("KB Pay", ignoreCase = true) -> "KB국민카드"
            clean.startsWith("신한 SOL", ignoreCase = true) -> "신한카드"
            else -> null
        }
        val name = match.groupValues[1].replace(Regex("\\s+"), "")
        val check = match.groupValues.size > 2 && "체크" in match.groupValues[2]
        return (CARD_CO_NAMES[name] ?: name) + if (check) "체크" else "카드"
    }

    private fun parseCard(text: String, now: LocalDateTime): Parsed? {
        var prevEnd = 0
        for (m in WON_RE.findAll(text)) {
            val before = text.substring(maxOf(prevEnd, m.range.first - 8), m.range.first)
            prevEnd = m.range.last + 1
            if (Regex("누적|잔액|한도|잔여|이용가능|포인트|할인").containsMatchIn(before)) continue
            val amount = m.groupValues[1].replace(",", "").toIntOrNull() ?: return null
            if (amount <= 0) return null
            return Parsed(amount.toLong(), guessMerchant(text), issuer(text) ?: "카드",
                extractDatetime(text, now).format(FMT), "취소" in text)
        }
        return null
    }

    private fun guessMerchant(text: String): String? {
        val primary = mutableListOf<String>()
        val secondary = mutableListOf<String>()
        for (raw in text.split(Regex("[\n|]"))) {
            var line = raw
            var isHeader = false
            for (rx in listOf(CARD_CO_RE, CARD_NO_RE)) {
                if (rx.containsMatchIn(line)) {
                    isHeader = true
                    line = rx.replace(line, " ")
                }
            }
            for (rx in MERCHANT_NOISE) line = rx.replace(line, " ")
            val tokens = line.split(Regex("""[\s()\[\]{}<>:：,·]+""")).map { it.replace(Regex("에서$"), "") }
                .filter { it.length >= 2 && !Regex("""[\d,.\-*]+""").matches(it) }
            val words = tokens.filterIndexed { index, word ->
                // '우리 가게'의 '우리'는 가게명의 일부다. 뒤에 가게명 단어가 있을 때만 보존해
                // 카드사만 있는 줄이나 '신한 SOL페이' 같은 알림 머리말은 계속 제외한다.
                !STOP_WORD_RE.matches(word) || (CARD_CO_WORD_RE.matches(word) &&
                    tokens.getOrNull(index + 1)?.let { !STOP_WORD_RE.matches(it) } == true)
            }
            if (words.isNotEmpty()) (if (isHeader) secondary else primary).add(words.joinToString(" "))
        }
        return (primary.ifEmpty { secondary }).firstOrNull()?.take(40)
    }

    /** 카드 승인 문자·알림에 찍힌 카드번호 끝 4자리 (예: 신한카드(1234), 삼성1234승인). 없으면 null. */
    fun cardDigits(text: String?): String? {
        val t = normalize(text)
        return CARD_DIGITS_RE.find(t)?.groupValues?.get(2) ?: PAREN_DIGITS_RE.find(t)?.groupValues?.get(1)
    }

    private fun extractDatetime(s: String, now: LocalDateTime): LocalDateTime {
        DT_RE.find(s)?.let { m ->
            val (mo, d, hh, mi) = m.destructured
            return buildDt(mo.toInt(), d.toInt(), hh.toInt(), mi.toInt(), now)
        }
        val dm = DATE_RE.find(s)
        val tm = TIME_RE.find(s)
        val mo = dm?.groupValues?.get(1)?.toInt() ?: now.monthValue
        val d = dm?.groupValues?.get(2)?.toInt() ?: now.dayOfMonth
        val hh = tm?.groupValues?.get(1)?.toInt() ?: now.hour
        val mi = tm?.groupValues?.get(2)?.toInt() ?: now.minute
        return buildDt(mo, d, hh, mi, now)
    }

    /** 문자에는 연도가 없으므로 미래로 튀면 작년으로 본다 (1월에 12월 문자를 가져오는 경우). */
    private fun buildDt(mo: Int, d: Int, hh: Int, mi: Int, now: LocalDateTime): LocalDateTime = try {
        val dt = LocalDateTime.of(now.year, mo, d, hh, mi)
        if (dt.isAfter(now.plusDays(2))) dt.withYear(now.year - 1) else dt
    } catch (e: DateTimeException) {
        now.withSecond(0).withNano(0)
    }
}
