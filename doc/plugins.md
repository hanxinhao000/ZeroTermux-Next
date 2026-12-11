[English](plugins.en.md)

# 插件开发

本文面向初次为 ZeroTermux‑Next 编写插件的开发者。插件能做什么、为什么这样设计，见 [runtime.md](runtime.md) 的“插件”和“下载站与清单”两节；本文按动手顺序写：能做什么、包里放什么、`plugin.json` 怎么写、脚本怎么应答、在本机怎么试、怎么发布。字段的最终判定以应用里的解析代码为准（`app/src/main/java/dev/zerotermux/plugins/`）。

## 能做什么

插件是一个 `.ztplugin` 文件（zip），不含 Android 代码，应用也不加载插件代码。插件的一切行为都是在环境里以你的用户身份运行的脚本，经运行引擎启动，权限与你在终端里执行命令相同：能用环境里已装的软件包，能联网，能改环境里的文件，代价是没有额外权限，也没有沙箱。

界面上插件只能接入八个固定的扩展点，由应用自己的组件显示，样式与原生界面一致：

| 扩展点 | `contributes` 键 | 插件提供 | 应用怎么显示 |
| --- | --- | --- | --- |
| 终端配色 | `colorSchemes` | 配色数据文件 | 设置里的配色选项，用户选一套 |
| 扩展按键 | `extraKeys` | 按键布局数据文件 | 终端页的按键布局选项，用户选一套 |
| 终端操作 | `terminalActions` | 名称和脚本，或一个面板 | 终端“更多”菜单里的一项 |
| 环境操作 | `environmentActions` | 名称和脚本，或一个面板 | 环境详情页“插件”分组里的一行 |
| 面板 | `panels` | 表单或列表的结构（JSON）和数据脚本 | 底部面板或页面 |
| 环境信息行 | `infoRows` | 返回一行文字的脚本 | 环境详情页的一行 |
| 运行方式 | `runtimes` | 创建、启动、停止、查状态四个脚本 | 创建页里的新运行方式，环境由插件脚本驱动 |
| 后台任务 | `backgroundTasks` | 脚本和运行间隔 | 插件详情页里的状态，可逐个停止 |
| 服务 | `services` | 环境运行期间常驻的脚本 | 环境详情页里的状态，可单独停止或重启 |

下面逐个说明，`contributes` 里的每一项都以这个插件为例：`dev.example.mirror`，一个换源助手。

### 终端配色 `colorSchemes`

一项一个配色方案。`file` 指向包内的数据文件，内容是一个 JSON 对象：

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

一项一个按键布局。`file` 是包内的数据文件：一个 JSON 对象 `{"rows": [[键, …], …]}`，或直接是行数组 `[[键, …], …]`。每个键就是要显示并发送的文本：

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

### 终端操作 `terminalActions`

终端“更多”菜单里的一项。`script` 在当前会话所在的环境里运行（调用种类 `action`）；`panel` 打开本插件 `panels` 里声明的面板。两者给且只给一个，`panel` 必须指向同一插件声明的面板 id。`run` 决定脚本怎么跑（见“脚本协议”）：`"background"`（缺省）在应用后台运行，可取消，关掉页面不中断；`"session"` 在该环境新开一个终端会话运行脚本，标题取 `title`。

```json
"terminalActions": [
  {"id": "switch", "title": {"en": "Switch mirror", "zh": "切换镜像"}, "script": "scripts/switch.sh"},
  {"id": "flashed", "title": {"en": "Flash firmware", "zh": "刷写固件"},
   "script": "scripts/flash.sh", "run": "session"},
  {"id": "choose", "title": {"en": "Choose mirror", "zh": "选择镜像"}, "panel": "mirrors"}
]
```

### 环境操作 `environmentActions`

