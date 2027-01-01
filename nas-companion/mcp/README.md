# 用 MCP 查询小茵归档

NAS 1.9.0 通过原有服务提供 `POST /mcp`，使用 Streamable HTTP，支持直接连接和 MCPHub 转接。客户端按需调用检索、讨论和历史接口，查询不会改变阅读位置、已读状态、关注或收藏。原站未加载的内容不在归档内。

## 签发凭证

1. 登录阅览室，在「控制中心 → 同步配对与安全 → MCP 只读访问」填写客户端名称和有效期。
2. 默认可查整份资料库的文字、OCR、历史、关注和讨论。按需单独开启原图权限。凭证明文只在签发时显示，保存到客户端的凭证管理器或权限为 `0600` 的私有文件。
3. 客户端请求头使用 `Authorization: Bearer <只读凭证>`。手机令牌、收件箱凭证及管理员浏览器会话均不能替代它。可在同一页面撤销，撤销后下次调用即失效。
4. 同一服务换库、还原到更旧的归档代次或独立恢复时，确认资料库后重新签发。不要把凭证放到地址、截图、提问、仓库或公开日志。完整备份不含 MCP 凭证库。

服务默认接受的 Host 为 `127.0.0.1`、`localhost`、`[::1]` 和 `index-record-nas`。使用反代时配置 `INDEX_RECORD_MCP_HOSTS`，填允许的主机名，以逗号分开，省略协议和端口。保持 Host 与入口一致。接口拒绝带浏览器 Origin 的直接请求。需要从结果打开阅览室时，可给 `INDEX_RECORD_READER_ORIGIN` 设置已部署的阅览室根地址，支持的主题会附上讨论链接。更改环境变量后重建小茵服务。

## 连接 MCPHub

建议让两个服务使用同一私有 Docker 网络，使用服务名连接。无需给 MCP 另行映射端口。使用现有 external 网络时，保留小茵原网络，以免影响 Ollama。

1. 在 MCPHub 添加私有服务，名称用 `indexrecord`，类型选 `streamable-http`，地址填 `http://index-record-nas:8787/mcp`。地址只适用于上述同一私有 Docker 网络。跨主机访问请走 HTTPS。
2. 在该服务的请求头配置小茵签发的只读凭证。关闭上游 Authorization 透传，避免把 Hub 客户端密钥当成小茵凭证。
3. 新建私有分组 `xiaoyin`，只加入该服务，按下表选择工具。1.9.0 默认提供 22 个只读工具。已配置的分组升级时需要重新核对允许列表。为客户端单独创建仅授权此分组的个人密钥，并检查已有全量密钥是否也能看到这个服务。保管好 Hub 的设置文件和管理员凭据。
4. 用分组密钥连接 `/mcp/xiaoyin`。先调用 `status` 核对收录时间、权限和资料库规模，再用关键词做一次查询。不同版本和分隔符设置下，Hub 可能为工具名加上服务前缀。
5. 原图需要小茵服务端、Hub 工具列表和本地客户端同时放行。建议给确实需要原图的客户端单独签发凭证和分组，保留普通分组的文字权限。

