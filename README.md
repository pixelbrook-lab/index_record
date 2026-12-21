<div align="center">
  <img alt="小茵记录" src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" height="108">
  <h1>小茵记录 · Index Record</h1>
  <p>
    <a href="https://github.com/pixelbrook-lab/index_record/releases/latest"><img alt="Android 版本" src="https://img.shields.io/github/v/release/pixelbrook-lab/index_record?label=Android"></a>
    <a href="https://github.com/pixelbrook-lab/index_record/releases/tag/nas-v1.5.0"><img alt="NAS 1.5.0" src="https://img.shields.io/badge/NAS-1.5.0-2496ED"></a>
    <a href="https://github.com/pixelbrook-lab/index_record/releases"><img alt="下载次数" src="https://img.shields.io/github/downloads/pixelbrook-lab/index_record/total"></a>
    <a href="LICENSE"><img alt="GPL-3.0" src="https://img.shields.io/github/license/pixelbrook-lab/index_record"></a>
    <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84">
    <img alt="LibXposed API 102" src="https://img.shields.io/badge/LibXposed-API%20102-green">
  </p>
</div>

小茵记录是一个基于 LSPosed 的 Android 归档工具。模块在手机上保存所选应用已经加载的帖子、回答和评论，客户端提供离线阅读、全文检索和图片文字识别。知乎回答支持导出为 HTML、PDF 或 Markdown，小红书图文笔记可以导出为带横向图集的单文件 HTML。