环境详情页“插件”分组里的一行，只在插件适用、且该环境能运行脚本时出现。字段与 `terminalActions` 相同：`script` 在该环境里运行（调用种类 `action`），`panel` 打开本插件 `panels` 里声明的面板，两者给且只给一个。`run` 可选，取 `"background"`（缺省）或 `"session"`，决定脚本怎样交付结果：后台运行把进度与结果记进应用的操作登记，面板关掉也不中断；会话运行在该环境开一个终端会话执行脚本。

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
- 用户未修改的字段也会提交默认值：文本框提交空字符串，开关提交 `false`，选择提交第一个选项的值。
- 列表条目是 `items` 里的对象：标题取 `title`、`name`、`label`、`id` 中第一个非空字符串（都缺则跳过该条）；副标题取 `subtitle`、`summary`、`description`；`id` 取条目的 `id` 字段，缺省用条目在数组里的下标。条目可带 `"selected": true` 表示当前值，最多一条生效。点一条列表条目时提交 `values.item` 为该条 `id`；表单提交时 `values` 是各字段 `key` 的值。

```json
"panels": [
  {"id": "mirrors", "title": {"en": "Mirrors", "zh": "镜像源"},
   "schema": "panels/mirrors.json", "script": "scripts/mirrors.sh"}
]
```

### 环境信息行 `infoRows`

环境详情页上的一行文字。`script` 应答 `info`，回应里的 `text` 就是这一行内容。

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

环境运行期间常驻的进程，例如网站服务、文件同步。环境进入运行状态后，应用对每个适用的服务调用一次 `service.start`；脚本应答后继续运行作为监管进程，直到环境停止、插件被停用或移除、或脚本与运行配置发生变化。环境停止前应用先调用 `service.stop` 给脚本收尾的机会，随后终止进程树；脚本自行退出也算停止，退出码非 0 算失败。每个服务可单独停止和重启；启动失败或进程自行退出后不自动重试，要等手动重启或环境重新启动。修复模式下不启动也不运行服务。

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

### 做不到的事

