# Jimi Desktop 实现与验证说明

## 统一入口

CLI 与 Desktop 都从 `io.leavesfly.jimi.JimiApplication.main(String[])` 启动，没有第二个产品入口、本地 HTTP 服务或 Node 构建链。Java 17、Spring Boot 和核心引擎保持不变，桌面使用 JavaFX 21.0.12 + CommonMark 0.24.0。

```text
JimiApplication → LaunchOptions → CliUiLauncher / DesktopUiLauncher
                                  ↓
                    JimiApplicationService / CommandService / ChangeService
                                  ↓
                    SessionHandle → EngineClient → 会话 Wire → RunController
                                                                   ↓
                                                      JimiEngine / AgentExecutor
```

- 默认 `--ui cli` 启动终端界面；`--ui desktop` 显式选择桌面工作台。
- help/version 和参数错误在 Spring、JavaFX、会话创建之前处理。
- `CliApplication` 的自动 `CommandLineRunner` 路径已经移除。
- Desktop 类不作为 Spring Component 自动扫描；仅选中桌面时显式加载。
- `jimi.embedded=true` 保留无 UI 容器启动；宿主负责容器生命周期。
- `EngineClient` 不再提供 Shell 主题配置及会话创建操作；CLI 的活动会话绑定由 `ActiveSessionClient` 维护。

## 启动和构建

### CLI 轻量包

```bash
mvn -DskipTests package
java -jar target/jimi-0.1.0-exec.jar --help
java -jar target/jimi-0.1.0-exec.jar --trust-project -w /path/to/project
java -jar target/jimi-0.1.0-exec.jar --trust-project -w /path/to/project -c "检查项目"
java -jar target/jimi-0.1.0-exec.jar --trust-project -w /path/to/project --session <id>
```

轻量 exec JAR 排除了 JavaFX 运行库，默认 CLI 入口不加载 JavaFX，也不依赖 DISPLAY；只有显式指定 `--ui desktop` 时才会报告缺少桌面运行库。非交互模式必须显式给出 `--trust-project`，`-y` 只控制工具审批，不替代项目信任。

### 完整桌面包

构建机需要完整 JDK 17、Maven、Python 3；最终用户无需安装 Java：

```bash
python3 scripts/package-desktop.py
```

脚本先执行 `mvn -Pdesktop-dist -DskipTests package`，再用本机 JavaFX 平台模块、`jlink`、`jpackage` 生成 app-image。输出目录已存在时拒绝覆盖，可使用 `--destination target/desktop-next`。使用 `--skip-build` 可复用 Maven 产物。

- macOS：`target/desktop-dist/JimiDesktop.app`。
- Windows/Linux：`target/desktop-dist/JimiDesktop/`。
- macOS 终端入口：`JimiDesktop.app/Contents/MacOS/jimi`。
- Windows 终端入口：`JimiDesktop/jimi.exe`。
- Linux 终端入口：`JimiDesktop/bin/jimi`。

```bash
# 完整包中的 jimi 启动器在 jimi.cfg 里显式携带 --ui desktop，仍直接进入桌面工作台
/path/to/jimi -w /path/to/project
/path/to/jimi -c "待确认的任务草稿"
/path/to/jimi -C -w /path/to/project

# 源码/轻量 JAR 未传 --ui 时进入终端界面
java -jar target/jimi-0.1.0-exec.jar --trust-project -w /path/to/project
```

桌面图标与终端 `jimi` 启动器进入同一 main。源码默认值为 `cli`，桌面包靠打包时写入的 `--ui desktop` 保持双击进入桌面；`jimi.cfg` 被改写后就会退回 CLI。原生启动器命名为 `JimiDesktop` 和 `jimi`，避免不区分大小写的文件系统上出现 `Jimi` / `jimi` 冲突。

