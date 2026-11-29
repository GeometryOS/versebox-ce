package io.a10vm.runtime

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import org.json.JSONArray

internal class GuestFileImport(private val context: Context) {
    fun importFiles(
        uris: JSONArray,
        session: NativeGraphicsSession,
        deviceName: String,
        event: (String, String) -> Unit,
    ): String {
        // 这台虚拟机自己的客体下载目录，不能写死成旧版 Android 10 的 guest-runtime/。
        val directory = File(session.guestRoot(), "storage/emulated/0/Download")
        check(directory.mkdirs() || directory.isDirectory) { "客体下载目录创建失败" }
        val imported = mutableListOf<String>()
        for (index in 0 until uris.length()) {
            val uri = Uri.parse(uris.getString(index))
            var name = "import-${System.currentTimeMillis()}-$index"
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) name = cursor.getString(0) ?: name
            }
            name = name.map { if (it == '/' || it == '\\' || it.code < 32) '_' else it }
                .joinToString("").take(180).ifBlank { "import-$index" }
            var target = File(directory, name)
            var suffix = 1
            while (target.exists()) target = File(directory, "${suffix++}-$name")
            val item = "文件 ${index + 1}/${uris.length()}"
            event("copy_started", item)
            val temporary = File.createTempFile(".import-", ".part", directory)
            try {
                val bytes = context.contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "读取文件失败：$name" }
                    temporary.outputStream().use { output -> input.copyTo(output) }
                }
                check(temporary.renameTo(target)) { "保存客体文件失败：$name" }
                event("saved", "$item，$bytes 字节")
                val guest = "/storage/emulated/0/Download/${target.name}"
                event("media_scan_started", item)
                session.scanMedia(guest)
                event("media_scan_completed", item)
                imported += target.name
            } finally { temporary.delete() }
        }
        return "已导入 $deviceName（${session.rom.name}）的下载目录，" +
            "图片和视频可在图库中查看：\n${imported.joinToString("\n")}"
    }
}
