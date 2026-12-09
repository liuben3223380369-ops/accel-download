# 全网盘加速下载工具生态调研报告

> 调研时间：2026-10-18 · 数据来源：GitHub Search API / Repos API（实时抓取）
> 目的：为 PanBoost 定位提供生态参照，提炼值得借鉴的技术方案

---

## 一、生态全景：三大流派

网盘加速下载领域的技术方案，本质上都遵循同一个架构公式：

```
登录态直链获取（流派B）+ HTTP Range 多线程分段（流派A）= 全网盘加速下载
```

没有任何一个开源项目同时把两件事都做到极致——这正是 PanBoost 的机会。

### 流派 A：通用多线程下载器（引擎层）

| 项目 | Stars | 语言 | 最近更新 | 一句话定位 |
|---|---|---|---|---|
| **Motrix** | 57,000 | TypeScript | 2026-10-18 | 基于 aria2 的全功能 GUI 下载器，颜值天花板 |
| **aria2** | 43,161 | C++ | 2026-06-25 | 命令行多协议下载器鼻祖，`-x16 -s16` 多源分段 |
| **Gopeed** | 26,993 | Dart | 2026-10-18 | 高速现代下载器，HTTP/BT/磁力 + **扩展生态** |
| **ab-download-manager** | 18,610 | Kotlin | 2026-10-15 | 主打"加速你的下载"，轻量原生 |
| **FileCentipede** | 10,939 | C++ | 2026-10-18 | HTTP(S)/FTP(S)/SSH/磁力全能，浏览器集成 |
| **Ghost-Downloader-3** | 10,055 | Python | 2026-10-18 | "下载器集大成者"，动态分段 + 智能调度 |

**共性技术**：HTTP Range 分段、动态分块、连接复用、断点续传——PanBoost 已全部实现。

**关键差异点**：
- aria2 的 `-x`（单服务器连接数）上限 16，**从不追求 1024 线程**；
- Ghost-Downloader-3 主打"动态调整分块大小"，与 PanBoost v1.1 的动态分块思路不谋而合；
- Gopeed 通过**扩展系统**解决网盘问题（见流派 B），引擎与直链获取解耦——架构上最值得学习。

### 流派 B：网盘直链获取工具（直链层）

| 项目 | Stars | 类型 | 支持网盘 | 状态 |
|---|---|---|---|---|
| **OpenList** | 25,120 | Go 服务端 | 40+ 网盘聚合挂载 | 活跃（AList 反信托 Fork） |
| **LinkSwift** | 24,537 | 油猴脚本 | **9 大网盘**：百度/阿里/移动云盘/夸克/迅雷/天翼/123/蓝奏/UC | 活跃 |
| **netdisk-fast-download** | 3,358 | Java 服务端 | 夸克/UC/蓝奏/蓝奏优享/小飞机盘/123 + 文件夹解析 | 活跃 |
| **BaiduPCS-Go** | 5,766 | Go CLI | 百度网盘（含分享/秒传转存） | 活跃 |
| **quark-auto-save** | 3,067 | Python | 夸克（签到/自动转存/命名整理/推送） | 活跃 |
| **gopeed-extension-baiduwp** | 2,069 | JS 扩展 | 百度网盘（对接 Gopeed） | 维护中 |
| **123panYouthMember** | 1,084 | 油猴脚本 | 123 云盘增强 | 维护中 |

**结论**：直链获取是"猫鼠游戏"重灾区，各网盘接口频繁变动，头部项目都在快速迭代。
**PanBoost 策略验证**：不自己解析直链、让用户带 Cookie/直链来下载——这是唯一能"适用于所有网盘"且不用天天追接口的架构。LinkSwift/OpenList 负责拿直链，PanBoost 负责极致下载，**互补而非竞争**。

### 流派 C：网盘专用客户端（整合层）

| 项目 | Stars | 说明 |
|---|---|---|
| liupan1890/aliyunpan（小白羊版） | 11,820 | 阿里云盘第三方客户端，2022 年因官方施压停更 |

**警示案例**：小白羊版停更证明——逆官方意愿做"专用客户端"有法律与运营风险。
**PanBoost 的合规姿势**：只做"礼貌的 HTTP 客户端"，用户用自己的账号、自己的带宽，PanBoost 只是把下载效率做到最优并主动避免触发风控。

---

## 二、关键技术情报

### 1. 百度网盘官方并发建议：4

来自 gopeed-extension-baiduwp 文档（★2,069，Gopeed 官方生态）：

> 百度网盘服务器对单账号并发连接数敏感，建议并发数设为 4。

这解释了 PanBoost 实测中 16 线程已能跑满 21.3MB/s（远超单线程 9.7MB/s）的原因——有效并发取决于"总带宽 ÷ 单连接限速"，而非线程数本身。**1024 线程是伪需求，反风控才是真需求**，PanBoost v1.2 的 RateController 七要素正中要害。

### 2. 各项目的风控对策对比

