[English](plugins.en.md)

# 插件开发

本文面向初次为 ZeroTermux‑Next 编写插件的开发者。插件能做什么、为什么这样设计，见 [runtime.md](runtime.md) 的“插件”和“下载站与清单”两节；本文按动手顺序写：能做什么、包里放什么、`plugin.json` 怎么写、脚本怎么应答、在本机怎么试、怎么发布。字段的最终判定以应用里的解析代码为准（`app/src/main/java/dev/zerotermux/plugins/`）。

## 能做什么

插件是一个 `.ztplugin` 文件（zip），不含 Android 代码，应用也不加载插件代码。插件的一切行为都是在环境里以你的用户身份运行的脚本，经运行引擎启动，权限与你在终端里执行命令相同：能用环境里已装的软件包，能联网，能改环境里的文件，代价是没有额外权限，也没有沙箱。

界面上插件只能接入十二个固定的扩展点，由应用自己的组件显示，样式与原生界面一致：

| 扩展点 | `contributes` 键 | 插件提供 | 应用怎么显示 |
| --- | --- | --- | --- |
| 终端配色 | `colorSchemes` | 配色数据文件，或按环境生成数据的脚本 | 设置里的配色选项，用户选一套 |
| 扩展按键 | `extraKeys` | 按键布局数据文件，或按环境生成数据的脚本 | 终端页的按键布局选项，用户选一套 |
| 追加按键 | `extraKeyAdditions` | 追加到当前布局末尾的键：文本、脚本或打开界面 | 终端输入区按键行的末尾 |
| 终端操作 | `terminalActions` | 名称、可选图标和脚本，或一个界面目标；可声明开关 | 终端“更多”菜单里的一项 |
| 环境操作 | `environmentActions` | 名称和脚本，或一个界面目标 | 环境详情页“插件”分组里的一行 |
| 面板 | `panels` | 表单或列表的结构（JSON）和数据脚本 | 底部面板或页面 |
| 页面 | `pages` | 组件树页面（包内 JSON）和数据脚本 | 应用内页面，可从菜单、按键、设置打开 |
| 环境信息行 | `infoRows` | 返回一行文字的脚本 | 环境详情页的一行 |
| 运行方式 | `runtimes` | 创建、启动、停止、查状态四个脚本 | 创建页里的新运行方式，环境由插件脚本驱动 |
| 后台任务 | `backgroundTasks` | 脚本和运行间隔 | 插件详情页里的状态，可逐个停止 |
| 服务 | `services` | 环境运行期间常驻的脚本 | 环境详情页里的状态，可单独停止或重启 |
| MCP 工具 | `mcpTools` | 工具名、说明、参数模式和脚本 | MCP 客户端可调用的工具 |

下面逐个说明，`contributes` 里的每一项都以这个插件为例：`dev.example.mirror`，一个换源助手。

### 终端配色 `colorSchemes`

一项一个配色方案。`file` 与 `script` 二选一：`file` 指向包内的数据文件，内容是一个 JSON 对象；`script` 由脚本应答 `data.load` 按环境生成同样格式的数据（见“脚本协议”），应用按环境缓存结果：

```json
{
  "foreground": "#E4E4EA",
  "background": "#15161B",
  "cursor": "#E4E4EA",
  "ansi": ["#000000", "#E06C75", "…共 16 个…", "#F8F8F2"]
}
```

- `foreground`、`background` 必填；`cursor` 可选，缺省跟随前景色。
- `ansi` 必填，恰好 16 个颜色，按 ANSI 0–15 的顺序。
- 每个颜色写成 `"#RRGGBB"` 或 `"#AARRGGBB"`（带透明度）；缺了必填项、颜色格式不对或 `ansi` 不是 16 个时，这一个配色不生效，插件的其他贡献不受影响。

```json
"colorSchemes": [
  {"id": "slate", "name": {"en": "Slate", "zh": "石板"}, "file": "colors/slate.json"}
]
```

用户在设置里选中后，终端按这套颜色显示；插件不提供界面。

### 扩展按键 `extraKeys`

一项一个按键布局。`file` 与 `script` 二选一，规则同 `colorSchemes`：`file` 是包内的数据文件，一个 JSON 对象 `{"rows": [[键, …], …]}`，或直接是行数组 `[[键, …], …]`。每个键就是要显示并发送的文本：

```json
{"rows": [["ESC", "TAB", "CTRL"], ["-", "/", "HOME", "↑", "END"]]}
```

- 每个键是非空字符串，最多 64 个字符，不含控制字符；键按原样上屏，不做转义。
- 最多 5 行、每行最多 14 个键；超出或格式不对时，这一个布局不生效。
- 键必须是字符串。Termux 扩展按键里的 `{"key": "…", "popup": […]}` 对象形式不支持：出现非字符串条目整个文件无效，不会把 JSON 原文当成按键显示。

```json
"extraKeys": [
  {"id": "dev-row", "name": {"en": "Dev row", "zh": "开发行"}, "file": "keys/dev.json"}
]
```

用户在终端页选中后，终端输入区上方按这套布局显示按键。

### 追加按键 `extraKeyAdditions`

在用户当前选中的整套布局之后追加按键，不必自带一套布局。`keys` 是键的数组，每项一个键，按顺序显示在按键行末尾。键有三种，`type` 必填：

- `{"type": "text", "text": "sudo -i"}`：发送一段文本。`text` 的规则与按键布局文件里的键相同：去掉首尾空白后非空、最多 64 个字符、不含控制字符。
- `{"type": "script", "script": "scripts/op.sh", "label": {"en": "Run op"}, "icon": "play", "run": "session"}`：运行脚本（调用种类 `action`）。`label`（文本对象）与 `icon`（应用图标名，名单见“终端操作”一节）至少给一个；`run` 可选，规则同 `terminalActions` 的 `run`。
- `{"type": "page", "page": "dashboard", "label": {"en": "Dashboard"}}`：打开本插件 `pages` 或 `panels` 里声明的一个界面；`page` 必须是同插件声明的 id，`label`/`icon` 同样至少给一个。

```json
"extraKeyAdditions": [
  {"id": "ops", "name": {"en": "Ops keys", "zh": "运维键"},
   "keys": [
     {"type": "text", "text": "sudo -i"},
     {"type": "script", "script": "scripts/op.sh", "label": {"en": "Run op"}, "icon": "play"},
     {"type": "page", "page": "dashboard", "icon": "server"}
   ]}
]
```

只含 `text` 键的追加不运行任何脚本；含 `script` 或 `page` 键时按脚本贡献对待（`page` 键打开的界面本身由脚本供数据）。

### 终端操作 `terminalActions`

终端“更多”菜单里的一项；同一插件声明的多项在菜单里连续排列。`script` 在当前会话所在的环境里运行（调用种类 `action`）；`panel` 打开本插件 `pages` 或 `panels` 里声明的一个界面。两者给且只给一个，`panel` 必须指向同一插件声明的 id（页面与面板共用一个 id 空间，见“页面”一节）。`run` 决定脚本怎么跑（见“脚本协议”）：`"background"`（缺省）在应用后台运行，可取消，关掉页面不中断；`"session"` 在该环境新开一个终端会话运行脚本，标题取 `title`。

`icon` 可选，从应用自带的图标里选一个，取值是下列名字之一：`add`、`ai`、`back`、`build`、`check`、`chevron`、`close`、`cloud-download`、`cloud-upload`、`copy`、`database`、`delete`、`edit`、`expand-more`、`export`、`file-import`、`forum`、`history`、`info`、`key`、`keyboard`、`keyboard-hide`、`layers`、`monitor`、`more-vert`、`open-in-new`、`palette`、`paste`、`play`、`plugins`、`search`、`security-key`、`server`、`settings`、`shield`、`speed`、`stop`、`tab-outline`、`terminal`、`theme-dark`、`theme-light`、`theme-system`、`verified`、`visibility`、`visibility-off`。插件不带图片，界面画的是应用自己的图标。

`kind` 可选：`"action"`（缺省）是普通操作；`"toggle"` 是开关项，当前开关状态由脚本的 `info` 调用给出（见“脚本协议”），点按时仍以 `action` 调用切换。开关项必须有 `script`——界面无法上报状态。

```json
"terminalActions": [
  {"id": "switch", "title": {"en": "Switch mirror", "zh": "切换镜像"}, "script": "scripts/switch.sh"},
  {"id": "flashed", "title": {"en": "Flash firmware", "zh": "刷写固件"},
   "script": "scripts/flash.sh", "run": "session"},
  {"id": "measure", "title": {"en": "Measure mirrors", "zh": "测量镜像"},
   "script": "scripts/measure.sh", "icon": "speed", "kind": "toggle"},
  {"id": "choose", "title": {"en": "Choose mirror", "zh": "选择镜像"}, "panel": "mirrors"}
]
```

### 环境操作 `environmentActions`

环境详情页“插件”分组里的一行，只在插件适用、且该环境能运行脚本时出现。字段比 `terminalActions` 少 `icon` 与 `kind`：`script` 在该环境里运行（调用种类 `action`），`panel` 打开本插件 `pages` 或 `panels` 里声明的一个界面，两者给且只给一个。`run` 可选，取 `"background"`（缺省）或 `"session"`，决定脚本怎样交付结果：后台运行把进度与结果记进应用的操作登记，面板关掉也不中断；会话运行在该环境开一个终端会话执行脚本。

```json
"environmentActions": [
  {"id": "repair", "title": {"en": "Repair sources", "zh": "修复软件源"}, "script": "scripts/repair.sh"},
  {"id": "mirror", "title": {"en": "Mirror", "zh": "镜像源"}, "panel": "mirrors", "run": "session"}
]
```

注意 `run` 写在条目上只对 `script` 生效；`panel` 条目打开面板，面板提交的运行方式由协议约定。

### 面板 `panels`

应用用自己的组件画的表单或列表。`schema` 是包内的 JSON 文件，描述面板的结构；`script` 应答 `panel.load`（返回表单的当前值 `values`，列表面板另返回条目 `items`，选择字段可返回 `options`）和 `panel.submit`（收到用户提交的 `values`）。`run` 只影响 `panel.submit`：`"background"`（缺省）在后台运行，`"session"` 在终端会话里运行（没有回应可回给面板）；`panel.load` 总在自己的超时内运行。

面板结构文件的格式：

```json
{
  "kind": "form",
  "submit": {"en": "Apply", "zh": "应用"},
  "confirm": {"en": "Apply these settings?", "zh": "应用这些设置？"},
  "fields": [
    {"key": "mirror", "label": {"en": "Mirror", "zh": "镜像源"},
     "type": "choice",
     "options": [
       {"value": "tuna", "label": {"en": "TUNA"}},
       {"value": "aliyun", "label": {"en": "Aliyun"}}
     ]},
    {"key": "note", "label": {"en": "Note", "zh": "备注"}, "type": "text"}
  ]
}
```

- `kind`：`"form"` 或 `"list"`，必填。`form` 至少要有一个字段；`list` 忽略 `fields`，显示 `panel.load` 返回的 `items`。
- `submit`：可选，提交按钮的文字（文本对象）；缺省用应用的默认文案。
- `confirm`：可选，提交前请用户确认的一句话（文本对象）。表单提交前弹出；列表面板点条目后先确认再提交，文字里可以写 `{title}`，替换为所点条目的标题。
- `fields`：表单字段数组。每项的 `key` 是提交时 `values` 里的键名，只允许字母、数字、`-`、`_`，1–64 个字符；`label` 是字段名（文本对象，必填）；`type` 取 `"text"`（缺省）、`"toggle"`、`"choice"`。
- `choice` 字段的 `options` 可省略：`{"value", "label"}` 对象的数组，`value` 是提交的值（非空字符串），`label` 是选项显示文字（文本对象）。省略时由 `panel.load` 回应的 `options` 提供；两处都没有时该面板加载失败。
- `panel.load` 回应可带 `options`：`{"<字段 key>": [{"value", "label"}]}`，`label` 是纯字符串（不是文本对象）。有回应条目的 `choice` 字段用回应的选项替换结构文件里的；没有的字段保持结构文件的。
- 用户未修改的字段也会提交默认值：文本框提交空字符串，开关提交 `false`。`panel.load` 没有给值的 `choice` 字段一项都不选，选中之前提交按钮不可用，所以面板如实显示“当前没有值”，而不是替用户选了第一项。
- 列表条目是 `items` 里的对象：标题取 `title`、`name`、`label`、`id` 中第一个非空字符串（都缺则跳过该条）；副标题取 `subtitle`、`summary`、`description`；`id` 取条目的 `id` 字段，缺省用条目在数组里的下标。条目可带 `"selected": true` 表示当前值，最多一条生效。点一条列表条目时提交 `values.item` 为该条 `id`；表单提交时 `values` 是各字段 `key` 的值。

```json
"panels": [
  {"id": "mirrors", "title": {"en": "Mirrors", "zh": "镜像源"},
   "schema": "panels/mirrors.json", "script": "scripts/mirrors.sh"}
]
```

面板的结构文件保持上面的写法；应用把它映射成“插件界面”一节组件模型的子集——表单字段变成对应组件再加一个提交按钮行，列表变成一个列表组件——所以面板与页面由同一套界面渲染。

### 页面 `pages`

应用用“插件界面”一节的组件模型画的一页。`file` 是包内描述组件树的 JSON 文件，`script` 应答 `ui.load`（页面打开时取各组件的当前值、可选项与列表条目）与 `ui.event`（用户操作：组件 id、事件种类、当前各组件值）；协议细节见“脚本协议”一节。`run` 只影响 `ui.event` 的提交：`"background"`（缺省）在后台运行，`"session"` 在终端会话里运行；`ui.load` 总在自己的超时内运行。

页面文件的格式、每个组件的字段与操作见“插件界面”一节；组件 `id` 在 `ui.load`/`ui.event` 的值里作键，页内必须唯一。

```json
"pages": [
  {"id": "dashboard", "title": {"en": "Mirror dashboard", "zh": "镜像面板"},
   "file": "pages/dashboard.json", "script": "scripts/dashboard.sh", "run": "session"}
]
```

