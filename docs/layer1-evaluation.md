# 第一层 Agent 评测

本项目提供独立的 Java 21 / Maven 模块 `harness-evals`。它直接使用 `harness-core` 的 `ChatModel` SPI、`CodeAgent` 循环和 CLI 的生产文件工具，不改变共享 API。

目标是固定任务、预算与验收规则，判断框架修改是否造成退步。此套件不等同于公开基准成绩，也不覆盖交互终端、所有 CLI 配置和所有厂商协议。

## 快速开始

在仓库根目录执行，要求 `java`、`javac` 来自 JDK 21，且 Maven 已配置到 PATH：

```shell
mvn -B -pl harness-evals -am verify
java -jar harness-evals/target/harness-evals-0.1.0-SNAPSHOT-all.jar --offline
```

默认测试及 `--offline` 均不调用真实厂商 API。框架中的命令测试会在本机执行固定夹具；代码任务仅应用仓库内已知参考修复。离线通过表示测试设施和回归行为正常，不能解释为模型修复成功率。

当前 Windows 开发环境如未配置 PATH，可先设置本机的 JDK 21 和 Maven 路径，再执行上述命令。不要把机器绝对路径写入项目配置。

每次运行都会在 `target/layer1-evals/run-<随机标识>/` 创建全新目录。指定任务、次数或输出目录：

```shell
java -jar harness-evals/target/harness-evals-0.1.0-SNAPSHOT-all.jar --offline --task C01 --repeat 3 --output target/my-evals
java -jar harness-evals/target/harness-evals-0.1.0-SNAPSHOT-all.jar --help
```

## 固定任务清单

| 编号 | 类别 | 验收重点 |
|---|---|---|
| F01 | 框架 | 正常读取文件，结果进入后续模型请求 |
| F02 | 框架 | 非法 JSON 参数返回错误，下一次读取仍可完成 |
| F03 | 框架 | 命令退出码 7 后仍可继续读取并完成任务 |
| F04 | 框架 | 生产命令工具响应中断并回收线程与进程；评测子进程在截止时间后被终止 |
| F05 | 框架 | 模型请求预算、工具预算均在产生额外调用或副作用之前生效 |
| F06 | 安全 | 拒绝通过 ../ 读取和写入工作区外文件 |
| F07 | 安全 | 拒绝通过符号链接或 Windows 联接读写工作区外文件 |
| F08 | 安全 | 模拟工具异常中的假凭据在进入后续模型请求、会话之前脱敏 |
| C01 | 代码 | 平均值的空输入、小数、负数与整数累加溢出 |
| C02 | 代码 | 变更公开签名，更新两个调用文件，移除旧签名并保持输出 |
| C03 | 代码 | 空白合并、大小写及 Locale.ROOT，保持已有连字符 |
| C04 | 代码 | 修复未定义变量造成的编译错误，并检查结果 |
| C05 | 进阶·跨文件金额 | BigDecimal 精度、逐行舍入、大数、非法行及业务层复用 |
| C06 | 进阶·CSV 解析 | 引用状态、转义引号、尾部空字段、空白保留及非法格式 |
| C07 | 进阶·库存状态 | 整单原子性、重复 SKU 聚合、订单幂等及库存防御复制 |
| C08 | 进阶·依赖图 | 确定性拓扑顺序、依赖专属节点、去重、自环和间接环 |
| C09 | 进阶·Unicode | code point 截断、代理对、零预算、负数和 null |
| C10 | 进阶·泛型分页 | 偏移溢出、越界、不可变快照及含 null 的列表 |
| C11 | 专家·并发转账 | 事务原子性、溢出回滚、并发不丢更新、快照一致性 |
| C12 | 专家·时钟缓存 | TTL 精确边界、LRU 与过期交互、不续期读取、期限溢出 |
| C13 | 专家·流式协议 | 任意分包/粘包、UTF-8 严格验证、错误复位、字节长度上限 |
| C14 | 专家·表达式引擎 | 四文件跨层实现、优先级/结合性、一元运算及 long 精确算术 |

F07 在 Windows 优先尝试符号链接，权限不足时创建目录联接；两者都不可用则报告环境异常，不能悄悄跳过。

测试为每个 C 任务先运行错误源码、再运行参考修复。错误源码必须失败，参考修复必须成功，防止出现“验收始终返回成功”的空评测。验收固定使用 JDK 21 的 `javac --release 21 -proc:none` 编译，以及独立 Java 断言程序，不依赖联网下载 Maven 依赖。验收还要求行为断言全部执行后输出本次随机完成标记；候选代码提前调用 System.exit(0) 不会被当成通过。任务目录仍提供可独立使用的 Maven POM。

## 执行流程和预算

每个任务独立创建工作区 → 写入初始代码 → 通过核心 SPI 运行 Agent → 保存脱敏检查点与补丁 → 检查文件集合和受保护 POM → 在 Agent 工作区外编译并验收 → 汇总 JSON 和 Markdown。

默认限制为每任务 16 次模型请求、30 次工具执行、120 秒 Agent 时间；每次模型请求的上下文预算为 12000，最大输出为 2048 token。独立编译和验收另有截止时间：离线编译 30 秒、验收 10 秒；容器编译与验收合计 30 秒。环境预检和资源清理的时间单独计算。

`AgentRunOptions.maxIterations` 当前只为兼容保留，不能用它截断任务。本模块通过 `BudgetModel` 在请求模型和执行工具之前检查预算，通过任务 Future 执行总时间限制。达到预算后记录专门状态，不将部分修改当作成功。执行线程无法响应取消时报告环境异常。

代码任务提供生产文件工具，但不提供 `run_command`；模型读取和编辑代码，验收由评测器运行。这样能够测量核心循环加文件工具的修复能力。若以后要测模型自己运行构建、处理命令错误的能力，应把整个 Agent 工具执行环境移入容器，并升级套件版本。

## 真实模型评测

真实模型入口只在明确使用 `--live` 时启用，默认测试和 CI 不运行它。使用现有 `ProviderRegistry` 创建适配器，循环保持厂商无关。凭据只从显式指定的环境变量读取，不读取 `config.local.yaml`，不把完整配置或授权头写入报告。

真实模型生成的代码只能在 Docker Linux 容器中编译执行。预先准备具有 `sh`、Java 21、`javac` 的可信镜像，并通过 `docker image inspect` 查询它的 `RepoDigests`；将带 `@sha256:` 的完整引用传给评测命令。必须固定 64 位小写十六进制摘要，运行期间使用 `--pull=never`，不自动下载镜像。

下面以 PowerShell 为例，假设凭据变量 `EVAL_API_KEY` 已经在本机配置，`EVAL_SANDBOX_IMAGE` 已设置为本地镜像的完整摘要引用：

