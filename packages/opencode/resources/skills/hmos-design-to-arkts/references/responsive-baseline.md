# 响应式基线 · 静态审计规则（responsive-baseline）

适用范围：d2a 生成的 ArkTS 页面（`.ets`），与设计来源无关。`scripts/layout-audit.mjs` 只测量、不代修、不阻塞；退出 1/2 记录真实原因，**不改变阶段通过条件**；工具未产出报告时写仅含 exitCode/stderr 的 `status="failed"` 记录，不得填造 findings。本工具仅提供「提醒 + 建议」：静态候选由脚本算出，是否修理由 agent 判断，所有 finding 的 `validation.status` 恒为 `static-only`。

## 默认连续窗口策略

未提供设备范围、模拟器或真机时，仍默认考虑 sm / md / lg / xl 的连续窗口行为。**流式优先：根容器与业务容器默认使用 `width('100%')` / `layoutWeight` 弹性铺满，保留固有视觉单元尺寸、图片比例与文本换行语义。设计稿逻辑宽度只用于坐标和视觉归一化，不得作为运行时页面宽度或页面级最大宽度，也不得把未经内容证据解释的统一数值作为页面级上限。**窄屏保持可用；宽屏按内容选择弹性扩展、局部阅读性限宽、网格换列或独立区段重排，不要求一律拉满或一律双栏，也不允许统一退化为居中手机窄栏。页面级限宽只能作为有明确内容依据的例外；无法确定时采用弹性铺满回退，而不是固定宽度回退。

窗口变化优先使用 ArkUI 声明式约束；需要结构切换时使用可更新断点。不得以一次性 `display.getDefaultDisplaySync()` 和 `Math.min(windowWidth, 设计稿宽度)` 代替响应式策略。Figma 的节点级策略由 `hmos-d2a-responsive-layout-generator` 的 `semantic-jsx` 模式写入既有 `viewport-boundary-spec.json.responsiveStrategy`，本审计器复用其中的 `logicalCanvas.width` 识别页面级设计宽度封顶，不新增另一套策略文件。

## 失败分类与静态候选判据

**A · 聚簇绝对定位**：同一父容器直接子节点中，定位机制（`.position()` / `.offset()` / `.markAnchor()` / `.translate()`）计数 ≥ N（缺省 **2**，`--cluster-min` 可调）。不计合成零偏移、百分比/资源定位。簇 ≥4 或互异非零 x ≥2 → high；纯叠层对或装饰性角标簇（≤4 子项、全叶子且数字宽高 ≤64 / 图标）→ low；其余 medium。`alignRules` 与 @Styles/@Extend 回解析登记降级。

**B · 钉死宽度**：内建容器的 `.width()` / `.size({width})` / `.constraintSize()` 宽轴键，且**页面级或字面值 >64vp**。支持数字、单位字符串、`$r('app.float.*')`；解析不到进 skipped/degradation。**仅裸 `.height()` 与非页面级裸 `.width(≤64)` 降为 advisory**；`.size()`、constraintSize 四键及 `minWidth:0` 反逃逸不变。页面级 → high，其余 medium。裸 `.width(0)`、百分比/auto 豁免。页面级字面量等于 `logicalCanvas.width` 时标 `detail.designCanvasCap=true`；动态 `.width(this.x)` 仅在源码能明确连到 `this.x = Math.min(..., logicalCanvas.width)` 或内联等价式时按同一候选命中，其他动态表达式仍只记 degradation。对应建议为 `remove-design-canvas-cap`，普通固定视觉单元允许保留，不再统一建议叠加同值 `maxWidth`。

**C · 弹性分配缺失**：Row / Flex（或页面级 Column）内 ≥2 个直接子项，无实质弹性——`Blank()`、`layoutWeight` >0.1、宽度百分比 ≥5%、或 Grid 子项带 1fr columnsTemplate 且自身宽度弹性（100% / ≥25% / layoutWeight）。`Blank()` 在主轴自动填充剩余空间，本身即构成弹性分配，不再要求与 `SpaceBetween` 双写。token 弹性（≤0.1、<5%）不计并标 `evasionSuspect`。豁免：C1 header（数字高度 ≤56、全叶子且 ≤6）、C3 单子项；**横向 Row/Flex 自身 `width('100%')` 且 `justifyContent(FlexAlign.SpaceBetween)`** 已分配剩余空间，只留 advisory。页面级 → high，其余 medium。