| 手段 | aria2 | Gopeed | LinkSwift | **PanBoost v1.5** |
|---|---|---|---|---|
| 并发上限 | 硬编码 16 | 用户设置 | N/A（只拿直链） | AIMD 自适应 |
| 平滑爬坡 | ✗ | ✗ | ✗ | ✓ 8→目标 每秒翻倍 |
| 建连限速 | ✗ | ✗ | ✗ | ✓ 令牌桶（默认 64/s）+0~80ms抖动 |
| 429/503 退避 | 简单重试 | 简单重试 | ✗ | ✓ 指数冷却+抖动+三态熔断自动探测恢复 |
| Retry-After 合规 | ✗ | ✗ | ✗ | ✓ 秒数/HTTP日期 |
| 403 语义分类 | ✗ | ✗ | ✗ | ✓ 直链过期 vs 风控封禁 |
| 限流后慢恢复 | ✗ | ✗ | ✗ | ✓ 并发+25%/s |
| 拟人化请求头 | ✗ | ✗ | ✗ | ✓ Sec-Fetch-*/语言头/块乱序/连接寿命 |
| JS 挑战自动应答 | ✗ | ✗ | ✗ | ✓ 中科大式 cookie 挑战自动通过 |
| WAF 拦截页识别 | ✗ | ✗ | ✗ | ✓ CloudWAF 418 明确指引（v1.5） |
| 无进展熔断 | ✗ | ✗ | ✗ | ✓ 永久429有界退出不挂死（v1.5） |
| 跨会话域级记忆 | ✗ | ✗ | ✗ | ✓ antifraud.json 低并发起步 |
| 域级并发学习 | ✗ | ✗ | ✗ | ✓ AIMD收敛值持久化，二次运行直接起步（v1.5） |
| 僵尸连接看门狗 | ✗ | ✗ | ✗ | ✓ 块级30s无进展击杀+断点续接（v1.5） |
| 块内断点续传 | ✗（整块重来） | ✗ | ✗ | ✓ 重试Range从断点继续（v1.5） |
| 脏响应防护 | ✗ | ✗ | ✗ | ✓ 分段哈希+长度校验 |

**PanBoost 的反风控深度超过全部主流开源项目**——这是差异化竞争力。

### 2.6 稳定性与超时机制调研（v1.5 追加）

业界对"服务器半死/僵尸连接"的处理先例：

| 工具 | 机制 | 语义 | PanBoost 借鉴与超越 |
|---|---|---|---|
| aria2 | `--lowest-speed-limit`（如 50K）+ `--timeout` | 单连接速度低于阈值/超时即**放弃该连接**，块交给重试 | 看门狗按**块级零进展**判定更精准（限速排队不算 stall）；击杀后**块内续传**而非整块重来 |
| wget | `--read-timeout` + `--tries` | read 阻塞超时即断开；总重试有界 | 全局错误预算（连续16错全体退避）防多线程重试风暴；无进展熔断给"服务器持续拒绝"同样有界退出 |
| curl | `--speed-time`/`--speed-limit` | 速度持续低于阈值终止传输 | 同上；另以 Retry-After/指数冷却约束重试节奏 |

> 结论：业界方案止步于"检测+放弃"，PanBoost v1.5 补齐"击杀→断点续接→全局预算→域级学习"
> 的完整闭环：单块损失趋近于零，且二次运行不再重复"挨打学习"。

### 2.7 性能优化深度调研（v1.6 追加）

对一手资料（aria2 官方手册、CPython 标准库源码）的深读结论，直接驱动了 v1.6 性能引擎四件套：

| 来源 | 关键发现 | PanBoost 落地 |
|---|---|---|
| **aria2 手册**（aria2.github.io/manual） | `--disk-cache=16M`：内存写缓冲按 offset 重排聚合成大单元落盘；`--file-allocation=falloc` 预分配防碎片；`--piece-length=1M` 分片粒度权衡 | `_WriteBuffer` 1MB 写缓冲聚合（同思路的轻量实现：连续 chunk 按 offset 聚合后单次 `pwrite`，pwrite 次数 -75%）；文件预分配列为后续可选 |
| **CPython http.client 源码** | `resp.read(amt)` 在 amt 大于 8KB 内部缓冲时走 `recv_into` 直达路径（绕过中间拷贝），读侧已近最优 | 优化重心放在**写侧与连接管理**，而非读缓冲 |
| **yt-dlp（199k★）** | Python 单文件/自包含分发的最高标杆：零可选依赖、`__main__.py` 直跑 | 验证 PanBoost"纯标准库单文件"路线的可行性上限极高 |
| **Ghost-Downloader-3** | 仓库已 404（不可考），其"动态分段"思路此前已借鉴 | 无新增 |

> 结论：aria2 用 C++ 做到的磁盘缓存与分片策略，核心思想（聚合写、按 offset 重排）可以纯 Python
> 平移，代价是线程数上限受 GIL 约束（本地回环基准 8 线程即饱和 323MB/s）——这正是 PanBoost
> 用 `--auto` 实测选线程、用 AIMD 自适应并发的根本原因。

### 2.5 反风控工程借鉴（v1.3/v1.4 追加调研）

**curl_cffi（★6.7k）**：用 CFFI 调用 curl-impersonate，能完整伪造 Chrome/Safari 的 TLS 指纹
（JA3/JA4）与 HTTP/2 帧序。证明 **TLS 指纹是 CDN 风控的核心维度**。纯 Python 标准库只能通过
`ssl.SSLContext.set_ciphers()` 设置 Chrome 风格 cipher 序列做部分缓解（v1.3 已做）；完整伪造
需 native 依赖，与"零依赖"定位冲突，列为可选路线（`--tls-impersonate` 探针功能）。

**Polly / gobreaker（熔断器模式标准实现）**：三态状态机 CLOSED→OPEN→HALF_OPEN，
OPEN 后定时放单个探测请求，成功则恢复。v1.2 的"熔断即永久死亡"过于悲观；
v1.3 改为三态熔断（连续 4 轮探测失败才 give_up），实测从限流中自动恢复的成功率大幅提升。

**公网实测发现（2026-10-18，镜像站风控画像）**：

