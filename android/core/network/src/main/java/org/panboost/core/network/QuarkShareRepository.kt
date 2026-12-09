package org.panboost.core.network

import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.panboost.core.domain.ShareFile
import org.panboost.core.domain.ShareRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 夸克分享仓库实现。
 *
 * v8.0.0 五步流（2026 实测 + Go 抓包实锤，见 RESEARCH.md 8.4）：
 * token（pwd_id+passcode→stoken）→ detail（文件列表 fid+share_fid_token）
 * → save（转存到本人网盘→task_id）→ task 轮询（status=2 完成）
 * → POST /file/download（复用网盘路径取直链）。
 *
 * 旧版第 3 步 `GET sharepage/download` 已在 2026-12 全部 404 下线，
 * 服务端现强制"先转存再取直链"，且全程需登录 Cookie。转存会在用户
 * 网盘创建副本（写入根目录），这是服务端约束，无 Cookie 无法绕过。
 *
 * 登录态由拦截器携带 Cookie；code!=0 的"需登录"错误码
 * （4100805/4101202）映射为友好提示。链接内提取码自动识别，
 * 手输提取码优先。
 */
@Singleton
class QuarkShareRepository @Inject constructor(
    private val api: QuarkShareApi,
    private val driveApi: QuarkApi,
    private val fidsBody: FidsBodyFactory,
) : ShareRepository {

    override suspend fun resolve(shareUrl: String, passcode: String): List<ShareFile> {
        val key = extractKey(shareUrl)
            ?: throw IllegalArgumentException("无法从链接提取分享码（需 quark.cn/s/xxxx 格式）")
        val code = passcode.ifBlank { extractPasscode(shareUrl) }

        // 1. token → stoken
        val tokenBody = """{"pwd_id":"$key","passcode":"$code"}"""
            .toRequestBody("application/json".toMediaType())
        val tokenResp = api.token(body = tokenBody).string()
        val tokenJson = JSONObject(tokenResp)
        checkShareCode(tokenJson, "分享令牌获取失败")
        val stoken = tokenJson.optJSONObject("data")?.optString("stoken").orEmpty()
        require(stoken.isNotEmpty()) { "接口未返回 stoken" }

        // 2. detail → 文件列表（含 share_fid_token；只取文件不展开文件夹）
        val detailResp = api.detail(pwdId = key, stoken = stoken).string()
        val detailJson = JSONObject(detailResp)
        checkShareCode(detailJson, "文件列表获取失败")
        val list = detailJson.optJSONObject("data")?.optJSONArray("list")
            ?: return emptyList()
        val items = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
            .filter { !it.optBoolean("dir") && it.optString("fid").isNotEmpty() }
        if (items.isEmpty()) {
            throw IllegalStateException("分享内没有可直接下载的文件（空分享或文件夹分享）")
        }

        // 3. save → 转存到本人网盘，拿 task_id（2026 取直链前置条件）
        val fidList = items.map { it.optString("fid") }
        val tokenList = items.map { it.optString("share_fid_token") }
        val saveBody = QuarkShareKit.saveBody(key, stoken, fidList, tokenList)
            .toRequestBody("application/json".toMediaType())
        val saveResp = api.save(body = saveBody).string()
        val saveJson = JSONObject(saveResp)
        checkShareCode(saveJson, "转存分享文件失败")
        val taskId = QuarkShareKit.taskId(saveResp)
        require(taskId.isNotEmpty()) { "转存未返回 task_id（可能需要登录或空间不足）" }

        // 4. task 轮询 → 转存完成（最多 10 次 × 300ms）
        waitTransfer(taskId)

        // 5. POST /file/download → 逐文件直链（复用网盘路径的已验证实现）
        return items.map { item ->
            val fid = item.optString("fid")
            val dlResp = driveApi.getDownloadUrl(body = fidsBody.create(fid)).string()
            val url = QuarkShareKit.downloadUrl(dlResp)
            require(url.startsWith("http")) {
                "未取得直链: ${item.optString("file_name")}（转存已完成，请确认已登录夸克）"
            }
            ShareFile(
                name = item.optString("file_name").ifEmpty { "quark.bin" },
                size = item.optLong("size"),
                url = url,
            )
        }
    }

    /** 轮询转存任务；status=2 成功、3 失败、0/1 进行中。 */
    private suspend fun waitTransfer(taskId: String) {
        repeat(MAX_TASK_POLL) { attempt ->
            val resp = api.task(taskId = taskId, retryIndex = attempt + 1).string()
            when (QuarkShareKit.taskState(resp)) {
                QuarkShareKit.TaskState.SUCCESS -> return
                QuarkShareKit.TaskState.FAILED ->
                    throw IllegalStateException("转存任务失败（task_id=$taskId）")
                QuarkShareKit.TaskState.RUNNING,
                QuarkShareKit.TaskState.UNKNOWN -> delay(TASK_POLL_MS)
            }
        }
        throw IllegalStateException("转存任务超时（${MAX_TASK_POLL * TASK_POLL_MS}ms 未完成）")
    }

    /** 分享 key：quark.cn/s/([A-Za-z0-9]+)。 */
    private fun extractKey(url: String): String? {
        val m = Regex(QuarkShareApi.SHARE_URL_PATTERN).find(url)
        return m?.groupValues?.get(1)
    }

    /** 链接内提取码：?code= / &pwd= / #4~8 位。 */
    private fun extractPasscode(url: String): String {
        val m = Regex("[?&](?:code|pwd)=([A-Za-z0-9]+)").find(url)
            ?: Regex("#([A-Za-z0-9]{4,8})$").find(url)
        return m?.groupValues?.get(1).orEmpty()
    }

    private fun checkShareCode(root: JSONObject, what: String) {
        val code = root.optInt("code", 0)
        if (code == 0) return
        val msg = root.optString("message")
        if (code == 4100805 || code == 4101202 || msg.contains("登录")) {
            throw IllegalStateException(
                "夸克分享解析需登录 Cookie：请到「账号」页登录夸克"
            )
        }
        throw IllegalStateException("$what: ${msg.ifEmpty { "$code" }}")
    }

    private companion object {
        const val MAX_TASK_POLL = 10
        const val TASK_POLL_MS = 300L
    }
}
