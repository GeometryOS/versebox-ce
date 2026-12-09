// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.mapping

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import io.a10vm.guestruntime.GuestPathMapping
import io.a10vm.records.RecordCollector
import io.a10vm.records.RecordKind
import io.a10vm.records.RecordStatus
import io.a10vm.runtime.VmDevice
import io.a10vm.runtime.VmRegistry
import me.kanadex.geometryos.audit.android.AuditBootstrap
import me.kanadex.geometryos.transfer.GuestDirectory
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// 路径映射的写入侧：规则落库、冲突判定、宿主目录与客体目录的一致性、链接落盘与审计。
// 只做业务判定并调用运行时原语，不持有 UI 状态；同一台虚拟机的改规则与启动重放共用一把锁。
internal class PathMappingOperation(
    private val context: Context,
    private val device: VmDevice,
) {
    private val registry get() = VmRegistry.get(context)

    fun list(): List<PathMappingRule> = registry.mappings(device.id)

    fun directory(key: String = ""): List<GuestDirectory.Entry> = storage().list(key)

    fun createDirectory(key: String, name: String): String = storage().createDirectory(key, name)

    fun create(name: String, hostPath: String, guestDirectory: String): Result<PathMappingRule> = runCatching {
        withLock {
            val link = PathMappingPolicy.linkNameFor(hostPath)
                ?: throw IllegalArgumentException("无法从宿主目录取得名称，请重新选择")
            val existing = list()
            val candidate = PathMappingRule(
                id = UUID.randomUUID().toString(),
                name = name.ifBlank { PathMappingPolicy.defaultName(existing) },
                hostPath = hostPath,
                guestDirectory = guestDirectory,
                linkName = link,
            )
            check(candidate, existing, isNew = true)
            if (!registry.createMapping(device.id, candidate)) throw IllegalStateException("保存路径映射失败")
            val applied = runCatching { apply(candidate) }
                .getOrElse { failure ->
                    runCatching { registry.deleteMapping(device.id, candidate.id) }
                    throw IllegalStateException("建立符号链接失败：" + failure.message)
                }
            audit("path_mapping_created", candidate, null, "", applied)
            record("已建立路径映射 " + candidate.name, applied, candidate, null)
            candidate
        }
    }.onFailure { failure -> recordFailure("新增路径映射失败", failure) }

    fun update(id: String, name: String, hostPath: String, guestDirectory: String): Result<PathMappingRule> = runCatching {
        withLock {
            val existing = list()
            val before = existing.firstOrNull { it.id == id } ?: throw IllegalArgumentException("规则不存在")
            val link = PathMappingPolicy.linkNameFor(hostPath)
                ?: throw IllegalArgumentException("无法从宿主目录取得名称，请重新选择")
            val candidate = before.copy(
                name = name.ifBlank { before.name },
                hostPath = hostPath,
                guestDirectory = guestDirectory,
                linkName = link,
            )
            check(candidate, existing, isNew = false)
            if (!registry.updateMapping(device.id, candidate)) throw IllegalStateException("保存路径映射失败")
            // 链接位置变了就先把旧链接摘掉，避免一条规则留下两个入口。
            if (before.guestPath != candidate.guestPath || before.hostPath != candidate.hostPath) {
                runCatching { detach(before) }
            }
            val applied = runCatching { apply(candidate) }
                .getOrElse { failure ->
                    runCatching { registry.updateMapping(device.id, before) }
                    runCatching { apply(before) }
                    throw IllegalStateException("建立符号链接失败：" + failure.message)
                }
            audit("path_mapping_updated", candidate, before, "", applied)
            record("已修改路径映射 " + candidate.name, applied, candidate, before)
            candidate
        }
    }.onFailure { failure -> recordFailure("修改路径映射失败", failure) }

    fun delete(id: String): Result<Unit> = runCatching {
        withLock {
            val before = list().firstOrNull { it.id == id } ?: throw IllegalArgumentException("规则不存在")
            if (!registry.deleteMapping(device.id, id)) throw IllegalStateException("删除路径映射失败")
            val detached = runCatching { detach(before) }.isSuccess
            audit("path_mapping_deleted", null, before, "", true)
            record("已删除路径映射 " + before.name, true, null, before)
            if (!detached) throw IllegalStateException("规则已删除，但旧链接没能摘掉，下次启动会重新对齐")
        }
    }.onFailure { failure -> recordFailure("删除路径映射失败", failure) }

    /**
     * 启动前的重放：数据库是唯一真相，rootfs 里的链接只是它的投影。
     * 宿主目录不在了、目标位置被真实文件占了，都只影响这一条，其余规则照常应用。
     */
    fun reapplyAll(): Replay = withLock {
        val rules = list()
        var applied = 0
        var skipped = 0
        for (rule in rules) {
            val failure = runCatching { apply(rule) }.exceptionOrNull()
            if (failure == null) {
                applied++
            } else {
                skipped++
                audit("path_mapping_unavailable", rule, null, failure.message.orEmpty(), false)
            }
        }
        Replay(rules.size, applied, skipped)
    }

    data class Replay(val total: Int, val applied: Int, val skipped: Int)

    private fun apply(rule: PathMappingRule): Boolean {
        val rootfs = rootfs()
        // 还没启动过的实例没有 rootfs：规则照存，链接等第一次启动时由重放补上。
        if (!rootfs.isDirectory) return false
        GuestPathMapping.apply(rootfs, stateRoot(), spec(rule))
        return true
    }

    private fun detach(rule: PathMappingRule) {
        val rootfs = rootfs()
        if (!rootfs.isDirectory) return
        GuestPathMapping.remove(rootfs, stateRoot(), spec(rule))
    }

    private fun spec(rule: PathMappingRule) = GuestPathMapping.Spec(rule.guestDirectory, rule.linkName, rule.hostPath)

    fun rootfs(): File = File(context.filesDir, device.runtimeDir).resolve("rootfs")

    private fun stateRoot(): File = VmRegistry.get(context).rootOf(device)

    private fun storage(): GuestDirectory = GuestDirectory(rootfs().toPath(), "/storage/emulated/0")

    private fun check(candidate: PathMappingRule, siblings: List<PathMappingRule>, isNew: Boolean) {
        val occupied = if (rootfs().isDirectory) {
            runCatching { storage().list(candidate.guestDirectory).map { it.name }.toSet() }.getOrDefault(emptySet())
        } else {
            emptySet()
        }
        when (val result = PathMappingPolicy.validate(candidate, siblings, occupied, isNew)) {
            is MappingCheck.Rejected -> throw IllegalArgumentException(result.message)
            MappingCheck.Ok -> Unit
        }
    }

    private fun <T> withLock(action: () -> T): T = synchronized(lockFor(device.id), action)

    private fun audit(kind: String, rule: PathMappingRule?, before: PathMappingRule?, note: String, applied: Boolean) {
        AuditBootstrap.emit(
            context,
            kind,
            buildMap {
                put("vm", device.id)
                put("vmName", device.name)
                put("ok", applied)
                rule?.let {
                    put("id", it.id)
                    put("name", it.name)
                    put("hostPath", it.hostPath)
                    put("guestPath", it.guestPath)
                }
                before?.let {
                    put("previousId", it.id)
                    put("previousName", it.name)
                    put("previous", it.summary)
                }
                if (note.isNotBlank()) put("reason", note)
                if (kind != "path_mapping_deleted") {
                    put("change", PathMappingPolicy.changeBlock(before?.summary, rule?.summary))
                }
            },
        )
    }

    /** 失败只写一条 FAILED 记录：规则没有落库，rootfs 也没有被改，界面据此提示即可。 */
    private fun recordFailure(detail: String, failure: Throwable) {
        RecordCollector.recordMeta(
            context = context,
            vmId = device.id,
            vmName = device.name,
            romId = device.romId,
            romName = null,
            apiLevel = 0,
            kind = RecordKind.PATH_MAPPING,
            status = RecordStatus.FAILED,
            detail = detail + "：" + (failure.message ?: failure.javaClass.simpleName),
            failure = failure,
        )
    }

    /**
     * 每次改规则都写一条记录：路径映射是设置项，进记录中心才查得到"谁在什么时候改了什么"。
     * 没有客体日志可归档，所以走 recordMeta；api_level 留 0（未知），不按 ROM 猜。
     */
    private fun record(detail: String, applied: Boolean, rule: PathMappingRule?, before: PathMappingRule?) {
        val events = buildList {
            before?.let { add("规则修改前：" + it.summary) }
            rule?.let { add("规则修改后：" + it.summary) }
            add("启动时重放：rootfs 链接由数据库重建，数据库是唯一真相")
            if (!applied) add("虚拟机尚未启动，链接将在下次启动时建立")
        }
        RecordCollector.recordMeta(
            context = context,
            vmId = device.id,
            vmName = device.name,
            romId = device.romId,
            romName = null,
            // 路径映射与具体 ROM 版本无关，不按 romId 猜 API 级别。
            apiLevel = 0,
            kind = RecordKind.PATH_MAPPING,
            status = RecordStatus.SUCCESS,
            detail = detail,
            operationEvents = events,
        )
    }

    private companion object {
        /** 同一实例的规则改动与启动重放必须互斥，否则重放可能把刚建好的链接当成"指向别处"。 */
        val locks = ConcurrentHashMap<String, Any>()

        fun lockFor(id: String): Any = locks.getOrPut(id) { Any() }
    }
}

