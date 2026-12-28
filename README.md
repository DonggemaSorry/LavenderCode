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
| **计划模式** | `/plan` 只读规划，`/do` 切回执行 |
| **权限系统** | 五层闸门 + HITL；Shift+Tab 切换模式 |
| **Skills** | 从用户和项目目录加载本地技能，注册为 `/技能名` |
| **MCP** | 接入外部 MCP 工具（stdio / HTTP） |
| **记忆与指令** | `LAVENDERCODE.md` + 自动笔记 + 会话恢复 |
| **上下文压缩** | 自动压缩 + `/compact` 手动压缩 |
| **任务验收** | 修改后跟踪验证结果，失败或未验证时保留进度。可选自动执行测试 |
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
| `read_file` | 读取文件（带行号） |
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
    env:
      GITHUB_TOKEN: ${GITHUB_TOKEN}
  remote:
    type: http
    url: https://example.com/mcp
    headers:
      Authorization: Bearer ${TOKEN}
```

启动时自动连接；失败仅告警，不阻断主程序。

### 4. 记忆与项目指令

| 路径 | 用途 |
|------|------|
| `LAVENDERCODE.md` | 项目指令（支持 `@include`） |
| `.lavendercode/LAVENDERCODE.md` | 项目级指令 |
| `~/.lavendercode/LAVENDERCODE.md` | 用户级指令 |
| `.lavendercode/memory/`、`~/.lavendercode/memory/` | 长期记忆（`MEMORY.md` 索引 + 笔记） |
| `.lavendercode/sessions/` | 会话 JSONL 存档 |

约每 5 轮或用户说「记住」等会触发记忆更新。用 `/memory` 查看，`/resume` 恢复历史会话（约 30 天清理）。

#### 修改后如何判断任务完成

纯问答可以直接结束。主任务用 `write_file` 或 `edit_file` 成功写入后，需要在工作区内运行可识别的测试命令并成功退出。再次写入后，先前通过的验证会过期。即使模型说“已完成”，没有新验证、验证失败或只运行了测试收集命令时，修改仍保留为待处理，可用 `/continue` 继续。单独执行测试失败时也会保留进度。

默认不自动运行命令。信任项目和构建脚本后，可在 `config.yaml` 中合并以下设置，注意保留原有的 `options` 字段。

```yaml
options:
  tool_system_enabled: true
  command_execution_enabled: true
verification:
  command: "mvn -o test"
  max_checks: 2
```

- 配置了 `verification` 后，只认任务根目录下与 `command` 一致的成功记录。每批文件工具写入成功且仍缺少验证时，会尝试补跑一次。失败日志进入对话，模型可以按日志修复再测。每次运行最多自动执行 `max_checks` 次，默认 2 次，范围 1 到 5。`/continue` 开始新的运行。
- 自动测试走正常的权限、Hooks、超时和检查点流程。计划模式、禁用命令或工具不可用时不自动执行。被拒绝后会暂停。超时或结果不明时先检查实际影响，`/continue --checked` 只确认你已核查操作，仍需通过新的验证。
- 支持的固定命令包括 `mvn test`、`mvn verify`、`mvn -o test`、`mvn -o verify`、`./mvnw test`、`./mvnw verify`、`mvnw.cmd test`、`mvnw.cmd verify`、`gradle test`、`./gradlew test`、`gradlew.bat test`、`npm test`、`pnpm test`、`yarn test`、`go test ./...`、`cargo test`、`dotnet test`、`pytest`、`python -m pytest`、`python3 -m pytest` 和 `python -m unittest`。不接受拼接命令。
- 验证依据是工具记录、工作目录和退出码。它无法保证断言充分或确实发现了测试。Shell、MCP、子任务及外部程序产生的文件变更仍需人工检查，尤其要核对测试通过后是否又有改动。

持久化会话会在对应目录保存 `task-progress.json`。用 `/resume` 找回中断的任务，再用 `/continue` 从已记录的进度继续。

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
| `COMMAND_FAILED` | 命令明确返回非零退出码。可根据直接验证命令的输出继续修复 |
| `TOOL_ERROR` | 工具发生其他执行错误，保留异常原因。有副作用时先核查 |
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

后台状态包括 `RUNNING`、`COMPLETED`、`FAILED`、`TIMED_OUT`、`LIMIT_REACHED` 和 `CANCELLED`。模型报错、断流和轮次耗尽都会明确标出。普通续派只接受同名任务中最近一次已成功结束且保留对话的任务。

`/status` 按主请求、主请求重试、子 Agent、上下文摘要、记忆更新统计使用量，子 Agent 另按角色和实际模型展示。每次调用取最后一份累计用量，输入已经包含缓存部分。未上报的请求会单独标出，显示的 Token 仅包含已知部分。前台转后台不会重复计数。新任务重置任务计数，`/continue` 沿用原计数，`/clear` 或成功恢复会话后重新累计。统计保存在内存中，不回填历史账单。

### 7. Agent Team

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
- `prompt_too_long` 时紧急压缩重试
- 由 `context_window` 驱动触发频率

上下文大小以模型上次上报的用量为基准，输入包含缓存部分，只计算一次。没有可用基准时按每 3.5 个字符约 1 Token 估算，计入摘要、恢复信息、工具参数和工具结果。压缩完成后按保留内容重新估算。界面单独显示摘要请求上报的输入和输出 Token（含重试），缺失用量会标出。压缩前后估算值的差不能直接当作节省的费用。

近期历史保留完整的工具调用与结果，当前用户请求被挤出尾部时会单独保留。摘要为空、标签截断或流提前结束时，不用该摘要替换历史。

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
```

### 多 Agent 离线回归

[AgentReliabilityProbe.java](scripts/benchmarks/AgentReliabilityProbe.java) 用固定事件流验证任务状态、验收判断、角色传递和用量统计。先运行 `mvn verify`，再从项目根目录执行。脚本使用临时目录和模拟 Provider，不读取本地模型配置，不访问模型接口。

```powershell
$jar = "target/lavendercode-1.0-SNAPSHOT-jar-with-dependencies.jar"
javac --release 21 -proc:none -encoding UTF-8 -cp $jar -d target/probe scripts/benchmarks/AgentReliabilityProbe.java
java -cp "target/probe;$jar" com.lavendercode.chat.terminal.AgentReliabilityProbe
```

Linux 和 macOS 把类路径分隔符 `;` 换为 `:`。默认遇到回归以非零状态退出。对比旧版时，可将同一份探针编译到独立目录，使用旧 JAR 运行并追加 `--observe`，只记录差异。

| 检查项 | `c55a793` | 当前实现 |
|---|---:|---:|
| 正常、503、超时、断流、轮次耗尽，状态正确数 | 1/5 | 5/5 |
| 4 种异常中误报成功的数量 | 4 | 0 |
| 未验证、失败、通过、通过后再修改，判断正确数 | 1/4 | 4/4 |
| 子任务请求包含角色正文 | 0/32 | 32/32 |
| 32 次主请求，记录量 / 样本上报量 | 480/480 | 480/480 |
| 32 个并发子任务，记录量 / 样本上报量 | 0/480 | 480/480 |

每个版本独立运行 3 次，结果一致。每次请求模拟两条累计用量事件，最后一条上报输入 10、输出 5。这里只验证程序能否正确处理固定输入，无法推断真实任务成功率、节省费用或并发加速比。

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
