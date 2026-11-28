package dev.healthlog.sync.screens

import androidx.compose.ui.test.junit4.createComposeRule
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.healthlog.sync.ui.Samples
import dev.healthlog.sync.ui.ScreenSample
import dev.healthlog.sync.ui.theme.HealthLogTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders every sample screen, light and dark, to
 * app/build/outputs/roborazzi/<locale>/<screen>-<light|dark>.png. CI keeps
 * the folder as an artifact; docs/screenshots holds a copy.
 *
 * Robolectric runs SDK 34 here because SDK 35 and later need Java 21, and
 * the build stays on 17.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class ScreenshotTest(private val sample: ScreenSample, private val dark: Boolean, private val locale: String) {
    @get:Rule
    val compose = createComposeRule()

    @OptIn(ExperimentalRoborazziApi::class)
    @Test
    fun capture() {
        compose.setContent { HealthLogTheme(darkTheme = dark) { sample.content() } }
        compose.waitForIdle()
        captureScreenRoboImage(
            "build/outputs/roborazzi/$locale/$sample-${if (dark) "dark" else "light"}.png",
            RoborazziOptions(recordOptions = RoborazziOptions.RecordOptions(resizeScale = 0.5)),
        )
    }

    companion object {
        fun cases(): List<Array<Any>> = Samples.all.flatMap { s -> listOf(arrayOf<Any>(s, false), arrayOf<Any>(s, true)) }
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xxhdpi")
class GermanScreenshots(sample: ScreenSample, dark: Boolean) : ScreenshotTest(sample, dark, "de") {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} dark={1}")
        fun params() = cases()
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w411dp-h891dp-xxhdpi")
class EnglishScreenshots(sample: ScreenSample, dark: Boolean) : ScreenshotTest(sample, dark, "en") {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} dark={1}")
        fun params() = cases()
    }
}
