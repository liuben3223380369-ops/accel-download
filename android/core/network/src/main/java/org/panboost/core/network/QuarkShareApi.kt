package org.panboost.core.network

import okhttp3.ResponseBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query

/**
 * 夸克分享 Web API。
 *
 * v4.2.0 三步流（token → detail → download）在 2026-12 实测已失效：
 * `GET sharepage/download` 三域名全部 404（端点下线）。
 *
 * v8.0.0 改为 2026 真实四步流（沙箱实测 + Ruk1ng001/QuarkDownloader
 * 抓包实锤，见 RESEARCH.md 第八节）：
 * 1. POST /1/clouddrive/share/sharepage/token  → data.stoken
 * 2. GET  /1/clouddrive/share/sharepage/detail → data.list[]（含 share_fid_token）
 * 3. POST /1/clouddrive/share/sharepage/save   → data.task_id（转存到本人网盘）
 * 4. GET  /1/clouddrive/task                    → data.status=2 表示转存完成
 * 5. 复用 QuarkApi.getDownloadUrl（POST /file/download）→ data[].download_url
 *
 * 需登录 Cookie（拦截器自动携带）；Referer=pan.quark.cn。
 * 响应用 ResponseBody + org.json 手解析（与 QuarkApi 同策略）。
 *
 * 注意：第 3 步转存会在用户网盘创建副本（有副作用）——这是 2026 年
 * 服务端强制的取直链前置条件，无 Cookie 时无法绕过。
 */
interface QuarkShareApi {

    @POST("1/clouddrive/share/sharepage/token")
    suspend fun token(
        @Query("pr") pr: String = "ucpro",
        @Query("fr") fr: String = "pc",
        @Body body: okhttp3.RequestBody,
    ): ResponseBody

    @GET("1/clouddrive/share/sharepage/detail")
    suspend fun detail(
        @Query("pr") pr: String = "ucpro",
        @Query("fr") fr: String = "pc",
        @Query("pwd_id") pwdId: String,
        @Query("stoken") stoken: String,
        @Query("pdir_fid") pdirFid: String = "0",
        @Query("_page") page: Int = 1,
        @Query("_size") size: Int = 100,
    ): ResponseBody

    /**
     * v8.0.0：转存分享文件到本人网盘（取直链的前置条件）。
     * body 由 QuarkShareKit.saveBody 构造：
     * {fid_list, fid_token_list, to_pdir_fid, pwd_id, stoken, pdir_fid, scene:"link"}
     */
    @POST("1/clouddrive/share/sharepage/save")
    suspend fun save(
        @Query("pr") pr: String = "ucpro",
        @Query("fr") fr: String = "pc",
        @Body body: okhttp3.RequestBody,
    ): ResponseBody

    /** v8.0.0：轮询转存任务状态；data.status=2 表示成功、3 表示失败。 */
    @GET("1/clouddrive/task")
    suspend fun task(
        @Query("pr") pr: String = "ucpro",
        @Query("fr") fr: String = "pc",
        @Query("task_id") taskId: String,
        @Query("retry_index") retryIndex: Int = 1,
    ): ResponseBody

    companion object {
        /** 提取码参数：?code=xxx / &pwd=xxx / #xxxx（v3.2.8 _share_key） */
        const val SHARE_URL_PATTERN = "quark\\.cn/s/([A-Za-z0-9]+)"
    }
}