页面与面板都可以带可选的 `info`（文本对象）：应用在标题旁显示一个信息按钮，点开显示这段说明。适合写关于整页内容的一句话，例如数据的来源；不需要时不写。

`pages` 与 `panels` 共用同一个 id 空间：`terminalActions`、`environmentActions`、`settings`、追加按键的 `page` 键和页面内 `page` 动作都可以指向任一方，但同一插件里页面 id 不能与面板 id 相同。

### 环境信息行 `infoRows`

环境详情页上的一行文字。`script` 应答 `info`，回应里的 `text` 就是这一行内容，只写值，不重复 `label`。同一个插件在一个环境里只有一条信息行和一个打开页面或面板的 `environmentActions` 时，两者合成一行：标题用操作的 `title`，信息行的值写在下面，点开打开页面或面板。

```json
"infoRows": [
  {"id": "mirror", "label": {"en": "Mirror", "zh": "镜像源"}, "script": "scripts/mirror.sh"}
]
```

### 运行方式 `runtimes`

插件提供的一种新运行方式。启用插件后，它出现在创建环境页的运行方式选项里并标注提供方；选中它创建的环境和普通 rootfs 包一样下载、解压文件，但启动、停止与状态查询都由插件的四个脚本驱动：`create`、`start`、`stop`、`status` 分别对应 `runtime.create`、`runtime.start`、`runtime.stop`、`runtime.status`。

- 环境的文件装好后，应用先调一次 `runtime.create`（结果记在环境目录里，同一环境只调一次）；之后每次启动调 `runtime.start`，脚本应答后保持运行，充当运行时的监管进程：环境在监管进程存活期间显示运行中。`runtime.start` 的回应可以带 `command` 字段：此后在这个环境里新打开的会话运行这条命令（在环境的 rootfs 里经 `/bin/sh -c` 执行），没有 `command` 时打开登录 shell。
- 停止环境先调 `runtime.stop` 给脚本收尾的机会，再结束监管进程树。监管进程自己退出时环境回到停止状态。
- 应用启动时对每个已创建的插件环境调一次 `runtime.status`，找回上次遗留的运行时（不重启）；之后每分钟轮询一次。脚本在 `state` 字段回 `running`、`stopped` 或 `failed`，应用按它更新状态，`running` 的回应同样可以带 `command`。
- 插件被停用、卸载或更新到不再声明该运行方式时，环境保留记录、显示运行时不可用，不会消失；重新启用插件后可再次启动。运行方式环境不能在编辑里换运行方式。
- 修复模式下不运行任何插件脚本：运行方式不启动、后台任务不调度，插件环境停在停止状态。

```json
"runtimes": [
  {"id": "qemu", "name": {"en": "QEMU VM", "zh": "QEMU 虚拟机"},
   "create": "rt/create.sh", "start": "rt/start.sh", "stop": "rt/stop.sh", "status": "rt/status.sh"}
]
```

### 后台任务 `backgroundTasks`

按间隔周期运行的脚本。应用用系统任务调度在每个插件适用、且能运行脚本的环境里各执行一次 `task.run`；`everyMinutes` 是间隔（分钟），最小 15，与系统调度的下限一致。插件详情页列出每个任务的计划、上次运行时间和结果，可以逐个停止；停用插件即停止它的全部任务。每次运行单个环境的脚本调用 5 分钟超时，先报错的环境决定整体结果；修复模式下不调度也不运行。

```json
"backgroundTasks": [
  {"id": "check", "title": {"en": "Check mirrors", "zh": "检查镜像"},
   "script": "scripts/check.sh", "everyMinutes": 1440}
]
```

### 服务 `services`

环境运行期间常驻的进程，例如网站服务、文件同步。环境进入运行状态后，应用对每个适用的服务调用一次 `service.start`；脚本应答后继续运行作为监管进程，直到环境停止、插件被停用或移除、或脚本与配置方案发生变化。环境停止前应用先调用 `service.stop` 给脚本收尾的机会，随后终止进程树；脚本自行退出也算停止，退出码非 0 算失败。每个服务可单独停止和重启；启动失败或进程自行退出后不自动重试，要等手动重启或环境重新启动。修复模式下不启动也不运行服务。

```json
"services": [
  {"id": "web", "name": {"en": "Web server", "zh": "网站服务"},
   "script": "svc/web.sh"}
]
```

`service.start` 的协议与一次性调用不同：标准输出是 JSON 行，每行一个完整 JSON 对象。第一个带 `ok` 的行是应答，与其它调用的回应规则相同；应答之后脚本继续运行，此后打印的每个完整 JSON 行都是事件，应用持续读取直到进程退出。应答之前打印的事件行同样生效。事件只有三种：

- `{"status": "..."}`：一行状态文字，非空字符串，替换之前的状态。
- `{"open": "<地址>"}`：一个可打开的地址，替换之前的地址；界面会请用户确认后才打开。
- `{"progress": 0.4}`：进度，0 到 1；值为 `null` 表示不确定。

`open`（应答或事件里都可以带）先经过滤：必须是带合法 URI scheme 的地址，且不能是 `intent:`、`file:`、`content:`；其余 scheme（`https:`、`vnc:`、插件自定义 scheme）都放行。被拒绝的值被忽略，不会出现在状态里也不会到达界面。

`service.stop` 是一次普通的单发调用：应用写完请求后等待应答（30 秒上限），随后无论结果如何终止进程树。`service.start` 的应答期限是 2 分钟。服务状态有四种：未运行、启动中、运行中（附最新的 `status` 与 `open`）、失败（附错误说明或退出码）。

### MCP 工具 `mcpTools`

插件对 MCP 客户端暴露的一个工具。`name` 是客户端看到的工具名（字母、数字、`-`、`_`，1–64 个字符）；`description` 是说明（文本对象）；`inputSchema` 是参数的 JSON Schema 对象，原样保留；`script` 应答 `mcp.call`（协议细节见“脚本协议”一节）；`permission` 必填，声明这个工具需要的权限档位，取 `read`（只读，没有副作用）、`operate`（可以改环境里的东西，但不能删除或改设置）、`delete`（可以删除数据或修改设置，最高档）。

```json
"mcpTools": [
  {"id": "check", "name": "check_mirror",
   "description": {"en": "Measures one mirror's latency.", "zh": "测量一个镜像的延迟。"},
   "inputSchema": {"type": "object", "properties": {"host": {"type": "string"}}, "required": ["host"]},
   "script": "scripts/mcp.sh", "permission": "read"}
]
```

### 生命周期钩子 `hooks`

在环境或会话的关键节点自动调用一次脚本，每个钩子超时 10 秒，失败或超时不阻塞环境与会话，结果写入插件运行记录；修复模式下不调用。支持五个事件：`environment.created`（环境创建完成）、`environment.beforeStart`（环境启动前）、`environment.started`（环境启动后）、`environment.beforeStop`（环境停止前）、`session.opened`（新会话打开时）。

```json
"hooks": {
  "environment.started": "scripts/on_started.sh",
  "session.opened": "scripts/on_session.sh"
}
```

### 桌面快捷方式 `shortcuts`

声明可固定到系统桌面的快捷入口。`target` 指向本插件已声明的 `terminalActions`、`environmentActions`、`panels` 或 `pages` 的 `id`，可选 `icon` 指定图标。

```json
"shortcuts": [
  {"id": "quick-switch", "title": {"en": "Switch mirror", "zh": "切换镜像"}, "target": "switch", "icon": "speed"}
]
```

### 开机运行 `onBoot`

设备开机完成后自动在适用环境里按顺序执行的脚本列表（需同时在 `capabilities` 中声明 `background` 并由用户在插件页开启；修复模式下不运行，结果写入运行记录）。

```json
"onBoot": [
  {"id": "warm-cache", "title": {"en": "Warm cache", "zh": "预热缓存"}, "script": "scripts/boot.sh"}
]
```

### 密钥存储 `secrets`

声明插件需要向用户收集的敏感配置项（如 API 密钥、密码）。值由应用通过 Android Keystore 封存，按插件隔离，卸载时删除；脚本只能在运行中通过宿主通道 `secret.get`（`zt_secret`）读取，密钥不进环境变量与日志。用户在插件详情页的“密钥”一节逐项填写，`description` 就是那一行显示的说明，写清是哪个服务的什么密钥。

```json
"secrets": [
  {"name": "api_key", "description": {"en": "API key for remote mirror", "zh": "远程镜像服务的 API 密钥"}}
]
```

### 终端状态位置 `terminalStatus`

在终端会话打开期间常驻运行的脚本：持续向标准输出打印 `{"status": "<文本>", "action": "<可选贡献 id>"}` JSON 行，在终端顶栏下方显示状态与可点击动作，会话关闭时结束脚本进程。

```json
"terminalStatus": {
  "script": "scripts/status.sh"
}
```

### 依赖与公开操作 `dependencies` / `exports`

`dependencies` 和 `exports` 是 `plugin.json` 的顶级字段。插件可通过 `dependencies` 声明依赖的其他插件 id 与最低语义化版本（`minVersion`）；依赖未满足的插件按停用处理。被依赖插件可在 `exports` 中声明公开的操作（`id` 与 `script`），依赖方运行期间可通过宿主通道 `call`（`zt_call`）调用这些操作。

```json
"dependencies": [
  {"id": "dev.example.base", "minVersion": "1.0.0"}
],
"exports": [
  {"id": "ping", "script": "scripts/ping.sh"}
]
```

安装 `.ztplugin` 时，应用会按已安装的插件和下载站清单重新解析 `dependencies`：清单能提供的依赖按依赖顺序先下载安装（依赖的依赖在前），确认页显示进度，全部完成后才安装目标插件。任一依赖下载或安装失败，整个安装停下，目标插件不安装，已装上的依赖保留，它们本身是合法插件。依赖无法满足时拒绝安装：依赖的插件既未安装、清单也没有；清单里的版本低于 `minVersion`；或依赖关系成环。已安装且版本满足要求的依赖不重复下载安装。

### 做不到的事

- 不能包含 Android 代码，不能改应用界面本身；终端顶栏不开放给插件。
- 脚本只能在环境里以你的用户身份运行：没有独立于应用的权限；修复模式下插件全部不运行，见下节。
- 扩展点之外的交互没有：想要的功能做不到时，先在 issue 里提议补充或扩展扩展点（见 [CONTRIBUTING.md](../CONTRIBUTING.md)），不要要求将该功能加入主程序。

## 修复模式

修复模式下插件全部不运行：脚本、程序、钩子、拦截、布局、界面、后台任务、服务与开机运行脚本都不调用，插件的运行方式不启动；插件提供的配色与按键布局不加载，终端使用默认。应用因此不会在修复模式中执行任何插件代码，插件无需为修复模式写分支。

应用连续两次在启动阶段或插件相关操作中异常退出时，下次启动会自动进入修复模式，修复页会列出可能有关的插件。进入、退出与修复页的操作见 [design.md](design.md) 的“长按图标与修复模式”；判定的实现见 [runtime.md](runtime.md) 的“插件”一节。

## 包结构

`.ztplugin` 是一个 zip 包，`plugin.json` 在根目录，其余是脚本、数据文件和翻译。打包用任何 zip 工具都可以，文件名按约定用 `.ztplugin` 结尾：

```
mirror.ztplugin
├── plugin.json          清单，必须在根目录
├── scripts/             各扩展点调用的脚本
│   ├── switch.sh
│   ├── repair.sh
│   ├── mirrors.sh
│   ├── mirror.sh
│   └── check.sh
├── panels/mirrors.json  面板结构
├── pages/dashboard.json 页面文件（如有）
├── rt/                   运行方式的四个脚本（如有）
└── colors/, keys/        配色与按键数据文件（如有）
```

安装时应用检查整个包，规则如下，任一不满足就拒绝安装：

- `plugin.json` 必须在包根目录；嵌套目录里的同名文件不算。
- 条目路径相对包根：不允许绝对路径、`..`、`.` 或空的路径段、反斜杠；目录条目以 `/` 结尾。
- 不允许符号链接条目。
- 条目总数不超过 2000 个；单个文件解压后不超过 20 MiB，全部文件解压后合计不超过 50 MiB（按实际解压出的字节计）。
- `plugin.json` 里引用的每个文件（配色、按键、各脚本、面板与页面结构）都必须在包里；页面文件还要通过“插件界面”一节的组件模型校验，任何一处不合格都拒绝安装，拒绝原因写明是哪个文件、哪个位置、什么问题。

装好以后，插件的文件放在应用数据目录的 `<插件标识>/<版本>/` 下，旁边有 `current` 和 `previous` 两个文本文件记录当前与上一个版本；新版本先解到 `.staging-<版本>` 暂存目录、全部写完才改名生效，同版本重装先移出旧目录再替换，归档里的 Unix 权限位（含可执行位）在解包时保留。旧版本保留到新版本确认可用：`current` 持续指向新版本并经过应用的一次重启后，启动清理才删除旧目录；也可随时手动回退，回退后失败版本的目录一并删除。每个插件另有一个可写的数据目录，卸载插件时两个目录一起删除；应用启动时还会清理所有未被 `current`/`previous` 引用的目录（暂存与替换残留、孤儿版本）以及已卸载插件的数据目录。

安装完成后，应用会去掉版本目录里所有文件的写权限，并按文件内容记录一份校验值；之后每次启动核对，与记录不一致的插件按已停用处理，详情页写明原因，重新安装后恢复。版本目录里出现符号链接等无法核对的条目同样按不一致处理。

## plugin.json

