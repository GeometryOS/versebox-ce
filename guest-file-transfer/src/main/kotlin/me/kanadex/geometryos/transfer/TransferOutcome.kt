// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

/*
 * 把一次导入任务的中止、失败与成功折叠成记录状态，调用方不再自己写分支。
 */
object TransferOutcome {
    enum class Status { SUCCESS, FAILED, CANCELLED }

    data class Result(val status: Status, val detail: String)

    fun of(label: String, cancelled: Boolean, failure: String?, success: String): Result = when {
        cancelled -> Result(Status.CANCELLED, "已中止 " + label)
        failure != null -> Result(Status.FAILED, label + "：" + failure)
        else -> Result(Status.SUCCESS, success)
    }
}