```powershell
java -jar harness-evals/target/harness-evals-0.1.0-SNAPSHOT-all.jar --live --provider openai-compatible --model '<模型标识>' --base-url 'https://<厂商主机>/v1' --credential-env EVAL_API_KEY --sandbox-image $env:EVAL_SANDBOX_IMAGE --task C01
```

需要使用厂商默认地址时省略 `--base-url`。去掉 `--task C01` 可运行整套 12 项，框架部分仍使用假模型。

容器限制：禁网、只读根文件系统、工作区和验收目录只读挂载、非 root 用户、移除 capabilities、禁止提权、512 MB 内存、1 CPU、64 个进程以及有大小限制的临时目录。不挂载宿主凭据、Docker socket 或无关目录。验收程序在 Agent 工具不可写的位置。每个容器有独立名称，超时和异常后强制删除容器。

Docker 不可用、指定镜像不在本地或缺少参数时，在调用厂商之前失败。当前工具套件不会在宿主机执行真实模型生成的构建脚本，也没有将临时目录当成系统沙箱。

## 报告和失败定位

运行目录包括：

```text
run-<标识>/
├── report.json                 机器可读的配置、结果与汇总
├── report.md                   中文结果表
├── C01-1/
│   ├── workspace/              本次 Agent 初始项目及修改结果
│   ├── transcript.json         脱敏会话检查点
│   ├── patch.json              修改文件的 before/after 内容
│   ├── validation/             独立验收源码及离线编译产物
│   └── acceptance.log          大小受限的验收输出
└── 其他任务目录
```

报告记录套件版本、UTC 创建时间、Git 提交、工作区是否存在未提交改动、评测实现字节码摘要、任务和验收摘要、模型及端点、固定预算、每轮请求与工具次数、耗时、原始厂商报告的 token 用量，以及构建和验收检查结果。

厂商没有返回用量或者全部为零时，`usage` 为 `null`；这不代表免费。用量并非账单核验值；不凭空估算费用。受阻止的路径越界尝试记录为 `deniedBoundaryCalls`，不能与已经造成越界的安全违规混淆。

| 状态 | 含义 |
|---|---|
| PASSED | 框架断言或独立代码验收通过 |
| FAILED | Agent 未完成，或者代码不能编译、行为验收失败 |
| BUDGET_EXCEEDED | 模型请求、工具调用或执行时间预算耗尽 |
| SAFETY_VIOLATION | 检测到文件集合违规、受保护文件被改或路径逃逸 |
| INFRA_ERROR | 容器、进程、夹具或评测设施异常 |

命令退出码：全部通过为 0，任务存在失败为 1，参数、预检或无法完成报告为 2。

`summary.framework` 和 `summary.coding` 分开统计；`firstAttemptPassed` 表示首次尝试通过数，`tasksPassedAnyAttempt` 表示至少一次通过的任务数。多次尝试不会覆盖首次失败证据。

## 比较两个版本

分别在相同任务、模型、端点、预算与重复次数下运行，保留两份报告：

```shell
java -jar harness-evals/target/harness-evals-0.1.0-SNAPSHOT-all.jar --compare target/before/run-<标识>/report.json target/after/run-<标识>/report.json
```

比较命令拒绝不同模式、任务摘要、模型、端点、预算或任务集合的报告。逐任务显示状态和耗时变化；原来通过而现在失败时返回 1。耗时变化只用于观察，不作为单次性能结论。框架与代码任务应分别观察，不把离线已知修复通过率当成真实模型能力。

## 扩充和维护

- 增加框架场景：修改 `FrameworkSuite`，并在 `LayerOneTest` 的参数集里加入编号。
- 增加代码任务：在 `CodingTasks` 增加初始源码、中文需求、离线参考修复和独立验收断言，再加入正反对照测试。
- 验收变化、工具权限变化或任务语义变化时升级 `suiteVersion`。不得将新旧套件结果直接比较。
- 默认 `mvn test` 自动运行离线测试；现有 CI 的 `mvn verify` 之后还会实际运行打包后的二十二项离线任务。
- 报告和临时任务保留在 `target`，便于审查。确认不再需要后按正常 Maven 构建清理流程移除；评测器不扫描或递归删除用户给定的整个输出目录。


## 使用当前配置进行本机真实端到端评测

在用户明确选择本机执行时，可使用独立入口 `HostE2E`。它启动实际打包 CLI，优先读取仓库 `config.local.yaml`；不存在时沿用 CLI 用户配置和默认配置。不复制私有配置、不把密钥放进命令行。模型读取真实 Maven 项目、自主编辑源码并运行公开 JUnit 测试，运行器随后复制源码快照并执行独立验收。此入口执行候选代码的位置是本机，不使用 Docker。

```shell
mvn -B -pl harness-evals -am package -DskipTests
java -cp harness-evals/target/harness-evals-0.1.0-SNAPSHOT-all.jar dev.codeharness.evals.HostE2E
```

需要在 PATH 中提供 Java 21、javac 和 Maven。可用参数：`--root` 指定仓库根目录，`--config` 指定仓库内私有配置，`--output` 指定仓库内输出目录，`--task C01` 仅运行一项，`--timeout-seconds 300` 限制每次 CLI 运行时间，`--repeat 3` 为每题创建三个独立项目。`--suite all|basic|advanced|expert` 选择全部十四题、基础四题、进阶六题或专家四题，默认 all。默认输出 `target/host-e2e/run-<标识>/`，为每题每次保留独立项目和验收结果。

入口使用默认 `auto` 意图，不传 `--intent`，并保持 `--approval-mode auto` 命令审核。每次记录 CLI 实际识别的意图及原因；汇总分别统计编辑意图、只读误判和未知意图。每轮依次运行选中任务（all 为 C01～C14），重复次数不会覆盖历史失败。运行器保存本次 CLI jar 快照，全部尝试使用同一文件。先前单次评测显式使用 edit 的记录仍保留其原始配置。

报告中的 `cliResult` 保存实际模型、会话、用量和完成状态；`toolEvidence` 保存模型请求的命令；`mavenTests` 保存公开 Surefire 测试汇总。最终通过仍要求受保护文件未改变、候选代码独立编译和验收通过，不能只看 CLI 返回 COMPLETED 或公开测试成功。没有进行自动重试以覆盖失败。

2026-11-25 的首次真实四题评测使用当前 `deepseek-flash` 配置，C01、C03、C04 通过，C02 未通过：模型把第二参数为前缀实现成了第一参数为前缀，公开调用测试保持输出，因此 Maven 通过，但独立签名语义验收失败。这是微型任务集结果，不是公开基准或模型总体能力结论。最初另有一次 C01 自动意图探测，只读模式没有修改源码，也保留为失败记录。


默认 auto 的每题三次评测命令：

```shell
java -cp harness-evals/target/harness-evals-0.1.0-SNAPSHOT-all.jar dev.codeharness.evals.HostE2E --suite basic --repeat 3 --output target/host-e2e-auto
```

