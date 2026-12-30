package cn.pocket.assistant.shopping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductLinkTest {

    @Test
    fun parsesTaobaoAndTmall() {
        assertEquals(
            ProductRef(ShopPlatform.TAOBAO, "678901234567", "https://item.taobao.com/item.htm?id=678901234567&spm=a1"),
            ProductLink.parse("https://item.taobao.com/item.htm?id=678901234567&spm=a1")
        )
        assertEquals("678901234567", ProductLink.parse("https://detail.tmall.com/item.htm?spm=x&id=678901234567")?.itemId)
    }

    @Test
    fun parsesJdAndPdd() {
        assertEquals(ShopPlatform.JD, ProductLink.parse("https://item.jd.com/100012043978.html")?.platform)
        assertEquals("100012043978", ProductLink.parse("https://item.jd.com/100012043978.html")?.itemId)
        assertEquals(ShopPlatform.PDD, ProductLink.parse("https://mobile.yangkeduo.com/goods.html?goods_id=123456789&a=1")?.platform)
        assertEquals("123456789", ProductLink.parse("https://mobile.yangkeduo.com/goods.html?goods_id=123456789&a=1")?.itemId)
    }

    @Test
    fun taokouNeedsApiResolution() {
        val ref = ProductLink.parse("复制￥AbCdEf12345￥打开手机淘宝")!!
        assertEquals(ShopPlatform.TAOBAO, ref.platform)
        assertEquals("AbCdEf12345", ref.itemId)
        assertTrue(ref.needsApiResolve)
    }

    @Test
    fun ignoresNonProductText() {
        assertNull(ProductLink.parse("今晚吃什么"))
        assertNull(ProductLink.parse("https://example.com/item?id=1"))
        assertNull(ProductLink.parse(""))
    }

    @Test
    fun rejectsUnrelatedHostsAndAmbiguousIds() {
        assertNull(ProductLink.parse("https://shop.example/goods.html?goods_id=123456"))
        assertNull(ProductLink.parse("https://shop.example/item.jd.com/123456.html"))
        assertNull(ProductLink.parse("https://shop.example/?to=https://item.jd.com/123456.html"))
        assertNull(ProductLink.parse("https://example.item.jd.com/123456.html"))
        assertNull(ProductLink.parse("https://item.taobao.com/item.htm?id=123456&id=654321"))
        assertNull(ProductLink.parse("https://item.taobao.com/item.htm?id=123456bad"))
        assertEquals("123456", ProductLink.parse("看看 https://item.jd.com/123456.html。")?.itemId)
        assertTrue(ProductLink.parse("https://u.jd.com/abc123")!!.needsApiResolve)
    }

    @Test
    fun emptyTitlesAndImpossibleDiscountsAreNotCandidates() {
        val blank = ShopOffer(ShopPlatform.JD, "", 150)
        assertTrue(ShopCompare.pickSameItem("测试商品", listOf(blank)).isEmpty())
        assertNull(ShopCompare.cheapest(listOf(blank.copy(title = "测试商品", couponCents = 151))))
    }

    @Test
    fun similaritySeparatesSameItemFromDifferent() {
        val a = "瑞幸咖啡 生椰拿铁 大杯 冰"
        val same = "瑞幸 生椰拿铁 大杯 冰咖啡"
        val other = "星巴克 抹茶星冰乐 中杯"
        assertTrue(ShopCompare.similarity(a, same) > 0.6f)
        assertTrue(ShopCompare.similarity(a, other) <= 0.6f)
    }

    @Test
    fun picksSameItemBySalesAndKeepsCheapest() {
        val anchor = "瑞幸咖啡 生椰拿铁 大杯 冰"
        val offers = listOf(
            ShopOffer(ShopPlatform.TAOBAO, anchor, 1900, 300, sales = 120),
            ShopOffer(ShopPlatform.JD, "瑞幸咖啡 生椰拿铁 大杯", 1850, 200, sales = 80),
            ShopOffer(ShopPlatform.PDD, "瑞幸咖啡 生椰拿铁 大杯 冰", 1700, 100, sales = 300),
            ShopOffer(ShopPlatform.PDD, "星巴克 抹茶星冰乐", 2200, 0, sales = 999)
        )
        val picked = ShopCompare.pickSameItem(anchor, offers)
        assertEquals(3, picked.size)
        assertTrue(picked.none { it.title.contains("星巴克") })
        assertEquals(300, picked.first().sales)
        assertEquals(1600, ShopCompare.cheapest(picked)!!.finalCents)
        assertEquals(ShopPlatform.PDD, ShopCompare.cheapest(picked)!!.platform)
    }
}
