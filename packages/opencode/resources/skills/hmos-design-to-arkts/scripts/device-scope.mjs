#!/usr/bin/env node
// Persist the multi-device device scope for one d2a run.
//
// The device range is no longer a question: a new run targets every supported
// family unless the request says otherwise. The only question left is how to get
// the 1+6 packages when they are missing, so this script owns both the scope
// write and the frozen question text.

import { existsSync, lstatSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { basename, dirname, join, resolve } from 'node:path'
import { getDependencyDecisionPrompt, getDeviceScopeDecision, resolveDeviceScope } from './adaptation-contract.mjs'

const USAGE =
  'usage: node scripts/device-scope.mjs --clarification <requirement-clarification.json> --input <answers.json> [--project <projectRoot>] [--dry-run]'

function fail(message, code = 1) {
  process.stderr.write(`${message}\n`)
  process.exit(code)
}

function parseArgs(argv) {
  const options = {}
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index]
    if (arg === '--dry-run') {
      options.dryRun = true
      continue
    }
    if (arg === '--help' || arg === '-h') {
      options.help = true
      continue
    }
    if (arg === '--clarification' || arg === '--input' || arg === '--project') {
      const value = argv[index + 1]
      if (value === undefined || value.startsWith('--')) fail(`${arg} requires a path\n${USAGE}`, 2)
      options[arg.slice(2)] = value
      index += 1
      continue
    }
    fail(`unknown argument: ${arg}\n${USAGE}`, 2)
  }
  return options
}

// Write through a sibling temp file so an interrupted run cannot leave a
// truncated clarification document behind.
function writeJsonAtomic(file, value) {
  const directory = dirname(file)
  mkdirSync(directory, { recursive: true })
  const temp = join(directory, `.${basename(file)}.${process.pid}.tmp`)
  try {
    writeFileSync(temp, `${JSON.stringify(value, null, 2)}\n`)
    renameSync(temp, file)
  } catch (error) {
    rmSync(temp, { force: true })
    throw error
  }
}

function readJson(file, label) {
  try {
    const raw = readFileSync(file, 'utf8')
    const value = JSON.parse(raw.charCodeAt(0) === 0xfeff ? raw.slice(1) : raw)
    if (value === null || typeof value !== 'object' || Array.isArray(value)) fail(`${label} must be a JSON object: ${file}`)
    return value
  } catch (error) {
    fail(`cannot read ${label} ${file}: ${error.message}`)
  }
}

// 项目级偏好只是「记住上次的选择」，不是本 run 的事实：文件损坏时按无偏好继续。
// 否则一个坏掉的 JSON 会让这个项目此后每个 run 都过不了阶段 1，且没有任何地方能修。
function readJsonOptional(file, label) {
  try {
    const raw = readFileSync(file, 'utf8')
    const value = JSON.parse(raw.charCodeAt(0) === 0xfeff ? raw.slice(1) : raw)
    if (value === null || typeof value !== 'object' || Array.isArray(value)) {
      return { value: undefined, warning: `${label} must be a JSON object: ${file}; ignored` }
    }
    return { value }
  } catch (error) {
    return { value: undefined, warning: `cannot read ${label} ${file}: ${error.message}; ignored` }
  }
}

const options = parseArgs(process.argv.slice(2))
if (options.help) {
  process.stdout.write(`${USAGE}\n`)
  process.exit(0)
}
if (!options.clarification) fail(`--clarification is required\n${USAGE}`, 2)
if (!options.input) fail(`--input is required\n${USAGE}`, 2)

