# CODE-STUDY.md —— 同类项目源码精读笔记

> 与 [PEERS.md](PEERS.md) 的分工：PEERS 比的是**功能面与工程规格**（谁有什么），
> 本文比的是**实现细节**（同一件事他们怎么写的、为什么那样写、踩过什么坑）。
> 数据来源全部是可复现的源码位置，不是二手转述。

## 0. 方法与边界

读了四个仓库的实际源码（`git clone --depth 1`，2026-12 快照）：

| 项目 | 协议 | 读了什么 | 行数量级 |
|---|---|---|---|
| **YunX 云析** | AGPL-3.0 | `data/download/ChunkDownloader.kt`、`DownloadManager.kt`、`HttpRangePolicy.kt`、`DownloadSaver.kt`、`Agent.md` | 337 个 `.kt`，`DownloadManager` 单文件 179KB |
| **GeZi 鸽子下载** | AGPL-3.0 | `Core/Support/PanConnBudget.cs`、`Planning/AdaptiveChunkPlanner.cs`、`Storage/SequentialFileStorage.cs`、`Transport/H2ChunkTransport.cs`、`docs/OPTIMIZATION-STATUS.md` | 独立下载引擎，分层清晰 |
| **LinkSwift** | AGPL-3.0 | 只看了形态（油猴脚本，取直链不下载） | — |
| **netdisk-fast-download** | MIT | 只看了形态（Java 服务端解析） | — |

**边界说明**：YunX 与 GeZi 都是 AGPL-3.0。本文只提取**设计结论与失效模式**，
代码片段仅作引用说明，没有逐行搬运。panboost 的对应实现全部重写为
本项目风格（纯 Kotlin、可单测、Hilt 注入），不构成衍生作品。

---

## 1. 三家引擎的架构对照

| 维度 | panboost v7.6.0 | YunX | GeZi |
|---|---|---|---|
| 分片模型 | cursor 取块（天然工作窃取） | 固定 worker 领片 + 抢占 | 4096 片 + 8 片窃取深度 |
| 单文件并发 | 用户选，默认 512，上限 1024 | **硬夹 8** | 按网盘分档 512/256/64/16 |
| 传输层 | 强制 HTTP/1.1 | OkHttp 默认（h2 可能） | h1 默认，h2 可选（8×96 流） |
| 落盘 | N 个 part → 顺序合并（2× I/O） | 分片边合并边删 | 内存重排窗口 → 顺序写单文件（1× I/O） |
| 慢连接处理 | 45s 零字节击杀 | **按相对速度抢占 + cancel** | 看门狗 + 换连接 |
| 脏响应防护 | **DownloadGuard（语义级）** | 仅判 `text/html` | 仅判 `text/html` |
| 直链刷新 | **URL+Cookie 成对刷新** | 无（靠重试） | 状态机 + 原因枚举 |
| 断点续传 | 块内续传 | 块内续传 + 摘要 | `.qmeta` 事务化 |

一句话：**panboost 在"响应可信度"和"凭证生命周期"上领先，在"连接质量调度"和"落盘 I/O"上落后。**

---

## 2. 值得学的七个设计

### 2.1 慢连接抢占：标志位没用，必须 cancel

这是本次读代码最大的收获。YunX 的注释直接写了他们的踩坑过程：

> ★ 为什么必须有它（2026-10-23 用户实测「点重连没用」）：抢占/重连原先只置位
> `PreemptedException` 那套标志，而标志位是在**读循环里**检查的 —— 连接被 CDN
> 挂住时 `input.read()` 会一直阻塞到读超时，循环根本没机会跑，于是标志位形同虚设、
> 界面看着就是「点了没反应」。真正生效的前提是**主动 cancel 这条调用**。
> —— `ChunkDownloader.kt:115-121`

**panboost 的问题**：`StallGuardInputStream` 在 `read()` 返回后检查"距上次有效字节多久"。
这在**完全卡死**时有效（read 被 socket 超时打断），但对**持续低速**完全无效——
一条 5 KB/s 的连接每秒都有字节进来，45 秒看门狗永远不触发，一个 10MB 的块要跑 34 分钟。

YunX 的判定是**相对速度**而不是绝对静默：

```kotlin
// DownloadManager.kt:490
val avgPerConn = if (elapsedMs > 0 && workers > 0) downloaded * 1000 / elapsedMs / workers else 0L
val floor = maxOf(PREEMPT_MIN_BPS, avgPerConn / 2)   // 相对 + 绝对下限
```

