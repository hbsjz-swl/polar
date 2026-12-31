# Polar - Local AI Cowork Agent

本地 AI 办公助手，在终端中通过自然语言操作代码。文件与桌面操作在本机执行。任务内容、工具结果和获准共享的桌面画面会发送到配置的模型服务。

---

## 功能

- 读取/写入/编辑文件
- 代码搜索（文件名搜索 + 内容正则搜索）
- 执行 Shell 命令（带沙箱保护）
- 浏览器自动化（打开网页、点击、填写表单、截图等）
- 持久记忆（跨会话记住项目信息和用户偏好）
- 技能系统（安装/使用可复用的自动化工作流）
- 会话持久化、恢复与分支（本地 Markdown）
- 工具调用事件流、取消与人工审批
- 执行中可打断：ESC 停止当前任务，输入消息回车排入下一轮
- 目标驱动循环：每轮重注入原始目标与成功判定契约，剩余预算实时可见
- `polar exec --jsonl` 无交互执行模式
- 有界的子 Agent 委派（独立会话、超时、取消）
- 使用 Spring AI 2.1.1 GA 的 Chat Completions 接口，支持 `/v1/chat/completions`
- 支持 Chat Completions 工具调用、流式推理以及可复用的专家子 Agent
- 首次启动交互式配置，无需手动编辑配置文件


## 用户安装

### 一键安装（macOS / Linux）

```bash
git clone https://github.com/hbsjz-swl/dlc-cli.git && cd dlc-cli && bash install.sh
```

### 方式三：手动安装

1. 下载 `dlc.jar` 放到 `~/.dlc/` 目录
2. 创建启动脚本 `~/.dlc/bin/polar`：

```bash
mkdir -p ~/.dlc/bin
cp dlc.jar ~/.dlc/dlc.jar
cat > ~/.dlc/bin/polar << 'EOF'
#!/usr/bin/env bash
DLC_HOME="${DLC_HOME:-$HOME/.dlc}"
export DLC_WORKSPACE="${DLC_WORKSPACE:-$(pwd)}"
exec java -jar "$DLC_HOME/dlc.jar" "$@"
EOF
chmod +x ~/.dlc/bin/polar
```

3. 将 `~/.dlc/bin` 加入 PATH：

```bash
echo 'export PATH="$HOME/.dlc/bin:$PATH"' >> ~/.zshrc
source ~/.zshrc
```

### Windows 一键安装

```cmd
git clone https://github.com/hbsjz-swl/dlc-cli.git && cd dlc-cli && install.bat
```

安装脚本会自动复制 jar、创建启动器、配置 PATH。重新打开终端即可使用。

### Windows 浏览器操作依赖

如需使用 DLC 的浏览器自动化功能（`browser_start`、`browser_view`、`browser_action`），Windows 用户需要额外安装 Python 环境：

**1. 安装 Python**

从官网下载并安装：https://www.python.org/downloads/

> 安装时务必勾选 **"Add Python to PATH"**。

安装完成后打开 CMD 验证：

```cmd
python --version
```

**2. 安装 Playwright**

```cmd
pip install playwright
playwright install chromium(如果失败使用npx安装: npx playwright install chromium)
```

> macOS / Linux 用户通常已预装 Python，将上述命令中的 `python` 替换为 `python3`、`pip` 替换为 `pip3` 即可。

---

## 使用

安装后在任意项目目录执行：

```bash
cd /your/project
polar
```

### 日常浏览器和无头模式

交互终端和已绑定的企微私聊默认通过桌面工具操作日常浏览器，沿用窗口里的登录状态。macOS 优先选最靠前的受支持浏览器窗口，找不到可见窗口时查询系统默认浏览器。可直接指定要使用的浏览器。操作前请确认当前账号，已授权窗口的截图可能发送给模型。需要登录验证时由用户接管。

本轮明确要求无头模式时，Polar 才提供 Playwright 浏览器工具。无头 Chrome 使用独立的 `~/.dlc/browser/headless-profile`，不复用个人浏览器的标签页和登录信息。

### 重启与端口占用

Polar 启动前会检查 Web 服务的监听地址和端口，默认端口为 `19869`，可通过 `SERVER_PORT` 或 `--server.port` 指定。使用安装脚本提供的启动器时，即使工作目录不同，再次启动也会接管同一端口。

