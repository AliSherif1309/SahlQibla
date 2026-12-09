package com.aly.trueqibla

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class ArabicStringsQualityTest {
    private val res = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .flatMap { sequenceOf(File(it, "src/main/res"), File(it, "app/src/main/res")) }
        .first { File(it, "values/strings.xml").isFile }

    private fun strings(folder: String): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val nodes = factory.newDocumentBuilder().parse(File(res, "$folder/strings.xml"))
            .getElementsByTagName("string")
        val result = linkedMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val node = nodes.item(i) as Element
            val key = node.getAttribute("name")
            assertFalse("Duplicate $key in $folder", result.containsKey(key))
            result[key] = node.textContent
        }
        return result
    }

    private val placeholder = Regex("%(?:[0-9]+\\$)?[-#+ 0,(<]*[0-9]*(?:\\.[0-9]+)?(?:[tT][a-zA-Z]|[a-zA-Z%])")
    private fun formats(value: String) = placeholder.findAll(value).map { it.value }.sorted().toList()

    @Test fun arabicKeysAndPlaceholdersMatchEnglish() {
        val en = strings("values")
        val ar = strings("values-ar")
        assertEquals(en.keys, ar.keys)
        en.forEach { (key, value) ->
            assertEquals(key, formats(value), formats(ar.getValue(key)))
            assertTrue("Blank Arabic: $key", ar.getValue(key).isNotBlank())
        }
    }

    @Test fun arabicOrthographyAndPunctuation() {
        val incorrect = listOf("اعدادات", "اشعارات", "اضافة", "الغاء", "اغلاق", "اعادة",
            "اكثر", "اخرى", "الاعدادات", "الاشعارات", "اضافه", "اعاده", "اللغه",
            "القبله", "المزامنه", "اخري", "الثيم")
        for ((key, value) in strings("values-ar")) {
            for (word in incorrect) {
                assertFalse("$key: incorrect Arabic spelling $word",
                    Regex("(?<![\\p{L}])" + Regex.escape(word) + "(?![\\p{L}])").containsMatchIn(value))
            }
            if (Regex("[\\u0600-\\u06FF]").containsMatchIn(value)) {
                val prose = placeholder.replace(value, "").replace(Regex("https?://\\S+"), "")
                assertFalse("$key: use Arabic punctuation", Regex("[,?;]").containsMatchIn(prose))
            }
        }
    }
}