- 不能包含 Android 代码，不能改应用界面本身；终端顶栏不开放给插件。
- 脚本只能在环境里以你的用户身份运行：没有独立于应用的权限；修复模式下插件不加载。
- 扩展点之外的交互没有：想要的功能做不到时，先在 issue 里提议补充或扩展扩展点（见 [CONTRIBUTING.md](../CONTRIBUTING.md)），不要要求将该功能加入主程序。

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
├── rt/                   运行方式的四个脚本（如有）
└── colors/, keys/        配色与按键数据文件（如有）
```

安装时应用检查整个包，规则如下，任一不满足就拒绝安装：

- `plugin.json` 必须在包根目录；嵌套目录里的同名文件不算。
- 条目路径相对包根：不允许绝对路径、`..`、`.` 或空的路径段、反斜杠；目录条目以 `/` 结尾。
- 不允许符号链接条目。
- 条目总数不超过 2000 个；单个文件解压后不超过 20 MiB，全部文件解压后合计不超过 50 MiB（按实际解压出的字节计）。
- `plugin.json` 里引用的每个文件（配色、按键、各脚本、面板结构）都必须在包里。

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
| `license` | 字符串 | 许可证，非空，写 SPDX 标识，如 `Apache-2.0`、`MIT`、`GPL-3.0-only` |
| `source` | 字符串 | 源码或主页地址，必须是完整的 https 链接 |
| `feedback` | 字符串 | 可选。问题反馈或工单页面地址，必须是完整的 https 链接；详情页只在提供时显示反馈入口 |
| `settings` | 字符串 | 可选。指向本插件 `panels` 里声明的一个面板 id；插件详情页出现“设置”入口，用该插件适用且最近使用过的环境打开这个面板，没有适用环境时入口不出现 |
| `environments` | 字符串数组 | 可选。插件适用的系统：每个词与环境 `/etc/os-release` 的 `ID` 或 `ID_LIKE` 逐词匹配（如 `debian`、`ubuntu`、`fedora`、`arch`、`alpine`、`kali`、`rocky`、`opensuse`、`void`、`openeuler`），字面量 `termux` 匹配原生 Termux 环境；词不限于上列取值，匹配不分大小写；省略表示所有环境 |
| `capabilities` | 字符串数组 | 可选。脚本需要的执行能力，取值 `network`（访问网络）、`modify-files`（修改环境中的文件）、`background`（应用关闭后继续运行）；省略表示不声明 |
| `requires` | 对象 | 可选。脚本运行的前提：`root`（布尔，脚本需要 root 身份；PRoot 的模拟 root、chroot 与插件运行时算满足，chroot-ng 与 Termux 不算）与 `commands`（数组，每项含 `name` 命令名和 `packages` 对象——键为包管理器 `apt`、`apk`、`pkg`、`pacman`、`dnf`、`zypper`、`xbps`，值为提供该命令的包名）。环境不满足时该插件的脚本贡献不在其中出现 |
| `contributes` | 对象 | 可选。扩展点贡献，键为上面八节的名字，值是条目数组 |

文本对象是键为 BCP 47 语言标签（如 `en`、`zh`、`zh-Hant`、`fr-CA`）的对象：`en` 必填且非空，其余标签可选；应用按用户语言取用，先找完整标签，再找语言部分，最后回退英文。`name`、`summary`、`description` 和每个贡献条目的 `name`、`title`、`label` 都是文本对象。

`capabilities` 的声明会在安装前和更新时展示给用户。插件的脚本不做沙箱，声明是如实说明实际会做什么；清单之外的行为无法被声明约束，所以只声明真实需要的能力。另外，除了配色和按键（纯数据文件）之外，每一种贡献都会让插件详情的“会改变什么”里出现“运行脚本”。

贡献条目的共通规则：`id` 为 1 到 100 个字符的小写字母、数字、`-`、`_`，在同一类列表内唯一；`file`、`script`、`schema`、`create` 等路径字段相对包根，规则与 zip 条目相同。`terminalActions` 与 `environmentActions` 的条目用 `title`，`panels` 用 `title`，`infoRows` 用 `label`，`colorSchemes`、`extraKeys`、`runtimes`、`services` 用 `name`。

`backgroundTasks` 的 `everyMinutes` 是整数，最小 15。`runtimes` 的四个脚本缺一不可。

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

清单里没有用到的 `contributes` 键可以省略；未知字段会被忽略，但写错必填字段会让整个清单被拒绝。应用会检查出全部问题：安装被拒时界面给出拒绝原因，完整的问题清单（每一项的位置与类型）写入应用日志（logcat，标签 `PluginStore`）。

`environments` 与 `requires` 在运行时判定：环境详情页、终端操作、面板、信息行、运行时贡献和后台任务只在适用的环境里出现；`requires.commands` 声明的命令缺失时由运行流程先检查再安装对应包。由旧版应用安装的 schema 1 插件不再解析，保留在插件列表中、处于停用状态，详情页提示需要更新；卸载后安装新版即可。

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
  "values": {"mirror": "tuna"}
}
```

- `protocol`：协议版本，当前为 `2`。
- `kind`：调用种类，取值 `action`、`panel.load`、`panel.submit`、`info`、`runtime.create`、`runtime.start`、`runtime.stop`、`runtime.status`、`task.run`、`service.start`、`service.stop`。
- `locale`：应用当前界面语言的 BCP 47 标签（如 `zh-CN`、`en`、`fr`）。脚本自己给出的文字（`error`、`message`、`text`、事件里的 `status`、动态选项的 `label`）是纯字符串，由脚本按 `locale` 选语言。
- `environment`：脚本运行在哪个环境里。`id` 是应用记录的环境编号；`os` 是环境 `/etc/os-release` 的身份——`id` 为 `ID`（小写，读不到时为空串），`idLike` 为 `ID_LIKE` 词列表，`versionId` 为 `VERSION_ID`（没有时为 null）；Termux 环境的 `os.id` 固定为 `termux`。`runtime` 是脚本经由的运行时，取值 `proot`、`chroot`、`chroot-ng`、`termux`、`plugin`；`root` 表示脚本以 root 身份运行（PRoot 模拟 root、chroot、插件运行时为 true，chroot-ng 与 Termux 为 false）。
- `values`：调用带的参数对象。面板提交时是用户填的表单值，终端操作可带参数，后台任务可带输入；不需要时是空对象。值可以是字符串、数字、布尔、null、对象和数组。

