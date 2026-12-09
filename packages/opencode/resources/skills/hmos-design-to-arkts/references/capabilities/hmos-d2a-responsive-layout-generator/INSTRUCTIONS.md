# 能力：hmos-d2a-responsive-layout-generator

> design-to-arkts 的共享响应式推断能力：Pixso 阶段 5 使用 `absolute-dsl`，Figma 阶段 2 使用轻量 `semantic-jsx`。仅由 design-to-arkts 工作流显式调度，不响应独立请求。

## 目录

- [概述](#概述)
- [核心概念](#核心概念)
- [执行模式](#执行模式)
- [步骤定义](#步骤定义)
- [布局推断规则](#布局推断规则)
- [边界情况处理](#边界情况处理)
- [响应式DSL生成规范](#响应式dsl生成规范)
- [参考文件](#参考文件)
- [检查清单](#检查清单)
- [错误处理](#错误处理)
- [扩展性考虑](#扩展性考虑)

## 概述

此能力帮助你将包含绝对位置信息的DSL（设计稿输出）转换为响应式布局DSL，生成符合公司UI规范的自适应布局描述。

**适用场景**：

- 从设计工具导出的绝对位置DSL转换为响应式布局DSL
- 将设计稿中的静态布局转换为自适应布局描述
- 生成符合公司UI规范的响应式组件配置

**前置条件**：

- 输入DSL包含容器尺寸和组件绝对位置信息
- 项目使用HarmonyOS ArkUI框架

## 核心概念

### 输入/输出 DSL 格式

完整 schema 见 [references/dsl-schema.md](references/dsl-schema.md)。
关键约束摘要：
- 输入是嵌套树结构（`page + ui.children[]` 递归）
- 输出在输入基础上每节点增加 `responsive` 属性
- `LayoutStrategy.type` 取值：flex / grid / stack / mixed

## 执行模式

- **一次性执行**：完整执行所有步骤，不再等待用户逐步确认
- **状态持久化**：在项目根目录创建 `.deveco/{saveName}/` 目录，存储中间文件（如分块生成的 chunk_N.json）
- **断点确认**：步骤2.5 不确定事项确认仍通过 `question` 工具向用户确认，但其他步骤自动执行

## 共用 默认响应式基线策略（两种输入模式先生效）

- 默认面向**连续窗口**，不要求用户声明设备、目标断点、模拟器或真机。断点面向窗口而非设备型号；缺省考虑 sm / md / lg / xl，而不是只考虑设计稿对应的手机宽度。
- **流式优先**：根容器与业务容器默认使用 `width('100%')` / `layoutWeight` 弹性铺满，保留固有视觉单元尺寸、图片比例与文本换行语义。不得把设计稿宽度或未经内容证据解释的统一数值作为页面级上限。
- **设计稿逻辑宽度只用于坐标和视觉归一化，不得作为运行时页面宽度或页面级最大宽度。**不得生成 `.width(<设计稿宽度>)`、`Math.min(windowWidth, <设计稿宽度>)` 或等价的整页手机窄栏封顶。局部固定尺寸组件不受此限。
- 窄屏保持可用，宽屏按内容选择弹性扩展、局部阅读性限宽、网格换列或独立区段重排。不得把所有页面一律拉满，也不得把所有页面一律固定为居中手机窄栏。页面级限宽只能作为有明确内容依据的例外，必须说明受益对象与依据，不能由 Agent 随意选择一个统一数值。
- 重复卡片/商品/服务项优先考虑宽度增加后的网格换列；相互独立的业务区段可在保持内容与阅读顺序的前提下做通用重排；长文本优先在文本或局部内容区控制阅读宽度；图标、按钮、胶囊与图片保持固有尺寸或比例。
- 不确定时采用**弹性铺满回退**并记录原因，而不是固定宽度回退。不向用户索要设备声明，也不以设计稿宽度兜底。只有针对特定设备重写信息架构、导航模型或交互流程才属于 多设备适配；通用的弹性、换列和区段重排仍属于 响应式基线。
- 能用 ArkUI 声明式约束完成的适配，不使用一次性 `display.getDefaultDisplaySync()` 充当响应式机制。需要结构切换时使用可更新的断点状态；旋转、分屏、折叠和窗口拉伸不得停留在首次 `aboutToAppear()` 的旧宽度。
- 本策略只生成和复核布局，不阻断阶段、不设合格线，也不要求多设备证据采集。

## 输入模式

调用方必须显式传入 `inputMode`：

- `absolute-dsl`：Pixso 既有模式，输入绝对位置嵌套 DSL，输出响应式 DSL；继续执行下文步骤 1—6。
- `semantic-jsx`：Figma 轻量模式，直接消费 JSX DOM、Tailwind bbox、组件树与现有 `viewport-boundary-spec.json`；复用步骤 2—5 的推断与断点规则，**不做 JSX → 绝对 DSL → 响应式 DSL 的往返转换**，按后文专属步骤更新同一份策略载体。

## 步骤定义（absolute-dsl）

### 步骤1：解析输入嵌套树DSL

- **目标**：解析嵌套树结构的DSL，递归提取所有组件节点及其绝对位置
- **输入**：ArkUI嵌套树DSL（page + ui.children[] 递归结构）
- **处理逻辑**：
  1. 读取 page 信息（页面名称、尺寸）
  2. 递归遍历 ui.children[] 嵌套树
  3. 为每个节点生成唯一 id（如无 id 则按"深度-序号"生成，如 `L0-0`, `L1-2`）
  4. 收集每个节点的 bbox 绝对位置
  5. 记录父子关系和嵌套层级
- **输出**：
  - 扁平化的组件列表（用于布局分析）
  - 原始嵌套树结构（用于输出重组）
  - 节点映射表（id ↔ 树路径）
- **验证方式**：检查 bbox 是否完整，嵌套层级是否合理

### 步骤2：分析组件位置关系

- **目标**：分析组件之间的位置关系，识别布局模式
- **输入**：步骤1递归遍历后的组件节点列表
- **输出**：组件关系分析报告，包括：
  - 水平/垂直对齐关系
  - 间距分布模式
  - 网格结构检测
  - 重叠区域检测
- **依赖**：参考文件 [references/rules.md](references/rules.md)

### 步骤2.5：不确定事项确认（重要）

- **目标**：识别并确认可能存在多种解释的布局决策
- **触发条件**：布局推断结果置信度 < 0.8 或 存在多种等效方案
- **处理方式**：调用 `question` 工具向用户确认
- **需确认的典型场景**：
  | 场景 | 确认问题示例 |
  |------|-------------|
  | 布局模式不确定 | "组件分布既像网格又像线性布局，请问优先哪种？" |
  | 断点值模糊 | "按钮高度在各断点下是否固定为48vp？" |
  | 布局方向冲突 | "小屏幕下按钮组应该垂直排列还是水平排列？" |
  | 内容显隐 | "是否需要在sm断点下隐藏副标题？" |
  | 间距/边距 | "各断点下的组件间距分别用多少？" |
  | 网格列数 | "瀑布流在sm/md/lg断点下分别是2/3/4列？" |
  | 组件优先级 | "哪些组件应在xs断点下隐藏？" |
- **输出**：确认后的布局决策

### 步骤3：推断布局策略

- **目标**：根据位置关系和已确认的决策推断最佳布局策略
- **输入**：步骤2的分析结果 + 步骤2.5的确认结果
- **输出**：布局策略建议，包括：
  - 布局类型（Flex、Grid、Stack、Mixed）
  - 对齐方式
  - 间距配置
  - 响应式断点
- **处理逻辑**：为每个容器节点（根节点及含有 children 的节点）分别推断布局策略
- **依赖**：参考文件 [references/patterns.md](references/patterns.md)

### 步骤4：生成响应式布局DSL

- **目标**：根据布局策略生成响应式布局DSL，输出嵌套树结构
- **输入**：步骤3的布局策略 + 步骤1的原始嵌套树
- **输出**：嵌套树结构的 ResponsiveNestedDSL，每个节点携带 responsive 配置
- **验证方式**：DSL结构验证，布局策略合理性检查
- **依赖**：参考文件 [references/patterns.md](references/patterns.md)
- **分块生成机制**：
  - **触发条件**：当组件数量 ≥ 8 时，必须启用分块生成模式
    - **分块策略**：参考文件 [references/chunks.md](references/chunks.md)
  - **分块模式执行流程**：
    1. 首先生成 DSL 骨架（仅包含 metadata、page、layoutStrategy、breakpoints 框架，ui.children 为空数组）
    2. 将组件按分组结果分成若干块（每块 5-7 个组件）
    3. 逐块生成各组件的完整 responsive 配置，追加到嵌套树中对应节点
    4. 每块生成完毕后写入中间文件 `{projectRoot}/.deveco/{saveName}/chunk_N.json`
    5. 所有分块完成后进入步骤5
  - **非分块模式**：组件数量 < 8 时，一次性生成完整 DSL

### 步骤5：断点适配优化

- **目标**：优化DSL在不同断点下的布局表现
- **输入**：步骤4生成的嵌套树响应式DSL
- **输出**：优化后的嵌套树响应式DSL，包含：
  - 各断点下的布局调整
  - 组件响应式属性优化
  - 断点特定的配置覆盖
- **处理逻辑**：为每个组件节点添加 breakpointOverrides，按 id 精确指定
- **依赖**：参考文件 [references/breakpoints.md](references/breakpoints.md)

### 步骤6：生成最终响应式DSL文件

- **目标**：生成完整的响应式布局DSL文件（嵌套树结构）
- **输入**：步骤5优化后的嵌套树响应式DSL
- **输出**：JSON格式的嵌套树响应式布局DSL文件

## semantic-jsx 轻量模式（Figma 阶段 2）

此模式复用前文步骤 2—5 的推断、模式、断点和 `breakpointOverrides`，不重复实现一套推断逻辑。

1. **读取语义树与既有方案**
   - 输入：`source/figma/page.jsx`、`component-tree.md`、`stage2/component-analysis.md` 和现有 `viewport-boundary-spec.json`；`design-doc.md` 此时尚未生成，不得为了本模式提前手写。
   - JSX DOM 层级、节点类型、Tailwind bbox 与文本/资源语义直接承担 absolute-dsl 模式步骤 1 的输入职责；不要先转换成另一套 DSL。
   - 保持 `logicalCanvas` 仅表示设计坐标系，保留 `horizontalBoundaries`、`verticalBoundaries`、`overlaps` 等既有字段。
2. **执行共享推断**
   - 按步骤 2 分析水平/垂直对齐、间距、网格、重复结构和真实重叠。
   - 按步骤 3 为根容器与业务容器分别推断 flex / grid / stack / mixed；按步骤 4 写 `responsive`，按步骤 5 写节点级 `breakpointOverrides`。
   - 按共用 默认响应式基线策略决定宽屏行为。不得因为输入只有手机设计稿就写“无宽屏策略”，也不得将步骤 2.5 变成设备范围提问；不确定项使用保守回退并记录。
3. **更新同一份策略载体**
   - 只更新 `viewport-boundary-spec.json` 的 `responsiveStrategy`，不创建竞争性的 `*-responsive.dsl.json`，不改写 `logicalCanvas`。
   - 既有 `containers`、`listRows`、`images`、`noAbsolutePagePosition` 等人读摘要保留并补齐；新增结构必须包含 `inputMode`、`continuousWindow`、`designCanvasWidthIsRuntimeCap`、`nodes`、`windowChange` 和 `fallbacks`。
   - `nodes[].id` 使用组件树已有稳定节点 ID；`responsive` 与 `breakpointOverrides` 的字段语义遵循 [references/dsl-schema.md](references/dsl-schema.md)。没有变化的断点可省略覆盖，但根容器必须说明 sm / md / lg / xl 的连续行为。
   - `windowChange` 明确使用 `declarative` 或 `reactive-breakpoint`，并令 `oneTimeDisplayRead=false`。`fallbacks` 记录无法确定时采用的保守方案及原因。
4. **将策略交给方案与实现**
   - 把根容器与关键业务容器的默认策略、宽屏变化和回退原因提供给 `hmos-d2a-solution-design`，由其作为 `design-doc.md` 唯一写入者合并人读方案；`hmos-d2a-react-to-arkui` 负责把同一摘要并入 `component-tree.md`。本能力不得直接改写 `design-doc.md`。
   - Full 必须在现有阶段 2 确认前完成；Fast 在 auto-accept 前完成。确认后策略变更必须走 revision，不得静默换方案。
5. **交给实现与视觉校准消费**
   - `hmos-d2a-react-to-arkui` 必须按节点消费 `responsive` 与 `breakpointOverrides`，不得只复制人读描述后另行决定固定宽度。
   - 阶段 5 只读同一 `responsiveStrategy`，不得为单设备评分撤销它。缺少设备实测时只声明策略覆盖，不声明多设备效果已验证。

策略载体的最小结构见 [references/dsl-schema.md](references/dsl-schema.md) 的「semantic-jsx 策略载体」。

## 布局推断规则

### 1. 水平对齐识别

- **居中识别**：组件x坐标 ≈ (容器宽度 - 组件宽度) / 2（容差±5px或±2%）
- **左对齐识别**：组件x坐标 ≈ 容器padding（容差±5px）
- **右对齐识别**：组件x坐标 ≈ 容器宽度 - 组件宽度 - padding（容差±5px）
- **两端对齐识别**：多个组件分别靠近左右边界
- **均匀分布识别**：多个组件间距大致相等（间距差异<5%容器宽度）

### 2. 垂直对齐识别

- **垂直居中识别**：组件y坐标 ≈ (容器高度 - 组件高度) / 2（容差±5px或±2%）
- **顶部对齐识别**：组件y坐标 ≈ 容器padding（容差±5px）
- **底部对齐识别**：组件y坐标 ≈ 容器高度 - 组件高度 - padding（容差±5px）
- **垂直分布识别**：多个组件垂直间距相等（间距差异<5%容器高度）

### 3. 网格布局识别

**规则网格识别条件**：

1. 组件数量 ≥ 4
2. 所有组件宽度一致（容差10%）
3. 所有组件高度一致（容差10%）
4. 横向间距一致（容差15%）
5. 纵向间距一致（容差15%）

### 4. 混合布局识别

- **场景**：同一容器内存在多种布局模式
- **处理策略**：
  1. 按Y坐标分组组件（容差20px）
  2. 每组独立推断布局策略
  3. 使用Flex Column包裹不同组

## 边界情况处理

### 1. 单组件满屏

- **识别规则**：组件宽度 ≈ 容器宽度 - 2×padding（容差±10px）
- **处理方式**：`width: { "type": "percentage", "value": "100%" }`

### 2. 局部组件固定宽度居中

- **识别规则**：局部组件宽度远小于容器宽度（< 70%容器宽度）且居中。
- **处理方式**：保持固定宽度，`margin: { "left": "auto", "right": "auto" }`。
- **边界**：仅适用于确有固有尺寸的局部视觉组件，不得应用于业务页面根容器，也不得把设计稿宽度当成整页固定宽。

### 3. 固定+自适应混合

- **识别规则**：部分组件固定宽度，部分自适应宽度
- **处理方式**：固定组件设 `width`，自适应组件设 `flex: 1`

### 4. 重叠组件

- **识别规则**：组件区域重叠
- **处理方式**：使用 `Stack` 布局，根据z-index排序

## 响应式DSL生成规范

### 1. DSL结构规范

- 必须包含完整的metadata信息（版本、生成器、时间戳、来源）
- 页面信息必须包含 page.name、page.width、page.height
- 组件配置必须保留原始嵌套树结构，每个节点包含 responsive 属性
- 断点配置必须覆盖所有支持的屏幕尺寸
- 原始字段（children[]、meta.bbox、content、src、styles等）必须保留，不得丢失

### 2. 响应式属性规范

- 尺寸策略必须指定类型（fixed、percentage、flex、auto、minmax）
- 百分比值使用字符串格式（如 `"100%"`）
- 固定值使用数字格式（如 `48`）
- 位置策略必须明确指定类型（absolute、relative、sticky、static）

### 3. 断点配置规范

- 断点名称使用标准命名（xs、sm、md、lg、xl）
- 必须定义minWidth，可选定义maxWidth
- 组件调整通过 breakpointOverrides 按节点 id 精确指定

### 4. 命名和标识规范

- 组件id必须唯一且具有描述性
- 组件componentName使用标准ArkUI类型名称
- 断点名称使用小写字母
- 属性名使用camelCase命名法

## 参考文件

| 文件 | 用途 |
|------|------|
| [references/dsl-schema.md](references/dsl-schema.md) | 输入/输出 DSL 完整 TypeScript schema 定义 |
| [references/rules.md](references/rules.md) | 布局推断详细规则 |
| [references/breakpoints.md](references/breakpoints.md) | 断点定义和适配规则 |
| [references/patterns.md](references/patterns.md) | 布局模式识别和DSL模板 |
| [references/chunks.md](references/chunks.md) | 响应式布局 DSL 分块生成机制 |
| [references/multi-device-responsive-layout.md](references/multi-device-responsive-layout.md) | 多设备响应式布局详解 |

## 检查清单

### 布局推断检查

- [ ] 组件位置关系分析完成
- [ ] 布局策略识别正确
- [ ] 边界情况处理妥当
- [ ] 响应式断点考虑周全

### DSL生成检查

- [ ] 生成的DSL结构完整且符合规范
- [ ] 布局策略正确实现推断结果
- [ ] 响应式断点配置合理
- [ ] 组件响应式属性配置正确
- [ ] DSL通过JSON Schema验证

### 输出验证检查

- [ ] 生成的DSL包含完整布局信息
- [ ] 断点配置覆盖所有目标设备
- [ ] 警告和建议信息清晰明确
- [ ] 元数据信息完整准确
- [ ] DSL文件格式正确可解析

### 共用 响应式基线 与 semantic-jsx 检查

- [ ] 未把设计稿宽度用作运行时页面宽度或页面级最大宽度
- [ ] 未提供设备范围时仍覆盖 sm / md / lg / xl 的连续行为
- [ ] 根容器与业务容器默认弹性铺满，页面级限宽有明确内容证据，无法确定时使用弹性铺满回退
- [ ] 弹性、限宽、换列和区段重排由内容语义决定，没有一律拉满或一律手机窄栏
- [ ] 窗口变化使用声明式约束或响应式断点，而非一次性屏幕宽度读取
- [ ] semantic-jsx 直接复用 JSX 语义树，没有完整 DSL 往返转换
- [ ] `responsiveStrategy.nodes[].responsive` 与 `breakpointOverrides` 使用稳定节点 ID，且 `designCanvasWidthIsRuntimeCap=false`、`oneTimeDisplayRead=false`
- [ ] Full 在确认前完成策略合并，Fast 在 auto-accept 前完成；实现与阶段 5 消费同一份策略

## 错误处理

### 1. DSL解析错误

- **错误类型**：JSON格式错误、缺少必需字段（page/width/height/ui/children）、数据类型错误
- **处理方式**：提供详细错误信息，指导用户修正DSL

### 2. 布局推断错误

- **错误类型**：无法识别布局模式、组件位置异常、嵌套层级过深
- **处理方式**：提供备选布局策略，记录警告信息

### 3. DSL生成错误

- **错误类型**：JSON格式错误、类型错误、结构错误
- **处理方式**：使用JSON Schema验证，提供修正建议

### 4. 断点适配错误

- **错误类型**：布局在某个断点下显示异常
- **处理方式**：调整布局策略，记录警告信息

## 扩展性考虑

### 1. 自定义布局规则

支持通过配置文件自定义布局识别规则：

```json
{
  "customRules": {
    "horizontalAlignment": { "tolerance": 5, "padding": 16 },
    "gridDetection": { "minColumns": 2, "minRows": 2, "spacingTolerance": 0.1 }
  }
}
```
