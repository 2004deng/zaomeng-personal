package top.wkbin.zaomeng.ktor.services

import kotlinx.serialization.json.*
import kotlin.test.*

class SillyTavernLoreRulesTest {
    @Test
    fun `lore honors disabled entries secondary keys and per turn limits`() {
        val book = Json.parseToJsonElement("""
            {"entries":[
              {"constant":true,"content":"常驻","enabled":true,"insertion_order":9},
              {"constant":true,"content":"禁用","disable":true},
              {"key":["井"],"keysecondary":["月亮","倒影"],"selectiveLogic":3,"content":"双条件"},
              {"keys":["井"],"content":"${"水".repeat(300)}","insertion_order":8},
              {"keys":["井"],"content":"甲","insertion_order":7},
              {"keys":["井"],"content":"乙","insertion_order":6},
              {"keys":["井"],"content":"丙","insertion_order":5}
            ]}
        """.trimIndent()).jsonObject
        val entries = SillyTavernImport.loreEntries(book)
        val quiet = SillyTavernImport.evaluateLore(entries, listOf("去街上"))
        assertEquals(listOf("常驻"), quiet.filter { it.status == "injected" }.map { it.excerpt })
        val triggered = SillyTavernImport.evaluateLore(entries, listOf("井里有月亮"))
        assertEquals(listOf("常驻", "水".repeat(300), "甲", "乙"), triggered.filter { it.status == "injected" }.map { it.excerpt })
        assertEquals("secondary", triggered.single { it.excerpt == "双条件" }.status)
        assertEquals("disabled", triggered.single { it.excerpt == "禁用" }.status)
        assertEquals("budget", triggered.single { it.excerpt == "丙" }.status)
        val matched = SillyTavernImport.evaluateLore(listOf(entries[2]), listOf("井", "月亮与倒影")).single()
        assertEquals("injected", matched.status)
        assertEquals(listOf("井", "月亮", "倒影"), matched.keywords)
        assertEquals("budget", SillyTavernImport.evaluateLore(entries, listOf("井"), availableSlots = 0).first().status)
    }

    @Test
    fun `whole words and depth apply to native and embedded books`() {
        val embedded = Json.parseToJsonElement("""
            {"scan_depth":2,"entries":[
              {"keys":["inn"],"content":"embedded","extensions":{"match_whole_words":true}},
              {"keys":["red inn"],"content":"phrase","extensions":{"match_whole_words":true}},
              {"keys":["inn"],"content":"zero","extensions":{"scan_depth":0}}
            ]}
        """.trimIndent()).jsonObject
        val standalone = Json.parseToJsonElement("""
            {"entries":{
              "a":{"key":["inn"],"content":"standalone","scanDepth":1,"matchWholeWords":true},
              "b":{"key":["INN"],"content":"case","scanDepth":1,"caseSensitive":true,"matchWholeWords":true},
              "c":{"key":["any"],"content":"constant","constant":true,"scanDepth":0}
            }}
        """.trimIndent()).jsonObject
        val selected = SillyTavernImport.evaluateBooks(embedded, standalone, listOf("red innkeeper", "INNkeeper"))
            .filter { it.status == "injected" }.map { it.excerpt }
        assertEquals(listOf("phrase", "constant"), selected)
        val matched = SillyTavernImport.evaluateBooks(embedded, standalone, listOf("former", "(INN)!"))
            .filter { it.status == "injected" }.map { it.excerpt }
        assertEquals(listOf("embedded", "standalone", "case", "constant"), matched)
        assertEquals(
            matched,
            SillyTavernImport.evaluateBooks(embedded, standalone, listOf("former", "(INN)!"), collectDiagnostics = false)
                .map { it.excerpt },
        )
        val deep = SillyTavernImport.evaluateBooks(embedded, standalone, listOf("inn", "recent", "current"))
            .filter { it.status == "injected" }.map { it.excerpt }
        assertEquals(listOf("constant"), deep)
        val capped = Json.parseToJsonElement("""{"scan_depth":1000,"entries":[{"keys":["old"],"content":"too far"}]}""").jsonObject
        assertEquals(
            "no_keyword",
            SillyTavernImport.evaluateBooks(capped, null, listOf("old") + List(32) { "new" }).single().status,
        )
    }

