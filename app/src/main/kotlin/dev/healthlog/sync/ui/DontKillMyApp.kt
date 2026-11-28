package dev.healthlog.sync.ui

/**
 * dontkillmyapp.com collects, per manufacturer, the settings that keep a
 * background app alive. Samsung and Xiaomi need steps no app can take for
 * the user, so the battery hint links straight to the right page.
 */
object DontKillMyApp {
    private const val BASE = "https://dontkillmyapp.com"
    private val pages = setOf(
        "samsung", "xiaomi", "huawei", "honor", "oneplus", "oppo", "realme", "vivo", "meizu",
        "asus", "nokia", "sony", "motorola", "lenovo", "google", "wiko", "blackview", "unihertz",
    )
    private val aliases = mapOf("redmi" to "xiaomi", "poco" to "xiaomi", "hmd global" to "nokia")

    fun url(manufacturer: String?): String {
        val m = manufacturer?.trim()?.lowercase().orEmpty()
        val slug = aliases[m] ?: m
        return if (slug in pages) "$BASE/$slug" else BASE
    }
}