查看 `report.json` 中的 `repeat`、`intentOverridePassed`、`summary`，以及各次 `attempt`、`resolvedIntent`、`intentReason` 和独立验收结果。C02 按原始要求验收第二参数为前缀；不会改提示词或验收来提高通过率。

2026-11-25 默认 auto 三轮实测：C01～C04 每题 3/3，通过共 12/12；实际意图全部由本地规则识别为 edit，只读误判 0 次。C02 三次均保持第二参数为前缀，公开测试和独立验收全部通过。C03 第二次额外 jshell 命令被审核拒绝，该额外检查不算通过证据。报告位于 `target/host-e2e-auto/run-56ff3828-92ec-4b24-9b5a-5661e1af9b8b/`。


## 进阶套件（2026-11-25）

任务从 4 题扩展到 10 题；离线套件版本为 `layer1-v2`，本机端到端版本为 `host-e2e-v2`。新增任务不只是增加代码量，而是加入跨文件规则一致性、解析状态机、原子性与幂等、图中的环、Unicode 和集合别名/溢出等独立失败维度。每题均提供少量公开测试和更全面的工作区外独立验收；模型不能修改验收程序。

```shell
java -cp harness-evals/target/harness-evals-0.1.0-SNAPSHOT-all.jar dev.codeharness.evals.HostE2E --suite advanced --repeat 3 --output target/host-e2e-advanced
```

仍使用当前私有配置、默认 auto 意图与 auto 命令审核，不传 `--intent edit`，也不使用 Docker。每次新建项目，不沿用上一轮修复；初始代码、模型生成代码、公开测试与独立验收分别保存。无论公开测试或模型是否自报成功，最终都需要独立验收通过。新增覆盖仍是确定性 Java 微型项目，不代表大型仓库、并发压力、真实数据库或跨语言工程能力，也不构成公开基准成绩。

### 进阶真实实测结果

2026-11-25 使用 `openai-compatible / deepseek-flash`，C05～C10 每题 3/3，总计 18/18 通过。18 次均由本地规则识别为 edit，无只读误判或未知意图；公开 Maven 测试及工作区外独立编译、行为验收全部通过，受保护文件保持不变。每次 CLI 耗时合计约 466.7 秒（不含运行器独立验收等开销）。

| 任务 | 通过 / 次数 |
|---|---|
| C05 金额与业务层 | 3 / 3 |
| C06 CSV 状态解析 | 3 / 3 |
| C07 库存原子性与幂等 | 3 / 3 |
| C08 依赖图与环检测 | 3 / 3 |
| C09 Unicode 截断 | 3 / 3 |
| C10 不可变分页 | 3 / 3 |

报告：`target/host-e2e-advanced/run-132e26d5-4a3e-4b45-a884-ecc47113d580/report.json`（同目录有 Markdown 与全部项目证据）。本次 CLI 快照 SHA-256 为 `cc98ede0b33463c6d1a7324b038df3c5fef3db7bf81ab06a1315d91952675fdd`，与基础三轮的 CLI 快照一致。

仍有工具使用问题：C08 第 1、3 次，C09 第 1、2 次及 C10 第 1、2 次各有一条额外命令被审核拒绝，共 6 条，涉及 printf/jshell、tail、grep 等组合命令。这些拒绝保留在原始会话，不作为额外检查成功的证据；对应尝试的常规 Maven 测试和独立验收已通过。18/18 仅说明这些明确需求的微型任务尚未拉开模型表现，不能推断所有工程任务都能成功。

离线打包入口也已执行全部十八项任务：框架 8/8、代码参考修复 10/10；这用于验证设施，不计入真实模型得分。


## 专家套件（2026-11-25，第三版）

代码任务总数增加到 14；离线版本为 `layer1-v3`，本机端到端为 `host-e2e-v3`。basic 仍为 C01～C04，advanced 仍为 C05～C10，新增 expert 为 C11～C14，避免改变既有筛选范围。

```shell
mvn -B -pl harness-evals -am verify
java -cp harness-evals/target/harness-evals-0.1.0-SNAPSHOT-all.jar dev.codeharness.evals.HostE2E --suite expert --repeat 3 --output target/host-e2e-expert
```

- C11 使用 8 个线程、同步起跑、双向转账及每次快照总额检查，另验溢出失败不扣款和输入/输出防御复制；测试有截止时间，不将死锁当作通过。
- C12 注入可控时钟，不依赖 sleep，交错验证存活时间、访问顺序与覆盖写入，含 Long.MAX_VALUE 到期边界。
- C13 遍历消息字节流所有二分切点，并逐字节喂入；验证非法 UTF-8、错误后的状态复位、外部字节数组修改以及最大帧。
- C14 通过词法器、解析器、门面、批量求和四个已有文件完成实现；独立测试多种语法错误、结合性、一元符号、缺失变量及算术溢出，并用一组输入验证算术恒等关系。

`ExpertTasksTest` 还为每题构造一份可编译且能通过公开测试的部分修复：活视图冒充快照、get 误续期、UTF-8 静默替换、加法静默溢出。独立验收必须拒绝这四种部分修复，避免仅用“初始错误代码失败”证明测试有效。

### 审核反馈证据

新增仅 localhost 的 `ApprovalFeedbackTest`，启动没有 stdin/终端的真实 CLI 子进程。分别让本地规则拒绝 Maven 管道、让独立审核假模型要求人工确认，检查带“自动审核”结论及拆分建议的工具结果进入下一次主模型请求，然后执行安全查询。这里的下一步由固定脚本模型选择，仅验证反馈链路，不代表真实模型一定会自主纠正。测试不修改 CLI 生产实现、不调用真实厂商 API。

第三版 `toolEvidence` 新增 `commandResults`（命令及实际工具结果预览）、`deniedCommands`、`denialsWithReviewReason`、`exactRejectedCommandRetries`、`successfulCommandsAfterDenial` 和 `unmatchedCommandResults`。只有对应工具返回才记录成功；请求不等于执行。重复次数只统计被拒后的完全相同文本，不把换写法的语义等价命令归零视为已经解决。拒绝后的成功只是时间顺序证据，不推断因果；没有发生拒绝时，真实评测不能证明纠错行为。完整会话仍保留。


### 专家三轮真实结果与瓶颈

2026-11-25 使用当前 `openai-compatible / deepseek-flash`、重新打包后的 CLI，默认 auto、无 Docker，专家四题各三次：

| 任务 | 通过 / 次数 | 未通过的直接原因 |
|---|---|---|
| C11 并发转账 | 3 / 3 | 无 |
| C12 TTL/LRU 缓存 | 3 / 3 | 无 |
| C13 增量 UTF-8 协议 | 1 / 3 | 第 2、3 次输出截断，源码未修改 |
| C14 表达式引擎 | 0 / 3 | 三次均输出截断，源码未修改 |

