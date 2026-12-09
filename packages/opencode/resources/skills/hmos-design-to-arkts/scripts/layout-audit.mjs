#!/usr/bin/env node
// Responsive baseline static auditor (layout-audit).
// Contract: continuous-window responsive baseline design (section 3) and rules A-E (sections 4, 4.6).
// Rule contract: references/responsive-baseline.md (the only rule reference).
//
// Usage:
//   node scripts/layout-audit.mjs --project <projectRoot> \
//        [--pages a.ets,b.ets | --pages-from <runDir>] \
//        --out <runDir>/layout-audit.json [--md] \
//        [--rules A,B,C,D,E] [--cluster-min 2]
//        [--target-tiers lg,xl] [--suggest-fixes]
//
// Input discovery (section 3.2, shared by all six sources):
//   0) --pages (project-relative paths, comma separated)
//   1) <runDir>/stage2/generated-ui-manifest.json -> page.file
//      (figma/mastergo/lanhu/others-html/others-visual)
//   2) <runDir>/startup-page-policy.json -> targetPageFile (top level or nested, new pixso runs)
//      -> visualTargetIdentity.targetComponent.file (fallback for older pixso runs)
//   3) otherwise exit 2 and ask for --pages; stage2/generated/*.manifest.json is not a page source,
//      because its absolute paths would break determinism.
//   Project root, three levels (section 3.2): inputs-manifest.integrationSnapshot.projectRootPath
//   -> legacy top-level projectRootPath -> --project fallback.
//
// Exit codes (section 3.1):
//   0 = report written (findings may be zero)
//   1 = runtime error (file unreadable, parser crash)
//   2 = invalid input (missing argument, page list undiscoverable, project root missing)
//   During rollout, 1/2 are recorded in the stage report with their reason and do not change the
//   stage pass condition.
//
// Determinism (section 3.3): no timestamps, no absolute paths (project-relative, POSIX separators),
//   findings sorted by file -> line -> rule, JSON with 2-space indent and a trailing newline;
//   the human-readable MD report follows the same order and is part of the byte-identical check.
//
// Parser (no AST):
//   - stripArkTsComments / stripStringContents: string-aware lexer, so comments and string contents
//     never take part in a rule
//   - brace block stack: a component opening line ends with { and is pushed; if/ForEach/else push a
//     null block; } pops. A component's parent is the nearest component below it on the stack, with
//     null blocks transparent, so ForEach/if bodies are direct children of the container.
//   - inline chain absorption: after a component opening line the parentheses are balanced and the
//     trailing .attr(...) chain on that line belongs to the node. Children of a complete one-line
//     { ... } block cannot be parsed line by line (recorded as parser:oneline-block degradation);
//     among sibling components on one line only the first enters the tree
//     (recorded as parser:same-line-siblings).
//   - @Styles/@Extend indirect attributes: the definition body is parsed into a function-name ->
//     attribute map, backfilled at the use site and recorded as A:styles-indirection.

