# MCP 结果字段取舍

默认结果服务于下一步行动：选择机器、等待任务、定位失败、继续读取输出或取回文件。字段按需出现；详情由 `machines(operation=detail)`、`task_read(detail=true)` 和 `artifact(operation=read)` 获取。`structuredContent` 是主数据；同一份有界 JSON 文本保留给旧 MCP 客户端兼容，不再另造决策对象。

| 字段 | 默认/详情 | 留下的理由 |
| --- | --- | --- |
| `machines[].id` | 默认 | 后续操作的机器句柄。 |
| `machines[].name` | 默认 | 让人和模型区分机器。 |
| `machines[].os`、`arch` | 默认 | 判断命令语法和组件平台。 |
| `machines[].version` | 默认，非空时 | 判断 Agent 是否落后；未上报时省略。 |
| `machines[].tags`、`description` | 默认，有配置时 | Console 配置的语义标签与用途备注，帮助模型按自然语言准确选机并支持 `query` 匹配。 |
| `machines[].capabilities` | 默认，最多 16 项 | 宿主机运行时能力摘要；超出时才给 `capabilities_truncated=true`。 |
| `machines[].allowed_tools` | 默认 | 当前凭证在该机器上实际可用且宿主支持的 MCP v2 工具名列表（已过滤权限与能力）。 |
| `machines[].env_hint` | 默认 | 紧凑环境提示：`shell`（`powershell`/`sh`）及已知 `default_cwd`、`desktop_path`、`interactive_user`。 |
| `machines[].online` | 默认 | 避免向离线机器误判即时响应。 |
| `machines` 的 `offset`、`limit`、`total`、`has_more` | 默认 | 明确分页是否覆盖全量机器。 |
| `error.hint` | 报错时（有可执行建议） | 引导模型自修复参数、工具路由或权限问题（如列出该机器已授权的 `allowed_tools`）。 |
| `next_hint` | 未终态/有分页/有待取图片时 | 提示下一步续读句柄（如 `task_read`、`files_read(offset=...)`）；已完成且完整的结果省略以节省上下文。 |
| 机器的 `host_id`、`hostname`、`default_cwd`、`runtime`、`created_at`、`last_seen` | 详情 | 排障和主机核对才需要；默认列表不复制完整运行预算。 |
| `machine.environment.command_user`、`command_home`、`interactive_user`、`desktop_path` | 详情，有可靠报告时 | 区分命令服务身份和桌面登录用户；Windows 重定向桌面由 companion 在用户会话中解析，缺失时省略。 |
| `task.id` | 默认 | 恢复异步任务的唯一句柄。 |
| `task.machine_id`、`kind` | 默认 | 知道结果来自哪台机器、哪种执行能力。 |
| `task.status` | 默认 | 判断继续等待、读取或处理失败。 |
| `task.change_seq` | 默认 | `task_read` 长等时避免漏掉变化。 |
| `task.exit_code` | 有值时 | 命令终态判断；非进程任务无此值。 |
| `task.error` | 有值时，默认最多 1024 字符 | 立即看见失败原因；详情最多 2048 字符。 |
| `task.output_bytes` | 非零时 | 判断是否还有日志、计算尾部偏移。 |
| `task.output_truncated` | 为真时 | 告知日志可能缺失，避免把尾部当完整输出。 |
| `task.attempt` | 重试后；详情总是给 | 区分新旧执行尝试。 |
| `task.progress_phase`、`progress_percent`、`progress_message` | 非终态且实际报告时；详情保留最后报告 | 避免完成或失败后仍显示“运行中 0%”；消息默认最多 256 字符。 |
| `task.progress_current`、`progress_total`、`progress_unit` | 无百分比且有值时 | 百分比不存在时仍可展示传输/步骤进度；详情可同时给两种表示。 |
| `output.text` 或 `output.data`、`cursor`、`next_cursor`、`more` | 请求输出且有内容时 | 命令/文本使用 `text`，完整浏览器结果使用结构化 `data`。空输出省略；默认 8 KiB（可指定 `limit` 或 `tail_bytes`，上限 64 KiB）。命令输出默认经 `McpOutputSanitizer` 剥离 ANSI 转义序列与 `\r` 进度条覆盖帧并压缩连续空行，传 `raw_output=true` 可获取未净化原始文本。 |
| `output.total_bytes`、`omitted_bytes` | 输出截断或非零偏移时 | 告知总字节数与未返回字节数，便于模型决定 `tail_bytes` 或继续翻页；短完整输出省略。 |
| 浏览器 `data.warnings`、`warning_count` | 有警告时 | 优先显示网络、页面和控制台错误，不复制所有常规事件。 |
| 浏览器 `data.truncated`、`detail_available` | 截短或保留详情时 | 明确提示内容不完整，避免把截短结果当完整观察；`task_read(cursor=0, detail=true, limit=65536)` 读取保留详情。 |
| 浏览器 `data.diagnostics` | 详情 | 有界网络、控制台和页面事件；完整结构化对象仍超过预算时继续缩减并标记 `truncated`，不截断 JSON 或元素引用。 |
| files 的 `result.operation`、`path`、`entries` / `entry` / `text` | 请求输出且任务完成时 | 原生文件操作的结构化结果，不把结果 JSON 当命令日志重复输出。 |
| files 的 `result.offset`、`next_offset`、`has_more`、`scanned`、`scan_truncated`、`depth_limited` | 目录或搜索时 | 分页与扫描边界；深度或预算受限时不把当前页误当完整目录。 |
| files 的 `result.encoding`、`bom`、`cursor`、`next_cursor`、`sha256` | 文本读取时 | 按原始文件字节继续读取；保留编码/BOM，小文件的 SHA-256 用于写前版本检查。 |
| `failure.outcome_unknown` | 修改任务失败且结果不确定时 | 可能已经产生部分修改，应先检查目标，不能因失败状态直接重放操作。 |
| `artifact.sha256`、`bytes`、`mime_type` | 有任务制品时 | 校验完整性、判断大小和展示方式。 |
| `artifact.inline`、`inline_skipped_reason` | 仅小图片内联 / 超出预算时 | 告知图片内容已随结果返回（默认内联预算 1.5 MiB，可用 `RCM_CENTER_MCP_MAX_INLINE_IMAGE_BYTES` 调整，最大 5 MiB）；超出预算时返回 `inline_skipped_reason=exceeds_inline_budget` 并提示使用 `desktop_observe(operation='screenshot_region')`。 |
| `transfer.transfer_id`、`artifact_id`、`status` | 文件传输时 | 恢复传输和文件的稳定句柄。 |
| `transfer.bytes`、`bytes_transferred` | 未完成且有意义时 | 展示传输进度；完成后与文件大小重复，默认省略。 |
| `transfer.error` | 失败时 | 直接解释传输失败。 |
| `file.artifact_id`、`download_url`、`preview_url` | 文件已 ready/delivered 时 | RCM 文件句柄及签名下载/预览地址；RCM ID 不冒充 ChatGPT 的 `file_id`。 |
| `file.file_name`、`mime_type`、`bytes`、`sha256` | 有可取文件时 | 展示文件、决定打开方式并验证内容；只放在 `file`，不在默认 `transfer` 重复。 |
| `delivery_mode=inline` | 内容真正内联时 | 区分直接返回内容和文件句柄。 |

