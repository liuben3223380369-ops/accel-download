# PanBoost 功能补齐路线（ROADMAP）

> 定位纠偏：**换技术栈 ≠ 拆项目**。v3.2.8（Kivy 版）的全部功能面必须在
> 原生栈（Kotlin + Compose）上等价或更强地回归。本表为逐项审计与
> 回补计划；每项完成即划掉。

## 事故记录

- v4.0~v4.3 启动即闪退（2026-10-22 实锤根因）：namespace `org.panboost.app`
  与源码包 `org.panboost` 失配 + Manifest 相对类名 `.MainActivity` →
  解析出不存在的类。修复于 v4.3.1（全限定名 + scripts/verify_apk.py
  启动链门禁——组件类必须在 dex 中逐一校验存在）。

## 审计基线

- 旧版：v3.2.8（Kivy/p4a 终版，commit 46bae60）
- 新版：v4.1.x（原生，模块化架构已就位）

## 差距清单（按用户价值排序）

### P0 —— 核心体验缺失（YunX 式主链路）

| # | v3.2.8 功能 | v4.1.1 现状 | 回补方案 | 状态 |
|---|---|---|---|---|
| 1 | **分享链接解析**（夸克/123/蓝奏三网盘自动分发）→ 勾选批量下载 | ✅ 三网盘 | CompositeShareRepository 分发 | ✅ v5.0.0 |
| 2 | **剪贴板识别**：复制分享链接回 App 自动填入 | ✅ | 进分享屏 LaunchedEffect 检测（不覆盖已输入） | ✅ v4.2.0 |
| 3 | **URL 直链高级下载**：粘贴任意直链 | ✅ 基础（8 线程分块） | UA 回退/挑战 Cookie 后续 | 🟡 v5.0.0 |
| 4 | **网盘多账号管理**：账号页账簿（已登录徽标/删除/重新登录） | ✅ | :feature:accounts（18 网盘宫格/徽标/删除）+ MultiPanCookieStore | ✅ v4.3.0 |
| 5 | **多网盘支持**（v3.2.8 = 18 家） | 🟡 清单/登录/粘贴全通；**浏览下载：夸克 + UC + 天翼 + 蓝奏 + 百度**（v7.2.0，Cookie 直连五家全通） | **OAuth 类网盘（Cookie 不可直连）**：百度/123/阿里/迅雷——官方 API 要求 access_token（百度 openapi/oauth、123 login.123pan 账密换 token、阿里 open-api 平台申请），WebView Cookie 方案在此类网盘上**架构性不可行**，需接 OAuth 授权流（后续版本）；其余（微云 SDK 重/OneDrive·Dropbox·GDrive·MEGA·Yandex 境外 OAuth）按用户需求排期 | 进行中 |
| 6 | **手动粘贴 Cookie 路径**（WebView 登录失败时的兜底） | ✅ | 账号页粘贴对话框（保存即验证徽标） | ✅ v4.3.0 |

### P1 —— 可靠性与可观测性

| # | 功能 | 现状 | 方案 | 状态 |
|---|---|---|---|---|
| 7 | **全局崩溃捕获**（crash-*.log 可取回） | ❌ | CrashReporter（UncaughtExceptionHandler → 外部私有目录） | ✅ v4.1.1 |
| 8 | **应用日志屏**（app-*.log 按天轮转 + 环形缓冲） | ✅ | :core:logging + :feature:logs（500 条环+7 天轮转） | ✅ v5.0.0 |
| 9 | **下载历史**（永久记录/开关/失败重跑） | ✅ | DownloadHistoryStore（JSON 200 条）+ :feature:history | ✅ v5.0.0 |
| 10 | **实时速度显示**（KB/s / MB/s） | ✅ | Worker SpeedTracker 滑动窗口 | ✅ v5.0.0 |

### P2 —— 引擎能力（Kivy 引擎 panboost.py 对标）

