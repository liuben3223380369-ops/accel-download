package org.panboost.core.domain

/**
 * 递归目录遍历器（v8.2.0 整夹下载）。
 *
 * 网盘里"文件夹"是逻辑容器、没有单一直链——整夹下载必须先展开出
 * 每个文件，逐条取直链、逐个入队，并在本地按原目录结构落盘。本类负责
 * "展开"这一段：BFS 递归调用仓库的 [listFiles]，为每个文件算出相对路径。
 *
 * ## 为什么用 lambda 而不是注入仓库
 *
 * 保持在 :core:domain 里纯逻辑、可单测：调用方传入
 * `{ fid -> repo.listFiles(fid) }`，夸克/UC/天翼/蓝奏/百度五家都实现了
 * listFiles，因此遍历器**不挑网盘**——这正是"不只适配夸克"的落点。
 *
 * ## 防护
 *
 * 网盘目录可能极深或有循环（软链/快捷方式），且有用户一次选整个盘的风险。
 * 因此设 [MAX_DEPTH] 与 [MAX_FILES] 双上限，超限即停并标记 [truncated]，
 * UI 可提示"仅下载前 N 个文件"。
 */
object FolderCrawler {

    const val MAX_DEPTH = 16
    const val MAX_FILES = 500

    /** 展开出的一个文件 + 它在文件夹内的相对路径（含子目录，用 / 分隔）。 */
    data class DiscoveredFile(
        val file: DriveFile,
        val relativePath: String,
    )

    data class Result(
        val files: List<DiscoveredFile>,
        val truncated: Boolean,
        val error: String? = null,
    )

    /**
     * 递归展开 [rootFid] 下的所有文件。
     *
     * @param rootFid 用户点"下载文件夹"时该文件夹的 fid
     * @param listFiles 仓库的列目录能力；抛异常会被捕获并放入 [Result.error]
     */
    suspend fun crawl(
        rootFid: String,
        listFiles: suspend (String) -> List<DriveFile>,
    ): Result {
        val out = ArrayList<DiscoveredFile>()
        var truncated = false
        var error: String? = null
        // BFS：三元组 = (fid, 相对路径前缀, 当前深度)
        val queue = ArrayDeque<Triple<String, String, Int>>()
        queue.add(Triple(rootFid, "", 0))

        while (queue.isNotEmpty()) {
            if (out.size >= MAX_FILES) {
                truncated = true
                break
            }
            val (fid, prefix, depth) = queue.removeFirst()
            val children = try {
                listFiles(fid)
            } catch (e: Exception) {
                error = e.message?.take(80) ?: "列目录失败"
                break
            }
            for (child in children) {
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDir) {
                    if (depth + 1 < MAX_DEPTH) {
                        queue.add(Triple(child.fid, rel, depth + 1))
                    } else {
                        truncated = true
                    }
                } else {
                    out.add(DiscoveredFile(child, sanitize(rel)))
                    if (out.size >= MAX_FILES) {
                        truncated = true
                        break
                    }
                }
            }
        }
        return Result(out, truncated, error)
    }

    /**
     * 相对路径净化：去掉会导致落盘越界/MediaStore 拒绝的字符。
     * 目录段用 / 连接；丢弃空段和 "."/".."，替换非法字符。
     */
    fun sanitize(relative: String): String {
        val parts = relative.split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .map { seg ->
                seg.map { c ->
                    if (c in ILLEGAL || c.code < 32) '_' else c
                }.joinToString("")
            }
        return parts.joinToString("/")
    }

    /**
     * 从"含文件名的相对路径"里取出目录部分（去掉最后一段）。
     * 如 "剧集/第1集.mp4" → "剧集"；"视频.mp4" → ""。
     * Worker 用它把 subDir 传给落盘 writer，文件名单独传。
     */
    fun dirPart(relativePath: String): String {
        if (relativePath.isBlank()) return ""
        val idx = relativePath.lastIndexOf('/')
        return if (idx <= 0) "" else relativePath.substring(0, idx)
    }

    private val ILLEGAL = setOf('\\', ':', '*', '?', '"', '<', '>', '|')
}
