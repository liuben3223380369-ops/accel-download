# 同类开源项目横评（2026-12 实测抓取）

> 本文回答一个问题：**PanBoost 在开源生态里到底站在哪个位置，谁是真对手，
> 差距在哪。**
>
> 数据来源：GitHub Search API 实抓（2026-12-09），Star / Fork / Issue 数为
> 当日快照；功能面来自各项目 README 与代码，不采信二手转述。

## 一、怎么找的

用 GitHub Search API 跑了 8 组关键词（`quark downloader`、`网盘 下载 加速`、
`pan downloader android`、`cloud drive downloader android`、`网盘 直链`、
`多线程下载 安卓` 等），去重后 41 个候选，按"是否真的解决同一问题"筛出 8 个。

**筛选标准**（三条全中才算同类）：
1. 目标用户是"想从网盘把文件高速拿下来的人"
2. 自己实现下载引擎或直链解析，不是套壳 aria2 的 GUI
3. 近一年有提交

被排除的典型：`aria2`/`Motrix`/`Gopeed`（通用下载器，无网盘协议）、
`OpenList`/`Alist`（挂载/列目录，不是下载器）、各类"直链在线解析站"
（无客户端）、纯 README 引流仓库（`clianpro` 只有 1KB）。

## 二、全景

| 项目 | ★ | 语言 / 平台 | 形态 | 最近推送 | 许可 |
|---|---|---|---|---|---|
| [LinkSwift](https://github.com/hmjz100/LinkSwift) | 42,873 | JavaScript（油猴脚本） | 浏览器内取直链 | 2026-11-28 | AGPL-3.0 |
| [YunX 云析](https://github.com/CYQawa/YunX) | 10,380 | **Kotlin + Compose / Android** | **App** | 2026-12-06 | AGPL-3.0 |
| [GeZi 鸽子下载](https://github.com/huaotem-bot/GeZi-downloader) | 4,418 | C# / Windows | 桌面 App | 2026-12-06 | AGPL-3.0 |
| [netdisk-fast-download](https://github.com/qaiu/netdisk-fast-download) | 3,586 | Java（Vert.x） | 服务端解析服务 | 2026-12-08 | MIT |
| [baidujiexi_app](https://github.com/ikooc/baidujiexi_app) | 252 | Dart / Flutter | App（双端） | 2026-10-12 | GPL-3.0 |
| [JieXi 解析](https://github.com/chanha666/JieXi) | 18 | **Kotlin** / Win+Android | App 双端 | 2026-10-11 | AGPL-3.0 |
| [QuarkDownloader](https://github.com/Ruk1ng001/QuarkDownloader) | 22 | Go | CLI | 2025-01-21 | 无 |
| [PanDownloader](https://github.com/onisuly/PanDownloader) | 78 | Go | CLI | 2020-04-17 | 无 |
| **PanBoost**（本仓库） | 2 | Kotlin + Python / Android | App | 2026-12 | MIT |

三个观察：

- **Star 与工程质量几乎不相关**。LinkSwift 42.8k★ 是油猴脚本（取直链，
  不下载）；GeZi 4.4k★ 才两个月。Star 数衡量的是"传播"，不是"引擎深度"。
- **AGPL-3.0 是这批项目的主流许可**（5/8）。原因见 GeZi README 的自述：
  它参考了 LinkSwift / YunX / wenxi 的实现经验，而 GPL→AGPL 单向兼容，
  想合法复用就必须跟着切 AGPL。
- **Android 端真正的对手只有两个**：YunX（Kotlin，10.4k★）和 JieXi
  （Kotlin，双端，18★）。

## 三、真对手：YunX

同语言、同平台、同形态，4 个月 10.4k★，是 PanBoost 最该对标的一个。

| 维度 | YunX | PanBoost |
|---|---|---|
| 网盘（可下载） | **10**：夸克/UC/迅雷/百度/139/123/115/光鸭/蓝奏/蓝奏优享 | 5：夸克/UC/天翼/蓝奏/百度 |
| 分享链接 | 10 家 + **自动匹配提取码** | 3 家：夸克/123/蓝奏 |
| 视频平台 | 抖音/小红书/快手/微博/AcFun/B站/Pixiv | 无 |
| **并发上限** | **32** | **512 默认 / 1024 上限** |
| 断点续传 | ✅ 保存请求头 + 固定分片规划 | ✅ 块级 + 块内续传 |
| 在线预览/播放 | ✅ 逐请求带 Referer/Cookie（直链不再 403） | ❌ |
| 免转存 + 转存清理 | ✅ | ✅ 夸克（`pwd_id`+`stoken`+`fid` 直接取链） |
| 认证备份加密 | ✅ 用户口令派生密钥 + AES-GCM | ❌（Cookie 明文存 SharedPreferences） |
| 许可 | AGPL-3.0 | MIT |

**最该抄的一条不是功能，是并发值。** YunX 上限 32，PanBoost 默认 512 ——
差 16 倍。结合 GeZi 的实测（见下），PanBoost 的默认值明显在激进端。

## 四、工程规格最像的：GeZi

虽然是 Windows/C#，但它是唯一一个把下载引擎当"资产"在写的项目，规格与
PanBoost 高度重合——两边独立踩到了同一批坑。

| 机制 | GeZi | PanBoost |
|---|---|---|
| 每网盘独立连接预算 | **夸克 512 / UC 256 / 阿里 64 / 迅雷 16**（按服务端实测拐点取默认） | v7.6.0 起 `ConcurrencyMemory` 跨任务学习（不写死） |
| 慢连接看门狗 | ✅ | ✅ `StallGuardInputStream` |
| 限速自适应 | ✅ 被限流退避，空闲恢复 | ✅ `Aimd` 乘性回退 3/4 + 加性试探 |
| 断点续传 | ✅ 含免转存任务 | ✅ 块级 + 块内 |
| 落盘方式 | **统一共写一个文件**（SSD/HDD 自适应，机械盘走大批量合并） | part 文件 + 合并（多一次全量拷贝） |
| 空间预检 | ✅ 下之前先查目标盘 | ❌ |
| 导出直链 | ✅ 纯直链 / curl / aria2c 三格式 | ❌ |
| 边下边播 | ✅ VLC 播已下部分 | ❌ |

两处值得注意：

1. **"每网盘独立连接预算"和 PanBoost 的 `ConcurrencyMemory` 是同一目标，
   解法不同**。GeZi 把实测拐点写死成默认值（离线标定）；PanBoost 在线学习。
   两者可以合并：**默认值按网盘分档（离线标定）+ AIMD 在线微调**。
   这是下一版性价比最高的一步。
2. **落盘架构的差异是真实的性能差**。GeZi 所有连接写同一个文件，没有合并
   阶段；PanBoost 写 N 个 part 再顺序合并，等于**多写一遍全量数据**。
   Android 的 MediaStore 输出流不可 seek，所以不能直接照搬——但可以改成
   "先写应用私有目录的单个随机写文件（`RandomAccessFile` 可 seek），
   完成后一次性拷进 MediaStore"，能把双写降为单写 + 一次顺序拷贝。

## 五、生态位：谁在解决哪一段

```
分享链接 ──解析──> 直链 ──下载──> 文件
   │                 │            │
LinkSwift(42.8k)     │        PanBoost / YunX / GeZi / JieXi
netdisk-fast(3.6k)───┘        （引擎 + 产品）
（只做解析，不做下载）
```

- **LinkSwift / netdisk-fast-download 只做"解析"**：输入分享链接，输出直链。
  它们的价值是**协议情报**（哪家网盘哪个接口、要什么凭证），不是引擎。
  netdisk-fast 的 README 里有各网盘的接口变更时间线，是很好的失效预警源。
- **PanBoost / YunX / GeZi / JieXi 做"解析 + 下载 + 产品"**，区别在平台与
  网盘覆盖。
- **没有人同时做好"引擎深度"和"网盘广度"**：YunX 广度最好（10 家）但并发
  只有 32；GeZi 引擎最细但只有 4 家且锁死 Windows；PanBoost 引擎深度不输
  GeZi，但只有 5 家、且缺产品面功能。

## 六、结论：PanBoost 的差异化在哪

**已经领先的（应写进 README 当作卖点）**：

1. **脏响应防护**——横评的 8 个项目里**没有一个**校验响应内容语义。
   这是"下载 100% 但文件损坏"的根因，PanBoost 是唯一处理了的。
2. **直链过期 + Cookie 成对刷新**——GeZi 只写了"直链失效能接着下"，
   没有触及 `__puus` 轮换导致"新链配旧 Cookie"这个死锁。
3. **HTTP/1.1 强制**——实测 1.66~2.04x，横评项目里没见任何一家显式处理
   （多半是默认协商 h2 而不知情）。

**明确落后的（按性价比排序）**：

| 优先级 | 差距 | 参考实现 | 成本 |
|---|---|---|---|
| P0 | 并发默认值 512 过激进 | YunX 32 / GeZi 每网盘 512·256·64·16 | 低（改常量 + 分档表） |
| P1 | 网盘覆盖 5 vs 10 | YunX | 中（每家一套 API） |
| P1 | 落盘双写 | GeZi 共写单文件 | 中（改 part 模型） |
| P2 | 在线预览/边下边播 | YunX / GeZi | 中高 |
| P2 | 空间预检 | GeZi | 低 |
| P2 | 导出 curl/aria2c | GeZi | 低 |
| P3 | 认证备份加密 | YunX（AES-GCM） | 低 |

## 七、一个必须正视的合规风险

PanBoost 是 **MIT**，而横评里 5/8 是 **AGPL-3.0**。

GeZi 的 README 把这件事说得很直白：

> 本项目的多网盘协议实现参考了同样以 AGPL-3.0 发布的开源项目
> （LinkSwift、YunX、wenxi）。AGPL-3.0 与 GPL-3.0 是单向兼容的……
> 把许可证统一切到 AGPL-3.0，才能合法地复用这些项目的实现经验。

含义：**"参考实现经验"在 AGPL 语境下已经构成衍生**。PanBoost 的 ROADMAP
里多处引用 "YunX 实锤形态"、"OpenList quark_uc 驱动规格"——如果这些是
"读了对方源码后照着写"，MIT 声明就有瑕疵；如果是"独立抓包验证协议"，
则 MIT 成立。

两条出路（需仓库所有者决策，本文不做判断）：

1. **保持 MIT**：明确"只做协议抓包与黑盒验证，不读 AGPL 项目源码"，
   并在 README 注明实现来源。
2. **切 AGPL-3.0**：承认参考关系，换取后续可以合法复用生态里的实现。

> 这不是法律意见，只是把风险摆到明面上——继续装作不存在，将来某天会被
> 人指出来，成本比现在处理高得多。

---

*抓取时间：2026-12-09。Star/Fork/Issue 为当日快照，功能描述以各项目
README 与代码为准。*
