# z-agent

> 云端 Agent 平台的**库与 starter** —— ReAct / Plan 两种 agent 默认实现 + 内存版注册中心 + REST 网关 + 只读控制面
> （2026-10-18 起另含从 z-opc 迁入的 `z-agent-common` / `z-agent-engine` / `z-agent-center` 三个模块，见「项目结构」）

`z-agent-kernel` 给的是**架子 + 默认实现**：SPI（`Agent` / `LlmProvider` / `Msg` / `Tool`）之外，kernel 自带协议能力的
默认实现——7 家厂商 provider（`OpenAIProvider` 等）、`LlmAgent` / `StreamingLlmAgent` 同步与流式工具环、
`ThinkingTagSplitter` 思考分流，均可开箱直接用。但一个业务应用要真正"跑一个 agent 并被 HTTP 调到"，
还缺平台运行时与装配那一段：会话编排、模型→provider 路由、注册表、REST 网关、控制台。本仓补的就是这一段，
并以 Spring Boot starter 的形式交付。

> **原有四模块（`api` / `core` / `starter` / `admin`）不产出可执行应用**；但 2026-10-18 迁入的 `z-agent-center`
> 里已有一个可执行入口 —— `z-agent-center/z-agent-center-starter/.../starter/Main.java` 带 `@SpringBootApplication` + `main()`。
> 复算：`rg --no-ignore -n "SpringBootApplication|public static void main" --glob '*.java' .` ⇒ 命中 1 个真实 main（`z-agent-center-starter`）；
> `find . -name 'application*.yml' -o -name 'application*.properties'` ⇒ 仍为空。库形态那部分的跑法不变：宿主 boot 应用引 `z-agent-starter`（见「怎么接」）。

---

## 📋 基本信息

| 字段 | 值 |
|------|-----|
| **仓库** | `z-agent`（`z-opc-foundation/z-agent`，分支 `main`） |
| **Maven 坐标** | `io.github.yuku123:z-agent:${revision}`（根 POM `packaging=pom` 聚合） |
| **当前版本** | `1.0.7`（根 POM `<revision>`；CI-friendly versions + flatten-maven-plugin `1.7.2`，`flattenMode=oss`） |
| **父项目** | `io.github.yuku123:z-boot-parent:1.2.6`（`<relativePath/>` 留空，parent 在 repo1 不在磁盘；2026-10-30 Java17/SB3 火车） |
| **Maven Central** | 2026-10-20 实测：`z-agent` / `z-agent-api` / `z-agent-core` / `z-agent-starter` 四个坐标的 `0.1.0`–`0.1.4` / `1.0.0` / `1.0.1` 都在；`z-agent-common` / `z-agent-engine` / `z-agent-center` 已发 `1.0.0` / `1.0.1`；`z-agent-admin` **只到 `0.1.4`**（1.0.x 起被根 POM `central` profile 的 `excludeArtifacts` 排除，见「项目结构」末尾）。`maven-metadata.xml`：`latest=release=1.0.1`，`lastUpdated=20261018235906`；`z-agent` 是 pom 聚合，**没有 jar** |
| **内核依赖** | `io.github.yuku123:z-agent-kernel-{agent,llm,message,tool,types,memory,event,middleware}:0.2.5` —— 根 POM 属性 `z-agent-kernel.version=0.2.5` + 8 条按坐标写的直接 DM 条目 |
| **默认端口** | 无。**原有四模块**不监听端口、不产出 boot jar；`z-agent-center-starter` 用 `spring-boot-maven-plugin` 的 `<classifier>boot</classifier>` 产出可启动 fat jar，端口由部署侧下发。`server.port` 与 context-path 不在本仓钉死 |
| **运行口径** | Java 17 · Spring Boot 3.3.13 —— 两格都由父链下发。**原有四模块**的 POM 里没有 `maven.compiler.*` / `spring-boot.version` 声明（复算：`rg -n "spring-boot.version|maven.compiler" pom.xml z-agent-api/pom.xml z-agent-core/pom.xml z-agent-starter/pom.xml z-agent-admin/pom.xml` ⇒ 只命中注释）；迁入的 `z-agent-common` / `z-agent-engine` / `z-agent-center` 各自声明了 `maven.compiler.source/target`（`8` / `8` / `1.8`），值与父链同格 |
| **最近更新** | 2026-10-19（仓内最后一次提交 `8a2f870` "kernel 版本线抬到 0.2.3"） |

---

## 🧭 分层：本仓有什么，内核有什么

| | 归属 | 内容 |
|---|---|---|
| 架子（SPI）与协议默认实现 | `z-agent-kernel`（**26 个子模块**，本仓只吃其中 8 个） | SPI：`kernel.agent.Agent/AgentRequest/AgentResponse`、`kernel.llm.LlmProvider/ChatCompletionsRequest/ChatCompletionsResponse/Model`、`kernel.message.Msg/ToolCall`、`kernel.tool.Tool/ToolResult`、`kernel.types.MessageRole/TokenUsage`、memory/event/middleware；默认实现：`kernel.llm` 的 7 家厂商 provider + `FailoverLlmProvider`/`RuleBasedLlmProvider`、`kernel.llm.support.ThinkingTagSplitter`、`kernel-app` 的 `LlmAgent`/`StreamingLlmAgent` 工具环 |
| 平台运行时 + 装配 + HTTP 面 | **本仓** | `ReActAgent` / `PlanAgent` 推理循环、`LlmAdapter` 模型路由、`AgentRegistry` 内存注册中心、`AgentRunner` 门面、`AgentController` / `AdminController`、`ZAgentAutoConfiguration`；另有 2026-10-18 从 z-opc 迁入的 `z-agent-common` / `z-agent-engine` / `z-agent-center`（后者含 `z-agent-center-starter` 的可执行 `Main`） |

