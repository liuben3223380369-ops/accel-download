package org.panboost.core.network

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QuarkShareKit 纯函数单测（v8.0.0）。
 *
 * 端到端链路需用户 Cookie 无法在沙箱全测，故把协议层逻辑
 * （转存 body / task 状态 / 直链提取）用 2026-12 实测抓包样本覆盖。
 */
class QuarkShareKitTest {

    @Test
    fun saveBody_containsAllRequiredFields() {
        val body = JSONObject(
            QuarkShareKit.saveBody(
                pwdId = "caacc35247ec",
                stoken = "STOKEN123",
                fidList = listOf("fidA", "fidB"),
                fidTokenList = listOf("tokA", "tokB"),
            )
        )
        assertEquals("link", body.optString("scene"))
        assertEquals("caacc35247ec", body.optString("pwd_id"))
        assertEquals("STOKEN123", body.optString("stoken"))
        assertEquals("0", body.optString("to_pdir_fid"))
        assertEquals("0", body.optString("pdir_fid"))
        assertEquals(2, body.optJSONArray("fid_list")!!.length())
        assertEquals("fidB", body.optJSONArray("fid_list")!!.optString(1))
        assertEquals("tokA", body.optJSONArray("fid_token_list")!!.optString(0))
    }

    @Test
    fun saveBody_tokenListMatchesFidOrder() {
        val body = JSONObject(
            QuarkShareKit.saveBody("p", "s", listOf("f1", "f2", "f3"), listOf("t1", "t2", "t3"))
        )
        val fids = body.optJSONArray("fid_list")!!
        val toks = body.optJSONArray("fid_token_list")!!
        for (i in 0 until 3) {
            assertEquals(fids.optString(i).replace("f", "t"), toks.optString(i))
        }
    }

    @Test
    fun taskId_extractsFromSaveResponse() {
        val json = """{"status":200,"code":0,"data":{"task_id":"TASK-9988","task_type":1}}"""
        assertEquals("TASK-9988", QuarkShareKit.taskId(json))
    }

    @Test
    fun taskId_malformed_returnsEmpty() {
        assertEquals("", QuarkShareKit.taskId("not json"))
        assertEquals("", QuarkShareKit.taskId("""{"code":500}"""))
    }

    @Test
    fun taskState_status2_isSuccess() {
        val json = """{"code":0,"data":{"status":2,"task_title":"转存完成"}}"""
        assertEquals(QuarkShareKit.TaskState.SUCCESS, QuarkShareKit.taskState(json))
    }

    @Test
    fun taskState_status3_isFailed() {
        assertEquals(
            QuarkShareKit.TaskState.FAILED,
            QuarkShareKit.taskState("""{"code":0,"data":{"status":3}}""")
        )
    }

    @Test
    fun taskState_status0and1_areRunning() {
        assertEquals(
            QuarkShareKit.TaskState.RUNNING,
            QuarkShareKit.taskState("""{"code":0,"data":{"status":0}}""")
        )
        assertEquals(
            QuarkShareKit.TaskState.RUNNING,
            QuarkShareKit.taskState("""{"code":0,"data":{"status":1}}""")
        )
    }

    @Test
    fun taskState_nonZeroCode_isFailed() {
        assertEquals(
            QuarkShareKit.TaskState.FAILED,
            QuarkShareKit.taskState("""{"code":41030,"message":"账户异常","data":{}}""")
        )
    }

    @Test
    fun downloadUrl_extractsFromDataArray() {
        // 2026 实测形态：data 为数组，元素含 download_url
        val json = """{"status":200,"code":0,"data":[
            {"fid":"f1","file_name":"a.zip","download_url":"https://dl.quark.cn/a?sign=x"},
            {"fid":"f2","file_name":"b.zip","download_url":""}
        ]}"""
        assertEquals("https://dl.quark.cn/a?sign=x", QuarkShareKit.downloadUrl(json))
    }

    @Test
    fun downloadUrl_skipsNonHttpAndEmpty() {
        val json = """{"code":0,"data":[
            {"download_url":""},
            {"download_url":"ftp://bad"},
            {"download_url":"https://ok.example/f"}
        ]}"""
        assertEquals("https://ok.example/f", QuarkShareKit.downloadUrl(json))
    }

    @Test
    fun downloadUrl_requireLogin_returnsEmpty() {
        // 401 require login：无 download_url
        val json = """{"status":401,"code":31001,"message":"require login [guest]","data":{}}"""
        assertEquals("", QuarkShareKit.downloadUrl(json))
    }

    @Test
    fun downloadUrl_malformed_returnsEmpty() {
        assertEquals("", QuarkShareKit.downloadUrl("garbage"))
    }
}