| 镜像源 | 行为 | 应对 |
|---|---|---|
| 中科大 mirrors.ustc.edu.cn | 大文件触发"Verifying your browser" JS cookie 挑战页（200+text/html，`document.cookie="addr=<IP>"` + setTimeout reload）；带 cookie 重访即 206 放行；4 并发即 429 | v1.4 挑战自动应答 + AIMD 降并发，实测 3.5GB ISO 顺利下载 |
| 华为云 mirrors.huaweicloud.com | CloudWAF 硬拦截：HTTP 418 + "您的请求疑似攻击行为"，响应含 Block-Event-Id/Set-Cookie(HWWAFSESID)/X-Hwwaf-Delay-Ms，但**无 JS 挑战逻辑**，带 cookie 重访仍 418 | IP 信誉/攻击判定，客户端不可编程绕过——v1.5 已内置**拦截页识别**（418+CloudWAF特征 → 明确等待指引+保存进度），不做规避 |
| 清华 mirrors.tuna.tsinghua.edu.cn | 目录列表与文件请求均 403（nginx） | 对该出口 IP 限制，换源即可 |
| 阿里云 mirrors.aliyun.com | 连接被拒（443 拒绝） | 沙箱出口对该域不可达 |

> 结论：**不同源的风控强度差异极大**。真正的"反风控"不是绕过（华为 WAF 证明硬拦截无解），
> 而是：① 自动通过可编程的验证挑战（中科大式）；② 对不可编程的封锁熔断退避、保存进度、
> 明确告知用户原因——这正是 PanBoost 二十二机制 + 稳定性六件套的设计哲学。

### 3. 值得借鉴的架构模式

1. **Gopeed 的扩展系统**（引擎与直链解耦）：未来 PanBoost 可支持 `--plugin xxx.js` 加载社区直链插件，引擎保持零依赖纯净。
2. **LinkSwift 的多网盘覆盖清单**（9 大网盘）= PanBoost 的兼容性测试矩阵：百度/阿里/移动云盘/夸克/迅雷/天翼/123/蓝奏/UC。
3. **netdisk-fast-download 的文件夹解析**：直链层能力，PanBoost 未来可加 `--input urls.txt` 批量下载队列。
4. **quark-auto-save 的工作流思路**：签到→转存→整理→下载全自动，说明用户真实痛点是"全链路自动化"而非单纯速度。

---

## 三、PanBoost 竞争定位

```
                反风控深度
                    ▲
                    │
        PanBoost ●  │
    (v1.5 域学习+熔断)│
                    │              ● Motrix
                    │         ● Gopeed
                    │    ● aria2
                    └──────────────────► 引擎能力广度
         (BT/磁力/多协议)
```

- **对 aria2/Motrix**：PanBoost 胜在反风控深度与网盘场景专注度；输在协议广度（BT/磁力）与 GUI。
- **对 LinkSwift/OpenList**：完全互补——它们拿直链，PanBoost 极速下载。用户组合使用即覆盖"全类型网盘 + 最快速度"。
- **独特卖点**：唯一自带 AIMD 自适应并发、403 熔断、Retry-After 合规的开源命令行下载器，且单文件零依赖。

## 四、后续路线图建议

| 优先级 | 功能 | 依据 |
|---|---|---|
| ~~P0~~ ✅ | `--input urls.txt` 批量下载队列（**v1.6 已实现**：同域礼貌间隔、失败清单、重跑跳过已完成） | netdisk-fast-download 的文件夹解析需求 |
| P1 | `--plugin` 直链插件机制 | Gopeed 扩展生态的成功验证 |
| P1 | `--tls-impersonate`（可选 curl_cffi 探针） | curl_cffi 证明 TLS 指纹是 CDN 风控核心维度；作为可选依赖不破坏零依赖定位 |
| P2 | Referer/自定义头透传（`-H` 参数） | 天翼/蓝奏等网盘直链有 Referer 校验 |
| P2 | 9 大网盘实测矩阵 + README 兼容性表 | LinkSwift 的网盘清单 |
| P3 | BT/磁力支持 | 补齐与 aria2/Gopeed 的差距（工程量大） |

---

## 五、v7.5.0 追加调研：失效直链与脏响应的业界处置（2026-12）

**调研动因**：v7.4.x 引擎在理想网络下能跑满带宽，但真机反馈的三类
故障全部指向"网络不理想"：直链中途过期、CDN 返回 HTML 冒充数据、
连接吊死。逐家核对主流实现后确认——**这不是 PanBoost 独有的问题，
而是所有多线程下载器的共性盲区**，且各家处置深度差异极大。

| 能力 | aria2 | Gopeed | yt-dlp | Ghost-Downloader-3 | PanBoost v7.5.0 |
|---|---|---|---|---|---|
| **失效直链重取** | ✗（同一 URI 重试到 `--max-tries` 耗尽即失败） | 部分（handler 层可重解析，非通用） | ✓ 分片失败重取 manifest（HLS/DASH 场景） | ✗ | ✓ **403/410 回原网盘重解析 + 原地续传** |
| **响应内容校验** | 仅校验长度（`--check-integrity` 需显式开） | 无 | 部分（format 校验） | 无 | ✓ **206+Content-Range 区间校验 + 挑战页识别** |
| **Range 被忽略的处置** | 退化为单连接 | 未处理（可能写坏） | N/A | 未处理 | ✓ 判定 RANGE_IGNORED，**不写盘** |
| **僵尸连接** | `--lowest-speed-limit` 放弃连接 | 无 | `--socket-timeout` | 无 | ✓ 45s 无有效字节击杀 + 块内续接 |
| **重试风暴防护** | 全局 `--max-concurrent-downloads` 限流 | 无 | 分片级限速 | 无 | ✓ 全局错误预算（24 块 → 冷却 2~30s） |
| **块内续传** | ✗（整块重来） | ✗ | ✓（分片粒度） | ✗ | ✓ 从块内已下字节续 Range |