**D · 密度不升级**：默认面向连续窗口产生**静态候选**，无需用户提供 `--target-tiers` 或设备声明；显式传入 tiers 时仅当包含 lg/xl 才产生候选。逐 Grid 检查固定多列 `columnsTemplate('1fr …')`，且全文件（剥 import 与字符串内容）无断点 API（GridRow/BreakpointSystem/windowWidthVp/onWindowResize、windowSizeChange/getWindowWidthBreakpoint/WidthBreakpoint、`.breakpoint()`/`breakpoint.` 成员；普通标识符不算）。单列豁免；变量/RepeatLayout 降级。**只有显式把目标限制为 sm/md 时才记 skipped + `D:target-tier-unproven`，不产出 finding**。当前未实现 facts 列数/实测列数输入，因此 D 不会被 confirmed；缺语义或实测时保持 pending，不进入 TP/FP。

**E · 比例失真**：Image 无有效 `aspectRatio`（数值必须 >0；0 不豁免）、无 `objectFit ∈ {Contain,Cover,ScaleDown}`、非完全跟随父级、父容器宽度弹性。Fill/None 不豁免。E3 图标仍为 AND：资源名（ic_/icon/chevron/badge/arrow）且两轴解析值均 ≤48。解析支持数字、单位字符串、同文件 `const NAME[: number]=数值` 与 `$r('app.float.*')`；>48 不豁免，跨文件/动态表达式保留候选并登记 `E:unresolved-dimension`。**不设置“双固定尺寸”整族豁免**。

## 报告格式

`<runDir>/layout-audit.json` 包含：`inputs[]`（file/sha256/lines）、`evidenceValidation`（恒为 `not-provided`）、`findings[]`、`suppressed[]`（恒为空）、`summary.perRule`、advisory 与 degradations。人读版同名 `.md`，带 `--suggest-fixes` 时附「修复建议」清单。确定性：无时间戳/绝对路径，排序稳定，同输入两次 JSON/MD 逐字节一致。

## 修复建议（--suggest-fixes）

每条 finding 附 `suggestedFix`，由 rule + detail 确定性推导（不调用模型）：`action`（机器可读动作）、`summary`（一句话建议）、`patch`（目标与改法片段）。只建议、不自动改码；是否采纳由 agent 判断。

## 调用与退出码

```text
node scripts/layout-audit.mjs --project <root> [--pages a.ets,b.ets | --pages-from <runDir>]
  --out <runDir>/layout-audit.json [--md] [--rules A,B,C,D,E] [--cluster-min 2]
  [--target-tiers lg,xl] [--suggest-fixes]
```

退出码：0 报告写出；1 运行时错误；2 输入无效。

## 已知限制

1. 解析层为正则 + 块栈，无 AST；表达式、同行块、@Styles/@Extend 复杂形态按降级计数，发现逃逸即修正规则并升 rulesVersion。
2. `pageLevel/isIconLike/parentIsElastic` 是启发式；静态候选不等于可见缺陷，是否修理由 agent 判断。
3. 当前 HTML facts 不含完整布局容器与 grid 列数表；D 需要显式目标声明，不得从无数值的 visual-spec 编造。

## 实现骨架（按页面类型查表，选定后不许换）

页面必须先按 [page-structure-types.md](page-structure-types.md) 判定结构角色（`immersive` / `list-detail` / `wallet` / `form` / `onboarding` / `result` / `feed`），再按该表选定骨架；**不是由模型自由选择**：

| 骨架 | 适用于表中 | 机制 | 禁止 |
|---|---|---|---|
| **连续宽度** | `immersive`、`onboarding`、`form`、`result`、`feed` | 根容器 `width('100%')`；用 `onAreaChange` / `onWindowSizeChange` 取可用宽度，纯函数派生列数与间距；宽屏靠列数、阅读限宽、间距变化 | 写死页面宽高、整画布 `scale`、把 `display.getDefaultDisplaySync().width` 当布局依据 |
| **断点结构** | `list-detail`、`wallet`（`lg` 起分栏） | `GridRow` / `GridCol`、`Navigation(NavigationMode.Split)`、`SideBarContainer` 之一，断点沿用 sm/md/lg/xl（600/840/1440） | 同一页面再叠加手写宽度判断（机制混用）；另造一套断点阈值 |

判定结果、证据与骨架写进阶段 2 的组件分析（一句话：类型 + 证据 + 骨架），并落矩阵 `tiers[].structure.shell` / `panes` / `maxContentWidthVp` / `structureSource`；后续阶段只按选定骨架实现，不得中途换。两套同时出现时 `mandatory-audit` 按 M6 提醒，质量阶段必须解释理由。

## 矩阵声明与实现一致

矩阵 `rules` 中声明的列数公式（如 `clamp(floor(containerWidth/120), 3, 6)`）必须与代码一致；`tiers` 中写的"N 列"必须落在该档宽度区间、套用同一公式能得到的结果内。`scripts/mandatory-audit.mjs` 会核对，不一致记 major。
