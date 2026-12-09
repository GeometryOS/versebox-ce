// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import android.content.Context
import java.io.FileOutputStream
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/* Instance export state is owned by the service's instance worker. A prepared artifact
 * survives a cancelled document picker. Recovery can remove only a named staging task.
 */
internal class GuestExportWorkspace(context: Context, vmId: String) {
    private val instance = context.filesDir.toPath().resolve("guest-exports")
        .resolve(me.kanadex.geometryos.shared.InstanceKey.of(vmId))
    private val state = instance.resolve("state.json")

    data class Draft(
        val apps: List<ImportDraft.Source> = emptyList(),
        val files: List<ImportDraft.Source> = emptyList(),
        val folders: List<ImportDraft.Source> = emptyList(),
    ) {
        val selection: List<GuestExportArchive.Selection> get() =
            apps.map { GuestExportArchive.Selection(GuestExportArchive.Kind.Application, it.key) } +
                files.map { GuestExportArchive.Selection(GuestExportArchive.Kind.File, it.key) } +
                folders.map { GuestExportArchive.Selection(GuestExportArchive.Kind.Folder, it.key) }

        val isEmpty: Boolean get() = apps.isEmpty() && files.isEmpty() && folders.isEmpty()
    }

    data class Ready(val record: Long, val artifact: GuestExportArchive.Artifact)
    data class State(val draft: Draft = Draft(), val ready: Ready? = null)

    fun load(): State {
        validateInstance()
        val data = try { JSONObject(String(Files.readAllBytes(state), Charsets.UTF_8)) }
        catch (_: NoSuchFileException) { return State() }
        // folders 是后加的字段：旧草稿没有它，按空列表读，不迁移也不报错。
        val draft = Draft(
            data.getJSONArray("apps").objects(::source),
            data.getJSONArray("files").objects(::source),
            data.optJSONArray("folders")?.objects(::source).orEmpty(),
        )
        val ready = data.optJSONObject("ready")?.let(::decodeReady)
        return State(draft, ready)
    }

    fun updateDraft(draft: Draft) {
        val current = load()
        if (current.draft == draft) return
        if (draft.isEmpty) {
            clear()
        } else {
            write(State(draft, current.ready))
        }
    }

    fun newStage(record: Long): Path {
        ensureInstance()
        return Files.createDirectory(stage(record))
    }

    fun publish(record: Long, draft: Draft, artifact: GuestExportArchive.Artifact): Ready {
        val previous = load().ready
        if (previous != null && artifact == previous.artifact) {
            discardStage(record)
            return previous
        }
        val staging = stage(record)
        check(artifact.path == staging.resolve("output"))
        val target = readyPath(record)
        Files.move(staging, target, ATOMIC_MOVE)
        val ready = Ready(record, artifact.copy(path = target.resolve("output")))
        try {
            write(State(draft, ready))
        } catch (failure: Exception) {
            removeTree(target)
            throw failure
        }
        previous?.let { removeTree(readyPath(it.record)) }
        return ready
    }

    fun discardStage(record: Long): String {
        validateInstance()
        return if (removeTree(stage(record))) "已清理中断导出的临时目录" else "没有待清理的导出临时目录"
    }

    fun discardInterrupted(record: Long): String {
        val message = discardStage(record)
        if (load().ready?.record != record && removeTree(readyPath(record))) return "已清理未发布的导出产物"
        return message
    }

    fun clear() {
        validateInstance()
        removeTree(instance)
    }

    private fun stage(record: Long) = instance.resolve("staging-" + positive(record))
    private fun readyPath(record: Long) = instance.resolve("ready-" + positive(record))

    private fun ensureInstance() {
        validateInstance()
        Files.createDirectories(instance)
    }

    private fun validateInstance() {
        for (path in listOf(instance.parent, instance)) {
            check(!Files.exists(path, NOFOLLOW_LINKS) || Files.isDirectory(path, NOFOLLOW_LINKS)) { "导出工作目录不可用" }
        }
        for (suffix in listOf("", ".bak", ".new")) {
            val path = instance.resolve("state.json$suffix")
            check(!Files.exists(path, NOFOLLOW_LINKS) || Files.isRegularFile(path, NOFOLLOW_LINKS)) { "导出状态不可用" }
        }
    }

    private fun write(value: State) {
        ensureInstance()
        val data = JSONObject()
            .put("apps", encodeSources(value.draft.apps))
            .put("files", encodeSources(value.draft.files))
            .put("folders", encodeSources(value.draft.folders))
        value.ready?.let { data.put("ready", encodeReady(it)) }
        val pending = instance.resolve("state.json.new")
        try {
            FileOutputStream(pending.toFile()).use { output ->
                output.write(data.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            Files.move(pending, state, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    private fun decodeReady(data: JSONObject): Ready? {
        val record = data.getLong("record")
        val directory = readyPath(record)
        val output = directory.resolve("output")
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || !Files.isRegularFile(output, NOFOLLOW_LINKS)) return null
        val selected = data.getJSONArray("selected").objects(::selection)
        val missing = data.getJSONArray("missing").objects(::selection)
        val files = data.getJSONArray("fingerprints").objects { row ->
            GuestExportArchive.Fingerprint(selection(row), row.getString("entry"), row.getLong("bytes"),
                row.getLong("crc"), row.getString("sha256"))
        }
        return Ready(record, GuestExportArchive.Artifact(output, data.getString("name"), data.getLong("bytes"),
            data.getString("sha256"), GuestExportArchive.Manifest(selected, files, missing)))
    }

    private fun encodeReady(value: Ready): JSONObject {
        val artifact = value.artifact
        return JSONObject().put("record", value.record).put("name", artifact.name)
            .put("bytes", artifact.bytes).put("sha256", artifact.sha256)
            .put("selected", JSONArray(artifact.manifest.selected.map(::encodeSelection)))
            .put("missing", JSONArray(artifact.manifest.missing.map(::encodeSelection)))
            .put("fingerprints", JSONArray(artifact.manifest.files.map { file ->
                encodeSelection(file.selection).put("entry", file.entry).put("bytes", file.bytes)
                    .put("crc", file.crc).put("sha256", file.sha256)
            }))
    }

    private fun source(row: JSONObject) = ImportDraft.Source(row.getString("key"), row.getString("label"))
    private fun encodeSources(rows: List<ImportDraft.Source>) = JSONArray(rows.map {
        JSONObject().put("key", it.key).put("label", it.label)
    })
    private fun selection(row: JSONObject) = GuestExportArchive.Selection(
        GuestExportArchive.Kind.valueOf(row.getString("kind")), row.getString("key"),
    )
    private fun encodeSelection(row: GuestExportArchive.Selection) = JSONObject().put("kind", row.kind.name).put("key", row.key)
    private fun <T> JSONArray.objects(decode: (JSONObject) -> T): List<T> = List(length()) { decode(getJSONObject(it)) }

    private companion object {
        fun positive(record: Long): Long = record.also { require(it > 0) }

        fun removeTree(path: Path): Boolean {
            if (!Files.exists(path, NOFOLLOW_LINKS)) return false
            Files.walk(path).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
            return true
        }
    }
}