- 若唯一监听者是当前用户从同一 JAR 路径启动的旧 Polar，新实例会通知旧实例退出，等端口释放后继续启动。被 Ctrl+Z 挂起的旧实例也会收到退出信号。等待 10 秒后若仍未释放端口，会再次核对进程身份，仅对确认仍在监听的旧实例强制停止。旧实例中正在运行的任务可能中断。
- 若监听者是其他程序、其他安装副本，或无法确定身份，Polar 会保留原进程并提示冲突。macOS 通过 `lsof` 查询监听者，Linux 使用 `lsof` 或 `ss`，Windows 使用 PowerShell。
- 需要保留已有会话时，可用 `polar --server.port=0` 分配空闲端口，或用 `polar --spring.main.web-application-type=none` 只开终端。`polar exec` 不启动 Web 服务，也不会接管端口。

### 首次启动

首次运行会提示配置 API 连接：

```
  ╔══════════════════════════════════════╗
  ║        DLC - Initial Setup           ║
  ╚══════════════════════════════════════╝

  API Base URL [https://apihub.agnes-ai.com/v1]:
  API Key: ********
  Model name [agnes-3.0-flash]:

  Configuration saved!
```

- 直接回车使用默认值；千问工作空间可填写 `https://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/compatible-mode/v1`
- Base URL 是 `/v1` 前缀，DLC 会请求其下的 `/chat/completions`
- API Key 输入时不显示明文
- 向导还会询问子 Agent 的开关与限值，每项都带中文说明
- 配置保存在 `~/.dlc/config.properties`（每个参数旁都有中文注释），下次启动自动加载
- API Key 失效时会自动检测并提示重新配置

### 常用 API 配置

| 平台 | Chat Completions Base URL | 模型示例 |
|------|------------------------|---------|
| Agnes | `https://apihub.agnes-ai.com/v1` | `agnes-3.0-flash` |
| 通义千问 | `https://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/compatible-mode/v1` | `qwen3.8-27b` |
| OpenAI | `https://api.openai.com/v1` | 支持工具调用的 Chat Completions 模型 |

其他服务需要支持 OpenAI 兼容的流式 Chat Completions 和工具调用。

### 内置命令

| 命令 | 说明 |
|------|------|
| `/computer <任务>` | 启动本地桌面操作，使用 voice 进行语音听写 |
| `/config` | 重新配置 API 连接与子 Agent，立即生效 |
| `/clear` | 清屏并清除对话历史 |
| `/sessions` | 列出本地已持久化的会话 |
| `/resume <id>` | 恢复指定会话 |
| `/fork` | 从当前会话创建一个独立分支 |
| `/status` | 查看当前会话、活跃会话和审批状态 |
| `/sub <任务描述>` | 手动派发一个子 Agent 并等待其总结 |
| `/sub list` | 查看当前会话的子 Agent 任务（含运行中） |
| `/sub cancel <id>` | 取消运行中的子 Agent |
| `/agents` | 子 Agent 任务列表（`/sub list` 的别名） |
| `/skills` | 列出已安装的技能 |
| `/install <名称>` | 从 ClawHub 安装技能 |
| `/uninstall <名称>` | 卸载技能 |
| `/quit` 或 `/exit` | 退出 |
| `/forget` | 清除所有记忆 |

### 执行中的打断与追加输入

任务执行期间终端不接受新指令（主线程正等待模型返回）。为此每轮会启动一个键盘
监听线程，把终端切到raw 模式直接读字节，因此执行期间可以：

| 操作 | 效果 |
|------|------|
| 按 `ESC` | 停止当前任务。回合在迭代边界安全退出，会话与已取得证据保留 |
| 按 `Ctrl-C` | 同上（raw 模式下不再直接杀死进程，因此不会丢会话） |
| 输入文字后回车 | 排入队列，本轮结束后作为下一轮消息自动发出 |

几个边界：

- 方向键等以 `ESC [` 开头的转义序列不会被误判为停止。
- 回车只提交非空行；退格按字符删除，中文按 UTF-8 正确组装。
- 原始模式在每轮结束时恢复，不会影响下一条 `readLine`。
- 输入不受支持 raw 模式的终端（如无 tty 的管道）时，打断功能自动关闭，
  任务本身照常执行。