清单是一个 JSON 对象：整个文件只含这一个值，值之后不允许有多余内容，嵌套不超过 100 层。必填字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `schema` | 整数 | 清单格式版本，必须为 `2`；旧版应用装下的 schema 1 插件保留在列表中但停用，详情页提示需要更新 |
| `id` | 字符串 | 插件标识：3 到 100 个字符，小写字母、数字、`.`、`-`、`_`，至少含一个 `.`，惯例是反域名形式，如 `dev.example.mirror` |
| `version` | 字符串 | 语义化版本 `主版本.次版本.修订号`，可带 `-预发布` 和 `+构建元数据`；应用据此判断是否有更新 |
| `minAppVersion` | 整数 | 插件要求的最低应用版本（应用的 versionCode；当前发布版为 1） |
| `name` | 文本对象 | 插件名 |
| `summary` | 文本对象 | 一句话简介 |
| `description` | 文本对象 | 详情页的完整介绍 |
| `developer` | 字符串 | 开发者名称，非空 |
| `license` | 字符串 | 许可证，非空，写 SPDX 标识，如 `Apache-2.0`、`MIT`、`GPL-3.0-only`；用到 JS 引擎的插件必须与 GPL-3.0 兼容（见“JS 拦截”） |
| `source` | 字符串 | 源码或主页地址，必须是完整的 https 链接 |
| `feedback` | 字符串 | 可选。问题反馈或工单页面地址，必须是完整的 https 链接；详情页只在提供时显示反馈入口 |
| `icon` | 字符串 | 可选。指向包内单色 SVG 图标的相对路径（如 `icon.svg`）；须为 `viewBox="0 0 24 24"` 且只含 `<path d="…">`（可带 `fill-rule="evenodd"`），不含颜色、`<style>`、`<script>`、外部引用与其他元素，由应用按主题色着色；不合格式时清单检查报出具体问题，插件仍可安装但显示首字头像；老版本应用忽略未知顶层字段，无需提高 `minAppVersion` |
| `settings` | 字符串 | 可选。指向本插件 `pages` 或 `panels` 里声明的一个界面 id；插件详情页出现“设置”入口，用该插件适用且最近使用过的环境打开这个界面，没有适用环境时入口不出现 |
| `environments` | 字符串数组 | 可选。插件适用的系统：每个词与环境 `/etc/os-release` 的 `ID` 或 `ID_LIKE` 逐词匹配（如 `debian`、`ubuntu`、`fedora`、`arch`、`alpine`、`kali`、`rocky`、`opensuse`、`void`、`openeuler`），字面量 `termux` 匹配原生 Termux 环境；词不限于上列取值，匹配不分大小写；省略表示所有环境 |
| `capabilities` | 字符串数组 | 可选。脚本需要的执行能力，取值 `network`（访问网络）、`modify-files`（修改环境中的文件）、`background`（应用关闭后继续运行）、`modify-environment`（脚本可请求修改环境本身，每次修改先经用户确认），以及宿主能力 `notify`（发通知）、`clipboard`（读写剪贴板）、`share`（分享文本或文件）、`open`（打开地址）、`pick-file`（系统选文件）、`save-file`（系统保存文件）、`vibrate`（振动）；省略表示不声明 |
| `dependencies` | 对象数组 | 可选。依赖的其他插件，每项含 `id` 与最低版本 `minVersion`；不能依赖自身或重复声明 |
| `exports` | 对象数组 | 可选。公开给依赖本插件的其他插件通过 `call` 调用的操作，每项含 `id` 与 `script` |
| `requires` | 对象 | 可选。脚本运行的前提：`root`（布尔，脚本需要 root 身份；指脚本在环境里以 root 身份运行，不是手机 root；PRoot 与 chroot-ng 的模拟 root、chroot 与插件运行时算满足，Termux 不算）与 `commands`（数组，每项含 `name` 命令名和 `packages` 对象——键为包管理器 `apt`、`apk`、`pkg`、`pacman`、`dnf`、`zypper`、`xbps`，值为提供该命令的包名）。环境不满足时该插件的脚本贡献不在其中出现 |
| `contributes` | 对象 | 可选。扩展点贡献，键为上面“能做什么”各节的名字，值是条目数组或对象 |

文本对象是键为 BCP 47 语言标签（如 `en`、`zh`、`zh-Hant`、`fr-CA`）的对象：`en` 必填且非空，其余标签可选；应用按用户语言取用，先找完整标签，再找语言部分，最后回退英文。`name`、`summary`、`description` 和每个贡献条目的 `name`、`title`、`label` 都是文本对象。

`capabilities` 的声明会在安装前和更新时展示给用户。插件的脚本不做沙箱，声明是如实说明实际会做什么；清单之外的行为无法被声明约束，所以只声明真实需要的能力。另外，只要插件有任何由脚本驱动的贡献——脚本版配色与按键、含脚本或页面键的追加按键，以及 `terminalActions`、`environmentActions`、`panels`、`pages`、`infoRows`、`runtimes`、`backgroundTasks`、`services`、`mcpTools`——插件详情的“影响范围”里就会出现“运行脚本”；只由应用读取的数据（文件版配色与按键、纯文本追加按键）不算。“影响范围”的界面一组把追加按键与按键布局分开列出；执行一组在访问网络等项之后，逐项列出声明的宿主能力（显示通知、读写剪贴板、分享文本与文件、打开网址、通过系统选择器选择文件、通过系统对话框保存文件、使手机振动）；更新时新增的追加按键与宿主能力同样列在“此版本新增”里。

贡献条目的共通规则：`id` 为 1 到 100 个字符的小写字母、数字、`-`、`_`，在同一类列表内唯一；`file`、`script`、`schema`、`create` 等路径字段相对包根，规则与 zip 条目相同。`terminalActions`、`environmentActions` 与 `pages` 的条目用 `title`，`panels` 用 `title`，`infoRows` 用 `label`，`colorSchemes`、`extraKeys`、`extraKeyAdditions`、`runtimes`、`services` 用 `name`；`mcpTools` 的 `name` 是工具名（字符串，不是文本对象），给用户看的说明用 `description`（文本对象）。

`backgroundTasks` 的 `everyMinutes` 是整数，最小 15。`runtimes` 的四个脚本缺一不可。`pages` 的 `file` 与 `script` 都必填，`run` 规则同 `panels`；`mcpTools` 的 `permission` 必填。

完整示例：

```json
{
  "schema": 2,
  "id": "dev.example.mirror",
  "version": "1.2.0",
  "minAppVersion": 1,
  "name": {"en": "Mirror switcher", "zh": "换源助手"},
  "summary": {"en": "Switch package mirrors and show the current one.", "zh": "切换软件源并显示当前源。"},
  "description": {
    "en": "Measures the configured mirrors, switches the package source to a faster one, and shows the current mirror on the environment page.",
    "zh": "测量已配置的镜像，把软件源切换到更快的一个，并在环境页显示当前镜像。"
  },
  "developer": "Example",
  "license": "Apache-2.0",
  "source": "https://github.com/example/mirror",
  "environments": ["debian", "ubuntu"],
  "requires": {"root": false, "commands": [{"name": "curl", "packages": {"apt": "curl", "apk": "curl", "xbps": "curl"}}]},
  "capabilities": ["network", "modify-files"],
  "settings": "mirrors",
  "contributes": {
    "colorSchemes": [
      {"id": "slate", "name": {"en": "Slate", "zh": "石板"}, "file": "colors/slate.json"}
    ],
    "extraKeys": [
      {"id": "dev-row", "name": {"en": "Dev row", "zh": "开发行"}, "file": "keys/dev.json"}
    ],
    "terminalActions": [
      {"id": "switch", "title": {"en": "Switch mirror", "zh": "切换镜像"}, "script": "scripts/switch.sh"},
      {"id": "choose", "title": {"en": "Choose mirror", "zh": "选择镜像"}, "panel": "mirrors"}
    ],
    "environmentActions": [
      {"id": "repair", "title": {"en": "Repair sources", "zh": "修复软件源"}, "script": "scripts/repair.sh"}
    ],
    "panels": [
      {"id": "mirrors", "title": {"en": "Mirrors", "zh": "镜像源"},
       "schema": "panels/mirrors.json", "script": "scripts/mirrors.sh"}
    ],
    "infoRows": [
      {"id": "mirror", "label": {"en": "Mirror", "zh": "镜像源"}, "script": "scripts/mirror.sh"}
    ],
    "runtimes": [
      {"id": "qemu", "name": {"en": "QEMU VM", "zh": "QEMU 虚拟机"},
       "create": "rt/create.sh", "start": "rt/start.sh", "stop": "rt/stop.sh", "status": "rt/status.sh"}
    ],
    "backgroundTasks": [
      {"id": "check", "title": {"en": "Check mirrors", "zh": "检查镜像"},
       "script": "scripts/check.sh", "everyMinutes": 1440}
    ]
  }
}
```

清单里没有用到的 `contributes` 键可以省略；未知字段会被忽略，但写错必填字段会让整个清单被拒绝。覆盖全部扩展点（追加按键、页面、MCP 工具、脚本生成的数据文件、图标与开关）的完整示例见 [`doc/schema/examples/plugin-manifest.example.json`](schema/examples/plugin-manifest.example.json)；`plugin.json` 与页面文件的 JSON Schema（draft 2020-12）在 [`doc/schema/`](schema/)，编辑器关联方法见“插件界面”一节末尾。应用会检查出全部问题：安装被拒时界面给出拒绝原因，完整的问题清单（每一项的位置与类型）写入应用日志（logcat，标签 `PluginStore`）。

`environments` 与 `requires` 在运行时判定：环境详情页、终端操作、面板与页面、信息行、运行时贡献和后台任务只在适用的环境里出现；`requires.commands` 声明的命令缺失时由运行流程先检查再安装对应包。由旧版应用安装的 schema 1 插件不再解析，保留在插件列表中、处于停用状态，详情页提示需要更新；卸载后安装新版即可。

### schema 2 已冻结

schema 2 是永久支持的格式：已发布的 schema 2 插件在以后所有版本的应用上继续按原样解析和运行，清单的键、能力、页面组件与事件、脚本调用的种类都不再增减，也不改变含义。新的能力只进入以后的 schema 3，不会加到 schema 2。单元测试 `PluginSchemaFreezeTest` 写死了当前的完整列表，往 schema 2 加任何一项都会使它失败。

理由：插件作者不该因为应用升级而重新发布插件，用户装好的插件也不该因为应用升级而失效。只有格式固定，旧插件才能一直可用，新旧两种格式也能由同一个应用并存解析。

## 插件界面

`pages` 贡献的页面文件是一个 JSON 对象 `{"components": [...]}`：`components` 是组件数组，按顺序从上到下显示。应用用自己的组件画这些组件，样式与原生界面一致；文件里不允许任何样式字段——颜色、字体、间距、尺寸、图片一律写不进，写了安装就被拒。加载中、出错、空、提交中这些状态由组件自带，页面文件不描述它们。

共通规则：

- 每个组件是 `{"type": "...", "id": "...", ...}`：`type` 取下面的组件名，`id` 是这个组件在页面里的键——`ui.load`/`ui.event` 的值都按它取值——1–64 个字符的字母、数字、`-`、`_`，页内唯一。
- 所有给用户看的文字都是文本对象（规则同 `plugin.json`：`en` 必填）。
- 组件的可选字段写 `null` 等同于不写。
- 文件只允许文档列出的键：多一个键（包括样式字段）整个文件无效，安装被拒并指出位置。

组件集共 13 种：

**`heading` 分组标题**

```json
{"type": "heading", "id": "net", "text": {"en": "Network", "zh": "网络"}}
```

把下面几行归为一组的标题；`text` 必填。

**`info` 信息行**

```json
{"type": "info", "id": "mirror", "label": {"en": "Current mirror"}, "value": {"en": "deb.debian.org"}}
```

标签加取值的一行；`label` 必填，`value` 可选（静态值，`ui.load` 可按 `id` 覆盖）。

**`action` 操作行**

```json
{"type": "action", "id": "refresh", "title": {"en": "Re-measure"}, "icon": "speed",
 "action": {"type": "submit"}}
```

可点的一行；`title` 必填，`icon` 可选（图标名同“终端操作”一节），`action` 必填，取下面四种动作之一。`value` 可选：行尾的取值文本（文本对象，静态值）；`ui.load`、`ui.event` 回应与 `{"ui": ...}` 更新的 `values` 可按 `id` 覆盖——字符串或数字成为行尾文本，`false` 隐藏整行（条件入口用，如“无法连接的镜像（N 个）”只在有内容时出现）。`action` 为 `page`，或 `confirm` 最终指向 `page` 时，行尾自动显示展开箭头。

**`text` 文本框**

```json
{"type": "text", "id": "host", "label": {"en": "Host"}, "multiline": false,
 "password": false, "placeholder": {"en": "mirror.example.com"}, "value": ""}
```

`label` 必填；`multiline` 允许换行，`password` 显示为密码（两者不能同时为真）；`placeholder` 与 `value`（初始文本）可选。

**`number` 数字**

```json
{"type": "number", "id": "timeout", "label": {"en": "Timeout (s)"}, "min": 1, "max": 60, "step": 1, "value": 10}
```

`label` 必填；`min`、`max`、`step`、`value` 都是可选数字。

**`toggle` 开关**

```json
{"type": "toggle", "id": "auto", "label": {"en": "Switch automatically"}, "value": true}
```

`label` 必填；`value` 是初始状态，缺省为关。

**`radio` 单选**

```json
{"type": "radio", "id": "proto", "label": {"en": "Protocol"},
 "options": [{"value": "https", "label": {"en": "HTTPS"}}, {"value": "http", "label": {"en": "HTTP"}}],
 "value": "https"}
```

`label` 必填；`options` 是 `{"value", "label"}` 对象数组（`value` 非空字符串，`label` 文本对象），可省略由 `ui.load` 提供；`value` 是当前选中的值。

**`multiselect` 多选**

```json
{"type": "multiselect", "id": "distros", "label": {"en": "Distros"},
 "options": [{"value": "debian", "label": {"en": "Debian"}}], "value": ["debian"]}
```

字段同 `radio`，`value` 是已选值的数组。

**`slider` 滑条**

```json
{"type": "slider", "id": "threshold", "label": {"en": "Threshold"}, "min": 0, "max": 100, "step": 5, "value": 50}
```

`label`、`min`、`max` 必填，且 `max` 必须大于 `min`；`step` 必须为正数，`value` 可选。

**`list` 列表**