三个必须知道的边界：

1. **本仓只依赖 8/26 个内核模块**。内核源码树里剩下的 18 个（state / pipeline / workspace / formatter / embedding /
   rag / tts / asr / realtime / skill / mcp / credential / permission / exception / classifier / console / tui / app）本仓没有声明依赖。
2. **内核是纯 POJO，不带 Spring 注解**，所以 provider 不会被自动装配。复算：
   `rg --no-ignore -l "org.springframework" --glob '*.java' ../z-agent-kernel/z-agent-kernel-llm` ⇒ `0` 个文件。
   内核 `z-agent-kernel-llm` 现树里有 **7** 个 provider 类（`OpenAI`/`Anthropic`/`Gemini`/`DashScope` 直接实现 `LlmProvider`，
   `DeepSeek`/`Qwen`/`Ollama` 继承 `OpenAIProvider`），要用的得自己 `@Bean` 出来（见「怎么接」）。
3. **版本分歧是刻意的**：本仓钉 `0.2.5`，而父链 `z-boot-parent:1.2.6` 的 `z-agent-kernel.version` 槽位是 `0.2.4`
   （1.2.0 这一版 parent 已不再 import `z-boot-fleet`，该格直接由 parent 自身属性下发）。中央上 `z-agent-core:1.0.1`
   的发布 POM 把 8 条 kernel 直接依赖落成字面 `0.2.2`（复算：`curl -s https://repo1.maven.org/maven2/io/github/yuku123/z-agent-core/1.0.1/z-agent-core-1.0.1.pom`）——
   即已发布的那一版比本仓当前 `0.2.5` 低三格。中央上 `0.2.3` 已发（`z-agent-kernel` 的 `maven-metadata.xml` 实测列 `0.1.0 / 0.1.1 / 0.2.1 / 0.2.2 / 0.2.3`）。
   ⇒ 消费方若继承了 parent 的 DM，Maven 会用 DM 覆盖传递版本、把 kernel 压回 `0.2.4`，与本仓的编译基线不一致；跨版本联调前先对齐这一格。

---

## 🎯 能力清单

每一条都能对应到本仓的一个类（本表覆盖原有四模块 `api` / `core` / `starter` / `admin`；2026-10-18 迁入的
`z-agent-common` / `z-agent-engine` / `z-agent-center` 见「项目结构」与「API 一览」）：

| 能力 | 实现 | 说明 |
|------|------|------|
| ReAct 推理循环 | `core/agent/ReActAgent.java`（203 行） | `think → tool_calls → tool_result` 迭代，上限 `z.agent.default-max-steps`，超出置 `finishedReason="max_steps"`（`:161`）；可选 `EventListener` 工具回调 |
| Plan 两阶段推理 | `core/agent/PlanAgent.java`（191 行） | 先出编号计划（正则 `^\s*(\d+)[.\)、]\s*(.+)$`，支持中英文括号）再逐步执行、末尾综合；解析不出编号就把整段当一步 |
| 模型→provider 路由 | `core/agent/LlmAdapter.java`（206 行） | `resolve()` 两级：① 先查 `z.agent.providers` 显式映射（映射到未注册的 provider 直接报错，不回落）；② 回落遍历 `supportsModel`，无人支持即抛 `AgentException(RUN_FAILED, "no provider supports model: …")`（`:103`）；另管工具参数 JSON 解析、`ToolResult→Msg`、usage 累加 |
| 调用门面 | `core/runner/AgentRunner.java`（166 行） | `RunRequest → kernel AgentRequest`、`AgentResponse → RunResponse/StreamChunk` 回转，`steps`/`usage`/`durationMs` 都在这里成形 |
| Agent 注册中心 | `core/registry/AgentRegistry.java`（86 行） | `ConcurrentHashMap` 内存版：`register/unregister/get/describe/list/names/has/size`，未知名字抛 `NOT_FOUND` |
| REST 网关 | `core/controller/AgentController.java` | `/agent/list`、`/agent/{name}`、`/agent/{name}/run`、`/agent/{name}/stream` |
| 控制面只读查询 | `admin/controller/AdminController.java` + `admin/service/AdminQueryService.java` | `/z-agent/admin/overview`（`agentCount`/`agents`/`providerCount`/`models`/`status`）、`/agents`、`/models` |
| 控制台页面 | `z-agent-admin/src/main/resources/index.html` | 纯静态脚本，`fetch('/z-agent/admin/overview')` 渲染 agents/providers/models |
| Spring Boot 自动装配 | `starter/autoconfig/ZAgentAutoConfiguration.java` + `META-INF/spring.factories` | `EnableAutoConfiguration` 注册该类；开关 `z.agent.enabled`；产出 3 个 `@Bean` |
| 对外 DTO | `z-agent-api` | `AgentDto`（`kind` 缺省 `"react"`）、`RunRequest`、`RunResponse`、`StreamChunk`、`TokenUsageDto` + `AgentException`（6 个错误码常量）；POM **没有任何 `<dependencies>`**，真·零依赖 |

复算 bean 口径（**别用 `grep -c '@Bean'`**：那个文件里有 4 处 `@Bean` 文本，第 4 处是"不要重复 @Bean"那句注释；
取"注解后紧跟方法签名"才是 3）：

```bash
grep -A1 '@Bean' z-agent-starter/src/main/java/com/zifang/z/agent/starter/autoconfig/ZAgentAutoConfiguration.java \
  | grep -c 'public'      # ⇒ 3（agentRegistry / llmAdapter / agentRunner）
```

---

## 🏗️ 项目结构

