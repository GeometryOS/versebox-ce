// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import java.io.InputStream
import java.nio.channels.Channels
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileSystemLoopException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.FileTime
import java.util.ArrayDeque
import java.util.Locale

/* Resolves guest links in the instance namespace and enumerates one directory at a time.
 * Directory snapshots are bounded and explicitly invalidated on refresh or session changes.
 */
class GuestDirectory(instanceRoot: Path, private val subtree: String = "/") {
    private val root = instanceRoot.toRealPath()
    private val prefix = guestSegments(subtree)

    enum class Kind { Directory, Regular, Other, Unavailable }

    data class Entry(
        val key: String,
        val name: String,
        val kind: Kind,
        val link: String?,
        val size: Long?,
        val modified: FileTime?,
        val created: FileTime?,
        val accessed: FileTime?,
        val fileKey: String?,
        val childCount: Int? = null,
        val problem: String? = null,
    )

    data class Details(val entry: Entry, val owner: String?, val group: String?, val permissions: Set<PosixFilePermission>?)

    private data class Resolved(val path: Path, val attributes: BasicFileAttributes)
    private data class Snapshot(val modified: FileTime, val identity: String?, val entries: List<Entry>)
    private val snapshots = object : LinkedHashMap<String, Snapshot>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Snapshot>?): Boolean = size > 16
    }

    fun invalidate() { synchronized(snapshots) { snapshots.clear() } }

    fun list(key: String = "", refresh: Boolean = false, checkCancelled: () -> Unit = {}): List<Entry> {
        val dir = scoped(key)
        if (!dir.attributes.isDirectory) throw NotDirectoryException(key)
        if (!refresh) synchronized(snapshots) {
            snapshots[key]?.takeIf {
                it.modified == dir.attributes.lastModifiedTime() && it.identity == dir.attributes.fileKey()?.toString()
            }?.let { return it.entries }
        }
        val rows = try {
            Files.newDirectoryStream(dir.path).use { stream ->
                stream.mapNotNull { child ->
                    checkCancelled()
                    val name = child.fileName.toString()
                    val childKey = if (key.isEmpty()) name else "$key/$name"
                    try { entry(childKey, child) }
                    catch (_: NoSuchFileException) { null }
                    catch (error: java.io.IOException) { unavailable(childKey, name, null, error) }
                }
            }
        } catch (failure: DirectoryIteratorException) {
            throw failure.cause ?: failure
        }.sortedWith(compareBy<Entry> { it.kind != Kind.Directory }.thenBy { it.name.lowercase(Locale.ROOT) }.thenBy { it.name })
        if (rows.size <= 4096) synchronized(snapshots) {
            snapshots[key] = Snapshot(dir.attributes.lastModifiedTime(), dir.attributes.fileKey()?.toString(), rows)
        }
        return rows
    }

    fun details(key: String): Details {
        val segments = relativeSegments(key)
        val candidate = if (segments.isEmpty()) scoped("").path else {
            scoped(segments.dropLast(1).joinToString("/")).path.resolve(segments.last())
        }
        val row = entry(key, candidate)
        val posix = try { Files.readAttributes(candidate, PosixFileAttributes::class.java, NOFOLLOW_LINKS) }
        catch (_: UnsupportedOperationException) { null }
        return Details(row, posix?.owner()?.name, posix?.group()?.name, posix?.permissions())
    }

    fun open(key: String): InputStream {
        val target = scoped(key)
        if (!target.attributes.isRegularFile) throw AccessDeniedException(key, null, "仅可读取普通文件")
        return Files.newDirectoryStream(root).use { stream ->
            if (stream is SecureDirectoryStream<Path>) {
                openRelative(stream, root.relativize(target.path).toList(), 0)
            } else {
                if (root.fileSystem.separator == "/") throw AccessDeniedException(key, null, "文件系统不支持安全打开")
                Channels.newInputStream(Files.newByteChannel(target.path, setOf(READ, NOFOLLOW_LINKS)))
            }
        }
    }

    private fun openRelative(dir: SecureDirectoryStream<Path>, parts: List<Path>, index: Int): InputStream {
        val part = parts[index]
        if (index < parts.lastIndex) {
            return dir.newDirectoryStream(part, NOFOLLOW_LINKS).use { openRelative(it, parts, index + 1) }
        }
        val attributes = dir.getFileAttributeView(part, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
        if (!attributes.isRegularFile) throw AccessDeniedException(part.toString())
        return Channels.newInputStream(dir.newByteChannel(part, setOf(READ, NOFOLLOW_LINKS)))
    }

    fun packageFile(guestPath: String): Path {
        check(prefix.isEmpty()) { "包路径需要实例根目录" }
        val target = scoped(guestSegments(guestPath).joinToString("/"))
        if (!target.attributes.isRegularFile) throw AccessDeniedException(guestPath)
        return target.path
    }

    private fun entry(key: String, candidate: Path): Entry {
        val name = candidate.fileName?.toString() ?: "storage"
        val attributes = read(candidate)
        val link = if (attributes.isSymbolicLink) Files.readSymbolicLink(candidate).toString() else null
        val resolved = if (link == null) Resolved(candidate, attributes) else try { scoped(key) }
        catch (error: java.io.IOException) { return unavailable(key, name, link, error) }
        val kind = when {
            resolved.attributes.isDirectory -> Kind.Directory
            resolved.attributes.isRegularFile -> Kind.Regular
            else -> Kind.Other
        }
        val children = if (kind == Kind.Directory) try {
            Files.newDirectoryStream(resolved.path).use { stream -> stream.count().toInt() }
        } catch (_: java.io.IOException) {
            null
        } else null
        return Entry(key, name, kind, link, resolved.attributes.size(), resolved.attributes.lastModifiedTime(),
            resolved.attributes.creationTime(), resolved.attributes.lastAccessTime(),
            resolved.attributes.fileKey()?.toString(), children)
    }

    private fun unavailable(key: String, name: String, link: String?, error: Exception) =
        Entry(key, name, Kind.Unavailable, link, null, null, null, null, null,
            problem = error.javaClass.simpleName)

    private fun scoped(key: String): Resolved {
        val scope = resolve(prefix)
        val result = if (key.isEmpty()) scope else resolve(relativeSegments(key), scope.path)
        if (!result.path.startsWith(scope.path)) throw AccessDeniedException(key, null, "路径超出客体存储范围")
        return result
    }

    private fun resolve(segments: List<String>, scope: Path = root): Resolved {
        val pending = ArrayDeque(segments)
        var path = scope
        var attributes = read(path)
        var followed = 0
        while (pending.isNotEmpty()) {
            val segment = pending.removeFirst()
            if (segment == ".") continue
            if (segment == "..") {
                if (path == root || path == scope) throw AccessDeniedException(segments.joinToString("/"))
                path = path.parent
                attributes = read(path)
                continue
            }
            if (!attributes.isDirectory) throw NotDirectoryException(path.fileName.toString())
            val child = path.resolve(segment)
            val next = read(child)
            if (!next.isSymbolicLink) {
                path = child
                attributes = next
                continue
            }
            if (++followed > 40) throw FileSystemLoopException(segment)
            val target = Files.readSymbolicLink(child)
            if (target.isAbsolute) {
                val components = if (target.startsWith(root)) root.relativize(target) else {
                    if (target.root.toString() != "/") throw AccessDeniedException(segment)
                    target.root.relativize(target)
                }
                components.toList().asReversed().forEach { pending.addFirst(it.toString()) }
                path = root
                attributes = read(root)
            } else target.toList().asReversed().forEach { pending.addFirst(it.toString()) }
        }
        return Resolved(path, attributes)
    }

    private fun read(file: Path) = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

    private fun guestSegments(path: String): List<String> {
        require(path.startsWith('/'))
        return relativeSegments(path.removePrefix("/"))
    }

    private fun relativeSegments(key: String): List<String> {
        if (key.isEmpty()) return emptyList()
        return key.split('/').also { segments ->
            require(segments.all { it.isNotEmpty() && it != "." && it != ".." && '\\' !in it && '\u0000' !in it && ':' !in it })
        }
    }
}