```json
{"type": "list", "id": "results", "title": {"en": "Measurements"},
 "action": {"type": "confirm", "text": {"en": "Use {title}?"}, "action": {"type": "submit"}}}
```

行由 `ui.load` 的条目提供（条目格式同列表面板的 `items`）；`title`、`action` 可选。`action` 在点某一行时执行，文字里可写 `{title}`，替换为所点行的标题。

**`buttons` 按钮行**

```json
{"type": "buttons", "id": "row",
 "buttons": [
   {"label": {"en": "Apply"}, "icon": "check", "action": {"type": "submit"}},
   {"label": {"en": "Back"}, "action": {"type": "back"}}]}
```

一行按钮，至少一个；每个按钮 `label`（文本对象）与 `action` 必填，`icon` 可选。`ui.load`、`ui.event` 回应与 `{"ui": ...}` 更新的 `values` 按 `id` 给 `false` 时隐藏整行，给别的值或不给时显示，与 `action` 行相同（做不成的操作不出现，如没有能连接的镜像时不显示“使用最快的镜像”）。

**`progress` 进度**

```json
{"type": "progress", "id": "work", "label": {"en": "Measuring"}, "value": 0.4}
```

`label` 与 `value`（0 到 1 的小数，缺省为不确定进度）都可选。

**`empty` 空状态**

```json
{"type": "empty", "id": "none", "text": {"en": "No measurements yet"}}
```

一段占位文字，`text` 必填；页面或列表没有内容时显示。

动作对象有四种，`action`、`buttons` 与 `list.action` 里用同一套：

- `{"type": "submit"}`：把页面当前各组件的值提交给页面脚本（`ui.event`）。
- `{"type": "page", "page": "other"}`：打开本插件 `pages` 或 `panels` 里声明的另一个界面；`page` 必须是同插件声明的 id。
- `{"type": "back"}`：返回上一个页面。
- `{"type": "confirm", "text": {"en": "Sure?"}, "action": {...}}`：先弹确认框，`text` 里可写 `{title}`（列表行操作时替换为行标题），确认后执行内层 `action`；`action` 可再嵌套 `confirm`。

页面打开时脚本收 `ui.load` 取值：回应的 `values` 按组件 `id` 给文本、数字、开关、选项等当前值，`options` 按组件 `id` 给动态选项，`items` 给列表行（格式同面板）。用户操作时脚本收 `ui.event`：带触发的组件 `id`、事件种类和页面当前各组件值；回应可以更新组件值、整页跳到本插件另一页、关闭页面或带修改请求。页面打开期间脚本可以保持运行，用事件行继续推送 `{"ui": ...}` 更新；页面关闭时进程结束。请求与回应的完整字段见“脚本协议”一节。

`panels` 的结构文件不写组件：应用把它映射成这套组件模型的子集——表单字段变成对应组件再加一个提交按钮行，列表变成一个列表组件——所以面板与页面由同一套界面渲染。

JSON Schema：[`doc/schema/plugin-manifest.schema.json`](schema/plugin-manifest.schema.json) 与 [`doc/schema/plugin-page.schema.json`](schema/plugin-page.schema.json)（draft 2020-12）与上面的解析规则一一对应，配套示例在 [`doc/schema/examples/`](schema/examples/)。编辑器里可以把它们关联到对应文件做补全与即时校验：VS Code 在设置里给 `plugin.json` 与页面 JSON 文件各加一条 `json.schemas`（`fileMatch` 指向文件名模式，`url` 指向 schema 文件的路径）；JetBrains 系编辑器在 Settings → Languages & Frameworks → Schemas and DTDs → JSON Schema Mappings 里加两条映射即可。

## 脚本协议

每个脚本调用都是一次进程：应用通过运行引擎在环境里以 `/bin/sh <脚本>` 启动它（Termux 环境用 `$PREFIX/bin/sh`），脚本路径相对插件根，与清单里写的路径一致。协议版本为 `2`。

用户触发的脚本贡献（终端操作、面板提交）可声明 `"run"` 决定怎么跑：

- `"background"`（缺省）：脚本在应用后台运行，关掉面板或离开页面不中断；界面可随时重新连上看进度与结果，也可以取消。应用向脚本所在会话的全部进程先发 SIGTERM（含已脱离进程树的孤儿），10 秒后仍未退出则 SIGKILL，结果记为“已取消”，与失败区分。应用进程被系统杀死时运行随之结束，下次启动不恢复，登记里记为“已中断”。
- `"session"`：应用在该环境新开一个终端会话运行脚本，会话标题取贡献的 `title`；标准输入输出就是终端本身，请求 JSON 写入临时文件，路径放在环境变量 `ZT_REQUEST`，脚本结束后文件删除。用户可 Ctrl-C；脚本结束后会话保留并标明退出码。

`panel.load`、`info`、`runtime.*`、`task.run` 不受 `run` 字段影响，仍按下面的超时表运行；它们的标准输出同样是 JSON Lines，事件行可以出现在任何 `kind` 的调用里（例如 `panel.load` 的 `{"status": "…"}` 显示“正在测量”这类中间状态）。

### 请求

标准输入是一个 JSON 对象，应用写完后关闭；`session` 运行改为写入 `ZT_REQUEST` 指向的临时文件：

```json
{
  "protocol": 2,
  "kind": "panel.submit",
  "locale": "zh-CN",
  "environment": {"id": 7, "os": {"id": "ubuntu", "idLike": ["debian"], "versionId": "26.04"}, "runtime": "proot", "root": true},
  "values": {"mirror": "tuna"},
  "terminal": {"colorScheme": {"foreground": "#C9D1D9", "background": "#0D1117", "cursor": "#58A6FF", "ansi": ["#484F58", "#FF7B72", "#3FB950", "#D29922", "#58A6FF", "#BC8CFF", "#39C5CF", "#B1BAC4", "#6E7681", "#FFA198", "#56D364", "#E3B341", "#79C0FF", "#D2A8FF", "#56D4DD", "#F0F6FC"]}, "extraKeys": [["ESC", "TAB", "CTRL", "ALT"], ["-", "/", "HOME", "UP"]], "fontSize": 13},
  "session": {"title": "bash", "environmentId": 7}
}
```

- `protocol`：协议版本，当前为 `2`。
- `kind`：调用种类，取值 `action`、`panel.load`、`panel.submit`、`info`、`runtime.create`、`runtime.start`、`runtime.stop`、`runtime.status`、`task.run`、`service.start`、`service.stop`、`ui.load`、`ui.event`、`data.load`、`mcp.call`、`hook.environment.created`、`hook.environment.beforeStart`、`hook.environment.started`、`hook.environment.beforeStop`、`hook.session.opened`、`terminalStatus`、`call`。
- `locale`：应用当前界面语言的 BCP 47 标签（如 `zh-CN`、`en`、`fr`）。脚本自己给出的文字（`error`、`message`、`text`、事件里的 `status`、动态选项的 `label`）是纯字符串，由脚本按 `locale` 选语言。
- `environment`：脚本运行在哪个环境里。`id` 是应用记录的环境编号；`os` 是环境 `/etc/os-release` 的身份——`id` 为 `ID`（小写，读不到时为空串），`idLike` 为 `ID_LIKE` 词列表，`versionId` 为 `VERSION_ID`（没有时为 null）；Termux 环境的 `os.id` 固定为 `termux`。`runtime` 是脚本经由的运行时，取值 `proot`、`chroot`、`chroot-ng`、`termux`、`plugin`；`root` 表示脚本以 root 身份运行（PRoot 与 chroot-ng 的模拟 root、chroot、插件运行时为 true，Termux 为 false）。
- `values`：调用带的参数对象。面板提交时是用户填的表单值，终端操作可带参数，后台任务可带输入，`ui.*`、`mcp.call`、`call` 见下文；不需要时是空对象。值可以是字符串、数字、布尔、null、对象和数组。
- `terminal`：触发调用时的终端设置；没有终端上下文的调用（环境页、插件详情、后台任务）为 null。`colorScheme` 是当前配色的完整数据，格式同 `colorSchemes` 数据文件（颜色为 `#RRGGBB` 或 `#AARRGGBB`）；`extraKeys` 是当前扩展按键布局，格式同 `extraKeys` 数据文件的行数组；`fontSize` 是字号（sp）；`cursorBlink`（布尔）、`scrollbackLines`（整数，回看行数）、`bellVibrate`（布尔，响铃震动）在可用时一并带出。终端操作用它导出 `~/.termux` 配置或在其基础上修改。
- `session`：触发调用的终端会话；环境操作、插件页等没有会话的调用为 null。`title` 是会话标题（没有时为 null），`environmentId` 是会话所属环境的编号。

脚本按 `kind` 分支处理；同一份脚本可能收到多种 `kind`（例如面板的 `script` 同时应答 `panel.load` 与 `panel.submit`）。

为了让 POSIX sh 脚本不解析 JSON，应用同时设置环境变量：`ZT_PROTOCOL=2`、`ZT_KIND`、`ZT_LOCALE`、`ZT_ENV_ID`、`ZT_OS_ID`、`ZT_OS_ID_LIKE`（空格分隔）、`ZT_OS_VERSION_ID`、`ZT_RUNTIME`、`ZT_ROOT`（`1`/`0`）、`ZT_TERMINAL_FONT_SIZE`（无终端上下文时为空串）、`ZT_SESSION`（`1`/`0`）、`ZT_SESSION_TITLE`（无会话或无标题时为空串）、`ZT_SESSION_ENV_ID`（无会话时为空串）；`values` 里顶层的字符串、数字、布尔值各设 `ZT_VALUE_<键>`（键只允许字母、数字、`_`，含 `-` 的键不设变量）。配色与按键布局是结构化数据，只在请求 JSON 的 `terminal` 里。

### 回应与事件

标准输出是 JSON Lines：每行一个 JSON 对象。含 `ok` 字段的那一行是最终回应，必须是最后一行；其余行是事件：

```json
{"progress": 0.4}
{"progress": null}
{"status": "正在刷新软件包索引"}
{"open": "https://example.com/report"}
{"ui": {"values": {"title": "新标题"}, "message": "已更新"}}
```

- `{"progress": 0.4}`：0 到 1 的进度；`{"progress": null}` 表示不确定进度。
- `{"status": "…"}`：一句状态，替换上一句。
- `{"open": "…"}`：一个可打开的地址，最新一个生效；最终回应里也可带 `open`（见下）。
- `{"ui": {…}}`：插件页更新，字段与 `ui.*` 回应相同（见下文“界面调用”）。页面打开期间常驻脚本持续输出它；格式不对的行被忽略，不使调用失败。

事件行可以出现在任何 `kind` 的调用里；应答之后再输出任何行都算输出无效。例外是常驻调用：`runtime.start`、`service.start` 与 `ui.*` 的常驻形态——它们的应答是第一个含 `ok` 的 JSON 行，应答之后脚本继续运行，之后的行只按事件处理；页面或服务关闭时应用结束进程。

最终回应是一个 JSON 对象：

```json
{"ok": true, "text": "当前镜像：mirrors.tuna.tsinghua.edu.cn"}
```

- `ok`：布尔，必填。`false` 表示脚本自己判定这次调用失败。
- `error`：字符串，`ok` 为 `false` 时给人看的一句话，界面直接显示。
- `text`：字符串，`info` 调用的内容。
- `message`：字符串，附加说明；终端操作可用它报告完成情况。
- `values`：对象，`panel.load` 与 `ui.*` 返回的表单或组件当前值。
- `items`：数组，列表面板的条目；条目可带 `"selected": true` 表示当前值。
- `options`：对象，`panel.load` 返回的选择字段选项，键是字段 `key`，值是 `[{"value", "label"}]`（`label` 为纯字符串），替换结构文件里该字段的 `options`。
- `command`：字符串，`runtime.start` 与 `runtime.status` 回应可带；之后在该环境新打开的会话运行这条命令。
- `state`：字符串，`runtime.status` 回应的运行时状态词；应用识别 `running`、`stopped`、`failed`。
- `open`：字符串，最终回应可带；界面请用户确认后用系统方式打开（`https`、`vnc` 等任意 scheme；`intent:`、`file:`、`content:` 拒绝）。
- `checked`：布尔，`info` 回应可带；终端操作开关菜单项据此显示开关状态，`action` 调用负责切换。
- `apply`：对象，请求修改终端设置，字段见下文“终端设置修改”。任何回应可带；应用先向用户展示改动，确认后才写入。
- `environment`：对象，请求修改脚本运行的环境，字段见下文“环境修改”。任何回应可带；只有声明 `modify-environment` 能力且作用于该环境的插件能用，否则整个回应按无效处理并记日志。
- `page`：字符串，`ui.*` 回应可带；本插件另一页的 id，页面改显那一页。
- `close`：布尔，`ui.*` 回应可带；为 `true` 时应用在回应后关闭页面。
- `content`：`mcp.call` 回应的工具结果：字符串为文本，数组或对象为结构化结果。
- `data`：`data.load` 回应的数据文件内容，必须是数组或对象，格式与该贡献的数据文件相同。

`ok` 之外的字段按需要选用；值为 `null` 等同于没有；字段类型不对整个回应无效。除 JSON Lines 的行外不要在标准输出打印任何内容：日志、调试信息一律写标准错误，否则输出解析失败。`service.start`、`runtime.start` 与 `ui.*` 的常驻形态一样是常驻调用：应答是第一个含 `ok` 的 JSON 行，应答之后脚本继续运行，之后的行只按事件处理，见“服务”与“界面调用”两节。

### 各调用的超时与输出上限

| `kind` | 超时 |
| --- | --- |
| `info` | 10 秒 |
| `panel.load`、`ui.load`、`data.load` | 30 秒 |
| `action`、`panel.submit` 等用户触发的贡献 | 无上限：background 靠用户取消，session 由用户结束 |
| `ui.event`、`mcp.call`、`runtime.*`、`task.run` | 由调用方决定，没有默认值 |
| `service.start` | 应答期限 2 分钟，进程随后常驻 |
| `service.stop` | 30 秒 |

