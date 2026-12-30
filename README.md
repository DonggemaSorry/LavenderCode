# LavenderCode

> 薰衣草色的终端里，代码如诗。

LavenderCode 是一款运行在本地终端中的 **AI 编程助手**（Java 21 / Maven）。它通过 Anthropic 或 OpenAI 兼容 API，以 ReAct Agent Loop 多轮调用工具，完成读/写/搜/改代码、执行命令，并支持权限、Skill、MCP、记忆、子 Agent、Agent Team、Worktree 等能力。

---

## 功能一览

| 能力 | 说明 |
|------|------|
| **流式对话 TUI** | JLine 终端界面，Markdown 渲染，状态栏显示模型/模式 |
| **工具调用** | 读写和编辑文件、Glob、Grep、可选 Shell |
| **Agent Loop** | 多轮调用工具并回传结果。连续只读调用可并发，写操作保持顺序 |
| **请求观测** | `/status` 分开显示首段正文、首个工具事件的 P50/P95，以及服务商上报的缓存读写量 |
| **计划模式** | `/plan` 只读规划，`/do` 切回执行 |
| **权限系统** | 五层闸门 + HITL；Shift+Tab 切换模式 |
| **Skills** | 从用户和项目目录加载本地技能，注册为 `/技能名` |
| **MCP** | 接入外部 MCP 工具（stdio / HTTP） |
| **记忆与指令** | `LAVENDERCODE.md` + 自动笔记 + 会话恢复 |
| **上下文压缩** | 自动压缩 + `/compact` 手动压缩 |
| **任务验收** | 对照文件内容和本次测试结果，识别改动后未重测、零测试及全部跳过。可选自动执行测试 |
| **子 Agent** | 按角色选择模型，区分失败、超时、轮次耗尽和取消，按角色和模型汇总用量 |
| **Agent Team** | 进程内队员、共享任务、邮箱和 `/team` 管理 |
| **Worktree** | Git Worktree 隔离写盘；`/worktree` 管理 |
| **Hooks** | 生命周期 YAML 钩子；可拦截工具/提示 |

---

## 环境要求

- **Java 21+**
- **Maven 3.8+**
- 使用交互对话或真实模型评测时，需要 Anthropic 或 OpenAI 兼容端点的 API Key
- Git 用于 Worktree、补丁和历史缺陷评测。普通离线测试不需要 API Key

---

## 快速开始

```bash
# 1. 克隆
git clone https://github.com/DonggemaSorry/LavenderCode.git
cd LavenderCode

# 2. 配置
cp config.yaml.example config.yaml
# 编辑 config.yaml，填入 api_key

# 3. 编译
mvn clean package

# 4. 运行
java -jar target/lavendercode-1.0-SNAPSHOT-jar-with-dependencies.jar

# 或
mvn exec:java

# 指定配置文件
java -jar target/lavendercode-1.0-SNAPSHOT-jar-with-dependencies.jar --config /path/to/config.yaml

# 跳过开场动画
java -Dlavendercode.skipSplash=true -jar target/lavendercode-1.0-SNAPSHOT-jar-with-dependencies.jar
```

### 首次在一个项目中启动

程序先检查项目目录中的默认 `config.yaml`、项目指令、权限、Hooks、MCP、角色、Skills 和记忆等入口，只列出文件名。审阅来源、命令、服务地址和使用的凭据后，在终端输入 `trust`。信任只持续本次启动。非交互环境无法确认时会以状态码 2 退出。自动化脚本可对已核查的工作区显式加 `--trust-project`。

```bash
java -jar target/lavendercode-1.0-SNAPSHOT-jar-with-dependencies.jar --config /path/to/config.yaml --trust-project
```

`--config` 只指定并信任这份模型配置。工作区有其他上述入口时仍需确认。使用者自己的全局配置仍按原路径加载。启动确认不能替代操作系统隔离或工具执行审批。

---

## 配置说明

主配置文件：`config.yaml`（模板见 `config.yaml.example`）。

### Provider

```yaml
providers:
  - name: deepseek              # 可选显示名
    protocol: openai            # anthropic | openai
    model: deepseek-chat
    base_url: https://api.deepseek.com
    api_key: your-key-here
    thinking:                   # Anthropic thinking（可选）
      enabled: false
      budget_tokens: 4000
    context_window: 128000      # 可选；省略则 Anthropic 200K / OpenAI 128K
```

配置多个 Provider 时，启动会交互选择。选中的 Provider 用于主对话及默认继承的子任务。给需要单独路由的 Provider 设置唯一的 `name`，见下文「子 Agent」。

### Options

只需填写要覆盖的选项。例如仅配置 `options.command_execution_enabled: true` 时，文件超时仍为 30 秒，命令超时仍为 120 秒。表中 6 个数值项省略或为 `null` 时使用各自默认值，显式写成 0 或负数会在加载时报出对应字段。默认关闭 Shell。

| 键 | 默认 | 含义 |
|----|------|------|
| `max_tokens` | `4096` | 单次生成上限 |
| `system_prompt` | `""` | 自定义系统指令 |
| `tool_system_enabled` | `true` | 是否启用工具 |
| `command_execution_enabled` | `false` | 是否允许 Shell（谨慎开启） |
| `command_timeout_seconds` | `120` | 命令超时（秒） |
| `file_operation_timeout_seconds` | `30` | 文件操作超时 |
| `read_file_max_lines` | `2000` | 读文件行数上限 |
| `command_output_max_chars` | `30000` | 标准输出和错误输出各自保留的字符数，另加截断标记 |
| `search_max_results` | `200` | Glob/Grep 结果上限 |
| `enable_sub_agent_background` | `true` | 子 Agent 后台能力 |
| `max_concurrent_subagent_requests` | `4` | 同一协调器下子 Agent 同时打开的模型流上限 |
| `task_history_limit` | `128` | 跨本地会话保留的最近终态任务数，也用于任务通知窗口 |
| `coordinator_mode` | `false` | Coordinator 模式（需环境变量双锁） |
| `fork_teammate` | `false` | Fork 派生队友相关 |

启用 Coordinator 需要同时设置 `options.coordinator_mode: true` 和环境变量 `LAVENDERCODE_COORDINATOR_MODE=true`。环境变量也接受 `1` 和 `yes`。

---

## 终端操作

### 快捷键

