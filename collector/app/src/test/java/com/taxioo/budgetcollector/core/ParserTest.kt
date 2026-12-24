package com.taxioo.budgetcollector.core

import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class ParserTest {
    @Test fun depthFirstPrefersTextAndFallsBackToDescription() {
        val root = ScreenNode(text = "one", desc = "ignored", children = listOf(
            ScreenNode(desc = "two", children = listOf(ScreenNode(text = "three"))), ScreenNode(text = "", desc = "four")))
        assertTrue("depth-first labels", root.texts() == listOf("one", "two", "three", "four"))
        assertTrue("node is redacted", !root.toString().contains("one"))
    }
    @Test fun lotteExpectedLinesAndTotals() {
        val r = Fixtures.receipt("lottemart")
        assertTrue("store and time", r.storeLabel == "롯데마트 테스트점" && r.purchasedAt == OffsetDateTime.parse("2026-01-10T18:30+09:00"))
        assertTrue("totals", listOf(r.itemsTotal, r.discountTotal, r.deliveryFee, r.adjustTotal, r.paidAmount) == listOf(94960, 23667, 0, -3, 71290))
        assertTrue("sequential line numbers", r.lines.map { it.lineNo } == (1..11).toList())
        val items = r.lines.filter { it.kind == "item" }
        assertTrue("exact item names", items.map { it.name } == listOf("한우 불고기", "고당도 감귤 2kg", "양념 소불고기 세트", "부추 오리주물럭", "재사용 봉투 (테스트구)", "꿀 유자차", "레몬생강차"))
        assertTrue("item amounts", items.map { it.amount } == listOf(12900, 12990, 25800, 22980, 490, 9900, 9900))
        assertTrue("unit prices and quantities", items.all { it.unitPrice == it.amount && it.quantity == 1 })
        val discounts = r.lines.filter { it.kind == "discount" }
        assertTrue("discount names", discounts.map { it.name } == listOf("L_할인 40%", "할인쿠폰 15%", "M+N 1+1덤"))
        assertTrue("discount references", discounts.map { it.appliesTo } == listOf(3, 5, 8))
        assertTrue("discount amounts", discounts.map { it.amount } == listOf(-10320, -3447, -9900))
        assertTrue("rounding line", r.lines.last().kind == "adjust" && r.lines.last().amount == -3 && r.lines.last().name == "단수할인")
        assertTrue("first numeric identity", r.rawKey == "00000000000000000000071290")
        assertTrue("receipt redacted", r.toString() == "Receipt(redacted)" && r.lines.all { it.toString() == "ReceiptLine(redacted)" })
    }
    @Test fun naverExpectedLinesAndTotalsExcludingAdvertising() {
        val r = Fixtures.receipt("naverpay")
        assertTrue("store and time", r.storeLabel == "테스트 브랜드스토어" && r.purchasedAt == OffsetDateTime.parse("2026-01-10T20:15:30+09:00"))
        assertTrue("identity", r.rawKey == "2026011000000001")
        assertTrue("totals", listOf(r.itemsTotal, r.discountTotal, r.deliveryFee, r.adjustTotal, r.paidAmount) == listOf(16610, 4660, 0, 0, 11950))
        assertTrue("two lines", r.lines.size == 2)
        val item = r.lines[0]
        assertTrue("item fields", item.lineNo == 1 && item.kind == "item" && item.name == "테스트 라면 묶음(120g X 20개)" && item.amount == 16610 && item.quantity == 1 && item.unitPrice == 16610)
        val discount = r.lines[1]
        assertTrue("discount fields", discount.lineNo == 2 && discount.name == "쿠폰할인" && discount.amount == -4660 && discount.appliesTo == null)
        assertTrue("ad prices absent", r.lines.none { it.amount == 26750 || it.amount == 33440 || it.amount == 3500 })
    }
    @Test fun allParsersRejectOneWonMismatches() {
        for ((source, old, new) in listOf(Triple("lottemart", "71,290", "71,291"), Triple("naverpay", "11,950원", "11,951원"),
            Triple("baemin", "9,800원", "9,801원"), Triple("coupangeats", "21,860원", "21,861원"))) {
            val root = Fixtures.text(Fixtures.load("$source-detail"), old, new)
            assertTrue("changed paid total rejected", Recipes.parser(source)!!.parse(root) == null)
        }
        for ((source, old, new) in listOf(Triple("lottemart", "합    계                 94,960", "합    계                 94,961"),
            Triple("naverpay", "16,610원", "16,611원"), Triple("baemin", "14,900원", "14,901원"),
            Triple("coupangeats", "30,000원", "30,001원"))) {
            assertTrue("changed item total rejected", Recipes.parser(source)!!.parse(Fixtures.text(Fixtures.load("$source-detail"), old, new)) == null)
        }
    }
    @Test fun parsersIgnoreDuplicateParentDescriptions() {
        for (source in listOf("lottemart", "naverpay", "baemin", "coupangeats", "coupang", "gmarket")) {
            val root = Fixtures.load("$source-detail")
            val duplicate = ScreenNode(desc = root.texts().joinToString(" "), children = listOf(root))
            assertTrue("aggregate labels do not duplicate items", Recipes.parser(source)!!.parse(duplicate)?.lines == Fixtures.receipt(source).lines)
        }
    }
    @Test fun naverSupportsJoinedSellerLabelAndPriceWithoutOriginal() {
        var root = Fixtures.load("naverpay-detail")
        root = Fixtures.map(root) { node ->
            if (node.label == "16,610") ScreenNode() else node
        }
        root = Fixtures.text(root, "16,610원", "11,950원")
        root = Fixtures.text(root, "-4,660원", "0원")
        val r = NaverPayParser().parse(root)
        assertTrue("fallback to displayed price", r != null && r.itemsTotal == 11950 && r.paidAmount == 11950 && r.discountTotal == 0)
    }
    @Test fun naverPointUseAndDeliveryAreIncludedInArithmetic() {
        val root = Fixtures.load("naverpay-detail")
        val labels = root.parserTexts(true)
        val payment = labels.indexOf("카드 간편결제")
        val changed = labels.toMutableList().apply {
            this[payment + 1] = "11,450원"
            addAll(payment, listOf("포인트 사용", "500원"))
            val delivery = indexOf("배송비")
            this[delivery + 1] = "1000원"
            this[indexOf("카드 간편결제") + 1] = "12,450원"
        }
        val r = NaverPayParser().parse(ScreenNode(children = changed.map { ScreenNode(text = it) }))
        assertTrue("point and delivery totals", r != null && r.adjustTotal == -500 && r.deliveryFee == 1000 && r.paidAmount == 12450)
        assertTrue("line order", r?.lines?.map { it.kind } == listOf("item", "discount", "delivery", "adjust"))
    }
    @Test fun incompleteOrMalformedScreensReturnNullWithoutOriginalErrors() {
        for (parser in listOf(LotteMartParser(), NaverPayParser(), BaeminParser(), CoupangEatsParser())) {
            assertNull(parser.parse(ScreenNode(text = "not a receipt")))
            assertNull(parser.parse(ScreenNode()))
        }
        val date = Fixtures.text(Fixtures.load("lottemart-detail"), "2026-01-10", "2026-99-99")
        assertNull(LotteMartParser().parse(date))
    }
    @Test fun baeminExpectedLinesTotalsAndIdentity() {
        val r = Fixtures.receipt("baemin")
        assertEquals("baemin", r.source)
        assertEquals("테스트 덮밥집", r.storeLabel)
        assertEquals(OffsetDateTime.parse("2026-01-10T12:05+09:00"), r.purchasedAt)
        assertEquals("T1TEST000001", r.rawKey)
        assertEquals(listOf(14900, 8100, 3000, 0, 9800), listOf(r.itemsTotal, r.discountTotal, r.deliveryFee, r.adjustTotal, r.paidAmount))
        assertEquals(listOf(ReceiptLine(1, "item", "차슈 덮밥", 11900, 11900, 1),
            ReceiptLine(2, "item", "계란 추가", 3000, 1500, 2), ReceiptLine(3, "delivery", "배달팁", 3000),
            ReceiptLine(4, "discount", "배민클럽 할인", -3000), ReceiptLine(5, "discount", "즉시할인", -4000),
            ReceiptLine(6, "discount", "쿠폰할인", -1100)), r.lines)
        assertTrue(r.valid())
        assertTrue("private delivery text absent", r.lines.none { it.name.contains("010") || it.name.contains("주소") })
    }
    @Test fun coupangEatsExpectedLinesTotalsAndIdentity() {
        val r = Fixtures.receipt("coupangeats")
        assertEquals("coupangeats", r.source)
        assertEquals("시험 치킨 역삼점", r.storeLabel)
        assertEquals(OffsetDateTime.parse("2026-01-10T19:19+09:00"), r.purchasedAt)
        assertEquals("0A12B3|2026-01-10 19:19", r.rawKey)
        assertEquals(listOf(30000, 7700, 0, -440, 21860), listOf(r.itemsTotal, r.discountTotal, r.deliveryFee, r.adjustTotal, r.paidAmount))
        assertEquals(listOf(ReceiptLine(1, "item", "마늘 치킨 세트 (순살 선택 (마늘))", 27000),
            ReceiptLine(2, "item", "치즈볼 (5개)", 3000), ReceiptLine(3, "discount", "메뉴할인", -2700),
            ReceiptLine(4, "discount", "할인금액", -5000), ReceiptLine(5, "adjust", "쿠팡캐시 결제", -440)), r.lines)
        assertTrue(r.valid())
        assertTrue("no private footer content", r.lines.none { it.name.contains("주소") || it.name.contains("결제완료") || it.name.contains("수수료") })
    }
    @Test fun deliveryReceiptKeysUseTheUnchangedHashContract() {
        for ((source, rawKey) in listOf("baemin" to "T1TEST000001", "coupangeats" to "0A12B3|2026-01-10 19:19")) {
            val expected = java.security.MessageDigest.getInstance("SHA-256").digest("$source:$rawKey".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            assertEquals(expected, ReceiptKey.of(source, Fixtures.receipt(source).rawKey))
        }
        val later = CoupangEatsParser().parse(Fixtures.text(Fixtures.load("coupangeats-detail"), "2026-01-10 19:19", "2026-01-11 19:19"))!!
        assertNotEquals(ReceiptKey.of("coupangeats", Fixtures.receipt("coupangeats").rawKey), ReceiptKey.of("coupangeats", later.rawKey))
    }
    @Test fun baeminDiscountSummaryIsCrossCheckedIndependentlyOfPaidTotal() {
        val root = Fixtures.load("baemin-detail")
        assertNull(BaeminParser().parse(Fixtures.text(root, "-8,100원", "-8,101원")))
        val balanced = Fixtures.text(Fixtures.text(root, "-3,000원", "-2,000원"), "9,800원", "10,800원")
        assertNull("balanced paid total cannot hide a missing discount", BaeminParser().parse(balanced))
        val labels = root.parserTexts().toMutableList()
        labels.add(labels.indexOf("총 할인받은 금액"), "총 할인받은 금액")
        val duplicate = BaeminParser().parse(ScreenNode(children = labels.map { ScreenNode(text = it) }))
        assertEquals(Fixtures.receipt("baemin").lines, duplicate?.lines)
    }
    @Test fun baeminUsesLineTotalAndExplicitQuantityRatherThanDisplayedUnitPrice() {
        val root = Fixtures.load("baemin-detail")
        val wrongUnit = Fixtures.text(root, "(1,500원)", "(99,999원)")
        assertEquals(1500, BaeminParser().parse(wrongUnit)?.lines?.get(1)?.unitPrice)
        val fractional = BaeminParser().parse(Fixtures.text(root, "3,000원2개", "3,000원7개"))
        assertNotNull(fractional)
        assertEquals(7, fractional!!.lines[1].quantity)
        assertNull(fractional.lines[1].unitPrice)
        assertNull(BaeminParser().parse(Fixtures.text(root, "3,000원2개", "3,000원0개")))
    }
    @Test fun baeminPointUseIsAnAdjustmentAndPostPaymentSummaryIsIgnored() {
        val labels = Fixtures.load("baemin-detail").parserTexts().toMutableList()
        val paid = labels.indexOf("결제금액")
        labels[paid + 1] = "9,300원"
        labels.addAll(paid, listOf("배민머니 사용", "-500원"))
        val r = BaeminParser().parse(ScreenNode(children = labels.map { ScreenNode(text = it) }))
        assertNotNull(r)
        assertEquals(-500, r!!.adjustTotal)
        assertEquals(8100, r.discountTotal)
        assertEquals(9300, r.paidAmount)
        assertEquals(ReceiptLine(7, "adjust", "배민머니 사용", -500), r.lines.last())
    }
    @Test fun baeminDoesNotParseDeliveryInformationEvenIfItLooksLikeAnItem() {
        val root = Fixtures.map(Fixtures.load("baemin-detail")) { node ->
            if (node.label.startsWith("전화번호")) ScreenNode(text = "주소 010-0000-0000가격: (1원)1원1개") else node
        }
        assertEquals(Fixtures.receipt("baemin").lines, BaeminParser().parse(root)?.lines)
        assertNull(BaeminParser().parse(Fixtures.text(root, "결제방법", "누락")))
    }
    @Test fun baeminValidatesKoreanDateAndTwelveHourClock() {
        val root = Fixtures.load("baemin-detail")
        assertEquals(OffsetDateTime.parse("2026-01-10T00:05+09:00"),
            BaeminParser().parse(Fixtures.text(root, "오후 12:05", "오전 12:05"))?.purchasedAt)
        for (stamp in listOf("2026년 2월 30일 오후 12:05", "2026년 1월 10일 오후 13:05", "2026년 1월 10일 오전 00:05"))
            assertNull(BaeminParser().parse(Fixtures.text(root, "2026년 1월 10일 오후 12:05", stamp)))
    }
    @Test fun coupangEatsRejectsDuplicateCardRowsAndTotalMismatch() {
        val root = Fixtures.load("coupangeats-detail")
        val duplicate = Fixtures.map(root) { node ->
            if (node.viewId?.endsWith("/footerContainer") == true) ScreenNode(viewId = node.viewId, children = node.children +
                ScreenNode(children = listOf(ScreenNode(viewId = "title", text = "다른 카드 결제"), ScreenNode(viewId = "content", text = "0원")))) else node
        }
        assertNull(CoupangEatsParser().parse(duplicate))
        assertNull(CoupangEatsParser().parse(Fixtures.text(root, "22,300원", "22,301원")))
        assertNull(CoupangEatsParser().parse(Fixtures.text(root, "2026-01-10 19:19", "2026-02-30 19:19")))
    }
    @Test fun coupangEatsCannotUseAContentOnlyRowForAMissingPaymentAmount() {
        val root = Fixtures.map(Fixtures.load("coupangeats-detail")) { node ->
            if (node.children.firstOrNull()?.label == "총 결제금액") ScreenNode(children = listOf(node.children[0]))
            else if (node.children.singleOrNull()?.label?.startsWith("(배달주소)") == true)
                ScreenNode(children = listOf(ScreenNode(viewId = "content", text = "22,300원")))
            else node
        }
        assertNull(CoupangEatsParser().parse(root))
        assertNull(CoupangEatsDetailBuffer().append(root))
    }
    private fun eatsField(root: ScreenNode, id: String, text: String) = Fixtures.map(root) { node ->
        if (node.viewId == id || node.viewId?.endsWith("/$id") == true)
            ScreenNode(node.cls, text, node.desc, node.viewId, node.clickable, node.scrollable, node.checkable, node.editable, node.children, node.bounds)
        else node
    }
    @Test fun coupangEatsPaidOptionsAreCountedOnlyWhenNotIncludedInMenuPrices() {
        val root = Fixtures.load("coupangeats-detail")
        val withOption = eatsField(root, "optionPrice", "1,000원")
        assertEquals("included options only extend the name", Fixtures.receipt("coupangeats").lines, CoupangEatsParser().parse(withOption)?.lines)
        val separate = CoupangEatsParser().parse(Fixtures.text(withOption, "27,000원", "26,000원"))
        assertNotNull(separate)
        assertEquals(listOf(ReceiptLine(1, "item", "마늘 치킨 세트", 26000), ReceiptLine(2, "item", "순살 선택 (마늘)", 1000),
            ReceiptLine(3, "item", "치즈볼 (5개)", 3000)), separate!!.lines.filter { it.kind == "item" })
        assertEquals((1..separate.lines.size).toList(), separate.lines.map { it.lineNo })
        assertNull(CoupangEatsParser().parse(Fixtures.text(withOption, "27,000원", "25,000원")))
        assertNull(CoupangEatsParser().parse(eatsField(root, "optionPrice", "-1,000원")))
    }
    @Test fun coupangEatsOnlyStandaloneQuantityIsUsedAndShortIdsAreAccepted() {
        val root = Fixtures.load("coupangeats-detail")
        val quantity = Fixtures.map(root) { node ->
            if (node.children.any { it.viewId?.endsWith("/menuName") == true && it.label == "마늘 치킨 세트" })
                ScreenNode(children = listOf(node.children[0], node.children[1], ScreenNode(text = "2개")) + node.children.drop(2)) else node
        }
        val r = CoupangEatsParser().parse(quantity)!!
        assertEquals(2, r.lines[0].quantity)
        assertEquals(13500, r.lines[0].unitPrice)
        assertNull("pack contents are not order quantity", r.lines[1].quantity)
        val bareIds = Fixtures.map(root) { node -> ScreenNode(node.cls, node.text, node.desc, node.viewId?.substringAfterLast('/'),
            node.clickable, node.scrollable, node.checkable, node.editable, node.children, node.bounds) }
        assertEquals(Fixtures.receipt("coupangeats").lines, CoupangEatsParser().parse(bareIds)?.lines)
    }
    @Test fun coupangEatsIgnoresContentOnlyFooterRowsAndIncludesDeliveryAndOtherTenders() {
        val root = Fixtures.load("coupangeats-detail")
        val changed = Fixtures.map(root) { node ->
            when {
                node.children.firstOrNull()?.label == "배달비" -> ScreenNode(children = listOf(node.children[0], ScreenNode(viewId = "content", text = "1,000원")))
                node.viewId?.endsWith("/footerContainer") == true -> ScreenNode(viewId = node.viewId, children = node.children +
                    listOf(ScreenNode(children = listOf(ScreenNode(viewId = "title", text = "쿠페이 머니 결제"), ScreenNode(viewId = "content", text = "1,000원"))),
                        ScreenNode(children = listOf(ScreenNode(viewId = "content", text = "-123,456원")))))
                else -> node
            }
        }
        val r = CoupangEatsParser().parse(Fixtures.text(changed, "22,300원", "23,300원"))
        assertNotNull(r)
        assertEquals(1000, r!!.deliveryFee)
        assertEquals(-1440, r.adjustTotal)
        assertEquals(21860, r.paidAmount)
        assertTrue(r.lines.none { it.amount == -123456 })
    }
    @Test fun adsInsideProductAreaArePrunedAsSubtrees() {
        val root = Fixtures.load("naverpay-detail")
        val ad = ScreenNode(desc = "광고", children = listOf(ScreenNode(text = "상품명 잘못된 품목"),
            ScreenNode(text = "수량"), ScreenNode(text = "1개"), ScreenNode(text = "상품가격"), ScreenNode(text = "26,750")))
        val patched = Fixtures.map(root) { node ->
            if (node.children.any { it.label == "주문상품" }) ScreenNode(children = node.children + ad) else node
        }
        assertTrue("advertising excluded", NaverPayParser().parse(patched)?.paidAmount == 11950)
    }
    @Test fun detailPagesRequireRealOverlapAndPreserveRepeatedRows() {
        val buffer = DetailBuffer("lottemart")
        fun screen(vararg text: String) = ScreenNode(children = text.map { ScreenNode(text = it) })
        assertNotNull(buffer.append(screen("title", "row", "value", "separator")))
        val merged = buffer.append(screen("sticky title", "row", "value", "separator", "row", "value", "ending"))
        assertTrue("repeated rows retained", merged?.texts() == listOf("title", "row", "value", "separator", "row", "value", "ending"))
        assertNull(buffer.append(screen("different", "page")))
        buffer.clear()
        assertNotNull(buffer.append(screen("new receipt")))
    }
    @Test fun coupangEatsScrollPagesPreserveIdsAndRepeatedPaymentLabels() {
        val root = Fixtures.load("coupangeats-detail")
        val fields = root.nodes().filter { node -> node.viewId?.substringAfterLast('/') in
            setOf("storeName", "pickupId", "createdTime", "menuName", "menuPrice", "optionName", "optionPrice", "title", "content") }
        val cut = fields.indexOfFirst { it.label == "할인금액" } + 2
        fun page(fields: List<ScreenNode>): ScreenNode {
            val rows = mutableListOf<ScreenNode>()
            var i = 0
            while (i < fields.size) {
                val field = fields[i++]
                if (field.viewId?.endsWith("/title") == true) rows += ScreenNode(children = listOf(field, fields[i++]))
                else rows += field
            }
            return ScreenNode(children = rows)
        }
        val first = page(fields.take(cut))
        val next = page(fields.drop(cut - 4))
        val buffer = CoupangEatsDetailBuffer()
        assertNull(CoupangEatsParser().parse(first))
        assertNull(CoupangEatsParser().parse(next))
        assertNotNull(buffer.append(first))
        val merged = buffer.append(next)
        assertNotNull(merged)
        assertEquals(Fixtures.receipt("coupangeats").lines, CoupangEatsParser().parse(merged!!)?.lines)
        assertEquals(Fixtures.receipt("coupangeats").rawKey, CoupangEatsParser().parse(merged)?.rawKey)
        assertNull(buffer.append(ScreenNode(children = listOf(ScreenNode(viewId = "storeName", text = "다른 영수증")))))
        buffer.clear()
        assertNotNull(buffer.append(next))
        assertNull(CoupangEatsParser().parse(buffer.append(next)!!))
    }
    @Test fun coupangEatsScrollBufferDoesNotMergeAmbiguousOverlap() {
        fun field(id: String, text: String) = ScreenNode(viewId = id, text = text)
        val overlap = listOf(field("menuName", "동일 메뉴"), field("menuPrice", "1,000원"), field("optionName", "동일 옵션"))
        val buffer = CoupangEatsDetailBuffer()
        assertNotNull(buffer.append(ScreenNode(children = overlap)))
        assertNull(buffer.append(ScreenNode(children = overlap + overlap + field("optionPrice", "0원"))))
    }
}
