package org.panboost.core.domain

/**
 * 网盘清单（v0.11：砍掉 10 家未接入浏览的占位网盘——只留
 * 已实现「登录 → 浏览 → 下载」全链路的 8 家。免登录分享解析
 * （GDrive/Dropbox/OneDrive/Box/Yandex 公开直链）不依赖本目录，
 * CompositeShareRepository 独立路由，能力不受影响）。
 *
 * 数据驱动的静态目录：账号页宫格 / 通用登录屏 / 登录态判定
 * 全部从这里取数，新增网盘只改本文件。
 *
 * authKeys：登录成功特征 Cookie 键（全部命中才判"已登录"；
 * 空 = Cookie 无特征键）。
 *
 * tokenKeys（v0.4）：登录态存 localStorage 的网盘——WebView 登录
 * 完成后读取这些键（阿里 = token：JSON 含 refresh_token；123 =
 * authorToken：JWT）写入账簿，仓库用 Token 调 API。非空即代表
 * 该网盘走 Token 通道，Cookie 只作辅助。
 */
data class PanInfo(
    val key: String,
    val name: String,
    val loginUrl: String,
    val homeUrl: String,
    val domains: List<String>,
    val authKeys: List<String>,
    val sharePatterns: List<String>,
    val tokenKeys: List<String> = emptyList(),
)

object PanCatalog {

    val all: List<PanInfo> = listOf(
        PanInfo(
            "quark", "夸克网盘",
            "https://pan.quark.cn/", "https://pan.quark.cn/web/drive",
            listOf("quark.cn"),
            listOf("__uid", "__pus", "__puus"),
            listOf("pan.quark.cn/s/"),
        ),
        PanInfo(
            "uc", "UC网盘",
            "https://drive.uc.cn/", "https://drive.uc.cn/",
            listOf("uc.cn", "pc-api.uc.cn"),
            listOf("__pus", "__puus"),
            listOf("drive.uc.cn/s/"),
        ),
        PanInfo(
            "baidu", "百度网盘",
            "https://passport.baidu.com/v2/?login", "https://pan.baidu.com/disk/main",
            listOf("baidu.com", "pan.baidu.com", "passport.baidu.com"),
            listOf("BDUSS", "STOKEN"),
            listOf("pan.baidu.com/s/"),
        ),
        PanInfo(
            "alipan", "阿里云盘",
            "https://www.alipan.com/drive/", "https://www.alipan.com/drive/",
            listOf("alipan.com", "aliyundrive.com"),
            emptyList(),
            listOf("alipan.com/s/", "aliyundrive.com/s/"),
            // v0.4：Web 端登录态在 localStorage.token（JSON，含 refresh_token）
            listOf("token"),
        ),
        PanInfo(
            "tianyi", "天翼云盘",
            "https://cloud.189.cn/web/", "https://cloud.189.cn/web/",
            listOf("189.cn", "api.cloud.189.cn"),
            listOf("COOKIE_LOGIN_USER"),
            listOf("cloud.189.cn/t/", "189.cn/t/"),
        ),
        PanInfo(
            "xunlei", "迅雷云盘",
            "https://pan.xunlei.com/", "https://pan.xunlei.com/",
            listOf("xunlei.com", "pan.xunlei.com"),
            emptyList(),
            listOf("pan.xunlei.com/s/"),
            // v0.4：Web 端登录态在 localStorage credentials_<clientId>
            //（JSON，含 access_token/refresh_token/captcha/deviceid）
            listOf("credentials"),
        ),
        PanInfo(
            "pan123", "123云盘",
            "https://www.123pan.com/", "https://www.123pan.com/",
            listOf("123pan.com"),
            emptyList(),
            listOf("123pan.com/s/"),
            // v0.4：Web 端登录态在 localStorage.authorToken（JWT）
            listOf("authorToken"),
        ),
        PanInfo(
            "lanzou", "蓝奏云",
            // v7.1.0：登录 URL 改主页面（pc.woozooo.com——doupload API 的
            // Cookie 会话域；OpenList BaseUrl 实证)
            "https://pc.woozooo.com/", "https://pc.woozooo.com/",
            listOf("lanzou.com", "lanzoux.com", "woozooo.com"),
            emptyList(),
            listOf(
                "lanzou.com/", "lanzoua.com/", "lanzoub.com/",
                "lanzouc.com/", "lanzoud.com/", "lanzoue.com/",
                "lanzouf.com/", "lanzoug.com/", "lanzouh.com/",
                "lanzoui.com/", "lanzouj.com/", "lanzouk.com/",
                "lanzoul.com/", "lanzoum.com/", "lanzoun.com/",
                "lanzouo.com/", "lanzoup.com/", "lanzouq.com/",
                "lanzour.com/", "lanzous.com/", "lanzout.com/",
                "lanzouu.com/", "lanzouv.com/", "lanzouw.com/",
                "lanzoux.com/", "lanzouy.com/", "lanzouz.com/",
                "lanzn.com/", "woozooo.com/",
            ),
        ),
    )

    fun byKey(key: String): PanInfo? = all.firstOrNull { it.key == key }

    fun byShareUrl(url: String): PanInfo? =
        all.firstOrNull { pan -> pan.sharePatterns.any { url.contains(it) } }
}
