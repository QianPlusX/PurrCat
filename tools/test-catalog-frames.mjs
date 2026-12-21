import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import test from 'node:test'

const script = fileURLToPath(new URL('./catalog-frames.mjs', import.meta.url))
const run = (...args) => JSON.parse(execFileSync(process.execPath, [script, ...args], { encoding: 'utf8', stdio: 'pipe' }))
const header = 'intendedVsyncNs\ttotalNs\tdeadlineNs\tstartHz\tlostReports'

function fixture(t) {
  const dir = mkdtempSync(join(tmpdir(), 'galiais-frames-'))
  t.after(() => rmSync(dir, { recursive: true, force: true }))
  return (name, ...lines) => {
    const file = join(dir, name)
    writeFileSync(file, lines.join('\r\n') + '\r\n')
    return file
  }
}

test('keeps distinct 64-bit timestamps and separates system and fixed budgets', t => {
  const save = fixture(t)
  const first = save('first.tsv', header,
    '9007199254740992\t12000000\t12000000\t120\t0',
    '9007199254740993\t13000000\t12000000\t120\t2')
  const second = save('second.tsv', header, '9007199254740994\t10000000\t-1\t120\t0')
  const data = run('--budget-ns', '12000000', first, second)
  assert.equal(data.frames, 3)
  assert.equal(data.runs, 2)
  assert.equal(data.lostReports, 2)
  assert.deepEqual(data.system, { samples: 2, over: 1, percent: 50 })
  assert.deepEqual(data.fixed, { budgetNs: 12000000, samples: 3, over: 1, percent: 33.333 })
  assert.deepEqual(data.durationMs, { p50: 12, p90: 13, p95: 13, p99: 13, max: 13 })
  assert.equal(run(second).system.percent, null)
  assert.equal(run(second).fixed, undefined)
  assert.throws(() => run(first, first), /Duplicate vsync/)
})

test('rejects incomplete runs, ambiguous columns and invalid samples', t => {
  const save = fixture(t)
  const row = '12\t9000000\t11000000\t120\t0'
  assert.throws(() => run('--budget-ns', '0', save('valid.tsv', header, row)), /Usage/)
  assert.throws(() => run(save('empty.tsv', header, '')), /Empty run/)
  assert.throws(() => run(save('columns.tsv', header + '\ttotalNs', row + '\t2')), /Invalid header/)
  for (const invalid of ['12\t\t10\t90\t0', '12\t10\t \t90\t0', '12\t10\t1\t90\t-1', row + '\t']) {
    assert.throws(() => run(save('invalid.tsv', header, invalid)), /Invalid frame/)
  }
})
