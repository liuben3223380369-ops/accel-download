package org.panboost.core.network

import org.panboost.core.domain.DriveRepository
import org.panboost.core.domain.DriveRepositoryProvider
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 网盘仓库工厂实现（v7.5.0）。
 *
 * 与 HomeViewModel 的 when 选择保持同一张映射表；新增网盘时两处
 * 同步即可。未接入的网盘返回 null，调用方（直链刷新）按"不可刷新"
 * 降级处理。
 *
 * v0.4：新增 alipan/xunlei/pan123 三家 Token 会话仓库。
 */
@Singleton
class DriveRepositoryProviderImpl @Inject constructor(
    private val quark: QuarkDriveRepository,
    private val uc: UcDriveRepository,
    private val tianyi: TianyiDriveRepository,
    private val lanzou: LanzouDriveRepository,
    private val baidu: BaiduDriveRepository,
    private val alipan: AliDriveRepository,
    private val xunlei: XunleiDriveRepository,
    private val pan123: Pan123DriveRepository,
) : DriveRepositoryProvider {

    override fun forPan(panKey: String): DriveRepository? =
        when (panKey.trim().lowercase()) {
            "quark" -> quark
            "uc" -> uc
            "tianyi" -> tianyi
            "lanzou" -> lanzou
            "baidu" -> baidu
            "alipan" -> alipan
            "xunlei" -> xunlei
            "pan123" -> pan123
            else -> null
        }
}