他们的实测依据（`DownloadManager.kt:154-157`）：

> 网盘 CDN 是**按连接**限速的，且个别连接会落在慢节点上：真机日志（70.6MB 文件）
> 实测多数连接 40~80KB/s，少数只有 3~7KB/s。慢分片如果正好是收尾时唯一在跑的
> 那几路，总速就塌到 KB 级（日志实测：64 路里 61 路空转 37 秒，只为等最后 500KB）。

**已落地**：`ChunkPreemptor`（纯函数，14 个用例）+ Worker 内的 `BlockSlot` 登记表与看门狗协程。
关键实现点：

```kotlin
// 只置标志位无效，必须 cancel
fun markPreempt() {
    preemptCount++
    lastPreemptAtMs = System.currentTimeMillis()
    preempt.set(true)
    runCatching { call?.cancel() }
}
```

以及一个容易写错的地方：抢占后必须**在同一块上重试**。写成 `continue` 会
跳到 `cursor.getAndIncrement()` 取下一块，被抢占的块从此没人管，缺块要到
合并阶段才暴露。

**参数取值的取舍**（照搬他们的实测值，不是拍的）：

| 常量 | 值 | 依据 |
|---|---|---|
| `MIN_BPS` | 12 KB/s | 正常连接 40~80 KB/s，12 是 1/4 分位 |
| `MIN_AGE_MS` | 15 s | 避开 TCP 慢启动爬坡，否则误杀刚起步的片 |
| `COOLDOWN_MS` | 10 s | 换完连接要给新连接爬坡时间 |
| `MIN_REMAIN` | 128 KB | 换连接握手约 0.5s，剩余太少不划算 |
| `MAX_PER_CHUNK` | 3 | 全局慢时避免重连风暴 |
| `MAX_PER_TICK` | 2 | 避免大批连接同时重建 |
| `ENDGAME_INFLIGHT` | 3 | 收尾时放宽门槛——这正是"99% 卡住"的场景 |

---

### 2.2 每网盘连接预算：512 不是通用答案

GeZi 的 `PanConnBudget.cs` 开篇是一段 bug 复盘，讲的是"多网盘同时下载互相侵占"：

> 原来全程序只有一个静态 `SemaphoreSlim(512)`，夸克、UC、阿里、迅雷**共用**。
> 但四家的服务端配额是**各自独立**结算的：
> - 夸克：按**账号**限总连接，512 条能跑 20+ MB/s（实测）
> - UC：按**单 IP 总带宽** 7~8 MB/s，超过 256 条每条摊薄到 13 KB/s
> - 阿里：按**单 IP** 2.5~2.7 MB/s，64 条已到顶
> - 迅雷：按**单 IP** 封 16 条，再多 CDN 大面积 503
>
> 也就是说「夸克开 512 + 迅雷开 16」在服务端是两笔账，互不影响。
> 共用一个 512 只会让它们互相抢额度。

**panboost 的问题**：`DEFAULT_THREADS = 512` 对所有网盘一视同仁。
夸克 512 没问题（正好是他们实测的拐点），但迅雷 512 是**必然失败**——
不是"变慢"，是 CDN 大面积 503。

**已落地**：`PanBudget`（11 个用例）。设计上有个刻意的保守选择：
**只夹有实测数据的四家**（quark/uc/alipan/xunlei），没测过的网盘
（百度、蓝奏、天翼…）返回 `UNMEASURED` 原样放行——宁可不动，
也不拿猜的数字去削用户的速度。

---

### 2.3 分片粒度：2.7 倍差距的真正来源

GeZi 的 `AdaptiveChunkPlanner.cs` 有一段对照实验，控制变量做得很干净：

> 同一个 UC 文件（186,678,707 字节）、同样的 32 并发、同样的 OpenSSL 通道，
> - `StaticChunkPlanner`（32 片等分）→ **1.00 MB/s**
> - 自研引擎（4096 片、每连接 8 片窃取深度）→ **2.69 MB/s**
>
> 差 2.7 倍。根因不是通道、不是并发数，而是**分片粒度**：片少时一条慢连接
> 攥着一大块啃，其它连接干完就闲，总速度塌到几条慢连接之和。

**panboost 现状**：`block = total / (threads × 8)`，clamp 到 [512KB, 64MB]。
这个设计其实**已经对了**——`BLOCKS_PER_WORKER = 8` 就是"每连接 8 片窃取深度"，
而且 `cursor` 取块本身就是工作窃取。100MB 文件 / 512 线程 → 200 块（512KB 下限）。
不用改。这条记下来是为了以后别再"优化"成固定 10MB 大块。