```
z-agent/
├── pom.xml                    # 聚合根 POM：parent z-boot-parent:1.2.6、<revision>1.0.7</revision>、7 个 <module>、central profile
├── LICENSE                    # MIT（Copyright (c) 2026 z-opc-foundation）
├── README.md
├── _doc/                      # 文档收口目录（001_arch/ 内含项目总览 00-overview.md）
├── _frontend/                 # 前端子工程暂存位（z-agent-component / z-agent-suit，不被 Maven 构建读取）
├── _sql-migrated/             # 历史 SQL 迁移脚本（.sql，只读归档）
├── skills/                    # 插件/技能定义（JSON）
├── z-agent-api/               # 零依赖 DTO + 异常（POM 无 <dependencies>）
│   └── src/main/java/com/zifang/z/agent/api/
│       ├── dto/               # AgentDto / RunRequest / RunResponse / StreamChunk / TokenUsageDto
│       └── exception/         # AgentException
├── z-agent-core/              # 原有四模块的全部逻辑与全部测试
│   ├── src/main/java/com/zifang/z/agent/core/
│   │   ├── agent/             # LlmAdapter / ReActAgent / PlanAgent
│   │   ├── controller/        # AgentController（/agent/**）
│   │   ├── properties/        # AgentProperties（@ConfigurationProperties("z.agent")）
│   │   ├── registry/          # AgentRegistry
│   │   └── runner/            # AgentRunner
│   └── src/test/java/…/core/  # AgentRegistryTest / LlmAdapterTest / LlmAdapterRoutingTest / PlanAgentTest / AgentEndToEndTest
├── z-agent-starter/           # 自动装配
│   └── src/main/
│       ├── java/…/starter/autoconfig/ZAgentAutoConfiguration.java
│       └── resources/META-INF/spring.factories
├── z-agent-admin/             # 控制面（REST + 静态页）
│   └── src/main/
│       ├── java/…/admin/{controller/AdminController,service/AdminQueryService}.java
│       └── resources/index.html          # 该模块 resources 下只有这一个文件，没有 application*.yml
├── z-agent-common/            # 2026-10-18 从 z-opc 迁入：公共 DTO / 实体 / 工具
│   └── src/main/java/…/common/
├── z-agent-engine/            # 2026-10-18 从 z-opc 迁入：agent 运行时（react / plan / multi / flow 节点 / llm / tool / mcp …）
│   └── src/{main,test}/java/…/engine/
└── z-agent-center/            # 2026-10-18 从 z-opc 迁入：控制面（聚合 3 个子模块）
    ├── z-agent-center-core/   # 领域核心：实例 / 记忆 / 插件 / 模板 / flow 定义 / 分享 / AK …
    ├── z-agent-center-web/    # REST 层：18 个 Controller（/api/agent/** 等）
    └── z-agent-center-starter/# 可执行入口：Main（@SpringBootApplication + main()）
```

规模实测：main **291** 个 `.java`（现读，尺子可钉）；test **28** 个 / 合计 **48004** 行是 **2026-10-20 快照**（**不含本仓 README 自守卫** —— 守卫落在 `z-agent-core/src/test`，这两个数必然漂，故只作快照不作断言）。

```bash
find . -path '*/target' -prune -o -name '*.java' -print | grep -c '/src/main/'   # ⇒ 291
find . -path '*/target' -prune -o -name '*.java' -print | grep -c '/src/test/'    # ⇒ 26（2026-10-20 快照，不含本仓 README 自守卫）
find . -path '*/target' -prune -o -name '*.java' -print | xargs wc -l | tail -1  # ⇒ 48004 total（同上快照口径）
```

分模块（main / test / @Test）：`z-agent-center` 204/1/6 · `z-agent-engine` 67/21/161 · `z-agent-core` 7/5/47 ·
`z-agent-api` 6/0/0 · `z-agent-common` 4/0/0 · `z-agent-admin` 2/0/0 · `z-agent-starter` 1/0/0 —— **仓级 200 支 `@Test`**（main 计数现读、尺子可钉；test 与 `@Test` 计数是 **2026-10-20 快照**，同样不含本仓 README 自守卫）。

本仓**没有** `deploy/`、`k8s/`、`Dockerfile*`、`docker-compose*.yml`、`Makefile`（逐个 `ls -d` 实测均不存在），
因此这里不写部署章节。文档按 `lead/008_组织规范/002_项目文档收口规范` 收口在 `_doc/` 下，见文末「文档目录」章节。

**7 个模块都留在 reactor 里**（`grep -c '<module>' pom.xml` ⇒ `7`），且**全仓没有一处 `maven.deploy.skip`**
（复算：`rg --no-ignore -n "maven.deploy.skip" --include='pom.xml' .` ⇒ 空；根 POM 里那处 `maven.deploy.skip`
只是 `excludeArtifacts` 的注释文本，不是属性）。
⇒ `z-agent-admin` **不在** `1.0.x` 的发布集里：根 POM `central` profile 用 `central-publishing-maven-plugin`
的 `<excludeArtifacts><excludeArtifact>z-agent-admin</excludeArtifact></excludeArtifacts>` 把它点名排除
（该插件不认 `maven.deploy.skip`，`excludeArtifacts` 才是生效的那道）。实测 Central：`z-agent-admin` 只发到 `0.1.4`，
其余六个坐标（含新增的 `z-agent-common` / `z-agent-engine` / `z-agent-center`）都有 `1.0.0` / `1.0.1`。

---

## 🔧 技术栈