| 操作 | 按键 |
|------|------|
| 发送消息 | Enter |
| 换行 | Alt+Enter（部分终端也可用 Ctrl+J） |
| 移动输入光标 | ← / → |
| 跳到当前行首 / 行尾 | Home / End |
| 删除光标左侧 / 右侧字符 | Backspace / Delete |
| 取消当前请求 / HITL 拒绝 | Esc |
| 切换权限模式 | **Shift+Tab** |
| 退出 | Ctrl+D（空输入）或 `/exit` |
| `/` 命令补全 | ↑↓ 选择，Enter/Tab 确认，Esc 取消 |

### 内置斜杠命令

| 命令 | 别名 | 说明 |
|------|------|------|
| `/help` | | 显示命令列表 |
| `/clear` | | 清空对话并开启新会话 |
| `/compact` | | 手动压缩上下文 |
| `/exit` | `/quit` | 退出 |
| `/plan` | | 进入计划模式（仅只读工具） |
| `/do` | | 退出计划模式并注入「按计划执行」 |
| `/resume` | | 从历史会话恢复 |
| `/continue` | | 继续当前会话的中断任务，核查结果待确认的操作后可使用 `/continue --checked` |
| `/diff` | | 查看最近任务的文件变更 |
| `/export-patch [路径]` | | 导出最近任务的 Git 补丁，省略路径时保存到会话目录 |
| `/undo` | | 撤销最近任务记录的文件变更 |
| `/review` | | 请求 AI 审查近期代码变更 |
| `/session` | | 显示当前会话 ID / 存档路径 |
| `/status` | | 模式、工具、模型，以及当前任务和本次会话的 Token 明细与上报次数 |
| `/memory` | | 已加载记忆文件列表 |
| `/permission` | | 当前权限模式 |
| `/hooks` | | 已加载 Hook 规则 |
| `/worktree` | | 管理 Git Worktree（见下文） |
| `/team` | | 管理 Agent Team（见下文） |

Skills 会额外注册为 `/<skill-name>`（帮助里带 `[skill]` 标记）。

---

## 工具能力

`tool_system_enabled: true` 时，Agent 可调用：

| 工具名 | 作用 |
|--------|------|
| `read_file` | 按行号读取。`offset` 从 1 开始，显式 `limit` 也不能突破配置上限 |
| `write_file` | 写入 / 创建文件 |
| `edit_file` | 唯一匹配原文替换 |
| `search_file` | Glob 按路径模式搜文件 |
| `search_content` | Grep 按内容搜代码 |
| `execute_command` | 执行 Shell（需 `command_execution_enabled`） |
| `Agent` | 启动子 Agent / Team 队员 |
| `TaskList` / `TaskGet` / `TaskStop` | 后台任务管理 |
| `SendMessage` | 向后台任务续派消息 |
| `TeamCreate` / `TeamDelete` / `TeamSendMessage` / `TeamTask*` | Agent Team（运行时注册） |

MCP 工具命名：`mcp__<server>__<tool>`。

权限规则使用本地工具的友好名 `Bash`、`Read`、`Write`、`Edit`、`Glob`、`Grep`。Agent 和团队工具使用上表的原名。

OpenAI 兼容流为每个请求单独维护工具调用状态。同一帧可以同时携带文本、多个工具片段和用量信息。收到 `finish_reason: "tool_calls"` 后，解析器按 `index` 顺序交付完整调用。缺少结束标记、调用身份冲突或参数 JSON 无效会使这批工具调用失败。

- 读取普通文件时按 8,192 个字符分块解码，按行输出，每次预览最多 262,144 个 Java 字符单元。超出时保留完整行和分页信息。首行单独放不下时返回 `LINE_TOO_LONG`，可缩小检索范围或跳到下一行。为保留总行数，正常分页仍会扫描到文件末尾。
- 同一批连续只读请求最多同时执行 8 个，按原顺序回填。遇到写入或未开放的工具，先等待前面的读取结束。主循环和子 Agent 在正常结束前还会检查空白输出、重复调用 ID、参数冲突、重复 JSON 键及未闭合的调用。无效批次不会交给工具执行。
- 仅由 `read_file`、`search_file`、`search_content` 组成的批次，按顺序比较工具名、参数和结果，忽略变化的调用 ID。连续 4 次相同，或长度为 2、3 的序列重复 3 遍，主循环以 `NO_PROGRESS` 暂停，子任务以 `LIMIT_REACHED` 停止。同批连续失败 3 次另行处理。命令、写入、外部轮询不计为重复读取。主循环仍以 120 轮兜底。

---

## 高级功能用法

### 1. 权限系统

工具执行前先核对当前会话或角色公开的工具集合、调用参数和队员身份。通过后依次检查黑名单、项目文件路径、权限规则和模式默认行为，需要确认时交给用户（HITL）。文件路径检查只约束相应的文件工具。Shell、Hooks 和外部 MCP 服务仍在各自的运行环境中执行。

文件工具会解析项目根目录和目标路径中已有部分的真实路径，拒绝指向项目外的链接和无法解析的链接。创建新文件时也会检查已有的父目录。文件名和内容搜索会跳过遍历中遇到的符号链接和 Windows 目录联接。检查发生在执行前，无法防止其他进程在检查后替换文件或目录。处理不可信仓库时仍需使用独立的受限环境。

**模式：** `default` / `acceptEdits` / `plan` / `bypassPermissions`（子 Agent 另有 `dontAsk`）

**配置文件（优先级：local > project > user）：**

- `.lavendercode/permissions.local.yaml`
- `.lavendercode/permissions.yaml`
- `~/.lavendercode/permissions.yaml`

```yaml
defaultMode: default   # acceptEdits | plan | bypassPermissions | dontAsk
rules:
  - "Bash(git *)": allow
  - "Bash(=rm -rf /)": deny
  - "Write(*.env)": deny
  - "Agent(=explore)": allow
  - "TeamDelete(=demo)": deny
```

模式前缀：`=` exact、`~` regex、`!` not，默认 glob。HITL 可选择「允许本次」「在当前对话中允许」或「拒绝本次」。当前对话的授权只在内存中保存。同一 Agent 在相同权限模式、工作目录和工具参数下可复用授权。执行 `/clear`、成功恢复会话或退出程序时，授权失效。

Agent、任务和团队工具的规则匹配字段如下。同一配置层内拒绝规则优先。默认模式下，表中的查询工具无需确认，其余操作需要确认，显式规则可以改变默认行为。