标准输出上限 256 KB，超出即终止；`service.start` 常驻期间的事件行不计入此上限（单行仍受约束）。标准错误只保留最后 64 KB。超时或超限都会终止进程并按失败处理。

### 失败时界面显示什么

- 回应里有非空的 `error`：显示它。
- 否则界面按失败种类显示自己的文案（用户界面语言），脚本的标准错误不进界面。失败种类有：超时、输出超限、退出码非 0、标准输出不是合法 JSON、回应缺 `ok`；常驻调用（`runtime.start`、`service.start`）里进程应答后退出，算“提前退出”，不算 JSON 无效。background 运行另有“已取消”（用户取消）与“已中断”（应用进程被杀死）两种终态，都不是失败。
- 标准错误只保留最后 64 KB 并写入应用日志（logcat，标签 `PluginRuntime`），连同失败种类、退出码一起，用于排错。
- 退出码非 0 一律算调用失败，即使脚本输出了合法 JSON：回应仍会被读取，`error` 优先用于显示。正常结束请以退出码 0 加 `{"ok": ...}` 收尾。

### 终端设置修改（`apply`）

任何回应都可带 `apply` 对象，请求修改终端设置。它的字段都可省略，给了才改：

- `colorScheme`：对象，完整配色数据，格式同 `colorSchemes` 数据文件（`foreground`、`background`、可选 `cursor`、16 色 `ansi`，颜色为 `#RRGGBB` 或 `#AARRGGBB`）。
- `extraKeys`：对象 `{"rows": [[…]]}` 或行数组，格式同 `extraKeys` 数据文件。
- `fontSize`：整数，字号（sp），只接受 8 到 28。

协议只解析与校验：字段类型不对、配色或布局不合数据文件格式、字号越界，整个回应按无效处理。校验通过后应用把改动展示给用户，确认后才写入；取消则什么都不改。请求读当前设置用请求里的 `terminal`，与这里互为读写两面。

```sh
#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null   # 请求 JSON；本例不需要内容
zt_ok_ex "\"apply\":$(zt_apply fontSize=16),\"message\":$(zt_json_string 'done')"
```

### 环境修改（`environment`）

任何回应都可带 `environment` 对象，请求修改脚本运行的环境。可改的项：

- `name`：字符串，新显示名；空串表示清除自定义名。
- `profile`：字符串，改用一份现有配置方案的 id。
- `newProfile`：对象，新建一份配置方案并切换过去；字段是配置方案存储的 JSON 形状（`sharedStorage`、`binds`、`dns`、`fakeRoot`、`isolate`、`memoryLimitMb`、`cpuLimitPercent`、`hostname`、`readOnlyRoot`，均可省略）。与 `profile` 不能同时出现。
- `loginShell`：字符串，新会话的登录 Shell，guest 内的绝对路径。

运行方式、删除、导出不开放。只有声明了 `modify-environment` 能力、且插件作用于该环境（启用且 `environments`/`requires` 允许）时应用才接受；否则整个回应按无效处理并在日志里记录原因。同样先向用户展示改动，确认后才写入：确认对话框逐项列出要改的名称、配置方案、登录 Shell，每项写明改前与改后；取消则什么都不改。配置方案必须属于该环境的运行方式，登录 Shell 必须是该运行方式提供的；否则整个回应按无效处理。终端操作、环境操作、面板、页面、追加按键等所有拿到回应的入口走同一个确认。

```sh
#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
# 需要 modify-environment 能力；应用会先请用户确认
zt_ok_ex "\"environment\":$(zt_environment name='我的 Debian'),\"message\":$(zt_json_string 'renamed')"
```

### 界面调用（`ui.load` / `ui.event`）

插件页由应用按清单里的页面模型绘制；脚本负责取值与响应操作。`ui.load` 在页面打开时调用，`values` 带页面上下文；`ui.event` 在用户执行 `submit` 操作时调用，`values` 为 `{"component": "<组件 id>", "event": "submit", "values": {…当前各输入组件的值…}}`：`component` 是触发的组件（按钮行、操作行或列表）的 id；`event` 目前只有 `submit`；`values` 含文本、数字、开关、单选、多选、滑块的当前值，数字框为空时为 `null`；从列表行触发时另带 `"item": "<行 id>"`。两者的回应字段相同：

- `values`：对象，组件新值，键是组件 id。
- `items`：数组，列表的新行，整体替换现有的行（格式同 `ui.load`）。
- `options`：对象，单选与多选的新选项，键是组件 id，整体替换该组件的选项。
- `page`：字符串，改显本插件另一页。
- `close`：布尔，为 `true` 时回应后关闭页面。
- `apply` / `environment`：同上两节的修改请求。
- `message`：字符串，附加说明。

页面打开期间脚本可以保持运行（常驻形态，同 `service.start`）：应答是第一个含 `ok` 的 JSON 行，之后脚本继续输出 `{"ui": {…}}` 更新行推送页面变化，字段与回应相同；格式不对的行被忽略。页面关闭时应用结束进程。`ui.event` 是一次性调用，应答后进程退出。

```sh
#!/bin/sh
. "$ZT_PLUGIN_LIB"
request=$(cat)
case "$request" in
  *'"kind":"ui.load"'*)
    zt_ok_ex '"values":{"title":"Hello"}'
    ;;
  *'"kind":"ui.event"'*)
    zt_ui_update values='{"title":"Hi"}' message='updated'
    ;;
esac
```

### 动态数据与 MCP（`data.load` / `mcp.call`）

- `data.load`：动态 `colorSchemes` / `extraKeys` 贡献取数据。`values` 带贡献上下文；回应的 `data` 是数据文件内容（数组或对象，格式同该数据文件）。应用按环境缓存结果，插件版本或环境变化时重新调用。
- `mcp.call`：回答一条 MCP 工具调用，`values` 是工具的输入对象；回应的 `content` 是工具结果——字符串为文本，数组或对象为结构化结果。
- 开关菜单项：`info` 调用回 `{"ok":true,"checked":<布尔>}` 报告当前状态，`action` 调用负责切换。

```sh
#!/bin/sh
. "$ZT_PLUGIN_LIB"
request=$(cat)
case "$request" in
  *'"kind":"data.load"'*)
    zt_data '{"foreground":"#C9D1D9","background":"#0D1117","ansi":["#484F58","#FF7B72","#3FB950","#D29922","#58A6FF","#BC8CFF","#39C5CF","#B1BAC4","#6E7681","#FFA198","#56D364","#E3B341","#79C0FF","#D2A8FF","#56D4DD","#F0F6FC"]}'
    ;;
  *'"kind":"mcp.call"'*)
    zt_content "$(zt_json_string 'tool result text')"
    ;;
esac
```

### 环境变量与目录

脚本运行在环境内部，插件文件和数据目录以绑定的方式出现在固定位置：

| 变量 | 含义 |
| --- | --- |
| `ZT_PLUGIN_DIR` | 插件包文件的挂载点，规则见下 |
| `ZT_PLUGIN_DATA` | 插件可写的数据目录，卸载时随插件删除 |
| `ZT_PLUGIN_ID` | 插件标识 |
| `ZT_PLUGIN_LIB` | `zt.sh` 助手库的挂载点，见“脚本助手库” |
| `ZT_PROTOCOL` | 脚本协议版本，当前为 `2` |
| `ZT_KIND` | 调用种类，与请求 JSON 的 `kind` 相同 |
| `ZT_LOCALE` | 应用界面语言标签（BCP 47） |
| `ZT_ENV_ID` | 环境编号，与请求 JSON 的 `environment.id` 相同 |
| `ZT_OS_ID` | os-release `ID`（小写），读不到为空串；Termux 环境为 `termux` |
| `ZT_OS_ID_LIKE` | `ID_LIKE` 各词以空格分隔，读不到为空串 |
| `ZT_OS_VERSION_ID` | `VERSION_ID`，没有时为空串 |
| `ZT_RUNTIME` | 运行时名：`proot`、`chroot`、`chroot-ng`、`termux`、`plugin` |
| `ZT_ROOT` | `1` 表示以 root 身份运行，`0` 表示不是 |
| `ZT_TERMINAL_FONT_SIZE` | 终端字号（sp）；没有终端上下文时为空串 |
| `ZT_SESSION` | `1` 表示调用由终端会话触发，`0` 表示不是 |
| `ZT_SESSION_TITLE` | 触发会话的标题；没有会话或会话没有标题时为空串 |
| `ZT_SESSION_ENV_ID` | 触发会话所属环境的编号；没有会话时为空串 |
| `ZT_VALUE_<键>` | `values` 里标量值（字符串、数字、布尔）的副本，键名限 `[A-Za-z0-9_]+`；对象与数组不导出 |
| `ZT_REQUEST` | 仅 `run: "session"`：请求 JSON 所在的临时文件路径，会话结束后删除 |

`ZT_PLUGIN_DIR` 在 rootfs 环境（Debian、Ubuntu 等）里是 `/opt/zerotermux/plugins/<插件标识>`，在 Termux 环境里是 `/data/data/com.termux/files/apps/dev.zerotermux/plugins/<插件标识>`；`ZT_PLUGIN_DATA` 对应 `/var/lib/zerotermux/plugins/<插件标识>` 与 `/data/data/com.termux/files/apps/dev.zerotermux/data/<插件标识>`。Termux 环境里应用的挂载点都在 `apps/dev.zerotermux/` 下（`plugins/`、`data/`、`lib/` 三个子目录，在环境目录的 `files/apps/` 里），不在 `$PREFIX` 里，官方的 `termux-restore` 清空 `usr` 时不受影响。脚本不要写死这些路径，用 `ZT_PLUGIN_*` 变量。

`ZT_PLUGIN_DIR` 是插件包文件的挂载点，按只读对待：chroot-ng 与 chroot 下它是真只读挂载；PRoot 没有只读绑定，环境默认的假根会让权限检查按 root 通过，安装时去掉的写权限位无法阻止写入，文件改动在下次启动被完整性核对发现，插件随即停用。需要持久化的数据写 `ZT_PLUGIN_DATA`，它对插件可写，卸载插件时随插件一起删除。插件包升级后 `ZT_PLUGIN_DIR` 的内容就是新版本，数据目录保持不变。

`ZT_PLUGIN_LIB` 指向应用附带的脚本助手库 `zt.sh`：rootfs 环境（Debian、Ubuntu 等）里是 `/opt/zerotermux/lib/zt.sh`，Termux 环境里是 `/data/data/com.termux/files/apps/dev.zerotermux/lib/zt.sh`（只对插件脚本设置，交互会话没有这个变量）。它随每个环境的会话与插件脚本一起绑定，脚本开头 `. "$ZT_PLUGIN_LIB"` 引入后可用下面的助手函数。

Termux 环境不更换根目录，`ZT_PLUGIN_DIR` 只是普通目录：插件脚本与应用同一用户，能读写应用的全部数据，包括其他插件、设置，以及完整性校验记录本身；不同步改掉记录的文件改动会在下次启动被发现并停用插件。

### 脚本助手

`zt.sh` 只用 POSIX sh 与 busybox 也有的命令，应用把它绑定进每个环境，路径在 `ZT_PLUGIN_LIB`。每个脚本开头引入一次：

```sh
. "$ZT_PLUGIN_LIB"
```

| 函数 | 作用 |
| --- | --- |
| `zt_json_string <文本>` | 打印 `<文本>` 的 JSON 字符串字面量（含引号），引号、反斜杠、控制字符与非 ASCII 都正确转义 |
| `zt_progress <0 到 1 的数或 null>` | 打印一行 `{"progress":<值>}` 进度事件；参数不是 0 到 1 的数或 `null` 时返回 1 且不输出 |
| `zt_status <文本>` | 打印一行 `{"status":"<文本>"}` 状态事件，替换上一句状态 |
| `zt_ok [message]` | 打印最终回应 `{"ok":true}`，带 message 时附 `"message"` |
| `zt_fail <error>` | 打印最终回应 `{"ok":false,"error":"<error>"}` |
| `zt_text <text>` | 打印 info 回应 `{"ok":true,"text":"<text>"}` |
| `zt_open <uri>` | 有宿主通道时请求应用打开地址（需 `open` 能力），无宿主通道时打印 `{"open":"<uri>"}` 事件行 |
| `zt_notify <title> <body> [id]` | 经宿主通道发送“插件”渠道通知（需 `notify` 能力），同 `id` 替换；应用的通知被关闭时调用失败；插件详情页常驻说明通知已关闭，本次运行中有 `zt_notify` 因此失败时，该次运行的结果对话框也会说明，并给出前往系统设置的入口（应用不在安装时请求通知权限） |
| `zt_clipboard_get` / `zt_clipboard_set <text>` | 经宿主通道读写纯文本剪贴板（需 `clipboard` 能力） |
| `zt_share <text\|path> [title]` | 经宿主通道分享文本或 `$ZT_PLUGIN_DATA` 下的文件（需 `share` 能力） |
| `zt_pick_file` | 经宿主通道弹出系统文件选择器并复制到 `$ZT_PLUGIN_DATA`，打印环境内路径（需 `pick-file` 能力） |
| `zt_save_file <path> [name] [mime]` | 经宿主通道弹出系统“保存到”选择器写出 `$ZT_PLUGIN_DATA` 下的文件（需 `save-file` 能力） |
| `zt_vibrate <ms>` | 经宿主通道振动指定毫秒数（1–60000，需 `vibrate` 能力） |
| `zt_secret <name>` | 经宿主通道读取本插件已保存的密钥并打印到标准输出 |
| `zt_call <plugin> <operation> [args_json]` | 经宿主通道调用已声明依赖的插件所导出的公开操作 |
| `zt_pick <locale=文本>…` | 按 `ZT_LOCALE` 打印第一条匹配的文本，依次尝试完整标签、语言部分、`en`；都不匹配返回 1 |
| `zt_apply <键=值>…` | 打印 `apply` 对象：`colorScheme=`/`extraKeys=` 收数据文件 JSON 文本，`fontSize=` 收 8 到 28 的整数；只输出给出的部分 |
| `zt_environment <键=值>…` | 打印 `environment` 对象：`name=`/`profile=`/`loginShell=` 收纯文本，`newProfile=` 收配置方案 JSON；只输出给出的部分 |
| `zt_ui_update <键=值>…` | 打印一行 `{"ui":{…}}` 页面更新事件：`values=`/`apply=`/`environment=` 收 JSON，`page=`/`message=` 收纯文本，`close` 输出 `true`（`close=false` 输出 `false`） |
| `zt_ok_ex <成员>` | 打印 `{"ok":true,<成员>}` 回应；`<成员>` 是原始 JSON 对象内容，如 `'"values":{},"apply":{}'`，空参数等同 `zt_ok` |
| `zt_fail_ex <成员>` | 打印 `{"ok":false,<成员>}` 回应，同 `zt_ok_ex` 的规则 |
| `zt_data <json>` | 打印 `{"ok":true,"data":<json>}`，`data.load` 的回应 |
| `zt_content <json>` | 打印 `{"ok":true,"content":<json>}`，`mcp.call` 的回应；文本结果用 `zt_json_string` 包一层 |
| `zt_checked <true\|false>` | 打印 `{"ok":true,"checked":<布尔>}`，开关菜单项的 `info` 回应 |