macOS 原生 bundle 版本首位不能为零，因此包构建号默认 `1.0.0`，可通过 `--bundle-version` 修改；Java 产品版本仍为 `0.1.0`。`--installer dmg|pkg|exe|msi|deb|rpm` 在本机平台上继续生成安装包，需要相应平台打包工具；正式发布的签名和公证由发布环境完成。

应用和 Spring 依赖在 classpath，JavaFX 使用命名模块。runtime 包含 `java.se`、`jdk.jshell`、`jdk.compiler`、`jdk.crypto.ec` 等模块，避免桌面能启动而 MetaTool/TLS 不可用。

## 会话与项目边界

`JimiApplicationService` 管理打开的运行时。`SessionHandle` 持有引擎、客户端、事件投影、交互请求和会话文件锁。UI 不持有 `JimiEngine` 或可变 `Session`。

每个会话独立拥有：
- 根 `SessionWire`、主请求消费者、Context 和 JSONL 文件。
- Approval、待交互表、ToolRegistry、Loop/Goal 生命周期。
- 项目 Skills/Hooks/Commands/Plugins/Agents 注册视图和配置快照。
- MCP 连接、执行订阅、进程和 JShell 执行资源。

`ToolCreationContext` 显式传递运行时、注册表与 MCP 配置；Provider 不再通过共享 setter 暂存这些参数。子 Agent/Team 使用固定的子执行事件身份，继承会话总线与资源根，不注册主请求消费者。

LLM 缓存键包含模型及 Provider 配置身份的摘要，模型重配置不会错误命中旧连接。`LimitedChatProvider` 对主任务和子任务共享模型并发额度。

## Run 控制与事件

- 每会话最多一个活动顶层任务；不同会话可并行。
- 默认全应用最多 4 个顶层任务、8 个 LLM 请求，分别由 JVM 参数 `jimi.maxConcurrentRuns`、`jimi.maxConcurrentLlm` 设置。
- 相同 requestId 返回原 runId；跨运行时恢复也检查持久化幂等记录。
- 同会话忙碌返回 `SESSION_BUSY`，额度不足返回 `CAPACITY_EXCEEDED`，同目录写租约冲突返回 `WORKSPACE_BUSY`。
- 取消是独立控制请求，取消 UI 订阅不等于取消任务。
- `SessionResources` 登记任务、子进程树和实际 JShell 执行区间。只有资源退出确认后才提交终态并释放工作区写租约；超时保留 `CANCELLING`，允许再次请求停止。
- Run 终态原子提交；恢复到未结束的任务会记录 `INTERRUPTED`，不会自动重放工具。
- `SessionEvent` 带 sessionId、runId、agentExecutionId、parentExecutionId、sequence 和 timestamp；工具输出有 toolCallId。
- `SessionHandle` 持续消费事件，视图切换不停止任务。桌面由 `SessionWatcher` 以 250ms 节流 + revision 增量投递驱动：仅对版本号变化的会话取快照，避免全量快照轮询；长列表使用 JavaFX 虚拟化控件。

审批和提问在当前会话的非全局阻塞面板处理，取消时立即失效。响应验证 Run 归属，重复已处理响应幂等，迟到响应不能批准新的任务。修改文件在审批前后比较内容指纹，预览过期则拒绝执行并要求新的确认。

## 工作目录与变更安全

Bash、MCP STDIO 和 Hook 显式使用会话执行目录，不修改 JVM 全局 `user.dir`。Bash 路径可以用 `-Djimi.tools.bash=/path/to/bash` 指定。Windows 缺少 Bash 时报告不可用，不把 Bash 脚本改为 cmd.exe 语法。

新版本 CLI/Desktop 使用相同的稳定锁文件：
- 会话写锁防止两个进程同时写同一份历史。
- 工作区写租约使用实际路径的 SHA-256 标识，在 Run 开始时竞争。
- 元数据事务等待锁，在锁内重新读取，再以临时文件原子替换。
- JSONL 仓储串行化消息、Token、检查点和回退写入。

