# 04 - 完成 HDS 适配、质量审计与最终构建

## 阶段元数据

- id: 04
- title: 04 - 完成 HDS 适配、质量审计与最终构建
- variant: full
- designSource: others-html
- instruction: references/others-html/full/stages/04-quality-and-build.md
- 必用能力：ArkTS 代码质量能力；需要 HDS 时使用 `hmos-d2a-arkui2hds`
- 子 Agent: 可用于审计，但主 Agent 负责最终产物和 `<designToArktsRunDir>/capability-invocation-ledger.json`

## 强制阶段入口 Todo 同步

读取 `stage-start.todoPayloadPath`，将 `.todos` 原样调用一次 `todowrite`；成功前不得执行阶段工作。

## 目标

在阶段 2 的静态布局与阶段 3 的业务交互之上落实 HDS 决策，完成八项质量审计与最终构建。**不重新设计页面结构，不通过降级实现通过审计。**

## 执行

1. 读取阶段 2/3 的最终代码、`component-tree.md`、`design-doc.md`、`stage2/visual-spec-review.json`、`stage2/image-assets-manifest.json`、`stage2/initial-build-report.json`、`stage3-interaction-report.md`、`stage1/layout-facts.json`、`stage1/visual-spec.json` 与 `requirement-clarification.json`。
2. 写 `hds-decision.json`：`hdsRequired` 必须与 `requirement-clarification.hdsUsagePreference` 一致（`do-not-use-hds` → `false` 且给出用户原话依据）。`hdsRequired=true` 时加载 `hmos-d2a-arkui2hds` 能力并完整执行，在 ledger 记录同一 `invocationId` 的 invoked 与 completed；`false` 时记录可审计的不调用理由，**不得伪造该能力调用**。
3. 调用会话可用的 ArkTS 代码质量能力，修复类型、状态、生命周期、资源、路由与 API 使用问题；不得通过删除真实 UI、替换占位块或降级组件来通过构建。
4. 独立执行八项审计并写 `stage4/quality-audit.json` 与 `stage4/quality-audit.md`：
   1. **结构与取值**：逐区域核对实现取值来源 `nodeId`；容器按阶段 2「响应式基线约束」验收，已确认的 `width('100%')` / `layoutWeight` / 有设计目标的断点列数偏差不列为 issue；除此之外与 `layout-facts.json` 不一致的取值必须列为 issue，叶子节点仍按原尺寸/位置、字号、圆角和颜色容差验收
   2. **HDS 决策落实**
   3. **系统 UI 与原点**：`visual-spec.systemUi` 中 `decision=not-implemented` 的节点在代码中不存在；无假状态栏、无假 Home Indicator；按阶段 2「原点与窗口决策」表核对：D=1+A=1 必须有窗口全屏 + 透明状态栏，背景层从屏幕 0 绘制；D=1+A=0 必须如实记 deviation/blocked，不得用背景层或纯色伪造；D=0 不得新增假状态栏/dock
   4. **安全区与视口**：避让区高度取自运行时（`window.getWindowAvoidArea` 等）而非硬编码，且失败有回退值；前景 top padding 必须等于决策表公式（D=1+A=1 → facts Y；D=1+A=0 → Y−R；D=0+A=0 → Y；D=0+A=1 → R+Y），不得出现把绝对 y 当 padding 的混合语义；键盘避让按 `references/input-avoidance.md` 判定，触发的页面在键盘弹出后输入控件与同屏主操作必须完整可见、键盘收起后布局回位，避让量取自运行时而非写死常量
   5. **顶部碰撞**：内容与系统栏无重叠、可交互元素全部在系统栏之外；首内容屏幕 y 与决策表期望值差 ≤2vp（静态核对代码常量；截图证据留给阶段 5）
   6. **资源**：全部媒体资源**实测可解码**（用官方 `html-image-sample.mjs --image <png> --points <几个点>` 采样验证，不得只看文件存在、**不得手写解码脚本**）、尺寸在阈值内、无占位块、无文本或纯色块替代图标
   7. **路由**：`loadContent` / `main_pages.json` / 磁盘文件名三处一致；`routerMap` 与 `.navDestination(builder)` 不同时存在；注册名与 `generated-ui-manifest.registration` 一致；默认展示页未变
   8. **代码质量**：质量能力的修复结果与遗留问题
5. 执行 `arkts_check` 与最终构建，失败时正向定位并局部修复后重跑；写 `stage4/build-report.md`（命令、轮次、每次结果、最终 `exitCode`）。
6. 最终构建成功后、提交阶段完成前，必须真实运行以下响应式基线初跑，不得代写、改写或省略报告：

   ```text
   node scripts/layout-audit.mjs --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/layout-audit.json --md
   ```

   不使用 `--gate`。退出码 0 表示报告已写出；退出码 1/2 只在 `stage4/quality-audit.md` 记录审计失败与真实原因，不改变本阶段原有通过条件。退出 1/2 且工具未产出报告时，必须向同名 JSON 写入 `{ "schemaVersion":1,"status":"failed","error":{"exitCode":N,"message":"真实 stderr" } }`；这只是执行失败记录，不得填造 findings。报告 findings 仅作响应式修复参考；若读取报告后修改任何代码，必须重新执行最终构建、更新 `stage4/build-report.md` 并重跑同一命令，确保报告 `inputs[].sha256` 对应最终代码。
