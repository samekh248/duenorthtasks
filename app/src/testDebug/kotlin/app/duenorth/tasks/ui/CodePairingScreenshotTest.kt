package app.duenorth.tasks.ui

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import app.duenorth.tasks.design.theme.Accent
import app.duenorth.tasks.design.theme.MetroTheme
import app.duenorth.tasks.settings.ThemeMode
import app.duenorth.tasks.settings.ThemeSettings
import app.duenorth.tasks.share.Answer
import app.duenorth.tasks.share.CodeState
import app.duenorth.tasks.share.ScanState
import app.duenorth.tasks.share.TapResult
import app.duenorth.tasks.share.TileFace
import app.duenorth.tasks.ui.settings.SettingsContent
import app.duenorth.tasks.ui.share.CodeSharePage
import app.duenorth.tasks.ui.share.PairGroup
import app.duenorth.tasks.ui.share.PairedPhone
import app.duenorth.tasks.ui.share.PairedPhonesPage
import app.duenorth.tasks.ui.share.PairedPhonesState
import app.duenorth.tasks.ui.share.ScanPage
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 013's pages, light and dark, for review (CI uploads them). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class CodePairingScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val code = "DNPAIR1:" + "Qk9PVF9TVFJBUF9QVUJMSUNfS0VZX0ZPUl9EVUVfTk9SVEhfUEFJUklOR19ERU1PX1NIT1dO" +
        "X09OX1NDUkVFTl8xMjM0NTY3ODkwYWJjZGVm@192.168.1.20:41234"
    private val tiles = listOf(TileFace.FERN, TileFace.COMET, TileFace.HARBOR, TileFace.DUSK)
    private val now = 1_800_000_000_000L

    @Test fun showLight() = snap("1_show_code", false) { CodeSharePage(CodeState.Showing(code), "groceries") }

    @Test fun showDark() = snap("1_show_code", true) { CodeSharePage(CodeState.Showing(code), "groceries") }

    @Test fun meetLight() = snap("2_scanned", false) { CodeSharePage(CodeState.Meeting("Alex", tiles), "groceries") }

    @Test fun meetDark() = snap("2_scanned", true) { CodeSharePage(CodeState.Meeting("Alex", tiles), "groceries") }

    @Test fun doneLight() = snap("3_added", false) {
        CodeSharePage(CodeState.Done(TapResult.Shared("Alex", Answer.SYNC)), "groceries")
    }

    @Test fun doneDark() = snap("3_added", true) {
        CodeSharePage(CodeState.Done(TapResult.Shared("Alex", Answer.SYNC)), "groceries")
    }

    @Test fun noWifiLight() = snap("4_no_wifi", false) { CodeSharePage(CodeState.NoWifi, "groceries") }

    @Test fun noWifiDark() = snap("4_no_wifi", true) { CodeSharePage(CodeState.NoWifi, "groceries") }

    @Test fun scanLight() = snap("5_scan_connecting", false) { ScanPage(ScanState.Connecting) }

    @Test fun scanDark() = snap("5_scan_connecting", true) { ScanPage(ScanState.Connecting) }

    @Test fun wrongLight() = snap("6_scan_wrong_phone", false) { ScanPage(ScanState.WrongPhone) }

    @Test fun wrongDark() = snap("6_scan_wrong_phone", true) { ScanPage(ScanState.WrongPhone) }

    @Test fun pairedLight() = snap("7_paired_phones", false) { PairedPhonesPage(paired, now = now) }

    @Test fun pairedDark() = snap("7_paired_phones", true) { PairedPhonesPage(paired, now = now) }

    @Test fun settingsLight() = snap("8_settings_link", false) { settings() }

    @Test fun settingsDark() = snap("8_settings_link", true) { settings() }

    private val paired = PairedPhonesState(
        phones = listOf(
            PairedPhone("a", "Alex", listOf("groceries", "chores"), listOf("groceries", "chores"), now - 4 * 60_000),
            PairedPhone("j", "Jo", listOf("launch plan"), emptyList(), now - 3 * 3_600_000),
            PairedPhone("s", "Sam", listOf("groceries"), listOf("groceries"), null)
        ),
        groups = listOf(
            PairGroup("1", "chores", listOf("you", "Alex")),
            PairGroup("2", "groceries", listOf("you", "Alex", "Sam")),
            PairGroup("3", "launch plan", listOf("you", "Jo", "Priya"))
        )
    )

    @Composable
    private fun settings() = SettingsContent(
        ThemeSettings(ThemeMode.SYSTEM, Accent.Magenta),
        onMode = {},
        onAccent = {},
        onOpenPairedPhones = {},
        initialPage = 1
    )

    private fun snap(name: String, dark: Boolean, content: @Composable () -> Unit) {
        compose.setContent {
            MetroTheme(darkTheme = dark, accent = Accent.Magenta) {
                Box(Modifier.fillMaxSize().background(MetroTheme.colors.background)) { content() }
            }
        }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(
            "build/outputs/roborazzi/code-pairing/${name}_${if (dark) "dark" else "light"}.png"
        )
    }
}
