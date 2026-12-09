# 多形态可运行性（强制层）

本文是 d2a 生成页面的**强制层**契约：不做这些，页面在直板机、双折叠、三折叠、阔折叠或平板上的功能会直接不可用。它属于响应式基线，与设计来源、`deviceScope` 和技能是否安装都无关；`default` / 用户收窄 / `disabled` 一律适用，用户输入不能豁免。

与其它契约的关系：

- 不属于场景层。命中本契约**不触发** SCENE-02～07，场景未命中也不豁免本契约；矩阵里不得因本契约改写场景状态。
- 不替代 [input-avoidance.md](input-avoidance.md)：键盘避让有独立的触发判定与 API 路径，本文只要求"有输入时键盘不能遮挡输入控件与主操作"这一结果。
- 不替代系统 UI 与安全区基线：状态栏/导航条高度、沉浸式策略仍按 `system-ui-policy.json` 与安全区流程执行。

## 1. 五项强制要求

| # | 要求 | 不做会怎样（功能不可用的具体形态） |
|---|---|---|
| 1 | **宽度自适应**：布局随可用宽度重算，不写死画板宽度、不在启动时缓存一次窗口宽度 | 折叠展开后仍按 375 排版，右侧操作区落在屏幕外且滚不到 |
| 2 | **高度/宽高比自适应**：不写死整屏高度，不假设固定宽高比 | 横屏、分屏或半折态下底部按钮被顶出屏幕，点不到 |
| 3 | **安全区与避让**：状态栏、导航条、挖孔/刘海区域可避让 | 标题被状态栏压住、底部按钮落在导航条下点击被拦截、内屏挖孔遮住操作 |
| 4 | **键盘避让**：有输入控件或同屏主操作时，键盘弹出不能遮挡 | 输入框与发送键被键盘盖住，无法提交 |
| 5 | **窗口尺寸变化后状态连续**：resize、折展、分屏、自由窗口拖动后，输入草稿、滚动位置、列表选中不丢 | 用户打了一半的字在展开/分屏后消失，列表跳回顶部 |

以下**不属于**强制层，按证据和用户要求决定：折叠态/悬停/折痕（SCENE-02）、鼠标悬停与快捷键（SCENE-04）、自然方向与锁定（SCENE-05）、相机方向等硬件能力（SCENE-06）。它们影响体验，但触摸兜底仍可用。

## 2. 实现要求

1. **布局只依赖可用窗口尺寸**：用断点/`@Env`/`onWindowSizeChange` 驱动重排，或使用 `layoutWeight`、百分比、`Blank`、`Flex` 等弹性容器；不得用 `display.getDefaultDisplaySync().width` 在 `aboutToAppear` 里取一次宽度当常量。
2. **禁止整画布缩放**：不得用 `scale` 把 375 画板整体缩放铺满，也不得用固定宽高加 `offset` 硬凑。
3. **禁止整页重建**：折展/resize 引起的重排不得替换承载 `@State` 的子树；条件渲染优先改布局参数、`GridCol` 跨列或容器分支，保留输入框、列表与选中状态。
4. **重排必须落到真正被读取的状态**：尺寸回调里写下的列数、内边距、封面高度等，必须被 `build()`/`@Builder` 读取并参与布局；只写不读的 `@State`（例如为过检查而加的 `breakpoint`）不算适配，按 M5b 记 `minor` 并要求删除或接入布局。
5. **安全区**：页面根容器按 `system-ui-policy.json` 的避让策略处理状态栏与导航条；`expandSafeArea` 只扩展绘制区域，不得用它替代避让。
6. **键盘**：按 [input-avoidance.md](input-avoidance.md) 选择实现路径（`KeyboardAvoidMode`、`SheetKeyboardAvoidMode`、`keyboardHeightChange` 等），不得写死键盘高度或用固定 padding 模拟。
7. **最小宽度可达**：320vp 宽度、竖屏与横屏两个极端下，页面主操作（提交、发送、支付、下一步）必须可见且可点击；不得靠隐藏主操作规避遮挡。

## 3. 证据与判级

交互阶段在 `stage3-interaction-report.md` 追加「多形态可运行性」小节，逐项记录：命中的要求编号、实现位置（文件 + 符号）、重排触发方式、状态保持方式；不适用的项写 `not-applicable` 与理由。

质量阶段必须运行确定性检查器，并把它作为本项的**唯一证据来源**：

```text
node scripts/mandatory-audit.mjs --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/mandatory-audit.json --md
```

