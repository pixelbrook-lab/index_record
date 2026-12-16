<div align="center">
  <img alt="小茵记录图标" src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" height="128">
  <h1>小茵记录 · 定制增强版 (Index Record Custom)</h1>
  <p>基于 <code>zimya/index_record</code> 长期维护的 Android LSPosed 社交内容自动存档与端侧检索工具</p>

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
  </p>
</div>

## 项目定位

本项目是开源项目 [zimya/index_record](https://github.com/zimya/index_record) 的个人定制增强 Fork。

应用通过现代 Xposed（LibXposed API 102）框架在浏览时无感捕获各社交平台的响应数据，解析为结构化记录并持久化至本地 ObjectBox 数据库，支持离线阅读、历史快照差异对比以及端侧全文/语义/图像 OCR 混合检索。

在持续同步上游主线更新的基础上，本分支重点补齐了上游明确不计划支持的平台（小红书、Stage1st），并针对强后台管控系统下的离线队列死锁与端侧建索引发热问题做了深度工程改造。

> **反馈边界说明**：本仓库新增的平台支持、同步机制与索引策略均由本 Fork 独立维护。使用本定制版遇到任何问题，请直接在本仓库提交 Issue，请勿前往上游仓库或上游交流群反馈 Fork 专属问题。

---

## 本 Fork 专属增强

1. **新增小红书完整存档支持**
   - 自动捕获并解析小红书图文笔记、视频笔记及一/二级评论；
   - 原比例大图展示并自动关联评论树，支持一键拉起小红书 App 或浏览器打开原笔记。
2. **新增 Stage1st（S1 / S1 Next Goose）存档支持**
   - 适配 `me.ykrank.s1next` 客户端，捕获并解析论坛主帖与楼层回复；
   - 自动还原 HTML 富文本、图片、头像与楼层引用树，支持一键跳转 S1 Next Goose 或浏览器定位原帖及指定楼层。
3. **HyperOS / MIUI 离线与冻结宿主队列 Root 兜底同步**
   - 解决强后台管控系统拦截冷态关联启动且宿主被回收或墓碑冻结后，动态同步广播失联导致“持续抓包但永不同步”的双向死锁；
   - 内置 `RootQueueDrainer`：在授予 Root 权限时，前台启动与下拉刷新会自动经 `su --mount-master` 穿透应用数据隔离，遵循 `.sync.lock` 互斥锁按 200 条/批安全流式拉取离线队列并恢复 SELinux 上下文，落库解析确认后再清理源队列；无 Root 授权时静默跳过零侵入；
   - 修复存在残留解析失败条目时下拉刷新空转满 15 秒并高频刷写日志的问题。
4. **息屏自动建索引 / 亮屏秒停**
   - 搜索设置新增「仅息屏时」「息屏且充电时」「息屏且 Wi-Fi」三种触发策略；
   - 息屏时按需启动短时静默前台保活服务完成本地语义与图像索引，亮屏瞬间立即中止推理并释放资源，避免前台掉帧卡顿。
5. **定制分支图标与可切换桌面皮肤**
   - 默认图标升级为《创约》第 1 卷平安夜造型（圣诞帽、安全别针修女服与头顶三花猫斯芬克斯）；
   - 在「设置 → 外观设置 → 桌面图标」内置 6 套原著服装主题图标（圣诞斯芬克斯、经典修女服、新约 22R 晚宴礼服、旧约 1 卷兔耳睡衣、紫蓝新年和服、旧约 9 卷大霸星祭啦啦队），支持按需即时切换桌面图标。
6. **紧跟上游主线能力**
   - 已完整整合上游 `v0.11.0` 及后续主线更新：端侧多模态混合检索（SQLite FTS5 + EmbeddingGemma 2 + USearch + ML Kit OCR）、GPU/CPU 推理后端自动检测、500 字符长文本分块、Markdown 与增量归档备份、数据库导入与统计性能优化、一键打开原文链接等，并为定制平台补齐适配。

---

## 支持平台一览

| 平台 | 已支持内容类型 | 备注 |
|---|---|---|
| **小红书** | 图文笔记、视频笔记、一/二级评论 | **本 Fork 新增** |
| **Stage1st (S1 Next Goose)** | 主帖、楼层回复、楼层引用树 | **本 Fork 新增** |
| **知乎 / 知乎++** | 问题、回答（含盐选专栏回答）、文章、想法 | 同步上游 |
| **豆瓣** | 条目、书评、影评/乐评长评、短评、广播、动态、日记、小组话题 | 同步上游 |
| **百度贴吧 / Tieba Lite** | 主帖、楼层、楼中楼 | 同步上游 |
| **微博** | 博文、回复、超话 | 同步上游 |
| **哔哩哔哩（国内 / 国际版）** | 图文动态、视频详情、评论 | 同步上游 |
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

## 核心特性

- **无感自动捕获**：基于 LSPosed 拦截目标应用响应，浏览即存档，不干扰正常使用。
- **纯本地持久化**：全部记录、阅读快照与索引均存储于本机 ObjectBox 与本地 SQLite/USearch，不上传任何第三方服务器。
- **多模态混合检索**：支持正文精确检索、图片 OCR 检索、文本语义检索与以文搜图，RRF 融合排序。
- **阅读历史与快照对比**：保留每次捕获的时间戳快照，支持对编辑或删除后的内容进行差异比对。
- **开放备份与导出**：支持全量/增量归档 Zip 备份与 Markdown 导出，便于长期迁移和归档。

---

## 安装与配置建议

### 环境要求

- Android 8.0（API 26）及以上系统
- 已部署现代 Xposed 环境（如 LSPosed / LSPosed Next / JingMatrix Vector）

### 安装步骤

1. 前往本仓库 [Releases](https://github.com/pixelbrook-lab/index_record/releases) 下载最新安装包：
   - 主流 64 位设备优先选择 `arm64-v8a` 版本；
   - 其他架构可选 `universal` 通用包。
2. 在 LSPosed 管理器中激活 **小茵记录**，并勾选需要存档的目标应用作用域，重启目标应用生效。
3. 浏览目标应用内容后，打开 **小茵记录** 或下拉刷新即可入库。

### 覆盖升级与强后台 ROM 建议

- 本 Fork 各自定义版本间采用统一签名，可直接覆盖升级，完整保留本地数据库与已下载的端侧模型；若从上游原版迁移，请先在「设置 → 数据管理」中导出备份再导入。
- 在 **HyperOS / MIUI** 等强后台限制系统上，建议同时完成以下配置以获得双保险：
  1. 在系统权限管理中为 **小茵记录** 开启「自启动 / 关联启动」，并将省电策略设为「无限制」；
  2. 在 KernelSU / Magisk 中授予 **小茵记录** Root 权限（可选），用于自动兜底回收离线或被墓碑冻结宿主中的积压队列。

---

## 技术栈与本地构建

- **客户端与界面**：Kotlin、Jetpack Compose、Material 3、Coil、Media3
- **Hook 框架**：LibXposed API 102
- **存储与解析**：ObjectBox、OkHttp、Gson、Jsoup、CommonMark
- **端侧检索引擎**：SQLite FTS5、USearch (JNI)、LiteRT-LM (EmbeddingGemma 2)、ML Kit OCR

本地运行单元测试与 Debug 构建：

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

---

## 致谢与协议

- 衷心感谢上游项目 [zimya/index_record](https://github.com/zimya/index_record) 及所有贡献者奠定的优秀架构与平台解析基础。
- 本项目沿用上游的 **GNU General Public License v3.0 (GPL-3.0)** 开源协议，详见 [LICENSE](LICENSE)。
- 本工具仅供个人学习与本地浏览归档使用，请尊重内容版权与个人隐私边界。