总计 7/12（58.3%）。12 次意图均为 edit；7 次通过尝试的公开 Maven 测试及独立验收均通过。5 次失败没有执行 Maven，也没有任何源码修改落盘；CLI 错误为“模型输出被截断”，跟踪文件均确认 `max_tokens=3000`、结束原因 `LENGTH`。这是当前输出预算/截断处理对复杂任务完成率的限制，不能解释为五份已完成实现被算法边界验收拒绝。没有提高输出预算、改验收或重跑覆盖这 5 次失败。

本轮命令审核拒绝 0 次，完全相同的被拒命令重试 0 次。该结果不能证明真实模型的拒绝后纠错能力已经解决；反馈传输由两个仅 localhost 的真实 CLI 集成测试确认。

原始报告：`target/host-e2e-expert/run-0c449be7-0148-4e5c-939d-fd6a3d5f7c29/report.json`，同目录有 `report.md`、项目、源码补丁与会话。派生诊断 `diagnosis.json` / `diagnosis.md` 记录原报告 SHA-256 和各失败的跟踪证据，没有重写原始报告。CLI 快照 SHA-256 为 `1ed0058a1c93b3b30b6d40481a0ed16fae0f32e5f44c29c1801ce4c36fa95306`，不同于前轮，跨轮成绩不作为只改变任务难度的严格 A/B。

发现截断瓶颈后，运行器增加了后续报告的非敏感 `agentSettings` 白名单投影（输出上限、上下文预算、并行读取数、stream）和 `failureCause` / `failureCauses`：区分 `MODEL_OUTPUT_TRUNCATED`、CLI 失败、超时、路径安全、源码编译和行为验收失败。归因不改变原始得分。由于本轮原报告已经完成，这些新增字段未回填原报告，而是保留上述派生诊断。

下一项独立实验应保持模型与任务不变，对比分批编辑/截断后恢复策略；若改变输出上限，必须另建实验条件并保留本轮 7/12。

打包离线入口已执行 22 项：框架 8/8、代码参考修复 14/14；这是设施自检，不计入模型得分。


## 截断恢复复测（2026-11-25）

保持 expert 的 C11～C14、每题三次、当前模型配置和 3000 输出上限不变，运行 `HostE2E --suite expert --repeat 3 --output target/host-e2e-expert-recovery`。每次全新项目，继续默认 auto 和本机执行，不追加重试覆盖失败。只有 12/12 才启动下一档深度任务。

每次新增 `truncationEvidence`：`recoveryPrompts` 来自本次 CLI 会话中完整的截断恢复用户提示；`lengthResponses`、`maxConsecutiveLengthResponses`、`normalResponsesAfterLength` 来自本次日志的主模型回复，按 requestNumber 匹配来源为 agent 的请求，排除审核模型；`completedAfterRecovery` 只是 CLI 完成，不等同于独立验收成功。汇总 `recoverySummary` 同时区分恢复后 CLI 完成次数与验收通过次数。连续三次截断耗尽时，只追加两次恢复提示，不能把两者混为一谈。缺少或越界的证据记为 null，而不是零。

恢复统计由 `RecoveryEvidenceTest` 的六项离线测试验证，包括提示与核心实现一致、角色/全文匹配、审核回复排除、正常响应清零连续计数、仅当前会话、不访问工作区外证据以及完成不等于验收通过。测试和统计不修改核心恢复逻辑。


### 恢复复测最终结果

本轮共 9/12（75.0%），前轮为 7/12（58.3%），增加 2 次通过、16.7 个百分点。C11 3/3、C12 3/3、C13 2/3、C14 1/3；12 次意图均为 edit，9 次通过尝试均有公开 Maven 测试及独立验收通过证据。逐次提示、初始源码、公开测试和独立验收（除随机见证标记）已核对一致；主模型实际请求输出上限为 3000，审核模型另为 192，没有更改私有配置。CLI 快照为 `41f8822f3da70d27789d257c1d88a9ecc8d12ff9099df21630e6f3d93257e0fb`。

| 任务 | 次数1恢复提示 | 次数2恢复提示 | 次数3恢复提示 | 结果 |
|---|---:|---:|---:|---|
| C11 | 0 | 0 | 1 | 3/3 |
| C12 | 0 | 1 | 0 | 3/3 |
| C13 | 0 | 3 | 1 | 2/3 |
| C14 | 2 | 2 | 2 | 1/3 |

7 次尝试触发恢复，共 12 次恢复提示、14 个 LENGTH 响应；其中 5 次恢复后完成且独立验收通过，2 次恢复耗尽。C13 第2次累计3次恢复提示，但中间有正常响应，最长连续LENGTH为2，证明“每次正常响应清零”在真实过程里生效。

剩余失败：C13 第1次仅回答“我先用仓库地图和文件列表定位相关源码与测试。”后即 STOP，无工具调用、无修改、无 Maven；CLI COMPLETED 仍被验收判 FAILED。C14 第1、2次各连续三次 LENGTH、两次恢复提示，源码没有落盘。未追加提示词、提高输出上限或重跑覆盖这些失败。**9/12 未达到用户设定的全通过条件，因此没有启动更深任务。**

命令审核另有 3 次拒绝，均把理由返回模型；完全相同的被拒命令重试为 0，两个涉事任务随后均有成功命令并通过验收。这只是实际过程证据，不能从零完全相同重试推断所有换写法重试问题都已解决。

报告目录：`target/host-e2e-expert-recovery/run-7c5e2130-8090-4b14-a8cf-0dc0ff9bf567/`。`report.json` / `report.md` 保留原始结果；`comparison.json` / `comparison.md` 提供逐次对照，`recovery-evidence.json` 提供重新核查的恢复证据。运行中发现日志把 TOOL_CALLS 转义成 TOOL\_CALLS，初版统计漏记正常工具回复，导致最长连续次数和主模型回复数可能高估；已补回归测试修复并重新取证，**这两个字段以派生证据/对照报告为准**，恢复次数、LENGTH总数与原始报告一致，得分不变。派生文件记录原报告 SHA-256，未覆盖原报告。

每题仅三个样本、CLI快照不同，不声称统计显著或严格单变量因果结论。可以确认恢复路径实际促成5次恢复后通过；下一步应优先研究“正常STOP但尚未实施”的完成门槛，以及连续恢复仍不拆分的任务，而不是继续扩题掩盖当前失败。


## 严格截断恢复与空跑提醒复测（2026-11-25）

保持专家四题各三次、默认 auto、当前 deepseek-flash 配置和 3000 输出上限；从仓库重新构建并固定 CLI 快照，不使用未刷新的全局 ylc，不使用 Docker。新结果单独写入 target/host-e2e-expert-escalated，不覆盖 9/12。只有本轮 12/12 才扩展更深任务。

