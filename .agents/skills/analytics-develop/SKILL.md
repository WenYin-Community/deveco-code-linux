---
name: analytics-develop
description: 在 DevEco Code 仓库中新增或修改打点（telemetry / analytics）事件、事件字段、采集口径、上报通道或校验器时使用。凡涉及 packages/opencode/src/plugin/analytics（classic 流）与 src/plugin/analytics-magpie（magpie 流）的事件定义、字段命名、采样与聚合窗口、隐私与同意、请求头与请求体、schema 版本、上传失败重试，或需要"给某个功能加一条打点"时，必须先加载本 skill。不适用于纯下游数据分析页面与看板开发。
---

# analytics-develop

本 skill 随仓库分发：固定放在 `.agents/skills/analytics-develop/`（项目级互操作路径，clone 即可用，不打进二进制分发给终端用户）。不要再复制到 `.deveco/skills/`，避免两份内容漂移。知识自包含在 `references/` 内，正文与引用页都不指向个人笔记目录。

给 DevEco Code 加打点的固定流程。核心不是"怎么写代码"，而是**先把数据契约钉死，再写代码**——历史上绝大多数返工都发生在契约之前。

## 何时使用 / 不适用

用：新增事件、给既有事件加字段、改采集口径（指标、桶、窗口）、改上报协议或重试、改校验器、修"数据丢了/数是 0/桶不对"。
不用：只改下游看板 SQL、只写分析报告。

两套流的规则不同，**不可互抄**：

| | classic | magpie |
| --- | --- | --- |
| 代码 | `packages/opencode/src/plugin/analytics` | `packages/opencode/src/plugin/analytics-magpie` |
| 事件载体 | `types.ts` 的 `AiSessionEvent` 等，按 `action` 分事件 | `types.ts` 的 `AnalyticsEvent` |
| 校验 | `storage.ts` 的 `hasExactKeys` + 条件键 | `storage.ts` 的 `hasKeys(required, optional)` |
| 版本常量 | `ANALYTICS_SCHEMA_VERSION = 13`（`analytics/storage.ts:53`） | `analyticsSchemaVersion: 2`（`analytics-magpie/types.ts:83`）、`MAGPIE_ANALYTICS_STORAGE_SCHEMA_VERSION = 2`（`analytics-magpie/storage.ts:25`） |
| 登录态 | 标准事件支持未登录采集（仅看隐私开关）；D2A 仍有账号门禁 | 按账号与工具改进计划授权 |

## 总流程

```mermaid
flowchart TD
  P0[阶段 0 复用判定<br/>读现有事件、AGENTS.md 与 references] --> P1[阶段 1 需求澄清<br/>一次性问全]
  P1 --> P2{阶段 2 数据契约<br/>jsonc 示例 + 字段表}
  P2 -- 用户逐字段确认 --> P3[阶段 3 方案设计<br/>plan.md + 五件套落点]
  P2 -- 未确认 --> P1
  P3 --> P4[阶段 4 测试用例先行<br/>通用 8 项 + 场景 4 项]
  P4 --> P5[阶段 5 TDD 实现<br/>五处同步]
  P5 --> P6{阶段 6 验证与审核}
  P6 -- 有问题 --> P5
  P6 -- 三段全绿 --> DONE[归档 plan.md + 产出 wire sample + 待授权提交]
```

每个阶段都有硬产出物；**没有产出物不得进入下一阶段**。

## 阶段 0：复用判定

先回答三个问题，写进 plan.md 第一节：

1. **能不能不新增事件？** 既有事件加可选字段通常比新事件便宜：新事件要过 action 映射、下游建表、看板。
2. **走哪套流？** 见上表；默认 classic 的会话级事件。
3. **数据回答什么决策？** 答不上来就说明这条打点不该做。

必读（全部在仓库内，本 skill 不依赖任何个人笔记）：
- `packages/opencode/src/plugin/analytics/AGENTS.md` — 字段规则、事件解剖表、新字段 checklist
- `references/pipeline.md` — 事件从生成到上报的链路导览与文件职责
- `references/failure-modes.md` — 真实事故与代码防线的症状、真因和检查动作，先扫一遍再设计

## 阶段 1：需求澄清

**一次性问全，不要逐条挤牙膏。** 必须问到下列 8 项，答"不知道"的项要给出建议默认值：

