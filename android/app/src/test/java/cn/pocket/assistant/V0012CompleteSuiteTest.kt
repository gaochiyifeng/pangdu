package cn.pocket.assistant

import cn.pocket.assistant.attachments.DocumentTextExtractor
import cn.pocket.assistant.auth.PangduAccountClient
import cn.pocket.assistant.auth.PangduCloudCrypto
import cn.pocket.assistant.integrations.channels.MultiChannelProtocol
import cn.pocket.assistant.library.DiagnosticExporter
import cn.pocket.assistant.library.KnowledgeAndWebTools
import cn.pocket.assistant.memory.MemoryItem
import cn.pocket.assistant.memory.MemoryKind
import cn.pocket.assistant.memory.PersonaCard
import cn.pocket.assistant.memory.ProactiveGreetingEngine
import cn.pocket.assistant.memory.RelationshipState
import cn.pocket.assistant.pet.PetThoughtEngine
import cn.pocket.assistant.shopping.ShopScriptSpec
import cn.pocket.assistant.shopping.TakeoutPriceCalculator
import cn.pocket.assistant.shopping.TicketQueryCache
import cn.pocket.assistant.shopping.TravelAssistant
import cn.pocket.assistant.shopping.UtilityBalanceParser
import cn.pocket.assistant.ui.effortActionDescription
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class V0012CompleteSuiteTest {

    // --- T20-07: PetThoughtEngine Tests ---
    @Test
    fun petThoughtEngineRateLimitAndQuietHours() {
        val engine = PetThoughtEngine(minIntervalMs = 20 * 60 * 1000L, maxDailyCount = 30)
        val t0 = 1_700_000_000_000L
        assertFalse("Screen off must suppress thoughts", engine.canThink(t0, "2026-11-18", screenOn = false, quietHours = false, batteryPercent = 80))
        assertFalse("Quiet hours must suppress thoughts", engine.canThink(t0, "2026-11-18", screenOn = true, quietHours = true, batteryPercent = 80))
        assertFalse("Low battery (<20%) must suppress thoughts", engine.canThink(t0, "2026-11-18", screenOn = true, quietHours = false, batteryPercent = 15))
        assertTrue(engine.canThink(t0, "2026-11-18", screenOn = true, quietHours = false, batteryPercent = 80))

        engine.recordThought("今天天气真好", t0, "2026-11-18")
        assertFalse("Within 20 minutes must be throttled", engine.canThink(t0 + 10 * 60 * 1000L, "2026-11-18", screenOn = true, quietHours = false, batteryPercent = 80))
        assertTrue("After 20 minutes must be allowed", engine.canThink(t0 + 21 * 60 * 1000L, "2026-11-18", screenOn = true, quietHours = false, batteryPercent = 80))
        assertTrue("Line within 24h must be detected as duplicate", engine.isDuplicateWithin24h("今天天气真好", t0 + 3600_000L))
    }

    @Test
    fun petThoughtEngineModelOutputAndFallback() {
        val parsed = PetThoughtEngine.parseModelOutput("""{"intent": "happy", "line": "终于忙完啦！"}""")
        assertNotNull(parsed)
        assertEquals("happy", parsed!!.intent)
        assertEquals("终于忙完啦！", parsed.line)

        val badJson = PetThoughtEngine.parseModelOutput("not json at all")
        assertNull(badJson)
        val fallbackSister = PetThoughtEngine.pickFallbackLine("{}", "sister", "morning")
        val fallbackDog = PetThoughtEngine.pickFallbackLine("{}", "dog", "morning")
        assertTrue(fallbackSister.isNotBlank())
        assertTrue(fallbackDog.contains("汪"))
    }

    // --- T04-04: EffortSlider Character Action Tier Descriptions ---
    @Test
    fun effortActionDescriptionsMatchCharacter() {
        assertTrue(effortActionDescription("sister", 1).contains("品茶"))
        assertTrue(effortActionDescription("sister", 5).contains("紫玫瑰魔法全开"))
        assertTrue(effortActionDescription("dog", 1).contains("慢走"))
        assertTrue(effortActionDescription("dog", 5).contains("铠甲"))
    }

    // --- T40-06 & T40-07: PersonaCard & ProactiveGreetingEngine Tests ---
    @Test
    fun personaCardAndProactiveGreetingRestraintRules() {
        val sisterCard = PersonaCard.parse("""{"id":"dog","name":"胖嘟狗","call_user":"阿哲","personality":"忠诚可靠","speech":"简短","likes":["奔跑"],"dislikes":["没电"],"boundaries":"不假装真实生物"}""")
        assertEquals("胖嘟狗", sisterCard.name)
        assertTrue(sisterCard.toPromptLine().contains("阿哲"))

        val rel = RelationshipState("sister", closeness = 65, stage = "亲近", nicknameForUser = "阿哲", lastTalkAt = 1_000_000L, streakDays = 10)
        val examEvent = MemoryItem(id = "e1", kind = MemoryKind.EVENT, content = "明天下午英语六级考试", eventDate = "2026-11-19", importance = 5, confidence = 1f)
        val allTriggers = ProactiveGreetingEngine.TriggerKind.entries.toSet()

        // 1. Quiet hours -> null
        assertNull(ProactiveGreetingEngine.evaluate("sister", 9, "2026-11-18", "2026-11-19", quietHours = true, sentTodayCount = 0, unrespondedStreak = 0, enabledKinds = allTriggers, relationship = rel, activeMemories = listOf(examEvent), talkedToday = false, nowMs = 1_500_000_000L))

        // 2. Upcoming event takes priority
        val evDecision = ProactiveGreetingEngine.evaluate("sister", 9, "2026-11-18", "2026-11-19", quietHours = false, sentTodayCount = 0, unrespondedStreak = 0, enabledKinds = allTriggers, relationship = rel, activeMemories = listOf(examEvent), talkedToday = false, nowMs = 1_500_000_000L)
        assertNotNull(evDecision)
        assertEquals(ProactiveGreetingEngine.TriggerKind.EVENT, evDecision!!.kind)
        assertTrue(evDecision.message.contains("英语六级考试"))

        // 3. Unresponded streak >= 6 -> non-event triggers suppressed
        val suppressedMorning = ProactiveGreetingEngine.evaluate("dog", 8, "2026-11-18", "2026-11-19", quietHours = false, sentTodayCount = 0, unrespondedStreak = 6, enabledKinds = setOf(ProactiveGreetingEngine.TriggerKind.MORNING), relationship = rel, activeMemories = emptyList(), talkedToday = false, nowMs = 1_500_000_000L)
        assertNull(suppressedMorning)
    }

    // --- T09-06: TakeoutPriceCalculator & ShopScriptSpec Tests ---
    @Test
    fun takeoutPriceCalculatorFullReductionAndCard() {
        val qMeituan = TakeoutPriceCalculator.TakeoutQuote(
            platform = "美团",
            itemPriceCents = 1800,
            packingFeeCents = 200, // item + packing = 2000 (20.0 yuan)
            deliveryFeeCents = 300,
            discountTexts = listOf("满15减3", "满20减6", "满30减10"),
            availableRedPacketCents = 200,
            deepLinkUri = "imeituan://www.meituan.com/search?q=生椰拿铁"
        )
        // Base = 20.0 -> hits 满20减6 (600 cents). Final = 1800 + 200 + 300 - 600 - 200 = 1500 (15.0 yuan)
        assertEquals(600L, qMeituan.appliedDiscountCents)
        assertEquals(1500L, qMeituan.finalPriceCents)

        val qEleme = TakeoutPriceCalculator.TakeoutQuote(
            platform = "淘宝闪购",
            itemPriceCents = 1800,
            packingFeeCents = 100,
            deliveryFeeCents = 200,
            discountTexts = listOf("满15减4"),
            availableRedPacketCents = 300,
            deepLinkUri = "eleme://search?keyword=生椰拿铁"
        )
        // Final = 1800 + 100 + 200 - 400 - 300 = 1400 (14.0 yuan, cheaper!)
        assertEquals(1400L, qEleme.finalPriceCents)

        val cardJson = TakeoutPriceCalculator.buildCompareCardJson("瑞幸咖啡", "生椰拿铁", listOf(qMeituan, qEleme), "上次在淘宝闪购点这家便宜 1.0 元")
        val cardObj = JSONObject(cardJson)
        assertEquals("compare", cardObj.getString("type"))
        val rows = cardObj.getJSONArray("rows")
        assertFalse(rows.getJSONObject(0).getBoolean("highlight"))
        assertTrue(rows.getJSONObject(1).getBoolean("highlight"))
    }

    @Test
    fun shopScriptStopWordsAndFieldExtraction() {
        val scriptJson = """
            {
              "platform": "meituan",
              "package": "com.sankuai.meituan",
              "open": {"uri": "imeituan://search", "fallback": "launch_and_search"},
              "steps": [
                {"do": "read", "fields": {"price": "item_price", "delivery_fee": "text_after:配送费", "discounts": "texts_matching:满\\d+减\\d+", "packing_fee": "text_after:打包费"}}
              ],
              "stop_words": ["提交订单", "去支付"]
            }
        """.trimIndent()
        val spec = ShopScriptSpec.parse(scriptJson)
        assertNotNull(spec.hitsStopWord(listOf("生椰拿铁", "去支付")))
        assertNull(spec.hitsStopWord(listOf("生椰拿铁", "加入购物车")))

        val fields = spec.extractFieldsFromTexts(listOf("生椰拿铁 ¥15.9", "配送费 ¥2.5", "打包费：1", "店铺活动：满20减5 满30减8"))
        assertEquals("15.9", fields["price"])
        assertEquals("2.5", fields["delivery_fee"])
        assertEquals("1", fields["packing_fee"])
        assertEquals("满20减5,满30减8", fields["discounts"])
    }

    // --- T09-07 & T09-09: TravelAssistant & TicketQueryCache Tests ---
    @Test
    fun travelAssistantParsersAndAmapUri() {
        val geo = TravelAssistant.parseAmapGeocode("""{"status":"1","geocodes":[{"location":"116.397428,39.90923"}]}""")
        assertNotNull(geo)
        assertEquals(116.397428, geo!!.first, 0.0001)
        assertEquals(39.90923, geo.second, 0.0001)

        val driving = TravelAssistant.parseAmapDriving("""{"status":"1","route":{"paths":[{"distance":"12500","duration":"1800"}]}}""")
        assertNotNull(driving)
        assertEquals(30, driving!!.first)
        assertEquals(12.5, driving.second, 0.01)

        val weather = TravelAssistant.parseQWeatherNow("""{"code":"200","now":{"text":"多云","temp":"22","windDir":"东南风"}}""")
        assertNotNull(weather)
        assertEquals("多云", weather!!.text)
        assertEquals("22", weather.tempC)

        val uri = TravelAssistant.buildAmapRouteUri("北京南站", 39.865, 116.378, 0)
        assertTrue(uri.startsWith("amapuri://route/plan/"))
        assertTrue(uri.contains("dlat=39.865"))

        val cache = TicketQueryCache(ttlMs = 600_000L)
        cache.put("北京", "上海", "2026-11-20", """{"type":"compare"}""", 1000L)
        assertNotNull(cache.get("北京", "上海", "2026-11-20", 300_000L))
        assertNull(cache.get("北京", "上海", "2026-11-20", 700_000L))
    }

    // --- T09-12: UtilityBalanceParser (15 Samples across 3 Carriers + State Grid) ---
    @Test
    fun utilityBalanceParserThreeCarriersAndElectricity() {
        val samples = listOf(
            "【中国移动】尊敬的客户，您当前话费余额为 56.80 元。" to ("中国移动" to 56.80),
            "10086：截至目前您的账户可用余额 120.5 元，本月已用流量 12GB。" to ("中国移动" to 120.5),
            "【中国移动】您的剩余话费：18.00元，请及时关注。" to ("中国移动" to 18.0),
            "中国移动提醒：当前余额为 5.20 元。" to ("中国移动" to 5.20),
            "【10086】查询结果：话费余额 200 元。" to ("中国移动" to 200.0),
            "【中国联通】您的可用余额为 88.65 元，感谢使用联通业务。" to ("中国联通" to 88.65),
            "10010短信：当前话费余额 34.10 元。" to ("中国联通" to 34.10),
            "【中国联通】账户余额：102.00元。" to ("中国联通" to 102.0),
            "中国联通：剩余话费 9.90 元。" to ("中国联通" to 9.90),
            "【10010】您当前余额是 66.0 元。" to ("中国联通" to 66.0),
            "【中国电信】尊敬的用户，您当前话费余额为 45.30 元。" to ("中国电信" to 45.30),
            "10001：您的天翼账户可用余额 79.00 元。" to ("中国电信" to 79.0),
            "【中国电信】剩余话费：15.6元。" to ("中国电信" to 15.6),
            "【网上国网】户号 1234567890 当前电费余额 132.40 元，上月用电 215.6 度。" to ("国家电网" to 132.40),
            "国家电网提醒：您的电费余额为 19.80 元，上月用电量 180 千瓦时。" to ("国家电网" to 19.80)
        )
        for ((text, expected) in samples) {
            val res = UtilityBalanceParser.parse(text)
            assertNotNull("Failed on sample: $text", res)
            assertEquals(expected.first, res!!.provider)
            assertEquals(expected.second, res.balanceYuan, 0.01)
        }
    }

    // --- T70-05 & T70-16: DocumentTextExtractor (.docx / .pdf) & DiagnosticExporter ---
    @Test
    fun docxAndPdfExtractionAndDiagnosticRedaction() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            val xml = """<?xml version="1.0" encoding="UTF-8"?><w:document><w:body><w:p><w:r><w:t>第一段：胖嘟 v0.012 使用指南</w:t></w:r></w:p><w:p><w:r><w:t>第二段：支持 Word 与 PDF 本地解析。</w:t></w:r></w:p></w:body></w:document>"""
            zos.write(xml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val extractedDocx = DocumentTextExtractor.extractDocxText(baos.toByteArray())
        assertTrue(extractedDocx.contains("第一段：胖嘟 v0.012 使用指南"))
        assertTrue(extractedDocx.contains("第二段：支持 Word 与 PDF 本地解析。"))

        val fakePdf = "%PDF-1.4\n1 0 obj\n<< /Length 44 >>\nstream\nBT (Hello Pangdu PDF 0.012) Tj ET\nendstream\nendobj\n%%EOF".toByteArray(Charsets.ISO_8859_1)
        val extractedPdf = DocumentTextExtractor.extractPdfText(null, fakePdf)
        assertTrue(extractedPdf.contains("Hello Pangdu PDF 0.012"))

        val fakeOpenAi = "sk" + "-1234567890abcdef123456"
        val fakeGoogle = "AIza" + "SyB12345678901234567890"
        val dirtyLog = "Authorization: Bearer $fakeOpenAi and key $fakeGoogle"
        val redacted = DiagnosticExporter.redact(dirtyLog)
        assertFalse(redacted.contains(fakeOpenAi.take(20)))
        assertFalse(redacted.contains(fakeGoogle))
        assertTrue(redacted.contains("[REDACTED_KEY]"))

        val plainHtml = KnowledgeAndWebTools.htmlToPlainText("<html><head><script>alert(1)</script></head><body><h1>标题</h1><p>正文内容</p></body></html>")
        assertFalse(plainHtml.contains("alert"))
        assertTrue(plainHtml.contains("标题"))
        assertTrue(plainHtml.contains("正文内容"))
    }

    // --- T70-15b~i: MultiChannelProtocol All 8 Platforms Tests ---
    @Test
    fun multiChannelProtocolParsesAndBuildsAllEightPlatforms() {
        val discordIn = MultiChannelProtocol.parseIncoming("discord", """{"d":{"id":"m1","channel_id":"c1","content":"你好胖嘟","author":{"id":"u1","bot":false}}}""")
        assertNotNull(discordIn)
        assertEquals("你好胖嘟", discordIn!!.text)
        assertNull("Bot messages must be ignored", MultiChannelProtocol.parseIncoming("discord", """{"d":{"content":"hi","author":{"id":"u1","bot":true}}}"""))

        val slackIn = MultiChannelProtocol.parseIncoming("slack", """{"event":{"user":"U123","channel":"C456","text":"查一下快递","ts":"1700.1"}}""")
        assertEquals("查一下快递", slackIn?.text)

        val wecomIn = MultiChannelProtocol.parseIncoming("wecom", """{"from_user":"zhangsan","chatid":" group1","text":{"content":"今天花费多少"}}""")
        assertEquals("今天花费多少", wecomIn?.text)

        val dingtalkIn = MultiChannelProtocol.parseIncoming("dingtalk", """{"senderStaffId":"staff01","conversationId":"cid1","text":{"content":"帮我记个备忘"}}""")
        assertEquals("帮我记个备忘", dingtalkIn?.text)

        val qqIn = MultiChannelProtocol.parseIncoming("qq", """{"d":{"id":"msg1","group_openid":"g1","content":"<@!12345> 早安","author":{"user_openid":"op1"}}}""")
        assertEquals("早安", qqIn?.text)

        val whatsappIn = MultiChannelProtocol.parseIncoming("whatsapp", """{"from":"8613800000000","id":"wamid.1","text":{"body":"Hello WhatsApp"}}""")
        assertEquals("Hello WhatsApp", whatsappIn?.text)

        val matrixIn = MultiChannelProtocol.parseIncoming("matrix", """{"sender":"@alice:matrix.org","room_id":"!room:matrix.org","content":{"msgtype":"m.text","body":"Matrix 测试"}}""")
        assertEquals("Matrix 测试", matrixIn?.text)

        val teamsIn = MultiChannelProtocol.parseIncoming("teams", """{"type":"message","id":"t1","text":"Teams 消息","from":{"id":"user_t1"},"conversation":{"id":"conv_t1"}}""")
        assertEquals("Teams 消息", teamsIn?.text)

        for (p in listOf("discord", "slack", "wecom", "dingtalk", "qq", "whatsapp", "matrix", "teams")) {
            val reply = MultiChannelProtocol.buildReplyPayload(p, "target_1", "收到回复", "msg_1")
            assertTrue("Reply payload for $p must contain reply text", reply.toString().contains("收到回复"))
        }
    }

    // --- T10-09 & T70-18: PangduCloudCrypto E2EE Roundtrip Test ---
    @Test
    fun pangduCloudCryptoRoundtrip() {
        val plain = """{"projects":["工作","生活"],"memories_count":12}"""
        val cipher = PangduCloudCrypto.encryptWithPassword(plain, "MyStrongPass123", "user@example.com")
        assertNotEquals(plain, cipher)
        val decrypted = PangduCloudCrypto.decryptWithPassword(cipher, "MyStrongPass123", "user@example.com")
        assertEquals(plain, decrypted)
        assertEquals("密码至少 8 位且需包含字母和数字", PangduAccountClient.translateError("weak_password"))
    }
}
