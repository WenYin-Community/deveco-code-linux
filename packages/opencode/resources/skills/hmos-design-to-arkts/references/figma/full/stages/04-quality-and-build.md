# 04 - 完成 HDS 适配、质量审计与最终构建

## 阶段元数据

- id: 04
- title: 04 - 完成 HDS 适配、质量审计与最终构建
- variant: full
- designSource: figma
- instruction: references/figma/full/stages/04-quality-and-build.md
- 必用能力: ArkTS 代码质量 skill；需要 HDS 时使用 `hmos-d2a-arkui2hds`
- 子 Agent: 可用于审计，但主 Agent 负责最终产物和 `<designToArktsRunDir>/capability-invocation-ledger.json`

## 强制阶段入口 Todo 同步

读取 `stage-start.todoPayloadPath`，将 `.todos` 原样调用一次 `todowrite`；成功前不得执行阶段工作。

## 执行

1. 读取阶段 2/3 最终代码、组件分析、资源 manifest、初次构建报告和需求澄清。
2. 根据项目依赖、设计语义和用户偏好写入 `hds-decision.json`。需要 HDS 时加载能力 `hmos-d2a-arkui2hds`（注册表 → references/capabilities/hmos-d2a-arkui2hds/INSTRUCTIONS.md），并完整执行并在 `<designToArktsRunDir>/capability-invocation-ledger.json` 记录 completed；不需要时记录可审计理由。
3. 调用 ArkTS 代码质量 skill，修复类型、状态、生命周期、资源、路由和 API 使用问题，不得通过删除真实 UI、替换占位块或降级组件来通过构建。
   仅 `designSource=figma` 且 `variant=full`：在下述已有审计中对照已确认方案与最终实现，核对重复安全区、原生或 HDS 默认内边距、默认背景及覆盖层。按页面选 2—3 个有证据的关键量（如首个业务元素起点、同类行起点差、弹层按钮到底边距离），在同一逻辑单位、同一锚点下对照设计值与实现推导值，区分固定、弹性及边缘锚定；推导值不当实测。按 JSX 槽位顺序对照资源 manifest、数据索引和工程绑定，优先主图、报警素材及易混的重复封面，查错序、误复用和近似替代。修正有证据的偏差；静态无法确定的项记入已有审计说明供校准复核，不猜数。不新增门禁、截图或构建，原有阻塞项照常执行。
   仅 `designSource=figma` 且 `variant=full`：复用阶段 2 结论，不重跑图片脚本。针对被提示的槽位，在已有审计中对照 manifest、数据索引与实际组件引用，检查是否把不同图片误绑为同一资源。正确图已在本地时修绑定，不消耗补取额度；同图复用有设计证据则保留。设计明确要求相对整栏居中的标题，若左右操作区总宽不同，检查标题是否被两个等分空白推偏。可用独立居中层叠放左右操作区，或预留对称的侧区宽度；按较宽侧含边距限制标题最大宽度，长标题省略，不遮挡按钮、不吞点击。非居中设计不改。与既有最终构建合并，不增加门禁。
   仅 `designSource=figma`、`variant=full` 且视觉校准未关闭：在本阶段最终构建前，逐项处理 `source/figma/anchor-warnings.json` 的 `image-fill-placeholder.affectedNodes` 与 `stage2/image-assets-manifest.json` 的 `missing-source-image.affected`。按节点及 JSX 槽位匹配，保留两个来源的用途别名。JSX 引用齐全、文字占位或已登记降级不能证明原图恢复。先查工程绑定和本 run 的 Anchor 缓存，本地正确图直接接入，纯裁切/缩放/遮挡只修展示。确实缺图且可唯一定位时，优先首屏主图与头像，立即按本目录 `05-visual-calibration.md` 中「Figma 素材补取」的取图与校验规则执行，只复用该段，不启动评分。使用独立工作目录；已确认缓存缺图时定向转换用 `useCache=false`。阶段 4、5 每页每次 run 合计最多 2 次补取，失败计入，同一节点不重复。接入合格素材后共用本阶段最终构建。

   每次尝试后立即保存证据，更新 `stage4-quality-audit.json.assetRecovery` 数组，最终输出时保留。无已知缺图可省略。每项记录 `nodeId`（有则必填）、`purposes`（对应原始用途数组）、`status`、`evidence`。`local_bound` / `fetched_bound` 记录来源映射 `imageRef`（如有）、原图 `sourcePath`、工程 `mediaPath/codePath/resourceRef` 与媒体 `sha256`。前者不消耗调用。`fetched_bound` / `fetch_failed` 另附 `attempt={callId,tool,targetNodeId,resultPath}`，指向独立补取目录内可核验的实际返回或脱敏错误，不泄露签名 URL；无原生调用 ID 时明确用独立目录标识关联。`unlocatable` 提供 `evidence.reason/lookupPath`；`budget_exhausted` 须已有两次有效调用证据。源图、查找及结果路径相对 runDir，媒体、源码路径相对已确认工程根。恢复先核对已发起调用及其证据，不重复扣次或重发。未解决项如实保留，必需资源缺失沿用原阻塞条件。收到 `FIGMA_ASSET_RECOVERY_PENDING` 时按提示补做缺失的实际处置，工程有改动则按原规则重建复验，禁止删告警、仅改状态或重复提交空报告。
