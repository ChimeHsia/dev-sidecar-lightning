package acr.browser.lightning.download

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID

/** Validates task metadata; aria2 owns transfer scheduling, resume and integrity checking. */
internal data class DownloadRequest(
    val sources: List<String>,
    val name: String = "",
    val checksum: String = "",
    val connections: Int = 8,
    val cookie: String = "",
    val userAgent: String = "",
    val id: String = UUID.randomUUID().toString(),
) {
    fun validate(): DownloadRequest {
        require(sources.isNotEmpty() && sources.size <= 16) { "请输入 1–16 个下载地址" }
        require(connections in 1..16) { "连接数必须为 1–16" }
        require(id.matches(Regex("[A-Za-z0-9-]{1,64}")))
        require(name.length <= 180 && name.none { it == '/' || it == '\\' || it.isISOControl() } &&
            name !in listOf(".", "..")) { "文件名不能包含路径或控制字符" }
        require(listOf(cookie, userAgent).all { value -> value.length <= 16384 && value.none { it.isISOControl() } })
        sources.forEach { source ->
            require(source.length <= 16384 && source.none { it.isISOControl() })
            val uri = URI(source)
            require(uri.scheme?.lowercase() in listOf("http", "https", "magnet")) { "支持 HTTP、HTTPS 和磁力链接" }
            if (uri.scheme.equals("magnet", true)) {
                require(sources.size == 1 && source.contains("xt=urn:btih:", true)) { "请使用 BitTorrent v1/混合磁力链接" }
            } else {
                require(!uri.host.isNullOrBlank() && uri.rawUserInfo == null) { "下载地址无效或包含嵌入式密码" }
            }
        }
        require(cookie.isEmpty() || sources.size == 1) { "带登录信息的任务只能使用原站单源" }
        require(checksum.isEmpty() || checksum.matches(Regex("sha-256=[0-9a-fA-F]{64}"))) { "校验值应为 SHA-256 的 64 位十六进制" }
        require(sources.size == 1 || checksum.isNotEmpty()) { "多镜像任务需要 SHA-256，确保镜像内容一致" }
        return this
    }

    fun json(): String = JSONObject().put("sources", JSONArray(sources)).put("name", name)
        .put("checksum", checksum).put("connections", connections).put("cookie", cookie)
        .put("userAgent", userAgent).put("id", id).toString()

    companion object {
        fun parse(text: String): DownloadRequest {
            val obj = JSONObject(text)
            val urls = obj.getJSONArray("sources")
            return DownloadRequest((0 until urls.length()).map { urls.getString(it) },
                obj.optString("name"), obj.optString("checksum"), obj.optInt("connections", 8),
                obj.optString("cookie"), obj.optString("userAgent"), obj.getString("id")).validate()
        }
    }
}
