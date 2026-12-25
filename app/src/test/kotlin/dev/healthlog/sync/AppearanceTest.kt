package dev.healthlog.sync

import android.text.format.DateUtils
import android.view.ContextThemeWrapper
import androidx.compose.ui.graphics.Color
import dev.healthlog.sync.sync.Notifier
import dev.healthlog.sync.ui.relativeTime
import dev.healthlog.sync.ui.theme.DarkColors
import dev.healthlog.sync.ui.theme.LightColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** What Android draws for the app on its own, and how a time reads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppearanceTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun window(): Color {
        val themed = ContextThemeWrapper(app, app.applicationInfo.theme)
        val values = themed.obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground))
        return try { Color(values.getColor(0, 0)) } finally { values.recycle() }
    }

    @Test
    @Config(qualifiers = "notnight")
    fun `the window opens in the colour of the light page`() = assertEquals(LightColors.page, window())

    @Test
    @Config(qualifiers = "night")
    fun `the window opens in the colour of the dark page`() = assertEquals(DarkColors.page, window())

    @Test
    fun `where Android draws an icon in one colour, the arrow is cut out of the heart`() {
        assertEquals(R.drawable.ic_notification, Notifier.progress(app).smallIcon.resId)
        val icon = File("src/main/res/mipmap-anydpi-v26/ic_launcher.xml").readText()
        assertFalse(Regex("<monochrome[^>]*ic_launcher_foreground").containsMatchIn(icon))
        for (name in listOf("ic_notification", "ic_monochrome")) {
            val drawing = File("src/main/res/drawable/$name.xml").readText()
            assertEquals(name, 1, Regex("<path").findAll(drawing).count())
        }
    }

    @Test
    @Config(qualifiers = "en")
    fun `a time below a minute is now, not 0 minutes ago`() {
        val now = 1_000_000_000L
        assertEquals("Now", relativeTime(now - 20_000, now))
        // Written after the screen last looked at the clock.
        assertEquals("Now", relativeTime(now + 20_000, now))
        assertEquals("1 minute ago", relativeTime(now - DateUtils.MINUTE_IN_MILLIS, now))
    }
}
