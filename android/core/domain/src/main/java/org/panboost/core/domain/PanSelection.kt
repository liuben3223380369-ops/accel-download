package org.panboost.core.domain

/**
 * 当前网盘的纯选择规则。
 *
 * 账号账簿是唯一事实来源：当前选中项若仍在可用列表则保持，
 * 否则自动落到第一个已登录网盘；一个都没有时返回空串，
 * 调用方据此显示"请先登录"而不是误打默认网盘接口。
 */
object PanSelection {
    fun resolve(current: String, availableKeys: List<String>): String {
        if (current.isNotBlank() && current in availableKeys) return current
        return availableKeys.firstOrNull().orEmpty()
    }
}