---

### 2.4 RANGE_IGNORED 不能在片内退避

YunX 的注释点出了一个很隐蔽的性能陷阱：

> ★ 不再在片内指数退避：退避期间占着信号量配额，所有分片周期性集体停顿 =
> "900KB 忽快忽慢"根源。立即返回，由上层释放配额并领新片。
> —— `ChunkDownloader.kt:220-223`

而且他们对 RANGE_IGNORED 有**容忍度**而不是立即回退：

```csharp
// RANGE_IGNORED 容忍次数：CDN 偶发 200（限流中间态）前 N 次不触发整任务回退，
// 继续领新片；超过才回退单流
private const int RANGE_IGNORED_TOLERANCE = 3;
```

**panboost 现状**：`RANGE_IGNORED` → 换链重试 → 4 次后抛 IOException → **整个任务失败**。
没有"容忍 3 次再降级单流"的中间态。这是个真实的健壮性缺口，已列入下一版待办
（需要改 `coroutineScope` 的异常传播路径，风险中等，本版未动）。

顺带：panboost 没有 per-chunk 信号量（靠 `cursor` + worker 数天然限流），
所以"退避时占着配额"这个问题本来就不存在。**不改是对的。**

---

### 2.5 Range 探测必须校验 Content-Range

YunX 的 `getTotalSize` 用 `Range: bytes=0-0` 探测，并且**三重校验**：

```kotlin
if (response.code != 206) return@use null
val range = HttpRangePolicy.parse(response.header("Content-Range")) ?: return@use null
if (range.start != 0L || range.end != 0L) return@use null   // 必须正好是 0-0
range.total
```

他们的 `HttpRangePolicy.parse` 还做了合法性检查：`end >= start`、`end < total`。
panboost 的 `DownloadGuard` 已经覆盖了同样的语义（`BAD_RANGE`），**这条已经领先，不用改。**

---

### 2.6 错峰建连

YunX 有两个常量，简单但有效：

```kotlin
private const val STAGGER_CAP = 8
private const val STAGGER_MS = 25L
// 第 i 个分片首次请求前延迟 (min(i, STAGGER_CAP) * STAGGER_MS)
```

GeZi 在 `H2ChunkTransport` 里给了同样的动机说明：

> 512 路并发 = 512 条连接到 CDN，启动瞬间要打 512 次 TLS 握手，
> 代理/路由器/网卡全在这里排队，用户体感就是「一开始卡住、速度曲线一蹦一蹦」。

**已落地**：`STAGGER_CAP = 8`、`STAGGER_MS = 25`，最大错峰 200ms。
副作用是好的——同时也是一个反风控特征：真人浏览器不会同时开 512 条连接。

---

### 2.7 落盘：2× I/O 与峰值磁盘

GeZi 的 `SequentialFileStorage` 把"为什么值得做"列成了四条：

> - 全程顺序 I/O：机械硬盘不需要寻道
> - 任意时刻已落盘部分都是有效前缀 → **可以边下边看**
> - 不需要额外的分片文件，磁盘占用 1×
> - I/O 量 1×（对比「独立分片 + 合并」是 2×：写分片一次、读回再一次）

实现是"内存重排窗口（默认 32MB）→ 严格按偏移递增刷盘"，代价是窗口满时
写入方阻塞（背压），"这会自动把过快的连接压下来，而不是让内存无限增长"。

YunX 走了另一条路但目标一致——`DownloadSaver` 的注释：

> 与 `save` 的区别：不接收源文件、不自己做拷贝，由调用方**边合并分片边写入、边删分片**。

**panboost 现状**：N 个 part → 顺序合并 → 最后才删目录。峰值磁盘 2×，
8GB 文件要 16GB 空闲，Android 上经常直接 ENOSPC，用户看到的是"下载完成但保存失败"。

**本次先做低风险的那一半**：合并时每拷完一个 part 就删掉，峰值从 2× 降到约 1×。
完整的"单文件随机写 + 重排窗口"需要绕开 MediaStore 的不可 seek 限制
（YunX 用 SAF，GeZi 是 Windows 无所谓），属于下一版的重构。