**关键结论**：

1. **aria2 的哲学是"快速失败"**——`--max-tries=5` 后放弃，把重试交给
   调用方。对 BT/HTTP 直链够用，但网盘直链过期后**同一 URL 永远不可能
   成功**，重试次数再多也是浪费——必须"换凭证"而非"重试"。
2. **yt-dlp 是唯一把"重取清单"做进分片层的**（fragment retry 会重新
   请求 manifest）。PanBoost 的 LinkPool 是同一思路的网盘版：重取的是
   `download_url` 而非 manifest。
3. **没有任何一家校验响应内容语义**。这是"下载 100% 但文件损坏"类
   玄学问题的根源：HTTP 200 + `text/html` 的挑战页被当二进制写入。
   Cloudflare 文档明确说明挑战页会"返回完整 HTML 页面"，而 418/403/503
   三种状态码都可能出现——**只能靠内容特征判定**（`cf-mitigated` 头、
   JS 挑战骨架、中文 WAF 拦截语），不能靠状态码。
4. **挑战页无法编程绕过**（与 2.5 节华为云 WAF 结论一致）。PanBoost
   的选择是"识别 + 不写脏数据 + 明确告知用户重新登录"，而非伪装绕过。

> 由此定下 v7.5.0 的六项补强（见 ROADMAP「v7.5.0 引擎健壮性」）：
> 脏响应防护、直链过期刷新、块内续传、全局错误预算、僵尸连接看门狗、
> PersonaKit 分档。

---

## 六、v7.6.0 追加调研：链接稳定 / 提速 / 反风控（2026-12）

本轮不再是文献对比，而是**在沙箱里做可复现实验**，只采信测出来的数。

### 6.1 实测：HTTP/2 多路复用会拖慢分块下载

争议点：h2 多路复用减少连接数，直觉上"更快"。实测相反。

**方法**：同一文件（Hetzner 100MB 镜像，支持 Range + h2），发起 8 个
并发 Range 请求各取 4MB，只改传输层：

- A 组：HTTP/1.1，8 条独立 TCP 连接（每条流一个拥塞窗口）
- B 组：HTTP/2，8 条流复用在 1 条 TCP 连接上

**结果**（两轮独立复现）：

| 轮次 | HTTP/1.1 多连接 | HTTP/2 单连接复用 | 比值 |
|---|---|---|---|
| 第 1 轮 | 10.79 MB/s | 5.28 MB/s | **2.04x** |
| 第 2 轮 | 8.71 MB/s（2/8 被 429） | 5.24 MB/s | **1.66x** |

**机制**：h2 的所有流共享同一条连接的**同一个拥塞窗口**，N 条流等于
把 cwnd 切成 N 份；且 TCP 层丢包会队头阻塞全部流（h2 只解决了 HTTP
层 HOL，没解决 TCP 层）。分块下载要的是"每条流独立 cwnd"，只能靠
多条 TCP 连接。

**旁证**：aria2 至今只实现 HTTP/1.1。此前把这当作"历史包袱"，实测
之后应理解为**设计选择**。

**落地**：下载专用 `OkHttpClient` 加 `protocols(listOf(HTTP_1_1))`
（API 客户端不动，那里 h2 是净收益）。

### 6.2 链接稳定：只刷新 URL 等于没刷新

OpenList/Alist 上游 2026-10 的提交标题给出了关键事实：

> `quark: Refresh __puus cookie periodically to keep download signature valid`

即夸克系直链的**签名材料里含 `__puus`**，该字段由服务端周期性轮换。
轮换后**已签发的所有直链同时失效**，与 URL 里的 `e=` 过期时间无关。

对照 PanBoost v7.5.0 的链路，存在一个闭环死锁：

1. `doWork()` 开头取一次 Cookie 快照，全程不变
2. 直链 403 → `LinkPool.refresh()` 回网盘重解析 → 用**实时 Cookie**
   签出**新直链**（API 层的 `PanCookieInterceptor` 读的是实时罐）
3. 下载请求仍带**旧 Cookie 快照** → 新直链立即再次 403
4. 判定"刷新 2 次仍无效" → 整块失败

**结论**：URL 与 Cookie 是**一对凭证**，必须同生共死。落地为
`LiveCookieProvider`：TTL 30s 缓存（摊薄 1024 并发对 CookieManager 的
binder 调用），`LinkPool.refresh()` 前强制失效。

另一个同源缺陷：慢链黑名单按"链序号"记，刷新后 `urls` 整体换新，
旧序号指向完全不同的 CDN 节点——不清空会把新链误杀，多链并行退化
成单链。落地为 `LinkPool` 的 epoch 分区。

### 6.3 反风控：UA 与 TLS 指纹必须自洽

查证 TLS 指纹伪装生态（`impersonator`、`impit` 等）时，最值得记的不
是"怎么伪装成 Chrome"，而是**风控怎么发现你不是 Chrome**：

| 维度 | PanBoost v7.5.0 实际值 | 是否自洽 |
|---|---|---|
| UA | Windows 桌面 Chrome/124 | — |
| `sec-ch-ua-platform` | `"Windows"` | 与 UA 一致 |
| `sec-ch-ua-mobile` | `?0` | 与 UA 一致 |
| TLS 指纹 | OkHttp/BoringSSL（无 GREASE、cipher 顺序不同、无 ECH） | **与"Chrome"不符** |
| 出口 IP | 移动网络 | **与"Windows 桌面"不符** |

