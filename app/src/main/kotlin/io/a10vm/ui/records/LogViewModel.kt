// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.records

import android.content.Context
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import io.a10vm.records.RecordArchive
import io.a10vm.records.RecordCollector
import io.a10vm.records.RecordStatus
import me.kanadex.geometryos.audit.LogChannel
import me.kanadex.geometryos.audit.android.AuditBootstrap
import java.io.RandomAccessFile
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import io.a10vm.records.RecordExporter
import io.a10vm.records.RecordStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 日志原文页的视图状态。 */
data class LogState(
    val text: String = "正在读取…",
    val lines: List<String> = emptyList(),
    val live: Boolean = false,
    val canShare: Boolean = false,
    val message: String? = null,
)

/**
 * 日志原文页的逻辑：读归档文本（有 256 KB 截断）、打包分享。
 * 页面只负责展示 [LogState] 并把「分享」转成 [share]。
 */
class LogViewModel(
    private val context: Context,
    private val recordId: Long,
    private val path: String,
    private val scope: CoroutineScope,
) {
    private val store = RecordStore.get(context)
    private val _state = MutableStateFlow(LogState())
    val state: StateFlow<LogState> = _state.asStateFlow()

    init {
        val channel = LogChannel.entries.firstOrNull { path == "buffers/" + it.fileName }
        when {
            path == "key/operation.log" -> observeOperation()
            channel != null -> observeBuffer(channel)
            else -> load()
        }
    }

    private class BufferStep(val state: LogState, val cursor: Long, val done: Boolean)

    /**
     * 缓冲的实时预览：运行中从环形缓冲按游标增量读，结束后切到归档文件整份读。
     *
     * 切源时游标作废：归档文件是另一份内容，继续用旧偏移会读到中间或者读空。
     */
    private fun observeBuffer(channel: LogChannel) {
        scope.launch {
            var cursor = 0L
            var done = false
            val buffers = AuditBootstrap.logBuffers(context)
            merge(store.changes, buffers.changes.filter { it.channel == channel })
                .onStart { emit(0L) }
                .collect {
                    if (done) return@collect
                    val step = withContext(Dispatchers.IO) { bufferStep(_state.value, channel, cursor) }
                    cursor = step.cursor
                    done = step.done
                    _state.value = step.state
                }
        }
    }

    private fun bufferStep(shown: LogState, channel: LogChannel, cursor: Long): BufferStep {
        val record = store.find(recordId)
            ?: return BufferStep(LogState(text = "记录不存在"), cursor, true)
        if (record.status != RecordStatus.RUNNING) {
            val text = runCatching { RecordArchive.readText(context, record, path) }
                .getOrElse { "读取失败：" + it.message }
            return BufferStep(
                LogState(text = text, canShare = RecordArchive.hasArchive(context, record)),
                cursor,
                true,
            )
        }
        val chunk = runCatching { AuditBootstrap.logBuffers(context).follow(record.vmId, channel, cursor) }
            .getOrElse { return BufferStep(shown.copy(message = "读取失败：" + it.message), cursor, false) }
        val lines = if (chunk.text.endsWith("\n")) chunk.text.dropLast(1).lines() else chunk.text.lines()
        val notice = if (chunk.droppedBytes > 0L) {
            listOf("…（缓冲已淘汰 " + chunk.droppedBytes + " 字节，以下从保留区开头开始）")
        } else {
            emptyList()
        }
        return BufferStep(
            shown.copy(
                text = "",
                lines = shown.lines + notice + lines,
                live = true,
                canShare = RecordArchive.hasArchive(context, record),
                message = null,
            ),
            chunk.cursor,
            false,
        )
    }

    /** 读归档文本是 IO（最多 256 KB），不能占组合线程。 */
    private fun load() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val record = runCatching { store.find(recordId) }.getOrNull()
                    ?: return@withContext LogState(text = "记录不存在", canShare = false)
                val text = runCatching { RecordArchive.readText(context, record, path) }
                    .getOrElse { "读取失败：${it.message}" }
                LogState(text = text, canShare = RecordArchive.hasArchive(context, record))
            }
            _state.value = loaded
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeOperation() {
        scope.launch {
            var offset = 0L
            var finished = false
            var current: java.io.File? = null
            merge(store.changes, RecordCollector.operationChanges.filter { it == recordId })
                .onStart { emit(0L) }
                .collect {
                    if (finished) return@collect
                    val shown = _state.value
                    val loaded = withContext(Dispatchers.IO) {
                        val record = store.find(recordId) ?: return@withContext LogState(text = "记录不存在")
                        val live = record.status == RecordStatus.RUNNING
                        val archive = RecordArchive.hasArchive(context, record)
                        val source = RecordArchive.operationLog(context, record)
                            ?: return@withContext shown.copy(live = live, canShare = archive)
                        // 归档落盘后数据源从 .live 换成归档文件，文件也会因为取尾变短。
                        // 偏移不跟着重置就会落在新文件之外，末批日志永远读不出来。
                        val restart = current?.absolutePath != source.absolutePath || source.length() < offset
                        if (restart) {
                            current = source
                            offset = 0L
                        }
                        val batch = runCatching {
                            RandomAccessFile(source, "r").use { input ->
                                input.seek(offset)
                                val bytes = ByteArray((input.length() - offset).coerceIn(0L, MAX_READ_BYTES).toInt())
                                input.readFully(bytes)
                                val end = bytes.lastIndexOf(10.toByte()) + 1
                                if (end == 0) emptyList() else {
                                    offset += end
                                    String(bytes, 0, end, Charsets.UTF_8).dropLast(1).split('\n')
                                }
                            }
                        }.getOrElse { return@withContext shown.copy(message = "读取失败：" + it.message) }
                        finished = !live
                        shown.copy(
                            text = "",
                            lines = if (restart) batch else shown.lines + batch,
                            live = live,
                            canShare = archive,
                            message = null,
                        )
                    }
                    _state.value = loaded
                }
        }
    }

    private companion object {
        const val MAX_READ_BYTES = 2L * 1024 * 1024
    }

    fun share() {
        scope.launch {
            val message = withContext(Dispatchers.IO) {
                val record = runCatching { store.find(recordId) }.getOrNull() ?: return@withContext null
                if (!RecordArchive.hasArchive(context, record)) {
                    return@withContext "这条记录还没有归档日志，无法分享"
                }
                val prepared = RecordExporter.prepare(context, record)
                    ?: return@withContext "打包失败"
                runCatching {
                    RecordExporter.sharePrepared(context, prepared, "VerseBox 运行记录")
                }.fold(onSuccess = { null }, onFailure = { "无法打开分享面板" })
            }
            message?.let { _state.update { state -> state.copy(message = it) } }
        }
    }
}

@Composable
fun FollowLogBottom(state: LazyListState, lineCount: Int) {
    val previousCount = androidx.compose.runtime.remember(state) { intArrayOf(0) }
    val previousLayout = state.layoutInfo
    val follow = previousCount[0] > 0 && !state.isScrollInProgress &&
        previousLayout.totalItemsCount == previousCount[0] && !state.canScrollForward
    androidx.compose.runtime.SideEffect { previousCount[0] = lineCount }
    LaunchedEffect(lineCount) {
        if (follow && lineCount > 0 && !state.isScrollInProgress) state.scrollToItem(lineCount - 1)
    }
}

@Composable
fun rememberLogViewModel(recordId: Long, path: String): LogViewModel {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(context, recordId, path, scope) {
        LogViewModel(context, recordId, path, scope)
    }
}
