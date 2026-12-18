<div align="center">
  <img alt="小茵记录图标" src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" height="128">
  <h1>小茵记录 · 定制增强版 &amp; NAS 伴生阅览室</h1>
  <p>基于 <code>zimya/index_record</code> 深度演进的 Android LSPosed 社交内容自动存档、端云协同与 NAS 私人数字图书馆套件</p>

  <p>
    <a href="https://github.com/pixelbrook-lab/index_record/releases">
      <img alt="GitHub Release" src="https://img.shields.io/github/v/release/pixelbrook-lab/index_record?sort=semver">
    </a>
    <a href="https://github.com/pixelbrook-lab/index_record/releases">
      <img alt="GitHub Downloads" src="https://img.shields.io/github/downloads/pixelbrook-lab/index_record/total">
    </a>
    <a href="https://github.com/pixelbrook-lab/index_record/blob/feat/custom-enhancements/LICENSE">
      <img alt="License" src="https://img.shields.io/github/license/pixelbrook-lab/index_record">
    </a>
    <img alt="Platform" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84">
    <img alt="LSPosed" src="https://img.shields.io/badge/LSPosed-API%20102-green">
    <img alt="Docker" src="https://img.shields.io/badge/NAS%20Companion-Docker%20Compose-2496ED">
  </p>
</div>

## 项目定位

