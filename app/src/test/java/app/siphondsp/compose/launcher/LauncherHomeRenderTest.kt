package app.siphondsp.compose.launcher

import app.siphondsp.launcher.LauncherCustomisation
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.CompositionLocalProvider
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.view.drawToBitmap
import app.siphondsp.compose.home.GlobalStage
import app.siphondsp.compose.home.HomeEngineState
import app.siphondsp.compose.home.HomeStage
import app.siphondsp.compose.home.HomeScale
import app.siphondsp.compose.home.LocalHomeScale
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.siphondsp.compose.theme.BmwDspTheme
import app.siphondsp.launcher.AppEntry
import app.siphondsp.launcher.CarFunction
import app.siphondsp.launcher.SlotTarget
import app.siphondsp.launcher.Track
import app.siphondsp.view.LevelReadout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Draws the launcher home screen at the head unit's 1280 x 480 in its three states (home, chain
 * raised, app drawer) and saves each as a PNG under build/launcher-renders for a visual check. The
 * assertions only check that something was drawn.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h480dp-land-mdpi")
class LauncherHomeRenderTest {
    private val engine = HomeEngineState(
        allPassOutputs = 0, tiltDb = 1f, mbcBands = 4, limiterDb = -1f, masterVolumeDb = -8f,
    )
    private val levels = LevelReadout(leftRmsDb = -9.6f, leftPeakDb = -7.2f, rightRmsDb = -10.6f, rightPeakDb = -7.8f)

    private val apps = listOf(
        "Waze" to 0xFF33CCFF, "Spotify" to 0xFF1ED760, "Google Maps" to 0xFF4285F4, "Drive" to 0xFFFABE1E,
        "MiXplorer" to 0xFFF57828, "KSW Toolkit 3" to 0xFF286EE6, "Play Store" to 0xFF00B48C, "Radio" to 0xFFE63C3C,
    ).map { (label, colour) -> AppEntry(label, ComponentName("test.$label", "test.Main"), icon(colour.toInt())) }

    // In tile order: Navigation, Music, File Explorer, Drive, KSW Toolkit.
    private val slots = listOf(
        SlotTarget.App(apps[0].component), SlotTarget.App(apps[1].component), SlotTarget.App(apps[4].component),
        SlotTarget.App(apps[3].component), SlotTarget.App(apps[5].component),
    )

    @Test
    fun home() = render("home", overlay = LauncherOverlay.None)

    /** The DSP panel slid out of the pill, over the launcher. */
    @Test
    fun dockExpanded() = render("dock-expanded", overlay = LauncherOverlay.None, expanded = true)

    /** The head unit's real window: the KSW bar takes 63 dp above it. */
    @Test
    @Config(qualifiers = "w1280dp-h417dp-land-mdpi")
    fun headUnitWindow() = render("head-unit-window", overlay = LauncherOverlay.None, minWidth = 1100)

    @Test
    @Config(qualifiers = "w1280dp-h417dp-land-mdpi")
    fun headUnitWindowDock() = render("head-unit-window-dock", overlay = LauncherOverlay.None, minWidth = 1100, expanded = true)

    /** The open panel on the smaller screen: the five tiles still fit. */
    @Test
    @Config(qualifiers = "w800dp-h400dp-land-mdpi")
    fun dockExpandedScaledDown() = render("dock-expanded-scaled-down", overlay = LauncherOverlay.None, expanded = true, minWidth = 800)

    @Test
    fun drawer() = render("drawer", overlay = LauncherOverlay.Drawer())

    @Test
    fun carMenu() = render("car-menu", overlay = LauncherOverlay.CarMenu())

    /** The car menu's home-screen section, from the rail. */
    @Test
    fun carMenuHome() = render("car-menu-home", overlay = LauncherOverlay.CarMenu(section = CarSection.HOME))

    /** The car menu's settings section. */
    @Test
    fun carMenuSettings() = render("car-menu-settings", overlay = LauncherOverlay.CarMenu(section = CarSection.SETTINGS))

    /**
     * The iDrive knob's first press and two turns, saved for a visual check of the focus ring. Not
     * asserted: in Robolectric's shared environment, focus requested after the first frame isn't
     * reliably delivered once other render tests have run, so an assertion here is flaky.
     */
    @Test
    fun knobFocus() = render("knob-focus", overlay = LauncherOverlay.None, knob = 1)

    /** The music tile with the system font size turned up as on the head unit. */
    @Test
    fun largeFont() = render("large-font", overlay = LauncherOverlay.None, large = true)

    /** Nothing playing: the music tile names the last player and offers Play. */
    @Test
    fun nothingPlaying() = render("nothing-playing", overlay = LauncherOverlay.None, playing = false)

    /** An odd number of grid tiles (one hidden): the grid's last place stays empty. */
    @Test
    fun oddTiles() = render("odd-tiles", overlay = LauncherOverlay.None, hidden = setOf(HomeTile.TOOLKIT.key, HomeTile.MUSIC.key))

    /** A smaller screen: the whole layout scaled down. */
    @Test
    @Config(qualifiers = "w800dp-h400dp-land-mdpi")
    fun scaledDown() = render("scaled-down", overlay = LauncherOverlay.None, minWidth = 800)

    /** The car menu on the smaller screen: every section on the rail stays reachable (it scrolls). */
    @Test
    @Config(qualifiers = "w800dp-h400dp-land-mdpi")
    fun carMenuScaledDown() = render("car-menu-scaled-down", overlay = LauncherOverlay.CarMenu(), minWidth = 800)