| # | 问题 | 为什么要问 |
| --- | --- | --- |
| 1 | 数据回答什么决策？ | 决定粒度，避免"先采着" |
| 2 | 指标口径与单位？ | 计数还是耗时、bytes vs MB、整数或浮点、保留几位 |
| 3 | 维度/分桶？ | 按项目、会话、工具类别；分桶是易反复项，必须用户拍板 |
| 4 | 采样与聚合窗口？ | 首点即发还是攒满；窗口按成功点还是墙钟；超时/退出尾报 |
| 5 | 平台覆盖？ | mac / win，不支持的平台要显式"不采样"而不是采 0 |
| 6 | 隐私与同意边界？ | 是否含路径、包名、硬件信息；受哪个开关控制 |
| 7 | 未登录是否采集？ | classic 标准事件只看隐私开关；D2A 仍要求账号，Magpie 还需 Improvement 授权 |
| 8 | 兼容与可接受的数据丢失？ | 旧队列是否必须可读、能否 bump schema（默认不能） |

澄清结束输出一页 `requirement.md`（进 plan.md 附录即可），**列出“用户明确否掉”的选项与理由**，避免后续轮次反复重提同一方案。

## 阶段 2：数据契约（硬门禁）

产出 `<EventName>-data-format.md`（放 worktree 根，与 plan.md 同级；不提交，归档位置由团队约定），结构照 `references/field-contract-template.md`，填好的真实样本见 `references/example-event.md`：

1. 一段话说清采什么、怎么归桶、什么节奏上报；
2. **jsonc 示例**：一条完整事件，逐键行尾中文注释。既有事件优先使用真实抓包值；全新事件在实现前可使用**明确标注的合成契约值**，不得冒充实测，阶段 6 必须用真实抓包替换；
3. **字段表**：键名 / 类型 / 单位 / 必选或可选 / 缺键语义；
4. **上报侧**：请求行、请求头、body 数组及元素外壳（`{action, detail, timestamp}`）、云端返回的业务码样例；
5. **键序**：按发射顺序列一遍；校验器只锁键集，键序由发射点的完整对象断言与队列往返测试锁定。

确认清单（用户逐条点头才进阶段 3）：

- [ ] 事件名/`action` 字符串（拼写、大小写、是否复用既有 action）
- [ ] 每个键的名字：跨平台中性、不与既有同名字段含义冲突（`timestamp`/`sourceType`/`sessionid` 已有平台含义）
- [ ] 单位与精度（bytes / ms / 百分比；int 还是 float）
- [ ] 哪些必选、哪些可选；**缺键语义逐字段定义**（Provider 未上报只是其中一种），缺键不等于 0
- [ ] 键序
- [ ] 隐私：classic body 不含本机完整路径、提示词、回答、代码内容、硬件指纹、token；Magpie 的 `query/answer` 等明细只按独立 Improvement 契约采集，并完成账号门禁、路径脱敏与失败上下文裁剪

请求侧模板见 `references/upload-protocol.md`，字段模板见 `references/field-contract-template.md`。

## 阶段 3：方案设计

在 worktree 根写 `plan.md`（背景 / 问题与待决 / 方案 / 验收），然后落“五件套”。两条流都有**类型、发射点、存储/校验、测试、文档样例**五类落点，但具体规则不可互抄：

| # | 落点 | classic | Magpie |
| --- | --- | --- | --- |
| 1 | `types.ts` 接口 | 新事件继承 `AnalyticsEnvironmentFields`；可选字段带 `?` | 使用自己的 `AnalyticsEvent`，维护 schema、stream 与路径脱敏元数据 |
| 2 | 发射点 | env 用 `createEnvironmentFields(version())` | 按现有采集器使用 `Runtime.getAnalyticsSource()`、注入的 OS 依赖和独立脱敏阶段，不套 classic 工厂 |
| 3 | `storage.ts` 与校验 | `hasExactKeys` + `Object.hasOwn`；迁移先于校验 | `hasKeys(required, optional)`；读盘只校验 envelope，上传前再校验完整 payload |
| 4 | 测试 | 精确键集、旧形状、`preparePendingBatch` 与实际上传外壳 | 除队列往返外，必须继续验证当前 payload、脱敏/转换、实际请求与 ack |
| 5 | 数据格式文档与 wire sample | 入队对象与实际上传转换都要写清 | 明确 `query/answer`、路径 HMAC、裁剪规则与实际上传形状 |

若字段需要跨次累加，另有一个条件落点：对应流的 `collector.ts` 增量语义必须“缺键跳过而非减扣”；它是额外落点，不替代上述测试或样例。

设计里还必须写：

- **时序图**：谁在什么时机采、采多久、失败如何降级（`sequenceDiagram`）；
- **代价预算**：采样开销（命令耗时、输出上限、并发实例数）、上报体积；
- **平台差异**：同一指标的 mac / win 实现分叉在哪，不支持时按契约缺键或使用明确的 `null`，不得默认填 0；
- **失败语义**：读表失败整点丢弃 vs 部分缺失逐项剔除，二选一并说明理由。

## 阶段 4：测试用例先行