本项目是开源项目 [zimya/index_record](https://github.com/zimya/index_record) 的个人定制增强 Fork，现已演进为 **「Android 端自动捕获 + NAS 伴生容器离线归档与算力卸载」** 的完整双端方案：

- **Android 客户端**（本仓库根目录）：基于现代 Xposed（LibXposed API 102）无感捕获社交平台内容并持久化到本地，支持离线阅读、端侧检索以及与自建 NAS 的双路由自动同步。
- **NAS 伴生容器与 Web 阅览室**（[`nas-companion/`](nas-companion/)）：面向飞牛 fnOS 及任意 Linux Docker 宿主机的独立后端 + Web 前端服务，将数万级历史归档、原图防盗链缓存、RapidOCR 识图、GPU/ONNX 语义与以文搜图算力全部卸载至 NAS，显著释放手机空间与耗电。

> **反馈边界说明**：本仓库新增的平台支持、NAS 伴生容器、旁路原图直传、自定义图标及同步/索引加固均由本 Fork 独立维护。遇到任何问题请直接在本仓库提交 Issue，请勿前往上游仓库反馈 Fork 专属问题。

---

## 本 Fork 最新核心功能

### 1. NAS 伴生协同容器 & 「小茵阅览室」Web 数字图书馆（`nas-companion/`）
- **[NAS 1.2.0 独立部署包](https://github.com/pixelbrook-lab/index_record/releases/tag/nas-v1.2.0)** · [安装、升级与恢复说明](nas-companion/README.md)。新增讨论归并与分页定位、收录日历、历史版本检索、以图搜图、智能文件夹、资源链接、收录统计、单篇离线摘录、缺图修复、空间分析、完整备份与恢复演练。沿用 Android 0.12.1 的同步协议。
- **断点补传和逐条核验**（Android 0.12.1 + NAS 1.0.1）：启动应用、恢复网络或接通电源时按同步策略核对本地记录与快照，拒收项留在手机。清理前通过 `/api/v1/sync/verify-content` 分批比对记录正文、版本和快照摘要，在本地事务中复查后再释放空间。旧容器仍可同步，升级后才能使用新版清理。
- **三栏私人数字图书馆 Web 阅览室**：
  - 时间流多维筛选（平台 / 类型 / 作者 / 日期 / 星标 / 私密标签 / 仅主帖 / 仅含图）、评论树嵌套渲染与评论配图灯箱、历史快照 Diff 差异对比；
  - 独立原图图廊视图与支持滚轮缩放、拖拽平移和一键「回跳原帖」的高清灯箱；
  - 控制中心支持一键配对链接/离线二维码签发、后台队列实时监控与启停/重试、模型连通性测试、每日 SQLite 分页在线热备、Backup Zip 双向迁移与 Markdown 批量导出。
- **四路混合检索 & GPU / INT8 多模态引擎**：
  - 完整对齐端侧的 **SQLite FTS5 全文精确 + RapidOCR 识图 + 文本语义向量 + SigLIP2 多模态以文搜图** RRF 融合排序；
  - 支持接入外部 **Ollama**（附带 [`docker-compose.gpu-intel.yml`](nas-companion/docker-compose.gpu-intel.yml) 支持 Intel Arc 独显 / 核显 Vulkan GPU 加速运行 `bge-m3`）、OpenAI 兼容接口或内置 FastEmbed ONNX；
  - 内置 **SigLIP2 INT8** 视觉双塔以文搜图，采用双塔推理互斥锁 + 空闲 180 秒自动卸载 + `malloc_trim` 内存回收，搭配 RapidOCR 周期引擎回收与流式零停机影子重建，在 4 GiB 内存上限容器下长期低内存稳跑；
  - 针对微博 / NGA / 小红书等窄过滤子集引入 USearch 精确余弦子集打分（`search_subset`），彻底消除小平台语义搜索与以文搜图被主流平台挤出导致的漏召回。
- **端云双路由自动切换 & 手机端实时状态看板**：
  - 自动探测家庭局域网直连与外网严格 TLS HTTPS 反代（支持 singleflight 并发探活合并、切网自动失效缓存与重试，并通过 `NasTransportSecurityInterceptor` 网络层硬阻断公网明文 HTTP 与 30x 降级重定向）；
  - 手机端支持透明接入 NAS 远程四路混合检索（离线时自动无缝降级手机本地 FTS5）、冷热记录双向评论合并回源，以及在「设置 → NAS 伴生协同」内直接查看 NAS 入库进度、原图/OCR/向量队列与磁盘余量。

### 2. 全平台通用「手机端旁路直传原图」开关
- 针对需要登录态或强防盗链保护（如 S1 附件等）导致 NAS 服务端无法匿名拉取的原图，可在「设置 → NAS 伴生协同」开启通用原图旁路直传（支持仅 Wi-Fi 与断网恢复 `NetworkCallback` 自动补传）；
- 宿主内通过 **OkHttp3 + `RealCall` 兜底 + `HttpURLConnection` + R8 混淆免疫 Glide 动态发现 + Fresco `NetworkFetchProducer`** 多通道捕获已加载原图，经最小体积、图片头尺寸与杂图域名过滤后，**零 Cookie、零账号信息**直接中继上传至 NAS（`/api/v1/media/exists` 批量去重 + `/api/v1/media/upload` 落盘复活）；
- 未关联正式记录的预传图默认标记 `SKIPPED`，仅在正式帖子同步关联后激活 OCR 与视觉索引，避免宿主 App 界面杂图污染图库与检索。

### 3. 新增小红书 & Stage1st（S1 Next Goose）完整支持与解析加固
- **小红书**：自动捕获并解析图文笔记、视频笔记及一/二级评论，原比例大图展示、评论树关联与一键拉起原笔记；NAS 端内置 HEIF/HEIC 自动转码 JPEG。
- **Stage1st（S1 Next Goose）**：适配 `me.ykrank.s1next` 捕获主帖与楼层引用树，NAS 端内置 S1 官方表情包（含老版 `face/*.gif` 到 `face2017` 自动映射），离线零外网还原。
- **解析与同步稳定性加固**：修复知乎 HTML v1 回答 `parentId` 断链与空时间戳问题、贴吧永久删帖与知乎空响应坏包死循环、超 40MP 长图/超清图自动等比降采样归档、`http/https` 双向图床去重匹配、B 站带类型前缀索引评论关联、配置与同步账本防损坏覆写保护等。

### 4. HyperOS / MIUI 离线与冻结宿主队列 Root 兜底同步
- 内置 `RootQueueDrainer`：在强后台管控 ROM 拦截冷态关联启动或宿主被墓碑冻结时，授予 Root 权限即可经 `su --mount-master` 按 200 条/批安全流式回收积压队列，遵循 `.sync.lock` 互斥锁并自动恢复 SELinux 上下文；无 Root 授权时静默跳过零侵入。

### 5. 息屏自动建索引 / 亮屏秒停
- 搜索设置支持「仅息屏时」「息屏且充电时」「息屏且 Wi-Fi」三种端侧建索引触发策略，亮屏瞬间立即中止推理释放资源。

### 6. 定制分支图标与 6 套可切换桌面皮肤
- 默认图标升级为《创约》第 1 卷平安夜造型（圣诞帽、安全别针修女服与头顶三花猫斯芬克斯）；
- 在「设置 → 外观设置 → 桌面图标」内置 6 套原著服装主题图标（圣诞斯芬克斯、经典修女服、新约 22R 晚宴礼服、旧约 1 卷兔耳睡衣、紫蓝新年和服、旧约 9 卷大霸星祭啦啦队），支持即时切换。

---

## 仓库目录结构

```text
.
├── app/                   # Android 客户端与 LSPosed 模块源码（Kotlin / Java / Jetpack Compose）
├── nas-companion/         # 飞牛 NAS / Docker 伴生容器（FastAPI 后端 + React Web 阅览室）
│   ├── backend/           # 归档库、FTS5、USearch 向量、RapidOCR、防盗链媒体代理与 API
│   ├── frontend/          # 「小茵阅览室」Web 前端（React + Vite + TypeScript）
│   ├── docker-compose.yml # 单容器标准部署编排
│   ├── docker-compose.gpu-intel.yml # 可选：Intel Arc / 核显 Vulkan GPU 加速 Ollama 栈
│   ├── Dockerfile         # 多阶段生产镜像（前端编译 + Python 运行时 + gosu 自动权限修正）
│   └── README.md          # NAS 部署、GPU 加速、反代与配对详细说明
└── README.md              # 本说明文档
```

---

## 支持平台一览

| 平台 | 已支持内容类型 | 备注 |
|---|---|---|
| **小红书** | 图文笔记、视频笔记、一/二级评论 | **本 Fork 新增** |
| **Stage1st (S1 Next Goose)** | 主帖、楼层回复、楼层引用树、内置表情包 | **本 Fork 新增** |
| **知乎 / 知乎++** | 问题、回答（含盐选专栏与完整问答父子关联）、文章、想法 | 同步上游 + 本 Fork 加固 |
| **豆瓣** | 条目、书评、影评/乐评长评、短评、广播、动态、日记、小组话题 | 同步上游 |
| **百度贴吧 / Tieba Lite** | 主帖、楼层、楼中楼 | 同步上游 + 删帖死循环修复 |
| **微博** | 博文、回复、超话 | 同步上游 |
| **哔哩哔哩（国内 / 国际版）** | 图文动态、视频详情、评论 | 同步上游 + 双向图床去重 |
| **网易云音乐** | 歌曲、歌单、专辑、播客详情与评论回复 | 同步上游 |
| **酷安** | 动态、图文、点评、问答 | 同步上游 |
| **虎扑** | 帖子、回复 | 同步上游 |
| **小黑盒** | 帖子、长文、回复 | 同步上游 |
| **NGA 玩家社区** | 帖子、回复 | 同步上游 |
| **X (Twitter)** | 推文、回复线程 | 同步上游 |
| **Reddit** | 帖子、回复（支持 READ / PUSH 模式） | 同步上游 |
| **Threads** | 帖子、回复 | 同步上游 |
| **Bluesky** | 帖子、回复 | 同步上游 |

---

## 快速开始

### 一、Android 客户端安装

1. 前往本仓库 [Releases](https://github.com/pixelbrook-lab/index_record/releases) 下载或从源码构建最新安装包（64 位设备优先 `arm64-v8a`，其余可选 `universal`）。
2. 在现代 Xposed 管理器（LSPosed / LSPosed Next / JingMatrix Vector）中激活 **小茵记录**，勾选目标应用作用域并重启目标应用。
3. **HyperOS / MIUI 建议**：在系统权限中开启自启动/关联启动并设省电策略为「无限制」；覆盖升级后如遇冷态拉起被拦截，可授予 Root 权限启用离线兜底，或通过 ADB 放行 `cmd appops set --user 0 com.melonhu.indexrecord 10008 allow` 与 `10053 allow`。

### 二、NAS 伴生容器一键部署（可选）

完整步骤见 [`nas-companion/README.md`](nas-companion/README.md)：

```bash
cd nas-companion
cp .env.example .env
# 按需编辑 .env 中的 DATA_DIR、HOST_PORT、PUID/PGID 与 INSTALL_ONNX
docker compose up -d --build
```

如需启用 **Intel Arc 独显 / 核显 Vulkan GPU 加速 Ollama（`bge-m3`）**：

```bash
docker compose -f docker-compose.yml -f docker-compose.gpu-intel.yml up -d --build
docker exec index-record-ollama ollama pull bge-m3
```

部署完成后在浏览器打开 `http://<NAS局域网IP>:8787` 完成首次口令初始化，签发手机同步 Bearer Token 并在 App「设置 → NAS 伴生协同」粘贴一键配对链接即可启用全量同步与远程检索。

---

## 本地构建与自动化测试

```bash
# 1. Android 端单元测试与构建（JDK 21）
./gradlew :app:testDebugUnitTest :app:assembleDebug

# 2. NAS 伴生后端自动化测试
cd nas-companion/backend
python -m pytest -v

# 3. NAS Web 阅览室前端检查与构建
cd ../frontend
npm install
npx tsc --noEmit && npm run build
```

---

## 致谢与协议

- 衷心感谢上游项目 [zimya/index_record](https://github.com/zimya/index_record) 及所有贡献者奠定的优秀架构与平台解析基础。
- 本项目沿用上游的 **GNU General Public License v3.0 (GPL-3.0)** 开源协议，详见 [LICENSE](LICENSE)。
- 本工具仅供个人学习与本地/自建私有归档使用，请尊重内容版权与个人隐私边界。
