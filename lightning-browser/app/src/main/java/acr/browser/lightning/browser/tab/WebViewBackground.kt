package acr.browser.lightning.browser.tab

import android.util.TypedValue
import android.webkit.WebView

/** Chromium uses this color while clearing between documents, before CSS can paint. */
internal fun WebView.applyThemeBackground() {
    val background = TypedValue()
    context.theme.resolveAttribute(android.R.attr.colorBackground, background, true)
    setBackgroundColor(background.data)
}