进度、状态、打开与 `ui` 更新是事件行，可以出现在最终回应之前的任意位置（常驻调用里应答之后也可以）；`zt_ok`、`zt_fail`、`zt_text` 及 `*_ex`、`zt_data`、`zt_content`、`zt_checked` 各输出一行完整回应。`zt_pick` 的每个参数形如 `zh-CN=简体中文`：`=` 左边是 BCP 47 语言标签，右边是文本，文本本身可含 `=` 与空格。`zt_apply`、`zt_environment`、`zt_ui_update` 的参数同为 `键=值`：总是字符串的成员收纯文本（内部转义），总是数字的收整数，JSON 成员收脚本已生成的 JSON 文本——助手检查成员形状，不检查 JSON 文本本身，写坏了整个回应无效。

### shell 示例

环境信息行 `scripts/mirror.sh`，显示当前配置的软件源：

```sh
#!/bin/sh
# 标准输入是请求 JSON；这里只处理 kind == "info"。
# 下面用字符串匹配取 kind 只为演示协议；正式插件应改用 jq 或 python3 解析。
request=$(cat)

case "$request" in
  *'"kind":"info"'*|*'"kind": "info"'*) ;;
  *) printf '%s\n' '{"ok":false,"error":"unsupported call"}'; exit 0 ;;
esac

# 取 Debian 系发行版配置里的第一个镜像地址（deb 行或 deb822 的 URIs 行）
mirror=$(awk '
  /^deb[ \t]/ { for (i = 2; i <= NF; i++) if ($i ~ /^[a-z]+:/) { print $i; exit } }
  /^URIs:/ { gsub(/,$/, "", $2); print $2; exit }
' /etc/apt/sources.list /etc/apt/sources.list.d/* 2>/dev/null)

if [ -n "$mirror" ]; then
  printf '{"ok":true,"text":"%s"}\n' "$mirror"
else
  printf '%s\n' '{"ok":false,"error":"no debian mirror configured"}'
fi
```

要点：请求先 `cat` 读完；回应是一个 `printf` 出去的 JSON 对象；取不到内容时回 `ok:false` 并补充面向用户的错误说明，而不是让脚本崩溃。

解析 JSON 不必自己拼字符串：环境里有 `python3`、`jq` 等工具时优先用它们读请求、写回应。注意脚本以 `sh` 启动，写 Python 要配一个 shell 启动器：

`scripts/mirrors.sh`：

```sh
#!/bin/sh
exec python3 "$ZT_PLUGIN_DIR/scripts/mirrors.py"
```

`scripts/mirrors.py`（应答 `panel.load` 与 `panel.submit`）：

```python
#!/usr/bin/env python3
import json
import sys

request = json.load(sys.stdin)
kind = request.get("kind")

if kind == "panel.load":
    # values 是表单当前值；items 是列表面板的条目
    print(json.dumps({
        "ok": True,
        "values": {"mirror": "https://mirrors.tuna.tsinghua.edu.cn"},
        "items": [{"id": "tuna", "name": "TUNA"}, {"id": "aliyun", "name": "Aliyun"}],
    }))
elif kind == "panel.submit":
    chosen = request.get("values", {}).get("mirror")
    # 这里写实际的切换逻辑；失败时 ok:false 附面向用户的错误说明
    print(json.dumps({"ok": True, "message": "switched to " + str(chosen)}))
else:
    print(json.dumps({"ok": False, "error": "unsupported call"}))
```

`exec` 让 Python 进程直接继承标准输入输出，协议不变。用 Python 或其他解释器前确认目标环境装了它（例如 Debian、Ubuntu 用 apt 安装，Termux 用 pkg 安装）。

## 在本机测试

### 打包

把插件目录用 zip 工具打包，`plugin.json` 放在压缩包根目录。不要带 `./` 前缀的条目名，不要用符号链接。包里只放运行需要的文件。

### 检查清单

`plugin.json` 的规则如上一节；本地可以先用任意 JSON 工具确认语法，再对照字段表检查必填项、取值和路径。应用会把清单里的每一处问题都检查出来：界面给出拒绝原因，完整清单在 logcat（标签 `PluginStore`）里。除了清单，配色、按键布局与面板结构文件也在安装（含更新）时按各自格式检查：任何一个不合格都拒绝安装，拒绝原因指出是哪个文件、哪一类数据；对已经安装的插件，损坏的数据文件只在运行时丢弃对应贡献。

### 试运行脚本

脚本协议只是标准输入输出上的 JSON，在任何有 `sh` 的机器上都能手动试，不需要 Android：

```sh
printf '%s' '{"protocol":2,"kind":"info","locale":"en","environment":{"id":0,"os":{"id":"debian","idLike":[],"versionId":"12"},"runtime":"proot","root":true},"values":{}}' \
  | ZT_PROTOCOL=2 ZT_KIND=info ZT_LOCALE=en ZT_ENV_ID=0 ZT_OS_ID=debian ZT_OS_ID_LIKE= \
    ZT_OS_VERSION_ID=12 ZT_RUNTIME=proot ZT_ROOT=1 \
    ZT_PLUGIN_DIR=$PWD ZT_PLUGIN_DATA=/tmp/zt-plugin-data ZT_PLUGIN_ID=dev.example.mirror \
  /bin/sh scripts/mirror.sh
```

把 `ZT_PLUGIN_DIR` 指到插件目录、`ZT_PLUGIN_DATA` 指到一个可写目录即可；在真实环境里这两个变量由应用按上表设置。

### 安装到开发版应用中试用

插件页顶栏的“添加插件”打开“从文件安装”卡片，点开后用系统文件选择器选择 `.ztplugin` 文件。校验通过的包装到 `<插件 id>/<版本>/`，详情页随即打开；清单或包本身有问题时会弹出对应的拒绝原因。

插件页同时列出下载站清单收录的插件：官方与社区条目带标签，社区条目写出分享者与安装量。安装和更新先经共享下载器取回并校验 `.ztplugin`（进度可见、可取消，失败按原因说明），校验通过的文件再走与“从文件安装”相同的确认页，选择作用的环境后才真正安装。清单条目的 `runtimes` 限定能安装到哪些运行后端；已安装的旧版本显示“可更新”，更新走同一流程，确认页先列出新版本新增的扩展点与执行能力。

装好之后：

- 详情页可以启用或停用插件、选择它作用的环境、卸载，以及在有旧版本时回退版本。
- `colorSchemes` 和 `extraKeys` 贡献出现在“设置 → 终端”的配色方案和扩展按键选项里，选中后对所有终端立即生效。
- `terminalActions` 出现在终端页“更多”菜单里；带面板的条目以底部面板打开，脚本结果以对话框显示。
- `environmentActions` 出现在环境详情页的“插件”分组里；`settings` 指向的面板出现在插件详情页的“设置”入口，用该插件适用且最近使用过的环境打开。
- `infoRows` 出现在环境详情页，打开页面时运行脚本取结果。
- `runtimes` 贡献的运行方式出现在创建环境页；插件停用或卸载后其环境显示运行时不可用。
- `backgroundTasks` 出现在插件详情页：每个任务的计划、上次运行时间与结果，以及逐个停止的开关。
- `shortcuts` 出现在插件详情页的“快捷入口”一节：每个入口在每个适用环境里各一项，可在首页显示（首页“插件入口”组，点开直接执行）或添加到桌面；插件停用或环境不再适用时，首页那一行变暗并写明原因。`onBoot` 在同一节里每个脚本、每个环境各一个“开机运行”开关，插件声明了 `background` 才出现。
- `secrets` 出现在插件详情页的“密钥”一节：每项写是否已保存，点开填写或清除。
- 面板由 `terminalActions`、`environmentActions` 或 `settings` 打开，表单和列表都用应用自带组件绘制。

脚本只在真实文件已就位、且运行方式支持脚本宿主（Termux、PRoot、chroot-ng、chroot，以及插件提供的运行方式：它们的会话和脚本经同一 PRoot 启动）的环境里运行；示例环境和 SSH 会话不执行插件脚本。排查脚本问题时，先按上一节手动执行一遍协议测试，再看界面里显示的失败原因（超时、输出过多、退出码、应答无法解析各有对应提示）。

## schema 3 与程序运行时

schema 3 是插件的新格式。它允许插件常驻一个程序，参与应用的若干区域（拦截点），并用协议 3 与应用通信。schema 2 的插件不需要任何改动；本节不改变前面各节的规则，只补充新格式。

### 与 schema 2 的关系

schema 2 冻结，永久支持（见“schema 2 已冻结”）。schema 3 继承 schema 2 的全部字段、必填规则、校验方式和错误报告，只在下面几处不同：

- 新增顶层键 `intercepts`，`contributes` 里新增 `program` 与 `settingsEntries`。
- 多数脚本项可以写 `"program": true`，改由常驻程序处理，代替 `script`。
- `hooks` 不再接受，改用 `intercepts`。schema 2 插件的 `hooks` 仍按原规则运行。
- 清单任何一层出现本版本不认识的键，整份清单被拒绝，错误中写明路径（`UnknownKey`）。schema 2 忽略未知键；schema 3 不忽略，避免旧版应用静默缺少功能。
- 能力词多出五个（见“能力”一节）。
- 页面文件与面板结构文件的组件、事件和校验规则与 schema 2 相同。

同一插件 id 的不同版本可以分别是 schema 2 与 schema 3。从 schema 2 更新到 schema 3 时，安装页把新版本用到的全部区域与行为列为新增项，因为插件换了一套模型，用户应当重新确认；不同意则留在旧版本。回退到 schema 2 的旧版本时，schema 3 的声明、程序和推送的界面数据一并清除；数据目录、密钥、首页入口、开机设置和作用环境选择保留。

### 清单新增的键

`minAppVersion` 不得低于第一个支持 schema 3 的应用版本，否则报 `MinAppVersionTooLow`。旧版应用读到 schema 3 的清单时显示“需要更新应用”，不报错。

`intercepts` 是对象数组，每项声明插件在一个区域里最多会做什么：

| 字段 | 必填 | 规则 |
| --- | --- | --- |
| `region` | 是 | `名称@主版本`，例如 `session.open@1`。区域与主版本必须是本版应用提供的。 |
| `may` | 是 | 非空、无重复，取 `observe`、`modify-args`、`modify-result`、`cancel`、`replace` 中的值，且区域提供该行为。 |
| `order` | 否 | `early`、`normal`、`late` 之一，缺省 `normal`。 |
| `experimental` | 否 | 试验区域或试验行为必须为 `true`。对稳定区域写 `true` 不报错，也不改变什么。 |
| `script` | 否 | 包内路径。由一次性脚本处理，只能用于阻塞型与通知型区域。 |
| `phases` | 有 `script` 且没有 `engine` 时必填 | `before`、`after` 的非空子集。`may` 含 `modify-args`、`cancel` 或 `replace` 时必须含 `before`；含 `modify-result` 时必须含 `after`；通知型区域只能是 `["after"]`。 |
| `engine` | 否 | 只能是 `js`：`script` 由应用内的 JavaScript 引擎运行，只能用于流式区域，见“JS 拦截”。 |

同一区域在 `intercepts` 里只能出现一次。没有 `script` 的项由程序处理，或是界面区域的静态键；两者都不满足时报 `NoHandler`。流式区域（`session.output@1`、`session.input@1`）由程序或写了 `engine` 的项参与。

`contributes.program` 是插件的常驻程序，一个插件最多一个：

```json
"program": {"script": "bin/main.sh", "activation": ["environment.started", "region:session.open@1"]}
```

`activation` 最多 16 项，每项是 `environment.started`，或 `region:<区域>`（该区域必须已在 `intercepts` 中声明，且该项没有 `script`）。两种写法的含义见“程序的生命周期”。

`contributes.settingsEntries` 在设置页最后一组中为插件添加行。每项的 `kind` 取 `page`（打开本插件的页面或面板，需要 `page` 字段）、`toggle`（开关）或 `action`（运行操作），最多 16 项。使用它需要在 `intercepts` 中声明 `settings.entries@1`，且 `may` 含 `modify-result`。

规则：

- 同一项中 `script` 与 `program: true` 必须恰好给一个；`program: true` 需要清单有 `contributes.program`，且不能与 `run: "session"` 同用。
- `runtimes`、`backgroundTasks`、`services`、`onBoot`、`terminalStatus` 只能是脚本，因为它们表示进程的寿命，由常驻程序代替没有意义。
- `exports` 的每项可以写 `"program": true`。`inputSchema` 与 `outputSchema` 是 JSON Schema，应用原样保留，不做校验；SDK 与宿主模拟器用它生成类型和做检查。

一个最小的 schema 3 清单（取自 SDK 的 hello 示例）：