| 工具 | 规则匹配字段 | 分类 |
| --- | --- | --- |
| `Agent` | 优先使用 `subagent_type`。省略时普通委派匹配 `fork`，团队委派默认匹配 `general-purpose`，启用 `fork_teammate` 后匹配 `fork` | 委派 |
| `TaskList` / `TaskGet` | 空字符串 / `task_id` | 只读 |
| `TaskStop` / `SendMessage` | `task_id` / `name` | 任务操作 |
| `TeamTaskList` / `TeamTaskGet` | 规范化的团队名 | 只读 |
| `TeamCreate` / `TeamDelete` / `TeamTaskCreate` / `TeamTaskUpdate` / `TeamSendMessage` | 规范化的团队名 | 团队操作 |

### 2. Skills

放置目录（项目覆盖用户）：

- `~/.lavendercode/skills/<name>/`
- `.lavendercode/skills/<name>/`

格式：`SKILL.md`（YAML frontmatter）或 `skill.yaml` + `prompt.md`。

常用元数据：`name`、`description`、`whenToUse`、`allowed_tools`、`mode`（`inline`|`fork`）、`fork_context`（`none`|`recent`|`full`）。

输入 `/<name> [args]` 调用，正文可用 `$ARGUMENTS`。请将审核过的技能放进上述本地目录，重启后加载。GitHub 远程下载尚未实现，当前未向模型注册 `install_skill`。

### 3. MCP

配置路径（注意大小写 `.LavenderCode`）：

- `~/.LavenderCode/config.yaml`
- `<项目>/.LavenderCode.yaml`

```yaml
mcp_servers:
  github:
    type: stdio
    command: npx
    args: ["-y", "@modelcontextprotocol/server-github"]
    trusted_read_only_tools: [get_issue]  # 示例，填入已审阅的远端原名，默认为空
    env:
      GITHUB_TOKEN: ${GITHUB_TOKEN}
  remote:
    type: http
    url: https://example.com/mcp
    headers:
      Authorization: Bearer ${TOKEN}
```

`tool_system_enabled` 开启时才发现服务。所有服务共用 30 秒启动预算，最多 8 个并发连接。每个服务最多读 64 页、1,024 个工具。重复游标或无效批次不会留下半套注册结果。名称冲突时保留原工具，关闭时只移除本次注册的对象。

- 服务端的 `readOnlyHint` 只是提示。远端工具原名还需在本地 `trusted_read_only_tools` 中精确列出，才按只读处理。其余按有副作用的命令走权限流程，是否需要人工确认由权限模式和规则决定。
- SDK 支持的嵌套输入约束会随工具定义传给模型，调用前用同一份 JSON Schema 校验。无效输入返回 `INVALID_PARAMETER`，不会发送。仅允许本地片段引用，含外部引用或不支持的嵌套标识的服务可能无法注册。
- stdio 进程只继承必要的系统环境和显式配置的 `env`。需要单独提供业务凭据。SDK 异常不直接回显原始消息，远端主动返回的文本仍可能进入模型上下文。只接入可信服务，并使用最小权限凭据。

### 4. 记忆与项目指令

| 路径 | 用途 |
|------|------|
| `LAVENDERCODE.md` | 项目指令（支持 `@include`） |
| `.lavendercode/LAVENDERCODE.md` | 项目级指令 |
| `~/.lavendercode/LAVENDERCODE.md` | 用户级指令 |
| `.lavendercode/memory/`、`~/.lavendercode/memory/` | 长期记忆（`MEMORY.md` 索引 + 笔记） |
| `.lavendercode/sessions/` | 会话 JSONL 存档 |

约每 5 轮或用户说「记住」等会触发记忆更新。用 `/memory` 查看，`/resume` 恢复历史会话。启动时清理超过 30 天的会话，保留未完成、有待核查操作、检查点不完整或无法安全读取的记录。无检查点的旧存档仍按原规则过期。

#### 修改后如何判断任务完成

普通文本回答在界面显示“回答结束”。有任务证据并满足验收规则时才显示“验收通过”。模型说“已修复”不会改变判定。识别测试日志时，明确的构建失败、冲突的通过与失败摘要以及无法确认实际执行的结果都无法单独证明通过。

纯问答可以直接结束。修改文件后，主任务需要在工作区内通过一次有效测试。比如，测试通过后子 Agent 又改了代码，旧结果就会过期。即使 Maven 显示 `BUILD SUCCESS`，本次运行没有执行测试、全部跳过或只有旧报告时，终端仍显示「待验证」。失败时显示「验证未通过」。用 `/continue` 恢复进度，按提示检查改动、修复并重测。

| 检查项 | 如何判断 |
|---|---|
| 文件变更 | 直接编辑比较目标文件内容。命令、允许写入的 MCP 工具及子 Agent 调用前后比较工作区快照。新增、删除、重命名和内容变化都会使旧验证失效，内容相同的重复写入无需重测。 |
| 测试结果 | 命令须正常退出，且能确认至少执行了一项未跳过的测试。只收集测试、空跑、报告损坏、测试失败或验证期间文件又发生变化，均不能完成验收。 |
| 测试范围 | 有项目描述文件时，Maven 和 Gradle 检查本次新增或更新的 XML 报告。改动所属的模块都要有执行记录，单测另一个模块无法验收。 |
| 最终核对 | 结束前再核对工作区内容，拦截检测到的延迟写入。恢复任务后先前验证过期。任务证据会列出改动路径、命令、目录、判定原因和可确认的执行数量。 |

默认不自动运行命令。信任项目和构建脚本后，可在 `config.yaml` 中合并以下设置。已有 `options` 时把选项写到同一段中。

```yaml
options:
  command_execution_enabled: true
verification:
  command: "mvn -o test"
  max_checks: 2
```

- 配置了 `verification` 后，只认任务根目录下与 `command` 一致的有效记录。工具批次成功且检测到需要重测的改动时，尝试补跑一次。失败日志或验收未通过的原因会返回给模型，方便定位后修复再测。每次运行最多自动执行 `max_checks` 次，默认 2 次，范围 1 到 5。`/continue` 开始新的运行。
- 自动测试走正常的权限、Hooks、超时和检查点流程。计划模式、禁用命令或工具不可用时不自动执行。被拒绝后会暂停。超时或结果不明时先检查实际影响，`/continue --checked` 只确认你已核查操作，仍需通过新的验证。
- [自动验证命令清单](src/main/java/com/lavendercode/core/config/VerificationConfig.java) 限定了 Maven、Gradle、npm、pnpm、Yarn、Go、Cargo、.NET、pytest 和 unittest 的固定命令。不接受拼接命令。Go 推荐使用 `go test -v -count=1 ./...`，仅有 `ok` 或命中缓存无法确认本次执行数量。
- Maven 默认读取 `target/surefire-reports`，`verify` 也读取 `target/failsafe-reports`。Gradle 读取 `build/test-results/test`。其他运行器使用本次输出中的测试摘要。自定义报告目录、非标准输出或快照超限时，可能需要人工核查。检查只能确认模块内有测试执行，无法保证具体改动被断言覆盖。
- 快照优先复用 Git 变更记录，非 Git 工作区按内容扫描普通文件。常见构建产物、依赖目录和日志不计入间接改动。工作区外、独立 Worktree、忽略文件及最终核对之后的异步写入仍需单独检查。