/* Package membership comes from the guest PackageManager shell output. APK metadata is
 * optional enrichment and cannot add rows to the installed catalog.
 */
class GuestPackageCatalog(
    private val query: () -> String,
    private val queryPaths: (String) -> String = { "" },
) {
    data class Package(val name: String, val apk: String)

    /** Base and every split APK of [pkg], in the order the guest PackageManager reports them. */
    fun paths(pkg: String): List<String> = queryPaths(pkg).lineSequence()
        .filter { it.startsWith("package:") }
        .map { it.removePrefix("package:") }
        .filter { it.startsWith('/') }
        .distinct()
        .toList()
        .also { require(it.isNotEmpty()) { "未找到 $pkg 的安装包" } }

    fun list(): List<Package> = query().lineSequence().filter { it.startsWith("package:") }.map { line ->
        val value = line.removePrefix("package:")
        val split = value.lastIndexOf('=')
        require(split > 0) { "客体返回了无效的应用项目" }
        val path = value.substring(0, split)
        val name = value.substring(split + 1)
        require(path.startsWith('/') && name.matches(packageName)) { "客体返回了无效的应用项目" }
        Package(name, path)
    }.toList().also { rows ->
        require(rows.distinctBy(Package::name).size == rows.size) { "客体返回了重复的应用项目" }
    }

    private companion object {
        val packageName = Regex("[a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)*")
    }
}
