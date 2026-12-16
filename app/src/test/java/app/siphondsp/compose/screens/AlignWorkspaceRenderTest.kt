package app.siphondsp.compose.screens

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.core.view.drawToBitmap
import app.siphondsp.compose.nav.AlignmentWorkspace
import app.siphondsp.compose.nav.AppNavigator
import app.siphondsp.compose.nav.LocalAppNavigator
import app.siphondsp.compose.theme.BmwDspTheme
import app.siphondsp.view.DspDestination
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The Align (virtual centre) and Xover (tilt) workspaces; the band split is the DTX480E's now. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h480dp-land-mdpi")
class AlignWorkspaceRenderTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var controller: ActivityController<ComponentActivity>? = null
    private val navigator = object : AppNavigator {
        override fun open(route: String) = Unit
        override fun openWorkspace(destination: DspDestination, page: Int) = Unit
        override fun back() = Unit
        override fun home() = Unit
    }

    private fun open(page: Int) {
        val c = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller = c
        c.get().setContent {
            BmwDspTheme { CompositionLocalProvider(LocalAppNavigator provides navigator) { AlignmentWorkspace(page) } }
        }
        compose.waitForIdle()
    }

    @After
    fun close() {
        controller?.pause()?.stop()?.destroy()
    }

    @Test
    fun alignIsTheVirtualCentreOnly() {
        open(0)
        compose.onNodeWithText("CENTRE").assertIsDisplayed()
        compose.onNodeWithText("SPREAD").assertIsDisplayed()
        compose.onAllNodesWithText("PHASE").assertCountEquals(0)
        saveRender("align-centre")
    }

    @Test
    fun xoverIsTiltOnly() {
        val c = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller = c
        c.get().setContent {
            BmwDspTheme { CompositionLocalProvider(LocalAppNavigator provides navigator) { app.siphondsp.compose.nav.CrossoverWorkspace() } }
        }
        compose.waitForIdle()
        compose.onNodeWithText("TILT").assertIsDisplayed()
        compose.onNodeWithText("TONALITY TILT").assertIsDisplayed()
        compose.onAllNodesWithText("Low lowpass").assertCountEquals(0)
        saveRender("xover-tilt")
    }

    @Test
    @Config(qualifiers = "w800dp-h400dp-land-mdpi")
    fun phoneLandscapeShowsTilt() {
        val c = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller = c
        c.get().setContent {
            BmwDspTheme { CompositionLocalProvider(LocalAppNavigator provides navigator) { app.siphondsp.compose.nav.CrossoverWorkspace() } }
        }
        compose.waitForIdle()
        compose.onNodeWithText("TONALITY TILT").assertExists()
        saveRender("phone-xover-tilt")
    }

    private fun saveRender(name: String) {
        val bitmap = controller!!.get().window.decorView.drawToBitmap()
        val directory = File("build/reports/tests/align-renders").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }
}
