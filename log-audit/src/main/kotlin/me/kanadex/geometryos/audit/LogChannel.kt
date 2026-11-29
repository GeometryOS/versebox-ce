// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit

/*
 * 缓冲区通道。宿主事件与客体日志分开存放，容量与淘汰互不影响。
 *
 * 客体通道的载体是宿主重定向出来的进程输出文件，也就是 vm/framework-<role>.log
 * 与 vm/application-<pid>-<seq>.log。客体 liblog 在本容器里只写 stderr，logd 不可用，
 * 见 guest-runtime-a15/vendor/native/GuestLog.c。
 */
enum class LogChannel(val fileName: String, val directory: String, val origin: Origin) {
    OPERATION("operation.log", "operation", Origin.HOST),
    STARTUP("startup-events.log", "startup", Origin.HOST),
    SYSTEM("system.log", "system", Origin.GUEST),
    APP("app.log", "app", Origin.GUEST);

    enum class Origin { HOST, GUEST }

    /** 写入缓冲行的来源标记，归档与手工收集都显示它。 */
    val sourceLabel: String get() = if (origin == Origin.HOST) "host/$directory" else "guest/$directory"
}

/**
 * 取路径最后一段。
 *
 * 驱动与夹具给的路径可能是反斜杠（Windows 上跑单测就是这样），按 '/' 切会把整条路径当文件名，
 * 于是段文件永远认不出来、缓冲永远是空的。归档那一侧已经踩过一次同样的坑。
 */
internal fun leafName(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')

