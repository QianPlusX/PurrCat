import {test} from 'node:test'
import assert from 'node:assert/strict'
import {execFileSync} from 'node:child_process'
import {readFileSync, readdirSync} from 'node:fs'
import {runtimeState, capability, placeWindow, shortcut} from '../sol-core/web/sol.mjs'
import {bindSolClipboard} from '../sol-core/web/clipboard.mjs'
import system from '../sol-core/web/system.mjs'

const json = file => JSON.parse(readFileSync(new URL('../'+file,import.meta.url),'utf8'))
const tokens = json('sol-core/sol.tokens.json')
const luminance = c => c.$value.components.reduce((y, v, index) =>
  y + [0.2126, 0.7152, 0.0722][index] * (v <= .04045 ? v/12.92 : ((v+.055)/1.055)**2.4),0)
function ratio(a,b) {
  const x = luminance(a), y = luminance(b)
  return (Math.max(x,y)+.05)/(Math.min(x,y)+.05)
}

test('generated Kotlin, CSS, JavaScript and native sources match the design inputs', () => {
  execFileSync('python3',['tools/sol-tokens.py','--check'])
  assert.deepEqual(system,json('sol-core/system.json'))
  for (const density of ['pointer','touch']) {
    const sizes = ['xs','sm','md','lg','target'].map(k=>tokens[density][k].$value.value)
    assert.ok(sizes.every((n,i)=>!i || n>sizes[i-1]))
  }
})

test('active, pressed, hover and disabled contrast across all surface modes', () => {
  for(const mode of ['light','dark','contrast']) {
    const p=tokens[mode]
    for(const button of ['accent','hover','pressed']) assert.ok(ratio(p[button],p.onAccent)>=4.5, mode+button)
    for(const surface of ['card','subtle','bg']) {
      for(const role of ['ink','muted','accent','danger','ok','focus','disabled'])
        assert.ok(ratio(p[role],p[surface]) >= (['disabled','focus'].includes(role)?3:4.5),mode+role+surface)
    }
    assert.ok(ratio(p.ok,p.okBg)>=4.5)
  }
  const p=tokens.island
  for(const accent of ['info','danger','success','warning']) assert.ok(ratio(p[accent],p.onAccent)>=4.5,accent)
  for(const role of ['primary','secondary','muted']) assert.ok(ratio(p[role],p.expanded)>=4.5,role)
})

test('all component ports declare interaction, fallback and supported renderers', () => {
  const registry=json('docs/design/component-registry.json')
  assert.equal(registry.schemaVersion,'3.0.0')
  assert.equal(registry.components.length,74)
  const source = readFileSync(new URL('../sol-core/web/components.mjs',import.meta.url),'utf8')
  const implemented = Array.from(source.matchAll(/case '(sol-[a-z-]+)'/g), match => match[1])
  assert.deepEqual(implemented.sort(),registry.components.map(c=>c.id).sort())
  for(const c of registry.components) {
    assert.ok(c.focusRule && c.fallbackRule && c.scope && c.inputModes.length)
    assert.deepEqual(Object.keys(c.platformAdapters).sort(),['android','linux','macos','windows'])
    assert.equal(c.platformAdapters.android,'compose')
    for (const os of ['linux','windows','macos']) {
      const expected = {'sol-tokens':'css','sol-copy-action':'web-clipboard'}[c.id] ?? 'web-reference'
      assert.equal(c.platformAdapters[os],expected)
    }
  }
  const ids=new Set()
  for(const s of system.surfaces) {
    assert.ok(!ids.has(s.id) && s.title && s.fallback && ['S0','S1','S2'].includes(s.scope) && tokens.layer[s.layer])
    ids.add(s.id)
  }
  assert.equal(ids.size,17)
  assert.equal(system.surfaces.find(s=>s.id==='lock').title,'锁屏')
  assert.equal(system.surfaces.find(s=>s.id==='settings').title,'系统设置')
})

test('the Kotlin core builds without a platform SDK', () => {
  const folder = new URL('../sol-core/src/main/kotlin/',import.meta.url)
  const files = readdirSync(folder,{recursive:true}).filter(f=>f.endsWith('.kt'))
  assert.ok(files.length)
  for (const file of files) {
    assert.doesNotMatch(readFileSync(new URL(file,folder),'utf8'),/^\s*import\s+(?:android|androidx)\./m)
  }
})

test('clipboard handles denial, concurrent writes and a changing target without a false success',async()=>{
  const selected=[]
  const button={dataset:{copy:'text'},getAttribute:()=>'status',setAttribute(){},removeAttribute(){}}
  const source={textContent:'first',focus(){root.activeElement=source}}
  const status={dataset:{},removeAttribute(){}}
  const root={
    activeElement:button,querySelectorAll:()=>[button],
    getElementById:id=>id==='text'?source:status,
    getSelection:()=>({selectAllChildren:el=>selected.push(el.textContent)})
  }
  let writer, resolve
  bindSolClipboard(root,()=>writer)
  await button.onclick()
  assert.match(status.textContent,/手动复制/)
  assert.deepEqual(selected,['first'])
  const writes=[]
  writer={writeText:text=>{writes.push(text);return new Promise(done=>{resolve=done})}}
  const first=button.onclick()
  await button.onclick()
  assert.deepEqual(writes,['first'])
  source.textContent='second'
  resolve()
  await first
  assert.match(status.textContent,/重新复制/)
  const second=button.onclick()
  resolve()
  await second
  assert.equal(status.textContent,'已复制')
  assert.deepEqual(writes,['first','second'])
})

test('phase and operation are independent, unavailable capabilities never grant approval', () => {
  assert.equal(runtimeState('backing-up','restore').label,'恢复中')
  assert.equal(runtimeState('maintenance','restore').label,'维护中')
  assert.equal(runtimeState('ready','reset').action,'stop')
  for(const phase of ['maintenance','backing-up','connecting','paused','__proto__','new-state'])
    assert.equal(runtimeState(phase).action,'wait')
  for(const access of ['denied','unsupported']){
    assert.equal(capability('clipboard',access),'manual')
    assert.equal(capability('tray',access),'in-app')
    assert.equal(capability('approval',access),'review')
    assert.equal(capability('shader',access),'static')
  }
  assert.equal(capability('approval','available',true),'blocked')
  assert.equal(capability('unrecognized','available'),'blocked')
  for(const {id,scope} of system.surfaces) {
    if(scope==='S2')continue
    const rule=system.capabilities[id]
    assert.ok(rule,id)
    for(const os of ['android','windows','macos','linux']) {
      const supported=id==='tray'?os!=='android':['tile','island'].includes(id)?os==='android':true
      for(const access of ['available','denied','unsupported']) {
        const expected=access==='available' && supported?'native':rule.fallback
        assert.equal(capability(id,access,false,os),expected)
        const restricted=['clipboard','drop','tile','approval','shortcut'].includes(id)
        assert.equal(capability(id,access,true,os),restricted?'blocked':expected)
      }
    }
  }
})

test('keyboard combinations honor platform modifiers and reflow preserves the work area', () => {
  for(const os of ['android','windows','linux','macos']){
    const e={metaKey:os==='macos',ctrlKey:os!=='macos'}
    assert.ok(shortcut(e,os))
    for(const key of ['isComposing','altKey','repeat','shiftKey']) assert.equal(shortcut({...e,[key]:true},os),false)
  }
  assert.deepEqual(placeWindow({x:-300,y:890,width:750,height:320},{width:360,height:800},1.5),{x:0,y:320,width:360,height:480})
})