7. 所有 critical/major 清零、HDS 决策落实、八项审计通过、最终构建成功后调用 `stage-complete --stage 4 --result passed`；否则 blocked。

### 输入法避让审查（基线，无条件适用）

按 `references/input-avoidance.md` 第 1 节判定本 run 是否触发，在 `stage4/quality-audit.md` 追加「输入法避让」小节，并把结论作为 `audits.safeArea.checks` 的一条记录（不新增 JSON 键）：触发结论、实现路径与真实 API、源码位置、键盘弹出前后的验证方式。确认输入控件或同屏主操作被键盘遮挡判 `critical`；命中触发条件却没有结论、写死键盘高度或用固定 padding 模拟判 `major`；设备不可用记 `unverified`，不得计入 PASS。不触发时写 `not-applicable` 与判定理由，不产生 issue。本项与 `deviceScope` 无关，default / 仅直板机 / disabled 一律适用。

### 多形态可运行性审查（强制层，无条件适用）

运行 `node scripts/mandatory-audit.mjs --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/mandatory-audit.json --md`，把结果写进 `stage4-quality-audit.md` 的「多形态可运行性」小节（不新增 JSON 键）。本项与 `deviceScope` 无关，default / 仅直板机 / disabled 一律适用。**检查器只作证据记录，不阻断本阶段**：存在 critical/major 时必须原样写进报告并逐条给出处置（就地修 / 记入已知问题 / 判为检查器疑点并附代码与检查器行号），不得删除 findings；但**不得为了迎合检查器改坏实现**——禁止删除合法的重排 helper、禁止把状态驱动改成硬编码、禁止添加只写不读的状态。`not-applicable` 必须写明理由。设备不可用只能在报告里记 `unverified`；矩阵存在时检查器会核对列数声明与代码公式，不一致记 major。

## 多设备适配审查（按需执行）

仅在多设备适配已启用时在 响应式基线 layout-audit 之外并行执行一次 `node scripts/adaptation-matrix-audit.mjs --matrix <designToArktsRunDir>/adaptation-matrix.json --pages-from <designToArktsRunDir> --out <designToArktsRunDir>/adaptation-review.json --md`（SCENE-07 VAL 审查时追加 `--phase val`），保留 `adaptation-review.json` 与 `.md`。检查 schema/引用/路由/规则闭环/代码定位/no-change/降级；只进行一轮“检查 → 就地修代码 → 必要的一次复验”，findings 仍提醒建议，不新增阻断阈值、不改矩阵、不回退 currentStage。响应式基线不运行，Fast 的显式 SCENE-07 只在本阶段执行或标未验证，不伪造校准/final audit。

## 必需产物

```text
<designToArktsRunDir>/
├── hds-decision.json
├── layout-audit.json
├── layout-audit.md
└── stage4/
    ├── quality-audit.json
    ├── quality-audit.md
    └── build-report.md
```

`stage4/quality-audit.json` 至少包含：

```json
{
  "schemaVersion": 1,
  "auditedAt": "<ISO，紧邻审计写入的时钟读取（Controller 与文件写入时刻对账）>",
  "criticalIssues": [],
  "majorIssues": [],
  "minorIssues": [],
  "audits": {
    "structureAndValues": { "pass": true, "checks": [] },
    "hds": { "pass": true, "checks": [] },
    "systemUi": { "pass": true, "checks": [] },
    "safeArea": { "pass": true, "checks": [] },
    "topCollision": { "pass": true, "checks": [] },
    "resources": { "pass": true, "checks": [] },
    "routing": { "pass": true, "checks": [] },
    "codeQuality": { "pass": true, "checks": [] }
  },
  "buildResult": { "command": "<实际命令>", "exitCode": 0, "report": "stage4/build-report.md" }
}
```

## 完成条件

- `hds-decision.json.hdsRequired` 与用户偏好一致；`true` 时 ledger 有 `hmos-d2a-arkui2hds` completed，`false` 时有可审计理由且**没有**该能力的伪造记录。
- `stage4/quality-audit.json` 八项审计齐全且 `pass=true`，`criticalIssues` 与 `majorIssues` 为空数组。
- 资源审计是**实测可解码**，不是"文件存在"。
- 路由审计确认三处一致、注册方式互斥、默认页未变。
- `arkts_check` 无错误，最终构建 `exitCode=0`，`stage4/build-report.md` 与实际执行的命令和轮次一致。
- 未新增假系统 UI、未降级实现、未修改阶段 2 的五份快照文件。

通过后调用：

```text
workflow.mjs --mode stage-complete --run-dir <designToArktsRunDir> --stage 4 --result passed
```

构建无法修复、资源不可用、质量能力不可用时使用稳定 reason code 完成 blocked。