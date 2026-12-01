// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import org.junit.Assert.assertEquals
import org.junit.Test

class TransferOutcomeTest {
    @Test fun cancellationWinsOverFailureAndSuccess() {
        val result = TransferOutcome.of("微信", cancelled = true, failure = "网络中断", success = "成功导入")
        assertEquals(TransferOutcome.Status.CANCELLED, result.status)
        assertEquals("已中止 微信", result.detail)
    }

    @Test fun failureKeepsSpecificLabel() {
        val result = TransferOutcome.of("app.apk", cancelled = false, failure = "INSTALL_FAILED_MISSING_SHARED_LIBRARY", success = "")
        assertEquals(TransferOutcome.Status.FAILED, result.status)
        assertEquals("app.apk：INSTALL_FAILED_MISSING_SHARED_LIBRARY", result.detail)
    }

    @Test fun successKeepsCallerSummary() {
        val result = TransferOutcome.of("photo.jpg 等3个文件", cancelled = false, failure = null, success = "成功导入 photo.jpg 等3个文件")
        assertEquals(TransferOutcome.Status.SUCCESS, result.status)
        assertEquals("成功导入 photo.jpg 等3个文件", result.detail)
    }
}
