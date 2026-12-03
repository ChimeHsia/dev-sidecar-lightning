package acr.browser.lightning.download

import org.junit.Assert.*
import org.junit.Test

class DownloadRequestTest {
    @Test fun mirrorsNeedIdentityAndCannotReceiveBrowserCookies() {
        val mirrors = listOf("https://one.example/file", "https://two.example/file")
        assertThrows(IllegalArgumentException::class.java) { DownloadRequest(mirrors).validate() }
        val request = DownloadRequest(mirrors, checksum = "sha-256=" + "a".repeat(64))
        assertEquals(request, request.validate())
        assertThrows(IllegalArgumentException::class.java) { request.copy(cookie = "session=test").validate() }
    }

    @Test fun rejectsPathsHeadersUnsupportedSchemesAndUnboundedConnections() {
        val base = DownloadRequest(listOf("https://example.com/file"))
        for (name in listOf("../file", "dir\\file", ".", "..", "bad\nname")) {
            assertThrows(IllegalArgumentException::class.java) { base.copy(name = name).validate() }
        }
        assertThrows(IllegalArgumentException::class.java) { base.copy(cookie = "a=b\r\nInjected: yes").validate() }
        assertThrows(IllegalArgumentException::class.java) { base.copy(sources = listOf("file:///etc/passwd")).validate() }
        assertThrows(IllegalArgumentException::class.java) { base.copy(connections = 17).validate() }
        assertThrows(IllegalArgumentException::class.java) { base.copy(id = "../../outside").validate() }
    }

    @Test fun magnetMustBeSingleV1OrHybridTask() {
        val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40)
        DownloadRequest(listOf(magnet)).validate()
        assertThrows(IllegalArgumentException::class.java) {
            DownloadRequest(listOf(magnet, "https://example.com/file"), checksum = "sha-256=" + "a".repeat(64)).validate()
        }
        assertThrows(IllegalArgumentException::class.java) { DownloadRequest(listOf("magnet:?xt=urn:btmh:1234")).validate() }
    }
}
