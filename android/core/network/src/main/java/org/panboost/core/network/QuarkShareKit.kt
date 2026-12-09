package org.panboost.core.network

import org.json.JSONArray
import org.json.JSONObject

/**
 * 夸克分享链路纯函数工具（v8.0.0）。
 *
 * 把"转存请求体构造 / 任务状态解析 / 直链提取"做成无副作用纯函数，
 * 这样即便端到端链路需要用户 Cookie（沙箱无法全链路实测），
 * 协议层逻辑仍可用 JVM 单测覆盖（对齐 CookieKit 的设计）。
 *
 * 规格来源：Ruk1ng001/QuarkDownloader（Go）实锤抓包 + 2026-12 沙箱实测，
 * 见 RESEARCH.md 第八节。
 */
object QuarkShareKit {

    /**
     * 构造转存请求体（POST sharepage/save）。
     *
     * @param fidList      detail 里的文件 fid 列表
     * @param fidTokenList detail 里对应的 share_fid_token 列表（顺序一一对应）
     */
    fun saveBody(
        pwdId: String,
        stoken: String,
        fidList: List<String>,
        fidTokenList: List<String>,
        toPdirFid: String = "0",
    ): String {
        val fids = JSONArray().apply { fidList.forEach { put(it) } }
        val tokens = JSONArray().apply { fidTokenList.forEach { put(it) } }
        return JSONObject()
            .put("fid_list", fids)
            .put("fid_token_list", tokens)
            .put("to_pdir_fid", toPdirFid)
            .put("pwd_id", pwdId)
            .put("stoken", stoken)
            .put("pdir_fid", "0")
            .put("scene", "link")
            .toString()
    }

    /** 从 save 响应提取 task_id；失败返回空串。 */
    fun taskId(json: String): String {
        return try {
            JSONObject(json).optJSONObject("data")?.optString("task_id").orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 任务状态（GET /task 的 data.status）。
     * 0/1=进行中，2=成功，3=失败；其余按失败处理。
     */
    enum class TaskState { RUNNING, SUCCESS, FAILED, UNKNOWN }

    fun taskState(json: String): TaskState {
        return try {
            val root = JSONObject(json)
            if (root.optInt("code", -1) != 0) return TaskState.FAILED
            when (root.optJSONObject("data")?.optInt("status", -1)) {
                2 -> TaskState.SUCCESS
                3 -> TaskState.FAILED
                0, 1 -> TaskState.RUNNING
                else -> TaskState.UNKNOWN
            }
        } catch (_: Exception) {
            TaskState.UNKNOWN
        }
    }

    /**
     * 从 POST /file/download 响应提取直链。
     * 响应形态：data 为数组 [{fid, file_name, download_url, ...}]，
     * 复用 CookieKit 的稳健解析（兼容 data 为对象/数组的两种形态）。
     */
    fun downloadUrl(json: String): String {
        return try {
            val root = JSONObject(json)
            if (root.optInt("code", -1) != 0 && root.optInt("status", 200) != 200) {
                return ""
            }
            val data = root.opt("data")
            when (data) {
                is JSONArray -> {
                    for (i in 0 until data.length()) {
                        val u = data.optJSONObject(i)?.optString("download_url").orEmpty()
                        if (u.startsWith("http")) return u
                    }
                    ""
                }
                is JSONObject -> {
                    val u = data.optString("download_url")
                    if (u.startsWith("http")) u else ""
                }
                else -> ""
            }
        } catch (_: Exception) {
            ""
        }
    }
}
