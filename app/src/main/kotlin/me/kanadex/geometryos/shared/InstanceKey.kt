// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.shared

import java.security.MessageDigest

/**
 * 以实例 ID 作为目录名时的唯一换算。
 *
 * 实例 ID 来自用户可删可改的注册表，直接当目录名会把路径分隔符、大小写、长度带进文件系统；
 * 这里统一取 SHA-256 的十六进制。导出工作区与路径映射草稿共用这一份，避免两处各写一份。
 */
object InstanceKey {
    fun of(id: String): String = MessageDigest.getInstance("SHA-256")
        .digest(id.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