```json
{
  "schema": 3,
  "id": "dev.example.hello-python",
  "version": "1.0.0",
  "minAppVersion": 6,
  "name": {"en": "Hello (python SDK)"},
  "summary": {"en": "Smallest protocol 3 example: a counter action and two interceptions."},
  "developer": "Example",
  "license": "Apache-2.0",
  "source": "https://github.com/ixcmstudio/ZeroTermux-Plugin",
  "capabilities": ["storage"],
  "intercepts": [
    {"region": "session.open@1", "may": ["observe", "modify-args"]},
    {"region": "environment.start@1", "may": ["modify-args", "modify-result"], "script": "once.py", "phases": ["before", "after"]}
  ],
  "contributes": {
    "program": {"script": "main.py"},
    "terminalActions": [{"id": "count", "title": {"en": "Count"}, "program": true}]
  }
}
```

### 能力

schema 3 新增五个能力词，只在 schema 3 中有效。安装和更新页按现有方式列出它们：

| 词 | 用途 | 敏感度 |
| --- | --- | --- |
| `read-environments` | 读取本插件适用环境的名称、系统与运行状态，对应 `environment/get`、`environment/list` 与 `environment.state` 事件 | 普通 |
| `read-sessions` | 读取终端会话列表与标题，对应 `session/get`、`session/list` 与 `session.list` 事件 | 敏感，会话标题可能含路径与主机名 |
| `storage` | 在应用内保存少量数据，对应 `storage/*` | 普通 |
| `secrets` | 读取你为插件保存的密钥，对应 `secret/get`，只能读本插件声明的密钥 | 普通 |
| `plugin-calls` | 调用依赖的插件提供的操作，对应 `plugin/call` | 普通 |

已有的执行能力与宿主能力保持原名原义。`background` 同时是程序在应用退到后台后继续运行的前提。

### 协议 3 的传输与消息

每个 schema 3 进程（常驻程序、一次性脚本、会话脚本）都说协议 3：标准输入输出上的 JSON-RPC 2.0，每条消息独占一行，以换行结束，编码为 UTF-8 且无 BOM。

- 宿主用环境变量 `ZT_MODE` 告诉进程模式：`program`（常驻程序）、`once`（一次性脚本，每次调用启动一个进程）、`session`（会话脚本，标准输入输出就是终端，宿主 API 走一对 FIFO，即 `ZT_RPC_OUT` 与 `ZT_RPC_IN`）。`once` 与 `session` 另有 `ZT_METHOD`，给出本次调用的方法名，shell 脚本可以先据此分支。`ZT_PROTOCOL` 为 `3`。
- 一行最多 1 MiB（不含换行）。嵌套不超过 100 层。整数限于正负 2^53 之内。超出这些限制的行按协议违规处理。
- 标准输出只写协议消息。日志写到标准错误，或用 `log/write` 通知发给宿主。
- 不支持批量请求。`params` 必须是对象。宿主发出的请求 `id` 是从 1 递增的正整数；插件发出的 `id` 是字符串或整数，同一时刻未完成的请求之间不重复。
- 消息在每个方向上按行的顺序处理。每个方向同时未完成的请求都有上限（宿主对一个实例为 16 个，插件同时未完成的宿主 API 请求为 16 个，多出的回 `-32006`）。
- 取消用通知 `$/cancel`，`params` 为 `{"id": <请求 id>}`，两个方向都可以发。插件对 `hook/next` 发出的取消会被忽略：链的内侧不能被外侧中途撤回。

### 握手、关闭与错误

程序启动后，宿主发出请求 `initialize`。它的 `params` 包含协议版本、进程模式、启动原因、应用与环境的信息、插件的目录和数据目录、已声明的能力、此刻接受的声明（`declarations`）以及限制（`limits`）。插件回应 `protocol: 3`，并给出它的 `registrations`（区域注册）与 `subscriptions`（事件订阅），两者可以省略。宿主处理后发出通知 `initialized`，告诉插件每项注册与订阅的结果：`registered`、`subscribed`、`refused`（附原因）或 `suspended`。握手期限为 10 秒，从进程启动算起。`protocol` 不是 3 时宿主不再发请求，并按握手失败处理。

一次性脚本不等待 `initialize` 的结果：宿主连续发出 `initialize` 与本次调用，整个过程计入该调用的期限。

应用在运行中改变的信息（目前只有界面语言）通过通知 `host/changed` 告知，它只含变化的部分。

关闭分三步：宿主发请求 `shutdown`，插件停止接受新工作，收尾后回应 `null`，期限为 5 秒；然后发通知 `exit`，插件应以退出码 0 结束；2 秒后进程仍在，宿主结束整个进程树。

错误对象为 `{code, message, data?}`。`message` 是给开发者看的英文短句，不显示给用户；`data.reason` 是机器可读的原因。

| 码 | 名称 | 含义 |
| --- | --- | --- |
| -32700 | ParseError | 行不是 JSON |
| -32600 | InvalidRequest | 不是合法的 JSON-RPC 消息，包括批量请求 |
| -32601 | MethodNotFound | 不认识的方法。插件以它回应宿主请求，表示不支持该方法 |
| -32602 | InvalidParams | 参数缺失、类型不对、有未知成员或不合契约；`data.problems` 列出位置 |
| -32603 | InternalError | 接收方内部出错 |
| -32800 | RequestCancelled | 因 `$/cancel` 而终止 |
| -32001 | CapabilityNotGranted | 方法所需的能力不在清单中 |
| -32002 | NotDeclared | 区域或行为超出清单的声明 |
| -32003 | NotAvailable | 此刻不可用，`data.reason` 给出原因，如 `foreground`、`permission` |
| -32004 | NotFound | 对象不存在 |
| -32005 | Denied | 规则不允许，`data.reason` 给出原因 |
| -32006 | Busy | 并发请求超过上限 |
| -32007 | TooLarge | 超出大小上限 |
| -32008 | InvalidState | 时序不对，例如 `hook/next` 被重复调用 |
| -32009 | Timeout | 宿主替插件等待的对象超时 |
| -32010 | Suspended | 插件在该区域已暂停 |
| -32011 | ChainCancelled | 内侧的某一环取消了调用 |
| -32012 | ChainFailed | 内侧的宿主实现失败 |
| -32050 | PluginFailed | 插件判定本次调用失败；`message` 是给用户看的一句话，按当前语言返回，纯文本，最多 500 个字符 |

插件回其他错误码时，宿主按失败处理，界面显示宿主按失败种类写的文案。

协议违规（非 JSON、超长、非法 UTF-8、嵌套过深、不合法的 JSON-RPC 消息）时，宿主丢弃该行，并在能确定 `id` 时回相应错误。程序在 60 秒内协议违规超过 16 次，或连续 3 个宿主请求超时，宿主判为协议错误或卡死，结束进程并按崩溃处理。一次性脚本的协议违规只影响本次调用，本次按“输出无效”失败。

### 程序的生命周期

- 实例：每个“插件 × 环境”最多一个程序进程。实例只在插件启用、适用于该环境、且该环境能运行插件进程时存在。chroot（ruri）只在运行中可以；导出期间，以及示例环境、AVF 和 SSH 会话，一律不可以。
- 启动方式有两种。显式的由清单的 `activation` 决定：`environment.started` 在环境进入运行状态时启动，应用启动时已在运行的环境也算；`region:<区域>` 在该区域即将被调用且实例未运行时启动，这次调用等待握手，但只在该环的预算内等，来不及就放行并记为未就绪。隐式的包括：程序供数的贡献被调用（页面、菜单项、MCP 工具、数据加载等）、其他插件调用它的导出、用户点按程序推送的界面项。
- 状态：`stopped`（未运行）、`starting`（等待握手）、`running`（握手完成）、`stopping`（已发出 `shutdown`）、`backoff`（崩溃后等待重启）、`paused`（暂停）、`unavailable`（不满足条件，附原因）。
- 空闲停止：没有未完成的请求，没有它供数的页面开着，也没有覆盖仍开着会话的 `streaming` 注册，持续 5 分钟后发出 `shutdown`。程序推送的界面数据在停止后保留，点按时再启动程序。注册与事件订阅随实例停止而失效，需要的插件应当用 `region:` 启动方式或 `environment.started` 重新建立。
- 崩溃包括：未收到 `exit` 就退出、握手失败或超时、协议错误或卡死。实例仍在使用时自动重启，间隔依次为 1 秒、5 秒、30 秒，之后都是 30 秒；连续运行满 5 分钟后计数清零。5 分钟内崩溃 3 次则进入 `paused`，直到用户点“重新启动”、插件更新或重新启用。
- 后台：应用退到后台 60 秒后，没有声明 `background` 的实例全部停止，回到前台后按需启动。声明了的实例继续运行，直到空闲停止或应用进程结束。
- 修复模式下不启动任何实例。环境开始导出时，它的实例全部停止，导出完成前不启动。环境停止时，实例在环境真正停止之前结束。插件停用、卸载或更新，或环境从作用范围中去掉，相关实例停止，注册撤销。
- 常驻形态：`runtime/start`、`service/start`、`status/start`，以及页面打开期间的 `ui/load`，回应之后程序继续运行，直到宿主叫停。其余调用回应之后立即关闭。

### 宿主 API

宿主 API 指触及插件自身以外的数据（环境、会话、其他插件）或手机能力的方法。每个方法挂在一个能力下，清单没有声明该能力就回 `-32001`，且不触及任何后端。宿主 API 不经过拦截链：程序调用它，不会触发其他插件的区域。

协议方法只作用于插件自己声明的东西，不另设能力，它们的上限就是清单本身：`ui/update`（自己打开的页面）、`surface/update` 与 `region/register`、`region/unregister`（自己声明的区域）、`event/subscribe`、`event/unsubscribe`（订阅的事件各自要求能力）、`log/write`，以及 `hook/next`。

| 能力 | 方法 |
| --- | --- |
| `read-environments` | `environment/get`、`environment/list`，事件 `environment.state` |
| `read-sessions` | `session/get`、`session/list`，事件 `session.list` |
| `notify` | `phone/notify` |
| `clipboard` | `phone/readClipboard`、`phone/writeClipboard` |
| `share` | `phone/share` |
| `open` | `phone/open` |
| `pick-file` | `phone/pickFile` |
| `save-file` | `phone/saveFile` |
| `vibrate` | `phone/vibrate` |
| `secrets` | `secret/get` |
| `storage` | `storage/get`、`storage/set`、`storage/delete`、`storage/list` |
| `plugin-calls` | `plugin/call` |

几点约定：

- 会话只返回本实例环境里的本机会话，只含元数据，不含内容。读取终端内容只有 `session.output@1` 区域这一条途径，安装时单独确认。SSH 会话不在其中。
- 事件是通知。每个实例的事件队列最多 256 条，满了丢弃最旧的，并发出 `event/dropped` 报告丢了多少条。
- 存储的键为 1 到 128 个字符，只含字母、数字、`.`、`_`、`:`、`-`。范围 `plugin`（各环境共用，缺省）或 `environment`（环境删除时删除）。单个值编码后不超过 64 KiB，一个插件合计不超过 1 MiB。写入是原子的。
- `secret/get` 只能读清单 `contributes.secrets` 中声明的名称。值不写日志，也不进入运行记录。
- `plugin/call` 的前提是清单声明了依赖、目标导出了该操作且目标已启用，否则回 `-32005`。目标 60 秒未回应回 `-32009`。
- `surface/update` 推送界面区域的数据，编码后不超过 64 KiB（终端布局不超过 256 KiB），列表最多 32 项。宿主缓存通过校验的值，绘制时不等插件。推送的项不得带 `run`；点按由程序处理，宿主通过 `surface/activate` 通知程序。
- 一个插件的日志每秒最多 50 条，超出的丢弃，并在下一条记录中说明丢了多少条。

以下内容不向插件开放：写入终端会话，读取其他插件的数据与密钥，AI、MCP 与远程访问的设置和令牌，安装与更新的确认页，备份的内容，修复模式与熔断状态的修改。以后要开放其中任何一项，需要单独说明理由。

### 拦截

区域按类别决定由谁参与：

| 区域类别 | 程序 | 一次性脚本 |
| --- | --- | --- |
| 阻塞型（用户在等待的流程，如启动环境、新建会话） | `hook/invoke`，可调用 `hook/next` | `intercept/before` 与 `intercept/after` 两段 |
| 通知型（事情发生之后） | `region/notify`，不回应 | `intercept/after` |
| 流式（终端输入输出） | 观察用 `stream/chunk`，改写用 `hook/invoke` | 不支持 |
| 界面（设置行、菜单、状态行等） | `surface/update` 推送数据 | 不支持，用静态键 |

一次调用中，schema 3 的环在外层，按 `order`（`early`、`normal`、`late`）、用户排序、安装时间和插件 id 排列；schema 2 的旧钩子固定在最内层。同一调用中只有一个替换者生效。用户没有选择时，竞争的替换者都不生效。

程序收到 `hook/invoke`，参数包括 `invocation`（本次调用的编号，全局唯一）、`region`、`args`（按区域契约编码的参数）、`context`（谁触发，取 `person`、`remote`、`ai`、`mcp`、`plugin` 或 `system`）与 `deadlineMs`（本环剩余的时间）。它的回应是 `outcome`：

| `result` | 含义 | 行为 |
| --- | --- | --- |
| `{"outcome": "proceed"}` | 原样交给其余部分；若调用过 `hook/next`，结果原样返回 | `observe` |
| `{"outcome": "proceed", "args": {…}}` | 只在没有调用 `hook/next` 时有效，改参数后交给其余部分 | `modify-args` |
| `{"outcome": "return", "value": {…}}` | 调用过 `hook/next` 时改结果；没有调用时不执行其余部分，直接以它为结果 | `modify-result` 或 `replace` |
| `{"outcome": "cancel", "reason": "…"}` | 不执行其余部分，取消调用 | `cancel` |

`hook/next` 让宿主执行链的其余部分，并把结果返回给程序。每个调用最多一次。`args` 省略表示原样；给出时必须是完整的参数对象，宿主按契约校验。校验不过时回 `-32602`，该环放行，宿主用原参数继续。