### 目标驱动的执行循环

每轮模型请求前，系统提示里都会重新注入当前目标和成功判定契约，而不是只在第一轮
说一次——上下文压缩会重写历史，只在开头声明的目标在第一次压缩后就消失了。同时
每轮写入实时预算：

```
<本轮执行预算>
本次最多 30 轮模型请求；当前是第 8 轮，剩余 23 轮。
已执行工具调用 12 次。
</本轮执行预算>
```

完成与否由模型显式声明，而不是从措辞猜测：认为达成时输出 `[GOAL_DONE]`，被凭据/
审批/二义性挡住时输出 `[GOAL_BLOCKED]`。这两个标记在展示给用户前会被剥离。

### 会话持久化规则

每个工作区的会话保存在 `<workspace>/.dlc/sessions/` 下，一个会话对应一个
`<session-id>.md` 文件。文件是可读的 Markdown，消息正文和工具调用/返回值以 JSON
记录保存，方便人工审阅或备份；文件名使用 URL-safe 编码，因此 API 传入的会话 ID
不会穿越工作区边界。

- 新会话第一次完成一轮、工具循环达到上限、出错或被取消时都会写入检查点。
- Polar 重启后，`/resume <id>`、REST 的 `session/{id}/resume` 或 `--session <id>`
  会从 Markdown 重建对话上下文；运行中的模型对象和线程不会写入文件。
- 只保存对话、工具调用和经过截断的工具结果，不保存 API Key、Base URL 或其他配置；
  常见 `api-key`、`token`、`secret`、`password`、Bearer 和密钥前缀会在落盘前做脱敏。
- `/clear` 会清空内存历史并覆盖对应 Markdown 文件；删除会话文件即可彻底移除该会话。
- 会话仍受消息数和字符数上限约束，恢复时会使用与在线会话相同的裁剪规则。

### 运行缓存

桌面截图只留在内存。浏览器自动截图按会话复用文件，浏览器驱动的临时文件在调用结束后清理。
Polar 在启动时和运行期间清理闲置的自动截图、工具临时文件、失效的升级暂存以及内置浏览器的缓存。
默认闲置期限为 3 天，每小时检查一次，可通过 `DLC_CACHE_IDLE_DAYS` 和
`DLC_CACHE_CLEANUP_INTERVAL_MS` 修改。会话、记忆、授权、浏览器登录和指定路径保存的文件不会作为运行缓存清理。

### 权限、审批和进程隔离

`READ_ONLY` 禁止 shell；`STANDARD` 对删除、`sudo` 等高风险命令暂停并发出
`APPROVAL_REQUIRED` 事件，得到确认后才会执行；`AUTONOMOUS` 直接执行策略允许的命令。
所有命令都以工作区为当前目录，并在 macOS 的 Seatbelt 或 Linux 的 bubblewrap 可用时
启用原生写入隔离；其他系统仍使用工作区路径策略。超时会递归终止子进程树，避免后台
进程泄漏。

