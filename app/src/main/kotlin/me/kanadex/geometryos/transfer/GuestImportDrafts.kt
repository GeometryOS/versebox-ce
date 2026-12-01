// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import io.a10vm.runtime.VmService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

// Stores selections by instance and category, and acquires durable grants for SAF sources.
internal class GuestImportDrafts(context: Context, private val vmId: String) {
    private val app = context.applicationContext
    private val preferences by lazy { app.getSharedPreferences("guest-import-drafts", Context.MODE_PRIVATE) }

    suspend fun load(): ImportDraft = withContext(Dispatchers.IO) {
        val data = JSONObject(preferences.getString(vmId, null) ?: return@withContext ImportDraft())
        ImportDraft.Category.entries.fold(ImportDraft()) { draft, category ->
            val array = data.optJSONArray(category.name) ?: return@fold draft
            draft.selecting(category, List(array.length()) { index ->
                val row = array.getJSONObject(index)
                ImportDraft.Source(row.getString("key"), row.getString("label"))
            })
        }
    }

    suspend fun save(draft: ImportDraft) = withContext(Dispatchers.IO) {
        val data = JSONObject()
        for (category in ImportDraft.Category.entries) {
            val items = JSONArray()
            for (row in draft.sources(category)) items.put(JSONObject().put("key", row.key).put("label", row.label))
            data.put(category.name, items)
        }
        check(preferences.edit().putString(vmId, data.toString()).commit()) { "无法保存待导入内容" }
    }

    suspend fun documents(uris: List<Uri>): List<ImportDraft.Source> = withContext(Dispatchers.IO) {
        uris.distinct().map { uri ->
            val resolver = app.contentResolver
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val label = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "文件"
            ImportDraft.Source(uri.toString(), label)
        }
    }

    suspend fun submit(draft: ImportDraft) {
        VmService.importDraft(vmId, draft)
        save(ImportDraft())
    }
}
