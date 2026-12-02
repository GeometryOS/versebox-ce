// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.transfer

/* The source category is part of the draft, independent of the filename or MIME type. */
data class ImportDraft(
    val applications: List<Source> = emptyList(),
    val packages: List<Source> = emptyList(),
    val files: List<Source> = emptyList(),
) {
    data class Source(val key: String, val label: String, /** Package name; APKs of one package install in a single session. */ val group: String? = null)
    enum class Category { Application, Package, File }
    data class Task(val category: Category, val sources: List<Source>) {
        val label: String get() = summarize(sources)
    }

    val isEmpty: Boolean get() = applications.isEmpty() && packages.isEmpty() && files.isEmpty()

    fun sources(category: Category): List<Source> = when (category) {
        Category.Application -> applications
        Category.Package -> packages
        Category.File -> files
    }

    fun selecting(category: Category, sources: List<Source>): ImportDraft {
        val selected = sources.distinctBy(Source::key)
        return when (category) {
            Category.Application -> copy(applications = selected)
            Category.Package -> copy(packages = selected)
            Category.File -> copy(files = selected)
        }
    }

    fun plan(): List<Task> = buildList {
        for (source in applications.distinctBy(Source::key)) add(Task(Category.Application, listOf(source)))
        packages.distinctBy(Source::key)
            .groupBy { it.group ?: it.key }
            .values
            .forEach { add(Task(Category.Package, it)) }
        if (files.isNotEmpty()) add(Task(Category.File, files.distinctBy(Source::key)))
    }

    companion object {
        fun summarize(sources: List<Source>): String = when (sources.size) {
            0 -> ""
            1 -> sources.first().label
            else -> sources.first().label + " 等" + sources.size + "项"
        }
    }
}
