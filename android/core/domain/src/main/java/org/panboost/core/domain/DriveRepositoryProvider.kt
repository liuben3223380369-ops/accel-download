package org.panboost.core.domain

/**
 * 网盘仓库工厂（v7.5.0：直链刷新用）。
 *
 * 下载 Worker 拿到的是"某网盘某文件"的直链，直链过期时需要**回到
 * 原网盘重新解析**——但 Worker 处于 :core:data，不应认识五家具体
 * 实现。本接口把"panKey → DriveRepository"的选择收敛到 :core:network，
 * 数据层只依赖抽象（模块边界不变：feature → domain ← data/network）。
 */
interface DriveRepositoryProvider {
    /** 返回该网盘的仓库；未接入（无浏览/直链能力）返回 null。 */
    fun forPan(panKey: String): DriveRepository?
}