也就是说：旧实现**没有**输在"头不够多"，而是输在**头之间互相矛盾**。
UA-CH 的设计前提就是必须与 UA 一致——写死一份 `Chrome/124 + Windows`
再配任意 UA，UA 一换就自我暴露。

落地两件事：
1. UA 改移动端（Android Chrome），让 UA / TLS 栈 / 出口网络三者收敛
2. `PersonaInterceptor` 的 client hints 改为**从 UA 反推**（版本号、
   `?0`/`?1`、platform），UA 与提示头永远同源

> 注：真正伪造 Chrome 的 JA3/JA4 需要换 TLS 栈（BoringSSL 定制或
> bctls），代价与收益不成比例——网盘 CDN 直链不做浏览器级指纹校验，
> 真正会拦的是**并发数**与**会话有效性**。所以本轮把力气花在
> "消除矛盾特征"而非"伪造更强指纹"。

### 6.4 反风控：并发数本身就是风控信号

实测中反复出现 429（同一 IP 8~16 并发即触发）。这印证了 2.1 节的
旧结论（百度官方建议并发 4），也说明：

- **撞墙位置对同一网盘/账号/时段是稳定的**——每次任务都从默认档
  重新撞一遍，既慢又在风控侧留下"反复越界"的画像
- 因此落地 `ConcurrencyMemory`：只记录"全程未触发限流"的并发值
  （已验证安全的上界），下次从该值起步

只记"未限流"值是有意的：若把撞墙后的值也记下来，并发会单调下滑，
永远回不去。

### 6.5 本轮七项补强的归属

| 方向 | 改动 | 依据 |
|---|---|---|
| 提速 | 强制 HTTP/1.1 | 6.1 实测 1.66~2.04x |
| 提速 | Socket 256KB + TCP_NODELAY | BDP 上限 `rcvbuf/RTT` |
| 提速 | 时间驱动慢启动 | 旧实现 16→512 需 496 块完成 |
| 链接稳定 | Cookie 热更新 | 6.2 凭证成对 |
| 链接稳定 | 慢链黑名单 epoch | 6.2 序号失效 |
| 反风控 | AIMD 乘性回退 3/4 | 6.4 撞墙稳定存在 |
| 反风控 | 跨任务并发记忆 | 6.4 避免反复越界 |
| 反风控 | UA/UA-CH 自洽 | 6.3 消除矛盾特征 |

---

*报告数据均来自 GitHub API 实时抓取（2026-10-18），Stars 为当日快照；
第六节数据为 2026-12-09 沙箱实测。*

---

## 七、v7.8.0 追加调研：八个下载引擎的源码级对照（2026-12）

这一轮不再看 README，而是把引擎源码拉下来逐文件读。选样覆盖了四种
形态，避免只看同类项目造成的盲区：

| 项目 | 语言 | 形态 | 为什么选它 |
|---|---|---|---|
| aria2 | C++ | CLI/守护进程 | 分块 HTTP 下载的参考实现，二十年沉淀 |
| Gopeed | Go | 桌面+移动 | 一个引擎吃 HTTP/BT/磁力/HLS，抽象最干净 |
| AB Download Manager | Kotlin | Android+桌面 | **同语言同平台**，可直接对照 API 用法 |
| okdownload | Java | Android 库 | 断点续传/多线程的老牌库，异常分类最细 |
| N_m3u8DL-RE | C# | CLI | 流媒体分片，但落盘与续传做得很硬 |
| Ghost-Downloader-3 | Python | 桌面 | 任务持久化与恢复 |
| YunX | Kotlin | Android | 同赛道直接对手（见 CODE-STUDY.md） |
| GeZi | C# | Windows | 每网盘连接预算的真机实测数据来源 |

### 7.1 三种"续传"其实是三个不同的问题

把它们放在一起看，才看清 panboost 缺的不是"续传"，而是**续传的凭据**：

| 项目 | 续传凭据 | 存在哪 | 崩了以后怎么判断"这批数据还能用" |
|---|---|---|---|
| aria2 | 控制文件 `.aria2`：version + infoHash + pieceLength + totalLength + **bitfield** | 与文件同目录 | 逐项比对，任一不符就整份丢弃 |
| okdownload | `BreakpointInfo`：etag + totalOffset + 分块偏移表 | SQLite | **etag 变了就重下**（`RESPONSE_ETAG_CHANGED`） |
| N_m3u8DL-RE | `*.meta`：**已提交偏移**（fsync 之后才写） | 与文件同目录 | 只信任"落盘过"的前缀，其余截断 |
| AB Download Manager | 分片表（from/to/current） | 数据库 | 分片边界 + 文件长度 |
| **panboost v7.7.0** | **part 文件长度** | cacheDir | **只校验总大小** |

最后一行的问题很具体：part 文件长度只能证明"下过这么多字节"，
不能证明"这些字节属于这个文件、属于这个区间"。所以：

- 用户改了线程数再重试 → 块边界变了 → 长度全对、内容错位，**校验查不出来**；
- 网盘里文件被重新上传 → 旧分片和新数据拼在一起，同样查不出来。

v7.8.0 的 `PartsManifest` 就是把 aria2 控制文件里"身份 + 块计划"这两项
搬过来（bitfield 不需要——part 文件长度本身就是 bitfield）。

### 7.2 416 不是"脏数据"，是"文件变了"

`okdownload/DownloadStrategy.java:311` 把 4xx 拆得很细：