| # | 功能 | 现状 | 方案 | 状态 |
|---|---|---|---|---|
| 11 | **auto 线程数**（实测测速自动选 8~1024） | ✅ | 三档分档（≤4MB→8/≤64MB→32/>64MB→阶梯探针）+ 阶梯探测 1/8/64/512 找吞吐拐点 | ✅ v7.4.0 |
| 12 | **拟人化请求头**（PersonaKit：UA/Referer 随机化防风控） | ✅ | v7.5.0 按请求分档：文档档（Accept: text/html + navigate）/ 媒体档（Range 请求 → `*/*` + `Sec-Fetch-Dest: empty` + `no-cors` + Priority）+ UA-CH 客户端提示 + Sec-Fetch-Site 真实同源判定 | ✅ v7.5.0 |
| 13 | **挑战页 Cookie 自动通过**（浏览器验证挑战） | 🟡 检测已通、自动通过待做 | v7.5.0：DownloadGuard 识别挑战页（cf-mitigated / JS 挑战骨架 / 中文 WAF 拦截语）→ 不写盘 + 砍并发 + 明确指引；**自动通过**需 Worker 内起无头 WebView 过 JS 挑战（主线程约束 + 生命周期管理，独立版本） | 🟡 部分 |
| 14 | **续传控制文件**（.pbctrl 崩溃一致性） | part 文件粒度 + **块内续传** | v7.5.0：块内已下字节从断点续 Range，不再整块重拉；崩溃一致性仍靠 part 文件长度 | ✅ 等价 |

### P3 —— 体验细节

| # | 功能 | 现状 | 方案 | 状态 |
|---|---|---|---|---|
| 15 | 五屏导航（首页宫格/下载/账号/历史/日志） | ✅ 五 Tab + logs 路由 | M3 NavigationBar | ✅ v5.0.0 |
| 16 | 下载完成通知点击跳转 | ✅ | 前台/完成通知均挂 PendingIntent（FLAG_SINGLE_TOP 复用 MainActivity） | ✅ v7.3.0 |

## v7.8.0 断点续传与降级（跨语言读六个引擎后补强）

