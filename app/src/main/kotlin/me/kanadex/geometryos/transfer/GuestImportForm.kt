// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.ui.verse.LocalAppState
import io.a10vm.ui.vm.VmActions
import java.text.Collator
import kotlinx.coroutines.*

internal data class AppEntry(
    val source: ImportDraft.Source, val installed: Long, val updated: Long,
    val guestIcon: (() -> android.graphics.drawable.Drawable?)? = null,
)
internal enum class SourceOrder(val text: String) {
    Name("应用名称"), Package("包名"), Installed("安装时间"), Updated("更新时间")
}

// 进程内缓存应用清单：标签加载只做一次，重进选择页不再重新枚举。
internal object InstalledAppCatalog {
    @Volatile private var cached: List<AppEntry>? = null

    suspend fun load(context: Context): List<AppEntry> = cached ?: withContext(Dispatchers.IO) {
        installedSources(context).also { cached = it }
    }
}

@Suppress("DEPRECATION")
internal fun installedSources(context: Context): List<AppEntry> {
    val pm = context.packageManager
    return pm.getInstalledPackages(0).mapNotNull { info ->
        val app = info.applicationInfo ?: return@mapNotNull null
        if (info.packageName == context.packageName || app.flags and ApplicationInfo.FLAG_HAS_CODE == 0) return@mapNotNull null
        AppEntry(ImportDraft.Source(info.packageName, app.loadLabel(pm).toString()),
            info.firstInstallTime, info.lastUpdateTime)
    }
}

internal fun projectSources(rows: List<AppEntry>, query: String, order: SourceOrder, reverse: Boolean): List<AppEntry> {
    val collator = Collator.getInstance()
    val comparator = when (order) {
        SourceOrder.Name -> compareBy(collator) { row: AppEntry -> row.source.label }
        SourceOrder.Package -> compareBy { row: AppEntry -> row.source.key }
        SourceOrder.Installed -> compareBy { row: AppEntry -> row.installed }
        SourceOrder.Updated -> compareBy { row: AppEntry -> row.updated }
    }.thenBy { it.source.key }
    val words = query.split(Regex("\\s+")).filter(String::isNotBlank)
    return rows.filter { row -> words.all { row.source.label.contains(it, true) || row.source.key.contains(it, true) } }
        .sortedWith(if (reverse) comparator.reversed() else comparator)
}

internal class GuestImportForm(private val drafts: GuestImportDrafts, private val scope: CoroutineScope) {
    var draft by mutableStateOf(ImportDraft())
        private set
    var busy by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var submitted by mutableStateOf(false)
        private set

    init { execute { draft = drafts.load() } }

    fun select(category: ImportDraft.Category, rows: List<ImportDraft.Source>) {
        if (!busy) execute { persist(draft.selecting(category, rows)) }
    }

    fun documents(category: ImportDraft.Category, uris: List<Uri>) {
        if (!busy && uris.isNotEmpty()) execute { persist(draft.selecting(category, drafts.documents(category, uris))) }
    }

    fun clear() { if (!busy) execute { persist(ImportDraft()) } }

    /** 从选择页返回时重读草稿：选择是在另一个页面写盘的，本页实例不会自动看到。 */
    fun reload() { scope.launch { reloadNow() } }

    suspend fun reloadNow() {
        if (busy) return
        draft = withContext(Dispatchers.IO) { drafts.load() }
    }

    fun submit() {
        if (!busy && !draft.isEmpty) execute {
            drafts.submit(draft)
            draft = ImportDraft()
            submitted = true
        }
    }

    private suspend fun persist(value: ImportDraft) {
        drafts.save(value)
        draft = value
    }

    private fun execute(block: suspend () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try { block() }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { error = failure.message ?: "导入操作失败" }
            finally { busy = false }
        }
    }
}

internal val importCategories = listOf(
    ImportDraft.Category.Application to "选择本机已安装应用",
    ImportDraft.Category.Package to "选择 APK 文件并安装",
    ImportDraft.Category.File to "选择文件导入 Download",
)

internal fun ImportDraft.selectionSummary(category: ImportDraft.Category): String {
    val selected = sources(category)
    if (selected.isEmpty()) return "未选择"
    if (selected.size == 1) return "已选择 " + selected.first().label
    val unit = when (category) {
        ImportDraft.Category.Application -> "应用"
        ImportDraft.Category.Package -> "APK 文件"
        ImportDraft.Category.File -> "文件"
    }
    return "已选择 " + selected.first().label + " 等" + selected.size + "个" + unit
}

@Composable
internal fun GuestImportScreen(id: String, miuix: Boolean, blur: Boolean, done: () -> Unit, pickApps: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val form = remember(id, context, scope) { GuestImportForm(GuestImportDrafts(context, id), scope) }
    val runtimes by LocalAppState.current.runtimes.collectAsStateWithLifecycle()
    val enabled = !form.busy && runtimes[id]?.let(VmActions::canImport) == true
    val apk = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        form.documents(ImportDraft.Category.Package, it)
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        form.documents(ImportDraft.Category.File, it)
    }
    val pick: (ImportDraft.Category) -> Unit = { category ->
        when (category) {
            ImportDraft.Category.Application -> pickApps()
            ImportDraft.Category.Package -> apk.launch(arrayOf("application/vnd.android.package-archive"))
            ImportDraft.Category.File -> files.launch(arrayOf("*/*"))
        }
    }
    LaunchedEffect(form.submitted) { if (form.submitted) done() }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        form.reload()
        onPauseOrDispose {}
    }
    if (miuix) MiuixGuestImportForm(blur, form, enabled, pick, done)
    else MaterialGuestImportForm(blur, form, enabled, pick, done)
}