高风险命令的判定同时覆盖 POSIX 与 PowerShell 两种写法：`rm -rf /`、
`Remove-Item -Recurse -Force C:\`、`del /s /q C:\`、`format C:`、`diskpart`
一律直接拒绝；`rm`、`del`、`Remove-Item`、`sudo`、`git push --force` 等会暂停
等待确认。匹配会扫描整行而不是只看开头，所以 `echo hi && rm -rf ~/x` 同样会被拦下。

> **Windows 没有内核级沙箱。** 系统不提供 Seatbelt 等价物，因此命令只受工作区
> 路径检查约束，不受内核隔离。如果沙箱不可用（例如容器环境，或 macOS 上
> `sandbox-exec` 被限制），DLC 会在第一次执行命令时打印一行警告，说明此时的实际
> 保护级别。请勿在这种情况下执行不可信命令。

### 跨平台行为差异

DLC 在 macOS、Linux、Windows 上都能运行，但有几处刻意的差异：

| 项目 | macOS / Linux | Windows |
|------|---------------|---------|
| 命令解释器 | `bash -c` | `powershell.exe -NoProfile -NonInteractive -Command` |
| 退出码 | shell 原生返回 | 追加 `; exit $LASTEXITCODE` 显式回传（PowerShell 不继承原生命令的退出码，否则失败的构建会被当成成功） |
| 原生沙箱 | Seatbelt / bubblewrap | 无，仅工作区路径检查 |
| 浏览器查找 | 应用路径 / `PATH` 扫描 | 三处默认安装路径 + 注册表 `App Paths` + `PATH` |
| 终端颜色 | 始终启用 | 依赖控制台能力，`NO_COLOR` 或旧版 `cmd.exe` 自动降级为纯文本 |
| 路径分隔符 | `/` | `\` |

当前平台的名称、shell 语法和替换写法会**注入系统提示词**，模型会据此生成对应
shell 的命令，而不是默认写 POSIX 语法。因此在 Windows 上它用的是
`Remove-Item` 而不是 `rm -rf`，用 `;` 而不是 `&&` 串联命令。

审批接口：

```text
GET  /api/session/{id}/approvals
POST /api/approval/{approvalId}  {"approved":true|false}
POST /api/session/{sessionId}/approval/{approvalId}  {"approved":true|false}
```

WebSocket 客户端可发送 `{"approvalId":"...","approved":true}`。SSE、WebSocket
和 CLI 都会收到相同的结构化事件。

### 无交互执行（JSONL）

适合脚本、CI 或外部编排器：

```bash
polar exec --jsonl "检查当前项目并修复测试失败"
polar exec --jsonl --session my-session "继续上一次任务"
cat task.txt | polar exec --jsonl
```

每行包含 `type`、`data` 和 `sessionId`。事件类型包括 `TOKEN`、`REASONING`、
`TOOL_CALL_STARTED`、`TOOL_OUTPUT`、`TOOL_CALL_FINISHED`、`APPROVAL_REQUIRED`、
`TURN_COMPLETED` 和 `TURN_FAILED`。

### 子 Agent

子 Agent（subagent）用一个**独立会话**跑一段封闭任务，跑完只把最终总结回传给主会话。
它不共享主会话的历史，因此适合"互不依赖的并行块"——分头审几个文件、并行查几个主题、
分别定位几个独立故障。

子 Agent 有两种触发方式：**模型自动委派**和**用户手动派发**。

#### 触发方式一：模型自动委派

`Task` 工具使用 `src/main/resources/agents/*.md` 中定义的专家角色（`explorer`、`code-reviewer`、
`planner`）执行专门任务。通用的临时委派仍可使用 `delegate_task`；两者都受 DLC 子代理的会话、
并发、超时和嵌套限制管理。`Task` 还支持后台执行，通过 `TaskOutput` 读取结果。

也可以在提问时明确要求调用专家：

```
请用 Task 选择 explorer，读取 a.txt 并只报告文件中列出的服务名称。
```

#### 触发方式二：用户手动派发（`/sub`）

`/sub` **绕过模型**直接派发，适合任务本身就是一组独立子任务、但模型可能觉得
"不值得拆"的情况（比如"把这 5 个接口的文档各抓一份"）。

| 命令 | 说明 |
|------|------|
| `/sub <任务描述>` | 派发一个子 Agent，阻塞等待其总结后打印结果 |
| `/sub` 或 `/sub help` | 查看帮助与限制说明 |
| `/sub list` | 列出本会话的子 Agent 任务，含 `running` 状态 |
| `/sub cancel <id>` | 取消运行中的子 Agent |

```
you> /sub 请读取 src/main/java/com/example/OrderService.java，列出所有吞掉异常的
      catch 分支，输出 文件:行号 列表，不要改代码。

子代理已派发（无浏览器权限，无法请求审批），等待结果…
Subagent 7f3c1a20-9b4e-4c8d-a1f2-5e6d7c8b9a01 completed:
  OrderService.java:88  (catch (Exception e) { })
  OrderService.java:142 (catch (Throwable t) { return; })

you> /sub list
7f3c1a20-9b4e-4c8d-a1f2-5e6d7c8b9a01  completed  depth=1  child=b2c3d4e5-...
```

`/agents` 是 `/sub list` 的别名，两者输出相同。

> **注意**：`/sub` 是阻塞命令，**必须等它打印出结果才会回到 `you>` 提示符**，
> 期间无法输入 `/sub cancel`。`Task` 同步调用也会等待子代理返回；后台任务可用 `TaskOutput` 取回结果。
> 要取消一个正在跑的 `/sub` 子代理，有两个办法：
> 用 `Ctrl+C` 中断当前命令，或改用 HTTP 接口从另一个终端取消
> （`POST /api/agent/{taskId}/cancel`）。这一点与 `/sub` 的同步语义有关，
> 不是缺陷——模型通过 `delegate_task` 委派时同样是阻塞等待的。

#### 任务描述必须自包含

子 Agent 是**空白上下文**：它看不到当前对话、看不到你的原始表述、也看不到主 Agent
已经查到的任何东西。路径、事实、约束、期望输出格式都要在描述里重述一遍。

- 没用：`/sub 去查一下刚才那个问题` —— 子 Agent 不知道"刚才"是什么
- 有用：`/sub 读取 /abs/path/a.txt，统计以 ERROR 开头的行数，只回复一个数字`

#### 限制

- **无浏览器权限**：`browser_*` 工具不对子 Agent 开放。`BrowserTool` 是单例、只持有
  一个 CDP 标签页，子 Agent 一导航就会把主 Agent 正在看的页面抽走。需要浏览器的
  步骤请留在主会话。
- **无法请求人工审批**：子 Agent 触发审批时会立即被拒绝（审批提示只由持有主会话的
  渠道渲染，子 Agent 等下去只会空耗到超时）。需要审批的命令请在主会话执行。
- **不能再往下派**：`max-depth` 默认为 1，即子 Agent 不能派孙 Agent。
- **同步阻塞**：调用会一直等到子 Agent 返回或超时。超时或失败会返回明确原因，
  原样重试同一个描述没有意义。

#### 配置

有三层，优先级从低到高：`application.yml` 默认值 < `~/.dlc/config.properties` < 环境变量。

`/config` 命令可以交互式配置模型连接和子 Agent，**改完立即生效，不用重启**：

```
you> /config

  ── 子 Agent（Sub Agent）──
  子 Agent 还能继续派发几层。1 = 子 Agent 不能再往下派；不建议调高，递归委派会迅速失控
  最大嵌套深度 (整数) [1]: 2
```

向导里的每一项都带中文说明，落盘时也会写进 `~/.dlc/config.properties`：

```properties
# 子 Agent 还能继续派发几层。1 = 子 Agent 不能再往下派；不建议调高，递归委派会迅速失控
# 默认值：1
subagent-max-depth=2
```

也可以用环境变量调整（同样可写入 `application.yml` 的 `dlc.subagent.*`）：

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `DLC_SUBAGENT_ENABLED` | `true` | 设为 `false` 则不向模型暴露 `Task`、`TaskOutput` 和 `delegate_task`，`/sub` 也会拒绝 |
| `DLC_SUBAGENT_MAX_DEPTH` | `1` | 最大嵌套深度，1 表示子 Agent 不能继续派发 |
| `DLC_SUBAGENT_MAX_CONCURRENT` | `4` | 同时运行的子 Agent 上限 |
| `DLC_SUBAGENT_TIMEOUT` | `300` | 默认超时秒数 |
| `DLC_SUBAGENT_MAX_TIMEOUT` | `600` | 超时硬上限，防止入参传入超大值占死线程池 |
| `DLC_SUBAGENT_MAX_PROMPT` | `32000` | 单次任务描述的最大字符数 |

```bash
# 彻底关闭子 Agent
DLC_SUBAGENT_ENABLED=false polar

# 放宽并发和超时
DLC_SUBAGENT_MAX_CONCURRENT=8 DLC_SUBAGENT_TIMEOUT=600 polar
```

`enabled` 和 `max-concurrent` 都在**每次调用时**读取，所以 `/config` 里改完立刻影响下一次委派：
关掉开关后模型再也看不到子代理工具（不会去调一个必然失败的工具），调高并发后正在排队的
子 Agent 会被立即放行。`max-depth` 与两个超时同理。

#### HTTP 接口

```text
GET  /api/session/{id}/agents        列出指定会话的子 Agent 任务
POST /api/agent/{taskId}/cancel      取消指定任务
```

```bash
curl -s localhost:19869/api/session/cli/agents
curl -s -XPOST localhost:19869/api/agent/7f3c1a20-9b4e-4c8d-a1f2-5e6d7c8b9a01/cancel
```

### Chat Completions 接入

主对话、子 Agent、上下文压缩和记忆整理都使用流式 `POST /v1/chat/completions`。
`base-url` 可填服务根地址、带 `/v1` 的前缀或完整接口地址。原来保存的 `/v1/responses` 会在运行时转换，
无需删除 `~/.dlc/config.properties` 或历史会话。工具调用和结果通过 `tool_calls` 与 `tool_call_id` 配对。
旧的 `replay-tool-call-id` 设置已停用。

可通过 `/config` 设置连接，也可同时设置以下三个环境变量。旧版的
`SPRING_AI_OPENAI_RESPONSES_BASE_URL` 和 `SPRING_AI_OPENAI_RESPONSES_MODEL` 仍可作为回退值。

```bash
export SPRING_AI_OPENAI_CHAT_BASE_URL=https://apihub.agnes-ai.com/v1
export SPRING_AI_OPENAI_CHAT_MODEL=agnes-3.0-flash
export SPRING_AI_OPENAI_API_KEY="$AGNES_API_KEY"
```

图像以 `image_url` 发送。如果服务明确返回不支持图片的 400 错误，本轮会去掉图片重试。
设置 `DLC_VISION=false` 可关闭图片上传，桌面任务仍会在本地截图作预览和状态校验。

### 本地桌面操作

在 Polar 交互终端输入以下命令，每次只授权一个任务。

```text
/computer 打开计算器，算出 128 × 37，告诉我结果
/computer 切换到备忘录，用标注指出新建按钮，不要点击
/computer voice
```

- 在本机交互终端输入“打开飞书，点击小明的会话，查看最新消息”等请求时，Polar 自动进入桌面模式，保留应用授权。也可以用 /computer 明确指定桌面任务。紧接着输入“继续”会沿用上一桌面请求作为定位参考，发送消息需要明确指令。
- 任务进行中可在终端输入补充指令并按回车。旧模型请求会中止，已开始的工具调用可能继续完成。桌面任务可用 Cmd+Tab 切回终端，移动鼠标会触发接管。
- 每个桌面任务使用独立的临时会话，仅开放 `computer_window`、`computer_view`、`computer_action` 和 `computer_mark`。常规聊天、子 Agent、HTTP、WebSocket 和 exec 不注册桌面工具。
- 企微桌面默认关闭。仅在本机 Terminal 启动，且本机 ~/.dlc/wecom-desktop.properties 中 bot-id 匹配当前机器人、owner 匹配私聊发送者时启用。启用后该机器人仅处理绑定账号的私聊。直接发送“查看飞书里小明的最新消息”，或使用 /computer 指定应用。运行中可补充要求或发送“停止”。
- 企微桌面会把已核实且任务点名的应用窗口信息发给已配置的模型服务。macOS 上自动同意仅限系统应用目录内可核实的应用，不写入永久授权，不自动授予系统权限。无法核实目标时不会自动切换到 Shell 或网页。移除绑定文件并重启即可关闭。
- 预览前台窗口可见部分和控件信息，核对服务域名、敏感信息及遮挡窗口后再允许分享。窗口列表也需确认。每批动作单独确认，最多 10 个动作，单任务最多 60 个动作。画面变化时提前结束本批。双击 Esc 停止任务，确认框外移动鼠标可接管。
- 支持多显示器、局部截图、元素引用、点击、滚动、拖拽、快捷键、文字粘贴和短时标注。截图默认最大宽度 1440，使用 JVM 参数 `-Ddlc.computer.max-width=1920` 调整。
- 桌面画面保留在内存，桌面任务不写入 Polar 会话或长期记忆。模型提供商仍可能保留已发送内容。输入文字会临时占用系统剪贴板，剪贴板历史工具可能保留内容。密码框检查依赖应用的辅助功能支持，请手动处理口令、支付等敏感操作。
- macOS 需要为启动终端授权辅助功能、屏幕录制。部分窗口操作还需要系统事件自动化权限。Windows 使用 PowerShell 和 UI Automation。Linux 仅支持 X11，需要 Python 3、pyatspi、wmctrl、xdotool 和 gtk-launch。不同缩放比例、全屏及自绘控件可能影响定位。
- 可选的本地语音听写需要麦克风权限，以及指向 whisper.cpp 可执行文件和模型文件的 `DLC_WHISPER_BIN` 与 `DLC_WHISPER_MODEL`。停顿约一秒结束录音，最多 25 秒。核对文字并回车后才发送，清空取消。
- 从项目根目录构建后可用 `java -jar target/dlc-0.1.0-SNAPSHOT.jar --spring.main.web-application-type=none` 启动交互终端。

### HTTP / WebSocket

- `POST /api/chat`：同步 JSON 对话。
- `POST /api/chat/stream`：SSE 事件流。
- WebSocket：默认路径 `/ws/agent`，入站 `{"message":"..."}`，出站为同一事件协议。
- `GET /api/sessions`、`POST /api/session/{id}/resume`、`POST /api/session/{id}/fork`：
  管理本地持久化会话。
- REST 请求可通过 `X-Polar-User`（或 JSON 的 `userId`）绑定会话所有者；不同所有者
  访问非匿名会话会返回 `403`。

---

## 更新

已安装的用户只需执行：

```bash
polar upgrade
```

程序从 GitHub Release 下载 JAR。源码仓库只保存启动脚本，避免将 100 MB 以上的 JAR 推入 Git。

首次切换到 Release 下载方式时，旧版启动脚本需要先更新自己。首次请连续运行两次 `polar upgrade`。
之后每次升级只需运行一次。安装脚本会直接下载 Release 附件。
macOS 和 Linux 已有安装时，如果 Release 下载失败，升级和安装脚本会保留现有 JAR，避免回退到仓库中的旧版引导包。

维护者发布新版本时，在项目根目录运行：

```bash
bash release.sh
```

脚本会先构建 JAR，再将小型安装脚本推送到 `dlc-cli` 仓库，并通过已保存的 GitHub Git 凭据创建 Release、上传 `dlc.jar`。首次使用需要凭据具备仓库内容和 Release 写入权限。

---

## 卸载

### macOS / Linux

两步完成，复制粘贴即可：

**第 1 步：删除 DLC 目录**

```bash
rm -rf ~/.dlc
```

**第 2 步：清除 PATH 配置**

根据你使用的 Shell 执行对应命令：

```bash
# zsh 用户（macOS 默认）：
sed -i '' '/\.dlc\/bin/d' ~/.zshrc && source ~/.zshrc

# bash 用户（Linux 默认）：
sed -i '/\.dlc\/bin/d' ~/.bashrc && source ~/.bashrc
```

验证卸载成功：
```bash
which polar    # 应该无输出
ls ~/.dlc    # 应该提示 No such file or directory
```

### Windows

在 **PowerShell** 中执行（不是 CMD）：

**第 1 步：删除 DLC 目录**

```powershell
Remove-Item -Recurse -Force "$env:USERPROFILE\.dlc"
```

**第 2 步：从 PATH 中移除**

```powershell
$path = [Environment]::GetEnvironmentVariable('PATH', 'User') -replace '[;]?[^;]*\.dlc\\bin', ''
[Environment]::SetEnvironmentVariable('PATH', $path, 'User')
```

**第 3 步：验证**（重新打开终端后执行）

```powershell
polar          # 应该提示"不是内部或外部命令"
Test-Path "$env:USERPROFILE\.dlc"   # 应该返回 False
```

---

## 安装目录结构

```
~/.dlc/
├── dlc.jar             
├── bin/polar
├── bin/polar.cmd
├── config.properties  
├── memory.md           
└── skills/             
```

项目级文件（在工作区目录下）：
```
<your-project>/
├── AGENT.md             # 项目规则（可选，手动创建）
└── .dlc/
    └── memory.md        # 项目记忆（自动生成）
```

---

## License

Copyright (c) 2026 Viliam. All rights reserved.