    /** Every home tile side by side, for checking their pictures. */
    @Test
    @Config(qualifiers = "w1100dp-h600dp-land-mdpi")
    fun tiles() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            BmwDspTheme {
                CompositionLocalProvider(LocalHomeScale provides HomeScale(1f)) {
                    Column(Modifier.background(Color(0xFF1A1B20)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                        for (row in HomeTile.entries.chunked(4)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                                for (tile in row) {
                                    Box(Modifier.size(220.dp, 240.dp)) {
                                        HomeTileFace(tile, apps[tile.ordinal].label, {}, null)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)) }
        val root = activity.window.decorView.findViewById<View>(android.R.id.content)
        val bitmap = root.drawToBitmap()
        val out = File("build/launcher-renders").apply { mkdirs() }
        File(out, "tiles.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        controller.pause().stop().destroy()
    }

    /** The launcher's text ignores a larger system font size (it overflowed the fixed layout). */
    @Test
    fun textKeepsItsDesignSize() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var inside = 0f
        controller.get().setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.3f)) {
                DesignFontScale { inside = LocalDensity.current.fontScale }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1f, inside, 0f)
        controller.pause().stop().destroy()
    }

    private fun render(
        name: String,
        overlay: LauncherOverlay,
        knob: Int = 0,
        large: Boolean = false,
        playing: Boolean = true,
        hidden: Set<String> = emptySet(),
        minWidth: Int = 1280,
        expanded: Boolean = false,
    ) {
        // Out of touch mode, as after a knob press, and with window focus, as on a real screen, so
        // knob (D-pad) focus can be taken and drawn.
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(knob == 0)
        try {
            renderIn(name, overlay, knob, large, playing, hidden, minWidth, expanded)
        } finally {
            // Touch mode is global to the instrumentation; put it back for the next test.
            instrumentation.setInTouchMode(true)
        }
    }

    private fun renderIn(name: String, overlay: LauncherOverlay, knob: Int, large: Boolean, playing: Boolean, hidden: Set<String>, minWidth: Int, expanded: Boolean) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().windowFocusChanged(true)
        val activity = controller.get()
        activity.setContent {
            // As in the car: the knob's first press arrives after the home screen is up.
            var knobRequests by remember { mutableIntStateOf(0) }
            if (knob > 0) LaunchedEffect(Unit) { delay(500); knobRequests = 1 }
            val density = LocalDensity.current
            BmwDspTheme {
              CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = if (large) 1.3f else 1f)) {
                LauncherHome(
                    engine = engine, powered = true, readout = { levels }, meterLevels = { levels },
                    apps = apps, slots = slots, carFunctions = CarFunction.entries,
                    overlay = overlay, onOverlayChange = {},
                    openingStage = null, animateTiles = false, actions = NoActions,
                    track = if (playing) Track("Blinding Lights", "The Weeknd", icon(0xFF8E2DE2.toInt()), playing = true, packageName = "test.Spotify",
                        durationMs = 200_000L, positionMs = 83_000L) else null,
                    lastPlayer = "test.Spotify",
                    nowPlayingAllowed = false,
                    knobFocusRequests = knobRequests,
                    look = LauncherCustomisation.Look(hidden = hidden),
                    dockExpanded = expanded,
                )
              }
            }
        }
        // Let enter animations and the power sweep finish.
        repeat(40) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
        }
        // The open dock's facts load off the main thread: give them time to land.
        if (expanded) repeat(100) {
            Thread.sleep(50)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
        }
        val root = activity.window.decorView.findViewById<View>(android.R.id.content)
        if (knob > 0) {
            // The first press came in above; now two knob turns move focus on.
            repeat(2) {
                activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT))
                activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DPAD_RIGHT))
                repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)) }
            }
        }
        val bitmap = root.drawToBitmap()
        val out = File("build/launcher-renders").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(bitmap.width >= minWidth && bitmap.height >= minWidth * 3 / 8)
        // Closed, so nothing from this screen (its window focus) carries into the next test.
        controller.pause().stop().destroy()
    }

    private fun icon(colour: Int) = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).also {
        Canvas(it).drawRoundRect(0f, 0f, 96f, 96f, 22f, 22f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colour })
    }.asImageBitmap()

    private object NoActions : LauncherActions {
        override fun togglePower() {}
        override fun hideTile(key: String) {}
        override fun showHiddenTiles() {}
        override fun openStage(stage: HomeStage) {}
        override fun openGlobal(stage: GlobalStage) {}
        override fun dspSettings() {}
        override fun more(bounds: Rect) {}
        override fun volumeStep(steps: Int) {}
        override fun toggleMute() {}
        override fun launchApp(app: AppEntry) {}
        override fun runCar(function: CarFunction) {}
        override fun assignSlot(index: Int, target: SlotTarget) {}
        override fun swapSlots(a: Int, b: Int) {}
        override fun appInfo(app: AppEntry) {}
        override fun androidSettings() {}
        override fun homeAppSettings() {}
        override fun homeFull() {}
        override fun pickIcon(key: String) {}
        override fun resetIcon(key: String) {}
        override fun setHidden(app: AppEntry, hidden: Boolean) {}
        override fun pickWallpaper() {}
        override fun resetWallpaper() {}
        override fun backUpLayout() {}
        override fun restoreLayout() {}
        override fun allowNowPlaying() {}
        override fun allowAppSwipe() {}
        override fun mediaPlayPause() {}
        override fun mediaPlay() {}
        override fun mediaNext() {}
        override fun mediaPrevious() {}
        override fun openTrackApp(track: Track) {}
    }
}