同目录并行修改需要创建独立 Worktree；以完整 sessionId 命名目录，固定创建时的 commit。已有目录报冲突，不自动清理。主目录的未提交改动不自动带入。会话或 Goal 结束不再自动提交、合并、删除工作树。

`ChangeService` 被 Desktop 和 CLI `/rewind` 共用：
- 区分工作区整体 Diff 和已建立快照的文件，不把用户既有改动归因于 Agent。
- 回滚需占用工作区写锁，重新验证内容指纹，再创建撤销检查点并执行。
- 非 Git 目录及未跟踪文件同样校验已建立快照的目标。
- Bash/MCP 未被快照覆盖的改动不能自动回滚。

项目信任发生在加载项目可执行扩展之前。CLI 的显式授权（交互回答 `y` 或 `--trust-project`）由 `ProjectTrust` 写入 `~/.jimi/trusted-projects.json`，同目录后续启动直接复用；没有 `System.console()`（IDE、输出被接管）时提示改读标准输入，读到 EOF 即视为未确认，仍要求 `--trust-project`。Markdown 不使用 WebView，不执行 HTML/JavaScript，也不自动请求外部图片。Worktree 和路径校验不是 OS 安全沙箱；无法撤销远端 MCP 已发生的副作用。

## 文件与兼容性

保留现有 `~/.jimi/config.yml`、`metadata.json`、上下文 JSONL、Todo 和检查点格式。旧目录继续使用原目录哈希，不搬迁历史；新工作区使用 SHA-256 目录标识。目录符号链接会规范化，避免同一项目被重复识别。`~/.jimi/trusted-projects.json` 保存已授权的项目根目录（真实路径，上限 200 条，锁文件 `trusted-projects.json.lock`），属于本机信任状态，不参与会话上下文；删除即撤销。

会话历史相邻的新侧文件：
- `<id>.session.json`：标题、项目/执行目录、模型/Agent、Worktree 基线与分支、配置版本、MCP 配置路径、归档标记。
- `<id>.runs.jsonl`：任务状态、幂等标识和恢复信息。
- `<id>.view.json`：最近任务的有界文本与活动展示记录，不包含待响应审批句柄。
- `<id>.progress.md`：会话级 Loop/Goal 进度。

桌面布局、主题、草稿、通知偏好、置顶会话与默认模型保存在 `~/.jimi/ui/desktop.json`，不参与模型上下文。模型凭据仍使用共同配置文件/环境变量；设置界面不回显已有密钥。活跃度热力图数据由应用服务 `usageActivity` 后台统计会话历史文件修改时间，只读且不建立引擎。

## 桌面操作

桌面交互对齐主流 Agent 桌面端的范式：左侧任务导航 + 聊天式消息流 + 居中输入，不再采用工具行堆叠。

