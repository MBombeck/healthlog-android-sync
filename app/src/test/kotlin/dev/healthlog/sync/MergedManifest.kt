package dev.healthlog.sync

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

/** The manifest of this build, with everything the libraries and the build's own source set add to it. */
object MergedManifest {
    private const val ANDROID = "http://schemas.android.com/apk/res/android"

    private val document: Document by lazy {
        val config = Properties().apply {
            MergedManifest::class.java.getResourceAsStream("/com/android/tools/test_config.properties")!!.use(::load)
        }
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(config.getProperty("android_merged_manifest")))
    }

    private fun elements(tag: String, within: Element? = null): List<Element> {
        val found = within?.getElementsByTagName(tag) ?: document.getElementsByTagName(tag)
        return (0 until found.length).map { found.item(it) as Element }
    }

    private fun names(tag: String, within: Element? = null): List<String> = elements(tag, within).map { it.getAttributeNS(ANDROID, "name") }

    /** What androidx.test puts into the manifest of every unit test, and into no build. */
    private const val OF_TESTS = "android.permission.REORDER_TASKS"

    /** Every permission the build asks for, without the one androidx.core defines for the app itself. */
    val permissions: Set<String> by lazy {
        names("uses-permission").filterNot { it.endsWith(".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION") || it == OF_TESTS }.toSet()
    }

    /** The intents in <queries>, each with its action and categories. */
    val queriedIntents: List<Set<String>> by lazy {
        elements("queries").flatMap { q -> elements("intent", q).map { (names("action", it) + names("category", it)).toSet() } }
    }
}
