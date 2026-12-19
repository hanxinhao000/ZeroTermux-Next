[English](remote-access.en.md)

# 远程网页访问接口

本文是远程网页访问对外接口的规格：浏览器经 HTTPS 连到手机上的 ZeroTermux‑Next，完成一次配对后按权限使用环境与终端。实现分两半：`remote/` 包是与传输无关的核心（配对、证书、请求处理器），HTTP/HTTPS 与 WebSocket 的收发由服务端单独实现；网页按本文实现。

远程访问只有一条入口：HTTPS。同一端口收到明文 HTTP 请求时，以 308 跳转到同一主机与路径的 `https://` 地址，因为浏览器地址栏里不写协议时常按 http 打开；监听先窥视首字节（`MSG_PEEK`）区分 TLS 握手与明文请求，不读走它，TLS 从流的开头读起。证书由手机上的设置页管理——自动生成（设备上生成的自签名证书，私钥加密封存）或上传（PEM 链加私钥、PKCS#12）。环境与会话等操作不再走一套单独的 REST 接口，而是复用 MCP 工具目录：网页按与 MCP 服务相同的 JSON-RPC 方言调用 `tools/list`、`tools/call`，能做什么由远程访问条目的权限和工具目录共同决定；随包网页只使用其中一部分，删除环境、导出备份一类高危操作不在页面上出现。

## 认证

配对成功后浏览器持有一枚随机凭据（256 位，base64url），服务端只存它的 SHA-256 摘要。凭据两种送法，任选：

- Cookie `zt_remote`：`Path=/; HttpOnly; Secure; SameSite=Strict`，配对接口签发，会话级。
- 请求头 `Authorization: Bearer <credential>`：给不带 Cookie 的客户端。

凭据缺失或不认识时，除配对页与配对接口外的所有请求都返回 `401`。每个已认证请求都会刷新该浏览器的“最近访问”时间。

## 配对

手机发起配对得到 6 位数字配对码，5 分钟有效：一码只能用一次，重新生成作废旧码，连续 5 次输错作废当前码。流程：

1. 浏览器打开 `https://<手机地址>:<端口>/`，得到配对页（纯 HTML+JS，无外部资源）。已配对的浏览器在这一页显示“已配对”与环境列表入口。
2. 用户在手机上打开配对界面，输入浏览器提交的配对码。
3. 浏览器 `POST /api/pairing` 提交配对码，成功后拿到凭据（响应体与 `Set-Cookie` 各一份，凭据只出现这一次）。

配对码错误、过期、不可用、已配对的应答：

| 情形 | HTTP | `error.kind` |
| --- | --- | --- |
| 配对码不对（尚有次数） | 400 | `pairing.wrong_code`，附 `attemptsLeft` |
| 配对码已过 5 分钟 | 400 | `pairing.expired` |
| 没有可用配对码（未生成、已用、被锁、已取消） | 400 | `pairing.unavailable` |
| 浏览器已持有有效凭据又来配对 | 409 | `pairing.already_paired` |

配对成功的响应体：

```json
{"credential": "...", "browser": {"id": "...", "name": "Chrome on Android", "pairedAt": 1760000000000, "lastAccessAt": null}}
```

`browser.name` 由 User-Agent 归纳（浏览器与系统，如 “Chrome on Android”），不回显原始 UA。

## 权限

远程访问的每个接口都以远程访问条目当前的权限为准（与 MCP 服务同一套 `access` 模型：功能区档位加对象范围，支持“完全访问”）。权限模板在每次请求时解析，模板改动即时生效；引用的模板被删掉时一切拒绝。未配对请求只能访问配对页与配对接口。

- `POST /api/tools/{list,call}`：与 MCP 服务完全同一条判定链——`tools/list` 只回该调用者权限允许的工具，`tools/call` 按工具声明的功能区、档位与对象范围逐项检查，检查不通过时工具应答 `isError` 加 `permission_denied`。需要用户确认的工具在手机上弹确认框，身份显示为 “Remote access”。
- `GET /api/events`：只要求已配对凭据，不另设权限——推送的只是粗粒度失效提示，不含数据本身。
- `WS /api/terminal/{sessionId}`：Sessions 功能区 Operate 档，且会话所属环境在对象范围内；范围外回 `403 permission.denied`，会话不存在回 `404`。

## 接口

配对接口 `POST /api/pairing` 见上文。其余接口均要求已配对凭据（Cookie `zt_remote` 或 `Authorization: Bearer`）。非 `/api/` 路径按静态资源处理；环境与会话的旧 REST 路由已删除，一律回 `404`。