脚本按 `kind` 分支处理；同一份脚本可能收到多种 `kind`（例如面板的 `script` 同时应答 `panel.load` 与 `panel.submit`）。

为了让 POSIX sh 脚本不解析 JSON，应用同时设置环境变量：`ZT_PROTOCOL=2`、`ZT_KIND`、`ZT_LOCALE`、`ZT_ENV_ID`、`ZT_OS_ID`、`ZT_OS_ID_LIKE`（空格分隔）、`ZT_OS_VERSION_ID`、`ZT_RUNTIME`、`ZT_ROOT`（`1`/`0`）；`values` 里顶层的字符串、数字、布尔值各设 `ZT_VALUE_<键>`（键只允许字母、数字、`_`，含 `-` 的键不设变量）。

### 回应与事件

标准输出是 JSON Lines：每行一个 JSON 对象。含 `ok` 字段的那一行是最终回应，必须是最后一行；其余行是事件：

```json
{"progress": 0.4}
{"progress": null}
{"status": "正在刷新软件包索引"}
{"open": "https://example.com/report"}
```

- `{"progress": 0.4}`：0 到 1 的进度；`{"progress": null}` 表示不确定进度。
- `{"status": "…"}`：一句状态，替换上一句。
- `{"open": "…"}`：一个可打开的地址，最新一个生效；最终回应里也可带 `open`（见下）。

事件行可以出现在任何 `kind` 的调用里；应答之后再输出任何行都算输出无效。例外是 `runtime.start`：它的应答是第一个含 `ok` 的 JSON 行，应答之后脚本继续运行作为监管进程，之后的行只按事件处理。

最终回应是一个 JSON 对象：

```json
{"ok": true, "text": "当前镜像：mirrors.tuna.tsinghua.edu.cn"}
```

- `ok`：布尔，必填。`false` 表示脚本自己判定这次调用失败。
- `error`：字符串，`ok` 为 `false` 时给人看的一句话，界面直接显示。
- `text`：字符串，`info` 调用的内容。
- `message`：字符串，附加说明；终端操作可用它报告完成情况。
- `values`：对象，`panel.load` 返回的表单当前值。
- `items`：数组，列表面板的条目；条目可带 `"selected": true` 表示当前值。
- `options`：对象，`panel.load` 返回的选择字段选项，键是字段 `key`，值是 `[{"value", "label"}]`（`label` 为纯字符串），替换结构文件里该字段的 `options`。
- `command`：字符串，`runtime.start` 与 `runtime.status` 回应可带；之后在该环境新打开的会话运行这条命令。
- `state`：字符串，`runtime.status` 回应的运行时状态词；应用识别 `running`、`stopped`、`failed`。
- `open`：字符串，最终回应可带；界面请用户确认后用系统方式打开（`https`、`vnc` 等任意 scheme；`intent:`、`file:`、`content:` 拒绝）。

`ok` 之外的字段按需要选用；值为 `null` 等同于没有；字段类型不对整个回应无效。除 JSON Lines 的行外不要在标准输出打印任何内容：日志、调试信息一律写标准错误，否则输出解析失败。`service.start` 与 `runtime.start` 一样是常驻调用：应答是第一个含 `ok` 的 JSON 行，应答之后脚本继续运行，之后的行只按事件处理（`status`、`open`、`progress`），见“服务”一节。