如果只改了工作区内的 Markdown 文档，没有设置固定验证命令，也没有运行过测试，可以让助手用 `read_file` 从第一行完整回读每份改动后的文件。截断的读取或回读后再次修改都不算通过。终端会单独标明「文档已完整回读」，这种检查只确认读到当前版本。

持久化会话会在对应目录保存 `task-progress.json`。验证记录包含命令、工作目录、判定结果、执行数量，以及可获取的文件版本标识 `inputId` 和报告标识 `reportId`。标识由文件内容摘要和报告元数据分别计算，只有控制台摘要时使用输出摘要。用 `/resume` 找回中断的任务，再用 `/continue` 从已记录的进度继续。

Git 工作树内的持久化任务可以用 `/diff` 查看最近一轮任务记录的普通文件变更。用 `/export-patch my-task.patch` 导出完整补丁，然后在目标工作树根目录运行 `git apply -p2 my-task.patch`。`/undo` 恢复写入和编辑工具修改的文件，保留任务开始前的文件内容以及 Git 暂存区。相关文件后来又被修改、Git 分支或提交发生变化、或记录不完整时，撤销会被拒绝。

记录覆盖 Git 已跟踪和未被忽略的普通文件，单次快照最多 64 MiB。Shell 等通用工具执行期间观察到的工作树变更可以查看和导出，由用户核对后恢复。Git 提交、暂存区操作和仓库外部副作用需要单独处理。

#### 工具超时、取消和错误处理

任务停止时，调度器会阻止后续调用，通知执行线程中断，并给工具最多 500 毫秒清理资源。内置 `write_file` 和 `edit_file` 在开始修改前检查取消信号和截止时间。已进入系统写入的操作、已发送的远程请求和忽略中断的第三方工具仍可能产生副作用。先核查文件或外部系统，避免直接重试。

| 结果 | 处理方式 |
|---|---|
| `CANCELLED` | 执行前取消或只读调用取消 |
| `CANCELLED_UNCERTAIN` | 已启动的有副作用操作被取消，需确认实际影响 |
| `TIMEOUT` | 达到时限或工具明确报告超时。写操作超时会暂停当前任务 |
| `INVALID_PARAMETER` / `PERMISSION_DENIED` | 修正参数或遵守授权范围 |
| `COMMAND_FAILED` | 直接测试命令明确失败时，可依照诊断继续修复。其他有副作用命令失败时先暂停核查 |
| `TOOL_ERROR` | 工具发生其他执行错误，保留异常原因。有副作用时先核查 |
| `MCP_ERROR` / `MCP_TOOL_ERROR` | 远程调用异常或服务端返回错误。有副作用的调用暂停并跳过同批后续操作 |
| `SKIPPED_AFTER_UNCERTAIN` | 前一操作结果待核查，本批剩余调用未执行 |

`execute_command` 运行非交互命令，关闭标准输入，并发读取正常输出和错误输出。超出上限后保留开头和结尾，持续读取到流结束。超时或取消时尝试终止可见的子进程和 Shell，已脱离进程树的程序可能仍在运行。**命令日志可能进入模型上下文，请避免输出密钥和其他敏感数据。**

启用编辑工具后，连续重复读取、编辑匹配失败、权限拒绝和临近轮次上限时，主循环会给模型一次临时提示。提示不写入历史，也不会自动批准调用。编辑统一使用 CRLF 的文件时可传入 LF 片段，替换后保留 CRLF。重叠匹配视为不唯一。

### 5. Hooks

配置：`~/.lavendercode/hooks.yaml` 或 `.lavendercode/hooks.yaml`。

用 `/hooks` 查看规则。已实现 `shell`、`prompt` 和 `http` 动作，`subagent` 动作只会记录提示并跳过。可在 `PreToolUse` 或 `UserPromptSubmit` 设置同步规则拦截操作，方法是让 Shell 返回退出码 2，或让 HTTP 返回 `{"decision":"block"}`。

Shell 钩子从标准输入接收 JSON，也可以不读取输入直接退出。拦截原因优先取标准错误输出，其次取标准输出，每个流最多保留前 16 KiB。钩子超时或执行异常时会记录错误并继续执行，请同时配置权限规则来限制敏感操作。

### 6. 子 Agent

通过 `Agent` 委派时需要 `prompt` 和 `description`。内置的 `explore` 和 `plan` 只开放文件读取和搜索，在团队中还可查询本团队任务并发送消息。`general-purpose` 适合需要修改文件的工作。角色定义在 [builtin](src/main/resources/subagent/builtin/)。

自定义角色目录：

- `~/.lavendercode/agents/`
- `.lavendercode/agents/`

角色采用 Markdown 和 YAML frontmatter。正文作为角色指令追加到系统提示中。项目中的角色可能影响请求内容，请先审阅来源和工具范围。

角色的 `model` 可写 `inherit`、`haiku`、`sonnet`、`opus` 或自定义别名（如 `alias:review`）。`Agent` 调用可用前四种值覆盖角色默认值。模型别名通过主配置的顶层 `subagent_models` 指向 Provider 名称。例如，已配置名为 `fast` 的 Provider 时可以这样写。

```yaml
subagent_models:
  haiku: fast
  review: fast
```

未配置映射时沿用主模型并提示。映射目标不存在或重名时拒绝加载配置。角色不能直接指定地址或密钥。映射到其他服务会把子任务上下文交给该服务，请先核对数据范围。续派保留原角色和模型选择，团队队员使用 `TeamSendMessage`。

用 `TaskList` 和 `TaskGet` 查询任务，用 `SendMessage` 给已完成的后台任务续派消息。允许后台执行时，普通前台子 Agent 可按 Esc 转入后台并返回任务 ID。声明 Worktree 隔离的前台任务不自动转交后台。`TaskStop` 发出协作式取消请求，已写入的内容不会自动撤销。

**后台任务按发起会话隔离。** `/clear` 会切换会话，旧任务继续运行。`TaskList`、`TaskGet`、`TaskStop` 和 `SendMessage` 只处理当前会话的任务，同名任务互不影响。保留窗口内已排队和稍后到达的结果都留在原会话。同一进程内用 `/resume` 回到原会话，下一轮对话可取回尚未投递的通知，每条只投递一次。恢复失败时保留原会话。后台线程和内存通知不会随进程重启恢复。