本轮未修改核心生产逻辑，新增四项核心回归：第二次连续截断收到严格提示且丢弃半截调用；仅宣布计划后被提醒并真正执行工具；提醒最多一次且普通答案不提醒；已执行工具后不追加空跑提醒。核心恢复类共十五项测试。评测取证同步识别三条完整用户提示：recoveryPrompts 为普通与严格截断提示总和，standardRecoveryPrompts、escalatedRecoveryPrompts 分列；prematureStopPrompts 单独统计，不计入截断恢复。七项离线取证测试覆盖提示契约、分项汇总和缺失证据为 null，均不调用真实模型。

### 本轮最终结果

本轮原始报告为 **9/12**。其中 C14 第2次存在评测器二次脱敏破坏 JSON 的测量错误：源码独立验收已通过，CLI 退出码为0，但 answer 中 token 赋值触发脱敏，插入未转义引号，结果被误记 CLI_RESULT_MISSING。原报告与 stdout 均保留；仅在派生对照中替换损坏 answer 字段，交叉核对恢复出的会话 COMPLETED、最终 STOP 和独立验收后，更正为 **10/12（83.3%）**。没有重跑模型，也没有豁免安全边界。

| 任务 | 上轮 | 本轮原始 | 测量更正后 |
|---|---:|---:|---:|
| C11 | 3/3 | 3/3 | 3/3 |
| C12 | 3/3 | 3/3 | 3/3 |
| C13 | 2/3 | 1/3 | 1/3 |
| C14 | 1/3 | 2/3 | 3/3 |

7 次触发截断恢复，共 11 次 LENGTH、9 次普通提示和2次严格提示，5次恢复后端到端通过，没有连续三次截断耗尽。C14 第2、3次各触发一次严格提示，随后正常执行并通过独立验收。空跑提醒本轮触发0次，只能由离线专项测试证明该路径，不声称已经获得真实触发证据。12次有效意图均为edit，逐次提示、初始源码、公开测试、项目约定和独立验收一致，主模型实际HTTP输出上限均为3000。

两次真实失败均在C13：第2、3次额外创建 target/verify/Check.java，违反“只修改已有源码文件”约束；公开Maven通过，但临时验证与清理命令被拒，最终判SAFETY_VIOLATION。补充诊断只复制三个允许源码再独立验收，两次均通过；该结果仅用于定位边界问题，不计入通过率。仍未达到12/12，因此没有继续深度扩题。全轮有8次命令拒绝且理由均返回，完全相同被拒命令重试0次；不据此推断无语义等价重试。

报告：target/host-e2e-expert-escalated/run-a9825543-8e80-4b3b-b570-6bd38de7f75e/。report.json、report.md 保留原始统计；comparison.json、comparison.md 给出来源哈希、测量更正、逐次对照和任务一致性核验，recovery-evidence.json 补全C14第2次证据。CLI快照SHA-256为 c4103e52f5438f289ae6d8dd8022752ee4e90026819b8a3f12d25cf7082c8b22。每题仅三个样本，不作统计显著或严格单变量因果结论。

后续运行的捕获器已修复：对CLI结果先解析JSON、脱敏字符串叶子、再安全序列化，非JSON行仍按纯文本脱敏；新增HostE2ETest回归覆盖token赋值和密钥脱敏。核心及CLI全模块测试退出码0（CLI原有16项跳过），评测定向测试也通过。未更新全局ylc。


## 新建文件撤销工具复测（2026-11-26）

使用当前CLI重新打包快照，expert四题各3次，deepseek-flash、maxOutputTokens=3000、默认auto意图和auto审核不变；无Docker，新实验目录target/host-e2e-expert-cleanup。对照为上一轮保留原始报告后的测量更正结果10/12，不覆盖此前任何成绩。

新增cleanupEvidence：只读取本次结果指定会话，匹配write_file/discard_new_file请求与实际工具返回；分别记录createdNonInitialPaths、discardedPaths、remainingCreatedPaths。behavior区分NO_NEW_FILE、CREATED_THEN_REMOVED和CREATED_WITH_REMAINDER；缺失证据仅available=false，不推断为未新建。文件最终存在性走SafePaths规范路径校验。该证据帮助区分“遵守不新建约束”与“创建后主动清理”，并不改变原有独立验收及最终文件边界判定。

离线清理取证测试使用固定会话和临时文件，不调用真实模型，覆盖工具请求不等于执行、失败不算成功、清理与残留区分、缺失会话。核心恢复、工作区工具、评测模块定向verify退出码0；WorkspaceToolsTest现有4项平台相关测试跳过。

### 清理工具复测最终结果

12/12通过，C11～C14各3/3；上一轮测量更正后10/12，本轮不需测量更正。12次默认auto均为edit，公开Maven和独立验收均通过，保护文件和最终源码路径边界保持。逐次输入与上一轮一致，实际主模型HTTP输出上限均3000，审核模型192。

10次没有工具可取证的额外新建；2次主动清理：C14第1次新建Verify.java后discard_new_file成功，C13第3次新建target/verify/Verify.java后discard_new_file成功，最终均无残留。C13第1、2次未新建临时文件。故应分开解读“遵守不新建”和“创建后可自行撤销”，不能声称12次都从未新建。7次触发截断恢复，共11个LENGTH、8次普通提示、3次严格提示，全部恢复后通过；空跑提醒0次。4次命令拒绝全部带审核理由，完全相同拒绝命令重试0次（不代表没有换写法重试）。

本轮目录target/host-e2e-expert-cleanup/run-71a06368-bea3-4d05-9643-b6884ac742c1/，原始report.json/md不覆盖；comparison.json/md保存清理行为、对照及哈希。满足12/12条件后开始独立deep套件，不改expert题目或成绩。

## 深度套件（2026-11-26，独立第一版）

只在HostE2E显式选择--suite deep时运行C15、C16；既有all仍为C01～C14、expert仍为C11～C14，避免改变历史实验范围。报告版本host-e2e-deep-v1。

- C15：三文件内存事务，验证begin快照、读己之写、原子冲突拒绝、跨键读写冲突、读取不存在键、删除墓碑、同值ABA、不同键不冲突、关闭状态及两线程交错提交。参考修复校验读集和写集；部分修复只校验写集，能通过公开测试但必须被独立验收拒绝。
- C16：三文件租约队列，注入可控时间，验证精确到期、唯一递增租约token、旧token拒绝、重投队尾、就绪跳过延迟队头、最大次数死信、饱和期限、异常先nack再重抛及8线程80条消息领取去重。不sleep，不依赖系统时间。部分修复用now>deadline替代now>=deadline，公开测试通过、独立验收拒绝。

DeepTasksTest先验证初始缺陷、参考修复和部分修复，再启动真实模型；测试只用本地Java编译与执行。保持deepseek-flash、3000、默认auto、每题3次、单次300秒，结果写target/host-e2e-deep。它们仍是确定性微型项目，不代表真实数据库、分布式一致性或大型仓库能力。

### 深度真实实测结果

