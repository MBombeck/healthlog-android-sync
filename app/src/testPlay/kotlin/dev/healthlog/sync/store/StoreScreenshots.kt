package dev.healthlog.sync.store

import androidx.compose.ui.test.junit4.createComposeRule
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.healthlog.sync.ui.Samples
import dev.healthlog.sync.ui.theme.HealthLogTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The screenshots for Google Play, from the Play build and in the size the
 * store asks for: 1080 x 1920. They land in
 * app/build/outputs/roborazzi/store/<locale>; fastlane/metadata/android holds
 * the copy that goes to the store.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class StoreScreenshot(private val shot: Shot, private val locale: String) {
    class Shot(val number: Int, val sample: String, val dark: Boolean = false) {
        override fun toString() = "$number-${sample.substringAfter('-')}${if (dark) "-dark" else ""}"
    }

    @get:Rule
    val compose = createComposeRule()

    @OptIn(ExperimentalRoborazziApi::class)
    @Test
    fun capture() {
        val sample = Samples.all.single { it.name == shot.sample }
        compose.setContent { HealthLogTheme(darkTheme = shot.dark) { sample.content() } }
        compose.waitForIdle()
        captureScreenRoboImage("build/outputs/roborazzi/store/$locale/$shot.png")
    }

    companion object {
        fun cases(): List<Array<Any>> = listOf(
            Shot(1, "05-status-synced"),
            Shot(2, "37-choose-data"),
            Shot(3, "18-status-syncing"),
            Shot(4, "01-pair-scan"),
            Shot(5, "15-privacy"),
            Shot(6, "05-status-synced", dark = true),
        ).map { arrayOf(it) }
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w360dp-h640dp-xxhdpi")
class GermanStoreScreenshots(shot: Shot) : StoreScreenshot(shot, "de-DE") {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun params() = cases()
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w360dp-h640dp-xxhdpi")
class EnglishStoreScreenshots(shot: Shot) : StoreScreenshot(shot, "en-US") {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun params() = cases()
    }
}