| 层级 | 技术 | 出处 |
|------|------|------|
| 语言 / 运行时 | Java 17（2026-10-30 火车） | 父链 `z-boot-parent:1.2.6` 的 `pluginManagement`（Spring Boot 3.3.13） |
| 框架 | Spring Boot 2.7.18（`spring-boot` / `spring-boot-autoconfigure`） | 版本由父链属性 `spring-boot.version` 供给；中央发布 POM 实测 `2.7.18` |
| Web 层 | `spring-web` / `spring-webmvc` `5.3.39` | `z-agent-core:1.0.1` 发布 POM 实测 |
| 序列化 | `jackson-databind` `2.18.6` | 同上 |
| 日志门面 | `slf4j-api` `1.7.36` | 同上 |
| Agent 抽象 | `z-agent-kernel-*` `0.2.5`（8 个 artifact） | 根 POM `z-agent-kernel.version` |
| 测试 | JUnit 4（`junit:junit`，`z-agent-starter` 另加 `spring-boot-starter-test` + `junit-vintage-engine`，均 test scope） | 各模块 POM |
| 构建 | Maven + flatten-maven-plugin `1.7.2`（`flattenMode=oss`）+ maven-release-plugin `3.1.1`（`tagNameFormat=v@{project.version}`） | 根 POM |
| 发布 | `central` profile：`maven-source-plugin` 3.3.1 / `maven-javadoc-plugin` 3.11.2 / `maven-gpg-plugin` 3.2.7 / `central-publishing-maven-plugin` 0.8.0（`autoPublish=true`，`excludeArtifacts=z-agent-admin`） | 根 POM `<profiles>` |

**`z-util` 与 ORM 依赖现状**（复算：逐个模块 POM 的 `<dependencies>` 段）——
`z-agent-core` 依赖 `z-util-parser-json`；`z-agent-common` 依赖 `mybatis-plus-annotation`；
`z-agent-engine` 依赖 `z-util-core` + `z-util-parser-json`；`z-agent-center-core` 依赖 `z-util-wf-kernel` + `z-util-parser-json`；
`z-agent-center-web` 依赖 `z-util-core` + `z-util-parser-json`；根 POM 的 DM 钉 `z-util-core` / `z-util-parser-json` / `z-util-dsl-kernel`。
`z-agent-engine` / `z-agent-center-*` 另带 `z-boot-base` / `z-boot-datasource-starter` / `spring-boot-starter-jdbc`。
只有 `z-agent-api` / `z-agent-starter` / `z-agent-admin` 三个模块**不碰 z-util / ORM**（`z-agent-api` 的 POM 更是连 `<dependencies>` 段都没有，真·零依赖；`z-agent-starter` / `z-agent-admin` 各自只依赖 `z-agent-core` + Spring 那几件，不含 z-util / mybatis-plus）。

`flattenMode=oss` 是 2026-09-29 从 `resolveCiFriendliesOnly` 改的（commit `63d340b`），效果可回读验证：
中央 `z-agent-starter:0.1.3` 的发布 POM 里还有 `<parent>`，`0.1.4` / `1.0.0` / `1.0.1` 的都没有
（复算：`curl -s …/z-agent-starter/1.0.1/z-agent-starter-1.0.1.pom | grep -c '<parent>'` ⇒ `0`）
⇒ 消费方不再需要顺着 `z-agent → z-boot-parent` 才能补齐版本。

---

## 🚀 快速开始

### 编译

```bash
mvn clean install -DskipTests
```

版本口径全部由父链下发；构建报找不到版本时，先确认能从 repo1 解析到
`io.github.yuku123:z-boot-parent:1.2.6` 与 `z-agent-kernel-*:0.2.5`（两者都已实测存在）。

### 怎么接（三步，缺一不可）

```xml
<dependency>
  <groupId>io.github.yuku123</groupId>
  <artifactId>z-agent-starter</artifactId>
  <version>1.0.1</version>
</dependency>
```

**第一步：显式打开装配。** 装配类上挂的是
`@ConditionalOnProperty(name = "z.agent.enabled", havingValue = "true", matchIfMissing = false)`，缺省不装。
这条是刻意加的，防止与 z-opc 内部遗留的 `z-agent-center-*` 撞 bean（出处 `ZAgentAutoConfiguration` 类注释，FEATURE066 2026-09-23）。

```properties
z.agent.enabled=true
```

**第二步：自己提供 `LlmProvider` bean。** 装配只是把容器里**已有**的 `LlmProvider` 收进 `LlmAdapter`
（`ObjectProvider<LlmProvider>` 迭代 + `registerProvider`），内核 provider 是 POJO、没有 Spring 注解，
所以 starter 不会替你装任何 provider。provider 数为 0 时，任何 `POST /agent/{name}/run` 都会以
`no provider supports model: …` 失败：

```java
@Bean
public LlmProvider openAiProvider() {
    return new OpenAIProvider();   // com.zifang.z.agent.kernel.llm.provider
}
```

**第三步：自己把 agent 注册进注册中心。** 原有四模块的生产代码里没有任何 `registry.register(...)` 调用，
也没有按 `AgentDto.kind` 分流的工厂（复算：`rg --no-ignore -n "\.register\(|new ReActAgent|new PlanAgent" --glob '*.java' z-agent-api/src/main z-agent-core/src/main z-agent-starter/src/main z-agent-admin/src/main` ⇒ 空，
只有测试在调）。`kind` 目前只是展示用元数据：
（注意：`z-agent-engine` 里另有一套自己的 `ReActAgent` 与 `WorkerAgentRegistry`，与本表说的 `core` 那套不是同一个东西。）

```java
@Bean
public ApplicationRunner registerAgents(AgentRegistry registry, AgentProperties props, LlmAdapter llm) {
    return args -> registry.register(
            "researcher",
            AgentDto.builder().name("researcher").kind("react").model("gpt-4o-mini").build(),
            new ReActAgent(dto, props, llm, tools));   // tools 在构造期绑定
}
```

### 配置键（`z.agent.*`，取自 `core/properties/AgentProperties.java`）

字段是驼峰，配置文件写 kebab 或驼峰都认（Spring relaxed binding）；下表给 kebab 写法。
"生效"列按现读代码判定，不看注释。