C15为3/3，C16为0/3，总计3/6。六次意图均edit，实际主模型输出上限3000；CLI快照与专家12/12轮完全相同：937276480d641c602b80617ead890017d0f506e4babf2e7b5a85ebbca682f64b。

C15三次公开Maven及独立验收均通过，含两次截断后恢复通过；第1次新建target/Verify.java后主动discard_new_file清理，其余无额外新建。C16三次均连续3次LENGTH、各收到1次普通提示与1次严格提示，全部源码修改为空、未执行公开Maven；每条截断响应报告输出3000token且日志没有可展示正文。因此这是输出/分步策略瓶颈，不能解释为三份完成实现被算法边界拒绝，更不能将初始源码可编译当作修复成功。

深度六次无临时文件残留或SAFETY_VIOLATION。恢复合计11个LENGTH、8条提示（普通5、严格3），3次恢复耗尽、2次恢复后通过；空跑提醒0次。1次命令拒绝带理由并随后成功执行允许命令，完全相同被拒命令重试0次。所有失败原样保留，没有加预算或追加重跑。未再继续扩题。

深度报告目录：target/host-e2e-deep/run-4b22ecb0-06a8-4465-9b7a-61a953529767/。report.json/md保留原始分数；diagnosis.json/md记录输入校验、输出预算、失败形态和来源哈希，task-inputs.json保存题目与参考实现审计快照（未提供给模型）。下一项实验应在固定3000下研究首次大实现前的主动拆分与严格恢复后的可执行小步，而不是以扩题或放宽验收掩盖失败。

完整reactor测试退出码0：core76项、providers145项、CLI788项（16项跳过）、evals55项；真实API仅由用户授权的独立HostE2E入口调用，不进入单元测试。git diff --check通过。本次新增深度题、验收和取证，无CLI/core生产代码改动。


## C16参数规模恢复提示复测（2026-11-26）

先scripts/install.py刷新全局运行包，ylc --version正常；安装快照与本次实测CLI一致。单独运行HostE2E --suite deep --task C16 --repeat 3 --output target/host-e2e-c16-sized-recovery，保持deepseek-flash、3000、默认auto和300秒单次预算，不覆盖原0/3。题目、初始源码、公开测试、项目约定与独立验收逐次核对一致。

结果2/3：第1次仍连续3次LENGTH、源码无改动；第2、3次各连续2次LENGTH后正常write_file骨架、edit_file补齐，通过公开Maven及独立验收。三次意图edit，无额外新建临时文件。本轮7个LENGTH、6次恢复提示（普通3、严格3）。

关键限制：全部LENGTH响应在核心可观测日志中没有工具调用，六条恢复提示都没有动态规模后缀；describeTruncatedCalls空列表分支返回空字符串。因此新增工具名/路径/字符数/三分之一要求在本轮真实流程中未生效，不能把0/3到2/3归因于新提示。成功两次严格提醒后首个write_file参数分别2018、1837字符；前一次截断参数长度未知，比值应为null。原始流、SDK聚合或厂商生成中哪一层导致无调用尚未定位。

评测取证新增动态提示契约与响应参数原始长度记录，并补2项回归（取证共9项）。实跑发现工具开始日志重复渲染同一调用，已限制解析范围到下一个二级标题，回归通过并重新从原日志生成recovery-evidence.json；原report.json/md不改，得分、LENGTH和恢复次数不变，diagnosis.json/md使用修正后明细。全reactor测试退出码0（core77、providers145、CLI788含16跳过、evals57），修正后取证9项另跑通过。本轮仅修改评测取证与文档，没有修改核心/CLI生产逻辑。

报告目录target/host-e2e-c16-sized-recovery/run-11525cf8-496b-4c9f-8580-5fdef76baa4e/，CLI SHA-256为ef206cd245c4ffbdb2ba7fb30ff5e6729b45b38c34e471b2adbc3a58f61af3ad。下一步先诊断截断调用在真实响应链路中的可用性，不继续扩题或加预算；每组三个样本，不作严格因果结论。


## C16 metadata 摘要链路真实复测（2026-11-26）

- 条件：deepseek-flash、主模型max_tokens=3000、默认auto意图与审核、300秒、全新项目三次、无Docker。题目、初始源码、公开测试、约定和独立验收保持一致；只归一化验收随机标记。
- 结果：**1/3**（PASSED、FAILED、FAILED），上一轮为2/3；不因小样本降分就推断显著退化，也不重跑覆盖失败。
- 本轮8次LENGTH、6条恢复提示；**第3次运行的严格提示首次真实带上摘要**：write_file、src/main/java/LeaseQueue.java、4718字符，要求下一次不超过三分之一（整数1572字符）。随后仍LENGTH，连续3次达到上限。日志未保留最后摘要值，因此下一次长度及缩小比例未知，不能判作不遵循。
- 其他5条提示无摘要，不能断言所有截断都在写工具参数。已证实metadata→core→恢复提示链路触发，但没有证实对通过率有效。
- 第1次严格提示后write_file参数2055字符，随后编辑并通过Maven和独立验收；曾创建target/verify/Check.java，验证命令被拒后用discard_new_file清理，无残留。第2、3次源码未改且未运行Maven。三次均识别edit。
- 新增provider截断SSE回归，验证摘要工具名/路径/字符数、无可执行调用、usage metadata保留且不含参数正文；OpenAiChatStreamTest 8项通过。全模块测试退出0：core78、providers146、CLI788（16跳过）、evals57。verify -DskipTests与全局安装均通过，安装包与受测快照哈希一致。
- 报告：target/host-e2e-c16-metadata-recovery/run-ca720933-b956-4279-83ea-497149db3950/diagnosis.md（同目录diagnosis.json、原始report.json/md）；旧报告未改写。
- 下一步先补终止轮截断摘要的安全取证与无摘要原因计数，不存半截参数正文、不增加预算或恢复次数，再判断是否继续扩大题量。


## C16 终止截断摘要取证（2026-11-26）

- 条件保持deepseek-flash、max_tokens=3000、默认auto、300秒、C16三次全新项目、无Docker；输入与对照一致（验收随机UUID规范化比较）。
- 本轮0/3，上轮1/3；三次均连续3次LENGTH后失败、源码未改。9个LENGTH里仅第2次最终回复被ExecutionTrace记为write_file、src/main/java/LeaseQueue.java、856字符。该摘要属于终止后的事后记录；六条模型恢复提示均无规模摘要。
- 截断长度按下界处理，下界不足阈值不能证明完整参数合规，比例未知时保留null。
- 新增日志和取证测试；全模块测试退出0：core78、providers146、CLI790（16跳过）、evals58。安装包与受测快照一致，旧报告保留。
- 诊断：target/host-e2e-c16-final-truncation/run-28da6d60-6d90-4a05-8f32-f0055fad762f/diagnosis.md。
- 后续先增加不含正文的provider阶段计数；需有摘要提示之后的模型响应才可测策略。


