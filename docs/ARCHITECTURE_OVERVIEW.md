# Jimi 架构图与模块边界图

> 面向整体理解与模块边界清晰度的概要视图。CLI 与 JavaFX Desktop 均由 `JimiApplication.main` 选择启动，复用共享应用服务；详见 [Desktop 实现与验证说明](DESKTOP_TECHNICAL_DESIGN.md)。

## 1) 架构图（系统视角）

```mermaid
graph TB
    subgraph User["用户交互层"]
        CLI["CLI / Shell (JLine)"]
        Desktop["Desktop (JavaFX)"]
        IDE["IntelliJ 插件"]
        Commands["命令系统 / 自定义命令"]
    end

    subgraph Application["共享应用层"]
        Service["JimiApplicationService / CommandService / ChangeService"]
        SessionRuntime["SessionHandle / WorkspaceRuntime"]
        Runs["RunController / SessionResources / FileLease"]
    end

    subgraph Core["核心执行层"]
        Engine["JimiEngine"]
        Executor["AgentExecutor"]
        Context["Context / Compaction"]
        Wire["会话级 SessionWire / 有归属事件"]
        Permission["PermissionGate（统一权限闸门）"]
        Approval["审批 / 沙箱"]
        Hooks["Hook 体系（含 PRE_TOOL_USE 闸门）"]
    end

    subgraph Agents["Agent 系统"]
        Registry["AgentRegistry"]
        AgentsSet["内置 + YAML 自定义 Agent"]
        SubFactory["SubEngineFactory（子 Engine 统一装配）"]
        Async["Async Subagent"]
        Team["Agent Teams"]
        Loop["Loop Engineering"]
    end

    subgraph Tools["工具系统"]
        ToolRegistry["ToolRegistry / Provider SPI"]
        SchemaGen["ToolSchemaGenerator"]
        BuiltinTools["文件 / Bash / Web / 任务"]
        MCPTools["MCP 工具"]
    end

    subgraph Knowledge["知识与扩展层"]
        Skills["Skills"]
        Memory["长期记忆 / ReCAP"]
        Plugins["插件系统"]
        Harness["Harness 自改进"]
    end

    subgraph LLM["LLM 层"]
        LLMFactory["LLMFactory"]
        Providers["多提供商: OpenAI / Qwen / Kimi / DeepSeek / Ollama"]
    end

    CLI --> Service
    Desktop --> Service
    IDE --> Engine
    Commands --> Service
    Service --> SessionRuntime
    SessionRuntime --> Runs
    SessionRuntime --> Engine

    Engine --> Executor
    Engine --> Context
    Engine --> Wire
    Engine --> Approval

    Executor --> Hooks
    Executor --> Registry
    Registry --> AgentsSet

    Executor --> SubFactory
    SubFactory --> Async
    SubFactory --> Team
    Loop --> Engine

    Executor --> ToolRegistry
    ToolRegistry --> SchemaGen
    ToolRegistry --> BuiltinTools
    ToolRegistry --> MCPTools

    Hooks --> Permission
    Permission --> Approval

    Executor --> Skills
    Executor --> Memory
    Plugins --> ToolRegistry
    Plugins --> Skills
    Harness --> Engine

    Executor --> LLMFactory
    LLMFactory --> Providers
```

> 子 Agent（Async Subagent）与 Teammate 的 Engine 统一由 `SubEngineFactory` 装配。
> 这是为了保证它们与主 Agent 拿到**同一套協作者**（尤其是 `HookRegistry`）：
> 早期三处各自手工 build `AgentExecutor`，漏注 `hookRegistry` 会让子 Agent 的
> PRE_TOOL_USE 安全闸门静默失效。

> 工具权限的**唯一**判定点是 `ToolDispatcher` 里的 `PermissionGate`，工具自身不再写审批。
> 原因：审批散落在工具内部时，新增工具（MCP 工具、插件工具、可执行任意代码的
> MetaTool）只要没调审批就会**静默获得完整权限**，不报错也无日志。

> 写入类工具在权限放行后、执行前经 `CheckpointManager` 快照目标文件，供 `/rewind` 回滚。
> 顺序颠倒不得：快照早于权限则被拒绝的调用也会留下垃圾快照；晚于执行则只能拍到
> 改动结果，回滚时无从还原。

## 2) 模块边界图（代码结构视角）

