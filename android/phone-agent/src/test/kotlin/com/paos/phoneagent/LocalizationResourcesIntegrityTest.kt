package com.paos.phoneagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Phase 3.2 Requirement 11.14:
 * Verifies resource completeness, format placeholder parity, locales_config/manifest wiring,
 * and absence of leaked hardcoded English UI strings across ALL PAOS Android apps.
 */
class LocalizationResourcesIntegrityTest {

    private fun resolveRepoRoot(): File {
        var dir = File(System.getProperty("user.dir")).canonicalFile
        repeat(6) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile ?: return dir
        }
        error("Could not locate repository root from ${System.getProperty("user.dir")}")
    }

    private fun parseStringsXml(file: File): Pair<Map<String, String>, Map<String, List<String>>> {
        assertTrue("Missing strings.xml: ${file.path}", file.exists())
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val strings = linkedMapOf<String, String>()
        val plurals = linkedMapOf<String, List<String>>()

        val strNodes = doc.getElementsByTagName("string")
        for (i in 0 until strNodes.length) {
            val el = strNodes.item(i) as Element
            strings[el.getAttribute("name")] = el.textContent
        }
        val pluralNodes = doc.getElementsByTagName("plurals")
        for (i in 0 until pluralNodes.length) {
            val el = pluralNodes.item(i) as Element
            val items = mutableListOf<String>()
            val itemNodes = el.getElementsByTagName("item")
            for (j in 0 until itemNodes.length) {
                items.add((itemNodes.item(j) as Element).textContent)
            }
            plurals[el.getAttribute("name")] = items
        }
        return strings to plurals
    }

    private fun extractFormatPlaceholders(text: String): Set<String> {
        val regex = Regex("%(\\d+\\$)?[sdfox]")
        return regex.findAll(text).map { it.value }.toSet()
    }

    @Test
    fun `all 5 Android modules have complete matching en and zh-rCN string resources and identical format placeholders`() {
        val root = resolveRepoRoot()
        val resRoots = listOf(
            File(root, "android/app-locale/src/main/res"),
            File(root, "android/phone-agent/src/main/res"),
            File(root, "android/apps/notes/src/main/res"),
            File(root, "android/apps/todo/src/main/res"),
            File(root, "android/apps/calendar/src/main/res")
        )

        for (resRoot in resRoots) {
            val (enStrings, enPlurals) = parseStringsXml(File(resRoot, "values/strings.xml"))
            val (zhStrings, zhPlurals) = parseStringsXml(File(resRoot, "values-zh-rCN/strings.xml"))

            val missingInZh = enStrings.keys - zhStrings.keys
            val extraInZh = zhStrings.keys - enStrings.keys
            assertTrue("Missing zh-rCN strings in ${resRoot.path}: $missingInZh", missingInZh.isEmpty())
            assertTrue("Extra orphan zh-rCN strings in ${resRoot.path}: $extraInZh", extraInZh.isEmpty())

            assertEquals("Plurals key mismatch in ${resRoot.path}", enPlurals.keys, zhPlurals.keys)

            for ((key, enVal) in enStrings) {
                val zhVal = zhStrings.getValue(key)
                assertFalse("Blank zh-rCN translation for '$key' in ${resRoot.path}", zhVal.isBlank())
                assertEquals(
                    "Format placeholder mismatch for '$key' in ${resRoot.path}: en='$enVal' zh='$zhVal'",
                    extractFormatPlaceholders(enVal),
                    extractFormatPlaceholders(zhVal)
                )
            }

            for ((pluralKey, enItems) in enPlurals) {
                val zhItems = zhPlurals.getValue(pluralKey)
                assertTrue("Plural '$pluralKey' in zh-rCN must have at least 1 item", zhItems.isNotEmpty())
                val expectedPlaceholders = extractFormatPlaceholders(enItems.first())
                zhItems.forEach { zhItem ->
                    assertEquals(
                        "Plural placeholder mismatch for '$pluralKey': zh='$zhItem'",
                        expectedPlaceholders,
                        extractFormatPlaceholders(zhItem)
                    )
                }
            }
        }
    }

    @Test
    fun `all 4 APPs configure locales_config xml AppLocalesMetadataHolderService and AppCompat theme`() {
        val root = resolveRepoRoot()
        val appDirs = listOf(
            File(root, "android/phone-agent/src/main"),
            File(root, "android/apps/notes/src/main"),
            File(root, "android/apps/todo/src/main"),
            File(root, "android/apps/calendar/src/main")
        )

        for (dir in appDirs) {
            val localesCfg = File(dir, "res/xml/locales_config.xml")
            assertTrue("Missing locales_config.xml in ${dir.path}", localesCfg.exists())
            val cfgText = localesCfg.readText()
            assertTrue("locales_config must declare en: ${localesCfg.path}", cfgText.contains("""android:name="en""""))
            assertTrue("locales_config must declare zh-CN: ${localesCfg.path}", cfgText.contains("""android:name="zh-CN""""))

            val manifest = File(dir, "AndroidManifest.xml").readText()
            assertTrue("Manifest must reference @xml/locales_config: ${dir.path}", manifest.contains("""android:localeConfig="@xml/locales_config""""))
            assertTrue("Manifest must reference @string/app_name: ${dir.path}", manifest.contains("""android:label="@string/app_name""""))
            assertTrue("Manifest must declare AppLocalesMetadataHolderService: ${dir.path}", manifest.contains("AppLocalesMetadataHolderService"))
            assertTrue("Manifest must enable autoStoreLocales: ${dir.path}", manifest.contains("""android:name="autoStoreLocales""""))
            assertTrue("Manifest must use AppCompat theme: ${dir.path}", manifest.contains("Theme.AppCompat"))
        }
    }

    @Test
    fun `compose UI screens contain zero leaked hardcoded English Text literals`() {
        val root = resolveRepoRoot()
        val uiFiles = listOf(
            File(root, "android/apps/notes/src/main/kotlin/com/paos/notes/ui/MainActivity.kt"),
            File(root, "android/apps/todo/src/main/kotlin/com/paos/todo/ui/MainActivity.kt"),
            File(root, "android/apps/calendar/src/main/kotlin/com/paos/calendar/ui/MainActivity.kt"),
            File(root, "android/phone-agent/src/main/kotlin/com/paos/phoneagent/ui/MainActivity.kt"),
            File(root, "android/phone-agent/src/main/kotlin/com/paos/phoneagent/ui/AutonomousPlanCard.kt"),
            File(root, "android/phone-agent/src/main/kotlin/com/paos/phoneagent/ui/ChatHistoryComponents.kt"),
            File(root, "android/phone-agent/src/main/kotlin/com/paos/phoneagent/ui/TasksTabScreen.kt"),
            File(root, "android/phone-agent/src/main/kotlin/com/paos/phoneagent/ui/MemoryScreens.kt"),
            File(root, "android/phone-agent/src/main/kotlin/com/paos/phoneagent/ui/DevicesScreen.kt"),
            File(root, "android/phone-agent/src/main/kotlin/com/paos/phoneagent/ui/AdvancedDebugConsole.kt")
        )

        // Technical identifiers explicitly permitted verbatim in Diagnostics UI (Section 9)
        val allowedTechnicalLiterals = setOf("idempotencyKey")
        // Matches Text("Some English words") without $ interpolation
        val literalTextRegex = Regex("""\bText\s*\(\s*"([^"$]*[A-Za-z]{2,}[^"$]*)"\s*[,)]""")

        val leaks = mutableListOf<String>()
        for (file in uiFiles) {
            assertTrue("Missing UI file: ${file.path}", file.exists())
            file.readLines().forEachIndexed { idx, line ->
                literalTextRegex.findAll(line).forEach { m ->
                    val literal = m.groupValues[1]
                    if (literal !in allowedTechnicalLiterals) {
                        leaks.add("${file.name}:${idx + 1} -> Text(\"$literal\")")
                    }
                }
            }
        }
        assertTrue("Found leaked hardcoded English Text() literals:\n${leaks.joinToString("\n")}", leaks.isEmpty())
    }
}
