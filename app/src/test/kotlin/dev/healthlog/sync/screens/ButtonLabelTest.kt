package dev.healthlog.sync.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import dev.healthlog.sync.ui.Samples
import dev.healthlog.sync.ui.theme.HealthLogTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Every button of every sample screen shows its whole label, and no label is
 * broken inside a word: on a narrow phone, in both languages, at the normal
 * and at the largest usual font size.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class ButtonLabelTest {
    @get:Rule
    val compose = createComposeRule()

    private val buttonLabel = hasAnyAncestor(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)) and
        SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)

    @Test
    fun `every label is whole`() {
        var shown by mutableIntStateOf(0)
        compose.setContent { HealthLogTheme { key(shown) { Samples.all[shown].content() } } }
        val broken = mutableListOf<String>()
        var labels = 0
        Samples.all.forEachIndexed { i, sample ->
            compose.runOnIdle { shown = i }
            compose.waitForIdle()
            for (node in compose.onAllNodes(buttonLabel, useUnmergedTree = true).fetchSemanticsNodes()) {
                labels++
                val layout = layoutOf(node)
                val text = layout.layoutInput.text.text
                // Not hasVisualOverflow: rounding to whole pixels already sets it.
                if (layout.multiParagraph.didExceedMaxLines) broken += "$sample: '$text' is cut off"
                for (line in 0 until layout.lineCount - 1) {
                    val next = layout.getLineEnd(line)
                    if (next < text.length && text[next - 1].isLetterOrDigit() && text[next].isLetterOrDigit()) {
                        broken += "$sample: '$text' breaks inside a word"
                    }
                }
            }
        }
        // An empty match would pass whatever the buttons look like.
        assertTrue("found $labels labels", labels > Samples.all.size)
        assertEquals("", broken.joinToString("\n"))
    }

    private fun layoutOf(node: SemanticsNode): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        return results.single()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w360dp-h740dp-xxhdpi")
class GermanButtonLabels : ButtonLabelTest()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w360dp-h740dp-xxhdpi", fontScale = 2f)
class GermanLargeButtonLabels : ButtonLabelTest()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w360dp-h740dp-xxhdpi")
class EnglishButtonLabels : ButtonLabelTest()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w360dp-h740dp-xxhdpi", fontScale = 2f)
class EnglishLargeButtonLabels : ButtonLabelTest()