- 左侧导航：顶行[折叠][后退][前进] + 工作区胶囊按钮、“新的任务”、搜索框、会话列表（分组：运行中 → 置顶（工作区文件夹行 + 缩进子项）→ 最近任务；单行行格，绿点=运行中，未读标题变绿）、扩展组（技能管理 / 子 Agent / MCP 服务入口）、底部账户行（头像圆标 + 会话总数 + 主题/设置圆钮）。
- 技能管理：全局技能列表（名称/描述/作用域/来源路径），支持从目录安装、从 URL/GitHub 安装（SkillsInstaller）、卸载（含确认）、查看 SKILL 内容；注册表即时生效，运行中会话保持启动时快照。
- MCP 服务：维护用户全局配置 ~/.jimi/mcp.json（原子写），列表展示 stdio/http 服务摘要，支持添加（名称+类型+命令/参数或 URL，必填校验）与移除；新会话启动时自动注入该配置，运行中会话保持启动时快照。
- 子 Agent 管理：列表展示内置与用户级 Agent（名称/描述/模型/工具数/子 Agent 数/来源路径，标注“内置 / 用户级”），支持查看详情、新建（名称+描述+模型（MenuButton，可继承默认）+工具（逗号分隔）+系统提示词，写入 ~/.jimi/agents/<slug>/{agent.yaml,system_prompt.md} 并注册）、删除（仅用户级，含确认，内置只读）；新会话启动时经 forProject 自动扫描注入，运行中会话保持启动时快照。
- 欢迎页：无选中会话时居中展示英雄插画卡片 + “不止于编程”主标题 + “用 Jimi 创造了不起的事物”副标题；中部会话/Credits 双页签活动卡（53 周年视图热力图或用量统计）；输入卡沉底（快捷任务芯片在上），卡下为工作区行（文件夹图标 + 选择工作区（可选）菜单 + 继续上次会话链接）；输入任务后回车直接打开新建任务对话框并预填任务描述。
- 窗口右上图标组：帮助、侧边栏折叠、详情抽屉、会话菜单（⋯）；顶行 ←/→ 基于 NavHistory 双栈在欢迎页与会话之间导航。
- 全局快捷键：⌘N 新任务、⌘B 侧边栏折叠、⌘I 详情抽屉、⌘F 搜索聚焦（Shortcut 在 macOS 为 ⌘、其余平台为 Ctrl）。
- 运行徽章：运行中每秒刷新「运行中 · 已用时 · 当前步骤（最近工具/步骤/错误活动摘要）」，等待审批显示待响应数，终态停止计时；欢迎页输入卡下方提供快捷任务芯片（解释架构/查找缺陷/补测试）一键填入任务描述。
- 会话页：顶部标题 + 项目路径 + 权限模式 chip（🛡 审批 / ⚠ 完全访问，会话启动时持久化于元数据）+ 运行状态徽章 + 操作（继续运行、详情抽屉、置顶/重命名/删除/配置/关闭菜单）；中部虚拟化消息流（用户=右侧绿色气泡带“编辑重发”，助手=左侧白卡片带复制/重试/长文展开收起，工具调用与工具结果=可折叠过程卡默认收起，回合结束追加摘要行）；底部聊天式输入栏（圆形发送按钮、停止按钮、文件引用带提示、模型直切下拉、⌘+Enter 发送）。
- 详情抽屉：执行活动语义化（步骤开始/工具调用/工具结果/错误 + 首行预览 + 事件/步骤/工具计数摘要）；改动面板默认过滤系统噪声文件（.DS_Store/.jimi/记忆文件），支持单文件 Diff 切片；检查点下拉含摘要，回滚确认列出涉及文件。
- 模型直切：输入栏下拉直接切换；空闲会话经确认后原子重建（复用 reconfigureSession，历史保留、临时授权清空）；运行中会话仅记录为新建会话默认模型；选择会立即持久化到桌面偏好。
- 置顶：侧边栏或会话菜单置顶/取消置顶，列表分组顺序为 运行中 → 置顶 → 其余，置顶项带 📌 标记；偏好即时落盘。
- 审批与提问以内联卡片出现在消息流与输入栏之间（“需要你的确认”），带预览指纹校验文案与批准/拒绝/本会话允许操作。
- 流式回复显示在绿边“正在生成…”卡片中，支持“回到最新”跟随输出。
- 详情抽屉（右侧可折叠）：执行活动与改动/检查点/回滚，`/rewind` 自动展开。
- 选择历史会话进入只读聊天视图，输入框禁用并提示“继续运行”恢复；新建/关闭会话返回欢迎页。
- 切换会话不会终止后台 Run；底部状态栏汇总后台任务（运行中/打开数，点击切换到最近任务），未读与系统通知提示后台完成/等待响应。
- “会话配置”仅在空闲时原子关闭任务入口并重建模型/Agent，保留历史、清空临时授权。CLI `/model <配置名称>` 使用同一应用服务。
- `/loop`、`/goal` 和扩展命令复用共享 CommandService。桌面 `/new`、`/theme`、`/rewind` 转到对应界面操作。
- 关闭会话显式确认取消并保留历史。主窗口退出先停调度、取消任务、保存偏好，再关闭容器和 Toolkit。
- 深色主题覆盖全部工作台变量；对话框/右键菜单等独立弹窗 root 保持浅色卡片样式。

