package acr.browser.lightning.browser.tab

import acr.browser.lightning.AppTheme
import acr.browser.lightning.SDK_VERSION
import acr.browser.lightning.TestApplication
import acr.browser.lightning.compose.asColorScheme
import acr.browser.lightning.compose.styleRes
import android.view.ContextThemeWrapper
import android.webkit.WebView
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class, sdk = [SDK_VERSION])
class WebViewBackgroundTest {
    @Test
    fun `document clear color follows light dark and black internal page surfaces`() {
        for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK, AppTheme.BLACK)) {
            val context = ContextThemeWrapper(
                RuntimeEnvironment.getApplication(), theme.styleRes(false)
            )
            val view = WebView(context)
            try {
                repeat(3) {
                    view.applyThemeBackground()
                    assertEquals(theme.asColorScheme(false).surface.toArgb(), shadowOf(view).backgroundColor)
                }
            } finally {
                view.destroy()
            }
        }
    }
}