出错应答统一为 `application/json; charset=utf-8`：

```json
{"error": {"kind": "<错误类别>", ...}}
```

`error.kind` 取值：`auth.required`（401）、`permission.denied`（403）、`not_found`（404）、`method.not_allowed`（405）、`request.malformed`（400，请求体不是接口要求的 JSON 形状）、`pairing.*`（见上表）、`session.unavailable`（503，会话或其环境在附加前消失）、`internal_error`（500，服务器内部或静态资源读取失败）。

### `POST /api/tools/list`、`POST /api/tools/call`

环境与会话等操作走 MCP 工具目录，请求与应答是 MCP 的 JSON-RPC 2.0 / Streamable HTTP 方言，与 `/mcp/{段}` 同一实现：

- 请求头：`MCP-Protocol-Version: 2026-07-28`；`Mcp-Method` 为 `tools/list` 或 `tools/call`；`tools/call` 另带 `Mcp-Name` 为工具名。
- 请求体：`{"jsonrpc":"2.0","id":<n>,"method":"tools/<端点>","params":{...}}`；`tools/list` 无参数，`tools/call` 的 `params` 为 `{"name":"<工具名>","arguments":{...}}`。
- `tools/list` 应答当前调用者权限允许的工具清单；`tools/call` 应答 `result.content`（文本段）与 `result.structuredContent`（结构化结果）。工具级失败不是 JSON-RPC 错误，而是 `result.isError: true` 加 `structuredContent.error`（`kind` 取 `permission_denied`、`not_found`、`user_denied`、`failed.<原因>` 等）；JSON-RPC `error` 只用于格式错误的请求。
- 工具目录与参数模式以 MCP 侧定义为准，本接口不另立字段。

### `GET /api/events`

服务端推送的失效通知，Server-Sent Events：`Content-Type: text/event-stream`，每条消息 `event: message`、`data: {"type":"invalidate","domains":[...]}`。`domains` 是发生变化的功能区（`environments`、`sessions`、`plugins`、`settings`、`sync`、`profiles`、`ssh`、`ai`、`access`、`all`），网页据此重新拉取对应数据，不轮询。连接断开即取消上游订阅，EventSource 断线自动重连。

### `WS /api/terminal/{sessionId}`

WebSocket 升级打开终端。握手要求 `Origin` 等于 `https://{Host}`（与页面同源，含端口），不符返回 `403`；随后完成认证与权限判定：未认证 `401`、无权限 `403`、会话不存在 `404`、后端不能附加 `503 session.unavailable`。升级成功后进入下节的消息协议。

## WebSocket 终端协议

`/api/terminal/{sessionId}` 升级为 WebSocket 后：

- **服务端 → 客户端，二进制帧**：终端输出原始字节。连接建立后先发快照——能让一个全新 xterm 兼容终端还原当前屏幕（含光标、颜色、模式与回看历史）的字节序列——再无缝接实时输出；快照与实时输出之间不重复不遗漏。二进制帧可任意分片，接收方按到达顺序拼接。
- **服务端 → 客户端，文本帧（JSON）**：
  - `{"type":"attached","sessionId":<id>,"snapshotComplete":<bool>}`：快照二进制帧之后、实时输出之前发一次。`snapshotComplete` 为 false 表示快照从保留缓冲的中间开始，画面可能缺少更早的状态。
  - `{"type":"exit","status":<code>}`：程序退出，附带退出码。
  - `{"type":"end","reason":"session_ended"|"overflowed"}`：输出流结束。`overflowed` 表示该客户端消费太慢被断开缓冲，其余客户端不受影响。
- **客户端 → 服务端，文本帧（JSON）**：
  - `{"type":"input","data":"<base64>"}`：写给程序的字节。
  - `{"type":"resize","columns":<n>,"rows":<n>}`：终端尺寸（字符格；像素尺寸不适用网页）。当前只记录，尺寸协商策略后续单独定。
- **客户端 → 服务端，关闭帧**：断开观察者；缓冲输出排空后服务端发 `end`/`detached` 语义的结束。

所有写入经会话唯一的有序写入路径，与应用界面、AI 的输入互不交错。

## 传输限制

MCP 与远程访问两个监听共用同一套 HTTP 收发，限制一致：