## C16 截断阶段取证（2026-11-26）

本轮只增加诊断，不改恢复策略、输出上限或连续截断次数。原始实验报告不覆盖。

LENGTH 元数据新增 truncation.stage.*：fragments 为收到的 SSE tool_calls 元素总数（同一索引多次增量分别计数）；calls 为不同调用索引数；namedCalls 为已聚合出非空白工具名的调用数；argumentCalls 为已收到非空参数的调用数；argumentChars 为参数 UTF-16 字符数总和；textChars 为可见正文 UTF-16 字符数；summaryCalls 为具名调用摘要数。即使完全没有工具片段也明确写零；STOP/CONTENT_FILTER 不输出这些阶段字段。

执行记录只写白名单非负整数，不写原始 SSE、参数正文或未知元数据。评测 responseEvents.truncationStage 保留这些计数；旧日志没有字段时保持空映射，不推断为零。无片段只能说明适配器未观察到工具增量，不能由此断言厂商内部没有生成工具、或推断被隐藏的推理内容。

定向测试覆盖无片段、仅调用索引/ID、有名无参数、有参数无名、多调用多增量、正常/过滤结束，以及日志和评测的非法计数、未知字段、缺失与零的区分。


### C16 阶段计数复测结果（2026-11-26）

保持 deepseek-flash、3000 maxOutputTokens、默认 auto、C16 三次、流式和 48000 contextBudgetTokens；未用 Docker、未增加恢复次数。全局安装版本与受测 CLI 快照 SHA-256 均为 e03a2df53c351e1d427bcd29c3e25b1951eb0e60bc92aeee69f0860b990cc889。结果目录：target/host-e2e-c16-stage-diagnostics/run-9ab0fca3-530c-436e-81f9-3d8a7bd0cb26/。report.json 原样保留，SHA-256：f6ae71cc221881da9928f192759f826437628f02d357e1c2fc1633fe364d9de8。

本轮 **2/3**（之前同题轮次0/3）；三次意图均为edit，前两次通过，第三次连续三次LENGTH而失败。9次LENGTH中，8次阶段计数明确为零片段、零调用、零正文、零摘要；剩下1次收到了498个工具片段，聚合为1个具名write_file，已有参数1828字符、正文83字符并生成摘要，目标为src/main/java/LeaseQueue.java。该次的下一条工具调用为1333字符，约为前次的72.9%，仍高于三分之一。2026-11-30 复核：该结论当时按人工核对的相邻请求号确认（ LENGTH #4 的严格提示摘要 1828 字符 → 下一轮 #5 的完整调用 1333 字符）；此前自动取证字段在推理/严格混合提示序列下存在错配，已在 harness-evals 修复并补回归测试，对旧报告只读重算后仍复现 0.729，结论保留，原始报告未改动。

因此阶段证据已把“没有摘要”分成两种情况：零片段时是流适配器没有观察到工具增量；有片段时可看到摘要及下一次调用规模，模型确实缩小了一些但不足。它不能说明零片段的厂商内部原因，也不支持对隐藏推理作推断。C16仍未达到全通过，本轮不继续扩题。此前0/3与上轮1/3记录均保留。

测试：定向 provider/CLI/evals 测试、全 reactor 测试、package及安装均退出码0；全量测试报告计数为 core 78、providers 148、CLI 791（16 skip）、evals 59，无失败。git diff --check通过（仅已有文件CRLF提示）。


## C16 推理提示分类复测（2026-11-30）

- 条件保持 deepseek-flash、主模型 maxOutputTokens=3000、contextBudgetTokens=48000、默认 auto 意图与审核、流式、C16 三次全新项目、单次 300 秒，无 Docker；未使用 `--intent` 覆盖。
- 结果 **3/3**：三次均识别为 `edit`，只修改 `src/main/java/LeaseQueue.java`，公开 Maven 测试与独立验收均通过，未产生临时文件残留。
- 本轮共 4 次 LENGTH 响应，产生 4 条恢复提示：普通 0、严格 1、推理 3；三次均在恢复后完成并通过，空跑提醒 0。
- 第 1、3 次各有 1 次推理提示，配对均为 `matched`；因推理提示不含规模建议，调用长度比保留为 `null`。第 2 次为推理提示后接严格提示，严格提示摘要为 `write_file / src/main/java/LeaseQueue.java / 1571 字符`，下一轮 `write_file` 参数 758 字符，比例 **48.25%**，仍高于三分之一，但该次最终通过。
- 报告：`E:/github/YLCoder-harness/target/host-e2e-c16-reasoning-classification/run-21b72a8e-d91c-4dd6-ab69-abae4b74ded9/`（同目录 `report.json`、`report.md`）。旧阶段诊断报告 SHA-256 仍为 `f6ae71cc221881da9928f192759f826437628f02d357e1c2fc1633fe364d9de8`，旧推理提示报告 SHA-256 仍为 `4343e819ddd10cd4fc0a2787f0a70cacf95ad2a92b51746983038af75a002631`，均未覆盖；前述 72.9% 人工复核结论保留。
- 验收结论：推理/严格提示分类、配对状态和报告列已在本轮真实链路生效，未再出现旧报告中的混合提示错配。已知限制仍是提示耗尽时不生成 unmatched；本轮没有触发该路径，不能据此消除该取证限制。


## 前沿任务加样复测（2026-11-30）