后台状态包括 `RUNNING`、`COMPLETED`、`FAILED`、`TIMED_OUT`、`LIMIT_REACHED`、`CANCELLED`、`TRUNCATED`、`FILTERED` 和 `INCOMPLETE`。普通续派要求同名任务中最近一次已成功结束且保留对话。

前台、后台和队员共用子 Agent 请求配额。按轮获取名额，流关闭后先释放，再执行工具，避免父任务等子任务时占住模型名额。排队取消不会计为模型请求。子任务超出目标模型的估算上下文时会提示拆分。`/status` 可见进行中、峰值和近似排队数。这个上限只管在途子请求，任务总数、主 Agent、摘要及每分钟 Token 另算。

运行中的任务保留取消标识。已结束任务按完成次序淘汰，过期后无法续派。任务通知保留文本预览和去重 ID，窗口内按发起会话投递，单轮最多 16,384 个字符单元，超出后延到下一轮。`/status` 显示未投递就过期的数量。消息中的标签会转义，模型仍需把外部输出当成数据，应用仍会独立检查工具权限。

主循环和子 Agent 都检查模型的结束原因。OpenAI 兼容接口的 `length`、Anthropic 的 `max_tokens` 等标记输出截断。拒绝、过滤以及无法识别的结束原因也会停止任务。即使随后收到正常的流结束标记，也不会执行这一轮的工具调用、自动重试或标记完成。仍会统计已上报的用量。主任务截断时保留已有回答片段，可用 `/continue` 接着处理。过滤或拒绝时不把回答片段写入历史。

`/status` 按主请求、主请求重试、子 Agent、上下文摘要、记忆更新统计使用量，子 Agent 另按角色和实际模型展示。每次调用取最后一份累计用量，输入已经包含缓存部分。未上报的请求会单独标出，显示的 Token 仅包含已知部分。前台转后台不会重复计数。新任务重置任务计数，`/continue` 沿用原计数，`/clear` 或成功恢复会话后重新累计。统计保存在内存中，不回填历史账单。

#### 首段文字与提示缓存

- `/status` 按当前任务和本次会话分别保留最近 256 次结束的计时请求。从调用 Provider 前开始，用单调时钟测到首个非空白正文事件（TTFT）和首个工具事件。思考片段不算正文，只有工具的请求不记为 0 毫秒。P50/P95 按各自有效样本的最近秩计算。分母含开启失败的尝试，摘要单独汇总用量，不进入这个延迟窗口。排队、用户输入、终端绘制不在计时内。
- 每轮第一段可见正文立即送往渲染队列，之后按 50 ms 合并。收到工具事件或结束信号前按序刷新。在途批次交付完成后才显示结束。
- 固定提示放在前面，同一组工具按名称、属性和必填字段稳定排序。OpenAI 兼容接口优先读 `prompt_tokens_details.cached_tokens`，缺失时读取 DeepSeek 的 `prompt_cache_hit_tokens`。Anthropic 的普通输入、缓存写入和读取先归一化为完整输入。整个客户端只观察服务商返回的统计，不管理 GPU 上的 KV 张量。
- 例子中 3 个请求的输入分别为 100、100、300，只有第一个和第二个返回缓存明细，读取为 70、0。此时显示 `缓存读取 70/200 (35.0%)`、`缓存明细 2/3`。未上报和零命中分别统计。命中比例不能直接换算为费用或端到端延迟改善。

### 7. Agent Team

发给负责人的新汇报带有会话标识，切换会话后不会触发其他会话自动回复。没有归属标识的旧邮件保留在邮箱中。团队定义、共享任务和工作目录仍按项目管理。

主会话可通过 `TeamCreate` 建队，调用带 `teamName` 的 `Agent` 启动队员。派队员需要在 Git 仓库根目录运行并可创建 Worktree。队员名应唯一，`lead` 保留给负责人。

- 普通主会话隐藏共享任务和消息工具。启用 Coordinator 后，负责人可使用 `TeamTaskCreate`、`TeamTaskList`、`TeamTaskGet`、`TeamTaskUpdate` 和 `TeamSendMessage`。
- 队员只能操作所属团队，可省略 `teamName`。队员默认使用 `dontAsk`，仍受角色工具列表和显式拒绝规则限制。请在授权派发任务前核对角色和工作范围。
- 设置 `planModeRequired: true` 时，队员在获批前只能查询或发送消息。负责人通过 `TeamSendMessage` 发送 `type: plan_approval_response` 和 `payload: {"approve":true}` 后，队员可使用本角色允许的工具，仍需通过权限管道。

用户可以在终端运行以下管理命令。

```text
/team list
/team info <name>
/team delete <name> [--force]
/team kill <member>
```

**`--force` 只请求停止可确认归属的队员，不能丢弃代码。** `TeamDelete` 与 `/team delete` 先检查所有成员。仍在运行、工作区正在使用、存在未提交或被忽略的文件、提交未合入当前项目 HEAD、路径与分支不匹配，或无法确认状态时，会保留团队记录并提示原因。先保存、合并或移走要保留的内容，再重试。Git 拒绝移除时会停止清理，不会递归强删工作区。成员会话由正常会话清理流程处理。

若已单独确认某个成员的改动及分支可以丢弃，才使用 `/worktree remove team-<团队名>/<成员名> --discard`。该操作会强制移除工作区并删除对应分支。随后再删除团队。

当前只实现 `in-process` 后端。tmux 与 iTerm2 仅有环境检测，命中时可能导致建队失败。在这类环境中启动前请设置 `LAVENDERCODE_TEAM_BACKEND=in-process`。PowerShell 可用 `$env:LAVENDERCODE_TEAM_BACKEND = "in-process"`。

### 8. Worktree 隔离

需在 git 仓库根目录下使用：

```text
/worktree create <slug>
/worktree list
/worktree enter <slug>
/worktree exit [--remove] [--discard]
/worktree remove <slug> [--discard]
```

目录为 `.lavendercode/worktrees/`。角色可声明 `isolation: worktree` 自动隔离。默认保留含有修改、未跟踪或被忽略文件的工作区。

### 9. 上下文压缩

- 大工具结果落盘预览
- 逼近上下文窗口时自动九段摘要
- `/compact` 手动压缩
- `prompt_too_long` 时仅在紧急压缩成功后重试一次
- 由 `context_window` 驱动触发频率