本分支基于 [zimya/index_record](https://github.com/zimya/index_record)，增加了小红书和 Stage1st 适配、知乎回答分享、息屏索引和 HyperOS 离线队列补传。另附一套可选的 [NAS 服务](nas-companion/README.md)，用 Docker Compose 部署，提供原图归档、远程检索和 Web 阅览室。手机端可以独立使用。

**[下载 Android 安装包](https://github.com/pixelbrook-lab/index_record/releases/latest)** · [NAS 1.5.0 部署包](https://github.com/pixelbrook-lab/index_record/releases/tag/nas-v1.5.0) · [支持的平台](#支持的平台) · [构建与测试](#构建与测试)

## 安装 Android 模块

1. Android 客户端和模块共用一个 APK，要求 Android 8.0 或以上版本。64 位 ARM 设备选 `arm64-v8a`，不确定架构时选 `universal`。从其他发行版迁移前请先备份，签名不同的 APK 无法直接覆盖安装。
2. 安装后，在支持 LibXposed API 102 的框架中启用「小茵记录」，例如 LSPosed Next 或 JingMatrix Vector。只勾选需要记录的应用。
3. 完全退出并重新打开勾选的应用。浏览内容后，打开小茵查看收录结果。更新模块后也需要重启对应应用。

## 阅读与收藏

0.15.0 在首页顶栏增加了书签入口。打开「阅读」可查看最近读过的讨论、离线保存的内容和收藏列表。

- 在讨论详情点「继续阅读」回到上次打开的回答或楼层。「新增收录」按采集时间筛选。小茵自动采集到的楼层不会直接算作已读。
- 详情页可标星、加标签或加入稍后读。配对 NAS 1.5.0 并启用详情回源后，可在网页「资料库 → 阅读与收藏」查看同一份进度和收藏。手机后台上传遵守自动同步、Wi-Fi 和充电设置。离线时先存在本机，切换资料库不会转交旧库的待办。
- 「离线保留」可以只存正文，也可同时保存封面和配图。手机会保留独立副本，清缓存和冷数据清理不会移除已保留的内容。单张图片不超过 32 MiB，每条记录的配图合计不超过 256 MiB。未保存的图片会显示缺口，可手动补存。
- 离线副本不含评论、视频或头像。副本只保存在当前应用的私有目录，不随设备迁移。清除应用数据或卸载前请另行备份。

## 手机与 NAS 联合搜索

从 0.14.0 起，输入关键词后，小茵先查手机上保留的记录，同时向已配对的 NAS 查询。正文、图片文字、语义和画面匹配分阶段返回。刚保存但尚未同步的帖子仍能参与搜索，NAS 返回空列表不会清掉手机命中。更换关键词时会取消上一轮网络请求。

- **结果**　点「按讨论」归并同一主题下的命中，展开后可打开对应回答、评论或楼层。点「逐条」恢复列表。无可靠关联的记录保留原有入口。
- **筛选**　可限定平台、类型、作者、时间及是否有图。平台和类型来自本机与已连接的资料库。作者支持昵称关键词或完整作者 ID。
- **只看主内容**　只搜索视频、回答、原帖等主要内容。取消后评论和楼层重新参与检索。选择「按讨论」会记住这一浏览方式，按需扩大候选范围后再归并，每个检索来源最多取 200 条。点开文字命中可定位到正文，返回时保留列表位置。
- **只搜本机**　搜索页顶端的开关只控制检索，开启后不向 NAS 发送搜索词。自动同步使用独立设置。只在 NAS 保存的内容需要联网才能取回。
- **连接异常**　网络超时或 NAS 繁忙时会保留可用结果并给出重试入口。授权失效时请检查配对信息。图片和语义能力取决于当前设备或 NAS 的模型及索引状态。

新版本保留未上传的本机记录，并针对近期尚未完成全文索引的条目做小范围补查。搜索结果按平台与原始内容编号去重，不拼接两套数据库的自增编号。

## 讨论导航

在知乎回答详情点问题标题或「同题回答」，可以切换已收录的回答，单独查看每篇回答下的评论。较长或带图的问题描述默认收起，点「展开问题描述」可查看。没保存问题页时，小茵会按问题编号整理目录。已收录的正文和只有摘要的条目分开计数。

贴吧支持按楼层查看主帖和楼中楼。Stage1st 和 NGA 可以从楼层查看引用与被引用，在目录内按作者筛选或输入 `#23` 定位楼层。引用与直接回复分别处理。没有可靠依据的关联会保留缺失状态。

B 站视频和动态按评论区类型及编号区分。在评论详情进入「所属内容与根评」，可定位根评论、打开楼中楼或回到视频。X 的同一条内容即使先后作为回复和原帖被记录，仍按原始状态编号合并。目录支持只看原帖作者和前后切换。没有可靠父级时会显示缺失关系。

S1 帖子或楼层含标准图床附件时，已配对并开启详情回源的手机可点「查看配图状态」。开启原图直传后，小茵会将实际读完的论坛原图加入待传队列。源站拒绝访问时，可从手机选择自己保存的对应原图，确认后按原图直传设置上传。没有取得的图片无法凭一个失效地址还原。

手机先显示本地记录。开启 NAS 详情回源后，客户端从支持 `discussionTopology` 的 NAS 获取每页 40 条的目录预览，按平台和原始编号合并。点开远端条目时再取正文。如果 NAS 离线或版本较旧，仍可使用本机目录。

## 小红书图文分享

打开小茵已收录的图文笔记，点右上角「分享图文」。也可以将小红书的单篇笔记链接通过系统分享给小茵，或粘贴到小茵搜索栏，按提示匹配本机记录。短链接解析需要联网。如果手机没有收录这篇笔记，先在小红书打开图文详情，再回小茵刷新。

默认生成一个离线 HTML。图集在上、正文在下，左右滑动换图，向上滑动看正文。点击长图按宽度展开，收起后仍停在原位置。「调整图文」支持挑选图片、取消正文或在原图、高清和适合转发之间切换。节选保留笔记原顺序，新采集的笔记可保留重复出现的图片位置。

排版不依赖 NAS。小茵优先读取手机图片缓存，再尝试下载。链接失效时预览页会标出缺图。原图模式可能保留源文件元数据，转发前请检查。网页不包含评论、推荐和原始签名图片地址。

小红书和知乎的预览页都沿用小茵的主题设置。右上角菜单可以保存网页或临时分享，底部的「分享网页」按文件发送。接收方不用登录，打开 HTML 就能看到正文和已嵌入的图片。若聊天应用不支持横滑，可将文件保存到本机，用浏览器打开。

## 备份与投递

从 0.13.0 起，手动增量与启动自动备份分别记录进度，升级后各自的第一次备份写全量包，旧文件不会被删除。换目录或不能可靠识别目录时也会重新建立全量基线。自动备份在启动时检查，可以从数据管理中选择系统授权的目录。

[小茵归档助手](backup-drop/README.md) 是可选的独立 Android 应用。它把 NAS 作为系统文件选择器里的保存位置，适用于原版手动导出和定制版自选备份目录。使用定制版的日常同步无需安装它。

## 知乎回答分享

从小茵 0.12.2 起，知乎官方客户端的「分享回答」面板里多了一个 **分享全文** 按钮。先展开要分享的回答，点「分享全文」进入小茵预览，确认正文和配图后点 **分享网页**，再从系统分享面板选择微信或其他应用。已收录的知乎回答也可以从小茵详情页右上角的分享按钮导出。

- 「选段分享」按原文顺序选取文字和图片，跳过的内容用省略号分隔，导出时注明节选。
- 「合并分享回答」按勾选顺序将同一问题下已保存的回答合成一个离线网页，包含目录、作者和来源链接。合订只提供 HTML，不包含评论。不同图片地址合计最多 60 个。
- 只拿到摘要或明确未展开的回答不能作为全文分享。新摘要会作为历史记录保存，不覆盖已有正文。旧记录无法确认完整性时会提示核对。

单篇默认导出为单个 `.html` 文件。正文随屏幕宽度换行，支持深色模式，长回答可以从头滑到尾。文件只包含这篇回答，保留能识别到的标题、作者和原文链接，去掉评论、推荐和操作栏。收件人用支持 HTML 的阅读器即可离线打开，不需要安装小茵或登录知乎。

- **配图**　分享时优先复用已加载图片，再尝试从知乎图床下载。预览页可单独重试缺图。知乎和小红书都能手动选择「尝试从 NAS 补图」，只读取当前资料库已保存的原图。未配对也可在手机上生成网页。
- **格式**　预览页右上角的菜单里可以保存网页到手机，或改发 PDF、Markdown。PDF 按页排版，Markdown 方便继续编辑。
- **微信**　在 Android 10 及以上版本中，小茵默认把文件写入系统下载目录。即使取消发送，`Download/小茵分享/` 里也可能留有副本。不想在下载目录留副本时，可选「临时分享 HTML（不保存）」。部分系统的应用分身选择器可能无法转交临时文件。

此前的单篇 HTML 在小米 17 Pro、知乎 11.19.0、微信 8.0.81 上，已通过文件传输助手接收 HTML 附件，并在微信内打开、滑动到文末。这项测试只覆盖 Android 版微信主应用的附件预览，未测试微信分身和 iOS。

<details>
<summary>正文提取、图片限制和文件传递</summary>

点击「分享全文」后，[ZhihuAnswerShareHook](app/src/main/java/com/melonhu/indexrecord/hook/ZhihuAnswerShareHook.java) 从当前可见的 WebView 提取已展开的回答，无需请求知乎的回答接口或连接 NAS。知乎页面结构变动可能影响按钮识别或正文提取。

[AnswerClip](app/src/main/java/com/melonhu/indexrecord/share/AnswerClip.kt) 将网页和已收录记录解析为段落、引用、代码、公式和图片。[AnswerFiles](app/src/main/java/com/melonhu/indexrecord/share/AnswerFiles.kt) 单独请求 `zhimg.com` 及其子域下的图片，不携带知乎登录 Cookie。每篇最多请求 60 个不同的图片地址，单张上限 10 MiB，合计下载上限 48 MiB。

[AnswerWeb](app/src/main/java/com/melonhu/indexrecord/share/AnswerWeb.kt) 把样式、配图和渲染成功的公式写进同一个 HTML 文件。公式渲染失败时保留原文。预览页禁用 JavaScript，打开文件无需访问图片服务器。

[SharedDocument](app/src/main/java/com/melonhu/indexrecord/share/SharedDocument.kt) 在 Android 10 及以上版本中将普通分享文件写入 `MediaStore.Downloads`，核对 SHA-256 后通过 `ACTION_SEND` 传递 `content://` 地址，并授予接收应用临时读取权限。HTML 和 Markdown 保留扩展名，按文件附件发送。临时分享和旧版 Android 使用 `FileProvider`。

</details>

## 手机端归档与检索

各平台的 Hook 筛选网络响应，将命中的数据写入宿主应用的本地队列。小茵接收数据后，由 [DataProcessor](app/src/main/java/com/melonhu/indexrecord/logic/DataProcessor.kt) 调用各平台解析器，将记录和历史快照写入 ObjectBox。收录范围取决于客户端实际加载的内容，未展开的回复可能只有摘要或没有记录。

**本地搜索**支持全文、图片 OCR 和向量检索。文字索引可以设为「仅息屏时」或「息屏且充电时」，图片下载与 OCR 可以设为「息屏且 Wi-Fi」。亮屏后，按息屏条件启动的任务会暂停。

**HyperOS / MIUI** 上，如果小茵长期收不到记录，先检查自启动、关联启动和后台省电限制。开启「Root 模式」并授权后，小米设备通过 [RootQueueDrainer](app/src/main/java/com/melonhu/indexrecord/sync/RootQueueDrainer.kt) 读取积压记录。它与宿主共用队列锁，每批最多处理 200 条，写入成功后才清理对应的队列文件。其他设备使用上游单会话队列同步。关闭 Root 模式时只使用常规同步。

「设置 → 外观 → 桌面图标」提供圣诞猫帽、经典修女服、晚宴礼服、兔耳睡衣、紫蓝和服和大霸星祭六个图标。选具体图标会固定造型，也可点「跟随版本默认图标」恢复默认。Android 13 及以上批量切换桌面入口，旧版系统先启用新入口。

## 支持的平台

下表列的是归档范围。各平台的客户端版本和页面类型会影响实际收录结果。

| 平台 | 收录内容 |
| --- | --- |
| 知乎、知乎++ | 问题、回答、评论、文章、想法。知乎官方客户端另支持单篇回答分享 |
| 小红书 | 图文笔记、视频笔记、一级评论和回复。详情页按原比例显示配图，可跳回原笔记 |
| Stage1st（S1 Next Goose） | 主帖、楼层、回复和引用关系，适配 `me.ykrank.s1next` |
| 豆瓣 | 条目、书影音长短评、广播、动态、日记、小组话题 |
| 百度贴吧、Tieba Lite | 主帖、楼层、楼中楼 |
| 微博 | 博文、回复、超话 |
| 哔哩哔哩（国内版、国际版） | 图文动态、视频详情、评论 |
| 网易云音乐 | 歌曲、歌单、专辑、播客详情和评论回复 |
| 酷安 | 动态、图文、点评、问答 |
| 虎扑 | 帖子、回复 |
| 小黑盒 | 帖子、长文、回复 |
| NGA 玩家社区 | 帖子、回复 |
| X（Twitter） | 推文、回复串 |
| Reddit | 帖子、回复，支持 READ 和 PUSH 两种模式 |
| Threads | 帖子、回复 |
| Bluesky | 帖子、回复 |

## NAS 同步与小茵阅览室

[nas-companion](nas-companion/) 包含 FastAPI 后端和 React 前端，可部署在飞牛 fnOS 或其他运行 Docker 的 Linux 主机上。Android 模块和 NAS 服务分别发布。

### 手机与 NAS 如何同步

配对后，手机按设置上传新增和更新的记录、快照。可同时填写局域网地址和外网 HTTPS 地址，切换网络时重新探测。自动上传可限制为仅 Wi-Fi 或仅充电，这两项不限制主动搜索。手动「立即补传待办」会使用当前网络。

- **后台补传**　手机分别登记正文和快照的待传项目，按服务器逐项回执更新进度。应用启动、恢复网络或接通电源时会尝试补传。Android 系统任务为进程回收和设备重启提供后续执行机会，实际时间受系统调度、电量和厂商后台限制影响。强行停止过应用时，请先重新打开。
- **核对资料库**　在「设置 → NAS 伴生协同」查看正文、快照、图片和模型队列。首次从旧版升级会核对已有同步进度。内外网访问同一份资料库时继续使用原来的确认记录。若更换资料库或恢复到较早状态，会暂停上传和清理。点「核对差异」查看缺项，确认目标后按原条件继续，也可手动补传。只能补回手机仍保留的资料。
- **原图直传**　按需开启「手机端旁路直传原图至 NAS」。手机从宿主已加载的图片中筛选原图，先查询 NAS 是否已有文件，再上传缺少的图片。直传不附带宿主的登录 Cookie。图片使用独立的暂存空间和上传条件。
- **清理手机存储**　0.14.0 的冷数据清理需要 NAS 1.4.0 或更高版本。客户端先核对资料库身份和内容摘要，再在本地事务中复查。内容缺失、版本不符或核验失败时保留本机数据。

### Web 阅览室

| 入口 | 功能 |
| --- | --- |
| 时间流和搜索 | 按平台、类型、作者、时间、星标和标签筛选，限定主帖或含图记录。搜索结果可逐条查看，也可按讨论或按问题和主题归并，定位到命中的评论 |
| 记录详情 | 分页查看讨论，追溯回复关系，放大评论配图，对比历史快照。可将单篇内容或已归档的讨论导出为 HTML、Markdown |
| 时光机 | 按收录日期浏览，检索旧版正文。相同标题和正文的快照折叠展示 |
| 图廊 | 放大、平移原图，跳回原帖。以图搜图支持文件哈希、感知哈希和视觉向量 |
| 资料库 | 保存筛选条件为智能文件夹，查看正文中的资源链接和收录统计 |
| 控制中心与数据管理 | 管理手机令牌、后台任务和模型，重试或补入缺图，查看空间占用，导入导出手机备份 ZIP、批量导出 Markdown，校验完整备份并恢复到独立目录 |

<details>
<summary>检索、模型和媒体存储</summary>

[混合检索](nas-companion/backend/app/search/hybrid_search.py) 用 RRF 合并 SQLite FTS5 正文、RapidOCR 图片文字、文本向量和 SigLIP2 图文向量的排名。按平台、作者或标签筛选后，候选集较小时直接计算子集内的向量相似度，减少先在全库选取候选再过滤造成的遗漏。

文本向量可选 Ollama、OpenAI 兼容接口或本地 FastEmbed。以文搜图可使用 SigLIP2 INT8，它的两个编码器串行推理，空闲 180 秒后卸载。需要本地 FastEmbed 或 SigLIP2 时，构建前把 `.env` 中的 `INSTALL_ONNX` 设为 `1`。重建文本向量时先写入新索引，完成后再切换。Intel 核显或 Arc 显卡可用[额外的 Compose 配置](nas-companion/docker-compose.gpu-intel.yml)运行 Vulkan 版 Ollama。

[手机原图直传](app/src/main/java/com/melonhu/indexrecord/hook/MediaRelayHook.java) 适配 OkHttp、HttpURLConnection、Glide 和 Fresco。服务端按内容哈希去重，支持 HEIF / HEIC 转 JPEG，对超过 4000 万像素的图片等比缩小。S1 的旧版表情路径会映射到容器内置资源。

</details>

### 部署与配对

首次从源码部署时，从仓库根目录执行下列命令。已有配置的实例请直接修改原来的 `.env`，保留数据目录和端口设置。

```bash
cd nas-companion
cp .env.example .env
# 编辑 .env，设置 DATA_DIR、HOST_PORT、PUID 和 PGID
docker compose up -d --build
```

浏览器打开 `http://<NAS 局域网地址>:8787`，设置管理员口令。在「控制中心 → 同步配对与安全」签发手机令牌，填写地址，复制配对链接。回到手机的「设置 → NAS 伴生协同」，粘贴配对链接并测试连接。配对链接和二维码都含有访问凭据，请勿公开。

模型配置、Intel GPU 加速、反向代理、升级和备份恢复见 [NAS 部署文档](nas-companion/README.md)。

## 构建与测试

Android 源码在 [app/](app/)，使用 Kotlin、Java 和 Jetpack Compose。以下命令在仓库根目录执行，构建环境使用 JDK 21 和 Android SDK 34。

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

`versionCode` 取自 `git rev-list --count HEAD`。复现发布版本时请检出对应的 Android 标签并保留完整 Git 历史。自行构建的 APK 使用自己的签名，不能直接覆盖本仓库的发行包。

[NAS 后端](nas-companion/backend/)使用 Python 3.11 或以上版本，建议在虚拟环境中安装依赖。[前端](nas-companion/frontend/)使用 React、TypeScript 和 Vite，构建脚本同时执行类型检查。

```bash
cd nas-companion/backend
python -m pip install -r requirements.txt pytest pytest-asyncio
python -m pytest -q

cd ../frontend
npm ci
npm run build
```

## 反馈与许可

新增的平台适配、知乎回答分享和 NAS 服务由本分支维护。反馈相关问题时，请注明小茵版本、系统版本、目标应用版本和复现步骤，涉及 NAS 时再附上容器版本。分享日志前请移除令牌、配对链接和私人内容。

感谢 [zimya/index_record](https://github.com/zimya/index_record) 的作者和贡献者。本项目沿用 [GNU GPL v3.0](LICENSE)。请只归档和分享有权使用的内容，尊重作者署名与个人隐私。