/**
 * 新建/编辑页的草稿：名称、宿主目录、客体目录与正在编辑的规则 ID。
 *
 * 选择器是独立路由，回来时本页可能已经重建，所以草稿必须落盘；进程被杀也不该丢正在填的内容。
 * 写入走"临时文件 + 原子替换"，读到损坏的 JSON 时退回空草稿而不是抛错。
 */
internal class PathMappingDraftStore(context: Context, vmId: String) {
    private val directory = context.filesDir.toPath()
        .resolve("path-mapping")
        .resolve(me.kanadex.geometryos.shared.InstanceKey.of(vmId))
    private val file = directory.resolve("draft.json")

    data class Draft(
        val ruleId: String? = null,
        val name: String = "",
        val hostPath: String = "",
        val guestDirectory: String = "",
    ) {
        val isEmpty: Boolean get() = name.isBlank() && hostPath.isBlank() && guestDirectory.isBlank()
    }

    fun load(): Draft {
        val data = try {
            org.json.JSONObject(String(Files.readAllBytes(file), Charsets.UTF_8))
        } catch (_: NoSuchFileException) {
            return Draft()
        } catch (_: org.json.JSONException) {
            return Draft()
        } catch (_: IOException) {
            return Draft()
        }
        return Draft(
            ruleId = data.optString("ruleId").takeIf { it.isNotBlank() },
            name = data.optString("name").take(MAX_FIELD),
            hostPath = data.optString("hostPath").take(MAX_FIELD),
            guestDirectory = data.optString("guestDirectory").take(MAX_FIELD),
        )
    }