| 键 | 缺省值 | 实际读取点 | 生效 |
|---|---|---|---|
| `z.agent.enabled` | 无（必须显式 `true`） | `ZAgentAutoConfiguration` 类注解 | 是（总开关） |
| `z.agent.default-model` | `gpt-4o-mini` | `ReActAgent:175` / `PlanAgent:171` / `LlmAdapter:74` | 是（三级回退末端：`config.model` → `AgentDto.model` → 本键） |
| `z.agent.default-max-steps` | `8` | `ReActAgent:182` | 是（只约束 ReAct；`PlanAgent` 步数 = 计划条目数，不读这个键） |
| `z.agent.default-temperature` | `0.7` | `ReActAgent:106` / `PlanAgent:100,123,143` | 是 |
| `z.agent.default-top-p` | `0.0` | 同上 | 是 |
| `z.agent.default-max-tokens` | `2048` | 同上 | 是 |
| `z.agent.default-timeout-ms` | `300000` | **无**：除自身 getter/setter 外全仓零引用 | 否（死键；单次调用没有超时控制） |
| `z.agent.providers` | 空 map | `LlmAdapter:115`（`mappedProviderName`） | 是（"模型 → provider bean 名"显式映射表；命中时**不回落** `supportsModel` 扫描，映射到未注册的 provider 直接抛 `RUN_FAILED`） |

复算：`grep -n 'private \|public ' z-agent-core/src/main/java/com/zifang/z/agent/core/properties/AgentProperties.java`，
再 `rg --no-ignore -n "getProviders|getDefaultTimeoutMs" --glob '*.java' .` ⇒ `getProviders` 命中 `LlmAdapter:115`（另有测试命中），
`getDefaultTimeoutMs` 只命中该类自身。

单次请求还能覆盖 `config` 里的 **驼峰** 键（`{"config":{"maxSteps":3,"model":"gpt-4o"}}`，
`ReActAgent:171-182`）—— 这一处**不是** relaxed binding，写 `max-steps` 不生效；且 `maxSteps` 必须是 JSON 整数
（`instanceof Integer`），传字符串会被忽略。

### 环境变量

本仓**不读任何环境变量**（`System.getenv` 实测 0 命中），也没有任何 profile 差异（仓内**无** `application*.yml` / `application*.yaml`）。
`z-agent-center-core` 里有 3 处 `@Value("${z.skill-center.base-url:…}")` / `@Value("${z.skill-center.timeout-ms:5000}")` /
`@Value("${z-lc.tool.base-url:…}")`，占位符的缺省值是**字面量**、不是环境变量引用。
API key 之类由宿主应用自己注入到 provider bean 的构造参数里，不落本仓；因此这里没有需要覆盖的机密项。

### 起控制面

starter 的 `@ComponentScan` 只扫 `core.controller / core.registry / core.runner / core.agent / core.properties` 五个包，
**不含 `com.zifang.z.agent.admin`**。要拿 `/z-agent/admin/**`，宿主应用得自己扫到它（`AdminController` 是 `@RestController`、
`AdminQueryService` 是 `@Service`）。同理，`index.html` 在 jar 的 classpath 根，而 Spring Boot 默认静态目录是
`classpath:/META-INF/resources/`、`/resources/`、`/static/`、`/public/` 四处 ⇒ 默认端不出来，需要宿主映射。

---

## 🔌 API 一览

本表覆盖**原有四模块**（`core` / `admin`）的 HTTP 面：`@RequestMapping` 实测就 9 行（2 个类级 + 7 个方法级）。
仓级另有 `z-agent-center-web` 的 **18 个 Controller / 135 个方法级端点**（`/api/agent/**` 等），合计类级 20 / 方法级 142 —— 那部分不属本表口径。

| 方法 | 路径 | 干什么 | 出处 |
|---|---|---|---|
| GET | `/agent/list` | 列全部已注册 agent 元信息（`List<AgentDto>`） | `core/controller/AgentController.java:48` |
| GET | `/agent/{name}` | 取单个 agent 元信息；未知名抛 `NOT_FOUND` | 同上 `:53` |
| POST | `/agent/{name}/run` | 同步跑一轮，返回 `RunResponse`（`output`/`steps`/`usage`/`finishedReason`/`errorMessage`/`metadata`） | 同上 `:58` |
| POST | `/agent/{name}/stream` | **占位，不流式**（声明 `produces=text/event-stream`，实际返回 JSON map） | 同上 `:65` |
| GET | `/z-agent/admin/overview` | `agentCount` / `agents` / `providerCount` / `models` / `status` | `admin/controller/AdminController.java:24` |
| GET | `/z-agent/admin/agents` | agent 名字列表（`List<String>`） | 同上 `:29` |
| GET | `/z-agent/admin/models` | `LlmAdapter.listModels()` | 同上 `:34` |

`POST /agent/{name}/run` 的请求体字段（`AgentController.parseRequest`，全部可省）：`input`、`history`（对象数组）、
`toolNames`（数组）、`config`（对象）。路径无 context-path 前缀，无鉴权拦截 —— 认证/租户隔离由宿主应用负责。

复算整张表：`rg --no-ignore -n "Mapping\(" --glob '*.java' z-agent-core z-agent-admin`；只数方法级：
`grep -rhE '@(Get|Post|Put|Delete)Mapping' --include='*.java' z-agent-core z-agent-admin | wc -l` ⇒ `7`。

---

## 🧪 测试

```bash
mvn test          # z-agent-core 47 支 @Test（2026-10-20 快照，不含本仓 README 自守卫），全程 mock provider：不发真网络请求、不起 Spring 上下文
```

本节覆盖 `z-agent-core`（仓级总量见下）：