`task_read(detail=true)` 额外返回 `required_capability`、命令任务的脱敏 `command`、`cwd`、`timeout_seconds`、完整 `attempt` 和输出计数，用于重试判断；`created_at`、`dispatched_at`、`started_at`、`finished_at` 用于定位等待耗时；完整进度计数与 `progress_updated_at` 用于排查停滞；`metadata_expires_at`、`output_expires_at`、`pinned`、`archived_at` 用于解释结果保留。浏览器请求可能含凭据，因此不把原始请求当详情回显。

新任务的 `started_at`、`finished_at` 使用 Center 首次观察对应状态的时间，同一终态的重复上报不改写它们。它们表示 Center 观察到的生命周期，不表示目标机进程的精确耗时；历史记录不回填。

`task_read(change_seq=..., wait_ms=...)` 默认只观察变化，不重复读取旧输出；显式 `include_output=true`，或指定 `cursor` / `tail_bytes` / `limit`，才同时读取日志。同时传入 `tail_bytes` 与 `limit` 时自动取较小预算；`include_output=false` 与 `limit` 同时传入时忽略 `limit`，但仍拒绝与 `cursor` / `tail_bytes` / `source_encoding` 混用。截图元数据始终可见，像素由 `include_artifact=true` 单独获取。

`task_read` 按认证主体、执行会话有效期和当前机器/工具授权恢复任务，连接 ID 变化不会丢失读取能力。客户端提供的 `_meta["rcm/session"]` / `_meta["session_id"]`（兼容 `_meta["openai/session"]`）只用于归并会话记录，缺失时使用传输连接 ID；它不能替代任何身份或权限检查。文件传输任务完成后，`task_read` 同时返回原有 transfer/file 句柄及标准 MCP `resource_link`，无需再次发起下载任务。