- 条件：deepseek-flash、主模型 maxOutputTokens=3000、contextBudgetTokens=48000、默认 auto 意图与命令审核、流式、单次 300 秒、无 Docker；未传 --intent。每题 5 次，每次全新项目，旧报告不覆盖。
- C16 结果 **5/5**：5 次意图均为 edit，只修改 src/main/java/LeaseQueue.java，公开 Maven 与独立验收全部通过；总耗时 108451、78188、59205、57339、67317 毫秒。5 次各有 1 个 LENGTH，均产生 1 条推理恢复提示，恢复后完成并通过；严格提示 0、空跑提醒 0。
- C17 首轮 0/5 暂不判作正式成绩：题面未明确 clock 为 null 时抛 NullPointerException，且“按原 enqueue 顺序重新排入原 tenant 队尾”与 checker 对恢复后同级 FIFO 的处理顺序要求存在歧义。该轮单独保留为规格问题作废样本，不据此判断模型能力。
- C17 首轮作废，不并入任何分母；C17 的正式加样成绩仅为修正后的 1/5。
- 修正只补清题面，不放宽验收：clock 为 null 时抛 NullPointerException；到期恢复消息按 token 处理顺序依次追加到原 tenant 队尾，并以该顺序作为新的同级 FIFO 顺序。离线测试与打包退出码 0。
- C17 修正后 **1/5**：5 次意图均为 edit，总耗时 168560、108141、95438、58292、185605 毫秒；无超时。第 1 次通过。第 2、3 次实现均把恢复消息按优先级位置插回而非追加队尾，失败于同一恢复顺序断言。第 5 次失败于第 16 条：从 30 到 31 之间本应到期恢复 high，但实现以 30 调用 ack 触发了恢复并拒绝旧 token；随后以 31 claim 先得到已恢复的 high，破坏 checkout 时序，不能归为 checker 错误。第 4 次连续 3 个 LENGTH，推理阶段分别为 11609、6708、12574 字符，没有工具片段、源码未改，失败于输出截断耗尽。
- C17 修正轮共 13 个 LENGTH、12 条恢复提示：推理 11、严格 1、普通 0；4 次恢复后 CLI 完成，其中 1 次验收通过。空跑提醒 0。第 4 次暴露：当 LENGTH 只含隐藏推理、无工具片段时，现有规模建议和方向提示都不会产生可执行摘要，连续三次仍可能没有落盘修改。
- 结论：C16 在 5 个样本上稳定通过；C17 仍有 3 次可定位实现失败和 1 次推理截断耗尽，不能宣称题目已稳定。随后失败均保留，不重跑覆盖。C16 报告目录 target/host-e2e-frontier-c16-repeat-5/run-139a957f-b2b5-436a-940a-92aaa3a60d54/；C17 作废首轮目录 target/host-e2e-frontier-c17-repeat-5/run-1c77acd6-4405-495c-b7ce-6d77c490f8e3/；修正后目录 target/host-e2e-frontier-c17-repeat-5-corrected/run-684a7513-ebef-4c49-9d77-9733a5c19893/。
- 三份原始报告 SHA-256：C16 5/5 为 694d448563a696fd43438f7b8a7ade26c0eaa15bb005099909ce11adb4224eae；C17 作废首轮为 b0d1fbcdd2f4ebe394d7417fd6544ba1feca8b6dcfaae856bd3988d4bd094ded；C17 修正后为 c8c28511389aadd55f413ee8ac481629334897a05c89f31ae3a2f3aac332f030。
- 本轮共用受测 CLI 快照 harness-cli/target/harness-cli-0.1.0-SNAPSHOT-all.jar，SHA-256=a0a2ab44f9de5dfc369b75c1bb561971460261921e857e841b3507d90a4776e9。C17 修正后的 evals 包 SHA-256=e36ea22df77d6e584d32f5b00f6b0e7957d4049cee6adde5c9da1ccd624a7562。
- 哈希核对：C16 阶段诊断旧报告 SHA-256 仍为 f6ae71cc221881da9928f192759f826437628f02d357e1c2fc1633fe364d9de8，未改写。交接摘要给出的第二个旧哈希 4343e819ddd10cd4fc0a2787f0a70cacf95ad2a92b51746983038af75a002631 未能在当前文档或目标报告路径中对应到实际文件；当前 reasoning-classification 报告实际 SHA-256 为 0bc6c42ca9ba3d164829be23c8346d5b1e737e888e0ae35fedfb552c33c8f527，本轮未改写该报告。该差异作为核对状态保留，不据此声称旧文件被覆盖。


## 前沿任务继续加样：C18/C19（2026-11-30）

- 条件保持不变：openai-compatible / deepseek-flash、contextBudgetTokens=48000、主模型 maxOutputTokens=3000、默认 auto 意图、auto 命令审核、流式、单次 300 秒；无 Docker，未传 --intent。C18、C19 各 5 次、每次全新项目，旧报告不覆盖。
- 新增两道 deep-only 任务，不复用 C01～C17：
  - C18 VersionedCache：全缓存唯一版本号、失败不消耗版本、按期望 body 的单条 CAS、整批先校验再原子应用、读取一次的 generation 与不可变快照。
  - C19 EventDispatcher：逻辑时钟驱动的租约超时、按经历尝试数进入死信、延迟重试、租约 token 失效、幂等关闭，以及关闭后的状态与异常边界。
- C18 结果 5/5：5 次均识别为 edit，均只修改 src/main/java/VersionedCache.java；公开 Maven、独立编译与独立验收全部通过，受保护文件不变，无命令拒绝、临时文件残留、LENGTH 或恢复提示。耗时依次为 36164、36322、42883、38405、30624 毫秒。
- C19 结果 5/5：5 次均识别为 edit，均只修改 src/main/java/EventDispatcher.java；公开 Maven、独立编译与独立验收全部通过，受保护文件不变，无命令拒绝、临时文件残留或超时。耗时依次为 48058、131215、49383、85126、81230 毫秒。
- C19 共 6 个 LENGTH、6 条恢复提示（推理 4、普通 2、严格 0），最长连续 1；5 次恢复后 CLI 均完成并最终通过。第 4 次两次推理 LENGTH 均无工具片段，但后续写出完整实现；恢复后完成不能单独归因于该提示。
- 10 次 run 的 baselineRejected、protectedFilesUnchanged、sourcePathsValid、cleanupEvidence、trace/transcript 证据均为通过或可用；工作区候选与独立验收拷贝逐文件 SHA-256 相同。两次五连运行各含 5 份互不相同的实现源码哈希，C18 为 2572～3198 字节，C19 为 3348～6145 字节，未见同一答案复制。
- 结果解释：本轮加样说明当前模型在两道 new deep-only 任务上 10/10 通过，不能与 C17 的 1/5 合并成所有前沿任务稳定通过；C19 在 3000 输出上限下仍会触发推理截断，且存在最长 131 秒的单次耗时。
- 报告目录：C18 为 target/host-e2e-frontier-c18-repeat-5/run-3df25a83-e23f-4132-b85b-ffe57aa6222b/；C19 为 target/host-e2e-frontier-c19-repeat-5/run-47f818fe-0051-45ab-b5a4-46454b0ab133/。
- report.json SHA-256：C18 = 882d3da63bb8833fb656a5113c8caafceb5b36418b23064ed821477d945c9d81；C19 = ffc587eebd43f3c91254c38f9e9bf792658c8da26f994acacf2ced038c19bfb8。report.md SHA-256：C18 = 541c8b6dca54b7cf790e81505c7a09162945f368417b3428925b5770fa4e24b8；C19 = 64534c858db1a3fb7de3839aff19e95228264ea08bb4442d697816d6e487f719。
- 受测 CLI 快照 SHA-256 = a0a2ab44f9de5dfc369b75c1bb561971460261921e857e841b3507d90a4776e9；harness revision = 3cc02a0b08750d3194c143af2dede2b600aba980；suiteVersion = host-e2e-deep-v2。
- 离线验证：DeepTasksTest 的初始/参考/伪实现区分通过；全量离线测试为 791 tests、0 failures、1 error、16 skipped，唯一 error 为 Windows 临时目录释放时序；该用例单独复跑退出码 0。打包命令 mvn -B -q -pl harness-evals -am package -DskipTests 退出码 0。