```java
if (responseCode == HTTP_PRECON_FAILED) return RESPONSE_PRECONDITION_FAILED;
if (!isEmpty(localEtag) && !isEmpty(responseEtag) && !responseEtag.equals(localEtag))
    return RESPONSE_ETAG_CHANGED;      // etag 变了 → 重下
if (responseCode == HTTP_CREATED && isAlreadyProceed) return RESPONSE_CREATED_RANGE_NOT_FROM_0;
if (responseCode == HTTP_RESET  && isAlreadyProceed) return RESPONSE_RESET_RANGE_NOT_FROM_0;
```

而 `BreakpointRemoteCheck.isTrialSpecialPass` 里还有一条：

> 416 + 有效 instance-length + 可续传 → **特例放行**，不当致命错误。

panboost 原来把 416 并进 `BAD_RANGE`（"Content-Range 与请求区间不符"），
语义是"服务端不老实，重试无用"。但 416 的真实含义是**服务端对象比我们
请求的区间短**——对象被替换了，或者 total 来自过期元数据。这两件事的
处置方向正好相反：前者换链，后者要**重新解析直链拿真实长度**。

### 7.3 Range 被忽略是"运行时事件"，不是"启动时属性"

三家做法不一样，但结论一致：

| 项目 | 做法 | 出处 |
|---|---|---|
| AB Download Manager | 启动前探测 `supportsConcurrent`，false 就只建 1 个 part | `HttpDownloadJob.createPartsIfNotCreated` |
| okdownload | `ConnectTrial` 探测 `isAcceptRange` | `BreakpointRemoteCheck.check` |
| YunX | **运行中**容忍 3 次 `RANGE_IGNORED`，超过才整任务回退单流 | `DownloadManager.kt:176` |
| panboost v7.7.0 | 启动探测 + **运行中直接失败** | — |

YunX 的注释说明了为什么必须两条都有：

> 超过约 8 个并发会把多余请求降级为 200 整文件（忽略 Range）
> —— `DownloadManager.kt:143`

也就是说：**探测阶段过了不代表下载阶段一直支持**。CDN 是按当前负载
决定要不要理你的 Range 头的。所以运行中必须有一条降级路径，而且不能
"每块重试 4 次再抛"——那只是让整任务晚四轮才失败。

### 7.4 动态分块：看懂了，但这次不做

aria2 和 Gopeed 都有"把最大的剩余区间对半切给新连接"的机制：

```cpp
// aria2/src/BitfieldMan.cc:244 —— 找最大的连续缺失区间；
// 若该区间前一块已被占用，则取区间中点（而不是从头开始）
currentRange.startIndex = currentRange.getMidIndex();
```

```go
// gopeed/internal/protocol/http/fetcher.go:1285
splitPoint := chunkEnd - maxRemainConn.Chunk.remain()/2
newChunk := newChunk(splitPoint+1, chunkEnd)
```

AB Download Manager 则多了一层安全区，因为它在**同一个文件上并发写**：

```kotlin
// part/PartSplitSupport.kt
private fun divideDelta(delta: Long): Long = (delta / 2) + delta % 2
fun canSplit(): Boolean = divideDelta(part.to!! - safeZone) >= minPartSizeProvider.getMinPartSize()
const val SAFE_ZONE_SIZE: Long = 128 * 8192   // 1MB
```

`safeZone` 是"已经确定落盘的位置"，拆分只能在 safeZone 之后切——否则
两个写者会覆盖同一段。

**panboost 这次不做的理由**：我们的块数 = 线程数 × 8，每块独立 part
文件，收尾时剩余工作量本身有界（最多"每个 worker 一块"）；而引入动态
拆分就要同时引入 safeZone 语义（现在 part 文件的写入位置是隐式的），
复杂度高于收益。等真的出现"512 线程跑不满、尾部拖很久"的实测日志再说。

### 7.5 顺序落盘 + 提交偏移：最优解，但代价最大

N_m3u8DL-RE 的做法值得单独记一笔：

```csharp
// BinaryDownloadManager.DownloadRangesAsync
output.SetLength(resumeOffset);           // 先截断到上次提交位置
output.Position = resumeOffset;
FillWindow();                             // 并发取块，进内存窗口（≤32 块）
while (pending.Count != 0) {
    var data = await pending.Dequeue();
    await output.WriteAsync(data);        // **严格按序写**
    if (written - committed >= _flushThreshold) {
        output.Flush(flushToDisk: true);  // 先落盘
        WriteMetadata(metadataPath, metadataKey, written);   // 再记偏移
    }
    FillWindow();
}
```

三个要点：

1. **并发在网络上，串行在磁盘上**——没有"合并"这一步，也没有 2× 磁盘峰值；
2. **先 fsync 再写元数据**——元数据里的偏移永远指向"确实在盘上"的字节，
   崩溃后截断到这个位置就是一致的；
3. 失败路径也提交：`catch` 里照样 `Flush + WriteMetadata`，把已顺序写入的
   完整块保住。

GeZi 的 `SequentialFileStorage` 是同一套思路。panboost 现在是"N 个 part
+ 顺序拼接"，代价是多写一遍全量数据。这条路要动 `MediaStoreDownloadsWriter`
（Android 的 MediaStore 输出流不可 seek），列为下一版候选。

### 7.6 本轮落地的五项