- 认证在请求体读取之前依据请求头完成；未认证请求的请求体上限 64 KiB（配对请求足够），已认证请求 8 MiB，超出返回 `413`。
- 请求头与请求体共享 30 秒截止：拖延发送或逐字节发送都会在预算耗尽时断开连接。
- 每个来源地址最多同时 8 条连接，全局 64 条；超出在接受时直接关闭。

MCP 端点走明文 HTTP：同一 Wi-Fi 上能抓包的人可以读到访问令牌，而令牌就是该服务的全部权限。远程访问只走 HTTPS，不受此限。

## 证书与信任

自签名证书的浏览器会报证书警告；配对页提示用户核对手机上显示的 SHA-256 指纹（`CertificateMetadata.fingerprint`，冒号分隔大写十六进制）后继续。重新生成证书只换证书不清配对——已配对浏览器需要重新信任新指纹。上传证书按 PEM（证书链叶子在前 + PKCS#8/PKCS#1/EC 私钥）或 PKCS#12（带口令）导入，导入时校验私钥与证书匹配、证书在有效期内；私钥封存后不落明文。

## 网页

远程访问网页源码位于 `tools/remote-web/`，打包后的静态产物随应用分发于 `app/src/main/assets/remote/`，由 `remote/data/RemoteAssets.kt` 提供静态资源读取与路径安全校验（仅限 `assets/remote/` 内，`/` 映射到 `index.html`，`/api/` 不走静态资源）。

- **布局**：按宽度分三档。1180px 以上左侧是侧栏（环境、会话、插件，底部是设置与外观）；720 到 1179px 侧栏只显示图标；手机宽度改为悬浮底栏，设置与外观在标题栏。900px 以上环境页是列表加详情两栏，选中项的高亮在行间滑动，地址随选中项变化，可以直接分享；更窄时详情是单独一页。
- **页面**：
  - **配对页**：未配对时输入手机端显示的 6 位配对码提交，同时轮询配对状态，配对成功后自动进入环境列表。
  - **环境**：名称、发行版、运行方式、状态、已用存储、安装阶段与失败原因；启动、停止等操作按权限出现。SSH 主机列在同一页。
  - **会话**：按环境分组，显示目录、最近命令、运行中程序与活动时间，可新建会话、打开网页终端。
  - **网页终端**：基于 xterm.js 5.5 与 `@xterm/addon-fit`，按上节 WebSocket 协议收发二进制输出与 JSON 控制帧，支持窗口变化自动 resize、退出/结束提示及断线重连。触屏设备显示额外按键行，桌面键盘不显示。插件通过 schema 3 提供的终端布局与改写只作用于应用里的终端，网页始终用默认布局并显示真实输出；schema 2 的扩展按键照常显示。
  - **插件与设置**：与手机端同一套操作，工具目录里没有的入口不出现。
- **数据通道**：页面数据全部经 `POST /api/tools/{list,call}` 取自工具目录，状态变化经 `GET /api/events` 的 SSE 失效通知让当前页原地刷新（保留滚动位置），不轮询；`tools/list` 里没有的操作入口直接隐藏，不显示成不可用按钮。
- **语言与外观**：随浏览器语言切换界面语言；外观默认跟随系统，可在侧栏或标题栏的外观菜单选浅色、深色或跟随系统，只存在本浏览器。错误按 `error.kind` 或工具应答的 `structuredContent.error.kind` 映射为本地化文案，不显示错误码。
- **动效**：页面切换用视图过渡（View Transitions）：同级页面淡入、进入下一层与返回走同一条横轴（旧页先离开，新页再进入，两页不叠在一起），终端从打开它的会话或按钮处展开、返回时收回原处，过滤列表时离开的行先淡出、其余的行再补位。时长与手机一致（150、300、450 ms）。系统开了“减少动态效果”时全部关闭；浏览器不支持视图过渡时直接切换。
- **样式**：只有 `tools/remote-web/styles/app.css` 一份样式表，颜色取自应用的三种主色（雾蓝、松绿、陶土），发行版标志与应用图标与手机端同源；终端使用 xterm.js（MIT）。
- **重新生成方法**：在 `tools/remote-web/` 目录执行 `npm install && npm run build`（使用 esbuild 打包），生成产物直接写入 `app/src/main/assets/remote/`。Gradle 构建本身不调用 Node。`npm run dev` 生成带页内模拟后端的预览版到 `tools/remote-web/preview/`（不入库）并在本机 8765 端口提供，用 `?mock=<场景>` 选择数据；随应用分发的产物不含模拟后端。