顺带一条小但实在的：YunX 的大文件拷贝缓冲是 **1MB**，注释写着
"默认 `copyTo` 8KB 对 GB 级文件是灾难，IO 次数过多导致保存极慢"。
panboost 的 `COPY_BUF` 已经是 100KB 量级，方向一致。

---

## 3. 一个被修正的自我结论：HTTP/2

v7.6.0 我实测了"8 并发 × 4MB，h1 多连接 vs h2 单连接"，结论是 h1 快 1.66~2.04 倍，
并据此强制了 `Protocol.HTTP_1_1`。读到 GeZi 的 `H2ChunkTransport` 后需要**修正表述**：

> 为什么是 8 条连接 × 96 条流：服务端每连接上限 128 条流，96 只用到 75%……
> 拥塞窗口是每条 TCP 独立的。8 条连接 = 8 个独立窗口，丢包只影响其中一条，
> 不会像 4 条时那样一次收缩带走四分之一带宽。
> —— `H2ChunkTransport.cs:22-40`

也就是说 **"h2 慢"只在"单连接复用"这个配置下成立**。GeZi 的解法不是放弃 h2，
而是"8 条 h2 连接各跑 96 条流"，等价于 768 个槽位、8 个独立拥塞窗口。

**但他们的最终选择和我们一样**：

> ⚠️ 这是**可选**通道，默认不启用（见 `FusionDownloader` 里 `job.UseH2` 的判断）。
> 环境变量 `GEZI_H2=1` 才切过来，为的是能和 h1 直接对比、出问题一键退回。

所以 v7.6.0 的结论**结论对、理由不完整**。正确表述应该是：

- 单连接 h2 复用 → 确定变慢（实测 1.66~2.04x 差距）
- 多连接 h2（8×96）→ 理论等价甚至更优，但复杂度高、故障域大、需要服务端配合
- 两家成熟实现（aria2、GeZi）**生产默认都是 h1**

结论不变，但我不该把"h2 慢"写成普适规律。已在本文更正。

---

## 4. 两家结论互相冲突的地方（说明"分档"才是对的）

| 项目 | 单文件 Range 并发 | 理由 |
|---|---|---|
| YunX | **硬夹 8** | 「迅雷等 CDN 对单文件并发 Range 有阈值，超过约 8 个会把多余请求降级为 200 整文件」 |
| GeZi | 夸克 **512** | 实测 512 条能跑 20+ MB/s |

这两条并不矛盾——**说的是不同网盘**。但它恰好证明了"一个全局并发数"是错的方向：
YunX 因为要兼容迅雷，把上限压到 8，代价是夸克上浪费了 64 倍并发；
GeZi 按网盘分档，同一份代码在两家都能跑满。

这也是 `PanBudget` 存在的理由，比任何单一数字都可靠。

---

## 5. panboost 已经领先、不要"学回去"的三项

读代码时要警惕"看见别人有就抄"。这三项是 panboost 确实做得更好：

1. **脏响应语义校验**。YunX 和 GeZi 都只判 `Content-Type: text/html`。
   但 Cloudflare 挑战页可以返回 `application/octet-stream`，WAF 拦截页可以是 200 + 二进制壳。
   panboost 的 `DownloadGuard` 校验 `Content-Range` 与请求区间是否一致、嗅探 512 字节
   判挑战特征、看 `cf-mitigated` 头——15 个用例。这是"下载 100% 但文件损坏"的唯一根治点。

2. **直链与 Cookie 成对刷新**。GeZi 有 `LinkRefreshReason` 状态机（做得比我们细），
   但没有触及 `__puus` 轮换导致"新链配旧 Cookie"的死锁。panboost 的
   `LiveCookieProvider`（TTL 30s + 刷新前强制失效）是必要的。

3. **凭证与日志脱敏**。YunX 有 `LogRedactor`（URL/Cookie/token 打码），
   这个我们确实没有——**这条是要学的**，不是领先项。列在这里是为了说明
   "他们也不是样样都好"，避免下一篇又反过来说。

---

## 6. 本次落地的改动

| # | 改动 | 来源 | 风险 |
|---|---|---|---|
| 1 | `ChunkPreemptor` + `BlockSlot` + 看门狗协程（慢连接抢占，主动 cancel） | YunX | 中 |
| 2 | 抢占后**同块重试**（不是取下一块） | 自查（照抄会丢块） | 低 |
| 3 | `PanBudget` 按网盘夹并发（只夹有实测的四家） | GeZi | 低 |
| 4 | 错峰建连 `min(i,8) × 25ms` | YunX | 低 |
| 5 | 合并时边拷边删（峰值磁盘 2× → 1×） | YunX | 低 |

