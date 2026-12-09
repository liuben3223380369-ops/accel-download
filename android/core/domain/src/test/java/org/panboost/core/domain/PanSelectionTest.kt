package org.panboost.core.domain

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v0.3：网盘页默认选择规则单测。
 *
 * 修复前硬编码 quark，导致"只登录百度却去请求夸克 → 401"。
 */
class PanSelectionTest {

    @Test
    fun keepsCurrentWhenStillAvailable() {
        assertEquals("baidu", PanSelection.resolve("baidu", listOf("baidu", "quark")))
    }

    @Test
    fun fallsBackToFirstAvailableWhenCurrentMissing() {
        assertEquals("baidu", PanSelection.resolve("quark", listOf("baidu")))
    }

    @Test
    fun noAvailablePan_returnsBlank() {
        assertEquals("", PanSelection.resolve("quark", emptyList()))
    }

    @Test
    fun blankCurrent_picksFirstAvailable() {
        assertEquals("uc", PanSelection.resolve("", listOf("uc", "quark")))
    }
}