### 各调用的超时与输出上限

| `kind` | 超时 |
| --- | --- |
| `info` | 10 秒 |
| `panel.load` | 30 秒 |
| `action`、`panel.submit` 等用户触发的贡献 | 无上限：background 靠用户取消，session 由用户结束 |
| `runtime.*`、`task.run` | 由调用方决定，没有默认值 |
| `service.start` | 应答期限 2 分钟，进程随后常驻 |
| `service.stop` | 30 秒 |

标准输出上限 256 KB，超出即终止；`service.start` 常驻期间的事件行不计入此上限（单行仍受约束）。标准错误只保留最后 64 KB。超时或超限都会终止进程并按失败处理。

### 失败时界面显示什么

- 回应里有非空的 `error`：显示它。
- 否则界面按失败种类显示自己的文案（用户界面语言），脚本的标准错误不进界面。失败种类有：超时、输出超限、退出码非 0、标准输出不是合法 JSON、回应缺 `ok`；常驻调用（`runtime.start`、`service.start`）里进程应答后退出，算“提前退出”，不算 JSON 无效。background 运行另有“已取消”（用户取消）与“已中断”（应用进程被杀死）两种终态，都不是失败。
- 标准错误只保留最后 64 KB 并写入应用日志（logcat，标签 `PluginRuntime`），连同失败种类、退出码一起，用于排错。
- 退出码非 0 一律算调用失败，即使脚本输出了合法 JSON：回应仍会被读取，`error` 优先用于显示。正常结束请以退出码 0 加 `{"ok": ...}` 收尾。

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
| `ZT_VALUE_<键>` | `values` 里标量值（字符串、数字、布尔）的副本，键名限 `[A-Za-z0-9_]+`；对象与数组不导出 |
| `ZT_REQUEST` | 仅 `run: "session"`：请求 JSON 所在的临时文件路径，会话结束后删除 |

`ZT_PLUGIN_DIR` 在 rootfs 环境（Debian、Ubuntu 等）里是 `/opt/zerotermux/plugins/<插件标识>`，在 Termux 环境里是 `$PREFIX/opt/zerotermux/plugins/<插件标识>`；`ZT_PLUGIN_DATA` 对应 `/var/lib/zerotermux/plugins/<插件标识>` 与 `$PREFIX/var/lib/zerotermux/plugins/<插件标识>`。`$PREFIX` 在 Termux 环境里是 `/data/data/com.termux/files/usr`。

`ZT_PLUGIN_DIR` 是插件包文件的挂载点，按只读对待：chroot-ng 与 chroot 下它是真只读挂载；PRoot 没有只读绑定，环境默认的假根会让权限检查按 root 通过，安装时去掉的写权限位无法阻止写入，文件改动在下次启动被完整性核对发现，插件随即停用。需要持久化的数据写 `ZT_PLUGIN_DATA`，它对插件可写，卸载插件时随插件一起删除。插件包升级后 `ZT_PLUGIN_DIR` 的内容就是新版本，数据目录保持不变。

`ZT_PLUGIN_LIB` 指向应用附带的脚本助手库 `zt.sh`：rootfs 环境（Debian、Ubuntu 等）里是 `/opt/zerotermux/lib/zt.sh`，Termux 环境里是 `$PREFIX/opt/zerotermux/lib/zt.sh`。它随每个环境的会话与插件脚本一起绑定，脚本开头 `. "$ZT_PLUGIN_LIB"` 引入后可用下面的助手函数。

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
| `zt_open <uri>` | 打印一行 `{"open":"<uri>"}` 打开事件，请求应用打开该地址 |
| `zt_pick <locale=文本>…` | 按 `ZT_LOCALE` 打印第一条匹配的文本，依次尝试完整标签、语言部分、`en`；都不匹配返回 1 |