浏览器操作使用顶层扁平参数（`action`、`url`、`ref`/`selector`、`duration_ms`、`action_timeout_ms`、`include_snapshot`、`detail`），不再嵌套 `request` 对象。`include_snapshot=true` 在完成操作后一起返回页面观察，减少一次调用；`action_timeout_ms` 只限制本次页面操作，顶层 `timeout_seconds` 仍限制整个任务；等待动作的持续时间用 `duration_ms`（区别于 MCP 响应等待 `wait_ms`）。如果操作完成但可选观察失败，结果保留成功操作并提供 `observation_error`，避免重复点击或提交。

`artifact(get/read, delivery_mode=inline)` 的文本使用同样的 `output.text` 分页格式，默认 8 KiB、最大 64 KiB。`cursor`、`next_cursor` 是原始 UTF-8 字节偏移；边界不拆断中文或 emoji，极小预算允许多出最多 3 字节以返回完整字符。`file.bytes` 和 `file.sha256` 描述完整文件，完整内容通过下载 URL 获取，不把一页摘要当完整文件。`delivery_mode` 控制展示方式，显式 `wait_ms` 独立控制等待；`async` 未指定等待时立即返回，指定正数时先短等后返回句柄。

`files_read(list/search)` 默认每页返回 25 条目录条目（上限 100），`files_read(read)` 默认每页 8 KiB（上限 64 KiB）；下一页用新的 `files_read` 请求传入 `offset=result.next_offset` 或 `offset=result.next_cursor`，游标基于原始文件字节，UTF-8/GB18030/UTF-16 不拆断字符。`files_write` 独立承担所有写入、建目录、复制/移动/删除和 ZIP 压缩/解压操作。`task_read` 只观察原任务及其已有结果，不能用日志 `cursor` 代替文件页偏移。`include_output=false` 省略文件结果，重新读取不会再次执行文件操作。

`artifact(get)` 取回一个普通文件，MIME 默认从文件名推断，中文文件名通过 JSON 元数据和标准 UTF-8 Content-Disposition 传递。可下载文件通过标准 MCP `resource_link` 提供文件名、MIME、大小和签名地址；该工具不自动挂载 iframe。

`file_card(artifact_id=...)` 复用已有文件的 `transfer/file` 句柄，只在显式调用时提供紧凑、主题适配的卡片。用户点击添加后，支持的宿主通过 `window.openai.uploadFile` 返回真实 `fileId`，卡片保存该引用并防止重复上传；大小或 SHA-256 不符时拒绝上传，超过 32 MiB 或宿主不支持时保留下载。实际原生附件呈现需要 ChatGPT 网页验收，不能把标准资源链接或 RCM ID 等同于已注册的 ChatGPT 文件。宿主接口见 [OpenAI 插件参考](https://developers.openai.com/plugins/reference)。

`artifact(read)` 额外给传输 `direction`、关联的 `task_id`/`machine_id`；若文件对象尚未形成，才在传输详情里保留 `file_name`、`mime_type`、`bytes`、`sha256`。这让模型能够排查未完成的传输，同时避免已完成时复制文件元数据。主体 ID、内部租约、执行会话、车道、风险与合同时间既不是后续 Tool 的入参，也不帮助处理结果，不经 MCP 返回。
