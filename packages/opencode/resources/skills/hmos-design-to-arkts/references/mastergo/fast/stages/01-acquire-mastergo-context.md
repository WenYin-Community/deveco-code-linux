# 01 - 获取并校验 MasterGo 官方设计源

首次进入时读取 Controller 返回的 todoPayloadPath，将完整 `.todos` 原样同步一次 todowrite；该调用替换当前整个 Todo，不得追加或合并旧项；恢复已确认阶段时不重复同步。

读取并执行 `references/mastergo/acquire.md`，当前 variant=fast，designSource=mastergo。只执行当前阶段。

取数通道按 `requirement-clarification.json` 的 `mastergo.channel` 沿用来源预检结论与用户选择（见 acquire.md §1），阶段内不重复询问；预检判定客户端本地服务可达、本阶段探测或真实读取才发现不可用时，按 mcp-setup 的两条路径与同批未决项合并为同一条消息/同一次提问一次给全重新取得用户选择（见 acquire.md §5）；`magic-manual` 的截图由用户提供，完整索图清单只在来源预检发送一次，后续缺图只引用同一导出路径与 capture 报错/`missing_asset`，不重发整段索图轮次，capture 仍按原闸门拒绝取数，按缺失输入阻塞（`missing_asset`，见 acquire.md §5）。

## 设备范围（deviceScope）

创建 `requirement-clarification.json` 时，必须按 `references/multidevice-adaptation.md` 与 `references/requirement-clarification.md` 写入完整 `deviceScope`，并在后续阶段原样透传。

**默认覆盖直板机、双折叠、三折叠、阔折叠与平板**：用户没有在原始输入或设计稿里提出多设备要求时，`targets` 写这五类、`scopeSource=default`，不再询问设备形态。用户明确收窄（如仅直板机）或提出专项要求时，按用户输入写 `targets` / `customRequirements` / `requestedScenes`，并保留真实 `sourceRefs` 与 `overrideReason`；`adaptationMode=disabled` 只来自用户明确禁用。工程清单不作为范围来源（DevEco 模板默认 `deviceTypes:["phone"]`），只能作为证据。

**只有一个问题**：多设备适配技能（1 个入口技能 + 6 个场景技能）解析不到时，用 `references/multidevice-prompts.json` 的冻结模板问一次处置方式（由你手动安装 / 由我自动安装 / 仅响应式布局），不追加设备形态问题。选择「仅响应式布局」写 `dependencyChoice=skip`、`adaptationMode=disabled`、真实 `overrideReason`、`clarificationStatus=answered`；选择「由你手动安装」写 `dependencyChoice=manual`，**只输出 `references/multidevice-setup.md` 的安装指引并停下**——不得创建批次或 run、不得开始采集与生成页面、不得先实现再补，等用户明确说装好了再重跑 `scripts/device-scope.mjs`；两项处置都落盘前保持 `pending`，不得静默继续。
若同批还有来源预检未决项（如 MasterGo 通道选择、导出清单、索图），并入同一条消息/同一次提问一次给全，不单开轮次。

依赖只用 `scripts/device-scope.mjs` 预检并落盘：先按名称查当前会话 skill 列表，再查安装根（`~/.agents/skills` 等）下是否存在 `<name>/SKILL.md`；命中列表记 `coreSource=session-list`，命中安装根记 `coreSource=direct-path`，两者都没有才是 `core-missing`。**从安装目录读取后直接继续，不需要重启会话**；授权自动安装时先落 `installAuthorization`，装完逐个校验 `SKILL.md` 并用 `installResult` 回填，核心仍不可用才停下报告。**预检不等于已安装**：列表里有名称不代表可加载，实际读取失败仍按核心不可用处理。安装指引见 `references/multidevice-setup.md`，首选命令为 `devecocli skills add --skill <skill-name> --path <目标目录>` 或 `matrix skill install <skill-name> --dir <目标目录>`。五个场景技能只记 `conditionalMissing`，命中时按 `triggered+degraded` 降级，不追加追问。阶段 1 无论哪条路径都不生成 `adaptation-matrix.json` 或 `adaptation-review.json`。

## 设计基线（design-baseline.json）

阶段 1 必须在运行目录写入 `design-baseline.json`（规范见 `references/runtime-contract.md` 的「设计基线」一节）：记录画板逻辑宽高、单位与换算、来源引用、形态候选与置信度。

- 它**只记证据，不写决策**：不猜具体折叠子类，不计算档位，不改写 `deviceScope`。
- **画布读数**：取自 DSL 根容器尺寸，并与同一节点的截图像素按倍数互验；`sourceRefs` 指向本次 capture 落盘的 DSL 响应。
- 每次运行都要写；画板逻辑宽 ≥ 600vp 而 `deviceScope.targets` 没有任何非 `bar` 目标时，必须把冲突写进 `conflict` 并说明原因（留痕，不阻断）。
- 窄画布上的折叠屏判为 `folded` 属正常，不要求冲突记录。
