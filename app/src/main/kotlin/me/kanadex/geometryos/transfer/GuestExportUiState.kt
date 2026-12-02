// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class GuestExportUiState(context: Context, private val vmId: String) {
    private val app = context.applicationContext
    private val preferences by lazy { app.getSharedPreferences("guest-export-ui", Context.MODE_PRIVATE) }

    data class Expansion(val apps: Boolean = true, val files: Boolean = true)

    suspend fun load(): Expansion = withContext(Dispatchers.IO) { read() }

    suspend fun setApps(value: Boolean) = withContext(Dispatchers.IO) {
        write(read().copy(apps = value))
    }

    suspend fun setFiles(value: Boolean) = withContext(Dispatchers.IO) {
        write(read().copy(files = value))
    }

    private fun read(): Expansion {
        val data = preferences.getString(vmId, null)?.let { JSONObject(it) } ?: return Expansion()
        return Expansion(data.optBoolean("apps", true), data.optBoolean("files", true))
    }

    private fun write(value: Expansion) {
        val data = JSONObject().put("apps", value.apps).put("files", value.files)
        check(preferences.edit().putString(vmId, data.toString()).commit()) { "无法保存导出列表折叠状态" }
    }
}
