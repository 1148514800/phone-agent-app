package com.paos.memory

import kotlin.random.Random
import kotlin.system.measureNanoTime
import org.junit.Assert.assertEquals
import org.junit.Test

class HanMemoryRetrievalTest {
    private val retriever = DeterministicLocalMemoryRetriever()

    private fun row(id: Int, subject: String, content: String, tags: List<String>) = MemoryEntry(
        id.toString(), MemoryCategory.HABIT, subject, content, tags,
        sourceType = MemorySourceType.USER_MANUAL, createdAtEpochMs = 1, updatedAtEpochMs = 1
    )

    // Appending ! forces full tokenization without adding any tokens. Fixtures contain
    // no ! and a subject containing the whole query is always exactly that query,
    // so neither the tag nor the subject phrase bonuses can change.
    private fun compareWithFullTokenization(query: String, rows: List<MemoryEntry>) {
        val expected = retriever.retrieve("$query!", rows, nowEpochMs = 2)
        val actual = retriever.retrieve(" $query ", rows, nowEpochMs = 2)
        assertEquals(query, expected, actual)
        assertEquals(query, expected.map { it.matchedTerms.toList() }, actual.map { it.matchedTerms.toList() })
    }

    @Test
    fun shortHanMatchesFullTokenizationIncludingStopCharsAndTagBoundaries() {
        val random = Random(81)
        val alphabet = "我有的跑步锻炼计划春天公园ABC12，。 "
        fun text(length: Int) = buildString { repeat(length) { append(alphabet.random(random)) } }
        for (query in listOf("跑", "跑步", "我有", "我有的", "跑的步", "跑跑跑", "春天公园跑步计划")) {
            repeat(20) {
                val rows = List(5) { i ->
                    val subject = text(6).let { if (query in it || i == 0) query else it }
                    row(i, subject, text(60) + "𠀀", listOf(text(3), text(2)))
                }
                compareWithFullTokenization(query, rows)
            }
        }
        compareWithFullTokenization("跑步", listOf(row(1, "运动", "跑·步", listOf("跑", "步"))))
        val hit = retriever.retrieve("跑步", listOf(row(1, "周末跑步", "运动", emptyList())), nowEpochMs = 1).single()
        assertEquals(11.1, hit.score, 1e-10)
        assertEquals(listOf("周末跑步", "跑步", "跑", "步"), hit.matchedTerms.toList())
    }

    @Test
    fun benchmarkShortHanWhenRequested() {
        if (System.getenv("PAOS_BENCH_MEMORY") != "1") return
        val random = Random(42)
        val alphabet = "早晨去附近公园散步晚上游泳喜欢运动锻炼看书电影旅行计划做饭"
        val rows = List(200) { i ->
            val body = buildString { repeat(598) { append(alphabet.random(random)) } }
            row(i, "日常习惯", body + if (i % 10 == 0) "跑步" else "远足", listOf("运动", "生活"))
        }
        compareWithFullTokenization("跑步", rows)
        fun sample(query: String) = measureNanoTime {
            check(retriever.retrieve(query, rows, nowEpochMs = 2).size == 5)
        }
        for (query in listOf("跑步!", "跑步")) {
            val start = System.nanoTime()
            while (System.nanoTime() - start < 250_000_000L) sample(query)
        }
        val full = LongArray(15)
        val direct = LongArray(15)
        for (i in full.indices) {
            full[i] = sample("跑步!")
            direct[i] = sample("跑步")
        }
        println("memory 200x600 median_ns full=${full.sorted()[7]} direct=${direct.sorted()[7]}")
    }
}
