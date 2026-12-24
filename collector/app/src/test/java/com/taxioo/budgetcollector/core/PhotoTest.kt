package com.taxioo.budgetcollector.core

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class PhotoTest {
    private val screen = Bounds(0, 0, 900, 1700)
    private val page = Bounds(0, 120, 900, 1580)
    private val box = Bounds(20, 300, 220, 500)
    private val sample = Fixtures.receipt("naverpay")
    private fun receipt(vararg names: String) = sample.copy(
        lines = names.mapIndexed { i, name -> ReceiptLine(i + 1, "item", name, 10) },
        itemsTotal = names.size * 10, discountTotal = 0, paidAmount = names.size * 10)
    private fun text(value: String) = ScreenNode(cls = "TextView", text = value)
    private fun image(name: String = "", b: Bounds = box, cls: String = "Image") =
        ScreenNode(cls = cls, desc = name, bounds = b)
    private fun web(vararg body: ScreenNode) = ScreenNode(cls = "WebView", bounds = page,
        children = listOf(text("주문상품")) + body.toList() + text("결제정보"))
    private fun photo(line: Int, size: Int = 250) = ProductPhoto(line, ByteArray(size).also {
        it[0] = 0xff.toByte(); it[1] = 0xd8.toByte(); it[2] = 0xff.toByte()
    })

    @Test fun normalizedExactNamesBeatPartialMatchesAndShortFragments() {
        val exact = image("[추가상품] 가상_초록, 주방-수건 묶음", cls = "android.widget.ImageView")
        val part = image("가상 초록 주방수건 묶음 선택")
        val name = "가상 초록 주방수건 묶음"
        assertSame(exact, PhotoFinder.find(web(part, exact), receipt(name))[1])
        assertSame(part, PhotoFinder.find(web(part), receipt(name))[1])
        assertTrue(PhotoFinder.find(web(part), receipt("가상 초록")).isEmpty())
        assertTrue(PhotoFinder.find(web(part, image(name + " 덤")), receipt(name)).isEmpty())
        assertTrue(PhotoFinder.find(web(part), receipt(name, name + " 선택")).keys == setOf(2))
    }

    @Test fun identicalNamesMatchInVerticalOrderIncludingFlattenedImages() {
        val first = image("가상 과자")
        val second = image("가상 과자", Bounds(20, 800, 220, 1000))
        val two = receipt("가상 과자", "가상 과자")
        assertEquals(mapOf(1 to first, 2 to second), PhotoFinder.find(web(second, first), two))
        assertTrue(PhotoFinder.find(web(first), two).isEmpty())
        assertTrue(PhotoFinder.find(web(first, second), receipt("가상 과자")).isEmpty())
        val flat = image("가상 과자", Bounds(20, 120, 220, 120))
        val plan = PhotoFinder.plan(web(flat, second), two)
        assertSame(flat, plan.anchors[1])
        assertEquals(mapOf(2 to second), plan.matches)
        assertNull(PhotoRules.visibleCrop(web(flat), flat, screen))
    }

    @Test fun geometryNeedsASingleGenericImageAndAProductTitle() {
        val title = ScreenNode(text = "상품명 예시 구름 접시", bounds = Bounds(240, 320, 730, 410))
        val product = receipt("예시 구름 접시")
        val plain = image("상품 이미지")
        assertSame(plain, PhotoFinder.find(web(plain, title), product)[1])
        assertTrue(PhotoFinder.find(web(image(), plain, title), product).isEmpty())
        assertTrue(PhotoFinder.find(web(image("상점 사진"), title), product).isEmpty())
        assertTrue(PhotoFinder.find(web(image(b = Bounds(250, 320, 450, 520)), title), product).isEmpty())
        val lower = image(b = Bounds(20, 530, 220, 730))
        assertTrue(PhotoFinder.find(web(lower, title), product).isEmpty())
        assertSame(lower, PhotoFinder.find(web(ScreenNode(cls = "View", children = listOf(lower, title))), product)[1])
    }

    @Test fun shapeAndProductRegionExcludeLogosRecipientsAdsAndRecommendations() {
        val product = receipt("별빛 컵")
        for (bad in listOf(image("별빛 컵", Bounds(1, 1, 100, 100)),
            image("별빛 컵", Bounds(0, 0, 100, 300)), image("별빛 컵", Bounds(0, 0, 350, 100)),
            image("별빛 컵", cls = "ImageButton"), image("별빛 컵", cls = "TextView")))
            assertTrue(PhotoFinder.find(web(bad), product).isEmpty())
        val ad = ScreenNode(desc = "광고", children = listOf(image("별빛 컵")))
        val outside = ScreenNode(children = listOf(image("별빛 컵"), web(ad, text("배송지"), image("별빛 컵")), image("별빛 컵")))
        assertTrue(PhotoFinder.find(outside, product).isEmpty())
        assertTrue(PhotoFinder.find(web(text("추천 상품"), image("별빛 컵")), product).isEmpty())
        val valid = image("별빛 컵")
        val detail = ScreenNode(children = listOf(image("별빛 컵"), text("상품준비중"), valid,
            text(Recipes.COUPANG_END), image("별빛 컵")))
        assertSame(valid, PhotoFinder.find(detail, product.copy(source = "coupang"))[1])
        assertTrue(PhotoFinder.find(Fixtures.text(detail, Recipes.COUPANG_END, ""), product.copy(source = "coupang")).isEmpty())
        val eleven = ScreenNode(children = listOf(text("배송정보"), image("별빛 컵"), text("배송중"), valid,
            text("이런 상품은 어때요?"), image("별빛 컵"), text("결제정보")))
        assertSame(valid, PhotoFinder.find(eleven, product.copy(source = "11st"))[1])
        for (other in listOf("emart", "lottemart", "coupangeats", "baemin", "auction"))
            assertTrue(PhotoFinder.find(web(valid), product.copy(source = other)).isEmpty())
    }

    @Test fun gmarketPictureIsTheSquareBeforeTheTitleOfItsOwnProductLink() {
        val detail = Fixtures.load("gmarket-detail")
        fun placed(top: Int, bottom: Int, left: Int = 260) = Fixtures.map(detail) { node ->
            val link = node.children.singleOrNull { it.clickable && it.label == "상품상세보기" } ?: return@map if (node.cls.endsWith("WebView"))
                ScreenNode(cls = node.cls, viewId = node.viewId, children = node.children, bounds = page) else node
            ScreenNode(cls = node.cls, bounds = Bounds(60, top, 700, bottom), children = node.children.map {
                if (it === link) ScreenNode(cls = it.cls, desc = it.desc, clickable = true, bounds = Bounds(60, top, 700, bottom))
                else if (it === node.children.first()) ScreenNode(cls = it.cls, text = it.text, bounds = Bounds(left, top, 700, top + 80))
                else it
            })
        }
        val order = Fixtures.receipt("gmarket")
        val root = placed(400, 760)
        val plan = PhotoFinder.plan(root, order)
        assertEquals(1, plan.areas.size)
        val (line, area) = plan.areas.entries.single()
        assertEquals(Bounds(63, 403, 223, 563), area)
        assertTrue(area.right < 260)
        assertEquals("상품상세보기", plan.matches.getValue(line).label)
        assertEquals(area, PhotoRules.visibleCrop(root, plan.matches.getValue(line), screen, area))
        // A link clipped by the top or bottom of the page does not show its whole picture.
        val high = placed(page.top, 500)
        PhotoFinder.plan(high, order).let { assertNull(PhotoRules.visibleCrop(high, it.matches.getValue(line), screen, it.areas[line])) }
        val low = placed(1500, page.bottom)
        assertTrue(PhotoFinder.plan(low, order).areas.isEmpty())
        assertEquals(setOf(line), PhotoFinder.plan(low, order).anchors.keys)
        assertTrue(PhotoFinder.plan(placed(400, 760, left = 60), order).areas.isEmpty())
    }

    @Test fun realStructureUsesTheSameLineNumbersAsTheReceipt() {
        for (file in listOf("coupang-discount", "coupang-split", "coupang-preparing")) {
            val root = Fixtures.load(file)
            val product = CoupangParser().parse(root)!!
            val node = PhotoFinder.find(root, product).getValue(1)
            assertEquals(product.lines.first().name, node.label)
            assertEquals(node.bounds, PhotoRules.visibleCrop(root, node, screen))
        }
        val gmarket = Fixtures.map(Fixtures.load("gmarket-detail")) { node ->
            if (node.text == "구름 앞치마") ScreenNode(children = listOf(image("구름 앞치마"), node)) else node
        }
        assertEquals(setOf(2), PhotoFinder.find(gmarket, Fixtures.receipt("gmarket")).keys)
    }

    @Test fun viewportExcludesClippedContentApplicationBarsAndOverlappingControls() {
        val label = "가상 과자"
        val top = image(label, Bounds(40, 120, 240, 250))
        assertNull(PhotoRules.visibleCrop(web(top), top, screen))
        val clipped = image(label, Bounds(40, 1440, 240, 1620))
        assertNull(PhotoRules.visibleCrop(web(clipped), clipped, screen))
        val bottom = image(label, Bounds(40, 1340, 240, 1540))
        val bar = ScreenNode(cls = "Toolbar", bounds = Bounds(0, 1490, 900, 1600))
        assertNull(PhotoRules.visibleCrop(ScreenNode(bounds = screen, children = listOf(web(bottom), bar)), bottom, screen))
        val visible = image(label)
        assertEquals(box, PhotoRules.visibleCrop(web(visible), visible, screen))
        val overlay = ScreenNode(clickable = true, bounds = Bounds(150, 350, 190, 420))
        assertNull(PhotoRules.visibleCrop(web(visible, overlay), visible, screen))
        assertTrue(PhotoRules.overlaps(box, Bounds(50, 280, 180, 310)))
        assertFalse(PhotoRules.overlaps(box, Bounds(0, 0, 900, 300)))
        val crops = mapOf(1 to box, 2 to Bounds(20, 600, 220, 800))
        assertEquals(setOf(2), PhotoRules.uncovered(crops, listOf(Bounds(0, 50, 900, 350))).keys)
        assertTrue(PhotoRules.uncovered(crops + (3 to Bounds(10, 400, 210, 700)), emptyList()).isEmpty())
    }

    @Test fun resizeAvoidsUpscalingAndSolidDetectionAllowsSmallColorNoise() {
        assertEquals(240 to 160, PhotoRules.size(600, 400))
        assertEquals(160 to 240, PhotoRules.size(400, 600))
        assertEquals(180 to 180, PhotoRules.size(180, 180))
        assertTrue(PhotoRules.nearlySolid(IntArray(100) { 0x909090 }))
        assertTrue(PhotoRules.nearlySolid(IntArray(100) { if (it % 3 == 0) 0x999999 else 0x959595 }))
        assertTrue(PhotoRules.nearlySolid(IntArray(1000) { if (it == 0) 0x000000 else 0xffffff }))
        assertFalse(PhotoRules.nearlySolid(IntArray(100) { if (it % 2 == 0) 0x00ff00 else 0x0000ff }))
    }

    @Test fun payloadIsUnwrappedBase64ForValidatedLedgerItemsOnly() {
        val original = Fixtures.receipt("coupang")
        val ledger = PaymentMatcher.forLedger(original, Payment("example", original.paidAmount, "쿠팡", original.purchasedAt.plusHours(4)))
        val photos = listOf(photo(2, 40000), photo(1, 100))
        val encoded = Payloads.photos(ledger, photos)
        for ((i, photo) in photos.withIndex()) {
            val row = encoded.getJSONObject(i)
            assertEquals(setOf("line_no", "image"), row.keys().asSequence().toSet())
            assertEquals(photo.lineNo, row.getInt("line_no"))
            val value = row.getString("image")
            assertFalse('\n' in value || '\r' in value || value.startsWith("data:"))
            assertTrue(Base64.getDecoder().decode(value).contentEquals(photo.jpeg))
            assertEquals("ProductPhoto(redacted)", photo.toString())
        }
        for (bad in listOf(emptyList(), listOf(photo(3)), listOf(photo(1), photo(1)), listOf(photo(1, 99)),
            listOf(photo(1, 40001)), listOf(ProductPhoto(1, ByteArray(100))))) {
            try { Payloads.photos(ledger, bad); fail("invalid photo") } catch (_: IllegalArgumentException) {}
        }
    }

    @Test fun uploadsAreBoundedRetriedOnceAndErasedEvenOnFailure() {
        val pictures = (1..24).map { photo(it) }
        val calls = mutableListOf<Int>()
        val saved = PhotoUpload.send("added", pictures) {
            calls += it.size
            if (calls.size == 1) throw IllegalStateException()
            it.size
        }
        assertEquals(24, saved)
        assertEquals(listOf(10, 10, 10, 4), calls)
        assertTrue(pictures.all { p -> p.jpeg.all { it.toInt() == 0 } })
        var attempts = 0
        assertEquals(0, PhotoUpload.send("added", listOf(photo(1))) { attempts++; throw IllegalStateException() })
        assertEquals(2, attempts)
        assertEquals(0, PhotoUpload.send("added", listOf(photo(1))) { attempts++; null })
        assertEquals(3, attempts)
        for (state in listOf("duplicate", "mismatch", "not_found")) {
            assertEquals(0, PhotoUpload.send(state, listOf(photo(1))) { attempts++; 1 })
            assertEquals(3, attempts)
        }
        assertEquals(30, PhotoUpload.send("added", (1..32).map { photo(it) }) { it.size })
    }
}