const clarificationPath = resolve(options.clarification)
// This script exists to keep one narrow artifact consistent, so it refuses any
// other target: a mistyped or agent-supplied path must not rewrite foreign JSON.
if (basename(clarificationPath) !== 'requirement-clarification.json') {
  fail(`--clarification must point at a requirement-clarification.json file, got ${basename(clarificationPath)}\n${USAGE}`, 2)
}
if (existsSync(clarificationPath)) {
  const target = lstatSync(clarificationPath)
  if (target.isSymbolicLink()) fail(`${clarificationPath} is a symbolic link; refusing to write through it`, 2)
  if (!target.isFile()) fail(`${clarificationPath} is not a regular file`, 2)
}
const answers = readJson(resolve(options.input), 'answers')
const preferencePath = options.project ? join(resolve(options.project), '.deveco', 'multidevice-preference.json') : undefined
// `--project` also names the project-level install roots, so a package installed
// beside the project is found without the caller spelling every path.
const skillRoots = Array.isArray(answers.skillRoots)
  ? answers.skillRoots
  : options.project
    ? [
        { path: join(resolve(options.project), '.agents', 'skills'), label: 'project-agents' },
        { path: join(resolve(options.project), '.deveco', 'skills'), label: 'project-deveco' },
        { path: join(homedir(), '.agents', 'skills'), label: 'home-agents' },
      ]
    : undefined
const preferenceRead = preferencePath && existsSync(preferencePath) ? readJsonOptional(preferencePath, 'multidevice preference') : { value: undefined }
const preference = preferenceRead.value
const existing = existsSync(clarificationPath) ? readJson(clarificationPath, 'requirement clarification') : {}
// A recorded scope is locked once the dependency question is settled. While it is
// still pending the script must stay callable: that second call is how the user's
// answer reaches the run.
const scopeLocked =
  existing.deviceScope !== undefined &&
  existing.deviceScope?.clarificationStatus !== 'pending'
if (scopeLocked) {
  fail(
    `${clarificationPath} already records a settled deviceScope; device scope is written before stage 1 completes, not after`,
  )
}

let resolved
try {
  resolved = resolveDeviceScope({
    user: answers.user,
    previous: existing.deviceScope,
    preference,
    dependencyChoice: answers.dependencyChoice,
    installResult: answers.installResult,
    availableSkills: answers.availableSkills,
    skillRoots,
  })
} catch (error) {
  fail(error.message)
}

// Remember a deliberate "only responsive" choice at project level so a new page
// does not re-ask every run. Any explicit request in a later prompt overrides it.
const skipping = answers.dependencyChoice === 'skip'
const preferenceWritten = skipping && preferencePath !== undefined
if (preferenceWritten && !options.dryRun) {
  writeJsonAtomic(
    preferencePath,
    { schemaVersion: 1, adaptationMode: 'disabled', reason: 'user-skip', updatedAt: new Date().toISOString() },
  )
}

if (!options.dryRun) {
  writeJsonAtomic(clarificationPath, { ...existing, deviceScope: resolved.deviceScope })
}

const dependencyPending = resolved.needsDependencyDecision === true
// 机器可读的下一步：manual 分支必须"给指引就停"，agent 不需要自己推断该不该继续。
const dependencyChoice = resolved.deviceScope?.dependencyChoice
const nextAction = !dependencyPending
  ? 'proceed'
  : dependencyChoice === 'manual'
    ? 'await-manual-install'
    : 'ask-dependency-choice'
if (preferenceRead.warning) process.stderr.write(`${preferenceRead.warning}\n`)
process.stdout.write(
  `${JSON.stringify(
    {
      clarificationPath,
      written: !options.dryRun,
      deviceScope: resolved.deviceScope,
      needsClarification: resolved.needsClarification === true,
      needsDependencyDecision: dependencyPending,
      dependencyState: resolved.dependencyState ?? null,
      preferencePath: preferenceWritten ? preferencePath : null,
      preferenceWarning: preferenceRead.warning ?? null,
      nextAction,
      question: resolved.question ?? '',
      decision: getDeviceScopeDecision(resolved.deviceScope),
      prompts: {
        dependencyDecision: dependencyPending ? getDependencyDecisionPrompt(resolved.dependencyState) : null,
      },
    },
    null,
    2,
  )}\n`,
)
