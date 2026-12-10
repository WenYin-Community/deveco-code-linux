#!/usr/bin/env node
// Multidevice runnability checker (mandatory-audit).
// Contract: references/multidevice-mandatory.md (the only human-readable spec).
//
// Division of labour with layout-audit: both record findings, neither blocks a stage.
// This tool only checks the mandatory requirements whose absence makes the page unusable;
// critical/major findings are written to the report and handled one by one, and
// --fail-on-findings is passed explicitly when CI has to enforce them.
// Noise control: only deterministic constructs (API names, formulas, design width/height),
// never style or aesthetic judgement.
//
// Usage:
//   node scripts/mandatory-audit.mjs --pages-from <runDir> --out <runDir>/mandatory-audit.json [--md]
//   node scripts/mandatory-audit.mjs --pages a.ets,b.ets --project <root> --out <file>
//   [--matrix <adaptation-matrix.json>] [--design-baseline <design-baseline.json>]
//
// Exit codes: 0 = report written (default, with or without findings);
//             1 = --fail-on-findings was passed and a critical/major finding exists;
//             2 = invalid input.

import { createHash } from 'node:crypto'
import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import { basename, dirname, isAbsolute, join, relative, resolve } from 'node:path'
import { auditReadProvenance } from './adaptation-matrix-audit.mjs'

const TOOL_VERSION = '1.0.0'

