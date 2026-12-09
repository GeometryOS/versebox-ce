// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.file

import android.content.Context
import io.a10vm.runtime.VmDevice
import io.a10vm.runtime.VmRegistry
import io.a10vm.runtime.VmService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kanadex.geometryos.mapping.PathMappingDraftStore
import me.kanadex.geometryos.mapping.PathMappingOperation
import me.kanadex.geometryos.transfer.GuestDirectory

/**
 * 内建文件选择器的调用契约。
 *
 * 一个页面只认三件事：这台虚拟机、这次选择要落到哪个槽位、允许选什么。
 * 选择结果由槽位对应的业务对象持久化，选择器本身不判断业务，也不在页面上做冲突提示。
 *
 * @param vmId 目标虚拟机的实例 ID。
 * @param slot 结果写入哪个槽位，见 [GuestPickerSlot]。
 * @param mode 允许选择文件、文件夹或两者。
 * @param multiplicity 单选或多选。
 */
data class GuestPickerRequest(
    val vmId: String,
    val slot: GuestPickerSlot,
    val mode: SelectionMode,
    val multiplicity: Multiplicity,
) {
    val title: String get() = GuestPickerText.title(mode, multiplicity)
}

/** 选择器里的 key 相对于客体共享存储根；路径映射存的是绝对路径，两者在这里换算。 */
internal const val GUEST_STORAGE_ROOT = "/storage/emulated/0"

internal fun guestPathOfPickerKey(key: String): String =
    if (key.isEmpty()) GUEST_STORAGE_ROOT else GUEST_STORAGE_ROOT + "/" + key

internal fun pickerKeyOfGuestPath(path: String): String = when {
    path == GUEST_STORAGE_ROOT -> ""
    path.startsWith(GUEST_STORAGE_ROOT + "/") -> path.removePrefix(GUEST_STORAGE_ROOT + "/")
    else -> path
}

/** 路由里只存名字，取不到就退回导出草稿：旧返回栈反序列化后仍能打开一个可用的选择器。 */
fun guestPickerSlotOf(name: String): GuestPickerSlot =
    GuestPickerSlot.entries.firstOrNull { it.name == name } ?: GuestPickerSlot.ExportDraft

enum class GuestPickerSlot {
    /** 导出的待选草稿：文件与文件夹都进同一份草稿。 */
    ExportDraft,

    /** 路径映射里"虚拟机内的链接所在目录"：只允许一个文件夹，写进新建/编辑页的草稿。 */
    MappingGuestDirectory,
}

/**
 * 槽位的读写实现。
 *
 * 导出走 VmService 的实例队列：草稿的写入要与导出准备串行，不能一边改一边打包。
 * 路径映射的客体目录浏览直接读 rootfs：规则改动本身另有实例锁，不需要占用实例队列。
 */
internal object GuestPickerTargets {
    suspend fun load(context: Context, request: GuestPickerRequest): GuestFileSelection = when (request.slot) {
        GuestPickerSlot.ExportDraft -> VmService.guestExport(request.vmId) { operation, _ -> operation.selection() }
        GuestPickerSlot.MappingGuestDirectory -> withContext(Dispatchers.IO) {
            val folder = PathMappingDraftStore(context, request.vmId).load().guestDirectory
            if (folder.isBlank()) GuestFileSelection()
            else GuestFileSelection(folders = listOf(pickerKeyOfGuestPath(folder)))
        }
    }

    suspend fun apply(context: Context, request: GuestPickerRequest, selection: GuestFileSelection) {
        when (request.slot) {
            GuestPickerSlot.ExportDraft -> VmService.guestExport(request.vmId) { operation, _ ->
                operation.applySelection(selection)
            }
            GuestPickerSlot.MappingGuestDirectory -> withContext(Dispatchers.IO) {
                val folder = selection.folders.firstOrNull() ?: throw IllegalArgumentException("请先选择一个文件夹")
                val store = PathMappingDraftStore(context, request.vmId)
                store.save(store.load().copy(guestDirectory = guestPathOfPickerKey(folder)))
            }
        }
    }

    suspend fun directory(context: Context, request: GuestPickerRequest, key: String): List<GuestDirectory.Entry> =
        when (request.slot) {
            GuestPickerSlot.ExportDraft -> VmService.guestExport(request.vmId) { operation, _ -> operation.directory(key) }
            GuestPickerSlot.MappingGuestDirectory -> withContext(Dispatchers.IO) {
                operation(context, request.vmId).directory(key)
            }
        }

    suspend fun createDirectory(context: Context, request: GuestPickerRequest, key: String, name: String): String =
        when (request.slot) {
            GuestPickerSlot.ExportDraft -> VmService.guestExport(request.vmId) { operation, _ ->
                operation.createDirectory(key, name)
            }
            GuestPickerSlot.MappingGuestDirectory -> withContext(Dispatchers.IO) {
                operation(context, request.vmId).createDirectory(key, name)
            }
        }

    private fun operation(context: Context, vmId: String): PathMappingOperation {
        val device: VmDevice = VmRegistry.get(context).find(vmId)
            ?: throw IllegalArgumentException("这台虚拟机已不存在")
        return PathMappingOperation(context, device)
    }
}
