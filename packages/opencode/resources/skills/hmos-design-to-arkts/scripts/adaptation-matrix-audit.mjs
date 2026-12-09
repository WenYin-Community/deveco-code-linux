#!/usr/bin/env node

import { existsSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import { dirname, isAbsolute, join, relative, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describeDesignBaselineConflict, getDeviceScopeDecision, resolveObservedBaseline, scopeTargetsForBaseline, validateAdaptationMatrix } from './adaptation-contract.mjs'

export const SCENE_SKILLS = Object.freeze({
  'SCENE-02': 'hmos-multidevice-fold-state',
  'SCENE-03': 'hmos-multidevice-avoid-areas',
  'SCENE-04': 'hmos-multidevice-interaction-methods',
  'SCENE-05': 'hmos-multidevice-natural-orientation',
  'SCENE-06': 'hmos-multidevice-hardware-access',
})

const CORE_ENTRY = 'hmos-multidevice-scenario-entry'
const CORE_WINDOW = 'hmos-multidevice-screen-window-size'
const VALIDATION_FILE = 'references/multi-device-verification.md'
const SCENE_IDS = Array.from({ length: 7 }, (_, index) => `SCENE-${String(index + 1).padStart(2, '0')}`)
const REQUEST_SCENES = {
  fold: 'SCENE-02',
  avoid: 'SCENE-03',
  interaction: 'SCENE-04',
  orientation: 'SCENE-05',
  hardware: 'SCENE-06',
}
const BASIS_RANK = { explicit: 3, observed: 2, inferred: 1 }

function readJson(path) {
  const raw = readFileSync(path, 'utf8')
  return JSON.parse(raw.charCodeAt(0) === 0xfeff ? raw.slice(1) : raw)
}

function object(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function unique(values) {
  return [...new Set(values)]
}

function strongestBasis(...values) {
  return values.filter(Boolean).sort((left, right) => (BASIS_RANK[right] ?? 0) - (BASIS_RANK[left] ?? 0))[0] ?? 'observed'
}

function baseScene(id, evidenceRefs) {
  return {
    id,
    status: 'not-triggered',
    basis: 'observed',
    reason: '已检查当前范围与证据，未发现正向场景信号',
    evidenceRefs: unique(['requirement-clarification.json#/deviceScope', ...evidenceRefs]),
    decision: 'not-required',
    fallback: '',
    verify: {
      methods: ['static'],
      expect: '输入扫描未命中该场景，未读取其条件知识或生成实现规则',
      evidenceRefs: [],
    },
  }
}

function verification(expect, methods = ['static']) {
  return { methods, expect, evidenceRefs: [] }
}

function requestedEvidence(scene, scope) {
  if (scene === 'SCENE-01') return ['requirement-clarification.json#/deviceScope/targets']
  if (scene === 'SCENE-07') return ['requirement-clarification.json#/deviceScope/requestedScenes']
  const request = Object.entries(REQUEST_SCENES).find(([, id]) => id === scene)?.[0]
  const index = request ? scope.requestedScenes.indexOf(request) : -1
  return index >= 0
    ? [`requirement-clarification.json#/deviceScope/requestedScenes/${index}`]
    : ['requirement-clarification.json#/deviceScope']
}

function foldValidationSignal(scope) {
  // The neutral `foldable` value means "foldable, subtype unknown"; it still
  // carries the fold signal, so the prefix check must not miss it.
  return scope.targets.some((target) => target === 'foldable' || target.startsWith('foldable-')) ||
    scope.windowStates.some((state) => ['folded', 'half-folded', 'expanded', 'triple-screen'].includes(state))
}

export function routeAdaptationScenes(input) {
  const scope = input.deviceScope
  const decision = getDeviceScopeDecision(scope)
  if (!decision.enabled) {
    return { sceneDecisions: [], knowledgeSources: [], degradations: [], openQuestions: [], canProduceMatrix: false }
  }
  const evidence = Array.isArray(input.evidence) ? input.evidence : []
  const scenes = Object.fromEntries(SCENE_IDS.map((id) => [id, baseScene(id, [])]))
  const appliedScenes = new Set(input.appliedScenes ?? [])
  const noChangeScenes = new Set(input.noChangeScenes ?? [])
  const evidenceFor = (id) => evidence.filter((entry) => entry?.scene === id)

  scenes['SCENE-01'] = {
    ...baseScene('SCENE-01', ['stage2/component-analysis.md']),
    status: 'triggered',
    basis: strongestBasis(scope.scopeSource === 'user' || scope.adaptationMode === 'requested' ? 'explicit' : 'inferred'),
    reason: '多设备适配已启用，窗口布局核心必须评估；同档归并允许 no-change',
    decision: appliedScenes.has('SCENE-01') ? 'applied' : 'no-change',
    verify: verification('核心窗口资料完成形态投影与档位归并；同档时记录无需代码增量及验证方式'),
  }
  scenes['SCENE-01'].evidenceRefs = requestedEvidence('SCENE-01', scope)

  for (const [request, id] of Object.entries(REQUEST_SCENES)) {
    if (!scope.requestedScenes.includes(request)) continue
    scenes[id] = {
      ...scenes[id],
      status: 'triggered',
      basis: 'explicit',
      reason: `当前用户或明确 PRD 请求 ${request} 场景`,
      evidenceRefs: requestedEvidence(id, scope),
      decision: appliedScenes.has(id) ? 'applied' : 'no-change',
      verify: verification('显式请求已评估；no-change 只用于现有系统/响应式基线/工程行为已满足并给出验证'),
    }
  }
  if (scope.windowStates.includes('half-folded') || (scope.windowStates.includes('folded') && scope.windowStates.includes('expanded'))) {
    scenes['SCENE-02'] = {
      ...scenes['SCENE-02'],
      status: 'triggered',
      basis: 'explicit',
      reason: '显式半折态或折叠+展开动态覆盖要求',
      decision: appliedScenes.has('SCENE-02') ? 'applied' : 'no-change',
      verify: verification('折展动态行为与状态连续性已评估'),
    }
  }
  for (const id of SCENE_IDS) {
    const positive = evidenceFor(id).filter((entry) => entry.uncertain !== true)
    if (positive.length > 0) {
      scenes[id] = {
        ...scenes[id],
        status: 'triggered',
        basis: strongestBasis(scenes[id].status === 'triggered' ? scenes[id].basis : undefined, ...positive.map((entry) => entry.basis)),
        reason: positive.map((entry) => entry.reason).filter(Boolean).join('；') || scenes[id].reason,
        evidenceRefs: unique([...scenes[id].evidenceRefs, ...positive.flatMap((entry) => entry.evidenceRefs ?? [])]),
        decision: appliedScenes.has(id) ? 'applied' : noChangeScenes.has(id) ? 'no-change' : scenes[id].decision === 'not-required' ? 'no-change' : scenes[id].decision,
        verify: verification('命中场景已读取对应资料并给出应用、复用或降级结论及验证'),
      }
    }
  }
  if (scope.requestedScenes.includes('validation')) {
    scenes['SCENE-07'] = foldValidationSignal(scope)
      ? {
          ...scenes['SCENE-07'],
          status: 'unknown',
          basis: 'explicit',
          reason: '存在多形态验证意图，但缺少具体折叠/悬停/展开/三屏验证行为',
          decision: 'pending',
          fallback: '保留普通验证，不提前读取折叠多形态验证资料',
          verify: verification('具体多形态验证行为待澄清；不得将普通验证写成 SCENE-07 已通过'),
        }
      : scenes['SCENE-07']
  }
  const validationEvidence = evidenceFor('SCENE-07').filter((entry) => entry.uncertain !== true)
  if (validationEvidence.length > 0) {
    scenes['SCENE-07'] = {
      ...scenes['SCENE-07'],
      status: 'triggered',
      basis: strongestBasis(...validationEvidence.map((entry) => entry.basis)),
      reason: validationEvidence.map((entry) => entry.reason).filter(Boolean).join('；'),
      evidenceRefs: unique([...requestedEvidence('SCENE-07', scope), ...validationEvidence.flatMap((entry) => entry.evidenceRefs ?? [])]),
      decision: input.phase === 'val' ? 'applied' : 'planned',
      verify: verification(input.phase === 'val' ? '按入口验证资料记录实际形态、窗口尺寸和执行证据' : '设计期仅计划；进入 VAL 后读取入口验证资料并转为实际结论'),
    }
  }
  for (const id of SCENE_IDS) {
    const uncertain = evidenceFor(id).filter((entry) => entry.uncertain === true)
    if (uncertain.length === 0 || (id === 'SCENE-07' ? validationEvidence.length > 0 : scenes[id].status === 'triggered' && !(id === 'SCENE-07' && scope.requestedScenes.includes('validation') && scenes[id].decision === 'pending'))) continue
    scenes[id] = {
      ...scenes[id],
      status: 'unknown',
      basis: strongestBasis(...uncertain.map((entry) => entry.basis)),
      reason: uncertain.map((entry) => entry.reason).filter(Boolean).join('；') || '有相关信号但证据不足',
      evidenceRefs: unique([...scenes[id].evidenceRefs, ...uncertain.flatMap((entry) => entry.evidenceRefs ?? [])]),
      decision: 'pending',
      fallback: '保持 响应式基线/当前核心，不生成该场景的推测实现',
      verify: verification('未知信号保持 pending，关联 openQuestion 或明确 fallback'),
    }
  }

  const versions = input.versions ?? {}
  const missingSkills = new Set(input.missingSkills ?? [])
  const dependencyChoices = input.dependencyChoices ?? {}
  // 只有本轮确实读过（并留下引用片段）的文件才能记 read；传了 reads 但没命中时记 planned。
  // 不传 reads（历史调用）时保留"按路由记 read"的旧行为，质量审计会因缺 quote 拒绝它。
  const hasReadInput = Array.isArray(input.reads)
  const readQuotes = new Map(
    (hasReadInput ? input.reads : [])
      .filter((entry) => object(entry) && typeof entry.skill === 'string' && typeof entry.quote === 'string' && entry.quote.trim().length >= 12)
      .map((entry) => [`${entry.skill}\0${typeof entry.file === 'string' && entry.file.length > 0 ? entry.file : 'SKILL.md'}`, entry.quote.trim()]),
  )
  const knowledgeSources = []
  const degradations = []
  const openQuestions = []
  let canProduceMatrix = true
  const record = (skill, role, sceneIds, file = 'SKILL.md') => {
    const missing = missingSkills.has(skill) || versions[skill] === undefined
    const reasonCode = missingSkills.has(skill) ? 'not-installed' : 'invalid-frontmatter'
    const quote = readQuotes.get(`${skill}\0${file}`)
    const readStatus = missing ? 'missing' : quote ? 'read' : hasReadInput ? 'planned' : 'read'
    const entry = { skill, version: missing ? null : versions[skill], file, sceneIds, role, readStatus, ...(quote ? { quote } : {}) }
    knowledgeSources.push(entry)
    return { missing, reasonCode, read: readStatus === 'read' }
  }
  for (const [skill, role] of [[CORE_ENTRY, 'entry'], [CORE_WINDOW, 'core']]) {
    const result = record(skill, role, SCENE_IDS)
    if (result.missing || (!result.read && hasReadInput)) canProduceMatrix = false
  }
  for (const resource of input.coreResources ?? []) {
    const result = record(resource.skill, 'core', resource.sceneIds ?? ['SCENE-01'], resource.file)
    if (result.missing || (!result.read && hasReadInput)) canProduceMatrix = false
  }
  for (const [id, skill] of Object.entries(SCENE_SKILLS)) {
    if (scenes[id].status !== 'triggered') continue
    const result = record(skill, 'scene', [id])
    if (!result.missing) continue
    const choice = dependencyChoices[id]
    if (choice === 'keep-core') {
      scenes[id] = { ...scenes[id], decision: 'degraded', fallback: `保留 响应式基线 与 SCENE-01 核心；${skill} 不可用，未生成该场景实现` }
      degradations.push({
        id: `D-${id}-01`,
        sceneId: id,
        skill,
        reasonCode: result.reasonCode,
        impact: `${skill} 不可用，本次不能完成 ${id} 评估；窗口布局核心继续`,
        fallback: { behavior: '保留 响应式基线 与 SCENE-01 核心，原请求保留为 triggered+degraded' },
        decision: 'keep-core',
        evidenceRefs: ['prompt://current#keep-core'],
      })
    } else {
      scenes[id] = { ...scenes[id], status: 'unknown', decision: 'pending', fallback: `等待安装 ${skill} 或由用户选择 keep-core` }
    }
  }
  if (scenes['SCENE-07'].status === 'triggered' && input.phase === 'val') {
    const quote = readQuotes.get(`${CORE_ENTRY}\0${VALIDATION_FILE}`)
    const entry = {
      skill: CORE_ENTRY,
      version: versions[CORE_ENTRY] ?? null,
      file: VALIDATION_FILE,
      sceneIds: ['SCENE-07'],
      role: 'validation',
      readStatus: versions[CORE_ENTRY] ? (quote ? 'read' : hasReadInput ? 'planned' : 'read') : 'missing',
      ...(quote ? { quote } : {}),
    }
    knowledgeSources.push(entry)
  } else if (scenes['SCENE-07'].decision === 'planned') {
    knowledgeSources.push({ skill: CORE_ENTRY, version: versions[CORE_ENTRY] ?? null, file: VALIDATION_FILE, sceneIds: ['SCENE-07'], role: 'validation', readStatus: 'planned' })
  }
  for (const scene of Object.values(scenes)) {
    if (scene.status !== 'unknown') continue
    openQuestions.push({
      id: `Q-${scene.id}-01`,
      sceneIds: [scene.id],
      question: `请补充 ${scene.id} 的具体行为、目标与验证边界，或确认维持当前 fallback`,
      reason: scene.reason,
      evidenceRefs: scene.evidenceRefs,
      affectedRuleIds: [],
      status: 'open',
      fallback: { scene: scene.id, behavior: scene.fallback || '保持 响应式基线/当前核心，不生成推测实现' },
      resolution: null,
    })
  }
  return {
    sceneDecisions: Object.values(scenes),
    knowledgeSources,
    degradations,
    openQuestions,
    canProduceMatrix,
  }
}

function finding(path, message, rule, severity = 'error') {
  return { path, message, rule, severity }
}

function duplicateIssues(items, path, rule) {
  const seen = new Map()
  const issues = []
  for (const [index, value] of items.entries()) {
    if (seen.has(value)) issues.push(finding(`${path}[${index}]`, `duplicate value ${value}`, rule))
    seen.set(value, index)
  }
  return issues
}

function resolveReference(reference, runDir, projectRoot) {
  const [path] = reference.split('#')
  if (reference.startsWith('prompt://current')) return null
  if (reference.startsWith('project://')) {
    if (!projectRoot) return { error: 'projectRoot is unavailable' }
    const resolved = resolve(projectRoot, path.slice('project://'.length))
    const rel = relative(projectRoot, resolved)
    if (rel.startsWith('..') || isAbsolute(rel)) return { error: 'project reference escapes projectRoot' }
    return { path: resolved }
  }
  if (!runDir) return { error: 'runDir is unavailable' }
  const resolved = resolve(runDir, path)
  const rel = relative(runDir, resolved)
  if (rel.startsWith('..') || isAbsolute(rel)) return { error: 'run reference escapes runDir' }
  return { path: resolved }
}

function allReferences(matrix) {
  const refs = []
  const visit = (value, path) => {
    if (Array.isArray(value)) {
      for (const [index, child] of value.entries()) visit(child, `${path}[${index}]`)
      return
    }
    if (!object(value)) return
    for (const [key, child] of Object.entries(value)) {
      const childPath = `${path}.${key}`
      if ((key === 'deviceScopePath' || key === 'responsiveStrategyPath') && typeof child === 'string') refs.push({ reference: child, path: childPath })
      if (['evidenceRefs', 'sourceRefs', 'responsiveBaselineRefs'].includes(key) && Array.isArray(child)) {
        for (const [index, reference] of child.entries()) {
          if (typeof reference === 'string') refs.push({ reference, path: `${childPath}[${index}]` })
        }
      }
      visit(child, childPath)
    }
  }
  visit(matrix, '$')
  return refs
}

function sceneSourceRules(matrix, context, errors, warnings) {
  const byScene = new Map(matrix.sceneDecisions.map((scene) => [scene.id, scene]))
  const rulesByScene = new Map(SCENE_IDS.map((id) => [id, matrix.rules.filter((rule) => rule.scene === id)]))
  for (const scene of matrix.sceneDecisions) {
    const rules = rulesByScene.get(scene.id) ?? []
    if (['not-triggered', 'unknown', 'degraded'].includes(scene.decision) || scene.status !== 'triggered' && scene.decision !== 'planned') {
      if (rules.length > 0) errors.push(finding(`$.sceneDecisions.${scene.id}`, `${scene.status}/${scene.decision} must not contain active implementation rules`, 'scene-rules'))
    }
    if (scene.decision === 'applied' && scene.id !== 'SCENE-07' && rules.length === 0) {
      errors.push(finding(`$.sceneDecisions.${scene.id}`, 'applied scene requires at least one corresponding rule', 'scene-rules'))
    }
    if (scene.decision === 'no-change' && (!scene.reason || !scene.verify?.expect || scene.verify.methods.length === 0)) {
      errors.push(finding(`$.sceneDecisions.${scene.id}`, 'no-change requires reason and verification', 'no-change'))
    }
    if (scene.decision === 'planned' && scene.id !== 'SCENE-07') {
      errors.push(finding(`$.sceneDecisions.${scene.id}`, 'planned is only valid for SCENE-07', 'scene-validation'))
    }
  }
  for (const question of matrix.openQuestions) {
    for (const id of question.sceneIds) {
      if (byScene.get(id)?.status === 'not-triggered') {
        errors.push(finding(`$.openQuestions.${question.id}`, 'not-triggered scene cannot carry an unresolved positive-evidence question', 'unknown-scene'))
      }
    }
  }
  const scope = context.deviceScope
  if (!scope) return
  for (const [request, id] of Object.entries(REQUEST_SCENES)) {
    if (scope.requestedScenes.includes(request) && byScene.get(id)?.status === 'not-triggered') {
      errors.push(finding(`$.sceneDecisions.${id}`, `explicit ${request} request was silently deleted`, 'request-preservation'))
    }
  }
  if (scope.requestedScenes.includes('validation') && foldValidationSignal(scope) && byScene.get('SCENE-07')?.status === 'not-triggered') {
    errors.push(finding('$.sceneDecisions.SCENE-07', 'fold validation request was silently deleted', 'request-preservation'))
  }
}

function knowledgeIssues(matrix, context, errors, warnings) {
  const sources = matrix.knowledgeSources
  for (const skill of [CORE_ENTRY, CORE_WINDOW]) {
    if (!sources.some((source) => source.skill === skill && source.readStatus === 'read' && source.file === 'SKILL.md' && typeof source.version === 'string')) {
      errors.push(finding('$.knowledgeSources', `core skill is missing or unreadable: ${skill}; a complete matrix is forbidden`, 'core-dependency'))
    }
  }
  const byScene = new Map(matrix.sceneDecisions.map((scene) => [scene.id, scene]))
  for (const source of sources) {
    if (source.skill === 'hmos-multidevice-adaptation-spec') errors.push(finding('$.knowledgeSources', 'adaptation-spec is forbidden', 'forbidden-skill'))
    if (source.readStatus === 'read' && (typeof source.version !== 'string' || source.version.length === 0 || source.version.includes('<actual') || source.version.includes('README'))) {
      errors.push(finding('$.knowledgeSources', `invalid actual metadata.version for ${source.skill}`, 'source-version'))
    }
    if (source.readStatus === 'read') verifyReadEvidence(source, context, errors, warnings)
    for (const id of source.sceneIds) {
      if (source.role === 'scene' && source.readStatus === 'read' && byScene.get(id)?.status !== 'triggered') {
        errors.push(finding(`$.knowledgeSources.${source.skill}`, `untriggered ${id} must not have a read record`, 'conditional-read'))
      }
    }
    if (source.role === 'validation' && source.readStatus === 'read' && (context.phase !== 'val' || byScene.get('SCENE-07')?.status !== 'triggered')) {
      errors.push(finding('$.knowledgeSources', 'SCENE-07 validation document was read before VAL or without a triggered scene', 'validation-read'))
    }
    if (source.readStatus === 'planned' && source.role === 'validation' && context.phase === 'val') {
      errors.push(finding('$.knowledgeSources', 'during VAL the validation document must be actually read, not planned', 'validation-read'))
    }
  }
  const readKeys = new Set(sources.filter((source) => source.readStatus === 'read').map((source) => `${source.skill}\0${source.version}\0${source.file}`))
  for (const rule of matrix.rules) {
    for (const source of [rule.source, ...rule.sourceRefs]) {
      if (source.skill === 'hmos-multidevice-adaptation-spec' || source.file.toLowerCase().includes('readme')) {
        errors.push(finding(`$.rules.${rule.id}.source`, 'forbidden or README knowledge source', 'source-version'))
        continue
      }
      if (typeof source.version !== 'string' || source.version.includes('<actual')) {
        errors.push(finding(`$.rules.${rule.id}.source`, 'version must be actual SKILL.md frontmatter metadata.version', 'source-version'))
        continue
      }
      if (!readKeys.has(`${source.skill}\0${source.version}\0${source.file}`)) {
        errors.push(finding(`$.rules.${rule.id}.source`, `rule source was not actually read with the same version: ${source.skill}@${source.version}/${source.file}`, 'source-version'))
      }
    }
  }
}

// 「读过」必须可核对：引用片段要能在实际技能文件里找到，未安装的技能不能声称已读。
export function auditReadProvenance(sources, context = {}) {
  const findings = []
  const roots = skillRoots(context)
  for (const source of Array.isArray(sources) ? sources : []) {
    if (source?.readStatus !== 'read') continue
    const quote = typeof source.quote === 'string' ? source.quote.trim() : ''
    if (quote.length < 12) {
      findings.push({ skill: source.skill, file: source.file, severity: 'error', message: `read record for ${source.file} carries no quotable evidence` })
      continue
    }
    if (roots.length === 0) {
      findings.push({ skill: source.skill, file: source.file, severity: 'error', message: 'cannot resolve skill install roots, so the claimed read cannot be verified' })
      continue
    }
    const skillDir = roots.map((root) => join(root, source.skill)).find((dir) => existsSync(dir))
    if (!skillDir) {
      findings.push({ skill: source.skill, file: source.file, severity: 'error', message: `${source.skill} is not installed, so it cannot be recorded as read` })
      continue
    }
    const file = join(skillDir, source.file)
    if (!existsSync(file)) {
      findings.push({ skill: source.skill, file: source.file, severity: 'error', message: `${source.file} does not exist in ${source.skill}` })
      continue
    }
    if (!quoteKey(readFileSync(file, 'utf8')).includes(quoteKey(quote))) {
      findings.push({ skill: source.skill, file: source.file, severity: 'error', message: `quoted evidence was not found in ${source.skill}/${source.file}` })
    }
  }
  return findings
}

function verifyReadEvidence(source, context, errors, warnings) {
  if (context.verifyQuotes !== true) return
  for (const entry of auditReadProvenance([source], context)) {
    const target = entry.severity === 'error' ? errors : warnings
    target.push(finding(`$.knowledgeSources.${entry.skill}`, entry.message, 'source-quote', entry.severity))
  }
}

function skillRoots(context) {
  const home = process.env.USERPROFILE ?? process.env.HOME ?? ''
  const roots = [...(Array.isArray(context.skillRoots) ? context.skillRoots : [])]
  if (home) roots.push(join(home, '.agents', 'skills'))
  if (context.projectRoot) roots.push(join(context.projectRoot, '.agents', 'skills'), join(context.projectRoot, '.deveco', 'skills'))
  if (home) roots.push(join(home, '.config', 'deveco', 'skills'))
  return roots
}

// 比较时去掉空白与常见 Markdown 标记，避免把排版差异当成没读过。
function quoteKey(text) {
  return String(text)
    .replace(/[\s*`#>|_-]/g, '')
    .toLowerCase()
}

function referenceIssues(matrix, context, errors) {
  for (const { reference, path } of allReferences(matrix)) {
    const basename = reference.split('#')[0].replaceAll('\\', '/').split('/').at(-1)
    if (['design-doc.md', 'adaptation-review.json', 'adaptation-review.md'].includes(basename)) {
      errors.push(finding(path, `downstream or self-referential evidence is forbidden: ${reference}`, 'reference-cycle'))
      continue
    }
    if (!context.runDir && !context.projectRoot && !reference.startsWith('prompt://current')) continue
    const resolved = resolveReference(reference, context.runDir, context.projectRoot)
    if (!resolved) continue
    if (resolved.error) {
      errors.push(finding(path, `${reference}: ${resolved.error}`, 'reference-path'))
      continue
    }
    if (!existsSync(resolved.path) || !statSync(resolved.path).isFile() || statSync(resolved.path).size === 0) {
      errors.push(finding(path, `evidence file is missing or empty: ${reference}`, 'reference-path'))
    }
  }
}

export function discoverAdaptationPages(runDir) {
  const manifestPath = join(runDir, 'inputs-manifest.json')
  const manifest = existsSync(manifestPath) ? readJson(manifestPath) : null
  const projectRootPath = manifest?.integrationSnapshot?.projectRootPath ?? manifest?.projectRootPath
  const projectRoot = typeof projectRootPath === 'string' && projectRootPath.length > 0
    ? isAbsolute(projectRootPath) ? projectRootPath : resolve(runDir, projectRootPath)
    : null
  const generated = existsSync(join(runDir, 'stage2/generated-ui-manifest.json')) ? readJson(join(runDir, 'stage2/generated-ui-manifest.json')) : null
  if (typeof generated?.page?.file === 'string' && generated.page.file.length > 0) return { projectRoot, pages: [generated.page.file] }
  const startup = existsSync(join(runDir, 'startup-page-policy.json')) ? readJson(join(runDir, 'startup-page-policy.json')) : null
  const page = startup?.targetPageFile ?? startup?.visualTargetIdentity?.targetComponent?.file
  if (typeof page === 'string' && page.length > 0) return { projectRoot, pages: [page] }
  return { projectRoot, pages: [] }
}

export function collectAdaptationMatrixIssues(matrix, context = {}) {
  const errors = validateAdaptationMatrix(matrix).map((message) => {
    const split = message.indexOf(' ')
    return finding(message.slice(0, split), message.slice(split + 1), 'schema')
  })
  // 后续逻辑无条件解引用这些数组；矩阵不符合 schema 时让 schema 错误成为唯一报告，
  // 不要抛 TypeError——那样调用方只拿到一句 "Cannot read properties of undefined"，
  // 拿不到逐条错误清单，阶段也交不出去。
  if (!object(matrix) || !matrixArraysPresent(matrix)) {
    return { errors, warnings: [] }
  }
  const warnings = []
  errors.push(...duplicateIssues(matrix.sceneDecisions.map((scene) => scene.id), '$.sceneDecisions', 'scene-ids'))
  errors.push(...duplicateIssues(matrix.tiers.map((tier) => tier.tierId), '$.tiers', 'tier-ids'))
  errors.push(...duplicateIssues(matrix.rules.map((rule) => rule.id), '$.rules', 'rule-ids'))
  errors.push(...duplicateIssues(matrix.interactionContract.map((entry) => entry.id), '$.interactionContract', 'interaction-ids'))
  errors.push(...duplicateIssues(matrix.openQuestions.map((question) => question.id), '$.openQuestions', 'question-ids'))
  if (matrix.sceneDecisions.map((scene) => scene.id).join(',') !== SCENE_IDS.join(',')) {
    errors.push(finding('$.sceneDecisions', 'SCENE-01..07 must each occur once in stable order', 'scene-ids'))
  }
  const baselines = matrix.tiers.filter((tier) => tier.isBaseline)
  if (baselines.length !== 1 || baselines[0]?.tierId !== matrix.baseline?.tierId) {
    errors.push(finding('$.baseline', 'exactly one baseline tier must match baseline.tierId', 'baseline'))
  }
  // The baseline describes the design input, so observed evidence wins over the
  // declared scope. Historical runs without design-baseline.json keep the old
  // deviceScope comparison.
  const observedBaseline = context.designBaseline?.canvas && context.deviceScope
    ? resolveObservedBaseline({ targets: scopeTargetsForBaseline(context.deviceScope), canvas: context.designBaseline.canvas })
    : null
  const expectedBaseline = observedBaseline?.value ?? context.deviceScope?.baselineForm
  if (expectedBaseline && matrix.baseline?.formFactorId !== expectedBaseline) {
    errors.push(finding('$.baseline.formFactorId', observedBaseline
      ? `baseline must equal the form derived from design-baseline.json (${expectedBaseline})`
      : 'baseline must equal deviceScope.baselineForm', 'baseline'))
  }
  // The conflict trap only applies to a range the user narrowed on purpose: the
  // default scope already covers every family, so a wide canvas is not a
  // contradiction.
  if (observedBaseline && context.deviceScope?.scopeSource === 'user') {
    const conflict = describeDesignBaselineConflict({
      targets: scopeTargetsForBaseline(context.deviceScope),
      canvas: context.designBaseline.canvas,
      declaredBaseline: context.deviceScope.baselineForm,
    })
    if (conflict !== null && !context.designBaseline.conflict) {
      errors.push(finding('$.baseline.formFactorId', `design baseline ${observedBaseline.value} contradicts the recorded scope; record the conflict in design-baseline.json (${conflict.summary})`, 'baseline'))
    }
  }
  const ruleIds = new Set(matrix.rules.map((rule) => rule.id))
  const questionIds = new Set(matrix.openQuestions.map((question) => question.id))
  const refs = [
    ...matrix.tiers.flatMap((tier) => tier.ruleRefs),
    ...matrix.tiers.flatMap((tier) => tier.corrections.flatMap((entry) => entry.ruleRefs)),
    ...matrix.interactionContract.flatMap((entry) => entry.ruleRefs),
  ]
  for (const id of refs) {
    if (!ruleIds.has(id)) errors.push(finding('$.rules', `dangling rule reference: ${id}`, 'rule-refs'))
  }
  for (const question of matrix.openQuestions) {
    for (const id of question.affectedRuleIds) if (!ruleIds.has(id)) errors.push(finding(`$.openQuestions.${question.id}`, `dangling affected rule: ${id}`, 'rule-refs'))
  }
  for (const rule of matrix.rules) {
    for (const id of rule.questionRefs) if (!questionIds.has(id)) errors.push(finding(`$.rules.${rule.id}.questionRefs`, `dangling question reference: ${id}`, 'question-refs'))
    if (rule.status === 'confirmed' && rule.questionRefs.some((id) => matrix.openQuestions.find((question) => question.id === id)?.status !== 'resolved')) {
      errors.push(finding(`$.rules.${rule.id}`, 'confirmed rule cannot retain unresolved questions', 'confirmed-rule'))
    }
    if (rule.resolution?.decidedBy === 'user' && rule.resolution.evidenceRefs.length === 0) {
      errors.push(finding(`$.rules.${rule.id}.resolution`, 'user resolution requires explicit evidence', 'resolution'))
    }
    if (rule.resolution && !rule.resolution.questionRef && rule.status === 'confirmed' && rule.resolution.decidedBy !== 'user' && rule.resolution.decidedBy !== 'platform-skill') {
      errors.push(finding(`$.rules.${rule.id}.resolution`, 'unresolved default conflict cannot be confirmed', 'resolution'))
    }
  }
  sceneSourceRules(matrix, context, errors, warnings)
  knowledgeIssues(matrix, context, errors, warnings)
  if (context.runDir || context.projectRoot) referenceIssues(matrix, context, errors)
  if (context.pages) {
    const pageTexts = Object.entries(context.pages)
    for (const rule of matrix.rules) {
      if (!pageTexts.some(([, text]) => text.includes(rule.id))) {
        warnings.push(finding(`$.rules.${rule.id}`, `rule ID was not found in the discovered ArkTS pages; verify code location`, 'code-location', 'warning'))
      }
    }
  }
  errors.sort(compareFindings)
  warnings.sort(compareFindings)
  return { errors, warnings }
}

// 校验器之外的逐条分析会直接遍历这些数组；任何一个缺失都说明矩阵不符合 schema，
// 此时只报 schema 错误，不进入逐条分析。可选对象（resolution）存在时，其内部数组同样要可枚举。
function matrixArraysPresent(matrix) {
  const top = [matrix.sceneDecisions, matrix.rules, matrix.tiers, matrix.knowledgeSources, matrix.openQuestions, matrix.interactionContract]
  if (!top.every(Array.isArray)) return false
  const arrays = [
    ...matrix.tiers.flatMap((tier) => [tier?.ruleRefs, tier?.corrections]),
    ...matrix.tiers.flatMap((tier) => (Array.isArray(tier?.corrections) ? tier.corrections.map((correction) => correction?.ruleRefs) : [])),
    ...matrix.rules.flatMap((rule) => [rule?.questionRefs, rule?.sourceRefs]),
    ...matrix.interactionContract.flatMap((entry) => [entry?.ruleRefs]),
    ...matrix.openQuestions.map((question) => question?.affectedRuleIds),
  ]
  if (!arrays.every(Array.isArray)) return false
  return (
    matrix.sceneDecisions.every((scene) => Array.isArray(scene?.verify?.methods)) &&
    matrix.rules.every((rule) => rule?.resolution === undefined || Array.isArray(rule.resolution.evidenceRefs))
  )
}

function compareFindings(left, right) {
  return left.path.localeCompare(right.path) || left.rule.localeCompare(right.rule) || left.message.localeCompare(right.message)
}

function renderMarkdown(report) {
  const lines = [
    '# Adaptation review',
    '',
    `- matrix: ${report.matrix}`,
    `- errors: ${report.summary.errors}`,
    `- warnings: ${report.summary.warnings}`,
    `- sceneDecisions: ${report.summary.sceneDecisions}`,
    '',
  ]
  for (const scene of report.sceneDecisions) {
    lines.push(`- ${scene.id}: ${scene.status} / ${scene.basis} / ${scene.decision}`)
  }
  for (const item of [...report.errors, ...report.warnings]) {
    lines.push(`- [${item.severity}] ${item.rule} ${item.path}: ${item.message}`)
  }
  return `${lines.join('\n')}\n`
}

export function runAdaptationAudit(options) {
  const matrixPath = resolve(options.matrix)
  const runDir = resolve(options.pagesFrom)
  const matrix = readJson(matrixPath)
  const clarificationPath = join(runDir, 'requirement-clarification.json')
  const clarification = existsSync(clarificationPath) ? readJson(clarificationPath) : null
  const baselinePath = join(runDir, 'design-baseline.json')
  const designBaseline = existsSync(baselinePath) ? readJson(baselinePath) : null
  const discovery = discoverAdaptationPages(runDir)
  const pages = Object.fromEntries(discovery.pages.map((page) => {
    if (!discovery.projectRoot) return [page, '']
    const path = resolve(discovery.projectRoot, page)
    return [page, existsSync(path) ? readFileSync(path, 'utf8') : '']
  }))
  const { errors, warnings } = collectAdaptationMatrixIssues(matrix, {
    runDir,
    projectRoot: discovery.projectRoot,
    deviceScope: clarification?.deviceScope,
    designBaseline,
    pages,
    phase: options.phase ?? 'design',
    verifyQuotes: options.verifyReads === true,
  })
  // schema 违规的矩阵也要产出稳定报告：场景列表按可枚举的部分渲染，不因缺字段崩溃
  const scenes = object(matrix) && Array.isArray(matrix.sceneDecisions) ? matrix.sceneDecisions : []
  const report = {
    schemaVersion: 1,
    matrix: relative(runDir, matrixPath).replaceAll('\\', '/'),
    inputs: discovery.pages,
    sceneDecisions: scenes.map((scene) => ({
      id: scene?.id,
      status: scene?.status,
      basis: scene?.basis,
      decision: scene?.decision,
    })),
    errors,
    warnings,
    summary: {
      errors: errors.length,
      warnings: warnings.length,
      sceneDecisions: scenes.length,
      parseDegraded: 0,
    },
  }
  const out = resolve(options.out)
  writeFileSync(out, `${JSON.stringify(report, null, 2)}\n`, 'utf8')
  if (options.md) writeFileSync(out.replace(/\.json$/i, '') + '.md', renderMarkdown(report), 'utf8')
  return { report, exitCode: errors.length > 0 ? 2 : 0 }
}

function parseArgs(argv) {
  const result = { md: false }
  for (let index = 0; index < argv.length; index += 1) {
    const token = argv[index]
    if (token === '--md') {
      result.md = true
      continue
    }
    if (!token.startsWith('--')) throw new Error(`unexpected argument: ${token}`)
    const key = token.slice(2)
    const value = argv[index + 1]
    if (!value || value.startsWith('--')) throw new Error(`missing value for --${key}`)
    result[key] = value
    index += 1
  }
  return result
}

const isMain = process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)
if (isMain) {
  try {
    const args = parseArgs(process.argv.slice(2))
    if (!args.matrix || !args['pages-from'] || !args.out) throw new Error('pass --matrix <file> --pages-from <runDir> --out <review.json> [--md]')
    const { report, exitCode } = runAdaptationAudit({ matrix: args.matrix, pagesFrom: args['pages-from'], out: args.out, md: args.md, phase: args.phase })
    process.stdout.write(`adaptation-audit: ${report.summary.errors} errors, ${report.summary.warnings} warnings → ${args.out}\n`)
    process.exit(exitCode)
  } catch (error) {
    process.stderr.write(`adaptation-audit: ${error.message}\n`)
    process.exit(2)
  }
}
