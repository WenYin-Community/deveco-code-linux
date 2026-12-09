# 04 质量检查与最终构建

## 阶段入口

读取本次成功 stage-start 返回的 todoPayloadPath，原样把 .todos 调用一次 todowrite。同步成功后才执行以下工作。正常完成后 stage-complete --stage 4 --result passed；失败使用现有稳定 reason code blocked，并保存具体原因。

按用户 hdsUsagePreference 决定是否加载 hmos-d2a-arkui2hds（references/capabilities/hmos-d2a-arkui2hds/INSTRUCTIONS.md）并完整执行；不使用 HDS 时记录依据。

检查 ArkTS、组件范式、图片真实引用、坐标/安全区、长页滚动、Index 空导航栈和历史页面保留。执行交互/HDS 改动后的最终构建，保留真实日志。

最终构建成功后、写 `stage4-report.json` 前，必须真实运行以下响应式基线初跑，不得代写、改写或省略报告：

```text
node scripts/layout-audit.mjs --pages-from <designToArktsFastRunDir> --out <designToArktsFastRunDir>/layout-audit.json --md
```

不使用 `--gate`。退出码 0 表示报告已写出；退出码 1/2 只在 `stage4-report.json` 的 `checks` 或已知限制中记录审计失败与真实原因，不改变本阶段原有通过条件。退出 1/2 且工具未产出报告时，必须向同名 JSON 写入 `{ "schemaVersion":1,"status":"failed","error":{"exitCode":N,"message":"真实 stderr" } }`；这只是执行失败记录，不得填造 findings。报告 findings 仅作响应式修复参考；若读取报告后修改任何代码，必须重新执行最终构建并重跑同一命令，确保报告 `inputs[].sha256` 对应最终代码。

写 `stage4-report.json`：status=completed、build={command,exitCode:0,success:true,completedAt}、checks、outputPath 和已知限制；同时保留 `layout-audit.json` 与 `layout-audit.md`；最终构建失败用 build_failed。

## 多设备适配审查（按需执行）

仅在多设备适配已启用时在 响应式基线 layout-audit 之外并行执行一次 `node scripts/adaptation-matrix-audit.mjs --matrix <designToArktsFastRunDir>/adaptation-matrix.json --pages-from <designToArktsFastRunDir> --out <designToArktsFastRunDir>/adaptation-review.json --md`（SCENE-07 VAL 审查时追加 `--phase val`），保留 `adaptation-review.json` 与 `.md`。检查 schema/引用/路由/规则闭环/代码定位/no-change/降级；只进行一轮“检查 → 就地修代码 → 必要的一次复验”，findings 仍提醒建议，不新增阻断阈值、不改矩阵、不回退 currentStage。响应式基线不运行，Fast 的显式 SCENE-07 只在本阶段执行或标未验证，不伪造校准/final audit。
