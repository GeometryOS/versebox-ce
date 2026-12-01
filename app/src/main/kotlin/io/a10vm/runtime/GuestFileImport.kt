package io.a10vm.runtime

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import me.kanadex.geometryos.transfer.GuestDownloadTransfer
import me.kanadex.geometryos.transfer.GuestDownloadTransfer.Phase
import org.json.JSONArray

internal class GuestFileImport(private val context: Context) {
    fun importFiles(
        uris: JSONArray,
        session: NativeGraphicsSession,
        deviceName: String,
        event: (String, String) -> Unit,
    ): String {
        val resolver = context.contentResolver
        val sources = (0 until uris.length()).map { index ->
            val uri = Uri.parse(uris.getString(index))
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: "import-" + (index + 1)
            val mime = resolver.getType(uri).orEmpty()
            GuestDownloadTransfer.Source(name, mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")) {
                checkNotNull(resolver.openInputStream(uri)) { "读取文件失败：$name" }
            }
        }
        val result = GuestDownloadTransfer(session.guestRoot().toPath()).copy(
            sources, session::scanMedia,
            checkCancelled = { if (Thread.currentThread().isInterrupted) throw InterruptedException() },
        ) { step ->
            val item = "文件 " + step.number + "/" + step.total + "：" + step.name
            val message = when (step.phase) {
                Phase.SAVED -> "$item，" + step.bytes + " 字节"
                Phase.SCAN_FAILED -> "$item，客体媒体扫描失败：" + (step.failure?.message ?: "未返回原因")
                else -> item
            }
            event(step.phase.name.lowercase(java.util.Locale.ROOT), message)
        }
        val missed = result.count { it.mediaIndexed == false }
        val note = if (missed > 0) "\n有 $missed 个媒体文件未能加入客体媒体库，可在 Download 中打开。" else ""
        return "已导入 " + result.size + " 个文件到 $deviceName 的下载目录。" + note
    }
}
