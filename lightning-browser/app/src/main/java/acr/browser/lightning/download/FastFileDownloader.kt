package acr.browser.lightning.download

import android.app.Application
import android.content.Intent
import android.webkit.CookieManager
import android.webkit.URLUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

class FastFileDownloader @Inject constructor(private val application: Application) : FileDownloader {
    override suspend fun download(pendingDownload: PendingDownload) = withContext(Dispatchers.Main) {
        val url = pendingDownload.url
        val cookie = if (url.startsWith("http")) CookieManager.getInstance().getCookie(url).orEmpty() else ""
        val name = if (url.startsWith("magnet:", true)) "" else URLUtil.guessFileName(
            url, pendingDownload.contentDisposition, pendingDownload.mimeType)
            .replace(Regex("[/\\\\\\p{Cntrl}]"), "_").take(180)
        val request = DownloadRequest(listOf(url), name, cookie = cookie, userAgent = pendingDownload.userAgent.orEmpty())
        FastDownloadService.enqueue(application, request)
        application.startActivity(Intent(application, FastDownloadsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Unit
    }
}