**与前两版的区别**：v7.6/v7.7 解决"怎么快、怎么不被拦"，本版解决
"出事之后能不能接上"。样本从同赛道扩到 aria2(C++) / Gopeed(Go) /
AB Download Manager(Kotlin) / okdownload(Java) / N_m3u8DL-RE(C#) /
Ghost-Downloader-3(Python)，逐文件读实现，结论见 RESEARCH.md 第七节。

**核心认识：三种"续传"是三个不同的问题。** aria2 靠 `.aria2` 控制文件
（version + infoHash + pieceLength + totalLength + bitfield），okdownload
靠 `BreakpointInfo`（etag + 分块偏移表），N_m3u8DL-RE 靠"fsync 之后才写
的已提交偏移"。我们此前只有 part 文件长度——它只能证明"下过这么多字节"，
不能证明"这些字节属于这个文件、属于这个区间"。

| # | 改动 | 解决的现实问题 |
|---|---|---|
| 1 | `PartsManifest` 控制文件 | 改线程数重试 → 块边界变了 → 长度全对、内容错位，只校验总大小查不出来 |
| 2 | 稳定任务 id（tag 传递） | 重试换 work id → 换目录 → 从 0 重下；顺带修掉参数库"写 task.id / 读 workId"的键错位（"重试变模拟下载"的真正根因） |
| 3 | 运行中 Range 降级 | 探测过了、下到一半 CDN 改回 200 → 旧实现每块重试 4 次后整任务失败 |
| 4 | 416 单列 `RANGE_UNSATISFIABLE` | 把"文件被替换"误报成"服务端不老实"，重试方向错了 |
| 5 | 过期分片回收（7 天） | 能续传之后，弃用任务的分片会一直占着 cacheDir |

**有意不做**（理由见 CODE-STUDY.md 8.8）：动态拆分（需 safeZone 语义）、
顺序落盘 + 提交偏移（要重构 MediaStore 写入层）、`If-Match` 强一致
（网盘 CDN 支持情况不明）、分片 SHA-256 摘要（无权威值可比对）。

## v7.7.0 连接质量调度（读同类项目源码后补强）

**与 v7.6.0 的区别**：v7.6.0 调的是"单条连接怎么更快"，v7.7.0 调的是
"512 条连接里那些慢的怎么办"。本轮全部改动来自实际读 YunX / GeZi 源码
（`git clone --depth 1`），逐条对照实现细节，详见 CODE-STUDY.md。

### 慢连接抢占（治"99% 卡住"）

| 项 | 旧行为 | v7.7.0 |
|---|---|---|
| 判定信号 | `StallGuard` 只看**绝对静默**（45s 零字节） | `ChunkPreemptor`：`max(12KB/s, 平均单连接速度/2)`——**相对速度** |
| 失效场景 | 5KB/s 的连接每秒都有字节进来，看门狗永不触发，10MB 块要跑 34 分钟 | 低于同伴一半即换连接 |
| 生效方式 | 只置标志位 | **主动 `Call.cancel()`**——连接被挂住时 `read()` 一直阻塞，读循环轮不到检查标志（YunX 2026-10-23 实测踩坑） |
| 重试语义 | — | 换连接不算失败：不退避、不记错误预算、不进慢链黑名单；从 `partFile.length()` 续传 |

参数全部取 YunX 真机实测值：`MIN_BPS=12KB/s`、`MIN_AGE=15s`（避开 TCP 爬坡）、
`COOLDOWN=10s`、`MIN_REMAIN=128KB`、`MAX_PER_CHUNK=3`、`MAX_PER_TICK=2`、
`ENDGAME_INFLIGHT=3`（收尾放宽门槛）。

**一个照抄会出事的细节**：抢占后必须**在同一块上重试**。写成 `continue`
会跳到 `cursor.getAndIncrement()` 取下一块，被抢占的块从此没人管，
缺块要到合并阶段才暴露。

### 按网盘夹并发

`PanBudget`：夸克 512 / UC 256 / 阿里 64 / **迅雷 16**（GeZi `PanConnBudget`
真机实测）。迅雷超了不是变慢，是 CDN 大面积 503——服务端硬约束，
不属于"用户主权"能覆盖的范畴。**只夹有实测数据的四家**，其余
（百度/蓝奏/天翼…）返回 `UNMEASURED` 原样放行，不拿猜的数字削速度。

### 其它

| # | 机制 | 说明 |
|---|---|---|
| 3 | **错峰建连** | `min(i,8) × 25ms`。512 路同时握手 = 瞬间 512 次 TCP+TLS，网卡排队（体感"一开始卡住"），也是好认的自动化特征 |
| 4 | **边合并边删分片** | 峰值磁盘 2× → 约 1×。旧实现要等全部拷完才删目录，8GB 文件需 16GB 空闲，Android 上常直接 ENOSPC |

### 明确不抄

- **顺序落盘 + 重排窗口**（GeZi `SequentialFileStorage`）：能到 1× I/O 且可边下边看，
  但 Android MediaStore 输出流不可 seek，需要整套重构，风险高于收益，列入 P1
- **h2 多连接（8×96 流）**：GeZi 有，但**默认关闭**（`GEZI_H2=1` 才开）。
  两家成熟实现（aria2、GeZi）生产默认都是 h1，与 v7.6.0 结论一致
- **RANGE_IGNORED 容忍 3 次后降级单流**（YunX）：真实缺口，但要改
  `coroutineScope` 的异常传播路径，风险中等，列入 P0 待做

## v7.6.0 链接稳定 / 提速 / 反风控（沙箱实测驱动）

**与 v7.5.0 的区别**：v7.5.0 解决"会不会坏"，v7.6.0 解决"稳不稳、
快不快、像不像人"。本轮全部结论来自沙箱可复现实验，不是文献推断
（详见 RESEARCH.md 第六节）。

### 提速

| # | 机制 | 旧行为 | v7.6.0 |
|---|---|---|---|
| 1 | **强制 HTTP/1.1** | OkHttp 默认协商 h2 → N 条 Range 流复用 1 条 TCP，共享同一拥塞窗口，TCP 层丢包还队头阻塞全部流 | 下载 client `protocols(HTTP_1_1)`；实测 8 并发 ×4MB：**10.79 vs 5.28 MB/s（2.04x）**、**8.71 vs 5.24（1.66x）** |
| 2 | **Socket 调优** | 系统默认接收缓冲（64~256KB），单连接吞吐被 `rcvbuf/RTT` 卡死 | `TunedSocketFactory`：256KB 接收缓冲 + `TCP_NODELAY`（块尾不被 Nagle 拖住）；连上再设无效，必须在 connect 前设 |
| 3 | **时间驱动慢启动** | 固定 +1/块，16→512 要等 496 个块完成，大文件前几十秒只有 16 并发 | `Aimd.onTick` 每 300ms 翻倍，约 1.5s 到顶 |

### 链接稳定

| # | 机制 | 旧行为 | v7.6.0 |
|---|---|---|---|
| 4 | **Cookie 热更新** | 任务开头取一次 Cookie 快照 → 刷新直链时 API 用新 Cookie 签新链，下载请求却带旧 Cookie → **新链立即再 403**，判定"刷新 2 次仍无效"整块失败 | `LiveCookieProvider`（TTL 30s + `invalidate()`）；`LinkPool.refresh()` 刷新前强制失效——URL 与 Cookie 必须成对更换 |
| 5 | **慢链黑名单 epoch** | 黑名单按链序号记，刷新后 `urls` 整体换新，旧序号指向不同 CDN 节点 → 新链被误杀，多链并行退化成单链 | `LinkPool` 按 epoch 分区，刷新即整批作废 |

### 反风控

| # | 机制 | 旧行为 | v7.6.0 |
|---|---|---|---|
| 6 | **AIMD 并发控制** | 失败时腰斩一次，之后 +1 慢慢爬回去，很快又撞墙（反复越界本身就是画像） | `Aimd`：撞限流乘性回退 3/4 并记 `ssthresh`，之后只做加性试探（每 16 次成功 +1/16） |
| 7 | **跨任务并发记忆** | 每次任务都从默认档起步，重新撞一遍 CDN 并发墙 | `ConcurrencyMemory` 只记录"全程未限流"的并发值（已验证安全的上界），下次从该值起步 |
| 8 | **UA / UA-CH 自洽** | UA 是 Windows 桌面 Chrome，TLS 却是 OkHttp/BoringSSL，出口是移动网络，`sec-ch-ua-platform` 还写死 `"Windows"` —— **三者互斥** | UA 改移动端；client hints 从 UA 反推（版本号、`?0`/`?1`、platform），永不同源矛盾 |

**有意不做**：伪造 Chrome 的 JA3/JA4（需换 TLS 栈）。网盘 CDN 直链
不做浏览器级指纹校验，真正会拦的是**并发数**与**会话有效性**——
消除矛盾特征比伪造更强指纹收益更高。

## v7.5.0 引擎健壮性（联网对标后的六项补强）

**问题定位**：v7.4.x 的引擎在"网络理想"时能跑满带宽，但真实网盘
场景的三类致命故障未覆盖——①直链中途过期（大文件必然发生）；
②服务器/风控返回 HTML 冒充数据（静默写坏文件）；③僵尸连接吊死
线程。对照 aria2（`--lowest-speed-limit`/`--max-tries`）、yt-dlp
（分片重取）、Ghost-Downloader-3（动态分段）的处置方式，逐项补强。

| # | 机制 | 旧行为 | v7.5.0 |
|---|---|---|---|
| 1 | **脏响应防护**（DownloadGuard） | 只看 `isSuccessful`，200/403 的 HTML 挑战页直接写进 part → 文件损坏 | 判定 206+Content-Range 区间是否匹配请求；嗅探前 512B 识别挑战页（cf-mitigated / JS 挑战骨架 / 中文 WAF 语）；**不可信响应一个字节都不写** |
| 2 | **直链过期自动刷新** | 403 固定退避 3 次后整任务失败（已下 90% 全废） | 凭 fid+panKey 回原网盘重解析直链 → 原地续传；串行化刷新（Mutex + 3s 最小间隔）防刷新风暴；单块最多 2 次 |
| 3 | **块内续传** | 重试从块头重拉（10MB 块断在第 9MB 也要重下） | 从 part 已下字节续发 Range；只追加已校验过的字节 |
| 4 | **全局错误预算** | 512 worker 各自重试 → 重试风暴把限流打成封禁 | 连续 24 块失败进全局冷却（2s 起、上限 30s，所有 worker 同步等待） |
| 5 | **僵尸连接看门狗** | readTimeout 120s，限速排队时整任务卡两分钟 | 读超时 45s + StallGuardInputStream（块内 45s 无有效字节即击杀，块内续接） |
| 6 | **PersonaKit 分档** | 所有请求统一 `Accept: text/html` + `Sec-Fetch-Dest: document`（带 Range 的"文档导航"本身是脚本特征） | Range 请求走媒体档（`*/*` + `empty` + `no-cors` + Priority）；补 UA-CH 三头；Sec-Fetch-Site 按真实同源/同站判定 |

**顺带修掉的两个存量缺陷**：

- **重试退化为模拟下载**：`toTask()` 恒填 `url = "mock://文件名"`
  （WorkInfo 不含 inputData），失败任务点"重试"会重建 MockDownloadWorker。
  v7.5.0 加 `DownloadTaskParamsStore`（workId → 完整参数，JSON 持久化
  300 条），重试/进程重启后都能还原真实 URL/fid/网盘。
- **auto 探针漏传 Cookie**：`probeSpeed` 不带 Cookie，需登录的直链
  探针全 0 字节 → auto 永远退回默认 512 档。v7.5.0 补传。

**未做（有意留白）**：挑战页**自动通过**需要 Worker 内起无头 WebView
执行 JS 挑战（WebView 只能主线程、需绑定前台服务生命周期），与
"零存储权限 + 纯 OkHttp 引擎"的架构约束冲突，留独立版本评估。

## 网盘根目录 id 修复（v7.4.1）

**用户反馈**：百度网盘无法查看内容。

**根因分析**（三家网盘根目录 id 问题）：
- **百度**：list API 的 `dir` 参数需**路径**（`/`），Home 传 `"0"` 表根目录致 `dir=0` 百度不认；
  且 `DriveFile.fid` 误用 `fs_id`（应为 `path`）——子目录浏览时 openDir 传 fs_id 给 dir 参数，百度
  API 不认路径。`getDownloadUrl` 的 locatedownload 签名也需 fs_id（从 filemetas 响应取）
- **天翼**：根目录 `folderId=-1`，传 `0` 返回空列表
- **蓝奏**：根目录 `folder_id=-1`，传 `0` 返回空列表
- 夸克/UC：根目录 `fid=0` 正确（夸克 API 规格）

**v7.4.1 修复**：
- 百度：`dir "0"→"/"`、`DriveFile.fid` 改存 `path`、`getDownloadUrl` 从 filemetas 取 `fs_id` 签名
- 天翼：`folderId "0"→"-1"`
- 蓝奏：`folder_id "0"→"-1"`（task=47 文件夹 + task=5 文件分页）

## auto 线程档调优结论（v7.4.0）

**旧探针数学缺陷**：v3.2.8 autoTune 用 ratio=v16/v1（16 连接合计 / 单连接），
物理上 v16 ≤ 16×v1 故 ratio ≤ 16，coerceIn(16,512) 永远命中下限 16——
探针形同虚设，auto 档 >64MB 时实际永远跑 16 线程。

**v7.4.0 修复**：
- **三档分档**：≤4MB→8 线程（小文件开多了浪费）；≤64MB→32 线程（经验中档）；
  >64MB→阶梯探针（在线自适应）
- **阶梯探测**：测 1/8/64/512 并发吞吐，找增益比 <1.5（饱和拐点）的档位
  选为线程数。gain=v(n)/v(prev)，gain<1.5 表示并发增益不再显著（带宽饱和），
  选拐点档位。全档未饱和则选 512（已实测最高档，不外推）
- **探针日志**：v1/v8/v64/v512 各档吞吐 + 增益比写入 AppLog，
  真机可在日志屏验证拐点选择是否合理

**设计依据**：在线自适应优于离线拟合——不同网络/不同网盘 CDN 基础不同，
离线曲线无法适应网络变化。阶梯探针每次 ~8 秒（4 档 × 2 秒），
用户选 auto 即接受调优开销。

## Cookie 直连路线穷尽结论（v7.3.0 联网研究）

- **已通五家**：夸克 / UC（clouddrive 同源）/ 天翼 / 蓝奏（doupload 表单）/ 百度（youth API + 本地签名）——Cookie 直连类网盘**全部接入完毕**
- **路线穷尽**：阿里老驱动已废弃（refresh_token）；迅雷 thunder_browser 为账密登录；123 全家族 Bearer token——三者 OAuth 授权流为唯一路径（需各平台开发者凭证或网页授权码模式，个人分发受限）

## 官方通道研究（v6.1.1 联网结论）

- **quark_open（夸克开放平台）**：OpenList 另有官方 OAuth 通道
  （`open-api-drive.quark.cn`，AppID/SignKey 签名）——无网页风控、
  无 UA 伪装需求；但需向夸克申请开发者凭证，个人分发 App 不可行。
  若未来获得凭证可整层替换网络层。
- **直链过期刷新**：夸克直链 URL 自带过期参数（e=xxx），大文件
  多块下载耗时长，中途过期 → 403。增强方向：fetchBlock 重试失败时
  回调重取直链续传（跨 Worker/API 层，待做）。

## v7.9.0 顺序落盘 + 网盘真实验证

- **顺序落盘 + 提交偏移**（落地）：合并阶段用可 seek 的 MediaStore fd 按
  offset 直接写最终文件，边写边删 part（峰值磁盘约 1×，免合并）；每块
  fsync 成功后才持久化 `SequentialCommit` 偏移，崩溃后只信任前缀、跳过
  已完成块。ROM 拒绝 rw fd 时回退 v7.7.0 流式合并。新增 9 个单测。
- **网盘链接真实验证**（RESEARCH.md 第八节）：对全部网盘域名与 API 端点
  做真实 HTTPS 请求——域名全部可达、公开端点响应符合预期；用真实分享码
  端到端验证夸克 token/detail 链路。**发现真实缺陷**：分享取直链的
  `GET sharepage/download` 三域名均 404（端点已下线）。
- **下一版 P0**：分享解析改为"转存 + `POST /file/download`"（对照
  Ruk1ng001/QuarkDownloader 2026-09 源码；实测新端点 401 非 404，路径正确）。
  转存有副作用（占用用户网盘空间），需先定用户授权模型——刻意不在 v7.9.0
  硬做，避免破坏"零副作用解析"边界。→ **已在 v8.0.0 完成（见下节）**

## v8.0.0 夸克分享取直链修复

- **修复**：`QuarkShareApi` 移除已下线的 `GET sharepage/download`，新增
  `POST sharepage/save`（转存）+ `GET /task`（轮询）；`QuarkShareRepository`
  改为五步流 token→detail→save→task→`POST /file/download`（复用网盘路径）。
- **协议层纯函数**：新增 `QuarkShareKit`（saveBody/taskId/taskState/downloadUrl），
  12 个 JVM 单测用 2026-12 实测抓包样本覆盖；全套 115 用例全绿。
- **副作用取舍**：转存会在用户网盘根目录创建副本——这是服务端 2026 强制的
  取直链前置条件，无法绕过。用户需自行清理转存副本（未来可加"一键清理"）。
- **验证边界**：token/detail/端点存在性均已沙箱实测；转存→取直链因强制
  登录 Cookie 无法在沙箱端到端实测，首次真机登录后需实测一次（RESEARCH 8.6）。

## v8.1.0 性能退化修复（云析模式）

- **背景**：用户真机反馈 534MB 文件选 512 线程仅 258KB/s，慢于 v7.4——
  v7.5→v8.0 的自适应机制在网盘 CDN 上帮了倒忙（诚实承认优化翻车）。
- **对照云析**：精读 CYQawa/YunX 下载核心（3115 行）——默认 32 并发、
  无 AIMD 回退、RANGE 容忍 3、只夹迅雷到 8、强制 HTTP/1.1，真机稳定 MB 级。
- **修复**（对齐云析）：默认线程 512→32；RANGE_IGNORED 容忍 2→3；起步并发
  直接用用户选择值（去跨任务低并发记忆压制）；AIMD floor 抬到用户值
  （floor=ceiling 恒定，撞限流不吞吞吐）。HTTP/1.1 保留（云析同样强制）。
- **不变量单测**：AimdTest 新增"floor=ceiling 撞限流并发不下降"，全套 116 用例全绿。
- **验证边界**：策略/常量改动单测只能锁逻辑，**真机速度需用户实测**；
  预期默认 32 稳定 MB 级、选 512 也不再轻易降级单流（RESEARCH 第九节）。

## 交付记录（v7.8.0 完整包）

- **完整包交付**：release 默认关闭 R8 混淆与资源收缩，保留全部代码、
  资源与 4 种 ABI，产物约 12MB（`panboost-7.8.0-full-release.apk`）。
  之前 1.8MB 的精简包仍保留在仓库发布记录中，但以完整包为准。
- **门禁修复**：`scripts/verify_apk.py` 原只扫描 `classes.dex`，
  多 dex 完整包会误报"R8 过度裁剪"；已改为扫描全部 dex
  （`classes.dex` + `classes2.dex` + …）。
- **测试状态**：94 个用例（8 测试类）全绿；`VERIFY PASS`；v2 签名有效。
- **构建环境**：JDK 17 + Gradle 8.13 + Android SDK 36。注意 AGP 8.11.1
  不兼容 Gradle 9.x，且仓库不含 `gradlew` 脚本，需用本机 Gradle 8.13。

## 架构不变量（回补时必须守住）

- 零存储权限（MediaStore 正统路径）
- 单 Activity + Compose Navigation
- MVI 单一 UiState + Intent
- 模块边界：feature → domain ← data/network
- 每版 CI 门禁：R8 保真 + 零权限扫描 + assembleRelease
