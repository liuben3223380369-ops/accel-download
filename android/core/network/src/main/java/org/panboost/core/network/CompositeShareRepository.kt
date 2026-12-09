package org.panboost.core.network

import org.panboost.core.domain.ShareFile
import org.panboost.core.domain.ShareRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 分享链接解析分发器（v5.0.0；v0.3 扩容到 8 家）。
 *
 * 按 URL 域名特征路由到对应实现；v0.3 新增五家**免登录公开分享**
 * 直链（GDrive/Dropbox/OneDrive/Box/Yandex——PublicShareResolver）。
 * 未识别的链接给出支持清单 + 点名网盘提示。
 */
@Singleton
class CompositeShareRepository @Inject constructor(
    private val quark: QuarkShareRepository,
    private val pan123: Pan123ShareRepository,
    private val lanzou: LanzouShareResolver,
    private val publicShares: PublicShareResolver,
) : ShareRepository {

    override suspend fun resolve(shareUrl: String, passcode: String): List<ShareFile> {
        return when {
            Regex("quark\\.cn/s/[A-Za-z0-9]+").containsMatchIn(shareUrl) ->
                quark.resolve(shareUrl, passcode)

            Regex("123pan\\.com/s/[A-Za-z0-9]+").containsMatchIn(shareUrl) ->
                pan123.resolve(shareUrl, passcode)

            Regex("""lanzou[a-z]*\.(?:com|cn)|lanzn\.com""").containsMatchIn(shareUrl) ->
                lanzou.resolve(shareUrl, passcode)

            Regex("""drive\.google\.com/(file/d/|uc\?|open\?)""").containsMatchIn(shareUrl) ->
                publicShares.resolve(shareUrl, "gdrive")

            Regex("""dropbox\.com/(s/|scl/fi/)""").containsMatchIn(shareUrl) ->
                publicShares.resolve(shareUrl, "dropbox")

            Regex("""1drv\.ms/|onedrive\.live\.com/""").containsMatchIn(shareUrl) ->
                publicShares.resolve(shareUrl, "onedrive")

            Regex("""app\.box\.com/s/|box\.com/s/""").containsMatchIn(shareUrl) ->
                publicShares.resolve(shareUrl, "box")

            Regex("""disk\.yandex\.com/d/|yadi\.sk/d/""").containsMatchIn(shareUrl) ->
                publicShares.resolve(shareUrl, "yandex")

            else -> {
                // v0.3：能识别出网盘就点名（如"百度网盘"），避免笼统报错。
                val pan = org.panboost.core.domain.PanCatalog.byShareUrl(shareUrl)
                val target = pan?.let { "「${pan.name}」的" } ?: ""
                throw IllegalArgumentException(
                    "暂不支持${target}分享链接。当前支持：夸克网盘、123云盘、蓝奏云、" +
                            "Google Drive、Dropbox、OneDrive、Box、Yandex（公开分享免登录）"
                )
            }
        }
    }
}