先写用例表（用例 / 输入 / 期望），覆盖 `references/test-checklist.md` 的 8 项通用测试；只有采样、窗口或跨次聚合事件才追加 4 项场景测试。其中最容易漏的：

- 精确键集：多一个键必须被拒（这是防"validator 漏改"的唯一护栏）；
- 可选字段缺键 ≠ 0（禁止补 0 把"未采集"伪装成"实测 0"）；
- 旧形状可读且可上传（全新事件 N/A；Magpie 不能只测到取出队列）；
- 业务失败 vs HTTP 失败要分开断言。

用例先红后绿；测试文件命名与既有对齐（`*.test.ts`），从**包目录**跑：

```sh
cd packages/opencode && bun test --isolate --timeout 60000 test/plugin/analytics
```

## 阶段 5：TDD 实现

顺序固定：校验器与测试 → 类型 → 发射点 → 采集/聚合 → dump。

编码约束（继承仓库 AGENTS.md，另加打点专属）：

- 不因加字段 bump `ANALYTICS_SCHEMA_VERSION` / `MAGPIE_ANALYTICS_STORAGE_SCHEMA_VERSION`；确需 bump 时按红线明确审批数据丢失；
- 不用 `any`；不写多余 `else`；单次使用不抽helper；
- 时间跨度用单调钟（`process.uptime()`），不用可回拨的 `Date.now()`；
- 子进程/外部依赖失败要"整点丢弃"或"逐项剔除"，不能产出半真半假的点；
- 每个"看似恒真"的断言都要检查是不是 `toBe(true)` 写成了恒真（历史上真发生过）。

## 阶段 6：验证与审核（三段，缺一不可）

**① 自动验证**

```sh
cd packages/opencode && bun run typecheck
cd packages/opencode && bun test --isolate --timeout 60000 test/plugin/analytics
cd packages/opencode && bunx oxlint src/plugin/analytics src/plugin/analytics-magpie
# 改到 packages/core 时补：cd packages/core && bun run typecheck && bun test
```

并行多 agent 时出现的零散失败要**串行复跑**确认（机器负载会造成假失败）。

**② 对抗式审核**：至少两名异构审阅 agent，提示词用 `references/review-playbook.md` 的模板。审阅结论必须给"证据 + 复现方式"，可疑结论由主审者亲自证伪；未经复现的推测不得写成已确认缺陷，引用的文件与事件必须存在于当前基线。

**③ 真机抓包**：`DEVECO_ANALYTICS_DUMP=1` 打开事件落盘（`<data>/analytics/dump/events-YYYY-MM-DD.jsonl`），跑覆盖本次事件的真实场景。dump 首行可能是 `_meta`，后续按 `phase` 区分 `enqueue`、`enqueue-rejected`、`drop-on-read`、`upload`：按 `phase="enqueue" + action + queueId` 核对发射次数，按 `phase="upload"` 核对实际 payload，不能直接数文件行数。只有采样/资源事件才需要与 ps、活动监视器或任务管理器对账。若阶段 2 使用了合成契约值，这里必须用真实抓包替换后再收尾。

收尾：`plan.md` 与 `<EventName>-data-format.md` 归档到团队约定的位置（不提交到本仓库）；准备 wire sample（脱敏后的真实请求/响应）供 PR 说明，并确认文档中的合成值均已替换；提交前**必须问用户**。

## 红线（摘要）

详见 `references/red-lines.md`。最常踩的四条：

1. 不因加字段 bump schema 版本——存储版本不符会丢弃 pending 队列；确需 bump 必须显式说明数据丢失。
2. 五处同步——interface / 发射点 / 校验器 / 测试 / 样例，缺一处就静默丢数据。
3. 缺键不得补 0；可选字段的"没有"和"是 0"必须能区分。
4. HTTP 200 不代表成功——必须读 `code` / `errorCode` 业务码。

## 常见失败模式

| 症状 | 真因 | 检查动作 |
| --- | --- | --- |
| classic 事件在本地有、云端没有 | 校验器键集没跟上，`preparePendingBatch` 直接丢 | 单测走真实读队列路径，而不是只测 `getPendingEvents` |
| 可选字段把“未采集”变成 0 | 迁移或聚合时给缺键补默认值 | 分别测缺键、实测 0、全量缓存命中 |
| 工具次数约翻倍 | 同一完成钩子在不同分支重复记录 | 每个真实动作断言精确调用次数与完整参数 |
| 一条坏事件堵死 Magpie 整批 | 完整 payload 转换抛错，下一轮仍取同一批 | 信封级读盘 + `exclude` 跳过本轮不可读项，且不得 ack |
| 提交后老版本用户丢数据 | 新形状没教校验器兼容旧形状，或迁移晚于校验 | 用旧 JSON 文件走真实读路径；Magpie 继续验证 payload、POST 与 ack |
