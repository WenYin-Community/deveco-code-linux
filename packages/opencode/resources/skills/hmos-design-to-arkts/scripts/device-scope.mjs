#!/usr/bin/env node
// Persist the multi-device device scope for one d2a run.
//
// The device range is no longer a question: a new run targets every supported
// family unless the request says otherwise. The only question left is how to get
// the 1+6 packages when they are missing, so this script owns both the scope
// write and the frozen question text.

import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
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

function readJson(file, label) {
  try {
    const value = JSON.parse(readFileSync(file, 'utf8'))
    if (value === null || typeof value !== 'object' || Array.isArray(value)) fail(`${label} must be a JSON object: ${file}`)
    return value
  } catch (error) {
    fail(`cannot read ${label} ${file}: ${error.message}`)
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
const preference = preferencePath && existsSync(preferencePath) ? readJson(preferencePath, 'multidevice preference') : undefined
const existing = existsSync(clarificationPath) ? readJson(clarificationPath, 'requirement clarification') : {}
// The stage-1 template already carries preCheckCompleted=true, so the flag alone
// cannot tell "stage 1 finished" apart from "the agent copied the template".
// Only a scope that is already recorded is locked.
if (existing.preCheckCompleted === true && existing.deviceScope !== undefined) {
  fail(
    `${clarificationPath} already records a deviceScope after preCheckCompleted=true; device scope is written before stage 1 completes, not after`,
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
  mkdirSync(dirname(preferencePath), { recursive: true })
  writeFileSync(
    preferencePath,
    `${JSON.stringify({ schemaVersion: 1, adaptationMode: 'disabled', reason: 'user-skip', updatedAt: new Date().toISOString() }, null, 2)}\n`,
  )
}

if (!options.dryRun) {
  mkdirSync(dirname(clarificationPath), { recursive: true })
  writeFileSync(clarificationPath, `${JSON.stringify({ ...existing, deviceScope: resolved.deviceScope }, null, 2)}\n`)
}

const dependencyPending = resolved.needsDependencyDecision === true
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