| 测试类 | 支数 | 覆盖 |
|---|---|---|
| `core/agent/AgentEndToEndTest` | 10 | ReAct 工具链多步、`max_steps`、tool not found、LLM 异常、按 model id 路由；Plan 正常计划与"解析不出→整段当一步" |
| `core/agent/LlmAdapterTest` | 10 | provider 路由与未知模型抛错、`parseArguments`、`findTool`、`toolResultMsg`、usage 累加、`listModels`/`providerCount` |
| `core/agent/LlmAdapterRoutingTest` | 10 | `z.agent.providers` 显式映射优先：映射命中、映射到未注册 provider 直接抛错、空白值不生效、回落 `supportsModel` |
| `core/registry/AgentRegistryTest` | 10 | register/get/describe/list/unregister/覆盖同名、空 name 与 null 入参拒绝 |
| `core/agent/PlanAgentTest` | 7 | 编号计划解析（点号、中英文括号、全角、部分编号、空/null） |

（表里的「支数」是 **2026-10-20 快照**，不含本仓 README 自守卫。）

分模块复算：`for m in z-agent-*; do printf "%-16s %s\n" "$m" "$(grep -rho '@Test' --include='*.java' $m 2>/dev/null | wc -l | tr -d ' ')"; done`
⇒ `z-agent-engine` 147、`z-agent-core` 47、`z-agent-center` 6，`z-agent-api` / `z-agent-starter` / `z-agent-admin` / `z-agent-common` 各 0
—— **仓级 200 支**（测试类合计 26 个 `.java`）。**这组数是 2026-10-20 快照，不含本仓 README 自守卫**（守卫落在 `z-agent-core/src/test`，落地后本命令会多出守备用例数）。测试框架：core / engine 用 JUnit 4（`org.junit.Test`），
`z-agent-center` 用 JUnit 5（`org.junit.jupiter.api.Test`）。

如实说明的缺口：全仓没有一支 `@SpringBootTest` / `@WebMvcTest` / `MockMvc`
（复算：`rg --no-ignore -n "SpringBootTest|MockMvc|WebMvcTest" --glob '*.java' .` ⇒ 空），
`AgentController`、`AdminController`、`ZAgentAutoConfiguration` 在测试里一次都没被引用
⇒ 上面 7 个端点的真实返回形态、以及装配条件本身，目前没有任何自动化验收。

---

## ⚠️ 明确没做的（别当成已完成）

- **`/agent/{name}/stream` 是占位。** 它不进 runner，直接返回
  `{status:"sse-ready", agent:<name>, note:"SSE streaming endpoint placeholder; production wires runner.stream() to SseEmitter"}`
  （`AgentController:65-74`）。类注释里"POST /agent/{name}/stream — SSE 流式"这一句**当前不成立**。
- **整条链路都没有真流式。** `AgentRunner.stream(...)` 在生产里没有任何调用方（对它的引用只有上面那句 `note`）；
  更下一层，`ReActAgent.streamRun` / `PlanAgent.streamRun` 都只是调 `run()` 后触发 `onComplete`，
  回调入参 `onStep` 从未被调用（复算：`rg --no-ignore -n "onStep" --glob '*.java' z-agent-core/src/main z-agent-api/src/main z-agent-starter/src/main z-agent-admin/src/main` ⇒ 只命中两处参数声明）。
  ⇒ `StreamChunk`（api 模块，58 行）没有任何生产出口。
- **请求级 `toolNames` 是死参。** `AgentRunner:105` 把它塞进 `config`，但 `core` 里没有任何读取点
  （复算：`rg --no-ignore -n "toolNames" --glob '*.java' */src/main` ⇒ 只有 DTO、Controller 解析、Runner 写入三处）。
  工具只能在构造 `ReActAgent` 时通过 `List<Tool>` 绑定。
- **一个配置键不生效**：`z.agent.default-timeout-ms`（详见上表"生效"列）。`z.agent.providers` **已生效** ——
  `LlmAdapter.resolve()` 把它当"模型 → provider bean 名"的显式映射表，命中时不再回落 `supportsModel` 扫描。
- **注册中心是内存版**：`ConcurrentHashMap`，进程重启即空，没有持久化、没有多实例同步。
- **控制面 `models` 的口径 = `LlmAdapter.listModels()`**，即"注册进来的 provider 声称支持什么"，
  不是平台真的可用的模型清单；一个 provider 都没注册时它就是空列表（`providerCount` 同步为 0）。
- **父链 `z-boot-parent:1.2.6` 里 `z-agent.version` 槽位是 `1.0.6`**，比本仓 `<revision>`（`1.0.7`）低一格；
  下一刀抬版本时本仓必须晚于 parent，否则 parent 会指向一个还没上的版本。

---

## 文档目录

本项目文档统一收口在 `_doc/` 下（八类固定编号表，桶按需存在）:

- [`_doc/001_arch/`](_doc/001_arch/) — 架构、接口、DB schema、协议、路线图
- [`_doc/003_script/`](_doc/003_script/) — 构建与发布脚本（GPG passphrase 注入器）

---

## 📄 License

MIT，见仓库根 [`LICENSE`](LICENSE)（`Copyright (c) 2026 z-opc-foundation`）；根 POM `<licenses>` 同样声明 MIT License。

_Maintained by the z-opc-foundation organization._

---

<!-- z-opc-foundation-sibling-registry:v1 -->
## 🔗 兄弟仓全景（z-opc-foundation 组织）

