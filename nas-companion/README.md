# 小茵记录（Index Record）NAS 伴生容器

将小茵记录 Android 端的历史归档、原图防盗链缓存、RapidOCR 识图与语义/视觉向量索引卸载至飞牛 NAS（或其他 Linux Docker 宿主机），并提供三栏私人数字图书馆「小茵阅览室」Web 前端与手机端远程四路混合检索接口。

## 核心特性

- **四路混合检索**：SQLite FTS5 全文精确 + RapidOCR 识图 + 文本语义向量（Ollama / OpenAI 兼容 / FastEmbed ONNX）+ SigLIP2 INT8 多模态以文搜图，RRF 融合排序；窄平台/作者/标签筛选走 USearch `search_subset` 精确余弦子集打分，杜绝小平台漏召回。
- **低内存与高稳定运行**：SigLIP2 INT8 双塔互斥推理与空闲 180 秒自动卸载 + `malloc_trim` 回收、RapidOCR 周期引擎回收、流式零停机影子向量重建、USearch 批量延迟刷盘（避免高频全盘写放大）、畸形 URL 与全链路 SSRF 防护。
- **全平台原图归档与手机旁路直传复活**：内置各平台防盗链头、`http/https` 双向去重、小红书 HEIF 自动转 JPEG、超 40MP 长图等比降采样、S1 官方表情包离线解析，以及 `/api/v1/media/exists` & `/api/v1/media/upload` 供手机端零 Cookie 旁路直传原图复活历史失效图。
- **三栏私人数字图书馆 Web 阅览室**：支持时间流、高级筛选、原图图廊与可缩放拖动灯箱（支持回跳原帖）、评论树与评论图灯箱、快照差异对比、标签管理、Backup Zip 导入导出、分页 Markdown 导出及每日 SQLite 分页在线热备。

## 快速部署（飞牛 NAS Docker Compose）

1. 将本目录（`nas-companion/`）拷贝至飞牛 NAS，例如 `/vol1/docker/index-record/app/`。
2. 复制环境变量模板：
   ```bash
   cp .env.example .env
   ```
   按需调整 `.env` 中的 `DATA_DIR`（默认 `/vol1/docker/index-record/data`）、`HOST_PORT`（默认 `8787`）、`PUID`/`PGID`（默认 `1000:1000`）以及 `INSTALL_ONNX=1`（如需启用内置 SigLIP2 INT8 以文搜图或本地 ONNX 向量）。
3. 启动单容器服务：
   ```bash
   docker compose up -d --build
   ```
   > **挂载卷权限说明（飞牛 NAS 零手工 `chown`）**：首次执行 `docker compose up -d` 时，飞牛 NAS 自动创建的 `DATA_DIR` 属主通常为 `root:root (755)`。容器内置 `docker-entrypoint.sh` 会在目录已归属正确时仅扫描顶层两级快速启动（万级图卷 6 秒内就绪），随后通过 `gosu` 降权启动 `uvicorn`（与 `no-new-privileges:true` 完全兼容）。
4. 浏览器打开 `http://<NAS局域网IP>:8787` 完成首次管理员口令设置（Argon2id 哈希落盘）。

### 可选：启用 Intel Arc 独显 / 核显 Vulkan GPU 加速向量模型

若 NAS 配备 Intel Arc 独显（如 A380）或 Intel 核显，可使用附带的 GPU 伴生栈启动独立 Ollama（Vulkan 后端，免 ReBAR 依赖，闲置 10 分钟自动释放显存）：

```bash
docker compose -f docker-compose.yml -f docker-compose.gpu-intel.yml up -d --build
docker exec index-record-ollama ollama pull bge-m3
```

然后在 Web 控制中心的 **模型与索引配置** 中选择 `Ollama`，端点填写 `http://index-record-ollama:11434`，模型填写 `bge-m3`，点击测试连接并保存即可。

### 可选：配合 Lucky / Nginx 反向代理外网 HTTPS 访问

建议将 `.env` 中 `HOST_BIND` 设为 `127.0.0.1`，仅由同机 Lucky / Nginx 反代到 `http://127.0.0.1:<HOST_PORT>`，并在 Web 控制中心开启信任反向代理头（`trust_proxy_headers`），实现零新增公网端口与外网 HTTPS 加密访问。

## 手机端配对与日常使用

1. 在 Web 端进入 **控制中心 → 同步配对与安全**，签发一个新的手机同步 Bearer Token。
2. 在弹窗中填入局域网直连地址与（可选）外网 HTTPS 域名，复制一键配对链接（`indexrecord-nas://pair?...`）或扫描离线二维码。
3. 在手机小茵记录 App 进入 **设置 → NAS 伴生协同**，点击一键粘贴配对串或手工填写地址与 Token，测试连接通过即可开启增量同步、远程四路混合检索及可选的「手机端旁路直传原图」。
4. 如需导入手机既有历史记录，在 Web 端 **控制中心 → 同步配对与安全** 直接拖拽导入小茵记录导出的 Backup Zip（完全兼容 `BackupArchiveFormat` v1，幂等去重）。

### 从 1.0.0 升级到 1.0.2

请先备份挂载目录中的数据库和配置，保留原有数据卷、反向代理和端口设置。更新服务端后再更新 Android 模块。启动时会按归档库校正有图标记和采集时间，无需重算向量。重新浏览未改正文的帖子也会更新搜索时间。

1.0.2 起，手机状态页和网页控制中心共用一次后台缩略图空间统计。扫描时继续显示上次统计值，首次扫描尚未完成时总量暂不含缩略图。缓存文件为 `/data/db/thumbnail-usage.cache`。扫描结束后至少间隔 15 分钟，后续查看页面时才会再次统计。

Android 0.12.1 启动、恢复网络或接通电源后按自动同步开关、Wi-Fi 和充电条件检查本地记录与快照。未确认的项目继续留在手机，设置页会显示待传数量、异常及原图失败原因。自动补传要求应用进程能够运行，系统回收进程后会在下次启动时继续。

清理会分批读取 NAS 上的内容摘要，每批最多 200 项。记录核对平台、标识、类型、标题、正文、格式和采集时间，快照核对标识、时间、来源及原始 JSON。缺失、版本不符或核验失败均取消本次清理。旧版客户端仍可使用原同步接口，建议升级后再清理。

## 数据目录结构

所有持久化数据全部收敛在挂载卷 `/data` 内，升级或重建容器零丢失：

- `config/settings.json`：模型、并发、代理与口令哈希配置（自动维护 `.bak` 副本防损坏覆写）
- `db/archive.sqlite`：唯一权威归档库（WAL 模式 + 单写者队列）
- `db/archive_backups/`：每日 SQLite 分页在线热备（滚动保留 7 份）
- `db/search_fts.sqlite`：纯派生 FTS5 精确与 OCR 检索库（可随时一键重建）
- `vectors/`：按不可变模型指纹命名的 USearch 向量索引与影子重建指针
- `media/orig/` & `media/thumb/`：SHA-256 内容寻址去重原图库与 WebP 缩略图库
- `logs/server.log`：轮转日志（10 MB × 5 份上限）

## 本地开发与自动化测试

```bash
# 后端自动化测试
cd backend
python -m pytest -v

# 前端检查与构建（构建产物输出至 backend/app/static/）
cd ../frontend
npm install
npx tsc --noEmit && npm run build
```