    fun save(draft: Draft) {
        Files.createDirectories(directory)
        val data = org.json.JSONObject()
            .put("ruleId", draft.ruleId ?: "")
            .put("name", draft.name.take(MAX_FIELD))
            .put("hostPath", draft.hostPath.take(MAX_FIELD))
            .put("guestDirectory", draft.guestDirectory.take(MAX_FIELD))
        val pending = directory.resolve("draft.json.new")
        try {
            FileOutputStream(pending.toFile()).use { output ->
                output.write(data.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            Files.move(pending, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            runCatching { Files.deleteIfExists(pending) }
        }
    }

    fun clear() {
        runCatching { Files.deleteIfExists(file) }
    }

    private companion object {
        /** 三个字段都是单个路径或名称：超长内容只可能来自损坏的草稿，截断而不是写进规则。 */
        const val MAX_FIELD = 4096
    }
}

/**
 * 宿主目录的访问前提与选择入口。
 *
 * 链接的目标必须是真实路径：客体的 open() 由内核按 uid 判权限，SAF 的树授权只对被授权的
 * ContentResolver 调用有效，替不了内核权限。所以系统选择器只回答"选哪个目录"，读权限仍然要有：
 * Android 11 起是「所有文件访问」，Android 10 及以下是存储读写权限。
 */
internal object HostFolderAccess {
    const val PRIMARY_ROOT = "/storage/emulated/0"

    fun isGranted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    /** Android 11 起用「所有文件访问」，10 及以下用存储读写权限，界面的引导文案随之不同。 */
    fun needsAllFilesAccess(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun settingsIntent(context: Context): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:" + context.packageName),
            )
        } else {
            null
        }

    fun pickIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
    }

    /**
     * 把系统文件选择器返回的树 URI 换成真实路径。
     *
     * 只接受内部存储（primary）。SD 卡、USB 的树 id 形如 1A2B-3C4D:目录，映射到 /storage/<卷 ID>，
     * 但客体里拿不到同样的挂载，映射进去也打不开，所以直接按"不在共享存储内"拒绝。
     * 换出来的目录必须真的存在：树 id 与实际目录不一致时宁可拒绝，也不写一条注定失败的规则。
     */
    fun pathOf(uri: Uri): String? {
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val separator = id.indexOf(':')
        if (separator < 0) return null
        if (id.substring(0, separator) != "primary") return null
        val relative = id.substring(separator + 1).trim('/')
        val path = if (relative.isEmpty()) PRIMARY_ROOT else PRIMARY_ROOT + "/" + relative
        return path.takeIf { File(it).isDirectory }
    }
}

