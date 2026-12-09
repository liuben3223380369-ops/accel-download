package org.panboost.core.network

/**
 * 蓝奏云 acw_sc__v2 反爬挑战求解（v0.11——OpenList lanzou/help.go
 * CalcAcwScV2 逐行移植）。
 *
 * 页面被过多访问或其他情况下，蓝奏有时先返回一个 JS 加密页：
 * 页面内含 `arg1='XXXX'`，浏览器端 JS 计算出 acw_sc__v2 写入
 * Cookie 后重访同一 URL 才给正常内容。OkHttp 不会执行 JS——
 * 服务端只见到「收到挑战却没带答案的下一个请求」，于是反复
 * 卡在挑战页（用户观感：蓝奏「无法登录」/列表偶尔全空）。
 *
 * 算法（OpenList 实证）：arg1 按 BOX 置换表重排 → 与固定掩码
 * 逐字节异或 → hex 字符串即 Cookie acw_sc__v2 的值。
 */
object AcwScV2 {

    private val ARG1 = Regex("arg1='([0-9A-Z]+)'")
    private const val MASK = "3000176000856006061501533003690027800375"
    private val BOX =
        intArrayOf(6, 28, 34, 31, 33, 18, 30, 23, 9, 8, 19, 38, 17, 24, 0, 5,
            32, 21, 10, 22, 25, 14, 15, 3, 16, 27, 13, 35, 2, 29, 11, 26,
            4, 36, 1, 39, 37, 7, 20, 12)

    /** 从 HTML 中提取挑战参数 arg1（无挑战返回 null）。 */
    fun arg1Of(html: String): String? =
        ARG1.find(html)?.groupValues?.get(1)

    /** 由 arg1 计算 acw_sc__v2 Cookie 值。 */
    fun solve(arg1: String): String {
        val unboxed = CharArray(arg1.length)
        for ((i, j) in BOX.withIndex()) {
            if (i < arg1.length && j < unboxed.size) unboxed[j] = arg1[i]
        }
        val a = unboxed.concatToString().hexToBytes()
        val b = MASK.hexToBytes()
        val n = minOf(a.size, b.size)
        val out = ByteArray(n) { (a[it].toInt() xor b[it].toInt()).toByte() }
        return out.joinToString("") { "%02x".format(it) }
    }

    private fun String.hexToBytes(): ByteArray =
        ByteArray(length / 2) { idx ->
            val hi = this[idx * 2].digitToIntOrNull(16) ?: 0
            val lo = this[idx * 2 + 1].digitToIntOrNull(16) ?: 0
            ((hi shl 4) or lo).toByte()
        }
}