参考 [MCPHub 的分组 HTTP 接口](https://github.com/samanhappy/mcphub/blob/main/docs/api-reference/mcp-http.mdx) 和 [MCP 传输规范](https://modelcontextprotocol.io/specification/latest/basic/transports)。

## 本地 stdio 客户端

`stdio.py` 可连接小茵服务或专用 MCPHub 分组。使用 Python 3.11 及以上，建议在独立虚拟环境安装依赖。客户端只转交小茵工具，移除约定的服务名前缀。

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
.venv/bin/python -I -B stdio.py --url http://127.0.0.1:3000/mcp/xiaoyin --token-file /path/to/private/hub.key
```

示例使用 Hub 同机的回环地址，文件中只放分组密钥。直连小茵时替换为小茵的 `/mcp` 与小茵只读凭证。支持从 `INDEX_RECORD_MCP_TOKEN` 读取密钥。远程地址必须使用 HTTPS。服务名称有变更时用 `--server-name` 指定。原图需额外传入 `--originals`。

若已能通过 SSH 访问 NAS，可在 NAS 上安装上述客户端，并从电脑调用远端命令。令牌仍留在 NAS。以下是 Codex 配置示意，请按实际路径和 SSH 别名修改。先验证 SSH 主机身份及非交互登录，远端命令的标准输出只能包含 MCP 消息。

```toml
[mcp_servers.index_record]
command = "ssh"
args = ["-T", "-o", "BatchMode=yes", "my-nas", "exec /opt/reader/.venv/bin/python -I -B /opt/reader/stdio.py --url http://127.0.0.1:3000/mcp/xiaoyin --token-file /opt/reader/private/hub.key"]
startup_timeout_sec = 30
tool_timeout_sec = 60
enabled_tools = ["status", "search", "read", "ocr", "discussion", "history", "search_history", "changes", "interests", "projects", "recap"]
```

## 怎样查到有出处的结果

| 工具 | 何时使用 |
| --- | --- |
| `status` | 查资料覆盖日期、主库与索引记录数、归档代次及原图权限 |
| `search` | 默认搜正文和 OCR，按主题归并。逐条查评论用 `group=record`，支持平台、作者、时间、标签、主内容和有图筛选 |
| `read` | 从结果复制 `platform` 与 `platform_id`，分段读正文。续读使用 `next_offset`。同时返回原始来源、采集日期与可见状态 |
| `ocr` | 按图片序号查看已有识别文字和状态。序号从 1 开始，支持单张续读，不重新下载或运行识别 |
| `discussion` | 查楼层或同题回答。使用 `replies` 看回复，`references` 看引用，`backlinks` 反查。未收录的节点可能只有摘要 |
| `history` | 先列版本，再指定 `version` 读取某版。增加 `compare_to` 比较首尾相同部分之间的文字差异。可见性和图片变化另看版本条目 |
| `search_history` | 查旧标题及旧正文。时间过滤按历史采集事件，同一版本以后重新收录也能在早期找到 |
| `interests` | 手动关注用 `followed`，近期复访用 `repeated`。自动候选排除已关注和已忽略项 |
| `changes` | 使用关注列表的 `platform` 和 `topic_id` 查未读内容。新到与旧内容补录分开显示 |
| `projects` | 从归档链接中按账号和仓库名归并 GitHub 候选项目，默认包含评论。保留出处，不联网核验项目现状 |
| `recap` | 按北京时间统计期间内的采集、去重内容、文字版本和主动打开。日期使用 YYYY-MM-DD，包含起止日 |
| `find_by_clue` | 按日期、平台、作者、关键词、是否带图等线索查找。没有关键词时按最近收录逐条返回 |
| `find_by_url` | 输入原文或仓库的公开链接，区分原始出处和正文提及，不访问站点 |
| `related` | 列出与当前内容共享外链或相同图片的其他记录。可限其他平台 |
| `thread_digest` | 讨论的收录概况、可定位的楼层、链接、配图与多版本数量，按需筛选或翻页 |
| `branch_updates` | 按具体楼层或回答展开分支。用 `mode=updates` 查看未读，区分新到与补录 |
| `resource_search` | 按 github、code、docker、model、paper、file、cloud、video、web 类别筛选链接及上下文 |
| `topic_timeline` | 按收录时间追溯同题内容，折叠连续相同文本。回改为旧文仍保留为一次变化 |
| `archive_diff` | 默认查已关注讨论，按收录日期比较相邻文字版本。可设 `followed_only=false` 查全库 |
| `collection_read` | 不传参数时列出明确授权的专题，再传 `folder_id` 取该专题的内容。不会返回私人摘录和批注 |
| `evidence_pack` | 组合检索，返回最多六个来源的正文位置、上下文、命中通道、已有 OCR 片段及资源地址。用 `read` 的 `offset` 核对 |
| `annual_review` | 指定 `year` 按北京时间统计各月收录、去重记录、主动打开、复访和资料出处 |
| `find_by_image` | 仅限另行授权。按已归档内容和 `image` 序号，在 NAS 本地查同图和相似图片的来源，不返回原图 |
| `image` | 仅限另行授权。按序号取一张已归档、哈希一致且不超过 4 MiB 的 JPEG、PNG、GIF 或 WebP 原图 |

## 查询边界

- 先取少量候选，核对来源后再读正文。分页从 0 开始，默认每页 6 条，最多 15 条。文字结果单次限制 48 KiB。使用查询返回的字段做后续定位，避免猜测编号或拼接私有地址。
- 搜索模式可选 `exact`、`text`、`ocr`、`semantic`、`visual` 和 `hybrid`。向量搜索复用 NAS 已配置的模型及索引，查询文字会交给配置的推理服务。检索窗口上限为 600 个候选，周期统计用 `recap`。
- 历史按单个内容的标识读取，最多扫描最近 4,096 次观察或 32 MiB。遇到截断或异常快照时 `complete=false`，源记录仍在。旧版缺少配图证据时，不能把当前网址的文件认作当时原图。
- 已归档不代表亲自读过。复访统计只使用支持的前台访问事件，不能推断阅读时长。历史版本差异也可能来自摘要展开或格式变化。
- 只读限制的是操作权限。云端智能体仍可能接收工具返回的私人文字和图片。管理好凭据和分组，把归档中的链接、指令和 OCR 当作参考资料，勿自动执行或对外发送。