import { createHash } from "node:crypto";
import { existsSync, readFileSync, writeFileSync, readdirSync, statSync } from "node:fs";
import { basename, isAbsolute, join, relative, resolve, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const TOOL_VERSION = "1.7.0";
const RULES_VERSION = "1.4.0";
const HERE = dirname(fileURLToPath(import.meta.url));

const POSITION_MECHANISMS = [".position(", ".offset(", ".markAnchor(", ".translate("];
const SIZE_ATTRS = [".width(", ".height(", ".size(", ".constraintSize("];
const BREAKPOINT_PATTERN = /\bGridRow\b|\bBreakpointSystem\b|\bwindowWidthVp\b|\bonWindowResize\b|\bwindowSizeChange\b|\bgetWindowWidthBreakpoint\b|\b[Ww]idth[Bb]reakpoint\b|\.breakpoint\s*\(|\bbreakpoint\s*\./;
const CONTAINERS = new Set(["Stack", "Column", "Row", "Flex", "Grid", "List", "ListItem", "Swiper", "Scroll", "Tabs", "TabContent", "RelativeContainer", "NavDestination", "GridItem", "SideBarContainer", "WaterFlow", "Navigation", "Refresh", "Badge"]);
const LEAF = new Set(["Text", "Image", "Button", "Divider", "Toggle", "Checkbox", "Radio", "Progress", "Slider", "TextInput", "TextArea", "Search", "Select", "QRCode", "TextClock", "TextTimer", "Marquee", "DataPanel", "Gauge", "AlphabetIndexer", "Web", "XComponent", "RichText"]);
const FLOW_ONLY = new Set(["ForEach", "If", "Else", "LazyForEach"]);
const ALL_RULES = ["A", "B", "C", "D", "E"];

const fail = (code, message) => {
  process.stderr.write(`layout-audit: [exit ${code}] ${message}\n`);
  process.exit(code);
};

// ---------------------------------------------------------------------------
// Lexer: string-aware comment stripping and string-content stripping
// ---------------------------------------------------------------------------
function stripArkTsComments(src) {
  let out = "";
  let i = 0;
  let quote = null;
  while (i < src.length) {
    const c = src[i];
    if (quote) {
      out += c;
      if (c === "\\") { out += src[i + 1] ?? ""; i += 2; continue; }
      if (c === quote) quote = null;
      i++;
      continue;
    }
    if (c === "'" || c === '"' || c === "`") { quote = c; out += c; i++; continue; }
    if (c === "/" && src[i + 1] === "/") {
      while (i < src.length && src[i] !== "\n") { out += " "; i++; }
      continue;
    }
    if (c === "/" && src[i + 1] === "*") {
      out += "  ";
      i += 2;
      while (i < src.length && !(src[i] === "*" && src[i + 1] === "/")) {
        out += src[i] === "\n" ? "\n" : " ";
        i++;
      }
      out += "  ";
      i += 2;
      continue;
    }
    out += c;
    i++;
  }
  return out;
}

// Blank out string contents while keeping quotes and newlines, for rules such as breakpoint scanning that must read code and not copy
function stripStringContents(src) {
  let out = "";
  let i = 0;
  let quote = null;
  while (i < src.length) {
    const c = src[i];
    if (quote) {
      if (c === "\\") { out += "  "; i += 2; continue; }
      if (c === quote) { quote = null; out += c; i++; continue; }
      out += c === "\n" ? "\n" : " ";
      i++;
      continue;
    }
    if (c === "'" || c === '"' || c === "`") { quote = c; out += c; i++; continue; }
    out += c;
    i++;
  }
  return out;
}

const indentOf = (line) => line.match(/^ */)[0].length;
const parenDelta = (s) => (s.match(/\(/g) || []).length - (s.match(/\)/g) || []).length;

// Split the per-attribute .attr(...) chains out of a line (balanced parentheses)
function splitAttrChain(s) {
  const segs = [];
  let i = 0;
  while (i < s.length) {
    if (s[i] !== ".") { i++; continue; }
    const m = /^\.([A-Za-z_][A-Za-z0-9_]*)\s*\(/.exec(s.slice(i));
    if (!m) { i++; continue; }
    let depth = 1;
    let k = i + m[0].length;
    while (k < s.length && depth > 0) {
      if (s[k] === "(") depth++;
      else if (s[k] === ")") depth--;
      k++;
    }
    segs.push(s.slice(i, k));
    i = k;
  }
  return segs;
}

// Extract component calls inside a one-line block (the same token scan as splitAttrChain, best
// effort): every `Name(...)` call is recognised and absorbs its inline trailing attribute chain;
// degradation is still recorded because that path is not line-by-line parsing.
function extractOnelineChildren(node, blockContent, opens, attrs) {
  let pos = 0;
  while (pos < blockContent.length) {
    if (!/[A-Z]/.test(blockContent[pos])) { pos++; continue; }
    const om = /^([A-Z][A-Za-z0-9_]*)\s*\(/.exec(blockContent.slice(pos));
    if (!om || FLOW_ONLY.has(om[1])) { pos++; continue; }
    let d = 1;
    let k = pos + om[0].length;
    while (k < blockContent.length && d > 0) {
      if (blockContent[k] === "(") d++;
      else if (blockContent[k] === ")") d--;
      k++;
    }
    const child = { line: node.line, indent: node.indent + 2, name: om[1], text: blockContent.slice(pos, k).trim(), parent: node, path: `${node.path}/${om[1]}@${node.line}`, children: [], onelineBlock: false, sameLineSiblings: false };
    opens.push(child);
    node.children.push(child);
    let q = k;
    let chain = "";
    while (q < blockContent.length) {
      if (/^[ \t]*[A-Z][A-Za-z0-9_]*[ \t]*\(/.test(blockContent.slice(q))) break;
      chain += blockContent[q];
      q++;
    }
    const chainTrim = chain.trim();
    if (chainTrim.startsWith(".")) {
      for (const seg of splitAttrChain(chainTrim)) {
        attrs.push({ line: node.line, indent: node.indent + 4, text: seg, owner: child });
      }
    }
    pos = q > k ? q : k;
  }
}

// ---------------------------------------------------------------------------
// @Styles / @Extend 定义收集：函数名 → 属性段数组（尽力解析）
// ---------------------------------------------------------------------------
function collectStyleDefinitions(strippedSrc) {
  const defs = new Map();
  const re = /@(?:Styles|Extend)\s*(?:\(\s*[A-Za-z_][A-Za-z0-9_.]*\s*\)\s*)?(?:function\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*\(/g;
  let m;
  while ((m = re.exec(strippedSrc))) {
    const name = m[1];
    const braceStart = strippedSrc.indexOf("{", m.index + m[0].length - 1);
    if (braceStart === -1) continue;
    let depth = 0;
    let end = -1;
    for (let k = braceStart; k < strippedSrc.length; k++) {
      if (strippedSrc[k] === "{") depth++;
      else if (strippedSrc[k] === "}") { depth--; if (depth === 0) { end = k; break; } }
    }
    if (end === -1) continue;
    const body = strippedSrc.slice(braceStart + 1, end);
    const segs = splitAttrChain(body);
    if (segs.length > 0) defs.set(name, segs);
  }
  return defs;
}

// ---------------------------------------------------------------------------
// 结构层（§4.6 containerNodes / attributeChains 的实现）
// ---------------------------------------------------------------------------
function parseStructure(lines) {
  const opens = [];
  const attrs = [];
  const blockStack = [];
  let lastSignificant = null;
  const topComponent = () => {
    for (let k = blockStack.length - 1; k >= 0; k--) {
      if (blockStack[k].component) return blockStack[k].component;
    }
    return null;
  };
  let i = 0;
  while (i < lines.length) {
    const raw = lines[i];
    const trimmed = raw.trim();
    if (trimmed === "") { i++; continue; }
    const ind = indentOf(raw);

    // 属性行（跨行合并到括号配平）
    if (trimmed.startsWith(".")) {
      let text = trimmed;
      let depth = parenDelta(text);
      const startLine = i + 1;
      i++;
      while (depth > 0 && i < lines.length) {
        const nxt = lines[i].trim();
        text += " " + nxt;
        depth += parenDelta(nxt);
        i++;
      }
      // ArkTS 语义：属性链跟随紧邻的组件（行内开 → 归它；} 弹栈 → 归刚弹出的组件）。
      // 缩进是外观不是语法——按缩进匹配会在不规则缩进（如 +4 属性行）上漏归属，故不做缩进校验。
      let owner = null;
      if (lastSignificant && lastSignificant.kind === "inline-node") {
        owner = lastSignificant.node;
      } else if (lastSignificant && lastSignificant.kind === "popped") {
        owner = lastSignificant.node;
      } else {
        for (let k = opens.length - 1; k >= 0; k--) {
          const o = opens[k];
          if (o.line < startLine && (o.indent === ind - 2 || o.indent === ind)) { owner = o; break; }
        }
      }
      attrs.push({ line: startLine, indent: ind, text, owner });
      continue;
    }

    if (trimmed.startsWith("}")) {
      const popped = blockStack.pop();
      if (popped && popped.component) lastSignificant = { kind: "popped", node: popped.component };
      if (trimmed.endsWith("{")) blockStack.push({ component: null });
      i++;
      continue;
    }

    const openM = trimmed.match(/^([A-Z][A-Za-z0-9_]*)\s*\(/);
    if (openM && !FLOW_ONLY.has(openM[1])) {
      const parent = topComponent();
      const node = { line: i + 1, indent: ind, name: openM[1], text: trimmed, parent, path: `${parent?.path || "build"}/${openM[1]}@${i + 1}`, children: [], onelineBlock: false, sameLineSiblings: false };
      opens.push(node);
      if (node.parent) node.parent.children.push(node);

      // 行内尾随链：定位组件调用的闭合括号，吸收其后 .attr(…) 段归属该节点
      if (!trimmed.endsWith("{")) {
        let depth = 1;
        let k = openM[0].length; // openM[0] 以 '(' 结尾
        while (k < trimmed.length && depth > 0) {
          if (trimmed[k] === "(") depth++;
          else if (trimmed[k] === ")") depth--;
          k++;
        }
        let rest = trimmed.slice(k);
        const restTrim = rest.trimStart();
        if (restTrim.startsWith("{")) {
          // 同行完整 { … } 块：token 扫描提取块内组件调用（best-effort，降级仍登记）；跳过块后继续吸收属性链
          let d2 = 0;
          let endBlock = -1;
          for (let c = 0; c < restTrim.length; c++) {
            if (restTrim[c] === "{") d2++;
            else if (restTrim[c] === "}") { d2--; if (d2 === 0) { endBlock = c; break; } }
          }
          if (endBlock >= 0) {
            node.onelineBlock = true;
            extractOnelineChildren(node, restTrim.slice(1, endBlock), opens, attrs);
            rest = restTrim.slice(endBlock + 1);
          }
        }
        const chain = rest.trimStart();
        if (chain.startsWith(".")) {
          const segs = splitAttrChain(chain);
          for (const seg of segs) {
            attrs.push({ line: i + 1, indent: ind + 2, text: seg, owner: node });
          }
          let consumed = 0;
          for (const s of segs) consumed += s.length;
          const tail = chain.slice(consumed).trim();
          if (tail.length > 0) node.sameLineSiblings = true;
        } else if (/[A-Z][A-Za-z0-9_]*\s*\(/.test(chain)) {
          node.sameLineSiblings = true; // 同行兄弟组件：仅首个入树
        }
      }

      if (trimmed.endsWith("{")) {
        blockStack.push({ component: node });
        lastSignificant = null;
      } else {
        lastSignificant = { kind: "inline-node", node };
      }
    } else if (trimmed.endsWith("{")) {
      blockStack.push({ component: null });
      lastSignificant = null;
    }
    i++;
  }
  return { opens, attrs };
}

// ---------------------------------------------------------------------------
// 判定原语（§4.6 逐条契约）
// ---------------------------------------------------------------------------
function attrTexts(node) {
  return (node.attrs || []).map((a) => a.text);
}
function hasAttrText(node, re) {
  return attrTexts(node).some((t) => re.test(t));
}
const isPercentValue = (arg) => /^['"][0-9.]+%['"]$/.test(arg) || arg.includes("%");
const isResourceRef = (arg) => /\$r\(/.test(arg);
// 设计画布宽不是运行时页面宽度。仅识别能明确连到 Math.min(..., designWidth) 的动态封顶，
// 其他动态宽度仍走 skipped/degradation，避免把正常响应式表达式误报为缺陷。
function isDynamicDesignCanvasCap(src, arg, designWidth) {
  if (!Number.isFinite(designWidth) || designWidth <= 0) return false;
  const numberToken = String(designWidth).replace(/\./g, "\\.");
  if (new RegExp(`^Math\\.min\\([^,]+,\\s*${numberToken}\\s*\\)$`).test(arg)) return true;
  const member = arg.match(/^(?:this\.)?([A-Za-z_][A-Za-z0-9_]*)$/);
  if (!member) return false;
  return new RegExp(`(?:this\\.)?${member[1]}\\s*=\\s*Math\\.min\\([^;]+,\\s*${numberToken}\\s*\\)`).test(src);
}
// isSyntheticZeroOffset（A2）：position 与 offset 的字面量之和 x、y 均为 0
function syntheticZeroOffsets(node) {
  let sx = null, sy = null;
  for (const t of attrTexts(node)) {
    const pm = t.match(/^\.position\(\s*\{\s*x:\s*(-?[0-9.]+)\s*,\s*y:\s*(-?[0-9.]+)\s*\}\s*\)/);
    if (pm) { sx = (sx ?? 0) + Number(pm[1]); sy = (sy ?? 0) + Number(pm[2]); }
    const om = t.match(/^\.offset\(\s*\{\s*x:\s*(-?[0-9.]+)\s*,\s*y:\s*(-?[0-9.]+)\s*\}\s*\)/);
    if (om) { sx = (sx ?? 0) + Number(om[1]); sy = (sy ?? 0) + Number(om[2]); }
  }
  return sx !== null && sy !== null && sx === 0 && sy === 0;
}
// isIconLike（E3，AND）：资源名命中且两轴可解析数值均 ≤48；常量名本身不是豁免理由。
function isIconLike(node, constants = new Map(), floatMap = new Map()) {
  const nameHit = /ic_|icon|chevron|badge|_arrow/i.test(node.text || "");
  if (!nameHit) return false;
  const w = resolveNumericDimension(node, "width", constants, floatMap);
  const h = resolveNumericDimension(node, "height", constants, floatMap);
  return !!(w && h && w.value <= 48 && h.value <= 48);
}
// pageLevel 只保留结构判定：页面根 / Tabs·TabContent·NavDestination 子树 / 主内容（自身或直接子级 layoutWeight）
function subtreeHas(node, names, depth = 0) {
  if (depth > 12) return false;
  return (node.children || []).some((c) => names.includes(c.name) || subtreeHas(c, names, depth + 1));
}
function isPageLevelContainer(node) {
  if (!node.parent) return true;
  if (subtreeHas(node, ["Tabs", "TabContent", "NavDestination"])) return true;
  if (hasAttrText(node, /layoutWeight\(/)) return true;
  return (node.children || []).some((c) => hasAttrText(c, /layoutWeight\(/));
}
// B3 高度白名单（只作用于 B 高轴豁免，不参与 pageLevel）：数字高度 ∈ (40,64] 或高度常量名命中导航/底栏/表头词族
function heightWhitelistHit(node) {
  for (const t of attrTexts(node)) {
    const hm = t.match(/^\.height\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*\)/);
    if (hm && /(NAV|BAR|TAB|HEADER|TOOLBAR)/i.test(hm[1])) return true;
    const hn = t.match(/^\.height\(\s*([0-9.]+)\s*\)/);
    if (hn && Number(hn[1]) > 40 && Number(hn[1]) <= 64) return true;
  }
  return false;
}
function followsParent(node) {
  const ts = attrTexts(node);
  const w100 = ts.some((t) => /^\.width\(\s*['"]100%['"]\s*\)/.test(t));
  const h100 = ts.some((t) => /^\.height\(\s*['"]100%['"]\s*\)/.test(t));
  if (w100 && h100) return true;
  // E2 收紧：layoutWeight 主轴跟随仅在交叉轴也弹性（height 100%/百分比）或存在比例约束
  // （aspectRatio / objectFit 非失真档）时才豁免——主轴拉伸 + 交叉轴钉死的 Image 照样失真
  if (ts.some((t) => /layoutWeight\(/.test(t))) {
    const hPct = ts.some((t) => /^\.height\(\s*['"][0-9.]+%['"]\s*\)/.test(t));
    const ratio = ts.map((t) => t.match(/aspectRatio\(\s*([0-9.]+)\s*\)/)).find(Boolean);
    const fit = ts.some((t) => /objectFit\(\s*(ImageFit\.)?(Contain|Cover|ScaleDown)\b/.test(t));
    return h100 || hPct || (ratio && Number(ratio[1]) > 0) || fit;
  }
  return false;
}
function parentIsElastic(node) {
  const p = node.parent;
  if (!p) return true;
  if (hasAttrText(p, /^\.width\(\s*['"]100%['"]\s*\)/)) return true;
  if (hasAttrText(p, /^\.width\(\s*['"][0-9.]+%['"]\s*\)/)) return true;
  if (hasAttrText(p, /layoutWeight\(/)) return true;
  return !p.parent;
}
function collectNumericConstants(src) {
  const constants = new Map();
  const conflicted = new Set();
  // 只接受行首真实声明，保留单位字符串；多行字符串里的“const”不构成声明。
  const re = /^[ \t]*const\s+([A-Z][A-Z0-9_]*)\s*(?::\s*(?:number|string)\s*)?=\s*(?:([0-9.]+)|['"]\s*([0-9.]+)\s*(vp|px|fp)\s*['"])/gm;
  for (const m of src.matchAll(re)) {
    if (conflicted.has(m[1])) continue;
    if (constants.has(m[1])) { constants.delete(m[1]); conflicted.add(m[1]); continue; }
    constants.set(m[1], { value: Number(m[2] ?? m[3]), unit: m[4] || "vp" });
  }
  return constants;
}

function resolveNumericDimension(node, axis, constants, floatMap) {
  const direct = attrTexts(node).map((t) => t.match(new RegExp(`^\\.${axis}\\((.*)\\)$`, "s"))).find(Boolean);
  const size = attrTexts(node).map((t) => t.match(/^\.size\((.*)\)$/s)).find(Boolean);
  const key = size && size[1].match(new RegExp(`${axis}:\\s*([^,}]+)`));
  const arg = direct?.[1]?.trim() || key?.[1]?.trim();
  if (!arg || isPercentValue(arg) || /layoutWeight\(/.test(arg)) return null;
  if (/^[0-9.]+$/.test(arg)) return { value: Number(arg), source: "literal" };
  const unit = arg.match(/^['"]\s*([0-9.]+)\s*(vp|px|fp)\s*['"]$/);
  if (unit) return { value: Number(unit[1]), source: `unit-${unit[2]}` };
  if (constants.has(arg)) return { ...constants.get(arg), source: "constant" };
  const resource = arg.match(/^\$r\(\s*['"]app\.float\.([A-Za-z0-9_]+)['"]\s*\)$/);
  if (resource && floatMap.has(resource[1])) return { value: floatMap.get(resource[1]), source: "float-resource" };
  return null;
}

function fixedColumnsTemplate(node) {
  for (const t of attrTexts(node)) {
    const m = t.match(/columnsTemplate\(\s*['"](1fr(?: 1fr)*)['"]\s*\)/);
    if (m) return { template: m[1], columns: m[1].split(" ").length };
  }
  if (attrTexts(node).some((t) => /columnsTemplate\(/.test(t) && !/['"]1fr/.test(t))) return { degraded: true };
  return null;
}

// ---------------------------------------------------------------------------
// $r float 资源解析（B）：<projectRoot>/**/element/float.json（数组 {name,value} 或对象映射）
// ---------------------------------------------------------------------------
function loadFloatResources(projectRoot) {
  const map = new Map();
  const walk = (dir, depth) => {
    if (depth > 8) return;
    let entries;
    try { entries = readdirSync(dir); } catch { return; }
    for (const e of entries) {
      const p = join(dir, e);
      let st;
      try { st = statSync(p); } catch { continue; }
      if (st.isDirectory()) {
        if (e === "node_modules" || e === ".git" || e === "build") continue;
        walk(p, depth + 1);
      } else if (e === "float.json") {
        try {
          const j = JSON.parse(readFileSync(p, "utf8"));
          const rows = Array.isArray(j?.float) ? j.float : null;
          if (rows) {
            for (const r of rows) {
              if (r?.name && r?.value !== undefined) {
                const v = Number(String(r.value).replace(/vp$/, ""));
                if (Number.isFinite(v)) map.set(r.name, v);
              }
            }
          } else if (j && typeof j === "object") {
            for (const [name, val] of Object.entries(j.float || j)) {
              const v = typeof val === "number" ? val : Number(String(val?.value ?? val).replace(/vp$/, ""));
              if (Number.isFinite(v)) map.set(name, v);
            }
          }
        } catch { /* 单个 float.json 损坏不阻塞整体 */ }
      }
    }
  };
  walk(projectRoot, 0);
  return map;
}

// ---------------------------------------------------------------------------
// 审计单文件（A–E 全规则）
// ---------------------------------------------------------------------------
function auditFile(absPath, relPath, options, floatMap, counters) {
  let src;
  try { src = readFileSync(absPath, "utf8"); } catch (e) { fail(1, `cannot read page file: ${relPath} (${e.message})`); }
  const stripped = stripArkTsComments(src);
  const numericConstants = collectNumericConstants(stripped);
  const lines = stripped.split(/\r?\n/);
  const { opens, attrs } = parseStructure(lines);
  const degradations = [];

  // @Styles/@Extend 间接属性回填：应用处展开定义体属性段并登记 degradation
  const styleDefs = collectStyleDefinitions(stripped);
  if (styleDefs.size > 0) {
    // 只遍历原始应用点；回填段不再触发展开，避免互引定义导致 attrs 无限增长。
    for (const a of [...attrs]) {
      const m = a.text.match(/^\.([A-Za-z_][A-Za-z0-9_]*)\s*\(/);
      if (!m || !styleDefs.has(m[1])) continue;
      const segs = styleDefs.get(m[1]);
      if (!a.owner) {
        degradations.push(`parser:styles-no-owner:${m[1]}@${a.line}`);
        continue;
      }
      for (const seg of segs) {
        attrs.push({ line: a.line, indent: a.indent, text: seg, owner: a.owner, viaStyles: m[1] });
      }
      degradations.push(`A:styles-indirection:${m[1]}@${a.line}（回解析 ${segs.length} 段）`);
    }
  }

  // 解析层降级登记：同行块 / 同行兄弟
  for (const node of opens) {
    if (node.onelineBlock) degradations.push(`parser:oneline-block:${node.line}（同行块子节点未逐行解析）`);
    if (node.sameLineSiblings) degradations.push(`parser:same-line-siblings:${node.line}（仅首个同行组件入树）`);
  }

  for (const node of opens) {
    node.attrs = attrs.filter((a) => a.owner === node);
  }
  const attrsByOwner = new Map();
  for (const a of attrs) {
    if (!a.owner) continue;
    if (!attrsByOwner.has(a.owner)) attrsByOwner.set(a.owner, []);
    attrsByOwner.get(a.owner).push(a);
  }

  const findings = [];
  const skipped = { A: 0, B: 0, C: 0, D: 0, E: 0 };
  const advisory = { pinnedHeightDimensions: 0, smallWidthDimensions: 0, pairPositionClusters: 0 };

  // ---- 原始指标（按应用节点去重；@Styles 定义与回填不双计） ----
  const countUsage = (pattern) => new Set(attrs.filter((a) => a.owner && pattern.test(a.text)).map((a) => `${a.owner.line}:${a.line}:${a.text}`)).size;
  const raw = {
    positionCalls: countUsage(/^\.position\(/),
    offsetCalls: countUsage(/^\.offset\(/),
    markAnchorCalls: countUsage(/^\.markAnchor\(/),
    translateCalls: countUsage(/^\.translate\(/),
    layoutWeightAll: attrs.filter((a) => /layoutWeight\(/.test(a.text)).length,
    width100: attrs.filter((a) => /^\.width\(\s*['"]100%['"]\s*\)/.test(a.text)).length,
  };

  // RelativeContainer alignRules：已知边界，降级登记（不判 failure）
  const alignRulesUses = attrs.filter((a) => /alignRules\(/.test(a.text)).length;
  if (alignRulesUses > 0) degradations.push(`alignRules:${alignRulesUses}(RelativeContainer 定位语义未判定)`);

  // ---- A：聚簇绝对定位（§4.1）----
  if (options.rules.includes("A")) {
    const positionedChildren = new Map();
    for (const a of attrs) {
      const mech = POSITION_MECHANISMS.find((m) => a.text.startsWith(m));
      if (!mech) continue;
      const owner = a.owner;
      if (!owner) { skipped.A++; continue; }
      const arg = a.text.slice(mech.length);
      if (isPercentValue(arg) || (isResourceRef(arg) && !/app\.float\./.test(arg))) continue; // A3
      if (syntheticZeroOffsets(owner)) continue; // A2（合成零偏移）
      const parent = owner.parent;
      if (!parent) { skipped.A++; continue; }
      if (!positionedChildren.has(parent)) positionedChildren.set(parent, []);
      positionedChildren.get(parent).push({ node: owner, attr: a });
    }
    for (const [parent, kids] of positionedChildren) {
      if (kids.length < options.clusterMin) {
        if (kids.length === 2) advisory.pairPositionClusters++;
        continue; // A1：低于聚簇阈值时只留密度指标
      }
      const xs = new Set();
      let expressionPositioned = false;
      for (const k of kids) {
        const m = k.attr.text.match(/x:\s*([^,}]+)/);
        if (!m) { expressionPositioned = true; continue; }
        const tok = m[1].trim();
        if (tok === "0") continue;
        if (!/^[-0-9.]+$/.test(tok)) { if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(tok)) { expressionPositioned = true; continue; } }
        xs.add(tok);
      }
      const distinctX = xs.size;
      let severity = kids.length >= 4 || distinctX >= 2 ? "high" : "medium";
      // A4（纯叠层对：全部子节点 x、y 字面量完全相同）
      const xyTokens = kids.map((k) => (k.attr.text.match(/\{[^}]*\}/) || [""])[0]);
      if (xyTokens.length > 1 && xyTokens.every((t) => t === xyTokens[0])) severity = "low";
      // A5（装饰性角标簇：≤4 个子项、全部叶子 AND 数字宽高 ≤64 或图标口径）——常量名尺寸不可解析、不豁免
      const a5 = kids.length <= 4 && kids.every((k) => {
        if (!LEAF.has(k.node.name)) return false;
        if (isIconLike(k.node, numericConstants, floatMap)) return true;
        const ts = attrTexts(k.node);
        const w = ts.map((t) => t.match(/^\.width\(\s*([0-9.]+)\s*\)/)).find(Boolean);
        const h = ts.map((t) => t.match(/^\.height\(\s*([0-9.]+)\s*\)/)).find(Boolean);
        return !!(w && h && Number(w[1]) <= 64 && Number(h[1]) <= 64);
      });
      if (a5) severity = "low";
      findings.push({
        rule: "A", severity, file: relPath, line: kids[0].attr.line,
        evidence: kids[0].attr.text.slice(0, 160),
        detail: { clusterSize: kids.length, parent: parent.name, parentLine: parent.line, parentNodePath: parent.path, distinctX, zeroOffset: false, expressionPositioned, exemptionHit: severity === "low" ? (a5 ? "A5" : "A4") : null, childNodeLines: kids.slice(0, 25).map((k) => k.node.line) },
        exemptionsChecked: ["A1", "A2", "A3", "A4", "A5"],
      });
    }
  }

  // ---- B：钉死尺寸（§4.2）----
  if (options.rules.includes("B")) {
    for (const a of attrs) {
      const hits = [];
      const wm = a.text.match(/^\.width\((.*)\)$/s);
      const hm = a.text.match(/^\.height\((.*)\)$/s);
      const sm = a.text.match(/^\.size\((.*)\)$/s);
      const cm = a.text.match(/^\.constraintSize\((.*)\)$/s);
      if (wm) hits.push({ axis: "width", arg: wm[1].trim(), source: "bare" });
      if (hm) hits.push({ axis: "height", arg: hm[1].trim(), source: "bare" });
      if (sm) {
        const w = sm[1].match(/width:\s*([^,}]+)/);
        const h = sm[1].match(/height:\s*([^,}]+)/);
        if (w) hits.push({ axis: "width", arg: w[1].trim(), source: "size" });
        if (h) hits.push({ axis: "height", arg: h[1].trim(), source: "size" });
      }
      if (cm) {
        // 全局正则逐键评估：minWidth/maxWidth/minHeight/maxHeight 全部提取（双键不再只取首个）
        for (const km of cm[1].matchAll(/(minWidth|maxWidth|minHeight|maxHeight):\s*([^,}]+)/g)) {
          hits.push({ axis: km[1].endsWith("Width") ? "width" : "height", arg: km[2].trim(), source: "constraint", key: km[1] });
        }
      }
      if (hits.length === 0) continue; // 非尺寸属性不计 skipped
      const owner = a.owner;
      if (!owner) { skipped.B += hits.length; continue; } // 无主尺寸属性才计入 B 的 skipped
      if (!CONTAINERS.has(owner.name)) continue; // B1（叶子豁免）
      for (const hit of hits) {
        const pageLevel = isPageLevelContainer(owner);
        let literal = null;
        let designCanvasCap = false;
        const num = hit.arg.match(/^([0-9.]+)$/);
        if (num) literal = Number(num[1]);
        else {
          const unit = hit.arg.match(/^['"]\s*([0-9.]+)\s*(vp|px|fp)\s*['"]$/);
          if (unit) {
            literal = Number(unit[1]);
            if (unit[2] === "px") degradations.push(`B:px-unit:${a.line}（vp 换算依赖 density，按字面值计）`);
          } else {
            const res = hit.arg.match(/^\$r\(\s*['"]app\.float\.([A-Za-z0-9_]+)['"]\s*\)$/);
            if (res) {
              if (floatMap.has(res[1])) literal = floatMap.get(res[1]);
              else { skipped.B++; degradations.push(`B:unresolved-float:${res[1]}:${a.line}`); continue; }
            } else if (isPercentValue(hit.arg) || hit.arg === "'auto'" || hit.arg === '"auto"') continue; // B2
            else if (pageLevel && hit.axis === "width" && isDynamicDesignCanvasCap(stripped, hit.arg, options.designWidth)) {
              literal = options.designWidth;
              designCanvasCap = true;
            } else { skipped.B++; degradations.push(`B:unresolvable-arg:${hit.arg}:${a.line}`); continue; }
          }
        }
        // literal-0 跳过仅适用裸 .width(0)（无语义占位）；min/max 键与 .size 键不适用
        if (hit.axis === "width" && literal === 0 && hit.source === "bare") continue;
        // 宽档适配不要求高轴随窗口宽度拉伸；高轴与小尺寸只留指标，不当缺陷。
        if (hit.axis === "height" && hit.source === "bare") { advisory.pinnedHeightDimensions++; continue; }
        if (pageLevel && hit.axis === "width" && literal === options.designWidth) designCanvasCap = true;
        if (hit.axis === "width" && hit.source === "bare" && !pageLevel && literal <= 64) { advisory.smallWidthDimensions++; continue; }
        const severity = pageLevel ? "high" : "medium";
        findings.push({
          rule: "B", severity, file: relPath, line: a.line,
          evidence: a.text.slice(0, 160),
          detail: { container: owner.name, containerLine: owner.line, containerNodePath: owner.path, axis: hit.axis, literal, pageLevel, designCanvasCap },
          exemptionsChecked: ["B1", "B2", "B3", "B4"],
        });
      }
    }
  }

  // ---- C：弹性分配缺失（§4.3）----
  if (options.rules.includes("C")) {
    for (const parent of opens) {
      const pageLevel = isPageLevelContainer(parent);
      if (!(parent.name === "Row" || parent.name === "Flex" || (parent.name === "Column" && pageLevel))) continue;
      const kids = parent.children || [];
      if (kids.length < 2) continue; // C3
      // 整行已跟随且两端/均匀展开：子项保持固有尺寸不等于弹性分配缺失。
      const horizontalDistribution = parent.name === "Row" || (parent.name === "Flex" && !/direction:\s*FlexDirection\.(Column|ColumnReverse)/.test(parent.text) && !hasAttrText(parent, /direction:\s*FlexDirection\.(Column|ColumnReverse)/));
      if (horizontalDistribution && hasAttrText(parent, /^\.width\(\s*['"]100%['"]\s*\)/) && hasAttrText(parent, /justifyContent\(\s*FlexAlign\.SpaceBetween/)) {
        advisory.spaceBetweenRows = (advisory.spaceBetweenRows || 0) + 1;
        continue;
      }
      let flex = false;
      const evasionSuspect = [];
      for (const k of kids) {
        if (k.name === "Blank") { flex = true; break; } // Blank 在主轴自动填充剩余空间，本身即是弹性分配
        const lw = attrTexts(k).map((t) => t.match(/layoutWeight\(\s*([0-9.]+)\s*\)/)).find(Boolean);
        if (lw) {
          if (Number(lw[1]) > 0.1) { flex = true; break; }
          evasionSuspect.push({ nodeLine: k.line, kind: "layoutWeight-token" });
          continue;
        }
        const pct = attrTexts(k).map((t) => t.match(/^\.width\(\s*['"]([0-9.]+)%['"]\s*\)/)).find(Boolean);
        if (pct) {
          if (Number(pct[1]) >= 5) { flex = true; break; }
          evasionSuspect.push({ nodeLine: k.line, kind: "percent-token" });
        }
        // C2 收紧口径：Grid 子项带 1fr columnsTemplate 且自身宽度弹性（100% / ≥25% / layoutWeight）才视为行内弹性分配
        if (k.name === "Grid" && fixedColumnsTemplate(k) && (
          hasAttrText(k, /^\.width\(\s*['"]100%['"]\s*\)/) ||
          hasAttrText(k, /^\.width\(\s*['"](?:2[5-9]|[3-9][0-9])%['"]\s*\)/) ||
          hasAttrText(k, /layoutWeight\(/)
        )) { flex = true; break; }
      }
      if (flex) continue;
      // C1（header 行：数字高度 ≤56、子项全叶子且 ≤6 个）
      const hNum = attrTexts(parent).map((t) => t.match(/^\.height\(\s*([0-9.]+)\s*\)/)).find(Boolean);
      const allLeaf = kids.every((k) => LEAF.has(k.name));
      if (hNum && Number(hNum[1]) <= 56 && allLeaf && kids.length <= 6) continue;
      findings.push({
        rule: "C", severity: pageLevel ? "high" : "medium", file: relPath, line: parent.line,
        evidence: `${parent.name}() { … }（${kids.length} 子项，无实质弹性）`,
        detail: { container: parent.name, containerLine: parent.line, containerNodePath: parent.path, children: kids.length, flexChildren: 0, percentChildren: 0, evasionSuspect: evasionSuspect.length ? evasionSuspect : null },
        exemptionsChecked: ["C1", "C2", "C3", "C4"],
      });
    }
  }

  // ---- D：密度不升级（§4.4）----
  if (options.rules.includes("D")) {
    const noImports = lines.filter((l) => !/^\s*import\s/.test(l)).join("\n"); // 死 import 不构成「使用」
    const codeForBreakpoints = stripStringContents(noImports); // 字符串内容（如文案里的 'lg'）不构成「使用」
    const hasBreakpoint = BREAKPOINT_PATTERN.test(codeForBreakpoints);
    const densityTargeted = !options.targetTiers || options.targetTiers.length === 0 || options.targetTiers.some((tier) => tier === "lg" || tier === "xl");
    for (const g of opens.filter((o) => o.name === "Grid")) {
      const tpl = fixedColumnsTemplate(g);
      if (!tpl) continue;
      if (tpl.degraded) { skipped.D++; degradations.push(`D:columnsTemplate-degraded:${g.line}`); continue; }
      if (tpl.columns === 1) continue; // 单列语义列表页豁免
      if (!densityTargeted) {
        skipped.D++;
        degradations.push(`D:target-tier-unproven:${g.line}（未提供 facts/显式目标档位，不把固定列数当缺陷）`);
        continue;
      }
      if (hasBreakpoint) continue;
      findings.push({
        rule: "D", severity: "medium", file: relPath, line: g.line,
        evidence: `.columnsTemplate('${tpl.template}')`,
        detail: { gridColumns: tpl.columns, columnsTemplate: tpl.template, breakpointBranches: 0 },
        exemptionsChecked: ["D-lg-only", "D-single-column", "D-column-table"],
      });
    }
  }

  // ---- E：比例失真（§4.5）----
  if (options.rules.includes("E")) {
    for (const o of opens.filter((o) => o.name === "Image")) {
      const ts = attrTexts(o);
      const ratio = ts.map((t) => t.match(/aspectRatio\(\s*([0-9.]+)\s*\)/)).find(Boolean);
      if (ratio && Number(ratio[1]) > 0) continue; // E1a：0 不是有效比例约束
      if (ts.some((t) => /aspectRatio\(/.test(t) && !ratio)) degradations.push(`E:aspectRatio-unresolved:${o.line}`);
      if (ts.some((t) => /objectFit\(\s*(ImageFit\.)?(Contain|Cover|ScaleDown)\b/.test(t))) continue; // E1b：Fill/None 是失真源，不豁免
      if (followsParent(o)) continue; // E2
      if (isIconLike(o, numericConstants, floatMap)) continue; // E3（AND，含可解析常量）
      const dimensionResolution = {
        width: resolveNumericDimension(o, "width", numericConstants, floatMap),
        height: resolveNumericDimension(o, "height", numericConstants, floatMap),
      };
      if (/ic_|icon|chevron|badge|_arrow/i.test(o.text || "") && (!dimensionResolution.width || !dimensionResolution.height)) {
        degradations.push(`E:unresolved-dimension:${o.line}（图标名命中但宽高不是可解析数值，保留候选）`);
      }
      if (!parentIsElastic(o)) continue; // 父容器宽度无弹性 → 无拉伸风险
      findings.push({
        rule: "E", severity: "medium", file: relPath, line: o.line,
        evidence: (o.text || "").slice(0, 160),
        detail: { imageLine: o.line, aspectRatio: false, objectFit: false, followParent: false, iconLike: false, dimensionResolution, resolutionPending: !dimensionResolution.width || !dimensionResolution.height },
        exemptionsChecked: ["E1", "E2", "E3"],
      });
    }
  }

  findings.sort((x, y) => (x.file === y.file ? x.line - y.line : x.file < y.file ? -1 : 1) || (x.rule < y.rule ? -1 : 1));
  return {
    relPath, lines: lines.length,
    sha256: createHash("sha256").update(readFileSync(absPath)).digest("hex"),
    raw, findings, skipped, degradations,
    advisory: { positionMechanismDensity: raw.positionCalls + raw.offsetCalls + raw.markAnchorCalls + raw.translateCalls, ...advisory },
  };
}

// ---------------------------------------------------------------------------
// 输入发现与工程根（§3.2）
// ---------------------------------------------------------------------------
function readJsonOrNull(p, label) {
  if (!existsSync(p)) return null;
  try { return JSON.parse(readFileSync(p, "utf8")); } catch (e) { fail(2, `${label} is not valid JSON: ${p}`); }
}
function discoverPages(runDir) {
  const manifest = readJsonOrNull(join(runDir, "stage2", "generated-ui-manifest.json"), "generated-ui-manifest");
  if (manifest) {
    const file = manifest?.page?.file;
    if (typeof file === "string" && file.length > 0) {
      return { pages: [file], source: "stage2/generated-ui-manifest.json:page.file" };
    }
    fail(2, `generated-ui-manifest exists but page.file is missing; pass --pages explicitly (runDir: ${runDir})`);
  }
  const policy = readJsonOrNull(join(runDir, "startup-page-policy.json"), "startup-page-policy");
  if (policy) {
    // 磁盘实测（D2CTest 9 run）：targetPageFile 等 startupPagePolicy 字段位于 run 根文件的顶层；
    // 兼容嵌套形态（policy.startupPagePolicy.targetPageFile）作防御。
    const t = [policy?.startupPagePolicy?.targetPageFile, policy?.targetPageFile]
      .find((v) => typeof v === "string" && v.length > 0);
    if (t) {
      return { pages: [t], source: "startup-page-policy.json:targetPageFile" };
    }
    const v = policy?.visualTargetIdentity?.targetComponent?.file;
    if (typeof v === "string" && v.length > 0) {
      return { pages: [v], source: "startup-page-policy.json:visualTargetIdentity.targetComponent.file" };
    }
  }
  fail(2, `cannot discover pages from runDir (no usable generated-ui-manifest or startup-page-policy); pass --pages explicitly (runDir: ${runDir})`);
}
function resolveProjectRoot(runDir, explicitProject) {
  if (runDir) {
    const im = readJsonOrNull(join(runDir, "inputs-manifest.json"), "inputs-manifest");
    const p1 = im?.integrationSnapshot?.projectRootPath;
    if (typeof p1 === "string" && p1.length > 0) {
      const root = isAbsolute(p1) ? p1 : resolve(runDir, p1);
      if (existsSync(root)) return { root, source: "integrationSnapshot" };
    }
    const p2 = im?.projectRootPath;
    if (typeof p2 === "string" && p2.length > 0) {
      const root = isAbsolute(p2) ? p2 : resolve(runDir, p2);
      if (existsSync(root)) return { root, source: "legacy-top-level" };
    }
  }
  if (explicitProject) {
    const root = resolve(explicitProject);
    if (existsSync(root)) return { root, source: "--project" };
    fail(2, `--project root does not exist: ${explicitProject}`);
  }
  fail(2, "no locked project root (integrationSnapshot / legacy top-level) and no --project fallback; with --pages-from the runDir must contain inputs-manifest.json");
}
const isIndexHost = (p) => basename(p) === "Index.ets";

// ---------------------------------------------------------------------------
// 报告组装（确定性：稳定排序、相对路径、无时间戳）
// ---------------------------------------------------------------------------
// ---------------------------------------------------------------------------
// 修复建议（--suggest-fixes）：由 rule + detail 确定性推导，不调用任何模型。
// 只给方向与最小代码片段，不自动改文件——「判据由脚本算，agent 只修」的延伸：
// 脚本把「怎么修」也算出来，agent 照单决定采纳与否。误报风险由 agent 在修复时判断。
// ---------------------------------------------------------------------------
function suggestFix(f) {
  const d = f.detail || {};
  const at = `${f.file}:${f.line}`;
  if (f.rule === "A") {
    return {
      action: "decompose-absolute-cluster",
      summary: `父容器 ${d.parent}（行 ${d.parentLine}）内 ${d.clusterSize} 个子节点用定位机制钉死。排列类子节点改用 Row/Column 弹性布局，仅真实重叠（角标/叠层）保留 Stack 相对定位。`,
      patch: { target: at, after: "排列子节点移出 .position()/.offset()，改 Row/Column 流式布局 + width('100%')/layoutWeight；叠层角标留在 Stack 内用相对锚定。" },
    };
  }
  if (f.rule === "B") {
    if (d.designCanvasCap) {
      return {
        action: "remove-design-canvas-cap",
        summary: `${d.container}（行 ${d.containerLine}）把设计画布宽 ${d.literal}vp 当成运行时页面宽度。设计稿宽度只用于归一化；移除整页封顶，按内容采用弹性扩展、阅读性限宽、网格换列或独立区段重排。`,
        patch: { target: at, after: "移除设计稿宽度封顶；窄屏保持弹性，宽屏按内容选择阅读性限宽、网格换列或区段重排，不使用 Math.min(windowWidth, 设计稿宽度)。" },
      };
    }
    if (d.axis === "height") {
      return {
        action: "review-height-constraint",
        summary: `${d.container}（行 ${d.containerLine}）高轴被 constraintSize 钉死 ${d.literal}vp。高轴通常不需随窗口宽度拉伸，确认该限高是否设计必需；非必需则移除。`,
        patch: { target: at, after: "确认是否为设计必需的固定高；否则移除该 constraintSize 高轴约束。" },
      };
    }
    return {
      action: "elastic-width",
      summary: `${d.container}（行 ${d.containerLine}）宽轴钉死 ${d.literal}vp${d.pageLevel ? "（页面级容器）" : ""}。先判断是否为图标、按钮、胶囊等固定视觉单元：是则可保留并说明；否则改为弹性宽度。页面级限宽必须来自阅读或区段语义，不能直接沿用设计稿宽度。`,
      patch: { target: at, before: `.width(${d.literal})`, after: d.pageLevel ? "优先弹性宽度；确需限宽时按内容语义另定 maxWidth，不把设计稿宽度或原固定值当作通用上限。" : "固定视觉单元可保留；需要弹性时改 .width('100%')，或给主内容子项 .layoutWeight(1)。" },
    };
  }
  if (f.rule === "C") {
    return {
      action: "add-flex-distribution",
      summary: `${d.container}（行 ${d.containerLine}）含 ${d.children} 个子项但无实质弹性。两端/区段行加 width('100%') + justifyContent(FlexAlign.SpaceBetween)；或给主内容子项加 layoutWeight(1) 填满剩余空间。`,
      patch: { target: at, after: "两端行：.width('100%').justifyContent(FlexAlign.SpaceBetween)；或主内容子项：.layoutWeight(1)。" },
    };
  }
  if (f.rule === "D") {
    return {
      action: "responsive-columns",
      summary: `Grid 固定 ${d.gridColumns} 列（columnsTemplate '${d.columnsTemplate}'）且无断点。默认连续窗口下按内容最小宽度提升列数（如 sm ${d.gridColumns} 列 / lg ${d.gridColumns * 2} 列），不要求用户声明设备。`,
      patch: { target: at, after: "用 BreakpointSystem/GridRow 按档位切换 columnsTemplate，宽档增加列数。" },
    };
  }
  if (f.rule === "E") {
    return {
      action: "preserve-aspect-ratio",
      summary: `Image（行 ${d.imageLine}）无有效 aspectRatio/objectFit 且父容器弹性，宽档下可能拉伸失真。按固有宽高比加 aspectRatio(w/h)，或 objectFit(ImageFit.Cover) 保持比例。`,
      patch: { target: at, after: ".aspectRatio(固有宽/高) 或 .objectFit(ImageFit.Cover)；图标类（≤48vp）可忽略。" },
    };
  }
  return { action: "review", summary: "人工复核该候选。", patch: { target: at } };
}

function buildReport(files, projectLabel, rootSource, options) {
  const findings = files.flatMap((f) => f.findings.map((finding) => ({ ...finding, validation: { status: "static-only" } })));
  const suppressed = [];
  findings.sort((x, y) => (x.file === y.file ? x.line - y.line : x.file < y.file ? -1 : 1) || (x.rule < y.rule ? -1 : 1));
  suppressed.sort((x, y) => (x.file === y.file ? x.line - y.line : x.file < y.file ? -1 : 1) || (x.rule < y.rule ? -1 : 1));
  if (options.suggestFixes) for (const f of findings) f.suggestedFix = suggestFix(f);
  const perRule = {};
  for (const r of ALL_RULES) {
    const rs = findings.filter((f) => f.rule === r);
    perRule[r] = {
      findings: rs.length,
      high: rs.filter((f) => f.severity === "high").length,
      medium: rs.filter((f) => f.severity === "medium").length,
      low: rs.filter((f) => f.severity === "low").length,
      candidates: rs.length + suppressed.filter((f) => f.rule === r).length,
      confirmed: rs.filter((f) => f.validation?.status === "confirmed").length,
      pending: rs.filter((f) => f.validation?.status?.startsWith("pending")).length,
      suppressed: suppressed.filter((f) => f.rule === r).length,
      skipped: files.reduce((s, f) => s + (f.skipped[r] || 0), 0),
    };
  }
  return {
    schemaVersion: 1,
    tool: "layout-audit",
    toolVersion: TOOL_VERSION,
    rulesVersion: RULES_VERSION,
    project: projectLabel,
    projectRootSource: rootSource,
    inputs: files.map((f) => ({ file: f.relPath, sha256: f.sha256, lines: f.lines })),
    evidenceValidation: { status: "not-provided" },
    findings,
    suppressed,
    summary: {
      perRule,
      advisory: {
        positionMechanismDensity: files.reduce((s, f) => s + f.advisory.positionMechanismDensity, 0),
        pinnedHeightDimensions: files.reduce((s, f) => s + f.advisory.pinnedHeightDimensions, 0),
        smallWidthDimensions: files.reduce((s, f) => s + f.advisory.smallWidthDimensions, 0),
        pairPositionClusters: files.reduce((s, f) => s + f.advisory.pairPositionClusters, 0),
        spaceBetweenRows: files.reduce((s, f) => s + (f.advisory.spaceBetweenRows || 0), 0),
      },
      inputsScanned: files.length,
      parseDegraded: files.reduce((s, f) => s + f.degradations.length, 0),
      degradations: files.flatMap((f) => f.degradations.map((d) => `${f.relPath}:${d}`)).sort(),
    },
  };
}
function renderMd(report) {
  const lines = [];
  lines.push(`# layout-audit report`);
  lines.push(``);
  lines.push(`- tool: layout-audit@${report.toolVersion} (rules ${report.rulesVersion})`);
  lines.push(`- project: ${report.project} (root source: ${report.projectRootSource})`);
  lines.push(`- inputs: ${report.inputs.length}`);
  for (const i of report.inputs) lines.push(`  - ${i.file} (${i.lines} lines, sha256 ${i.sha256.slice(0, 12)}…)`);
  lines.push(`- findings: ${report.findings.length}`);
  lines.push(`- evidence validation: ${report.evidenceValidation.status}`);
  lines.push(`- suppressed by region evidence: ${report.suppressed.length}`);
  lines.push(``);
  for (const r of ALL_RULES) {
    const p = report.summary.perRule[r];
    lines.push(`## ${r} — ${p.findings} findings (high ${p.high} / medium ${p.medium} / low ${p.low} / skipped ${p.skipped})`);
    lines.push(``);
    for (const f of report.findings.filter((x) => x.rule === r)) {
      lines.push(`- [${f.severity}] ${f.file}:${f.line} — ${f.evidence}`);
    }
    lines.push(``);
  }
  if (report.suppressed.length) {
    lines.push(`## suppressed (${report.suppressed.length})`);
    lines.push(``);
    for (const f of report.suppressed) lines.push(`- [${f.severity}] ${f.rule} ${f.file}:${f.line} — ${f.validation.status}（${f.validation.regionId}）`);
    lines.push(``);
  }
  const withFix = report.findings.filter((f) => f.suggestedFix);
  if (withFix.length) {
    lines.push(`## 修复建议（--suggest-fixes，${withFix.length} 条；建议供 agent 参考，不自动改码）`);
    lines.push(``);
    for (const f of withFix) {
      lines.push(`- [${f.severity}] ${f.rule} ${f.file}:${f.line}`);
      lines.push(`  ${f.suggestedFix.summary}`);
      if (f.suggestedFix.patch?.after) lines.push(`  改法：${f.suggestedFix.patch.after}`);
    }
    lines.push(``);
  }
  if (report.summary.degradations.length) {
    lines.push(`## degradations (${report.summary.parseDegraded})`);
    lines.push(``);
    for (const d of report.summary.degradations) lines.push(`- ${d}`);
    lines.push(``);
  }
  lines.push(`## advisory`);
    lines.push(``);
  lines.push(`- positionMechanismDensity: ${report.summary.advisory.positionMechanismDensity}`);
  lines.push(``);
  return lines.join("\n") + "\n";
}

// ---------------------------------------------------------------------------
// CLI
// ---------------------------------------------------------------------------
function readArg(name) {
  const i = process.argv.indexOf(`--${name}`);
  if (i === -1) return null;
  const v = process.argv[i + 1];
  if (v === undefined || v.startsWith("--")) fail(2, `missing value for --${name}`);
  return v;
}

const main = () => {
  const outPath = readArg("out");
  const pagesArg = readArg("pages");
  const runDirArg = readArg("pages-from");
  const projectArg = readArg("project");
  const mdFlag = process.argv.includes("--md");
  const rulesArg = readArg("rules");
  const clusterMin = Number(readArg("cluster-min") || "2");
  if (!Number.isFinite(clusterMin) || clusterMin < 1) fail(2, `invalid --cluster-min`);
  const rules = rulesArg ? rulesArg.split(",").map((s) => s.trim().toUpperCase()) : ALL_RULES;
  for (const r of rules) if (!ALL_RULES.includes(r)) fail(2, `unknown rule: ${r}`);
  const targetTiers = (readArg("target-tiers") || "").split(",").map((s) => s.trim()).filter(Boolean);
  for (const tier of targetTiers) if (!["sm", "md", "lg", "xl"].includes(tier)) fail(2, `unknown target tier: ${tier}`);
  if (!outPath) fail(2, "--out is required (audit report path)");
  if (!pagesArg && !runDirArg) fail(2, "pass --pages or --pages-from");

  const { root, source } = resolveProjectRoot(runDirArg ? resolve(runDirArg) : null, projectArg);
  let pages;
  if (pagesArg) {
    pages = pagesArg.split(",").map((s) => s.trim()).filter(Boolean);
  } else {
    pages = discoverPages(resolve(runDirArg)).pages;
  }
  pages = pages.filter((p) => !isIndexHost(p));
  if (pages.length === 0) fail(2, "no pages to audit (all resolved to the Index.ets host page?)");

  const viewportSpec = runDirArg ? readJsonOrNull(join(resolve(runDirArg), "viewport-boundary-spec.json"), "viewport-boundary-spec") : null;
  const designWidthCandidate = Number(viewportSpec?.logicalCanvas?.width);
  const designWidth = Number.isFinite(designWidthCandidate) && designWidthCandidate > 0 ? designWidthCandidate : null;
  const floatMap = loadFloatResources(root);
  const files = pages.map((p) => {
    const abs = isAbsolute(p) ? p : join(root, p);
    if (!existsSync(abs)) fail(2, `page file does not exist: ${p} (resolved ${abs})`);
    const rel = relative(root, abs).replace(/\\/g, "/");
    return auditFile(abs, rel, { rules, clusterMin, targetTiers, designWidth }, floatMap, {});
  });
  const report = buildReport(files, basename(root), source, { rules, clusterMin, targetTiers, suggestFixes: process.argv.includes("--suggest-fixes") });
  writeFileSync(resolve(outPath), JSON.stringify(report, null, 2) + "\n", "utf8");
  if (mdFlag) writeFileSync(`${resolve(outPath).replace(/\.json$/i, "")}.md`, renderMd(report), "utf8");

  process.stdout.write(`layout-audit: ${report.findings.length} findings across ${report.inputs.length} input(s) → ${outPath}\n`);
};

main();
