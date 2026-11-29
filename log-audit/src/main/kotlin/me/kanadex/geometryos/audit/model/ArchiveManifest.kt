package me.kanadex.geometryos.audit.model

/** `manifest.json` 里的一条文件记录（docs/log-audit/03 §2）。 */
data class ManifestFile(
    /** 归档内的相对路径（`vm/framework-server.log`）。 */
    val path: String,
    /** 原始文件大小（归档时的真实值）。 */
    val bytes: Long,
    /** 实际写进归档的字节数。 */
    val stored: Long,
    /** null = 完整；`tail@2MB` = 只保留了尾部 2 MB。 */
    val truncated: String?,
    val sha256: String? = null,
)

/** 白名单里应该有、但归档时不存在或读不到的文件。 */
data class ManifestMissing(val path: String, val reason: String)

/**
 * 归档里的一份缓冲快照。
 *
 * 淘汰字节数与单条丢弃次数必须出现在清单里：缓冲按容量覆盖是设计，丢过多少是事实，
 * 读者只能从这两个数字判断"这条记录里的客体日志覆盖了多长一段运行"。
 */
data class ManifestBuffer(
    val path: String,
    /** 缓冲里原本有多少字节。 */
    val bytes: Long,
    /** 实际写进归档多少字节。 */
    val stored: Long,
    val evictedBytes: Long = 0L,
    val oversizedEntries: Long = 0L,
    val truncated: String? = null,
)

/**
 * 一份快照的自述。没有 manifest 的旧归档一律视为"完整性未知"（03 §1）。
 */
data class ArchiveManifest(
    val recordId: Long,
    val vmId: String,
    val sessionId: SessionId,
    val kind: String,
    val status: String,
    val createdAt: Long,
    val files: List<ManifestFile>,
    val missing: List<ManifestMissing>,
    val buffers: List<ManifestBuffer> = emptyList(),
    val complete: Boolean,
    val schema: String = SCHEMA,
) {
    val storedBytes: Long get() = files.sumOf { it.stored }
    val truncatedCount: Int get() = files.count { it.truncated != null }

    companion object {
        /** 结构版本；不认识这个值的归档按"完整性未知"处理，不删、不改写。 */
        const val SCHEMA = "versebox-record-manifest/1"
    }
}