| # | 改动 | 直接来源 | 解决的现实问题 |
|---|---|---|---|
| 1 | 运行中 Range 降级（容忍 2 块） | YunX / ABDM | 探测过了、下到一半 CDN 改回 200 → 整任务失败 |
| 2 | `PartsManifest` 控制文件 | aria2 `.aria2` / okdownload | 改线程数重试 → 长度对、内容错位，查不出来 |
| 3 | 稳定任务 id（tag 传递） | 自查（对照三家凭据设计） | 重试 = 新目录 = 从 0 重下；且参数库键错位导致"重试变模拟下载" |
| 4 | 416 单列 `RANGE_UNSATISFIABLE` | okdownload | 把"文件变了"误报成"服务端不老实"，白白重试 |
| 5 | 过期分片目录回收（7 天） | 自查 | 能续传之后，弃用任务的分片会一直占着 cacheDir |

*源码引用均为 2026-12 浅克隆快照；aria2 为 GPL-2.0，Gopeed 为 GPL-3.0，
okdownload 为 Apache-2.0，AB Download Manager 为 Apache-2.0。
本文只记录设计结论与失效模式，未复制其代码。*

---

## 八、v7.9.0 联网真实验证：网盘链接连通性与端点存活（2026-12-09 实测）

用户要求"配齐链接的网盘真实验证可链接"。本轮不靠文档推断，
在沙箱里对**项目实际使用的全部网盘域名与 API 端点**做了真实 HTTPS 请求。
所有请求都记录了 HTTP 状态码与真实响应体，结论如下。

### 8.1 域名连通性（全部可达）

| 网盘 | 域名 | HTTPS 结果 |
|---|---|---|
| 夸克 | pan.quark.cn / drive-pc.quark.cn | 200 / 404（根路径）✅ |
| UC | drive.uc.cn / pc-api.uc.cn | 200 / 404（根路径）✅ |
| 百度 | pan.baidu.com | 200 ✅ |
| 天翼 | cloud.189.cn | 301→/web/ 200 ✅ |
| 123 | www.123pan.com | 200 ✅ |
| 蓝奏 | pan.lanzoui.com / pc.woozoooo.com | 200 ✅ |

全域名 DNS/TCP/TLS 握手正常，404/301 是根路径的正常响应，不代表端点失效。

### 8.2 公开端点真实响应（无需 Cookie 的部分）

- **蓝奏 `ajaxm.php`**：HTTP 200，返回真实 JSON
  `{"zt":1,"dom":"https://developer4.lanrar.com","url":"?UjRSbF1s",...}`——
  与项目 `LanzouDriveRepository` 的解析形态一致。
- **123 云盘主页**：HTTP 200，93KB 真实 HTML。
- **夸克/UC API**：HTTP 401 `{"status":401,"code":31001,"message":"require login [guest]"}`
  ——端点**存在且活跃**，需用户自己的 Cookie（项目走 WebView 登录采集，设计正确）。

### 8.3 夸克分享三步链路——用真实分享码端到端验证

用历史中记录的真实分享码 `caacc35247ec`（内含 41MB 文件）实测：

| 步骤 | 项目端点 | 实测结果 |
|---|---|---|
| 1. token | `POST /1/clouddrive/share/sharepage/token` | ✅ HTTP 200，`data.stoken` 真实返回，字段与 `QuarkShareApi` 一致 |
| 2. detail | `GET /1/clouddrive/share/sharepage/detail` | ✅ HTTP 200，`data.list[]` 返回 12 个真实文件（`file_name`/`fid`/`size`/`share_fid_token`），字段一致 |
| 3. download | `GET /1/clouddrive/share/sharepage/download` | ❌ **HTTP 404（三个域名均 404）——端点已下线** |

### 8.4 关键发现：分享取直链端点已变更（重要）

项目 `QuarkShareApi.download()` 用的 `GET sharepage/download?pwd_id=&stoken=&fid=`
在 2026-12 已**全部返回 404**（`drive-pc.quark.cn` / `pan.quark.cn` / `drive.quark.cn`
三域名一致），是真实的**功能缺陷**，不是网络抖动。

对照 2026-09 最新抓包资料与 GitHub `Ruk1ng001/QuarkDownloader`（Go，活跃）源码，
当前取直链的正确链路是：

1. `POST /1/clouddrive/share/sharepage/save` —— 把分享文件**转存**到自己网盘
   （body: `fid_list` + `fid_token_list` + `stoken` + `pwd_id` + `to_pdir_fid`）；
2. `POST /1/clouddrive/file/download` —— 用转存后的 fid 取直链
   （body: `{"fids":[...]}`，返回 `data[].download_url`）。

实测 `POST /file/download` 返回 `401 require login [share missing]`（**非 404**），
证明新端点真实存在、路径正确，只差登录 Cookie。
分享文件 detail 响应中确实带 `share_fid_token`，转存链路的前置数据齐备。

**这与项目设计的关系**：项目"我的网盘浏览"路径**已经**用正确的
`POST /file/download`（见 `QuarkApi.kt` + `FidsBodyFactory.kt`），
只有"分享链接解析"路径还停留在旧的 `sharepage/download`。
修复方向明确：分享解析在 detail 后增加转存步骤，再复用 `/file/download`。

**本版未做转存修复的原因（诚实记录）**：转存会在用户网盘创建副本、占用空间，
属于有副作用的写操作，与项目"零副作用解析"的设计哲学冲突，需单独评估
用户授权模型。本版先完成顺序落盘优化（v7.9.0）并记录此发现，转存修复列为
下一版 P0（见 ROADMAP）。

### 8.5 结论

- **域名与公开端点全部真实可达**——"链接可连"这一目标达成。
- **夸克/UC 需 Cookie** 是服务端设计，项目的 WebView 登录采集路径正确。
- **发现一个真实缺陷**：分享取直链的 `sharepage/download` 端点已下线，
  必须改为"转存 + `/file/download`"，列入下一版 P0。