```mermaid
graph LR
    subgraph Entry["入口与交互"]
        UI["ui.shell / ui.notification"]
        Cmd["command.handlers + custom + wiki"]
        Client["client（EngineClient）"]
    end

    subgraph Core["core"]
        Eng["JimiEngine / SubEngineFactory / JimiFactory"]
        Exec["core.engine（AgentExecutor / ReactLoop / ToolDispatcher）"]
        Ctx["core.engine.context / core.compaction"]
        Sess["core.session"]
        AgentMod["core.agent（AgentSpec / AgentRegistry）"]
        HookMod["core.hook"]
        PermMod["core.permission（PermissionGate / Policy / Rule）"]
        CkptMod["core.checkpoint（CheckpointManager / Store）"]
        ApprovalMod["core.approval / core.sandbox"]
    end

    subgraph Bus["wire"]
        WireBus["Wire / WireMessage / WireRequest"]
    end

    subgraph Orchestration["编排扩展"]
        TeamMod["team（TeamManager / TeammateRunner）"]
        LoopMod["loop（LoopManager / GoalVerifier）"]
        HarnessMod["harness（RefineEngine / 轨迹回放）"]
    end

    subgraph Tool["tool"]
        ToolSPI["ToolRegistry / ToolProvider / ToolSchemaGenerator"]
        ToolCore["tool.core（file / bash / web / task / meta）"]
    end

    subgraph Ext["知识与分发"]
        MemoryMod["memory"]
        SkillMod["skill"]
        PluginMod["plugin（loader / dispatcher / installer）"]
    end

    subgraph LLM["llm"]
        LLMCore["LLM / LLMFactory / TokenCounter"]
        Provider["llm.provider"]
        Message["llm.message"]
    end

    subgraph MCP["mcp"]
        McpClient["JsonRpcClient / StdIo / Http"]
        McpSchema["MCPConfig / MCPSchema"]
    end

    Entry --> Core
    Entry --> Bus
    Core --> Bus
    Core --> AgentMod
    Core --> Tool
    Core --> LLM
    Orchestration --> Core
    Tool --> Ext
    Tool --> MCP
    Ext --> LLM
    Core --> Ext
```

> 依赖方向的硬约束：`tool` / `team` / `loop` **不得反向 import** `JimiEngine`
> 或 `AgentExecutor`。需要跑子 Agent 时一律通过 `core.SubEngineFactory` 返回的
> `Engine` 接口，以免形成包循环。

## 3) 关键不变量

以下约束一旦被破坏都**不会抛异常**，只会表现为行为异常，因此各自配有回归测试：

| 不变量 | 理由 | 守护测试 |
| --- | --- | --- |
| 上行请求通道只能有**一个**消费者（仅主 Agent 的 Engine 注册 `WireRequestHandler`） | Wire 底层是 `multicast()`，多订阅会让一次用户输入被执行 N 次 | `JimiEngineWireRegistrationTest` |
| `maxStepsPerRun` 是**每轮**预算，每轮开始时重置基线 | 若退化为会话累计值，长会话必然报 `MaxStepsReachedException` | `ReactLoopStepBudgetTest`、`AgentExecutorRunBudgetTest` |
| 子 Engine 必须经 `SubEngineFactory` 装配并拿到 `HookRegistry` | 否则子 Agent 的 PRE_TOOL_USE 安全闸门被绕过 | `SubEngineFactoryTest` |
| 工具 Schema 的反射翻译规则（类型映射 / 泛型解析 / `@Builder.Default` 不计入必填） | 错了不报错，只会让模型持续传错参 | `ToolSchemaGeneratorTest` |
| 有副作用的工具必须覆写 `Tool#getRisk()` | 不覆写就按只读放行，写入/执行类工具会静默跳过审批 | `PermissionGateTest`、`StrReplaceFileTest` |
| deny 规则是硬底线，`bypassPermissions` / YOLO 也不能越过 | 否则一旦开了 YOLO，凭据类文件的读取限制会全部失效 | `PermissionPolicyTest#denyIsHardFloorEvenInBypassMode` |
| 沙箱判定为“越界但可授权”时必须升级为 ASK，不得被 allow 规则吞掉 | 否则一条宽泛的 allow 等于关掉整个沙箱 | `PermissionGateTest#sandboxApprovalCannotBeBypassedByAllowRule` |
| `Tool#previewChange` 必须是只读的，且与实际写入结果一致 | 预览发生在批准之前；落盘就成了“未批准先修改”，不一致则等于让用户盲签 | `StrReplaceFileTest#previewMatchesActualWriteAndDoesNotTouchDisk` |
| `SandboxValidator` 必须拿到真实 `workspaceRoot` | 为 null 时 `isWithinWorkspace()` 恒为 true，即使开了沙箱也拦不住工作区外写入 | `SandboxValidatorTest` |
| 检查点必须在工具执行**之前**快照 | 执行后再快照只能得到改动结果，回滚时无从还原 | `CheckpointManagerTest#restoreBringsBackPreviousContent` |
| 回滚某检查点需连带其后所有改动一起还原，同一文件取**最早**快照 | 只还原单个检查点会留下后续新建的文件，得到一个不一致的中间态 | `CheckpointManagerTest#restoreAlsoRevertsLaterCheckpoints` |
| 改动前不存在的文件，回滚语义是**删除**而非写空 | 写空会留下一个本不该存在的空文件，后续构建可能因此行为诡异 | `CheckpointManagerTest#restoreDeletesFilesThatDidNotExistBefore` |

---

如需添加运行时序图（例如“用户输入 → 工具调用 → 上下文回写”），我可以再补一张。  