自动压缩预算包括历史、系统提示、环境、提醒、工具定义和输出预留。默认 128,000 窗口、4,096 输出时，触发线为 95,000。小窗口按比例预留，输出上限较大时优先为真实上限留空间。上次用量已含提示与缓存，新增内容按 UTF-8 字节权重近似估算，避免中文按纯 ASCII 字符数折算。压缩后重建基准。估算值与实际分词有误差。

摘要请求和恢复内容都按预算筛选。优先保留当前用户要求和完整的工具调用及结果。摘要为空、截断、传输失败或最新要求单独就超出预算时，保留原历史。固定提示、工具及输出预留已经占满窗口时会提示调整配置。界面单列摘要请求含重试的已知用量。

---

## 旁路配置与数据目录

| 路径 | 用途 |
|------|------|
| `config.yaml` | 主配置（Provider / Options） |
| `~/.LavenderCode/`、`.LavenderCode.yaml` | MCP（注意大写） |
| `~/.lavendercode/permissions*.yaml`、`.lavendercode/permissions*.yaml` | 权限规则 |
| `~/.lavendercode/hooks.yaml`、`.lavendercode/hooks.yaml` | Hooks |
| `LAVENDERCODE.md` 及 `.lavendercode/` / `~/.lavendercode/` 下同名文件 | 项目/用户指令 |
| `~/.lavendercode/skills/`、`.lavendercode/skills/` | Skills |
| `~/.lavendercode/agents/`、`.lavendercode/agents/` | 子 Agent 角色 |
| `~/.lavendercode/teams/` | 团队配置、共享任务及邮箱 |
| `~/.lavendercode/memory/`、`.lavendercode/memory/` | 长期记忆 |
| `.lavendercode/sessions/` | 会话存档 |
| `.lavendercode/worktrees/` | Worktree 目录 |

---

## 测试与构建

在项目根目录使用完整 JDK 21 或更高版本和 Maven。单元测试与集成测试使用本地样本、临时目录和模拟 HTTP 服务，不需要配置真实模型。Git 相关测试需要本机可执行 `git`。

```bash
mvn verify
```

`mvn verify` 会测试并打包。需要从空构建目录验证时，先保存 `target/` 下想保留的评测报告，再运行 `mvn clean verify`。Surefire 的逐类结果在 `target/surefire-reports/`。Windows 上部分符号链接测试会跳过，可在 Linux 或 macOS 的原生文件系统上补跑。

以下命令可在 Windows PowerShell 中单独复跑关键回归测试。

```powershell
mvn "-Dtest=AgentPermissionIntegrationTest,ReActLoopPermissionTest,SubAgentLoopRunnerTest,ToolFilterTest,OpenAIIntegrationTest,ReadFileToolTest,WriteFileToolTest,BenchmarkTest,SandboxLayerTest,GrepToolTest,WorktreeManagerTest,InputSystemTest,TerminalKeyReaderEofTest" test
mvn "-Dtest=ToolExecutionSafetyTest,ExecuteCommandToolTest,TaskEvidenceTest,EditFileToolTest,ReActLoopTest,TokenEstimatorTest,RecentTailSelectorTest,CompactionServiceTest,DefaultContextManagerTest,BenchmarkTest" test
mvn "-Dtest=TeamDeletionSafetyTest,TeamManagerTest,SubAgentOutcomeTest,TaskAcceptanceTest,SubAgentRoutingTest,AgentUsageAccountingTest" test
mvn "-Dtest=TaskSessionIsolationTest,VerificationEvidenceTest,VerificationSummaryTest,TaskChangesTest,ModelStopTest,OptionDefaultsTest" test
mvn "-Dtest=StartupTrustTest,McpContractTest,McpBoundaryTest,LoopIntegrityTest,ProviderTimingTest,UsageLedgerTimingTest,ReminderBoundaryTest,SubAgentConcurrencyTest" test
```

### 运行保护与首段文字的离线对照

以下是 2026-12-30 用同一组回放程序对比 `10aa1e9` 和本轮实现的结果。两个版本各跑 3 次，表中的行为计数为每次的结果，三次一致。模型事件、读写和子请求使用固定脚本，执行的是实际循环、调度器、状态统计与日志解析器。全程无需模型密钥。

| 检查项 | `10aa1e9` | 本轮 | 核对方法 |
|---|---:|---:|---|
| 同一读取 A 无变化 | 120 轮 | 4 轮 | 每轮更换调用 ID，仍能识别重复 |
| 交替读取 AB / 循环读取 ABC | 120 / 120 轮 | 6 / 9 轮 | 每轮改文件路径且不重复的对照均运行 120 轮 |
| 两种畸形参数触发模拟写入 | 2 次 | 0 次 | 重复键、尾随第二个 JSON 值，合法对照两版均写入 1 次 |
| 可修改状态的远端工具报错后，继续执行同批写入 | 1 次 | 0 次 | 后续动作应暂停，先核对前一个操作 |
| 空白回答误判正常结束 | 3/3 | 0/3 | 空串、空格、换行 |
| 冲突日志误判通过 | 5/5 | 0/5 | Go、Python unittest、.NET、CTest、Maven 各 1 条 |
| 连续读取 / 子任务模型请求的在途峰值 | 32 / 32 | 8 / 4 | 每组发起 32 个，均完成 32 个。两个峰值属于不同调度范围 |
| 160 个已结束任务的保留条数 | 160 | 128 | 运行中的任务不按此上限淘汰 |
| 8,192 窗口的单参数压缩阈值 | −24,808 | 4,779 | 传入最大输出 4,096 后，本轮实际阈值为 2,731 |

[RuntimeGuardProbe.java](scripts/benchmarks/RuntimeGuardProbe.java) 还会验证 `/status`。三条模拟请求中仅一条有正文、一条有工具事件、一条只有思考，两个延迟指标各有 1/3 的有效样本。总用量为 500 输入加 5 输出，缓存读取为 70/200，明细覆盖 2/3 次。这个样例只验证统计口径。

[FirstTextProbe.java](scripts/benchmarks/FirstTextProbe.java) 计量**模拟流交出首段正文至开始向渲染队列提交文本事件**的耗时。首段直接刷新，后续仍合并。Windows 11、JDK 23.0.2，按旧新、新旧、旧新交替启动独立 JVM，每次预热 5 轮再计 20 轮，每版共 60 个样本。合并各版原始纳秒值后分别排序，取第 30、57 个值。