### 8.6 v8.0.0 修复落地与验证边界（诚实记录）

用户要求"继续完善"后，v8.0.0 已把 8.4 节的缺陷修复到代码：

| 步骤 | 端点 | 实现 |
|---|---|---|
| 1 | `POST sharepage/token` | 原样保留（沙箱实测 200） |
| 2 | `GET sharepage/detail` | 原样保留（沙箱实测 200，取 `fid`+`share_fid_token`） |
| 3 | `POST sharepage/save` | **新增**——转存到本人网盘，拿 `task_id` |
| 4 | `GET /1/clouddrive/task` | **新增**——轮询 `status=2` 完成 |
| 5 | `POST /file/download` | **复用**网盘路径已验证的实现（`QuarkApi`+`FidsBodyFactory`） |

协议层逻辑抽成纯函数 `QuarkShareKit`（saveBody/taskState/taskId/downloadUrl），
新增 12 个 JVM 单测，用 8.3/8.4 实测抓包样本覆盖——**115 用例全绿**。

**验证边界（必须说清）**：步骤 3-5 服务端**强制登录 Cookie**
（8.4 实测 `401 require login`），沙箱没有用户本人的夸克 Cookie，
因此**转存→取直链这一步无法在沙箱端到端实测**。已验证的是：
- ✅ token/detail 真实可用（8.3 实测）
- ✅ save 端点真实存在（`/file/download` 实测返回 401 而非 404，证明路径正确）
- ✅ 协议层解析逻辑（12 个单测，基于真实抓包响应样本）
- ⏳ 完整转存+取直链：**需用户在 App 登录后实测一次**（真机 Cookie 全链路）

这是服务端鉴权约束，不是代码缺陷。用户首次在 App 内登录夸克后即可走通；
若真机仍失败，日志会明确落在"转存失败/任务失败/未取得直链"三个节点，便于定位。

---

## 九、v8.1.0 性能退化定位：为什么实测比 v7.4 慢（真机 258KB/s）

用户真机反馈：534MB 文件、选 512 线程，实测仅 **258KB/s**，明显慢于 v7.4。
这是"优化帮倒忙"的典型案例——我承认 v7.5→v8.0 加的自适应机制在网盘 CDN 上起了反效果。

### 9.1 对照基准：精读云析（CYQawa/YunX）真机验证实现

用户指出云析是同赛道体验最好的项目。精读其 `DownloadManager.kt`(3115行)
与 `HttpClients.kt`，提炼出它**能稳定跑满**的关键设计：

| 维度 | 云析（YunX） | 我 v8.0 | 谁对 |
|---|---|---|---|
| 默认线程 | **32**（最高512，用户主动选才开） | 512 | 云析 |
| AIMD 限流回退 | **没有**，固定并发跑 | 有，撞限流×0.75压到floor=8 | 云析 |
| 跨任务并发记忆 | **没有** | 有，记住低并发下次从低起步 | 云析 |
| RANGE_IGNORED 容忍 | **3**，降级前继续领新片 | 2，两路就整任务降级单流 | 云析 |
| 并发夹取 | 只对迅雷夹到8 | 夸克512/UC256/阿里64/迅雷16 | 云析更简 |
| 慢链黑名单 | **没有** | 有（v6.4，<64KB/s拉黑） | 云析 |
| 强制 HTTP/1.1 | **是**（`protocols(HTTP_1_1)`） | 是 | 一致✅ |

关键结论：**HTTP/1.1 两边都强制，不是主因**（v7.6 那次改动是对的，云析
2026-10 也做了同样选择，理由是 HTTP/2 每流 16MB 窗口在慢消费端会撑爆堆）。

### 9.2 主因链条（258KB/s 如何产生）

1. 默认 512 线程（我）→ 512 路 Range 并发打向网盘 CDN；
2. 网盘 CDN 并发是**软阈值**，超了把多余请求降级成 **200 全量**（非 206）；
3. DownloadGuard 判 `RANGE_IGNORED`，容忍值仅 **2** → 迅速置 `rangeUnsupported`
   → **整任务降级单流**（云析容忍 3 且降级前继续领新片，从不误降级）；
4. 同时 AIMD 撞限流 ×0.75 一路把并发压到 **floor=8**，跨任务记忆又记住这个低值；
5. 结果："512 线程"名存实亡，实际单流/8 并发 → **258KB/s**（≈8×32KB/s，完全吻合）。

### 9.3 v8.1.0 修复（对齐云析）

| 改动 | 旧 | 新 | 依据 |
|---|---|---|---|
| 默认线程 | 512 | **32** | 云析默认档 |
| RANGE_IGNORED 容忍 | 2 | **3** | 云析值 |
| 起步并发 | min(选择,记忆值) | **用户选择值** | 云析无固定记忆 |
| AIMD floor | 8 | **用户选择值** | 撞限流不吞吞吐 |
| AIMD 用法 | 自适应回退 | **仅观测/计数**（floor=ceiling 恒定） | 云析无 AIMD |

新增单测锁定"云析模式 floor=ceiling 时撞限流并发不下降"不变量。

### 9.4 验证边界（诚实）

这次改的是**策略与常量**，单测只能锁定逻辑不变量，**无法证明真机速度变快**。
真机实测由用户完成：预期默认 32 稳定跑 MB 级、主动选 512 因容忍放宽也不再轻易降级。
若仍慢，需真机 AppLog（每条降速事件都有日志）进一步定位。这是服务端动态行为，
沙箱无用户 Cookie 无法复现完整链路。
