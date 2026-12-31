package com.paos.agent.core.receipt

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO

/**
 * Independent truth and scripted extractions. No image inference, account, network,
 * model or ledger in this fixture. Only controlled PNGs are read from resources.
 */
class ReceiptSamplesTest {
    private fun stream(name: String) = checkNotNull(javaClass.getResourceAsStream("/receipts085/$name"))
    private fun rows(name: String) = stream(name).bufferedReader().use { reader ->
        val keys = reader.readLine().split('\t')
        reader.readLines().map { row ->
            val values = row.split('\t')
            check(values.size == keys.size)
            keys.zip(values.map { if (it == "-") "" else it }).toMap()
        }
    }
    private val truth = rows("truth.tsv")

    // Fake VLM adapter. Cannot see a label, expected action or target amount.
    private fun observation(r: Map<String,String>) = buildJsonObject {
        for (key in listOf("type","status","currency","date","time","merchant","category")) put(key,r.getValue(key))
        putJsonArray("amounts") {
            r.getValue("seen amounts").split(' ').filter(String::isNotEmpty).forEach {
                val cols = it.split(':')
                addJsonObject {
                    put("role",cols[0])
                    put("value",cols[1])
                    put("currency",cols.getOrElse(2) { r.getValue("currency") })
                }
            }
        }
        putJsonArray("ambiguous") { r.getValue("ambiguous").takeIf(String::isNotBlank)?.let { add(it) } }
        putJsonArray("inferred") { add("category") }
        putJsonArray("items") {}
    }.toString()

    private fun digest(id: String) = MessageDigest.getInstance("SHA-256")
        .digest(stream("$id.png").use { it.readBytes() }).joinToString("") { "%02x".format(it) }

    @Test fun fixtureCoverageAndDuplicateIdentity() {
        val ids = truth.map { it.getValue("id") }
        assertEquals(40,ids.distinct().size)
        for (id in ids) {
            val decoded = stream("$id.png").use { ImageIO.read(it) }
            assertTrue(decoded.width == 740 && decoded.height > 200)
        }
        assertEquals(39,ids.map(::digest).distinct().size)
        assertEquals(digest("r01"),digest("r02"))
        assertNotEquals(digest("r01"),digest("r03"))
        assertNotEquals(digest("r01"),digest("p40"))
    }

    private fun score(label: String, prediction: (String) -> String?) {
        val n = sortedMapOf<String,Int>()
        val hits = sortedMapOf<String,Int>()
        val errors = mutableListOf<String>()
        for (r in truth) {
            val id = r.getValue("id")
            val d = prediction(id)?.let { ReceiptParser.parse(it,"fixture-$id",digest(id)) }
            fun compare(key: String, ok: Boolean) {
                n[key] = n.getOrDefault(key,0) + 1
                if (ok) hits[key] = hits.getOrDefault(key,0) + 1 else errors.add("$id/$key")
            }
            val action = when {
                d == null -> "invalid"
                d.status != "paid" -> "block"
                !d.canReviewFor(r.getValue("ledger")) -> "mismatch"
                d.missing.isNotEmpty() -> "ask"
                else -> "draft"
            }
            compare("decision",action == r.getValue("expected"))
            compare("merchant",d?.merchant == r.getValue("merchant"))
            compare("date",d?.date == r.getValue("date"))
            compare("currency",d != null && d.observedCurrencies.sorted().joinToString("+") == r.getValue("currency"))
            compare(if (r.getValue("paid").isEmpty()) "withheld" else "amount",d?.amount == r.getValue("paid"))
            if (r.getValue("ask").isNotEmpty()) compare("ambiguity",d != null && r.getValue("ask") in (d.ambiguous + d.missing))
            if (r["expected"] == "block" || r["expected"] == "mismatch")
                compare("gated",d != null && !d.canReviewFor(r.getValue("ledger")))
        }
        println(label + " " + n.entries.joinToString { (k,total) -> "$k=" + hits.getOrDefault(k,0) + "/$total" })
        assertTrue("Mismatches $errors",errors.isEmpty())
    }

    @Test fun scriptedExtractionReplay() {
        val script = rows("observations.tsv").associate { it.getValue("id") to observation(it) }
        assertEquals(40,script.size)
        score("SCRIPTED_FIELDS") { script[it] }
        // Explicit offline evaluation only. Missing cases are failures, never filled by scripts.
        System.getenv("PAOS_RECEIPT_REPLAY_DIR")?.takeIf { it.isNotBlank() }?.let { path ->
            score("EXTERNAL_OUTPUTS") { id ->
                val f = File(path,"$id.json")
                if (f.isFile && f.length() <= 32768) f.readText() else null
            }
        }
    }
}