4. 独立执行几何布局、HDS、系统 UI 沉浸、顶部碰撞、视口边界、安全区单位、输入法避让和坐标归一化审计。假状态栏、假 Home Indicator、整页绝对定位和缺失真实资源均视为阻塞问题。
   **「系统 UI 沉浸」按 `references/system-ui-decision.md` §3 的四情况逐行核对，不得只看口号**：
   - 读 `system-ui-policy.json` 的 D/A 与 `layering`，确认落在 T1–T4 中的哪一行；
   - **D=0**：源码不得出现 `setWindowLayoutFullScreen(true)` 或透明系统栏配置；背景层不得进入系统栏；不得加假状态栏/dock/额外留白；
   - **T1**：背景层从屏幕 0 起绘制，前景层有独立的安全区消费；`expandSafeArea` 只出现在背景层；
   - **T2**：必须存在 `deviation` 或 `blocked` 记录，且不得用纯色块/同色带/固定内边距伪造顶带；
   - **通用**：背景层与前景层是不同容器；避让值来自运行时读取而非硬编码。
   - **底部**：前景内容底边 = `max(B, R_bottom)`；取到 `R_bottom` 而非 `B` 时必须有 `foregroundClamped=true` ＋ `deviation`；底栏背景仍须铺到屏幕底；
   - **底部形态（A=1 必查）**：读产物 `bottomForm` 并按 §3 的形态表核对内边距的消费点——`scroll-under` 却把留白加在视口上（底部出现永久底色带）、`fixed-bar` 却加在滚动内容末尾、把 `H_bottom` 当 `B`、`B` 与 `designCanvasBarHeights.bottom` 混为一谈，均判 major；产物缺 `bottomForm` 判 critical；
   - **系统栏归一化**：产物 `designCanvasBarHeights` 与源码里的避让量能对上——用 `Y_rel`/`B_rel`（`Y−H_top`、`B−H_bottom`）换算，源码直接使用画板绝对坐标判 major；
   - **兜底方向**：`R_bottom` 是下限不是目标值——把 `R_bottom` 当总留白会让底栏贴上 Home 条，判 critical。
   - **某端没画带子（`H = 0`）**：该端不得套 `R_top + Y − H_top`；顶部按 `max(Y, R_top)`、底部按 `max(R_bottom, 0)` 落地，多算或漏算一个系统栏高度都判 major；
   - **系统栏外观可读性（A=1 必查）**：截取真机截图的状态栏带，把图标墨色与它所在背景的亮度相比——浅底必须深色图标、深底必须浅色图标，**对比低于 60 判 critical**（图标存在但看不见等于没有）；同时核对源码是在**页面可见时**设置 `statusBarContentColor`，只在 `EntryAbility` 写一次而工程里已有背景不同的页面，判 major。
5. 执行最终构建/类型检查，失败时正向定位并做局部修复后重跑。

### 响应式布局审查

