# 盘加速（accel-download）

全网盘多线程加速下载器 · Android 原生版（0.4）。

粘贴分享链接或登录网盘，多线程分块加速下载到本地，断点续传、崩溃续跑。

## 功能

- **多网盘浏览下载**：夸克、UC、天翼、蓝奏、百度、阿里云盘、迅雷、123云盘 8 家网盘的登录、浏览与下载
  - Cookie 型（夸克/UC/天翼/百度/蓝奏）：Web 官方登录页采集 Cookie，粘贴 Cookie 同样生效
  - Token 型（阿里/迅雷/123）：Web 登录后自动抓取令牌入库并续期，走各家 Web 同源 API 浏览下载
- **分享链接**：夸克（需登录转存）、123云盘（免登录）、蓝奏云（免登录）+ Google Drive / Dropbox / OneDrive / Box / Yandex 公开分享直链（免登录）→ 解析 → 勾选 → 批量下载
- **整夹下载**：点文件夹一键递归下载全部子文件，自动保留原目录结构
- **多线程加速**：Range 分块并发，按网盘自动分档并发，直链多节点轮换
- **断点续传**：块级 + 块内续传；进程被杀、重启、直链过期后自动恢复
- **内容校验**：分片下载时记录摘要、落盘前比对，损坏文件拒绝保存
- **稳定下载**：脏响应防护、僵尸连接看门狗、慢连接抢占、任务级自动重试、限流退避（遵循 Retry-After）
- **任务管理**：实时进度/速率、取消、重试、防重复排队
- **历史与日志**：下载历史、实时日志、崩溃报告落盘，便于反馈问题
- **精致界面**：极光蓝紫配色、圆润卡片式布局、渐变头部、语义状态徽章，支持深色模式

## 构建

环境：JDK 17、Gradle 8.13、Android SDK 36。

```bash
cd android
gradle assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`（完整包，约 12MB，含全部 ABI）。
发布门禁：`python3 scripts/verify_apk.py <apk>`。

## 目录

```
android/
├── app/            壳：Activity + 导航
├── build-logic/    Gradle 约定插件
├── core/
│   ├── domain/     纯 Kotlin 领域层
│   ├── data/       WorkManager 下载 Worker + 落盘
│   └── network/    OkHttp/Retrofit + 各网盘 API
└── feature/        首页/下载/分享/账号/历史/日志
```

## 隐私

- 登录走网盘官方页面，仅采集用户本人 Cookie
- 使用网盘网页版自身的公开 Web API，不逆向、不破解
- 请遵守各网盘服务条款

## License

见 [LICENSE](LICENSE)。