- **只记录，不阻断**：检查器默认退出码恒为 0，质量阶段不会因它停下。`critical`/`major` 必须**原样**写进质量报告并逐条给出处置（就地修 / 记入已知问题 / 判为检查器疑点），不得删除或改写 findings，也不得把它写成"误报"了事。
- **禁止为过检查改坏实现**：不得删除合法的重排 helper、不得把状态驱动改成硬编码、不得添加只写不读的状态、不得为凑数削弱分栏或限宽。判定为检查器疑点时，保留代码原样，把 finding 原文 + 代码证据 + 检查器行号写进报告，继续流程。
- `not-applicable` 必须写明理由；`unverified`（设备不可用）只写进报告，不影响结论。
- 矩阵存在时检查器同时核对 `rules` 的列数公式与代码、`tiers` 的"N 列"声明与公式输出，不一致按 `major` 记录（见 [responsive-baseline.md](responsive-baseline.md)「矩阵声明与实现一致」）。
- 检查器还核对两项在宽屏才暴露的实现问题：**M7** 宽度驱动的尺寸（封面/头图高度）在 1440vp 下放大到设计值 1.5 倍以上；**M8** `ForEach` 的数据依赖某个 `@State`、但 key 未包含它（宽度变化时列表不会重建）。两项均按 `major` 记录。
- **M5** 不看变量名，只看语义：回调里赋值的 `@State/@Local/@Prop` 是否在回调之外被 `build()` 读取。没有任何被读取的布局状态 → `major`（尺寸变化后页面不重排）；有被读取的状态、但同时写了从不被读取的状态 → `M5b` `minor`，要求删除或接进布局。为过检查而加的空状态（如只写不读的 `breakpoint`）属于 `M5b`。
- **M9 结构断言**（矩阵声明了 `tiers[].structure` 的结构字段时才判定，缺失记 `not-applicable`，不猜"该不该分栏"）：`M9a` 声明的骨架与代码机制一致（`list-detail`/`wallet` 必须真的有 `NavigationMode.Split`、`SideBarContainer` 或 `NavigationSplitLayout`；`feed`/`form` 等单列骨架不得引入分栏容器）；`M9b` 断点阈值落在 320–2000vp 可达范围（`>= 8400` 这类写错值记 `major`）；`M9c` 声明的栏数有对应容器（声明 3 栏要有三栏容器）；`M9d` 声明的 `maxContentWidthVp` 与代码里的 `maxWidth`/`constraintSize` 数值一致，声明不限宽却整页限宽记 `minor`；`M9e` 声明 `onboarding`/`immersive` 且代码按画板等比缩放时，缩放必须含高度项（读 `newValue.height` 或用 `Math.min(宽比, 高比)`），只按宽度缩放在矮窗口上会裁切并压住主操作；纯填充布局（`100%` + `objectFit` 的全屏媒体）记 `not-applicable`。默认结构与限宽见 [page-structure-types.md](page-structure-types.md)。
| 检查 | 对应要求 | 判级 | 典型处置 |
|---|---|---|---|
| M1 宽度自适应 | 要求 1 | critical | 根容器改弹性/加监听 |
| M2 高度自适应 | 要求 2 | critical | 去掉根容器固定高度 |
| M3 安全区 | 要求 3 | major | 读运行时避让区或改回系统避让 |
| M4 键盘避让 | 要求 4 | critical | 按 input-avoidance 选实现路径 |
| M5 / M5b | 要求 5 | major / minor | 回调写进 build 读取的状态；删空状态 |
| M6 机制混用 | 要求 5 | minor | 只保留一种重排机制 |
| M7 宽度驱动尺寸 | 要求 1 | major | 给放大尺寸加上限 |
| M8 ForEach key | 要求 5 | major | key 包含决定数据的 state |
| M9a–e 结构断言 | 要求 1/2 | major（M9d 反向 minor） | 按 page-structure-types.md 对齐声明与实现 |
| M10 读取证据 | 证据要求 | major | 只保留真读过、能给原文的文件 |

- 报告仍追加到既有审计文件（pixso 为 `8.10`），不新增 JSON 键；`mandatory-audit.json` 是检查器产物，必须保留在 run 目录。

| 现象 | 级别 |
|---|---|
| 写死画板宽度/高度、启动时缓存窗口宽度、整画布 `scale` | `critical` |
| 主操作在 320vp 或横屏下不可见/不可点 | `critical` |
| 状态栏、导航条、挖孔遮挡内容或拦截点击 | `critical` |
| 键盘遮挡输入控件或同屏主操作 | `critical` |
| resize/折展后输入草稿、滚动位置、选中丢失或整页重建 | `major` |
| 尺寸回调只写不读的布局状态（含为过检查加的空状态） | `minor`（`M5b`，需删除或接入布局） |
| 宽度驱动的尺寸在宽屏放大到设计值 1.5 倍以上 | `major` |
| ForEach key 未包含决定数据的 @State | `major` |
| 矩阵声明的列数与代码公式不一致 | `major` |
| 声明分栏却只有单列，或声明单列却引入分栏（M9a） | `major` |
| 断点阈值不可能命中任何档位（M9b） | `major` |
| 声明栏数与代码容器不符（M9c） | `major` |
| 声明的内容限宽与代码不一致（M9d） | `major` |
| 声明不限宽但整页限宽（M9d） | `minor` |
| 引导/沉浸页主视觉只按宽度缩放、矮窗口会裁切（M9e） | `major` |
| 命中要求却没有实现证据或结论 | `major` |
| 设备不可用、无法实测 | `unverified`（不计 PASS） |

`unverified` 必须写清缺哪台设备/哪种形态，不能写成"已通过"。静态可判定的项（1、2、3 的静态部分）不得以"设备不可用"为由跳过。