响应式审查统一在本阶段验证与修复，不要求生成期单独自检。阶段 2 的响应式生成约束让初版代码尽量响应式；本阶段用审计器统一复核，对未落实的按 `--suggest-fixes` 建议快速修复。

6. 最终构建成功后、写阶段报告前，必须真实运行以下响应式基线初跑，不得代写、改写或省略报告：

   ```text
   node scripts/layout-audit.mjs --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/layout-audit.json --md --suggest-fixes
   ```

   不使用 `--gate`。退出码 0 表示报告已写出；退出码 1/2 只在 `stage4-quality-audit.md` 记录审计失败与真实原因，不改变本阶段原有通过条件。退出 1/2 且工具未产出报告时，必须向同名 JSON 写入 `{ "schemaVersion":1,"status":"failed","error":{"exitCode":N,"message":"真实 stderr" } }`；这只是执行失败记录，不得填造 findings。
7. 读取报告并处理：对 `severity=high` 的 finding 必须逐条处置——确认是真实响应式缺陷则修复，确认是误报则在 `stage4-quality-audit.md` 的「响应式审查」小节记录该 finding 的 `rule/file/line` 与不修理由。`medium/low` 与 pending 项只登记、不强制修复，不得把 pending 当作缺陷或当作通过依据。响应式审查 findings 不参与本阶段 `pass / critical / major / minor` 评级，不阻断阶段 4。若读取报告后修改任何代码，必须重新执行最终构建并重跑同一命令，确保报告 `inputs[].sha256` 对应最终代码；禁止只改代码不重跑。
8. 输出 `stage4-quality-audit.json`、`stage4-quality-audit.md`、`stage4-build-report.md`、`hds-decision.json`、`layout-audit.json`、`layout-audit.md` 和所需审计报告。

所有 critical/major 问题清零、HDS 决策落实、资源完整且最终构建通过后，调用 `stage-complete --stage 4 --result passed`；否则 blocked。

### 输入法避让审查（基线，无条件适用）

按 `references/input-avoidance.md` 第 1 节判定本 run 是否触发，在 `stage4-quality-audit.md` 追加「输入法避让」小节记录结论：触发结论、实现路径与真实 API、源码位置、键盘弹出前后的验证方式。确认输入控件或同屏主操作被键盘遮挡判 `critical`；命中触发条件却没有结论、写死键盘高度或用固定 padding 模拟判 `major`；设备不可用记 `unverified`，不得计入 PASS。不触发时写 `not-applicable` 与判定理由，不产生 finding。本项与 `deviceScope` 无关，default / 仅直板机 / disabled 一律适用。

### 多形态可运行性审查（强制层，无条件适用）

运行 `node scripts/mandatory-audit.mjs --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/mandatory-audit.json --md`，把结果写进 `stage4-quality-audit.md` 的「多形态可运行性」小节（不新增 JSON 键）。本项与 `deviceScope` 无关，default / 仅直板机 / disabled 一律适用。**检查器只作证据记录，不阻断本阶段**：存在 critical/major 时必须原样写进报告并逐条给出处置（就地修 / 记入已知问题 / 判为检查器疑点并附代码与检查器行号），不得删除 findings；但**不得为了迎合检查器改坏实现**——禁止删除合法的重排 helper、禁止把状态驱动改成硬编码、禁止添加只写不读的状态。`not-applicable` 必须写明理由。设备不可用只能在报告里记 `unverified`；矩阵存在时检查器会核对列数声明与代码公式，不一致记 major。

## 多设备适配审查（按需执行）

仅在多设备适配已启用时在 响应式基线 layout-audit 之外并行执行一次 `node scripts/adaptation-matrix-audit.mjs --matrix <designToArktsRunDir>/adaptation-matrix.json --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/adaptation-review.json --md`（SCENE-07 VAL 审查时追加 `--phase val`），保留 `adaptation-review.json` 与 `.md`。检查 schema/引用/路由/规则闭环/代码定位/no-change/降级；只进行一轮“检查 → 就地修代码 → 必要的一次复验”，findings 仍提醒建议，不新增阻断阈值、不改矩阵、不回退 currentStage。响应式基线不运行，Fast 的显式 SCENE-07 只在本阶段执行或标未验证，不伪造校准/final audit。