| 计时范围 | `10aa1e9` | 本轮 |
|---|---:|---:|
| 本地首段文字入队 P50 | 54.4639 ms | 0.1264 ms |
| 本地首段文字入队 P95 | 63.8776 ms | 0.2447 ms |

计时程序在临时目录运行。若出现 `not a git repository` 的 Worktree 提示，表示该目录未启用工作树功能，核对进程退出码与输出的 `samples` 即可。该计时从首段正文出现后开始。`/status` 的 TTFT 从发起模型流请求前开始。两者都不包含最终屏幕绘制。绝对耗时随系统调度变化，未用作回归通过条件。上述离线结果无法推算模型修复率、线上提速或真实节费比例。

先执行 `mvn verify`，再从仓库根目录运行以下 PowerShell 命令。旧版本只需换用另一个目录构建的含依赖 JAR，并在第一个 `java` 命令末尾追加 `--observe`，同样重新编译这两个回放程序。默认模式会校验预期行为，不满足时返回非零退出码。

```powershell
$jar = 'target/lavendercode-1.0-SNAPSHOT-jar-with-dependencies.jar'
$classes = 'target/guard-probe'
javac --release 21 -proc:none -encoding UTF-8 -cp $jar -d $classes scripts/benchmarks/RuntimeGuardProbe.java scripts/benchmarks/FirstTextProbe.java
if ($LASTEXITCODE) { throw '回放程序编译失败' }
$cp = $classes + [IO.Path]::PathSeparator + $jar
java -cp $cp com.lavendercode.chat.terminal.RuntimeGuardProbe
if ($LASTEXITCODE) { throw '运行保护回归失败' }
java -cp $cp com.lavendercode.chat.terminal.FirstTextProbe
if ($LASTEXITCODE) { throw '首段文字采样失败' }
```

本轮 `mvn -o -B -ntp verify` 共执行 225 个测试套件、发现 1,270 项测试，相对 `10aa1e9` 净增 68 项。WSL2 Linux / JDK 21 全部通过。Windows / JDK 23 通过 1,267 项，跳过 3 项符号链接用例，涉及断链写入、搜索遇到链接和 Worktree 链接 `node_modules`。两套构建都无失败或错误。

### 多 Agent 离线回归

[AgentReliabilityProbe.java](scripts/benchmarks/AgentReliabilityProbe.java) 用固定事件流验证任务状态、验收判断、角色传递和用量统计。先运行 `mvn verify`，再从项目根目录执行。脚本使用临时目录和模拟 Provider，不读取本地模型配置，不访问模型接口。

```powershell
$jar = "target/lavendercode-1.0-SNAPSHOT-jar-with-dependencies.jar"
javac --release 21 -proc:none -encoding UTF-8 -cp $jar -d target/probe scripts/benchmarks/AgentReliabilityProbe.java
java -cp "target/probe;$jar" com.lavendercode.chat.terminal.AgentReliabilityProbe
```

Linux 和 macOS 把类路径分隔符 `;` 换为 `:`。默认遇到回归以非零状态退出。对比旧版时，可将同一份探针编译到独立目录，使用旧 JAR 运行并追加 `--observe`，只记录差异。

| 检查项 | `c55a793` | `40aaad6` |
|---|---:|---:|
| 正常、503、超时、断流、轮次耗尽，状态正确数 | 1/5 | 5/5 |
| 4 种异常中误报成功的数量 | 4 | 0 |
| 未验证、失败、通过、通过后再修改，判断正确数 | 1/4 | 4/4 |
| 子任务请求包含角色正文 | 0/32 | 32/32 |
| 32 次主请求，记录量 / 样本上报量 | 480/480 | 480/480 |
| 32 个并发子任务，记录量 / 样本上报量 | 0/480 | 480/480 |

每个版本独立运行 3 次，结果一致。每次请求模拟两条累计用量事件，最后一条上报输入 10、输出 5。这里只验证程序能否正确处理固定输入，无法推断真实任务成功率、节省费用或并发加速比。

### 任务验收离线对照

[TaskVerificationProbe.java](scripts/benchmarks/TaskVerificationProbe.java) 会新建临时 Maven 工程，实际执行文件写入、命令、子 Agent 和 JUnit 测试。模型的操作顺序由脚本固定，运行期间不会访问模型。请先运行一次 `mvn verify` 缓存项目依赖和插件，确保 `java`、`javac` 和 `mvn` 都在 PATH 中。

```powershell
$jar = "target/lavendercode-1.0-SNAPSHOT-jar-with-dependencies.jar"
javac --release 21 -proc:none -encoding UTF-8 -cp $jar -d target/verification-probe scripts/benchmarks/TaskVerificationProbe.java
java -cp "target/verification-probe;$jar" com.lavendercode.chat.terminal.TaskVerificationProbe
```

用同一份探针对比旧版时，换成旧 JAR 并追加 `--observe`。默认任何一项判定错误都会以非零状态退出。脚本在测试工程中使用 `mvn -o test`，不自动下载缺失的依赖。

| 场景 | `40aaad6` | 修复后实测 |
|---|---|---|
| 主任务直接把减法改错 | 自动测 2 次，报告失败 | 自动测 2 次，报告失败 |
| 命令把减法改错 | 只测 1 次，误报完成 | 自动测 2 次，报告失败 |
| 子 Agent 把减法改错 | 只测 1 次，误报完成 | 自动测 2 次，报告失败 |
| 项目中没有测试，构建成功 | 误报完成 | 保留待验证状态 |
| 第一次测试失败，修正后通过 | 正常完成 | 正常完成 |

前三个场景先验证 `5 - 3 = 2`，再把减号改为加号。每次由独立命令复测最终文件，确认实际值变为 8。最后一个场景反向操作，检查修好后可以正常完成。

**2026-12-29 离线对照**　两个版本各运行 3 轮，5 个场景的验收判断正确数从 **6/15 提升到 15/15**。自动运行测试的次数从 21 增加到 27，多出的 6 次全部用于命令或子 Agent 改动后的复测。外部独立复测未计入自动运行次数。

| 同期固定输入回归，每种组合重复 3 次 | `40aaad6` | 修复后 |
|---|---:|---:|
| `/clear`、`/resume` 各覆盖切换前和切换后完成，下一次请求夹带旧会话结果 | 12/12 | 0/12 |
| 同一会话正常收到结果 | 3/3 | 3/3 |
| 本地回放 `length`、`content_filter` 和 `max_tokens`，主任务与子任务误报完成 | 18/18 | 0/18 |
| 本地回放 `stop` 和 `end_turn`，主任务与子任务正常完成 | 12/12 | 12/12 |
| 只配置 `tool_system_enabled: true` 后实际写入文件成功 | 0/3 | 3/3 |

