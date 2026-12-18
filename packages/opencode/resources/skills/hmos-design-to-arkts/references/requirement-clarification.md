# 需求澄清文档

本文件定义需求澄清文档（`requirement-clarification.json`）的结构、字段说明和填充规则。

预检完成后，必须生成需求澄清文档。该文档由阶段 1 在创建运行目录时写入 `requirement-clarification.json`（Full 写入 `.deveco/design-to-arkts/runs/{runId}/`，Fast 写入 `.deveco/design-to-arkts-fast/runs/{runId}/`），是后续阶段的需求输入源。阶段 1 是该文件的唯一创建者；后续阶段只能更新本文档表格中分配给自己的字段，不得新建、整体覆盖或在文件缺失时临时补造，也不得覆盖预检阶段已经确定的用户选择和其它阶段已补全的字段。任何后续阶段发现文件缺失或损坏时，必须以 blocked 结束当前阶段，不得重建该文件。

## 目录

- [JSON 模板](#json-模板)
- [字段说明](#字段说明)
- [后续阶段使用规则](#后续阶段使用规则)

## JSON 模板

```json
{
  "preCheckCompleted": false,
  "clarificationTimestamp": "",
  "deviceScope": {
    "targets": ["bar", "foldable-bifold", "foldable-trifold", "foldable-widefold", "tablet"],
    "scopeSource": "default",
    "baselineForm": "bar.portrait",
    "adaptationMode": "auto",
    "requestedScenes": [],
    "windowStates": [],
    "sourceRefs": [],
    "overrideReason": "",
    "clarificationStatus": "not-needed",
    "dependencyPreflight": {
      "status": "not-checked",
      "coreSource": "none",
      "roots": [],
      "coreMissing": [],
      "conditionalMissing": [],
      "versions": {},
      "versionsUnread": []
    }
  },
  "designSource": "pixso | figma | mastergo | lanhu | others-html | others-visual",
  "acquisitionMethod": "pixso-link | selected-design-node | developer-provided | figma-link | mastergo-link | mastergo-selection | mastergo-d2c | lanhu-link | html-upload | screenshot-upload",
  "targetPage": {
    "pageId": "",
    "pageName": "",
    "nodeId": "",
    "nodeName": "",
    "expectedRuntimeRoute": ""
  },
  "projectRootPath": "",
  "targetModule": "",
  "functionalDescription": {
    "layoutDescription": "",
    "featureDescription": "",
    "inferredFromDesign": false
  },
  "hdsUsagePreference": "use-hds | do-not-use-hds | workflow-decides",
  "systemUiPreference": {
    "drawStatusBar": false,
    "drawGestureBar": false,
    "immersiveRequired": false,
    "userOverrides": {}
  },
  "startupPagePolicy": {
    "userOverride": "replace | preserve | null"
  },
  "dataSource": {
    "userOverride": "real-api | null"
  },
  "visualCalibration": {
    "enabled": true,
    "maxRounds": 5
  },
  "dslCompleteness": {
    "hasOccurrence": null,
    "hasFull": null,
    "occurrencePath": "",
    "fullPath": ""
  },
  "assetProvisionMode": "developer-provided | pixso-mcp-export | anchor-local-assets | html-bundled",
  "assetRootPath": "",
  "assetMappingTablePath": ""
}
```

模板里 `preCheckCompleted` 是 `false`：文件创建时预检还没结束，`deviceScope` 也还没写入。阶段 1 的步骤是「创建文件 → 用 `scripts/device-scope.mjs` 写入 `deviceScope` 并结算依赖 → 把 `preCheckCompleted` 置为 `true`」。依赖未决时 `clarificationStatus` 保持 `pending`，此时不得把 `preCheckCompleted` 置为 `true`；脚本在已有 `deviceScope` 且其状态不是 `pending` 时拒绝再次改写。模板不含 `deviceScope`：该对象只由脚本写入，禁止手写。

## 字段说明

### 预检收集项

预检阶段必须从用户输入中获取或向用户澄清后填写。

| 字段 | 类型 | 说明 |
|---|---|---|
| `designSource` | string | 设计平台，只允许 `pixso`、`figma`、`mastergo`、`lanhu`、`others-html` 或 `others-visual`。开发者提供 Pixso DSL 仍属于 `pixso`；蓝湖链接属于 `lanhu`；用户给出 HTML 设计源路径属于 `others-html`；用户给出整页截图图片属于 `others-visual` |
| `acquisitionMethod` | string | `pixso` 可用 `pixso-link`、`selected-design-node`、`developer-provided`；`figma` 当前只允许 `figma-link`；`mastergo` 可用 `mastergo-link`、`mastergo-selection`、`mastergo-d2c`；`lanhu` 固定为 `lanhu-link`；`others-html` 固定为 `html-upload`；`others-visual` 固定为 `screenshot-upload` |
| `targetPage` | object | 目标页面信息 |
| `targetPage.pageName` | string | 目标页面名称，用户指定或由当前来源工具读取 |
| `targetPage.nodeName` | string | 目标节点名称，用户指定时可填 |
| `targetPage.pageId` | string | 阶段 1 读取设计源后补全；Figma 没有独立 page id 时可留空并记录 file key |
| `targetPage.nodeId` | string | 阶段 1 读取来源的真实节点 ID 后补全（Pixso guid、Figma `node-id`或 MasterGo nodeId） |
| `targetPage.expectedRuntimeRoute` | string | 阶段 1 确定路由后补全 |
| `projectRootPath` | string | ArkTS 工程根目录。用户输入已包含则采用；当前工作目录是 ArkTS 工程则直接采用；否则预检提问 |
| `functionalDescription` | object | 功能描述 |
| `functionalDescription.layoutDescription` | string | 页面布局描述：页面结构、区域划分等 |
| `functionalDescription.featureDescription` | string | 功能描述：交互、页面跳转、动效等 |
| `functionalDescription.inferredFromDesign` | boolean | `true` 表示用户选择"基于设计稿自行推断"，此时 `layoutDescription` 和 `featureDescription` 留空，由阶段 1 读取 DSL 后补全；`false` 表示用户选择"用户补充功能描述"，此时 `layoutDescription` 和 `featureDescription` 由用户提供的文本填入，阶段 1 不再覆盖 |

### 多设备范围（设备范围）

| 字段 | 类型 | 说明 |
|---|---|---|
| `deviceScope` | object | 新 run 必填的完整设备范围对象；字段、枚举、默认五类、用户覆盖、disabled 覆盖和启用真值表统一见 [多设备适配契约](multidevice-adaptation.md) 与 [机器 schema](adaptation-matrix.schema.json#/$defs/deviceScope)。不得另写 tier、断点或结构规则 |
| `deviceScope.dependencyChoice` | string | `manual` / `agent` / `skip`，记录用户对技能问题的选择 |
| `deviceScope.question` | string | 仅依赖待决时记录本次唯一的技能问题（冻结模板全文）；没有问题时省略 |

**默认覆盖直板机、双折叠、三折叠、阔折叠与平板**：用户没有提出设备要求时 `targets` 写这五类、`scopeSource=default`，不再询问形态。用户明确收窄或提出专项要求时按用户输入写 `targets` / `customRequirements` / `requestedScenes`，并保留真实 `sourceRefs` 与 `overrideReason`。工程清单不作为范围来源（DevEco 模板默认 `deviceTypes:["phone"]`），只能作为证据。`disabled` 只来自用户明确禁用。

技能解析不到时只问一次处置方式（由你手动安装 / 由我自动安装 / 仅响应式布局）。`clarificationStatus=pending` 只表示这次依赖处置尚未完成，不能设 `preCheckCompleted=true`；选择「仅响应式布局」写 `clarificationStatus=answered` 并同时写 `adaptationMode=disabled`；选择「由我自动安装」装完且核心可读之后才写 `answered`；选择「由你手动安装」写 `dependencyChoice=manual` 并保持 `pending`，只给安装指引就停下，等用户明确说装好后重跑 `scripts/device-scope.mjs`，解析到 `core-ok` 才写 `answered` 继续。不存在 `skipped` 形态。
若同批还有来源预检未决项（如 MasterGo 通道选择、导出清单、索图），并入同一条消息/同一次提问一次给全，不单开轮次，冻结模板文本与字段不变。

依赖预检按「当前会话 skill 列表 → 安装根」解析七个技能：命中列表记 `coreSource=session-list`，命中安装根（`~/.agents/skills` 等，存在 `<name>/SKILL.md` 即可）记 `coreSource=direct-path`，都没有才是 `core-missing`。结果写入 `dependencyPreflight`。核心缺失在同一澄清处置中给出三选一；选择「仅响应式布局」只更新 `adaptationMode=disabled`、`overrideReason`、`clarificationStatus`、`dependencyChoice`，保留 targets/requestedScenes。五个场景技能仅探测存在性并记录 `conditionalMissing`，不读正文、不追加追问；命中场景时仍走 triggered+degraded。安装指引见 `references/multidevice-setup.md`，首选命令为 `devecocli skills add --skill <skill-name> --path <目标目录>` 或 `matrix skill install <skill-name> --dir <目标目录>`。

`deviceScope` 只允许由 `scripts/device-scope.mjs` 写入（它调用 `resolveDeviceScope` 并回吐冻结文案），禁止手写对象或事后补写；脚本在已有 `deviceScope` 且 `clarificationStatus` 不是 `pending` 时拒绝再次改写；依赖待决时仍可再次调用以结算。

**预检不等于已安装**：`core-ok` 只表示名称或 `SKILL.md` 可定位（版本读不到不影响），不证明可被实际加载；首次 Read 失败仍按核心不可用处理。核心仍不可用必须保持 `pending`，禁止返回 `answered + core-missing`。`answered` 且多设备适配已启用时必须有完整 `dependencyPreflight`，缺整个对象与显式 `not-checked` 一样不得通过阶段 1；**从安装目录读取后直接继续，不需要重启会话**；上线前缺整个 `deviceScope` 的 run 仍按默认响应式基线兼容。

上线前创建的 run 缺少整个 `deviceScope` 时按默认响应式基线兼容，Controller 不报错、不回写。新 run 不得借兼容省略该对象。阶段 1 passed 后，`workflow-state.json.multidevice` 记录 `deviceScopePresent` 与当时的 `adaptationEnabled`；若随后删除对象，Controller 按缺失上游证据拒绝。核心依赖缺失且用户选择回退时，当前设计阶段只能按本次选择更新 `adaptationMode`、`overrideReason`、`clarificationStatus`、`dependencyChoice`，不得重写历史 `targets`、`requestedScenes`、`windowStates` 或其他预检字段。

### 用户输入推断项

用户在输入中明确提及则填写用户指定值，未提及则填写默认值。不主动询问。

| 字段 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `hdsUsagePreference` | string | `workflow-decides` | HDS 使用意向。Pixso 在方案设计阶段决定；Figma 在质量/HDS 阶段决定并落实 |
| `systemUiPreference` | object | 见下 | 系统 UI 偏好 |
| `systemUiPreference.drawStatusBar` | boolean | `false` | 是否绘制状态栏作为业务 UI |
| `systemUiPreference.drawGestureBar` | boolean | `false` | 是否绘制手势条作为业务 UI |
| `systemUiPreference.immersiveRequired` | boolean | `false` | 是否需要沉浸式。**默认 `false`**：只有用户亲自回答才填 `true`，模型不得替用户推断；下游只有 `userOverrides.immersiveRequired === true` 才算"用户要求沉浸"（T4 的唯一凭据） |
| `systemUiPreference.userOverrides` | object | `{}` | 用户指定的其它系统 UI 字段覆盖 |
| `assetProvisionMode` | string | 按来源 | Pixso 默认为 `pixso-mcp-export`；Figma 固定为 `anchor-local-assets`；用户提供 Pixso资源时为 `developer-provided`。MasterGo 资源以其 input-contract 与资源 manifest 为准，不套用其他来源枚举；others-html 固定为 `html-bundled`（资源随设计源目录一起提供）；others-visual 无设计源资源目录，默认 `developer-provided`（素材按设计文档推导或复用工程现有资源）；蓝湖见下节（`lanhu-mcp-bundle`） |
| `assetRootPath` | string | `""` | 开发者提供时的资源根目录 |
| `assetMappingTablePath` | string | `""` | 开发者提供时的对照表路径 |
| `visualCalibration.enabled` | boolean | `true` | 仅 Full 使用；Pixso 为阶段 9，Figma/MasterGo/蓝湖/others-html/others-visual 为阶段 5。用户明确跳过则为 `false`——others-html 下 `false` 表示**用户显式放弃画面复核**（只写 skipped 报告），与「工具或环境故障」严格区分：故障必须 blocked，不得靠 skipped 通过 |
| `visualCalibration.scoreThreshold` | number | Figma `90`，其余来源 `80` | 每轮评分达标阈值。缺省值按设计来源区分，Figma Full 更高；用户明确指定时写入（显式 80 也是合法值），未指定时省略该字段，由阶段 5 按本次 run 的 `designSource` 取缺省 |
| `visualCalibration.maxRounds` | number | `5`（六来源一致） | 最多有效评分轮数（含 Round 1 基线轮），1–5 的整数，仅可下调不可超过 5。用户明确提及轮数上限时写入；others-html 每轮构建成本高，需要收紧时由用户按轮下调 |

### 阶段自动判定项

预检阶段为 `null` 或空，由对应阶段探索后填写。

| 字段 | 类型 | 填写阶段 | 说明 |
|---|---|---|---|
| `targetModule` | string | 工程分析阶段 | Pixso 阶段 3 或 Figma/MasterGo 阶段 2 确认，默认 `entry` |
| `startupPagePolicy.userOverride` | string\|null | 工程分析阶段 | `null` 表示自动按工程现状判断；用户明确要求时为 `replace` 或 `preserve` |
| `dataSource.userOverride` | string\|null | 方案/转换阶段 | `null` 时从设计稿推断并默认模拟数据；用户明确真实接口时为 `real-api` |
| `dslCompleteness.hasOccurrence` | boolean\|null | 阶段 1 | 阶段 1 探索用户提供的 DSL 同级目录后填写 |
| `dslCompleteness.hasFull` | boolean\|null | 阶段 1 | 同上 |
| `dslCompleteness.occurrencePath` | string | 阶段 1 | occurrence DSL 文件路径 |
| `dslCompleteness.fullPath` | string | 阶段 1 | full DSL 文件路径 |

## 后续阶段使用规则

- **来源选择**：Controller init 前根据 `designSource` 选择 catalog；一经写入状态不得切换。`acquisitionMethod` 只决定该来源内部的获取方式。
- **阶段 1**：Pixso 获取并校验 DSL；Figma 通过 Anchor MCP 获取并校验 Tailwind JSX、截图和本地资源。
- **阶段 2**：Pixso 运行固定脚本生成骨架；Figma 加载能力 `hmos-d2a-react-to-arkui`（注册表 → references/capabilities/hmos-d2a-react-to-arkui/INSTRUCTIONS.md），并完整执行，消费需求澄清并生成方案、页面、资源接入和初次构建。
- **阶段 3**：探索工程结构，判定工程类型（新建模板/存量），写入 `startup-page-policy.json`；若 `startupPagePolicy.userOverride` 非 null，采用用户指定值；确认 `targetModule`。
- **阶段 4**（能力 `hmos-d2a-arkui-component-best-practices`，注册表 → references/capabilities/hmos-d2a-arkui-component-best-practices/INSTRUCTIONS.md）：使用 `functionalDescription`、`hdsUsagePreference`、`systemUiPreference` 作为输入识别 ArkUI 最佳实践；不在此阶段决定数据来源。
- **阶段 5**（能力 `hmos-d2a-solution-design`，注册表 → references/capabilities/hmos-d2a-solution-design/INSTRUCTIONS.md）：使用全部字段生成 `design-doc.md`、`system-ui-policy.json`、`viewport-boundary-spec.json`、`safe-area-unit-contract.json`、`system-ui-coordinate-normalization.json`、`hds-decision.json`、`startup-page-policy.json`；若 `dataSource.userOverride` 非 null，采用用户指定数据来源，否则从设计稿自动推断并默认使用模拟数据。
- **阶段 6**（实现页面静态布局）：通过阶段 5 生成的 `system-ui-policy.json`、`startup-page-policy.json`、`safe-area-unit-contract.json` 等间接消费需求澄清文档中的 `systemUiPreference`、`startupPagePolicy`、`hdsUsagePreference`。
- **阶段 7**（能力 `hmos-d2a-arkts-logic-completer`，注册表 → references/capabilities/hmos-d2a-arkts-logic-completer/INSTRUCTIONS.md）：通过阶段 5 设计文档间接消费 `functionalDescription` 中的交互、动效、数据描述。
- **阶段 8**（质量审计）：直接读取需求澄清文档，审计 `systemUiPreference`、`hdsUsagePreference` 是否在最终源码中正确实现。

上表阶段 3–8 使用 Pixso Full 编号，其他 variant 按各自 catalog 执行。Figma/MasterGo/蓝湖 阶段 3 补业务交互，阶段 4 完成 HDS/质量/最终构建，Full 阶段 5 直接读取 `visualCalibration`，阶段 6 总结；Fast 阶段 5 总结。各来源的后续阶段都优先消费来源无关的 `design-doc.md`、`component-tree.md` 和资源 manifest。

## MasterGo 来源

MasterGo 网页链接或桌面选区使用 designSource=mastergo；页面、工程、交互与数据策略复用公共预检。顶层记录 acquisitionMethod=mastergo-link/mastergo-selection/mastergo-d2c；MasterGo 细节统一记录在 `mastergo` 块：`channel`（来源预检选定的取数通道，只允许 `mixed`=Vibe 截图 + Magic DSL、`vibe`=客户端本地服务可达但 Magic 鉴权/席位失败或未配置、`magic-manual`=纯 Magic + 用户手工导出截图、`community`=社区插件，阶段 1 按它执行且不重复询问；记录缺失或按记录读取失败时按 mastergo/mcp-setup.md 的判定顺序重新取得用户选择）、`mode`=magic/vibe/community（转换依据所在的通道；混合取数 mode=magic，另以说明文字记录双通道分工）、`servers`（实际使用的连接名，混合取数含两个）、`documentId`/`nodeId`（或待官方解析的短链接），不使用其余块名。先通过已有输入与工程探索补齐，缺少真实目标时一次澄清，不索取令牌。Full/Fast 目录、visualCalibration 配置和 Figma 相同；具体输入与初次连接见 mastergo/input-contract.md 和 mastergo/mcp-setup.md。

## 蓝湖 Full/Fast 字段映射

蓝湖使用 designSource=lanhu、acquisitionMethod=lanhu-link、assetProvisionMode=lanhu-mcp-bundle；用户明确提供本地图片时允许 developer-provided，按 references/lanhu/input-contract.md 导入并锁定来源，扩展上表枚举。targetPage.pageId 对应 design_id；nodeId 仅填写实际来源节点 ID。lanhuSource 对象包含 mcpServerName、designUrl、requestedVersion、resolvedVersion、snapshotId；阶段 1 解析并锁定版本与快照，恢复不更新到 latest。

阶段 1 保存真实输入和工程接入快照；阶段 2 完成资源安装后补 assetRootPath 与 assetMappingTablePath，不覆盖既有用户需求。截图、节点、资源与工程契约见 [蓝湖输入契约](lanhu/input-contract.md)。支持 Full/Fast；Full 阶段 2 手动确认方案后续做实现，阶段 5 复用原视觉校准及 visualCalibration 配置。