const INPUT_COMPONENTS = /\b(TextInput|TextArea|Search|RichEditor|ScreenCapturePicker)\b/
const WIDTH_LISTENER = /\b(onAreaChange|onWindowSizeChange|windowSizeChange|onConfigurationUpdate)\b|@Env\b|\bGridRow\b|\bGridCol\b|\bBreakpointSystem\b|\bWidthBreakpoint\b|\bwidthBreakpoint\b|\bbreakpoint\s*\(/
const BREAKPOINT_MECHANISM = /\b(GridRow|GridCol|BreakpointSystem|WidthBreakpoint|widthBreakpoint)\b|\bbreakpoint\s*\./
const CONTINUOUS_MECHANISM = /\b(onAreaChange|onWindowSizeChange|windowSizeChange)\b/
const SAFE_AREA_READ = /\b(getWindowAvoidArea|avoidAreaChange|AvoidAreaType|safeAreaPadding)\b/
const FULLSCREEN = /\b(setWindowLayoutFullScreen\s*\(\s*true|windowLayoutFullScreen\s*=\s*true|ignoreLayoutSafeArea|expandSafeArea)\b/
const KEYBOARD = /\b(KeyboardAvoidMode|setKeyboardAvoidMode|SheetKeyboardAvoidMode|keyboardHeightChange|AvoidAreaType\.TYPE_KEYBOARD)\b/
const DISPLAY_SNAPSHOT = /\bdisplay\.getDefaultDisplaySync\s*\(\s*\)|getDefaultDisplaySync\s*\(\s*\)\s*\.\s*width/
const CANVAS_CAP = /Math\.min\s*\(\s*(?:this\.)?windowWidth\s*,\s*([0-9.]+)\s*\)|Math\.min\s*\(\s*([0-9.]+)\s*,\s*(?:this\.)?windowWidth\s*\)/

const fail = (code, message) => {
  process.stderr.write(`mandatory-audit: [exit ${code}] ${message}\n`)
  process.exit(code)
}

function parseArgs(argv) {
  const args = {}
  for (let i = 0; i < argv.length; i += 1) {
    const token = argv[i]
    if (token === '--md') {
      args.md = true
      continue
    }
    if (token === '--help' || token === '-h') {
      args.help = true
      continue
    }
    if (token === '--fail-on-findings') {
      args['fail-on-findings'] = true
      continue
    }
    if (!token.startsWith('--')) fail(2, `unknown argument: ${token}`)
    const value = argv[i + 1]
    if (value === undefined || value.startsWith('--')) fail(2, `${token} requires a value`)
    args[token.slice(2)] = value
    i += 1
  }
  return args
}

// JSON written by PowerShell on Windows often carries a UTF-8 BOM, which breaks JSON.parse
function parseJson(text) {
  return JSON.parse(text.charCodeAt(0) === 0xfeff ? text.slice(1) : text)
}

function readJson(file, label, issues) {
  if (!existsSync(file)) {
    issues.push(`${label} not found: ${file}`)
    return null
  }
  try {
    return parseJson(readFileSync(file, 'utf8'))
  } catch (error) {
    issues.push(`${label} is not valid JSON: ${error.message}`)
    return null
  }
}

// A design-px artboard is the same drawing at a higher bitmap scale, so M7's width ratio is
// computed in logical vp; otherwise a 2x phone draft would read as a 750vp wide screen.
function logicalDesignWidth(canvas) {
  const width = Number(canvas?.width)
  if (!Number.isFinite(width) || width <= 0) return undefined
  if (canvas.unit !== 'design-px') return width
  const scale = Number(canvas.scale)
  return Number.isFinite(scale) && scale > 0 ? width / scale : undefined
}

// design-baseline.json is only an input: a corrupt file must not take the whole report down, so
// record one finding and keep going, exactly like adaptation-matrix.json
// (exit code 1 stays reserved for --fail-on-findings).
function readBaseline(file, checks, root) {
  try {
    return parseJson(readFileSync(file, 'utf8'))
  } catch (error) {
    checks.push({
      id: 'input-baseline',
      status: 'failed',
      severity: 'major',
      summary: `design-baseline.json 不是合法 JSON：${error.message}`,
      evidence: [relative(root, file).split('\\').join('/')],
      fix: '重新从画稿事实生成 design-baseline.json；不要手改 JSON',
      file: '',
    })
    return null
  }
}

// Strip comments and string contents while keeping newlines and columns, so evidence line numbers
// still point at the original source. keepStrings=false blanks string contents the same way.
// Regex literals must be recognised, otherwise the quotes inside /['"]/ would pull the rest of the
// file into a string state.
const REGEX_PRECEDERS = new Set(['(', ',', '=', ':', '[', '!', '&', '|', '?', '{', ';', '>', '+', '-', '*', '%', '~', '^', '<'])
const REGEX_KEYWORD_TAIL = /\b(return|typeof|case|delete|void|in|of|new|instanceof)\s*$/

function scan(text, keepStrings) {
  let out = ''
  let state = 'code'
  let quote = ''
  let last = ''
  for (let i = 0; i < text.length; i += 1) {
    const c = text[i]
    const n = text[i + 1]
    if (state === 'code') {
      if (c === '/' && n === '/') {
        state = 'line'
        out += '  '
        i += 1
        continue
      }
      if (c === '/' && n === '*') {
        state = 'block'
        out += '  '
        i += 1
        continue
      }
      if (c === '/' && (last === '' || REGEX_PRECEDERS.has(last) || REGEX_KEYWORD_TAIL.test(out.slice(-16)))) {
        state = 'regex'
        out += ' '
        continue
      }
      if (c === "'" || c === '"' || c === '`') {
        state = 'string'
        quote = c
        out += keepStrings ? c : ' '
        continue
      }
      out += c
      if (!/\s/.test(c)) last = c
      continue
    }
    if (state === 'line') {
      if (c === '\n') {
        state = 'code'
        out += '\n'
      } else {
        out += ' '
      }
      continue
    }
    if (state === 'block') {
      if (c === '*' && n === '/') {
        state = 'code'
        out += '  '
        i += 1
      } else {
        out += c === '\n' ? '\n' : ' '
      }
      continue
    }
    if (state === 'regex') {
      if (c === '\\') {
        out += '  '
        i += 1
        continue
      }
      if (c === '[') {
        state = 'regexClass'
        out += ' '
        continue
      }
      if (c === '/') {
        state = 'regexFlags'
        out += ' '
        continue
      }
      out += c === '\n' ? '\n' : ' '
      continue
    }
    if (state === 'regexClass') {
      if (c === '\\') {
        out += '  '
        i += 1
        continue
      }
      if (c === ']') {
        state = 'regex'
        out += ' '
        continue
      }
      out += c === '\n' ? '\n' : ' '
      continue
    }
    if (state === 'regexFlags') {
      if (/[a-z]/i.test(c)) {
        out += ' '
        continue
      }
      state = 'code'
      out += c
      if (!/\s/.test(c)) last = c
      continue
    }
    if (state === 'string') {
      if (c === '\\') {
        out += keepStrings ? `${c}${n ?? ''}` : '  '
        i += 1
        continue
      }
      if (c === quote) {
        state = 'code'
        out += keepStrings ? c : ' '
        last = quote
        continue
      }
      out += c === '\n' ? '\n' : keepStrings ? c : ' '
    }
  }
  return out
}

function stripSource(text) {
  return scan(text, false)
}

// Strip comments only and keep string contents, for reading attributes that carry literals such as width('100%').


// Strip comments only and keep string contents, for reading attributes that carry literals such as width('100%').
function stripComments(text) {
  let out = ''
  let state = 'code'
  let quote = ''
  for (let i = 0; i < text.length; i += 1) {
    const c = text[i]
    const n = text[i + 1]
    if (state === 'code') {
      if (c === '/' && n === '/') {
        state = 'line'
        out += '  '
        i += 1
        continue
      }
      if (c === '/' && n === '*') {
        state = 'block'
        out += '  '
        i += 1
        continue
      }
      if (c === "'" || c === '"' || c === '`') {
        state = 'string'
        quote = c
      }
      out += c
      continue
    }
    if (state === 'line') {
      if (c === '\n') {
        state = 'code'
        out += '\n'
      } else {
        out += ' '
      }
      continue
    }
    if (state === 'block') {
      if (c === '*' && n === '/') {
        state = 'code'
        out += '  '
        i += 1
      } else {
        out += c === '\n' ? '\n' : ' '
      }
      continue
    }
    if (state === 'string') {
      out += c
      if (c === '\\') {
        out += n ?? ''
        i += 1
        continue
      }
      if (c === quote) state = 'code'
    }
  }
  return out
}

function lineOf(text, index) {
  let line = 1
  for (let i = 0; i < index && i < text.length; i += 1) if (text[i] === '\n') line += 1
  return line
}

function evidenceLines(text, pattern, limit = 3) {
  const hits = []
  const lines = text.split('\n')
  for (let i = 0; i < lines.length && hits.length < limit; i += 1) {
    if (pattern.test(lines[i])) hits.push(`${i + 1}: ${lines[i].trim().slice(0, 160)}`)
  }
  return hits
}

// 找到 build() 之后的第一个组件开行，作为页面根容器。
// 页面根容器：优先 @Entry 标注的 struct（同一文件里常有前置的辅助组件）
function findRoot(text) {
  const lines = text.split('\n')
  const entries = []
  for (let i = 0; i < lines.length; i += 1) {
    if (!/@Entry\b/.test(lines[i])) continue
    for (let j = i + 1; j < Math.min(i + 4, lines.length); j += 1) {
      if (/\bstruct\s+([A-Za-z0-9_]+)/.test(lines[j])) {
        entries.push(j)
        break
      }
    }
  }
  for (const from of [...entries, 0]) {
    const root = rootIn(lines, from)
    if (root) return root
  }
  return null
}

function rootIn(lines, from) {
  for (let i = from; i < lines.length; i += 1) {
    if (!/\bbuild\s*\(\s*\)\s*\{/.test(lines[i])) continue
    for (let j = i + 1; j < lines.length; j += 1) {
      if (/^\s*\}\s*$/.test(lines[j])) break
      const match = lines[j].match(/^\s*([A-Z][A-Za-z0-9_]*)\s*\(/)
      if (match) return { name: match[1], line: j + 1 }
    }
    return null
  }
  return null
}

// 页面根容器的属性链：组件块闭合之后紧跟的 .width()/.height() 等。
function rootAttributeChain(text, root) {
  if (!root) return ''
  const lines = text.split('\n')
  const start = root.line - 1
  let depth = 0
  let end = start
  for (let i = start; i < lines.length; i += 1) {
    for (const ch of lines[i]) {
      if (ch === '{') depth += 1
      else if (ch === '}') depth -= 1
    }
    if (i > start && depth <= 0) {
      end = i
      break
    }
    if (i === start && depth <= 0) {
      end = i
      break
    }
  }
  const attrs = []
  const first = lines[start]
  const closeParen = first.indexOf(')')
  if (closeParen >= 0) attrs.push(first.slice(closeParen + 1))
  for (let i = end + 1; i < lines.length; i += 1) {
    const trimmed = lines[i].trim()
    if (trimmed.startsWith('.')) attrs.push(trimmed)
    else break
  }
  return attrs.join('\n')
}

function columnClaims(content) {
  const text = String(content ?? '')
  const claims = []
  for (const match of text.matchAll(/(\d+)\s*列/g)) claims.push(Number(match[1]))
  for (const match of text.matchAll(/列数\s*(\d+)/g)) claims.push(Number(match[1]))
  for (const match of text.matchAll(/列数由\s*\d+\s*(?:增至|增加至|提升至|→)\s*(\d+)/g)) claims.push(Number(match[1]))
  for (const match of text.matchAll(/列数上限\s*(\d+)/g)) claims.push(Number(match[1]))
  return [...new Set(claims)]
}

// 数值常量与方法返回表达式：用于把「宽度驱动」的长度代入极值窗口宽度。
function collectNumericConstants(text) {
  const map = new Map()
  for (const match of text.matchAll(/const\s+([A-Za-z_$][\w$]*)\s*:\s*number\s*=\s*([^;\n]+);/g)) {
    const value = evaluateNumeric(match[2], map)
    if (Number.isFinite(value)) map.set(match[1], value)
  }
  return map
}

function evaluateNumeric(expr, constants, width = 0) {
  let value = String(expr)
  for (const [name, number] of constants) value = value.replace(new RegExp(`\\b${name}\\b`, 'g'), String(number))
  value = value
    .replace(/\bthis\.(?:containerWidth|width|windowWidth)\b/g, String(width))
    .replace(/\b(?:containerWidth|windowWidth|width)\b/g, String(width))
    .replace(/Math\.min/g, 'min')
    .replace(/Math\.max/g, 'max')
  if (!/^[0-9+\-*/().,\sminaxW]+$/.test(value)) return Number.NaN
  try {
    const result = new Function('min', 'max', `return (${value})`)(Math.min, Math.max)
    return typeof result === 'number' ? result : Number.NaN
  } catch {
    return Number.NaN
  }
}

function collectNumberMethods(text) {
  const map = new Map()
  const lines = text.split('\n')
  for (let i = 0; i < lines.length; i += 1) {
    const start = lines[i].match(/^\s*(?:private\s+)?([A-Za-z_$][\w$]*)\s*\([^)]*\)\s*:\s*number\s*\{/)
    if (!start) continue
    let depth = 0
    let end = i
    for (let j = i; j < lines.length; j += 1) {
      for (const ch of lines[j]) {
        if (ch === '{') depth += 1
        else if (ch === '}') depth -= 1
      }
      if (j > i && depth <= 0) {
        end = j
        break
      }
    }
    const body = lines.slice(i, end + 1).join('\n')
    const returns = [...body.matchAll(/return\s+([^;\n]+)/g)].map((match) => match[1].trim())
    if (returns.length > 0) map.set(start[1], returns)
  }
  return map
}

function resolveWidthExpression(expr, methods, depth = 0) {
  if (depth > 3) return null
  let out = expr
  for (const [name, returns] of methods) {
    const call = new RegExp(`this\\.${name}\\s*\\(\\s*\\)`)
    if (!call.test(out)) continue
    const replacement = returns.map((item) => resolveWidthExpression(item, methods, depth + 1)).find((item) => item !== null)
    if (replacement === undefined) return null
    out = out.replace(call, `(${replacement})`)
  }
  // 取三元表达式的真分支（极值窗口下通常就是当前宽度分支）。
  out = out.replace(/[^?;]+?\?\s*([^:;]+?)\s*:\s*[^;),]+/g, '($1)')
  return out
}

function widthDrivenLengths(text, designWidth) {
  const constants = collectNumericConstants(text)
  const methods = collectNumberMethods(text)
  const findings = []
  const pattern = /\.(?:height|width)\s*\(\s*(this\.[A-Za-z_$][\w$]*\(\)|[^()]*?(?:width|this\.[A-Za-z_$][\w$]*\(\))[^()]*?)\s*\)/g
  for (const match of text.matchAll(pattern)) {
    const resolved = resolveWidthExpression(match[1], methods)
    if (!resolved || !/\b(this\.(containerWidth|width|windowWidth)|width)\b/.test(resolved)) continue
    const atDesign = evaluateNumeric(resolved, constants, designWidth)
    const atMax = evaluateNumeric(resolved, constants, 1440)
    if (!Number.isFinite(atDesign) || !Number.isFinite(atMax) || atDesign <= 0) continue
    if (atMax > 100 && atMax / atDesign > 1.5) {
      findings.push({
        attribute: match[0],
        atDesign: Math.round(atDesign),
        atMax: Math.round(atMax),
        ratio: Number((atMax / atDesign).toFixed(2)),
      })
    }
  }
  return findings
}

function collectForEachCalls(text) {
  const calls = []
  const pattern = /\bForEach\s*\(/g
  for (const match of text.matchAll(pattern)) {
    let depth = 0
    let index = match.index + match[0].length - 1
    const start = index
    for (; index < text.length; index += 1) {
      const ch = text[index]
      if (ch === '(') depth += 1
      else if (ch === ')') {
        depth -= 1
        if (depth === 0) break
      }
    }
    const inner = text.slice(start + 1, index)
    const parts = []
    let d = 0
    let current = ''
    for (const ch of inner) {
      if ('([{'.includes(ch)) d += 1
      else if (')]}'.includes(ch)) d -= 1
      if (ch === ',' && d === 0) {
        parts.push(current)
        current = ''
      } else {
        current += ch
      }
    }
    parts.push(current)
    calls.push({ raw: text.slice(match.index, index + 1), collection: parts[0]?.trim() ?? '', key: parts[2]?.trim() ?? '' })
  }
  return calls
}

function findResizeCallback(text) {
  const match = text.match(/\b(onAreaChange|onWindowSizeChange|windowSizeChange)\s*\(/)
  if (!match) return null
  const body = callbackBody(text, match.index)
  return { name: match[1], line: lineOf(text, match.index), index: match.index, body }
}

// 括号匹配取出回调体：clean 已把字符串抹成空格，不会误数花括号
function callbackBody(text, from) {
  const open = text.indexOf('{', from)
  if (open < 0) return { start: from, end: from, text: '' }
  let depth = 0
  for (let i = open; i < text.length; i += 1) {
    if (text[i] === '{') depth += 1
    else if (text[i] === '}') {
      depth -= 1
      if (depth === 0) return { start: open, end: i + 1, text: text.slice(open, i + 1) }
    }
  }
  return { start: open, end: text.length, text: text.slice(open) }
}

// 声明过的布局状态：@State/@Local/@Prop 等装饰器后的标识符。
// 口径与 M8 的 `@State <name>` 对齐：类型注解可省，写成 `@State gridColumns = 3`
// 也是合法 ArkTS，不能只在带 `:` 时登记，否则 M5/M5b 会把它判成"写而不读"的假阳性。
function declaredStates(text) {
  const names = new Set()
  const re = /@(State|Local|Prop|Link|Provide|Consume|ObjectLink|StorageLink|StorageProp)\b[^\n]*?\b([A-Za-z_$][\w$]*)\s*(?::|=)/g
  for (const match of text.matchAll(re)) names.add(match[2])
  return names
}

// 状态是否被 `build()` 或 `@Builder` 读取（赋值不算读取）。
// 只看"回调外某处出现过"不够：一个从未被调用的 debug 取值函数也会假通过。
function readsInsideBuild(text, name) {
  const pattern = new RegExp(`\\bthis\\.${name}\\b(?!\\s*=(?!=))`)
  const bodies = []
  for (const match of text.matchAll(/\bbuild\s*\(\s*\)\s*\{/g)) bodies.push(callbackBody(text, match.index))
  for (const match of text.matchAll(/@Builder\b/g)) bodies.push(callbackBody(text, match.index))
  if (bodies.some((body) => pattern.test(body.text))) return true
  // 常见写法是把尺寸算在方法里再从 build 调用，允许一层间接
  for (const body of bodies) {
    for (const call of body.text.matchAll(/\bthis\.([A-Za-z_$][\w$]*)\s*\(/g)) {
      const definition = new RegExp(`\\b${call[1]}\\s*\\([^)]*\\)[^{]*\\{`).exec(text)
      if (definition && pattern.test(callbackBody(text, definition.index).text)) return true
    }
  }
  return false
}

// 从规则文本解析列数公式：clamp(floor(containerWidth/D), min, max)
function parseColumnFormula(value) {
  if (typeof value !== 'string') return null
  const match = value.match(/clamp\s*\(\s*floor\s*\(\s*[A-Za-z0-9_.]+\s*\/\s*([0-9.]+)\s*\)\s*,\s*([0-9]+)\s*,\s*([0-9]+)\s*\)/)
  if (!match) return null
  return { divisor: Number(match[1]), min: Number(match[2]), max: Number(match[3]) }
}

function columnsFor(width, formula) {
  return Math.min(formula.max, Math.max(formula.min, Math.floor(width / formula.divisor)))
}

function suggestedColumns(range, formula) {
  return [...new Set(range.map((width) => columnsFor(width, formula)))].sort((a, b) => a - b)
}

function tierWidthRange(tierId) {
  if (tierId === 'sm') return [320, 599]
  if (tierId === 'md') return [600, 839]
  if (tierId === 'lg') return [840, 1439]
  if (tierId === 'xl') return [1440, 2000]
  return null
}

function collectMatrixIssues(matrix, source) {
  const issues = []
  if (!matrix) return issues
  const rules = Array.isArray(matrix.rules) ? matrix.rules : []
  const formulaRule = rules.find((rule) => parseColumnFormula(rule?.result?.gridColumns))
  const formula = formulaRule ? parseColumnFormula(formulaRule.result.gridColumns) : null
  if (formula) {
    // 代码里必须能对上同一个公式：除数与 min/max 都要出现。
    const divisorHit = new RegExp(`/\\s*${formula.divisor}(?:\\.0)?\\b`).test(source)
    const minMaxOk =
      new RegExp(`Math\\.min\\s*\\(\\s*${formula.max}\\s*,`).test(source) &&
      new RegExp(`Math\\.max\\s*\\(\\s*${formula.min}\\s*,`).test(source)
    if (!divisorHit || !minMaxOk) {
      issues.push({
        tier: null,
        rule: formulaRule.id,
        message: `matrix rule ${formulaRule.id} declares gridColumns ${formulaRule.result.gridColumns} but the page does not implement divisor ${formula.divisor} with min ${formula.min}/max ${formula.max}`,
      })
    }
  }
  for (const tier of Array.isArray(matrix.tiers) ? matrix.tiers : []) {
    const range = tierWidthRange(tier?.tierId)
    if (!range || !formula) continue
    const claims = columnClaims(tier?.structure?.content)
    for (const claimed of claims) {
      const allowed = suggestedColumns(range, formula)
      if (!allowed.includes(claimed)) {
        issues.push({
          tier: tier.tierId,
          rule: formulaRule?.id ?? null,
          message: `tier ${tier.tierId} claims ${claimed} columns, but ${formulaRule?.id ?? 'the column rule'} yields ${allowed.join('/')} for ${range[0]}–${range[1]}vp`,
        })
      }
    }
  }
  return issues
}

// M9 结构断言：只核对矩阵声明过的结构，不猜"该不该分栏"
const SPLIT_MECHANISM = /\b(NavigationMode\.Split|NavigationSplitLayout|SideBarContainer)\b/
// 两栏也接受 GridRow/GridCol 断点结构（page-structure-types 认可的实现方式之一）
const MULTI_PANE_MECHANISM = /\b(NavigationMode\.Split|NavigationSplitLayout|SideBarContainer|GridRow|GridCol)\b/
const THREE_PANE = /NavigationSplitLayout|SideBarContainer\s*\(\s*\{\s*sideContent|GridCol\s*\(\s*\{\s*span/i
// 画板等比缩放：按设计宽/内容宽乘系数放大、直接除以设计宽，或用 >100% 的百分比出血艺术层
const ARTBOARD_SCALE = /\b(?:this\.)?(?:contentWidth|canvasWidth|designWidth|artWidth|artScale)\b\s*\*\s*[0-9.]|\/\s*(?:393|375|360|414|390)\b/i
// 百分比出血：宽 >100% 且高度也用百分比（装饰性光晕只有宽度百分比，不构成本项）
const PERCENT_BLEED = /\.width\s*\(\s*['"](?:1(?:0[1-9]|[1-9][0-9])|[2-9][0-9]{2})(?:\.[0-9]+)?%['"]\s*\)[\s\S]{0,120}?\.height\s*\(\s*['"](?!100(?:\.0+)?%)\d+(?:\.\d+)?%['"]\s*\)/
// 高度感知缩放：读窗口高度，或把宽高比一起丢进 Math.min
const HEIGHT_AWARE_SCALE = /\bnewValue\.height\b|\bwindowHeight\b|\bheightVp\b|\bviewportHeight\b|\bMath\.min\s*\([^)]{0,80}\bheight\b/i

function collectStructureChecks(matrix, source, rawSource = source) {
  const checks = []
  const push = (id, status, severity, summary, evidence = [], fix = '') =>
    checks.push({ id, status, severity, summary, evidence, fix, file: '' })
  const tiers = (Array.isArray(matrix?.tiers) ? matrix.tiers : []).filter((tier) => typeof tier?.structure?.shell === 'string')
  if (tiers.length === 0) {
    push('M9a-structure-shell', 'not-applicable', 'info', '矩阵没有声明结构骨架（structure.shell），不做结构断言')
    return checks
  }
  const shells = [...new Set(tiers.map((tier) => tier.structure.shell))]
  const panes = tiers.map((tier) => tier.structure.panes).filter((value) => typeof value === 'number')
  const maxPanes = panes.length > 0 ? Math.max(...panes) : null
  const hasSplit = SPLIT_MECHANISM.test(source)
  const hasMultiPane = MULTI_PANE_MECHANISM.test(source)
  const splitShells = shells.filter((shell) => shell === 'list-detail' || shell === 'wallet')

  // M9a：按"声明了几栏"判断，而不是按 shell 名字一刀切
  const hasLargeTier = tiers.some((tier) => ['lg', 'xl'].includes(String(tier.tierId).toLowerCase()))
  if (splitShells.length > 0 && hasLargeTier && (maxPanes === null || maxPanes < 2)) {
    push('M9a-structure-shell', 'failed', 'major', `矩阵声明 ${splitShells.join('/')} 却在所有档位都只有单栏；该类型从 lg 起应分栏`, [`shell: ${splitShells.join('/')}`], '按 page-structure-types.md 在 lg/xl 声明 panes>=2 并实现两栏，或把页面归到单列类型')
  } else if (maxPanes !== null && maxPanes >= 2 && !hasMultiPane) {
    push('M9a-structure-shell', 'failed', 'major', `矩阵声明 ${shells.join('/')} 为 ${maxPanes} 栏，代码里没有分栏容器（NavigationMode.Split / SideBarContainer / NavigationSplitLayout / GridRow+GridCol）`, [`panes: ${maxPanes}`], '实现对应分栏容器，或把矩阵改成实际栏数')
  } else if (maxPanes !== null && maxPanes <= 1 && /NavigationMode\.Split|NavigationSplitLayout|SideBarContainer/.test(source)) {
    push('M9a-structure-shell', 'failed', 'major', `矩阵声明 ${shells.join('/')} 为单栏，代码却引入了分栏容器`, ['panes: 1'], '去掉分栏容器，或把矩阵改成实际栏数')
  } else {
    push('M9a-structure-shell', 'passed', 'info', `结构骨架与代码一致：${shells.join('/')}（栏数 ${panes.length > 0 ? panes.join('/') : '未声明'}）`)
  }

  // M9b：只看和窗口尺寸相关的比较，避免把业务计数当成断点
  const thresholds = []
  for (const line of source.split('\n')) {
    if (!/(width|height|window|breakpoint|column|pane)/i.test(line)) continue
    for (const match of line.matchAll(/(>=|<=|>|<)\s*(-?\d{2,5})\b/g)) thresholds.push(Number(match[2]))
  }
  const impossible = [...new Set(thresholds.filter((value) => Number.isFinite(value) && (value > 2000 || (value > 0 && value < 320))))]
  if (impossible.length > 0) {
    push('M9b-tier-reachable', 'failed', 'major', `断点阈值 ${impossible.join('/')} 不可能命中任何档位（有效范围 320–2000vp）`, impossible.map((value) => `threshold ${value}`), '核对条件里的数值，别把 840 写成 8400/84')
  } else {
    push('M9b-tier-reachable', 'passed', 'info', thresholds.length > 0 ? `断点阈值落在档位范围内：${[...new Set(thresholds)].join('/')}` : '代码没有尺寸相关断点，档位由弹性布局承载')
  }

  // M9c：栏数与容器一致
  const gridCols = (source.match(/\bGridCol\s*\(/g) ?? []).length
  if (maxPanes === null) {
    push('M9c-pane-count', 'not-applicable', 'info', '矩阵没有声明 structure.panes')
  } else if (maxPanes >= 3) {
    const threePane = /NavigationSplitLayout/.test(source) || gridCols >= 3
    if (!threePane) {
      push('M9c-pane-count', 'failed', 'major', `矩阵声明 ${maxPanes} 栏，代码里没有三栏容器`, [`panes: ${maxPanes}`], '实现三栏容器，或把声明降到实际栏数')
    } else {
      push('M9c-pane-count', 'passed', 'info', `声明栏数与代码一致：${panes.join('/')}`)
    }
  } else if (maxPanes === 2 && !hasMultiPane) {
    push('M9c-pane-count', 'failed', 'major', '矩阵声明 2 栏，代码里没有分栏容器', ['panes: 2'], '实现分栏容器，或把声明降到单栏')
  } else {
    push('M9c-pane-count', 'passed', 'info', `声明栏数与代码一致：${panes.join('/')}`)
  }

  // M9d：限宽声明与实现
  const declaredCaps = tiers.map((tier) => tier.structure).filter((structure) => structure.maxContentWidthVp !== undefined)
  const numericCaps = [...new Set(declaredCaps.map((structure) => structure.maxContentWidthVp).filter((value) => typeof value === 'number'))]
  const allNull = declaredCaps.length > 0 && numericCaps.length === 0
  const capValues = [...source.matchAll(/(?:maxWidth|constraintSize)\s*[:(][^)]*?(\d{2,4}(?:\.\d+)?)/g)].map((match) => Number(match[1]))
  // maxWidth 常写成状态（maxWidth: this.contentMaxWidth），数字写在赋值处（可能带三元/条件），也要认
  const capStates = [...source.matchAll(/(?:maxWidth\s*[:=]|constraintSize\s*\()[^)]{0,80}?this\.([A-Za-z_$][\w$]*)/g)].map((match) => match[1])
  for (const state of new Set(capStates)) {
    for (const assignment of source.matchAll(new RegExp(`\\bthis\\.${state}\\s*=[^\\n;]*`, 'g'))) {
      for (const number of assignment[0].matchAll(/\b(\d{2,4}(?:\.\d+)?)\b/g)) capValues.push(Number(number[1]))
    }
  }
  const hasCap = capValues.length > 0
  if (declaredCaps.length === 0) {
    push('M9d-content-width', 'not-applicable', 'info', '矩阵没有声明 structure.maxContentWidthVp')
  } else if (numericCaps.length > 0) {
    const missing = numericCaps.filter((value) => !capValues.some((actual) => Math.abs(actual - value) < 0.5))
    if (missing.length > 0) {
      push('M9d-content-width', 'failed', 'major', `矩阵声明限宽 ${missing.join('/')}vp，代码里没有对应 maxWidth/constraintSize`, missing.map((value) => `declared ${value}`), '补上内容容器限宽，或改掉矩阵里的数值')
    } else {
      push('M9d-content-width', 'passed', 'info', `内容限宽与声明一致：${numericCaps.join('/')}vp`)
    }
  } else if (allNull && hasCap) {
    push('M9d-content-width', 'failed', 'minor', `矩阵声明不限宽（maxContentWidthVp=null），代码里出现了 maxWidth/constraintSize ${[...new Set(capValues)].join('/')}`, capValues.slice(0, 3).map((value) => `code ${value}`), '确认是局部卡片限宽还是整页限宽；整页限宽就同步矩阵声明')
  } else {
    push('M9d-content-width', 'passed', 'info', '矩阵声明不限宽，代码也没有整页限宽')
  }

  // M9e：只有按画板等比缩放（乘法系数或宽+高百分比出血）才要求高度项
  const needsHeightScale = shells.some((shell) => shell === 'onboarding' || shell === 'immersive')
  const artboardScaled = ARTBOARD_SCALE.test(rawSource) || PERCENT_BLEED.test(rawSource)
  if (!needsHeightScale) {
    push('M9e-height-aware-scale', 'not-applicable', 'info', '该结构类型不要求高度感知缩放')
  } else if (!artboardScaled) {
    push('M9e-height-aware-scale', 'not-applicable', 'info', '布局为填充/流式，没有按画板等比缩放的尺寸，高度项不适用')
  } else if (HEIGHT_AWARE_SCALE.test(source)) {
    push('M9e-height-aware-scale', 'passed', 'info', '画板缩放同时参考了窗口高度')
  } else {
    push('M9e-height-aware-scale', 'failed', 'major', '主视觉按画板宽度等比放大，但没有参考窗口高度，窗口变矮时会被裁切或压住主操作', shells.map((shell) => `shell: ${shell}`), '在 onAreaChange 里同时读 newValue.height，用 Math.min(宽比, 高比) 作为缩放因子；若是纯填充布局则改用 100% + objectFit')
  }
  return checks
}

// M10 读取证据：矩阵里声称「读过」的每个文件都要能给出原文片段，且片段要真在该文件里
function collectProvenanceChecks(matrix, context) {
  const reads = (Array.isArray(matrix?.knowledgeSources) ? matrix.knowledgeSources : []).filter((source) => source?.readStatus === 'read')
  if (reads.length === 0) {
    return [{ id: 'M10-read-provenance', status: 'not-applicable', severity: 'info', summary: '矩阵没有 read 记录，无需核对读取证据', evidence: [], fix: '', file: '' }]
  }
  const findings = auditReadProvenance(reads, context)
  const errors = findings.filter((entry) => entry.severity === 'error')
  const warnings = findings.filter((entry) => entry.severity === 'warning')
  return [
    {
      id: 'M10-read-provenance',
      status: errors.length > 0 ? 'failed' : 'passed',
      severity: errors.length > 0 ? 'major' : 'info',
      summary:
        errors.length > 0
          ? `${errors.length} 条读取记录没有可核对的原文（${[...new Set(errors.map((entry) => entry.skill))].join('、')}）`
          : warnings.length > 0
            ? `本机无法核对 ${warnings.length} 条读取记录：${[...new Set(warnings.map((entry) => entry.skill))].join('、')}`
            : `${reads.length} 条读取记录均有可核对的原文`,
      evidence: findings.slice(0, 4).map((entry) => entry.message),
      fix: errors.length > 0 ? '只保留真正读过、能给出原文片段的文件；没读过的写 planned 或从矩阵删掉' : '',
      file: '',
    },
  ]
}

function auditPage(text, file, designWidth) {
  const checks = []
  const clean = stripSource(text)
  const raw = stripComments(text)
  const root = findRoot(clean)
  const rootAttrs = rootAttributeChain(raw, root)

  const push = (id, status, severity, summary, evidence = [], fix = '') =>
    checks.push({ id, status, severity, summary, evidence, fix, file })

  // M1 宽度自适应
  const listener = WIDTH_LISTENER.test(clean)
  const pageWidth = /\.width\s*\(\s*([0-9]{3,4})\s*\)/.exec(rootAttrs)
  const head = raw.split('\n').slice(0, (root?.line ?? 40) + 40).join('\n')
  const elasticRoot = /\.width\s*\(\s*['"]100%['"]\s*\)|\.layoutWeight\s*\(/.test(rootAttrs) || /\.width\s*\(\s*['"]100%['"]\s*\)/.test(head)
  const snapshot = DISPLAY_SNAPSHOT.test(clean)
  const canvasCap = CANVAS_CAP.exec(raw)
  if (pageWidth) {
    push('M1-width-adaptive', 'failed', 'critical', `页面根容器写死宽度 ${pageWidth[1]}vp，宽屏只会留下窄栏或拉伸`, [`root chain: ${pageWidth[0]}`], '根容器改为 width(\'100%\')；阅读性限宽放到内容容器并记录理由')
  } else if (!listener && !elasticRoot) {
    push('M1-width-adaptive', 'failed', 'critical', '页面既没有窗口尺寸监听/断点机制，也没有弹性根容器，宽度变化时不会重排', evidenceLines(raw, /\.width\s*\(|build\s*\(\s*\)/), '为页面根容器加 width(\'100%\') 或引入 onAreaChange/GridRow 断点')
  } else if (snapshot && !listener) {
    push('M1-width-adaptive', 'failed', 'critical', '在启动阶段一次性读取显示宽度作为布局依据，窗口变化后不会更新', evidenceLines(raw, DISPLAY_SNAPSHOT), '改为 onAreaChange/onWindowSizeChange 持续更新，或使用声明式弹性布局')
  } else if (canvasCap && !listener) {
    push('M1-width-adaptive', 'failed', 'critical', `把窗口宽度封顶为 ${canvasCap[1] ?? canvasCap[2]}，宽屏只会留下窄栏`, evidenceLines(raw, CANVAS_CAP), '移除页面级宽度封顶；阅读性限宽放在内容容器上并给出来源')
  } else {
    push('M1-width-adaptive', 'passed', 'info', listener ? '存在窗口尺寸/断点机制' : '根容器为弹性布局', evidenceLines(raw, WIDTH_LISTENER).slice(0, 2))
  }

  // M2 高度/宽高比（只看页面根容器）
  const pageHeight = /\.height\s*\(\s*([0-9]{3,4})\s*\)/.exec(rootAttrs)
  if (pageHeight) {
    push('M2-height-adaptive', 'failed', 'critical', `页面根容器写死高度 ${pageHeight[1]}vp，横屏/分屏时会被压扁或溢出`, [`root chain: ${pageHeight[0]}`], '根容器改用 height(\'100%\')/layoutWeight 或按可用高度计算')
  } else {
    push('M2-height-adaptive', 'passed', 'info', '页面根容器没有固定高度')
  }

  // M3 安全区
  const fullscreen = FULLSCREEN.test(clean)
  const safeRead = SAFE_AREA_READ.test(clean)
  if (fullscreen && !safeRead) {
    push('M3-safe-area', 'failed', 'major', '开启沉浸/全屏但没有读取避让区，状态栏或导航条会遮挡内容', evidenceLines(raw, FULLSCREEN), '读取 getWindowAvoidArea 或在 avoidAreaChange 中更新，并按避让值留出边距')
  } else if (fullscreen && safeRead) {
    push('M3-safe-area', 'passed', 'info', '沉浸式下读取了运行时避让区', evidenceLines(raw, SAFE_AREA_READ).slice(0, 2))
  } else {
    push('M3-safe-area', 'passed', 'info', '未开启沉浸式，使用系统默认避让')
  }

  // M4 键盘
  const hasInput = INPUT_COMPONENTS.test(clean)
  const keyboard = KEYBOARD.test(clean)
  if (hasInput && !keyboard) {
    push('M4-keyboard', 'failed', 'critical', '页面有输入控件但没有键盘避让处理，键盘弹出会遮挡输入框或主操作', evidenceLines(raw, INPUT_COMPONENTS), '按 references/input-avoidance.md 设置 KeyboardAvoidMode/SheetKeyboardAvoidMode 或监听键盘高度')
  } else if (hasInput) {
    push('M4-keyboard', 'passed', 'info', '存在输入控件且有键盘避让实现', evidenceLines(raw, KEYBOARD).slice(0, 2))
  } else {
    push('M4-keyboard', 'not-applicable', 'info', '页面没有输入控件')
  }

  // M5 状态连续：回调写下的布局状态必须真的被 build 读取，名字不在白名单也认，写而不读不算
  const resize = findResizeCallback(clean)
  if (resize) {
    const states = declaredStates(clean)
    const direct = [...new Set([...resize.body.text.matchAll(/\bthis\.([A-Za-z_$][\w$]*)\s*=(?!=)/g)].map((match) => match[1]))]
    // 回调里调用自定义方法（如 this.updateBreakpoint(width)）同样算重排入口：看它写了哪些状态
    const delegating = [...new Set([...resize.body.text.matchAll(/\bthis\.([A-Za-z_$][\w$]*)\s*\(/g)].map((match) => match[1]))]
    const delegated = delegating.flatMap((name) => {
      const definition = new RegExp(`\\b${name}\\s*\\([^)]*\\)[^{]*\\{`).exec(clean)
      if (!definition) return []
      return [...callbackBody(clean, definition.index).text.matchAll(/\bthis\.([A-Za-z_$][\w$]*)\s*=(?!=)/g)].map((match) => match[1])
    })
    const assigned = [...new Set([...direct, ...delegated])]
    const live = assigned.filter((name) => states.has(name) && readsInsideBuild(clean, name))
    const dead = direct.filter((name) => !live.includes(name))
    const relayout = /\b(updateLayout|relayout|applyLayout)\s*\(/.test(resize.body.text)
    const evidence = [`${resize.line}: ${resize.name}`]
    if (live.length === 0 && !relayout) {
      push(
        'M5-state-continuity',
        'failed',
        'major',
        dead.length > 0
          ? `尺寸回调赋值的 ${dead.join('、')} 没有被布局读取，尺寸变化后页面不会重排`
          : '窗口尺寸回调没有更新任何布局状态，尺寸变化后页面不会重排',
        evidence,
        '在回调里重算列数/内边距/封面高度等，并写入 build 真正读取的 @State；只写不读的状态等于没适配',
      )
    } else {
      push(
        'M5-state-continuity',
        'passed',
        'info',
        live.length > 0 ? `尺寸回调更新布局状态 ${live.join('、')}` : '尺寸回调调用布局重算方法',
        evidence,
      )
    }
    if (dead.length > 0) {
      push(
        'M5b-layout-state-unused',
        'failed',
        'minor',
        `尺寸回调写了 ${dead.join('、')}，但布局没有读取这些状态`,
        dead.map((name) => {
          const at = resize.body.text.search(new RegExp(`\\bthis\\.${name}\\s*=`))
          return `${lineOf(clean, resize.body.start + (at < 0 ? 0 : at))}: this.${name} =`
        }),
        '删掉无效状态，或把它接进 build 的布局计算；保留它只会让检查通过而界面不变',
      )
    }
  } else {
    push('M5-state-continuity', 'not-applicable', 'info', '没有窗口尺寸回调，布局由声明式约束驱动')
  }

  // M6 机制一致性（提醒）：断点与手写宽度切换同时出现时要求说明
  if (BREAKPOINT_MECHANISM.test(clean) && CONTINUOUS_MECHANISM.test(clean)) {
    push('M6-mechanism-mix', 'failed', 'minor', '同时使用了断点机制和手写窗口宽度切换，重排入口不唯一', evidenceLines(raw, BREAKPOINT_MECHANISM).slice(0, 1), '只保留一种机制；确需混用时在阶段 2 记录理由')
  } else {
    push('M6-mechanism-mix', 'passed', 'info', '重排机制单一')
  }

  // M7 宽度驱动的长度在极值窗口是否放大到失控（封面、头图这类）
  const overflows = widthDrivenLengths(raw, designWidth || 393)
  if (overflows.length > 0) {
    push(
      'M7-width-overflow',
      'failed',
      'major',
      `宽度驱动的尺寸在 ${designWidth || 393}→1440vp 放大 ${overflows.map((item) => item.ratio).join('/')} 倍（${overflows.map((item) => `${item.atDesign}→${item.atMax}`).join('，')}），宽屏会挤占正文`,
      overflows.map((item) => item.attribute.slice(0, 120)),
      '给宽度驱动的高度/宽度加上限（Math.min(..., 设计值)），或改成固定视觉单元',
    )
  } else {
    push('M7-width-overflow', 'passed', 'info', '未发现随宽度失控的尺寸表达式')
  }

  // M8 ForEach key 必须包含决定 item 数据的 state，否则宽度变化不会重建
  const stateNames = [...raw.matchAll(/@State\s+([A-Za-z_$][\w$]*)/g)].map((match) => match[1])
  const keyIssues = collectForEachCalls(raw).filter((call) => {
    const used = [...call.collection.matchAll(/this\.([A-Za-z_$][\w$]*)/g)]
      .map((match) => match[1])
      .filter((name) => stateNames.includes(name))
    return used.some((name) => !call.key.includes(name))
  })
  if (keyIssues.length > 0) {
    push(
      'M8-foreach-key',
      'failed',
      'major',
      'ForEach 的数据依赖某个 @State，但 key 没有包含它；该 state 变化时列表不会重建',
      keyIssues.map((call) => call.raw.replace(/\s+/g, ' ').slice(0, 160)),
      '把影响数据的 state 加进 key（例如 month.id + "-c" + this.gridColumns）',
    )
  } else {
    push('M8-foreach-key', 'passed', 'info', 'ForEach key 覆盖了决定数据的 state')
  }

  return checks
}

function discoverPages(runDir, projectRoot, issues) {
  const manifest = readJson(join(runDir, 'stage2/generated-ui-manifest.json'), 'stage2/generated-ui-manifest.json', [])
  if (manifest?.page?.file) return [manifest.page.file]
  if (Array.isArray(manifest?.pages) && manifest.pages[0]?.file) return [manifest.pages[0].file]
  const policy = readJson(join(runDir, 'startup-page-policy.json'), 'startup-page-policy.json', [])
  const target = policy?.targetPageFile ?? policy?.visualTargetIdentity?.targetComponent?.file
  if (target) return [target]
  issues.push('cannot discover the page: pass --pages explicitly or record stage2/generated-ui-manifest.json')
  return []
}

function main() {
  const args = parseArgs(process.argv.slice(2))
  if (args.help) {
    process.stdout.write('usage: mandatory-audit.mjs --pages-from <runDir> --out <file> [--matrix <matrix>] [--md]\n')
    return
  }
  if (!args.out) fail(2, '--out is required')
  const issues = []
  const runDir = args['pages-from'] ? resolve(args['pages-from']) : null
  let projectRoot = args.project ? resolve(args.project) : null
  let pages = []
  if (args.pages) {
    pages = String(args.pages).split(',').map((item) => item.trim()).filter(Boolean)
  } else if (runDir) {
    const manifest = readJson(join(runDir, 'inputs-manifest.json'), 'inputs-manifest.json', issues)
    projectRoot = projectRoot ?? manifest?.integrationSnapshot?.projectRootPath ?? null
    pages = discoverPages(runDir, projectRoot, issues)
  } else {
    issues.push('one of --pages or --pages-from is required')
  }
  if (!projectRoot) issues.push('cannot resolve the project root; pass --project')
  if (issues.length > 0 && pages.length === 0) {
    for (const issue of issues) process.stderr.write(`mandatory-audit: ${issue}\n`)
    fail(2, 'invalid input')
  }

  const checks = []
  const files = []
  const baselinePath = args['design-baseline'] ?? (runDir ? join(runDir, 'design-baseline.json') : null)
  const baseline = baselinePath && existsSync(baselinePath) ? readBaseline(baselinePath, checks, runDir ?? projectRoot ?? '.') : null
  const designWidth = Number(args['design-width'] ?? logicalDesignWidth(baseline?.canvas) ?? 393)
  const pageTexts = []
  for (const page of pages) {
    const file = isAbsolute(page) ? page : join(projectRoot ?? '.', page)
    if (!existsSync(file)) {
      checks.push({ id: 'input', status: 'failed', severity: 'critical', summary: `page not found: ${page}`, evidence: [], fix: '', file: page })
      continue
    }
    const text = readFileSync(file, 'utf8')
    pageTexts.push(text)
    files.push({ file: relative(projectRoot ?? dirname(file), file).split('\\').join('/'), lines: text.split('\n').length, sha256: createHash('sha256').update(text).digest('hex') })
    checks.push(...auditPage(text, relative(projectRoot ?? dirname(file), file).split('\\').join('/'), designWidth))
  }

  const matrixPath = args.matrix ?? (runDir ? join(runDir, 'adaptation-matrix.json') : null)
  const allRaw = pageTexts.join('\n')
  const allSource = stripSource(allRaw)
  let matrix = null
  if (matrixPath && existsSync(matrixPath)) {
    try {
      matrix = parseJson(readFileSync(matrixPath, 'utf8'))
    } catch (error) {
      checks.push({ id: 'input-matrix', status: 'failed', severity: 'major', summary: `adaptation-matrix.json 不是合法 JSON：${error.message}`, evidence: [relative(projectRoot ?? '.', matrixPath).split('\\').join('/')], fix: '重新生成或用 device-scope/矩阵能力重写矩阵；不要手改 JSON', file: '' })
    }
  }
  const matrixIssues = matrix ? collectMatrixIssues(matrix, allSource) : []
  if (matrix) checks.push(...collectStructureChecks(matrix, allSource, allRaw), ...collectProvenanceChecks(matrix, { projectRoot, runDir }))

  const counts = { critical: 0, major: 0, minor: 0, passed: 0, notApplicable: 0 }
  for (const check of checks) {
    if (check.status === 'passed') counts.passed += 1
    else if (check.status === 'not-applicable') counts.notApplicable += 1
    else if (check.severity === 'critical') counts.critical += 1
    else if (check.severity === 'major') counts.major += 1
    else counts.minor += 1
  }
  // 矩阵问题统一按 major 记录（与 multidevice-mandatory.md 一致），不再把规则级问题升成 critical
  counts.major += matrixIssues.length

  const verdict = counts.critical + counts.major > 0 ? 'blocked' : 'passed'
  const report = {
    schemaVersion: 1,
    tool: 'mandatory-audit',
    toolVersion: TOOL_VERSION,
    files,
    checks,
    matrix: matrix ? { checked: true, path: relative(runDir ?? projectRoot ?? dirname(args.out), resolve(matrixPath)).split('\\').join('/'), issues: matrixIssues } : { checked: false, issues: [] },
    summary: counts,
    verdict,
    // 只记录不阻断：默认退出码恒为 0；需要 CI 强制的项目显式传 --fail-on-findings
    advisory: args['fail-on-findings'] !== true,
  }
  writeFileSync(args.out, `${JSON.stringify(report, null, 2)}\n`)
  if (args.md) {
    const md = [
      '# 多形态可运行性检查（强制层）',
      '',
      `- 结论：**${verdict === 'passed' ? '通过' : '有 finding'}**（critical ${counts.critical} / major ${counts.major} / minor ${counts.minor}）`,
      `- 定位：证据记录，**不阻断阶段**；critical/major 需在质量报告里逐条给出处置，且不得为迎合检查器改坏实现`,
      `- 页面：${files.map((file) => `\`${file.file}\``).join('、') || '无'}`,
      '',
      '| 检查 | 状态 | 级别 | 说明 |',
      '|---|---|---|---|',
      ...checks.map((check) => `| ${check.id} | ${check.status} | ${check.severity} | ${String(check.summary).replace(/\|/g, '\\|')} |`),
      ...(matrixIssues.length > 0 ? ['', '矩阵一致性：', ...matrixIssues.map((issue) => `- ${issue.message}`)] : []),
      '',
    ].join('\n')
    const mdPath = args.out.replace(/\.json$/i, '') + '.md'
    if (mdPath !== args.out) writeFileSync(mdPath, md)
  }
  process.stdout.write(`${JSON.stringify({ verdict, advisory: report.advisory, summary: counts, out: args.out })}\n`)
  if (args['fail-on-findings'] === true && verdict === 'blocked') process.exit(1)
}

main()