以下数字对应提交 `10aa1e9`。`mvn -o verify` 在 Linux 上通过 1,202 项，在 Windows 上通过 1,199 项、跳过 3 项符号链接测试。这些结果用于核对可重复的程序行为，无法推算真实模型的修复通过率。

## 代码修复评测

[评测器](scripts/benchmarks/Benchmark.java) 包含 **12 个历史缺陷和 [12 个构造题](scripts/benchmarks/fixtures.json)**。历史题覆盖会话、搜索、终端、权限、命令和跨文件修复等场景。基线要求旧代码可以编译且触发预期断言，参考实现通过同一组检查。请使用包含 `1ef8b89`、`755dc0a`、`6d16369`、`ef73c8e` 和 `7d99c39` 的完整 Git 历史。

**2026-12-25 历史题复测**使用 `deepseek-chat` 对原 3 题各运行 3 次。按原断言通过 4/9，增加无关目录反例后，同一批补丁通过 **3/9**。每题首次通过合计 1/3，没有题目连续三次通过。新增 9 道历史题只做了离线基线验证。[逐题结果、误判与限制](scripts/benchmarks/RESULTS-2026-12-25.md)

**2026-12-24 的一次实测**使用 `deepseek-chat`，每题一次，合计通过 13/15。历史缺陷通过 1/3，构造题通过 12/12，单题耗时中位数 5.045 秒。样本量有限，结果仅适用于本次条件。[逐题记录和失败分析](scripts/benchmarks/RESULTS.md)

### 离线验证

先运行 `mvn -DskipTests package`。在 Windows PowerShell 中执行以下命令，全量基线不调用模型。

```powershell
$cp = "target/classes;target/lavendercode-1.0-SNAPSHOT-jar-with-dependencies.jar"
$bench = "scripts/benchmarks/Benchmark.java"
java --class-path $cp $bench --baseline
# 列出 12 道历史题，或只校验最初 3 题
java --class-path $cp $bench --list --suite history
java --class-path $cp $bench --baseline --suite original-history
# 缺少 Git 历史时也可单独验证一道构造题
java --class-path $cp $bench --baseline --case retry-limit
```

在 macOS 或 Linux 上将类路径分隔符换成 `:`，并使用对应 shell 的变量赋值语法。

### 可选的真实模型评测

**使用前核对配置中的第一个 Provider、端点、样本和费用。** 采集会将任务说明、工具定义和工具返回的样本内容发送给该模型。每次任务最多 12 轮、180 秒，每轮最多生成 4096 Token。一次任务可涉及多次 API 请求。评测器使用独立会话和题目目录，仅提供读写、编辑和搜索工具，限制可见文件与可写目标。

```powershell
# 仅采集最初的 3 道历史题，每题一次。默认不编译模型的输出
java --class-path $cp $bench --collect config.yaml 1 --suite original-history

# 检查输出后，在隔离环境中将下方路径换成采集命令打印的报告目录
java --class-path $cp $bench --grade "target/benchmark-results/run-实际编号"
```

- `--baseline` 默认离线校验全部 24 题。`--collect` 和 `--config` 为兼容原预算，默认选择最初 3 道历史题及 12 道构造题，允许每题运行 1 到 5 次。三个入口均可追加 `--case <任务 ID>`、`--suite original-history`（原 3 题）或 `--suite history`（12 道历史题）。
- 可选的 `--compile-feedback` 放在重复次数后、选题参数前。开启后，每次保存成功都用独立 `javac --release 21 -proc:none` 检查题目文件，反馈最多 5 个编译错误位置和代码。不会在反馈阶段运行模型生成的程序，也不会向模型提供隐藏断言。仅在隔离环境里启用，反馈和后续修复可能增加耗时与 Token 消耗。
- `--grade` 读取同一目录下的 `report.json` 和各题输出，核对变更路径和采集时的文件摘要，重新验证基线、编译并运行验收程序，不再请求模型。缺少文件摘要的旧报告只比较变更路径。请在没有敏感凭据、限制联网和文件访问的环境里执行。Java 子进程的超时和内存限制无法替代操作系统隔离。
- 兼容入口 `--config config.yaml 1` 会在同一次运行中完成基线、采集和判分，适用于已隔离的受控环境。
- 仅当模型正常结束、没有触发范围拒绝、修改文件集合符合要求、Java 编译及独立断言都通过时才计为成功。采集阶段的 `PENDING` 表示尚未判分。接口失败或超时会保留已有记录并终止后续采集。
- 报告在 `target/benchmark-results/<运行目录>/report.json`。`summary` 汇总尝试次数、通过次数、首次通过题数和每次都通过的题数（`passedEveryRun`），`groups` 按题型统计。逐题查看 `toolErrors`、`denials`、`compileChecks`、`compileFailures`、轮数、调用、Token 和耗时。复判时使用当前断言并更新报告，若需比较新旧规则，请先复制整个运行目录。分享前请检查样本和编译产物。

## 项目结构

```
Lavendercode/
├── pom.xml
├── config.yaml.example
├── README.md
├── scripts/benchmarks/               # 历史缺陷、构造题及实测记录
├── src/test/java/com/lavendercode/   # 单元、集成与回归测试
├── src/main/java/com/lavendercode/
│   ├── LavenderCode.java              # 入口
│   ├── chat/session/                  # 会话持久化
│   ├── chat/terminal/                 # TUI / ReAct / 斜杠命令
│   └── core/
│       ├── anthropic|openai|provider|sse/
│       ├── tool|command|config|prompt/
│       ├── permission|context|hook|skill|mcp|memory/
│       ├── subagent|task|team|worktree|coordinator/
├── src/main/resources/subagent/builtin/
├── docs/current/modules/              # 各模块 PRD / 设计文档
└── docs/superpowers/{specs,plans}/    # 实现规格与计划
```

---

## 技术栈

| 项 | 值 |
|----|-----|
| 语言 / 构建 | Java 21、Maven |
| 主类 | `com.lavendercode.LavenderCode` |
| HTTP | OkHttp 4.12 |
| 配置 | Jackson YAML + Bean Validation |
| 终端 | JLine 3.26 |
| Markdown | flexmark |
| MCP | Model Context Protocol Java SDK |

---

## 更多文档

- 模块需求与设计：`docs/current/modules/<模块名>/`
- 实现规格与计划：`docs/superpowers/specs/`、`docs/superpowers/plans/`

---

> *Write code like poetry, and let the terminal bloom lavender.*
