# DSL Schema 定义

## 输入DSL格式（嵌套树结构）

```typescript
// ArkUI 嵌套树格式的输入DSL
interface NestedInputDSL {
  page: {
    name: string // 页面名称
    width: number // 页面宽度
    height: number // 页面高度
  }
  ui: {
    styles?: {
      // 容器样式（可选）
      width?: number | string
      height?: number | string
      padding?: number | string | PaddingValue
      margin?: number | string | MarginValue
      backgroundColor?: string
    }
    children: Array<ComponentNode> // 组件嵌套树
  }
}

interface ComponentNode {
  id?: string // 组件标识（可选，若无则按"深度-序号"自动生成）
  componentName: string // 组件类型（Text, Button, Image, Column, Row等）
  meta?: {
    bbox?: [number, number, number, number] // [x1, y1, x2, y2] 绝对位置
    octoId?: string // 原始ID
    mergedFrom?: object // 多模态合并来源
  }
  styles?: Record<string, any> // 样式属性（fontColor, backgroundColor等）
  content?: string // 文本内容
  src?: string // 图片路径
  children?: Array<ComponentNode> // 子组件（容器组件）
}
```

## 响应式DSL输出格式（嵌套树结构）

```typescript
interface ResponsiveNestedDSL {
  metadata: { version: string; generator: string; timestamp: string; source: string }
  page: { name: string; width: number; height: number }
  layoutStrategy: LayoutStrategy // 根容器的布局策略
  ui: {
    styles?: { width?: any; height?: any; padding?: any; margin?: any; backgroundColor?: string }
    children: Array<ResponsiveComponentNode> // 响应式增强后的组件树
  }
  breakpoints: Array<BreakpointConfig>
  warnings: Array<string>
  suggestions: Array<string>
}

interface ResponsiveComponentNode {
  id: string // 唯一标识（自动生成）
  componentName: string // 组件类型
  meta?: { bbox?: [number, number, number, number]; octoId?: string }
  styles?: Record<string, any> // 原始样式保留
  content?: string
  src?: string
  layoutStrategy?: LayoutStrategy // 仅容器组件（Column/Row/Grid/Stack等）有
  responsive?: {
    // 响应式配置
    width: DimensionStrategy
    height: DimensionStrategy
    position?: PositionStrategy
    margin?: MarginStrategy
    padding?: PaddingStrategy
    breakpointOverrides?: Record<string, Partial<ResponsiveComponentNode["responsive"]>>
  }
  children?: Array<ResponsiveComponentNode> // 子组件
}

interface LayoutStrategy {
  type: "flex" | "grid" | "stack" | "mixed"
  direction?: "row" | "column"
  alignment?: { horizontal: string; vertical: string }
  wrap?: boolean
  gap?: number
  gridConfig?: { columns: string; rows: string; columnGap: number; rowGap: number }
}
```

## semantic-jsx 策略载体

Figma 不生成另一套响应式 DSL。`hmos-d2a-responsive-layout-generator` 只扩充既有 `viewport-boundary-spec.json` 的 `responsiveStrategy`，原有 `logicalCanvas` 与人读边界字段保持不变。节点复用上方 `ResponsiveComponentNode` 的 `responsive` 与 `breakpointOverrides` 语义。

```json
{
  "responsiveStrategy": {
    "inputMode": "semantic-jsx",
    "continuousWindow": true,
    "designCanvasWidthIsRuntimeCap": false,
    "containers": "人读容器策略摘要",
    "listRows": "人读列表策略摘要",
    "images": "人读图片策略摘要",
    "noAbsolutePagePosition": true,
    "nodes": [
      {
        "id": "L0-0",
        "componentName": "Column",
        "responsive": {
          "width": { "type": "percentage", "value": "100%" }
        },
        "breakpointOverrides": {
          "lg": {
            "layoutStrategy": { "type": "mixed", "direction": "row" },
            "width": { "type": "minmax", "min": 0, "max": 720 }
          }
        }
      }
    ],
    "windowChange": {
      "mode": "declarative 或 reactive-breakpoint",
      "oneTimeDisplayRead": false
    },
    "fallbacks": [
      "无法确定的结构及保守回退原因；无则空数组"
    ]
  }
}
```

约束：

- `nodes[].id` 使用组件树已有稳定 ID，不按数组位置另造身份。
- `breakpointOverrides` 只记录相对默认 `responsive` 的变化；根容器必须能通过默认值与覆盖值解释 sm / md / lg / xl。
- `minmax.max` 必须由文本阅读、控件语义、重复项最小尺寸或区段重排需要推导，示例数值不是通用默认值，更不是设计稿宽度。默认 `responsive` 应优先 percentage / flex 弹性铺满；无法确定时采用**弹性铺满回退**，不得用 minmax 固定宽度回退。页面级限宽必须记录受益对象与内容证据。
- `windowChange.mode=declarative` 适用于百分比、约束和 ArkUI 自更新布局；需要结构切换时使用 `reactive-breakpoint`。两种模式都不得依赖一次性屏幕宽度读取。
- `fallbacks` 是保守弹性回退及原因，不得写“未提供设备，所以固定为设计稿宽度”。
