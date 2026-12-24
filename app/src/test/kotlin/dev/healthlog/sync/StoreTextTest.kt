package dev.healthlog.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/**
 * The store listing under fastlane/metadata/android, one folder per language.
 * Google Play sets the lengths and the sizes of the images, and asks for the
 * sentence about medical devices in the description together with the advice to
 * see a professional.
 */
class StoreTextTest {
    private val listing = File("../fastlane/metadata/android")

    /** Google's own wording in English; there is no official one in German. */
    private val required = mapOf(
        "en-US" to listOf(
            "not a medical device and does not diagnose, treat, cure, or prevent any medical condition",
            "ask a healthcare professional for medical advice, diagnosis or treatment",
        ),
        "de-DE" to listOf(
            "kein Medizinprodukt und dient nicht dazu, Krankheiten zu diagnostizieren, zu behandeln, zu heilen oder ihnen vorzubeugen",
            "ärztlichen Rat",
        ),
    )

    private fun text(language: String, name: String) = File(listing, "$language/$name.txt").readText().trim()

    @Test
    fun `there are store texts in the languages of the app and in no other`() {
        assertEquals(required.keys, listing.listFiles { f -> f.isDirectory }.orEmpty().map { it.name }.toSet())
    }

    @Test
    fun `every description says that the app is no medical device and sends the reader to a professional`() {
        for ((language, sentences) in required) for (sentence in sentences) {
            assertTrue("$language: $sentence", sentence in text(language, "full_description"))
        }
    }

    @Test
    fun `every text keeps to the store's length`() {
        for (language in required.keys) for ((name, max) in mapOf("title" to 30, "short_description" to 80, "full_description" to 4_000, "changelogs/default" to 500)) {
            val length = text(language, name).length
            assertTrue("$language/$name has $length of $max", length in 1..max)
        }
    }

    @Test
    fun `the images have the sizes the store takes`() {
        for (language in required.keys) {
            val images = File(listing, "$language/images")
            assertEquals(language, 512 to 512, size(File(images, "icon.png")))
            assertEquals(language, 1024 to 500, size(File(images, "featureGraphic.png")))
            val phone = File(images, "phoneScreenshots").listFiles().orEmpty()
            assertTrue("$language has ${phone.size} screenshots", phone.size in 4..8)
            for (image in phone) assertEquals(image.path, 1080 to 1920, size(image))
        }
    }

    private fun size(file: File) = ImageIO.read(file).let { it.width to it.height }
}