验证：`:core:domain:test` **62 个用例全绿**（新增 `ChunkPreemptor` 14 + `PanBudget` 11）。

---

## 7. 还没做、但值得做的

按"收益/风险"排序：

| 优先级 | 项 | 为什么 | 风险 |
|---|---|---|---|
| P0 | RANGE_IGNORED 容忍 3 次后降级单流 | 现在直接整任务失败 | 中（改异常传播路径） |
| P1 | 单文件顺序落盘 + 重排窗口 | 1× I/O、可边下边看、免合并 | 高（Android MediaStore 不可 seek） |
| P1 | `LogRedactor` 日志脱敏 | 现在日志里有完整 URL 和 Cookie | 低 |
| P2 | 跨任务每网盘信号量（不只夹单任务） | 多任务同网盘会互相抢额度 | 中 |
| P2 | 块级摘要校验（合并时逐片比对） | 现在只校验总长度 | 中（CPU 成本） |

---

*源码引用均为 2026-12 浅克隆快照。YunX / GeZi / LinkSwift 为 AGPL-3.0，
netdisk-fast-download 为 MIT。本文只记录设计结论与失效模式，未复制其代码。*

---

## 8. 第二轮：跨语言读了六个下载引擎（v7.8.0）

上一轮只读了同赛道的 YunX 和 GeZi。这一轮把范围拉开到**不同语言、
不同协议、不同年代**的引擎，专门找"我们以为自己已经做对了"的地方。

### 8.1 aria2：分块下载的教科书，但它的"重试哲学"不适用于网盘

`src/Piece.h:69` 把块定死在 16KB，`OptionHandlerFactory.cc:502` 里
`--min-split-size` 默认 **20MB**。这两个数字决定了它的行为：文件被切成
16KB 的 piece，一条连接只在"连续缺失 ≥ 20MB"时才被允许新开。

真正有意思的是 `BitfieldMan::getSparseMissingUnusedIndex`（`BitfieldMan.cc:244`）：

```cpp
if (currentRange.startIndex > 0) {
  if (bitfield::test(useBitfield, blocks, currentRange.startIndex - 1)) {
    currentRange.startIndex = currentRange.getMidIndex();   // 取中点
  }
}
```

**新连接不是从缺口头部开始，而是从缺口中间开始。** 理由很实际：如果
所有连接都从缺口头部往后啃，先到的连接会挤在头部，后到的要跳过前面
已分配的区间，边界计算容易打架；从中点切则天然把剩余工作量二分。

这跟我们"预先把文件切成 threads×8 个等长块、按游标领"是两条路：
aria2 是**运行时分配**，我们是**启动时规划**。后者简单，代价是尾部
一定有一个"最后一块"的拖尾。

### 8.2 Gopeed：把"帮别人干活"写成了显式机制

`internal/protocol/http/fetcher.go:42-44`：

```go
// When a connection finishes its chunk, it can "steal" work from slow connections.
stealThresholdSeconds = 3
stealMinChunkSize     = 512 * 1024
```

而 `helpOtherConnection`（同文件 1255 行起）的逻辑是：

```go
remain := conn.Chunk.remain()
if remain > maxRemain && remain > minSplitSize*2 { maxRemainConn = conn }
...
splitPoint := chunkEnd - maxRemainConn.Chunk.remain()/2
newChunk := newChunk(splitPoint+1, chunkEnd)
maxRemainConn.Chunk.setEnd(splitPoint)
```

**连接之间可以互相切分工作量**，切的是"剩余最多"的那条的后半段。这比
"worker 领固定块"多一层弹性：快的连接不会闲着等慢的。

它的重试预算也值得看（`retry_policy.go`）：每条连接有自己的配额，
用完之后进入 `retrySpent` 状态**等同伴成功来复位**——不是全局冷却，
而是"只要还有一条连接在正常下载，就说明服务端没整体崩，值得再试"。

### 8.3 AB Download Manager：safeZone——拆分前必须先知道"写到哪了"

`part/PartSplitSupport.kt` 是这套代码里最讲究的一处：

```kotlin
@Volatile var safeZone = part.current - 1
fun remainingSafe(): Long = (safeZone + 1 - part.current).coerceAtLeast(0)
fun splitPart(): RangedPart? {
    val delta = part.to!! - safeZone
    val safeZoneToEnd = safeZone + divideDelta(delta)
    ...
}
const val SAFE_ZONE_SIZE: Long = 128 * 8192   // 1MB
```

