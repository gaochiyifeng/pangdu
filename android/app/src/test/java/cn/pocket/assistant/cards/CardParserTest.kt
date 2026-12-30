package cn.pocket.assistant.cards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardParserTest {

    private val sampleCard = """
        {
          "type": "compare",
          "title": "生椰拿铁 三平台比价",
          "subtitle": "按你当前位置 · 12:30 读取",
          "columns": ["平台", "商品价", "配送费", "到手价"],
          "rows": [
            {"cells": ["美团", "15.9", "2.5", "13.4"], "highlight": true,
             "actions": [{"label": "在美团打开", "kind": "open_uri", "value": "imeituan://www.meituan.com/search?q=拿铁"}]}
          ],
          "actions": [
            {"label": "帮我加入购物车", "kind": "agent", "value": "在美团把生椰拿铁加入购物车"},
            {"label": "换一家", "kind": "reply", "value": "换一家店再比一次"}
          ],
          "footnote": "价格以 App 结算页为准"
        }
    """.trimIndent()

    @Test
    fun parseFullCard() {
        val card = CardParser.parse(sampleCard)
        assertEquals(CardType.COMPARE, card.type)
        assertEquals("生椰拿铁 三平台比价", card.title)
        assertEquals("按你当前位置 · 12:30 读取", card.subtitle)
        assertEquals(listOf("平台", "商品价", "配送费", "到手价"), card.columns)
        assertEquals(1, card.rows.size)
        assertTrue(card.rows[0].highlight)
        assertEquals(listOf("美团", "15.9", "2.5", "13.4"), card.rows[0].cells)
        assertEquals(ActionKind.OPEN_URI, card.rows[0].actions[0].kind)
        assertEquals(2, card.actions.size)
        assertEquals("价格以 App 结算页为准", card.footnote)
    }

    @Test
    fun missingOptionalFieldsUseDefaults() {
        val card = CardParser.parse("""{"type":"list","title":"待取快递"}""")
        assertEquals(CardType.LIST, card.type)
        assertEquals("", card.subtitle)
        assertTrue(card.columns.isEmpty())
        assertTrue(card.rows.isEmpty())
        assertTrue(card.actions.isEmpty())
    }

    @Test(expected = CardParseException::class)
    fun missingTitleRejected() {
        CardParser.parse("""{"type":"list"}""")
    }

    @Test(expected = CardParseException::class)
    fun unknownTypeRejected() {
        CardParser.parse("""{"type":"unknown","title":"x"}""")
    }

    @Test(expected = CardParseException::class)
    fun illegalActionKindRejected() {
        CardParser.parse("""{"type":"list","title":"x","actions":[{"label":"去","kind":"execute","value":"rm -rf /"}]}""")
    }

    @Test(expected = CardParseException::class)
    fun nonWhitelistedSchemeRejected() {
        CardParser.parse("""{"type":"list","title":"x","actions":[{"label":"开","kind":"open_uri","value":"intent://evil#Intent;scheme=foo;end"}]}""")
    }

    @Test(expected = CardParseException::class)
    fun httpPlaintextSchemeRejected() {
        CardParser.parse("""{"type":"list","title":"x","actions":[{"label":"开","kind":"open_uri","value":"http://example.com"}]}""")
    }

    @Test(expected = CardParseException::class)
    fun javascriptSchemeRejected() {
        CardParser.parse("""{"type":"list","title":"x","actions":[{"label":"开","kind":"open_uri","value":"javascript:alert(1)"}]}""")
    }

    @Test
    fun allowedSchemesAccepted() {
        val allowed = listOf(
            "https://legacy.example.com/pangdu/",
            "imeituan://www.meituan.com/search?q=x",
            "meituanwaimai://x",
            "eleme://x",
            "taobao://x",
            "openapp.jdmobile://x",
            "pinduoduo://x",
            "amapuri://x",
            "androidamap://x"
        )
        allowed.forEach { assertTrue("should allow $it", CardParser.isAllowedUri(it)) }
    }

    @Test
    fun opaqueHttpsRejected() {
        assertFalse(CardParser.isAllowedUri("https:evil"))
    }

    @Test(expected = CardParseException::class)
    fun malformedJsonRejected() {
        CardParser.parse("not a json at all")
    }

    @Test
    fun itemListParsed() {
        val card = CardParser.parse("""
            {"type":"parcels","title":"待取快递",
             "items":[
               {"title":"菜鸟驿站","subtitle":"取件码 3-2-1056","badge":"2 件",
                "actions":[{"label":"已取","kind":"mark","value":"p1"}]}
             ]}
        """.trimIndent())
        assertEquals(CardType.PARCELS, card.type)
        assertEquals(1, card.items.size)
        assertEquals("取件码 3-2-1056", card.items[0].subtitle)
        assertEquals(ActionKind.MARK, card.items[0].actions[0].kind)
    }

    @Test(expected = CardParseException::class)
    fun actionWithEmptyValueRejected() {
        CardParser.parse("""{"type":"list","title":"x","actions":[{"label":"提醒","kind":"remind","value":""}]}""")
    }
}