本仓隶属于 [z-opc-foundation](https://github.com/orgs/z-opc-foundation/repositories) 组织——一人公司基座的全部自研件（现存 61 仓，含私有仓；口径 2026-11-24 GitHub org API 实读）。

| 仓 | 一句话说明 |
|---|---|
| [z-agent](https://github.com/z-opc-foundation/z-agent) | 云端 Agent 平台的库与 starter——ReAct/Plan 实现 + 注册中心 + REST 网关 + 只读控制面 **（本仓）** |
| [z-agent-kernel](https://github.com/z-opc-foundation/z-agent-kernel) | Agent 框架基座——消息/工具/记忆/provider/会话 SPI + 轻量默认实现（纯 POJO 无 Spring） |
| [z-asset](https://github.com/z-opc-foundation/z-asset) | 企业资产台账——实物设备全生命周期 + 域名/证书/许可到期提醒 |
| [z-security-audit](https://github.com/z-opc-foundation/z-security-audit) | 审计与合规留痕——事件模型 + 哈希链 + 事件出口 SPI + 留存期策略 |
| [z-biz](https://github.com/z-opc-foundation/z-biz) | 商务外壳域——客户/合同/票据/对账四聚合 |
| [z-biz-erp](https://github.com/z-opc-foundation/z-biz-erp) | 进销存 ERP——商品/客商/采购/销售/库存流水/应收应付核销（z-biz 业务线） |
| [z-security](https://github.com/z-opc-foundation/z-security) | 业务数据安全防护入口——场景化策略注册 + 安全线四段流水线对外编排 |
| [z-boot](https://github.com/z-opc-foundation/z-boot) | Spring Boot Starter 聚合仓 + 版本权威（火车制）——唯一消费入口 z-boot-parent |
| [z-bot](https://github.com/z-opc-foundation/z-bot) | 本地 agent 应用——终端 CLI + HTTP/SSE web 控制台 + 多通道 gateway（飞书/钉钉/webhook） |
| [z-cache](https://github.com/z-opc-foundation/z-cache) | RESP2 协议兼容的分布式内存缓存——Java 8 + Netty，Redis 客户端零修改直连 |
| [z-camuda](https://github.com/z-opc-foundation/z-camuda) | 【已退役·归档】基于 Camunda 的工作流封装层（原 z-wf 改名，与现行 z-wf 无共同历史） |
| [z-cognition](https://github.com/z-opc-foundation/z-cognition) | 业务认知域/认知舱——术语/概念/证据链 + memory/kb/ontology 渐进式模块 |
| [z-config](https://github.com/z-opc-foundation/z-config) | 分布式配置中心 + 服务注册中心（类 Nacos）——Netty 长连接推送 + React 控制台 |
| [z-ctc](https://github.com/z-opc-foundation/z-ctc) | 4A 中心——认证/授权/账户/审计，多租户 JWT + SSO 跨子域 |
| [z-dms](https://github.com/z-opc-foundation/z-dms) | 数据源管控底座——统一登记、统一建池、统一探活、变更统一推送 |
| [z-env](https://github.com/z-opc-foundation/z-env) | 本地中间件与基础设施环境——31 个 docker-compose 场景 + make 一键运维 |
| [z-etl](https://github.com/z-opc-foundation/z-etl) | ETL 引擎——DataX 式线性作业 + Flink 式 DAG 流管道（键控状态/水位/窗口） |
| [z-ext](https://github.com/z-opc-foundation/z-ext) | Java 扩展点框架——@ExtPoint/@ExtImpl 运行期选实现，五档侵入方式 |
| [z-frontend-common](https://github.com/z-opc-foundation/z-frontend-common) | 全仓共享前端基座——AppLayout/LoginPage 等前端规范的唯一承载 |
| [z-frontend-markdown](https://github.com/z-opc-foundation/z-frontend-markdown) | Markdown 通用共享组件包（npm）——MarkdownLiveEditor/NoteMarkdown/MermaidBlock 单一真源 |
| [z-frontend-render](https://github.com/z-opc-foundation/z-frontend-render) | 平台共享前端渲染引擎——后端 schema 是唯一事实源，报表与低代码共用 |
| [z-graph](https://github.com/z-opc-foundation/z-graph) | 独立图数据库——MVCC 版本链存储 + OpenCypher 子集 + Bolt 风格协议 + React 控制台 |
| [z-gw](https://github.com/z-opc-foundation/z-gw) | 自研高性能 API 网关——Netty 手写运行时，Route/Predicate/Filter 模型可嵌 Spring Boot |
| [z-indexer](https://github.com/z-opc-foundation/z-indexer) | 代码索引服务——仓库注册表 + 定时重建索引 + 符号/调用链查询 |
| [z-introduce](https://github.com/z-opc-foundation/z-introduce) | 组织仓库展示站——全仓实测元数据汇总成可搜索静态站点 |
| [z-lc](https://github.com/z-opc-foundation/z-lc) | 低代码平台——DB 驱动通用 CRUD 引擎 + 报表/模型设计框架 |
| [z-llm-agent](https://github.com/z-opc-foundation/z-llm-agent) | CLI Agent 服务化——把本机 CLI agent（CC/Hermes/Qoder 等）暴露成 OpenAI 兼容对话 API |
| [z-llm-gateway](https://github.com/z-opc-foundation/z-llm-gateway) | LLM 网关——OpenAI/Anthropic 双协议面 + 多 vendor 凭据池、限流与 token 记账 |
| [z-llm-msghub](https://github.com/z-opc-foundation/z-llm-msghub) | msgHub 中心消息路由——WebSocket 中心枢纽 + Agent 侧客户端 SDK |
| [z-security-mask](https://github.com/z-opc-foundation/z-security-mask) | 脱敏与遮蔽引擎——按敏感命中位置遮蔽，策略即数据 |
| [z-mcp](https://github.com/z-opc-foundation/z-mcp) | MCP 服务端 + 上游聚合网关——Java 8 手写协议层，Spring Boot 自动装配 |
| [z-meta](https://github.com/z-opc-foundation/z-meta) | 元数据管理平台——租户/应用/接口清单登记 + @BizModel 业务模型采集 |
| [z-mill](https://github.com/z-opc-foundation/z-mill) | 资料磨坊——全格式文档转 Markdown/JSON/纯文本/HTML（对标 MinerU） |
| [z-mist](https://github.com/z-opc-foundation/z-mist) | KMS 分布式密钥/秘密管理平台——集中加密存储 + Netty 协议 + starter 嵌入 |
| [z-mq](https://github.com/z-opc-foundation/z-mq) | 自研分布式消息队列——NameServer+Broker+Store，形状对标 RocketMQ、自有 Netty 协议 |
| [z-msg](https://github.com/z-opc-foundation/z-msg) | 多通道消息 + WebSocket 实时下发基础设施——短信/邮件/站内信/Webhook/IM 平台 |
| [z-observer](https://github.com/z-opc-foundation/z-observer) | 可观测性域——指标/日志/链路 + 告警引擎 |
| [z-opc](https://github.com/z-opc-foundation/z-opc) | 一人公司统一后端+统一前端——单 JVM all-in-one 承载协作/Agent/RPA/交易/资产等业务域与自研中间件 |
| [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) | 组织治理大脑——事实表、强制规范、跨仓工具集、新机器恢复钥匙（本清单权威持有处） |
| [z-opcs](https://github.com/z-opc-foundation/z-opcs) | 任务撮合/服务市场——用户付费发布诉求，持有者接单完成，金额自动瓜分 |
| [z-ops](https://github.com/z-opc-foundation/z-ops) | 个人公司运维平台——部署单元/镜像构建/WebShell/K8s 巡检 + Ops Agent 执行器 |
| [z-oss](https://github.com/z-opc-foundation/z-oss) | 对象存储服务——自持 local 后端 + aliyun/s3 对接层，starter 注入 OssTemplate |
| [z-product](https://github.com/z-opc-foundation/z-product) | 产品设计信息汇总仓（开发域 PM 工件） |
| [z-qa](https://github.com/z-opc-foundation/z-qa) | 步骤式 API 链路测试平台——用例/计划/执行/报告/质量看板（对标 TestRail·MeterSphere） |
| [z-rpa](https://github.com/z-opc-foundation/z-rpa) | RPA 产品皮——应用市场/需求中心（执行归 z-script，触发归 z-schedule） |
| [z-rpc](https://github.com/z-opc-foundation/z-rpc) | Java 8 + Netty RPC 框架——微内核 + SPI 插件化，形状参照 Dubbo/gRPC |
| [z-schedule](https://github.com/z-opc-foundation/z-schedule) | 分布式任务调度中枢（对标 XXL-Job）——选主 + 时间环排期，starter 嵌入宿主 |
| [z-script](https://github.com/z-opc-foundation/z-script) | 多 DSL 脚本平台 + Mock 平台——沙箱执行/版本灰度/可注册 MCP Tool，starter 内嵌 |
| [z-security](https://github.com/z-opc-foundation/z-security) | 数据安全域编排层——场景→策略→识别→脱敏→水印→审计 四段流水线编排 |
| [z-security-sense](https://github.com/z-opc-foundation/z-security-sense) | 敏感识别与分类分级引擎——数据安全线底座（规则目录 + 可插拔识别器 + 分类分级） |
| [z-skill](https://github.com/z-opc-foundation/z-skill) | Skill 平台聚合器——归一化各家 Skill 形状，再按各家 API 形状发回 |
| [z-surl](https://github.com/z-opc-foundation/z-surl) | 短网址服务——短码生成/解析/命中统计，starter 一行集成 |
| [z-task](https://github.com/z-opc-foundation/z-task) | 任务协作平台——项目空间/看板/任务卡片（看板范式，对标 Trello·Teambition） |
| [z-team](https://github.com/z-opc-foundation/z-team) | 数字员工协同域——全栈独立仓，自 z-opc 毕业 |
| [z-trade](https://github.com/z-opc-foundation/z-trade) | 交易域独立仓——自 z-opc reactor 迁出 |
| [z-util](https://github.com/z-opc-foundation/z-util) | 底层 Java 工具库——89 个模块 POM，Java 8/17 口径，按需引用按需升级 |
| [z-vector](https://github.com/z-opc-foundation/z-vector) | 自研 Java 向量数据库——嵌入式+可独立部署，ANN+Payload 过滤，兼容 Qdrant REST |
| [z-voice-demo](https://github.com/z-opc-foundation/z-voice-demo) | 语音链路 demo——流式识别→kernel LLM→流式 TTS→可打断 的契约验证实现 |
| [z-security-watermark](https://github.com/z-opc-foundation/z-security-watermark) | 水印引擎——显式文字/图片隐写/盲水印，三种技术成对「打+验」 |
| [z-webide](https://github.com/z-opc-foundation/z-webide) | 企业级 WebIDE 后端——Git 仓/共享目录秒变 code-server 实例，全生命周期管理 |
| [z-wf](https://github.com/z-opc-foundation/z-wf) | 自研流程引擎——不依赖 Camunda/Flowable，定义层与运行时全自研 |

**已退役仓**（迁至 [z-trash](https://github.com/z-trash) 组织，archived 只读）：

| 仓 | 说明 |
|---|---|
| [z-agent-proxy](https://github.com/z-trash/z-agent-proxy) | 三方 coding agent 适配代理（Aider/Cursor → kernel Agent SPI），2026-10-26 退役 |
| [z-kb](https://github.com/z-trash/z-kb) | 自研知识库系统（对标 LightRAG/RAGFlow），2026-11 并入 z-cognition 认知舱后退役 |
| [z-ontology](https://github.com/z-trash/z-ontology) | 本体层（TBox/ABox/RDFS 推理），并入 z-cognition 后退役 |

另有 [z-report](https://github.com/z-opc-foundation/z-report)（报表域，2026-10-11 撤销并入 z-lc（远端已删除））。

总清单权威持有处在 [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) `008_组织规范/005_兄弟仓清单.md`。