    @Test
    fun `recursion follows selected entries across enabled books while honoring gates and budget`() {
        val embedded = Json.parseToJsonElement("""{"recursive_scanning":true,"entries":[
            {"comment":"入口","keys":["旅人"],"content":"请去库房。"},
            {"comment":"拒绝递归","keys":["库房"],"content":"不应命中。","extensions":{"exclude_recursion":true}}
        ]}""").jsonObject
        val standalone = Json.parseToJsonElement("""{"recursiveScanning":true,"entries":[
            {"comment":"库房","key":["库房"],"content":"旅人，里面有门锁。","scanDepth":0,"delayUntilRecursion":true,"order":10},
            {"comment":"门锁","key":["门锁"],"content":"需要钥匙。","preventRecursion":true},
            {"comment":"钥匙","key":["钥匙"],"content":"不应传播。"}
        ]}""").jsonObject
        val diagnostic = SillyTavernImport.evaluateBooks(embedded, standalone, listOf("旅人到了")).associateBy { it.title }
        assertEquals(0, diagnostic.getValue("入口").recursionDepth)
        assertEquals(1, diagnostic.getValue("库房").recursionDepth)
        assertEquals(2, diagnostic.getValue("门锁").recursionDepth)
        assertEquals("injected", diagnostic.getValue("门锁").status)
        assertEquals("no_keyword", diagnostic.getValue("拒绝递归").status)
        assertEquals("no_keyword", diagnostic.getValue("钥匙").status)
        val runtime = SillyTavernImport.evaluateBooks(embedded, standalone, listOf("旅人到了"), collectDiagnostics = false)
        assertEquals(listOf("入口", "库房", "门锁"), runtime.map { it.title })
        val limited = SillyTavernImport.evaluateBooks(embedded, standalone, listOf("旅人到了"), availableSlots = 1)
        assertEquals(listOf("入口"), limited.filter { it.status == "injected" }.map { it.title })
        val off = JsonObject(standalone + ("recursive_scanning" to JsonPrimitive(false)))
        val unlinked = SillyTavernImport.evaluateBooks(embedded, off, listOf("旅人到了"))
        assertEquals(listOf("入口"), unlinked.filter { it.status == "injected" }.map { it.title })
        assertEquals("recursion_only", unlinked.single { it.title == "库房" }.status)
    }

    @Test
    fun `higher recursion delay levels wait until the current level stops and zero probability cannot seed a scan`() {
        val book = Json.parseToJsonElement("""{"recursive_scanning":true,"entries":[
            {"comment":"入口","keys":["开始"],"content":"城门，钟声。"},
            {"comment":"城门","keys":["城门"],"content":"回到开始，看钟楼。","extensions":{"delay_until_recursion":true}},
            {"comment":"钟楼","keys":["钟楼"],"content":"钟楼开门。"},
            {"comment":"钟声","keys":["钟声"],"content":"听见晚钟。","extensions":{"delay_until_recursion":5}}
        ]}""").jsonObject
        val chain = SillyTavernImport.evaluateBooks(book, null, listOf("开始"), collectDiagnostics = false)
        assertEquals(listOf("入口", "城门", "钟楼", "钟声"), chain.map { it.title })
        assertEquals(listOf(0, 1, 2, 4), chain.map { it.recursionDepth })
        val entries = SillyTavernImport.loreEntries(book)
        val blocked = JsonObject(book + ("entries" to JsonArray(
            listOf(JsonObject(entries.first() + ("probability" to JsonPrimitive(0)))) + entries.drop(1),
        )))
        val none = SillyTavernImport.evaluateBooks(blocked, null, listOf("开始"))
        assertEquals("probability", none.first().status)
        assertTrue(none.none { it.status == "injected" })
    }

    @Test
    fun `probability supports both schemas boundaries and stable turn rolls`() {
        val embedded = Json.parseToJsonElement("""{"entries":[
            {"comment":"常驻为零","constant":true,"content":"不注入","extensions":{"probability":0}},
            {"comment":"部分概率","keys":["雨"],"content":"雨天设定","extensions":{"probability":42.5,"useProbability":true}}
        ]}""").jsonObject
        val standalone = Json.parseToJsonElement("""{"entries":[
            {"comment":"关闭概率","key":["雨"],"content":"总能命中","probability":0,"useProbability":false},
            {"comment":"概率全中","key":["雨"],"content":"也能命中","probability":100},
            {"comment":"没有关键词","key":["雪"],"content":"不相关","probability":0}
        ]}""").jsonObject
        val results = SillyTavernImport.evaluateBooks(embedded, standalone, listOf("下雨"), probabilitySeed = "turn-1")
            .associateBy { it.title }
        assertEquals("probability", results.getValue("常驻为零").status)
        assertEquals("injected", results.getValue("关闭概率").status)
        assertNull(results.getValue("关闭概率").triggerProbability)
        assertEquals("injected", results.getValue("概率全中").status)
        assertEquals("no_keyword", results.getValue("没有关键词").status)
        assertEquals(42.5, results.getValue("部分概率").triggerProbability)
        val statuses = (0 until 32).map { turn ->
            fun evaluate() = SillyTavernImport.evaluateBooks(embedded, standalone, listOf("下雨"), probabilitySeed = "turn-$turn")
            val first = evaluate()
            assertEquals(first, evaluate())
            first.single { it.title == "部分概率" }.status
        }
        assertEquals(setOf("injected", "probability"), statuses.toSet())
        val exported = SillyTavernExport.worldBook(embedded).getValue("entries").jsonObject
        assertEquals(42.5, exported.getValue("1").jsonObject.getValue("probability").jsonPrimitive.double)
    }
}
