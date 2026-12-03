package acr.browser.lightning.download

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.*
import acr.browser.lightning.ThemableActivity
import acr.browser.lightning.compose.asColorScheme
import acr.browser.lightning.compose.styleRes
import acr.browser.lightning.di.injector
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.flow.filterNotNull
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Small native UI; all transfer and integrity logic remains in aria2. */
class FastDownloadsActivity : ThemableActivity() {
    private lateinit var rows: LinearLayout
    private lateinit var message: TextView
    private var exportFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        injector.settingsComponentBuilder()
            .incognitoMode(false)
            .activity(this)
            .build()
            .inject(this)
        val systemDark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        appThemeStateFlow.value?.let { setTheme(it.styleRes(systemDark)) }
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 48, 24, 24)
        }
        layout.addView(TextView(this).apply {
            text = "高速下载 · aria2"; textSize = 24f
            setCompoundDrawablesWithIntrinsicBounds(acr.browser.lightning.R.drawable.ic_download, 0, 0, 0)
            compoundDrawablePadding = 12
        })
        layout.addView(TextView(this).apply {
            text = "多连接 / 多镜像 / 磁力 / torrent / Metalink\n分片哈希可修复损坏片；普通链接只支持断点续传与整文件校验。BT 下载期间会上传，完成即停止做种。"
            textSize = 13f
        })
        layout.addView(Button(this).apply { text = "添加下载"; setOnClickListener { addDialog("") } })
        layout.addView(Button(this).apply { text = "导入 torrent / Metalink"; setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*"), 45)
        } })
        message = TextView(this)
        layout.addView(message)
        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        layout.addView(ScrollView(this).apply { addView(rows) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(layout)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(layout) { view, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            view.setPadding(24 + bars.left, 16 + bars.top, 24 + bars.right, 16 + bars.bottom)
            insets
        }
        lifecycleScope.launch {
            appThemeStateFlow.filterNotNull().collect { theme ->
                val colors = theme.asColorScheme(systemDark)
                layout.setBackgroundColor(colors.background.toArgb())
                fun recolor(view: android.view.View) {
                    if (view is TextView) view.setTextColor(colors.onSurface.toArgb())
                    if (view is android.view.ViewGroup) for (i in 0 until view.childCount) recolor(view.getChildAt(i))
                }
                recolor(layout)
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 46)
        }
        lifecycleScope.launch {
            FastDownloadService.snapshots.collect { snapshot ->
                message.text = snapshot.message.ifBlank { if (snapshot.running) "下载文件保留在应用下载目录；卸载前请导出" else "已暂停后台服务；继续任务时会自动启动" }
                render(snapshot.tasks)
            }
        }
        runCatching { FastDownloadService.start(this) }.onFailure { message.text = it.message }
        val source = intent.getStringExtra("url") ?: intent.dataString
        if (source != null) addDialog(source)
    }

    private fun addDialog(source: String) {
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 8, 32, 8) }
        fun field(hintText: String, value: String = "") = EditText(this).apply {
            hint = hintText; setText(value); form.addView(this)
        }
        val urls = field("下载地址，每行一个同文件镜像；或单个磁力 / torrent / Metalink URL", source)
        urls.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        val name = field("文件名（可选）")
        val hash = field("SHA-256（多镜像必填；不是分片校验值）")
        val connections = field("并行连接数 1–16", "8").apply { inputType = InputType.TYPE_CLASS_NUMBER }
        val dialog = AlertDialog.Builder(this).setTitle("添加高速下载").setView(form)
            .setNegativeButton("取消", null).setPositiveButton("下载", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                runCatching {
                    val request = DownloadRequest(urls.text.toString().lines().map(String::trim).filter(String::isNotEmpty),
                        name.text.toString().trim(), hash.text.toString().trim().let { if (it.isEmpty()) "" else "sha-256=$it" },
                        connections.text.toString().toIntOrNull() ?: 8)
                    FastDownloadService.enqueue(this, request)
                    dialog.dismiss()
                }.onFailure { Toast.makeText(this, it.message, Toast.LENGTH_LONG).show() }
            }
        }
        dialog.show()
    }

    private fun render(tasks: List<String>) {
        rows.removeAllViews()
        tasks.asReversed().forEach { encoded ->
            val task = JSONObject(encoded)
            val gid = task.getString("gid")
            val status = task.optString("status")
            val files = task.optJSONArray("files")
            val first = files?.optJSONObject(0)?.optString("path").orEmpty()
            val total = task.optString("totalLength").toLongOrNull() ?: 0
            val done = task.optString("completedLength").toLongOrNull() ?: 0
            val speed = task.optString("downloadSpeed").toLongOrNull() ?: 0
            val caption = mapOf("active" to "下载中", "waiting" to "等待", "paused" to "已暂停",
                "complete" to "完成", "error" to "失败", "removed" to "已取消")[status] ?: status
            val label = task.optJSONObject("bittorrent")?.optJSONObject("info")?.optString("name")
                ?.takeIf { it.isNotBlank() } ?: File(first).name.ifBlank { gid }
            rows.addView(TextView(this).apply {
                text = "$label\n$caption · ${size(done)} / ${if (total > 0) size(total) else "未知大小"} · ${size(speed)}/s" +
                    if (status == "error") "\n${task.optString("errorMessage")}" else ""
                textSize = 16f; setPadding(0, 24, 0, 0)
            })
            rows.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000; progress = if (total > 0) (done.toDouble() / total * 1000).toInt() else 0
            })
            val actions = LinearLayout(this)
            fun button(title: String, action: () -> Unit) {
                actions.addView(Button(this).apply { text = title; setOnClickListener {
                    runCatching(action).onFailure { Toast.makeText(this@FastDownloadsActivity, it.message, Toast.LENGTH_LONG).show() }
                } }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            when (status) {
                "active", "waiting" -> button("暂停") { FastDownloadService.control(this, gid, "pause") }
                "paused" -> button("继续") { FastDownloadService.control(this, gid, "unpause") }
                "error", "removed" -> button("重试/校验") { FastDownloadService.control(this, gid, "retry") }
            }
            if (status in setOf("active", "waiting", "paused")) button("取消") { FastDownloadService.control(this, gid, "remove") }
            if (status == "complete" && files != null) {
                button("校验修复") { FastDownloadService.control(this, gid, "retry") }
                button("文件") {
                    val paths = (0 until files.length()).map { files.getJSONObject(it).getString("path") }
                    AlertDialog.Builder(this).setTitle("打开或导出文件")
                        .setItems(paths.map { File(it).name }.toTypedArray()) { _, index -> fileActions(File(paths[index])) }.show()
                }
            }
            rows.addView(actions)
        }
    }

    private fun fileActions(file: File) {
        require(file.isFile) { "文件不存在" }
        val root = File(getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: filesDir, "fast-downloads").canonicalFile
        require(file.canonicalPath.startsWith(root.path + File.separator))
        AlertDialog.Builder(this).setTitle(file.name).setItems(arrayOf("打开", "分享", "导出到…")) { _, which ->
            runCatching {
                when (which) {
                    2 -> {
                        exportFile = file
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, file.name), 44)
                    }
                    else -> {
                        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                        val type = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
                        val intent = if (which == 0) Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                        else Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
                        startActivity(Intent.createChooser(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), file.name))
                    }
                }
            }.onFailure { Toast.makeText(this, it.message, Toast.LENGTH_LONG).show() }
        }.show()
    }

    @Deprecated("Android activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 45 && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            lifecycleScope.launch {
                runCatching {
                    val imported = withContext(Dispatchers.IO) {
                        val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                val count = stream.read(buffer)
                                if (count < 0) break
                                require(output.size() + count <= 2 * 1024 * 1024) { "元数据文件不能超过 2 MiB" }
                                output.write(buffer, 0, count)
                            }
                            output.toByteArray()
                        } ?: error("无法读取文件")
                        require(bytes.isNotEmpty()) { "元数据为空" }
                        val torrent = bytes[0] == 'd'.code.toByte()
                        val prefix = bytes.take(256).toByteArray().toString(Charsets.UTF_8)
                        require(torrent || prefix.contains("<")) { "请选择 torrent 或 Metalink 文件" }
                        val dir = File(filesDir, "aria2/imports").apply { mkdirs() }
                        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                            .joinToString("") { "%02x".format(it) }
                        File(dir, digest + if (torrent) ".torrent" else ".meta4")
                            .apply { writeBytes(bytes) }
                    }
                    FastDownloadService.importMetadata(this@FastDownloadsActivity, imported.name)
                }.onFailure { Toast.makeText(this@FastDownloadsActivity, it.message, Toast.LENGTH_LONG).show() }
            }
            return
        }
        if (requestCode != 44 || resultCode != Activity.RESULT_OK) return
        val source = exportFile ?: return
        val uri = data?.data ?: return
        lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) {
                contentResolver.openOutputStream(uri)?.use { output -> source.inputStream().use { it.copyTo(output) } }
                    ?: error("无法写入目标文件")
            } }.onSuccess { Toast.makeText(this@FastDownloadsActivity, "导出完成", Toast.LENGTH_SHORT).show() }
                .onFailure { Toast.makeText(this@FastDownloadsActivity, it.message, Toast.LENGTH_LONG).show() }
        }
    }

    private fun size(bytes: Long) = android.text.format.Formatter.formatShortFileSize(this, bytes)
}