进度、状态与打开是事件行，可以出现在最终回应之前的任意位置；`zt_ok`、`zt_fail`、`zt_text` 各输出一行完整回应。`zt_pick` 的每个参数形如 `zh-CN=简体中文`：`=` 左边是 BCP 47 语言标签，右边是文本，文本本身可含 `=` 与空格。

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

插件市场顶部有“从文件安装”一行，点开后用系统文件选择器选择 `.ztplugin` 文件。校验通过的包装到 `<插件 id>/<版本>/`，详情页随即打开；清单或包本身有问题时会弹出对应的拒绝原因。

市场同时列出下载站清单收录的插件：官方与社区条目带标签，社区条目写出分享者与安装量。安装和更新先经共享下载器取回并校验 `.ztplugin`（进度可见、可取消，失败按原因说明），校验通过的文件再走与“从文件安装”相同的确认页，选择作用的环境后才真正安装。清单条目的 `runtimes` 限定能安装到哪些运行后端；已安装的旧版本显示“可更新”，更新走同一流程，确认页先列出新版本新增的扩展点与执行能力。

装好之后：

- 详情页可以启用或停用插件、选择它作用的环境、卸载，以及在有旧版本时回退版本。
- `colorSchemes` 和 `extraKeys` 贡献出现在“设置 → 终端”的配色方案和扩展按键选项里，选中后对所有终端立即生效。
- `terminalActions` 出现在终端页“更多”菜单里；带面板的条目以底部面板打开，脚本结果以对话框显示。
- `environmentActions` 出现在环境详情页的“插件”分组里；`settings` 指向的面板出现在插件详情页的“设置”入口，用该插件适用且最近使用过的环境打开。
- `infoRows` 出现在环境详情页，打开页面时运行脚本取结果。
- `runtimes` 贡献的运行方式出现在创建环境页；插件停用或卸载后其环境显示运行时不可用。
- `backgroundTasks` 出现在插件详情页：每个任务的计划、上次运行时间与结果，以及逐个停止的开关。
- 面板由 `terminalActions`、`environmentActions` 或 `settings` 打开，表单和列表都用应用自带组件绘制。

脚本只在真实文件已就位、且运行方式支持脚本宿主（Termux、PRoot、chroot-ng、chroot，以及插件提供的运行方式：它们的会话和脚本经同一 PRoot 启动）的环境里运行；示例环境和 SSH 会话不执行插件脚本。排查脚本问题时，先按上一节手动执行一遍协议测试，再看界面里显示的失败原因（超时、输出过多、退出码、应答无法解析各有对应提示）。

## 发布

插件的源码提交到插件仓库 [ZeroTermux-Plugin](https://github.com/ixcmstudio/ZeroTermux-Plugin)：官方插件和社区插件都在那里提交、审核，流程与规则见该仓库的 `CONTRIBUTING.md` 和 `AGENTS.md`（制作插件的 AI 编程工具先读后者）。不要向本仓库提交插件。审核通过后，维护者打包并收录进下载站的 `catalog.json` 清单，条目标为 `origin: "community"` 并写明分享者 `sharedBy` 和发布时间 `publishedAt`（Unix 秒）。审核看清单是否完整、能力声明是否属实、脚本是否有明显的安全或隐私问题。

清单条目可以声明 `runtimes`，取值 `avf`、`proot`、`chroot-ng`、`chroot`、`termux`，表示插件测试过哪些运行后端；声明后插件只能安装到这些后端上的环境。不写表示都支持，分享者最清楚包在哪些后端上测过。

维护者收录时为包生成清单条目：`sha256`、`size` 以及大于 16 MiB 时的 `chunks` 由文件算出，其余字段由维护者补写，包括 `manifest`（完整的 `plugin.json` 内容，其 `id` 与 `version` 必须和条目一致）、`developerVerified`（维护者是否核实过开发者身份，只说明身份，不代表安全）和 `installs`（安装次数，仅供参考）。