## 验证方法

本机验证结果（macOS arm64 / JDK 17）：
- 核心回归：468 个用例，0 失败、0 错误、2 跳过；日志为 `target/desktop-regression.log`。
- 图形 smoke test：使用生成的 jlink runtime 运行 JavaFX 窗口、截图、确认退出，1 个用例通过。
- `target/desktop-default/JimiDesktop.app` 在“默认桌面”时期生成，`jimi.cfg` 启动参数为 `--ui desktop`；源码默认值切到 `cli` 后，桌面包仍靠该显式参数进入桌面，需重新打包后复验。
- Headless 轻量 CLI help 返回 0；未传 `--ui` 时进入终端界面、不依赖 JavaFX，显式 `--ui desktop` 才提示改用完整桌面包。
- 较早的两次本机 app-image 首次启动收到 SIGKILL，签名验证通过且稍后重试成功；最新一次完整构建无重试通过。根因尚未确认，正式发布仍需在干净环境验证。

不依赖真实模型账户的完整回归命令：

```bash
mvn '-Dtest=*,!TestMiniMaxChatProvider,!TestKimiChatProvider,!TestGLMChatProvider,!CursorChatProviderTest' test
```

上述 4 类外部集成测试依赖模型凭据或 Cursor 登录；此前基线有 10 个失败，未修改这些测试来掩盖环境问题。

新增验证覆盖：
- `RunControllerTest`：两个会话各 100 次请求、幂等提交、真实取消状态、写锁持续到资源退出。
- `DesktopContractsTest`：参数矩阵、多个元数据管理器并发创建、损坏尾行分页、非 Git 回滚冲突。
- `ExecutionResourcesTest`：真实 Shell cwd、stdout/stderr、进程终止与子事件固定归属。
- `DesktopUiSmokeTest`：真实 JavaFX 控件渲染、欢迎页与聊天页双截图（`target/desktop-smoke.png`、`target/desktop-chat-smoke.png`，断言气泡/输入栏/审批卡片/侧边栏底栏/工作区胶囊/右上图标组/英雄插画或回退徽章/热力图真实存在）、通过确认对话框调用共享退出服务。

图形测试默认关闭，显式运行：

```bash
mvn -Pdesktop-dist -DskipTests package
mvn -Dtest=DesktopUiSmokeTest -Djimi.test.desktop=true \
  '-Djimi.test.jvmArgs=--module-path target/desktop/modules --add-modules javafx.controls' test
```

截图输出 `target/desktop-smoke.png`（欢迎页）与 `target/desktop-chat-smoke.png`（聊天页）。`.github/workflows/desktop.yml` 配置 macOS arm64/x64、Windows x64、Linux x64 原生构建和 smoke test，尚不能把未运行的 CI 矩阵视为验证通过。

## 与完整方案的剩余差距

当前实现可构建、可运行桌面工作台，但不能把它等同于原方案全部验收完成：
- 现有 CLI 业务命令仍使用部分同步 EngineClient 查询；完整异步 DTO 契约、游标快照/增量协议和细粒度 MVVM 组件拆分仍需继续迁移。
- 最近活动使用有界投影和完成时侧文件；完整关键事件日志、超大输出文件入口和跨崩溃的中途展示恢复仍不完整。
- 子任务、Todo、Token 目前通过活动卡片展示，独立树形 Team/任务面板、完整环境探测设置和细化运行上限设置仍待完善。
- 旧 progress.md 的显式导入、图形化 Worktree 清理/未合并检查、带撤销保障的全部回滚边界还需补齐验收。
- 4 会话持续输出、10,000 条历史和 p95 ≤100ms 性能指标尚未测量。
- 其他操作系统安装、中文/空格路径、输入法、高 DPI、签名及公证需原生环境验收。

本文是实现状态记录，不修改原技术方案文件，也不替代其中尚未完成的验收要求。