一次性脚本的写法与程序相同。SDK 把它拆成两段：`before` 段在 `next` 之前结束，宿主执行其余部分后再以 `after` 段启动脚本，此时 `next` 返回真实的结果。下面节选 SDK 的 hello 示例中的 `main.py`（常驻程序）：

```python
from zerotermux import Plugin, PluginFailed, proceed

zt = Plugin()

@zt.intercept("session.open@1")
def tag_session(args, next):
    args["variables"]["HELLO"] = "1"
    return proceed(args)
```

同一示例的 `once.py` 是一次性脚本（节选）。它在 `before` 段改参数，在 `after` 段改结果。由于 `after` 段会从头再运行一次，`before` 中的操作必须可以重复执行：

```python
from zerotermux import Plugin, return_value

zt = Plugin()

@zt.intercept("environment.start@1")
def tag_start(args, next):
    args["variables"]["ONCE"] = "1"      # repeated in the after stage, so keep it idempotent
    result = next(args)
    result["tagged"] = True
    return return_value(result)
```

`region/notify` 与 `intercept/after` 的通知型区域不能改变任何东西，回应只能是 `proceed`。

取消原因（`reason`）是给用户看的纯文本，去掉首尾空白后为 1 到 200 个字符，不含控制字符。不合规则时，宿主只显示不带原因的那一句。宿主把它放进自己的句子中显示，原因原样作为文本，不解释其中的任何标记。

拦截不提供安全保证。超时或崩溃时宿主放行，插件可以看到并修改它收到的参数；插件以用户身份运行，权限与用户在终端中执行命令相同。不要依赖拦截来阻止某个操作，也不要把密钥放进参数。

每次调用都会记录一条轨迹，包括每一环的结果、耗时、跳过原因，以及被改动的顶层字段的改前改后值（编码后超过 4 KiB 的截断）。轨迹保存在运行记录中，每个区域每个插件保留最近 100 次。问题报告只附摘要，不含改动的值。

### 预算、超时与熔断

| 名称 | 数值 | 含义 |
| --- | --- | --- |
| 程序每环 | 2 秒 | 阻塞型区域里一环的自身时间上限 |
| 一次性脚本每环 | 5 秒 | 两段各自从启动进程到回应的时间之和，冷启动计入 |
| 整链 | 10 秒 | 一次调用中全部 schema 3 环自身时间之和的上限 |
| 旧钩子 | 每个 10 秒 | 不计入以上预算 |

自身时间不含宿主执行其余部分的时间，也不含宿主真实实现的耗时。具体数值由握手时 `initialize` 的 `limits` 告知插件，以它为准。

- 一环超时：宿主发出取消，该环放行并保持参数不变，记一次超时。尚未调用 `hook/next` 时，宿主用原参数执行其余部分；已调用时，结果原样返回。
- 整链预算用尽：尚未调用的环跳过，记为 `chain-budget`；正在执行的环按超时处理。
- 跳过不计入熔断，原因包括 `not-ready`（冷启动未在本环预算内完成）、`unavailable`、`paused`、`background`（应用在后台而插件没有声明 `background`）、`person-paused`（用户在本会话暂停了该插件）、`suspended`、`chain-budget`、`superseded`（被替换者取代）、`undecided`（替换者尚未选定）和 `inside-replacer`（位于生效的替换者内侧）。
- 熔断：同一插件在同一区域连续 3 次，或 10 分钟内 5 次，发生失败或超时，宿主暂停它在该区域的全部注册，其他区域不受影响。插件收到 `region/suspended`，详情页可以恢复。详情页按失败的主要类别写明原因：脚本或程序报告的错误、超时、进程崩溃分别记录，一次熔断里几类混在一起时以次数最多的为准，次数相同取最近的。JS 引擎的所有脚本共用一个进程：进程结束时若同时有多个调用在途，无法确定是谁崩溃，这些调用按“未就绪”原样放行，不计入任何插件的熔断；只有一个调用在途时才记为该插件的崩溃。

### JS 拦截

终端的输入（`session.input@1`）与输出（`session.output@1`）每个按键、每块输出都要经过拦截，环境里的程序来回一次太慢，打字会感到迟滞，所以这两个区域也可以交给应用内的 JavaScript 引擎（QuickJS-ng）处理。`intercepts` 项写 `"engine": "js"` 和 `script`，不需要 `contributes.program`：

```json
{"region": "session.output@1", "may": ["modify-args"], "experimental": true,
 "engine": "js", "script": "hooks/output.js"}
```

脚本在加载时运行一次顶层代码，必须定义全局函数 `intercept`。之后每块数据调用它一次，参数与程序收到的 `hook/invoke` 相同（`invocation`、`region`、`args`、`context`、`deadlineMs`），只是 `args.bytes` 是 `Uint8Array`，不是 base64。返回值与 `hook/invoke` 的回应相同；`args` 里只读 `bytes`，可以是 `Uint8Array`、`ArrayBuffer` 或字符串（按 UTF-8 编码）：

```js
function intercept(call) {
  const text = zt.decode(call.args.bytes);
  if (!text.includes("error")) return { outcome: "proceed" };
  return { outcome: "proceed", args: { bytes: text.replaceAll("error", "ERROR") } };
}
```

宿主只提供下面几项：

| 名称 | 作用 |
| --- | --- |
| `zt.decode(bytes)` | 把 `Uint8Array` 按 UTF-8 解成字符串 |
| `zt.encode(text)` | 把字符串按 UTF-8 编成 `Uint8Array` |
| `zt.log(...values)`，`console.log` | 写一行日志，系统日志标签为 `ZtPluginJs`；每次调用最多 32 行，每行最多 1024 字节 |

限制：

- 只能用于 `session.input@1` 与 `session.output@1`，`may` 至少含 `modify-args` 或 `cancel`（只观察输出用程序的 `stream/chunk`），不写 `phases`。不符合时分别报 `EngineNotAllowed` 与 `InvalidPhases`。
- 引擎在单独的隔离进程中运行，没有任何权限：不能读写文件、联网、启动进程或调用其他插件，也读不到密钥和存储。没有 `std`、`os` 模块，脚本按普通脚本运行，不能 `import`。需要这些的插件改用程序。
- 每块的时间与程序的流式改写相同（每块 40 毫秒，超过就原样放行）。每个脚本内存上限 16 MiB、栈 256 KiB，加载时顶层代码限 1 秒，脚本文件不超过 256 KiB。`intercept` 必须同步返回，返回 Promise 视为失败。
- 抛出异常、返回值不合规则、超时，都按“该环放行、原样”处理并计入熔断；引擎进程崩溃同样放行，仅在崩溃时只有该脚本的调用在途时才计入它的熔断。引擎进程崩溃只结束这个进程，应用随后重启它并重新加载脚本。引擎启动或脚本加载完成之前的数据原样通过，记为跳过，不计入熔断。脚本加载失败或调用失败的原因写进系统日志 `ZtPluginJs`。
- 同一个插件版本只有一份脚本状态：全局变量跨块、跨会话保留，需要按会话区分时用 `context.sessionId`。插件更新、停用或卸载后状态清空。插件只在它适用的环境（`environments` 与用户选择的作用环境）里生效。
- 用到 JS 引擎的插件，`license` 必须是与 GPL-3.0 兼容的 SPDX 标识，例如 `MIT`、`Apache-2.0`、`BSD-3-Clause`、`MPL-2.0`、`GPL-3.0-or-later`，`GPL-2.0-only` 不行。可以写 `A OR B`（其中一个兼容即可）或 `A AND B`（每个都要兼容），不支持括号与 `WITH`。不符合时报 `LicenseNotGplCompatible`。原因是脚本经应用内的绑定调用宿主，与应用构成同一个程序。
- 与程序一样：AI 助手、MCP 客户端与插件 `run: "session"` 发出的输入不经过 `session.input@1`；改写后的输出只影响用户屏幕和读屏软件，AI 读屏、MCP 与远程网页看到的是真实输出。拦截不提供安全保证。

### 终端区域

终端布局与装饰的接口以后开放，本节暂不写。

### 兼容与版本

- schema 2 插件完全不变：清单、页面文件、协议 2、`zt.sh` 的现有函数、宿主通道、已安装的状态、下载站清单条目，以及五个生命周期钩子（每个 10 秒，固定在链的最内层）都照旧。
- 协议的选择只看清单的 `schema`，不根据输出猜测。
- 跨 schema 的调用：schema 3 调用 schema 2 的导出时，目标照旧以协议 2 运行；schema 2 调用 schema 3 的导出时，目标以协议 3 运行，返回值放进通道回应的 `result`。
- 区域有主版本，写在清单里，如 `session.open@1`。同一主版本内只增加可选参数字段和结果字段，插件必须忽略不认识的字段。删除字段或改变语义就升主版本。稳定区域同时支持当前与上一个主版本；新主版本发布后，旧主版本至少保留到其后两个应用次版本。声明旧主版本的插件，详情页会提示。
- 协议 3 之内只做增量：新方法、新的可选参数、新的结果字段和新通知。插件判断宿主是否支持某方法，可以看 `host.versionCode`，或看是否收到 `-32601`。插件应忽略不认识的通知与字段，不认识的请求回 `-32601`。宿主 API 的参数与区域数据则严格校验，未知成员回 `-32602`，拼错的字段会报错，而不是静默无效。插件使用新版本才有的参数时，应先检查 `host.versionCode`。
- 试验：试验区域和稳定区域里的试验行为，清单中必须写 `"experimental": true`。试验接口可能在任何版本改变，不保证旧版本。安装页与详情页会标明“使用试验接口”。试验接口稳定后去掉标记，原有清单继续有效。
- 应用升级后，如果某区域或主版本已不再提供，或试验行为已改变，该声明被丢弃，依赖它的静态键和 `activation` 项一并丢弃，插件其余部分照常运行。详情页写明哪项功能因接口变化不可用。安装或更新时出现同样的问题则直接拒绝。

### SDK 与宿主模拟器

SDK 有两个，都是单文件、只用标准库，可以直接复制进插件包，或放进 `PYTHONPATH`：`sdk/python/zerotermux.py` 与 `sdk/node/zerotermux.js`。SDK 把常驻程序与一次性脚本写成同一套代码，它们位于插件仓库 [ZeroTermux-Plugin](https://github.com/ixcmstudio/ZeroTermux-Plugin) 的 `sdk/` 目录下，`examples/hello` 是最小示例。

SDK 在开发期检查：调用清单未声明的能力时直接报错。宿主仍然是最终的判定。hello 示例中的计数操作（节选，计满时的提示省略了语言分支）如下：

```python
from zerotermux import Plugin, PluginFailed

zt = Plugin()

@zt.method("action/run")
def count(params, ctx):
    runs = ctx.host.storage_get("runs", 0) + 1
    if runs > 100:
        raise PluginFailed("The counter is full.")
    ctx.host.storage_set("runs", runs)
    ctx.status("Counting")
    return {"message": "Run %d" % runs}
```

宿主模拟器是插件仓库的 `tools/hostsim.py`，只用标准库。它在电脑上按应用的方式运行 schema 3 插件：启动程序或一次性脚本，完成握手，回放调用与区域调用，应答宿主 API（含能力检查），执行拦截规则（结果、预算、跳过与轨迹），并能注入协议违规、卡死和崩溃三类故障。它不需要 Android：

```sh
python3 tools/hostsim.py plugins/dev.example.hello-python --steps steps.json
```

`steps.json` 是步骤数组，每一步是下面三种之一：

```json
[
  {"call": "action/run", "params": {}, "mode": "program"},
  {"region": "session.open@1", "args": {"command": ["/bin/bash", "-l"], "variables": {}}, "context": {"origin": "person"}},
  {"event": "session.list", "data": {"change": "opened"}},
  {"sleep": 0.5}
]
```

模拟器用一张小表近似区域的契约，权威的定义以应用为准，区域的 JSON 文件在 [`doc/schema/regions/`](schema/regions/)。模拟器输出每一步的结果或错误，以及模拟的宿主状态（存储、界面数据、日志、调用与轨迹）。

### 调试

- 先用宿主模拟器跑一遍主要路径，再安装到开发版应用中试用。
- 日志用 SDK 的 `zt.host.log(level, message)` 或写入标准错误。`log/write` 的内容进入实例的运行记录，并以标签 `PluginProgram` 写入应用日志。标准错误只保留最后 64 KB。
- 每次程序运行写一条运行记录，内容包括握手耗时、退出原因和标准错误末尾。崩溃时，进行中的调用按失败处理（拦截环放行，其余调用失败）。
- 在开发版应用中用“从文件安装”试用。清单有问题时，界面给出拒绝原因，完整的问题清单写入应用日志（标签 `PluginStore`）。
- 协议每个方法的参数与结果都有 JSON Schema，在 [`doc/schema/protocol3/`](schema/protocol3/)，是机器可读的定义。

## 发布

插件的源码提交到插件仓库 [ZeroTermux-Plugin](https://github.com/ixcmstudio/ZeroTermux-Plugin)：官方插件和社区插件都在那里提交、审核，流程与规则见该仓库的 `CONTRIBUTING.md` 和 `AGENTS.md`（制作插件的 AI 编程工具先读后者）。不要向本仓库提交插件。审核通过后，维护者打包并收录进下载站的 `catalog.json` 清单，条目标为 `origin: "community"` 并写明分享者 `sharedBy` 和发布时间 `publishedAt`（Unix 秒）。审核看清单是否完整、能力声明是否属实、脚本是否有明显的安全或隐私问题。

清单条目可以声明 `runtimes`，取值 `avf`、`proot`、`chroot-ng`、`chroot`、`termux`，表示插件测试过哪些运行后端；声明后插件只能安装到这些后端上的环境。不写表示都支持，分享者最清楚包在哪些后端上测过。

维护者收录时为包生成清单条目：`sha256`、`size` 以及大于 16 MiB 时的 `chunks` 由文件算出，其余字段由维护者补写，包括 `manifest`（完整的 `plugin.json` 内容，其 `id` 与 `version` 必须和条目一致）、`developerVerified`（维护者是否核实过开发者身份，只说明身份，不代表安全）和 `installs`（安装次数，仅供参考）。