`safeZone` 的含义是"这一段已经确认写进磁盘了"。拆分只允许发生在
safeZone 之后，否则原来的写者和新的写者会覆盖同一段字节。

**这一条直接决定了我这次不做动态拆分**：panboost 的 part 文件写入位置
是隐式的（就是文件当前长度），没有 safeZone 概念，贸然加拆分等于引入
一个数据竞争。要做就得先把"写入进度"显式化。

### 8.4 okdownload：把 4xx 拆成七种，每种处置都不同

`DownloadStrategy.getPreconditionFailedCause` 是我见过分类最细的：

| 响应 | 判定 | 处置 |
|---|---|---|
| 412 | `RESPONSE_PRECONDITION_FAILED` | 重下 |
| 200/206 但 etag 变了 | `RESPONSE_ETAG_CHANGED` | 重下 |
| 201 且已有进度 | `RESPONSE_CREATED_RANGE_NOT_FROM_0` | 重下 |
| 205 且已有进度 | `RESPONSE_RESET_RANGE_NOT_FROM_0` | 重下 |
| 416 + 长度有效 + 可续传 | 特例放行 | **继续** |

而且它续传时会主动带上 `If-Match: <etag>`（`HeaderInterceptor.java:74`），
让服务端替它做一致性判断——比自己比对更可靠。

我们这次只搬了 416 那一条（`RANGE_UNSATISFIABLE`），因为网盘 CDN 对
`If-Match` 的支持情况不明，贸然带上可能把正常请求打成 412。

### 8.5 N_m3u8DL-RE：并发在网络上，串行在磁盘上

`BinaryDownloadManager.DownloadRangesAsync` 的骨架值得整段抄进脑子里：

```
SetLength(resumeOffset) → 并发取块进内存窗口（≤32）→ 严格按序写盘
→ 每满 flushThreshold 就 Flush(flushToDisk:true) 再 WriteMetadata(written)
```

**先 fsync 再写元数据**这个顺序是精髓：元数据里的偏移永远指向"确实在
盘上"的字节。崩溃后 `SetLength(resumeOffset)` 截断，天然一致，不需要
任何"哪些块完整"的位图。

它的并发上限也很有意思：`Math.Min(threadCount, 16)`，窗口 `Min(concurrency*2, 32)`
——再高的线程数对单文件收益递减，它直接封顶。

### 8.6 Ghost-Downloader-3：`resumeSaved()`

Python 项目，但 `task_service.resumeSaved()` + `checksum.py` 的组合说明
它把"重启后恢复任务"当成一等公民。这一条反过来印证了 7.1 的结论：
**能不能续传，取决于你有没有把"续传凭据"落盘**，而不是取决于你有没有
写 part 文件。

### 8.7 这一轮改了什么

| # | 改动 | 一句话理由 |
|---|---|---|
| 1 | 运行中 Range 降级 | 探测过了不等于一直支持，CDN 按负载决定 |
| 2 | `PartsManifest` 控制文件 | part 长度只能证明"下过"，不能证明"属于这个文件" |
| 3 | 稳定任务 id（tag） | 重试换 work id → 换目录 → 从 0 重下 |
| 4 | 416 单列 | "文件变了"和"服务端不老实"处置方向相反 |
| 5 | 过期分片回收 | 能续传之后，弃用任务的分片会一直占 cacheDir |

顺带修掉一个**潜伏的真 bug**：`DownloadTaskParamsStore` 按 `task.id` 写、
`toTask()` 按 `workId` 读——键根本对不上，所以 v7.5.0 声称修好的
"重试变成模拟下载"其实一直是坏的。稳定 id 一并把它修了。

### 8.8 明确不做的

| 项 | 出处 | 为什么不做 |
|---|---|---|
| 动态拆分（最大剩余对半） | aria2 / Gopeed | 需要 safeZone 语义，收益小于风险 |
| 顺序落盘 + 提交偏移 | N_m3u8DL-RE / GeZi | 要重构 MediaStore 写入层，列为下一版 |
| `If-Match` 强一致 | okdownload | 网盘 CDN 支持情况不明，可能把正常请求打成 412 |
| 分片 SHA-256 摘要 | YunX | 没有权威值可比对，只增 CPU 开销 |
| 每连接独立重试配额 | Gopeed | 全局错误预算已覆盖，收益边际 |
