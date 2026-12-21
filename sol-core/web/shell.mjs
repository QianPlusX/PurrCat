import system from './system.mjs'
import {bindSolClipboard} from './clipboard.mjs'
import {mountSol} from './components.mjs'
import {capability, hold, navigate, placeWindow, runtimeState, shortcut} from './sol.mjs'

const catalog = await fetch('../../docs/design/component-registry.json').then(response => response.json())
const $ = id => document.getElementById(id)
const html = document.documentElement
const os = /Mac|iPhone|iPad/.test(navigator.platform) ? 'macos' : /Win/.test(navigator.platform) ? 'windows' :
  /Android/.test(navigator.userAgent) ? 'android' : 'linux'
html.dataset.os = os
$('combo').textContent = os === 'macos' ? '⌘ K' : 'Ctrl K'
const paths = {
  sun:'M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19M5 19l1.5-1.5m11-11L19 5M7 12a5 5 0 1 0 10 0a5 5 0 1 0-10 0',
  grid:'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  layers:'m2 7 10-5 10 5-10 5zM2 12l10 5 10-5M2 17l10 5 10-5',
  bell:'M5 11a7 7 0 1 1 14 0l2 6H3zM10 20q2 3 4 0',
  sliders:'M3 7h3m5 0h10M6 7a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0-5 0M3 17h10m5 0h3m-8 0a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0-5 0',
  search:'M3 10a7 7 0 1 0 14 0a7 7 0 1 0-14 0m12 5 6 6',
  screen:'M2 4h20v13H2zM8 21h8m-4 0v-4',window:'M5 5h14v14H5z',minus:'M5 12h14',
  close:'M6 6l12 12M6 18 18 6',right:'M4 12h16m-6-6 6 6-6 6',
  copy:'M9 9h12v12H9zM5 15H3V3h12v2',trash:'M3 6h18M6 6l1 15h10l1-15M9 6V3h6v3M10 10v7m4-7v7',
  lock:'M5 10h14v11H5zM8 10V7a4 4 0 0 1 8 0v3m-4 4v3'
}
function icon(node, id) {
  node.innerHTML = '<svg aria-hidden="true" viewBox="0 0 24 24" stroke="currentColor" fill="none" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="'+paths[id]+'"/></svg>'
}
document.querySelectorAll('[data-icon]').forEach(el => icon(el,el.dataset.icon))
const clock = () => $('clock').textContent = new Date().toLocaleTimeString('zh-CN',{hour:'2-digit',minute:'2-digit'})
clock()
setInterval(clock,15000)
function element(tag, text, parent) {
  const n = document.createElement(tag)
  n.textContent = text
  parent.append(n)
  return n
}
const win = $('window'), panel = $('panel'), body = $('body')
const pages = {overview:'概览',library:'组件目录',system:'系统界面',settings:'偏好设置'}
const messages = ['组件目录已就绪']
let timeout, page = 'overview', restoreFocus, dirty = false, revision = 0, locked = false
function notify(text) {
  messages.unshift(text)
  messages.length = Math.min(30,messages.length)
  $('unread').hidden = false
  $('notice').textContent = locked ? '' : text
  clearTimeout(timeout)
  timeout = setTimeout(() => $('notice').textContent='',2400)
}
function pageTo(id) {
  if (locked || !Object.hasOwn(pages,id)) return
  dismiss()
  win.hidden = false
  if (id!=='library') for(const d of samples.keys()){d.open=false;unmountSample(d)}
  page = id
  for (const name of Object.keys(pages)) $(name).hidden = name !== id
  for (const el of document.querySelectorAll('aside button')) {
    if (el.dataset.page === id) el.setAttribute('aria-current','page')
    else el.removeAttribute('aria-current')
  }
  $('scroll').scrollTop = 0
  if (id === 'library') $('filter').focus()
}
function dismiss() {
  if (!panel.open) return
  panel.close()
  body.replaceChildren()
  if (restoreFocus?.isConnected && !locked) restoreFocus.focus()
}
function show(title) {
  if (!panel.open) restoreFocus = document.activeElement
  $('panelTitle').textContent = title
  body.replaceChildren()
  if (!panel.open) panel.showModal()
}
function action(title, callback, glyph) {
  const button = element('button',title,body)
  if (glyph) {
    const mark = document.createElement('span')
    mark.dataset.icon = glyph
    icon(mark,glyph)
    button.prepend(mark)
  }
  button.onclick = callback
  return button
}
function ask(title, text, accept, commit) {
  show(title)
  element('p',text,body)
  action('取消',dismiss).focus()
  action(accept,()=>{dismiss(); if (!locked) commit()}).className = 'danger'
}
function commands(kind) {
  show(kind==='launcher'?'启动器':'命令面板')
  const filter = element('input','',body)
  filter.type = 'search'
  filter.placeholder = '搜索页面和操作'
  filter.setAttribute('aria-label',filter.placeholder)
  for (const [key,title] of Object.entries(pages)) action(title,()=>pageTo(key),
      {overview:'layers',library:'grid',system:'screen',settings:'sliders'}[key])
  action('通知中心',()=>openPanel('inbox'),'bell')
  action('锁定预览',()=>run('lock'),'lock')
  const empty = element('small','没有匹配的命令',body)
  empty.hidden = true
  filter.oninput = () => {
    let count=0
    for (const b of body.querySelectorAll('button')) {
      b.hidden = !b.textContent.includes(filter.value.trim())
      if (!b.hidden) count++
    }
    empty.hidden = !!count
  }
  filter.onkeydown = e => {
    if (e.key==='Enter' && !e.isComposing && !e.repeat) body.querySelector('button:not([hidden])')?.click()
  }
  filter.focus()
}
function openPanel(kind) {
  if (locked) return
  if (kind === 'commands' || kind === 'launcher') return commands(kind)
  if (kind === 'control') {
    show('控制中心')
    action('切换深浅色',()=>{
      const dark = getComputedStyle(html).colorScheme === 'dark'
      $('theme').value = dark ? 'light' : 'dark'
      $('theme').onchange()
    },'sun')
    action('偏好设置',()=>pageTo('settings'),'sliders')
    action('锁定预览',()=>run('lock'),'lock')
  } else if (kind === 'inbox') {
    show('通知中心')
    $('unread').hidden = true
    for (const message of messages) element('p',message,body)
    if (!messages.length) element('p','暂无通知',body)
    else action('清除通知',()=>{messages.length=0;openPanel('inbox')},'trash')
  } else if (kind === 'window') {
    show('窗口菜单')
    for (const [id,title] of Object.entries({min:'最小化',max:'切换最大化',close:'关闭窗口'}))
      action(title,()=>{dismiss();run(id)},id==='max'?'window':id==='min'?'minus':'close')
  }
  body.querySelector('button')?.focus()
}
const draft = $('draft')
const target = () => locked || !draft.value || win.hidden || page!=='overview' ? null : revision
function clear(expected) {
  if (expected !== target()) return
  draft.value = ''
  draft.dispatchEvent(new Event('input'))
  dirty = false
  notify('已清空示例草稿')
}
draft.oninput = () => {
  dirty = true
  revision++
  $('hold').disabled = !draft.value
  $('holdHint').textContent = draft.value ? '轻点后确认' : '草稿为空'
}
hold($('hold'),target,clear,id => ask('清空示例草稿？', '当前草稿将被删除。','清空',()=>clear(id)))
window.addEventListener('beforeunload',e=>{ if (dirty) {e.preventDefault();e.returnValue=true} })
function run(command) {
  if (command === 'unlock') {locked=false; $('lock').close();return}
  if (locked) return
  switch (command) {
    case 'cancel': dismiss(); break
    case 'min':win.hidden=true;revision++;break
    case 'close':
      if (!dirty) run('min')
      else ask('关闭窗口？','草稿尚未保存，关闭后会丢失本次修改。','放弃修改',()=>{
        draft.value=draft.defaultValue;draft.oninput();dirty=false;run('min')
      })
      break
    case 'max':win.classList.toggle('max');break
    case 'backup':turn('backing-up','ready','backup');break
    case 'lock':
      locked=true;revision++;dismiss();$('notice').textContent=''
      $('lock').showModal()
  }
}
const clockState = {phase:'ready',serial:0}
function renderRuntime(operation) {
  const state = runtimeState(clockState.phase,operation)
  $('phase').textContent = state.label
  $('toggle').textContent = {wait:'请稍候',start:'启动环境',stop:'停止环境'}[state.action]
  $('toggle').disabled = state.action === 'wait'
  document.querySelector('[data-run=backup]').disabled=clockState.phase!=='ready'
  for(const button of document.querySelectorAll('[data-runtime]')) {
    button.textContent=state.label+' · '+$('toggle').textContent
    button.disabled=state.action==='wait'
  }
}
function turn(from,to,operation) {
  if (locked || runtimeState(clockState.phase).action === 'wait') return
  const ticket=++clockState.serial
  clockState.phase=from
  renderRuntime(operation)
  setTimeout(()=>{
    if (ticket!==clockState.serial) return
    clockState.phase=to
    renderRuntime()
    notify(operation?'备份示例已完成':'示例环境'+runtimeState(to).label)
  },1050)
}
$('toggle').onclick=()=>clockState.phase==='ready'?turn('stopping','stopped'):turn('preparing','ready')
renderRuntime()
for (const [value,title] of new Map(catalog.components.map(c=>[c.layer,c.layerLabel]))) element('option',title,$('layer')).value=value
const samples = new Map()
function unmountSample(item) {
  samples.get(item)?.()
  samples.delete(item)
}
function filterCatalog() {
  const terms=$('filter').value.toLowerCase().trim().split(/\s+/)
  const matches=catalog.components.filter(c=>(!$('layer').value||c.layer===$('layer').value) &&
    terms.every(t=>[c.title,c.id,c.name,c.summary,c.layerLabel,c.layer,c.category,c.scope,...c.variants,...c.sduiNodeTypes,
      ...c.inputModes,...Object.keys(c.platformAdapters),...Object.values(c.platformAdapters)].join(' ').toLowerCase().includes(t)))
  $('count').textContent=matches.length?'共 '+matches.length+' 个组件':'没有匹配的组件，请更换关键词或层级'
  for (const d of samples.keys()) unmountSample(d)
  $('items').replaceChildren()
  for (const c of matches) {
    const d=element('details','',$('items'))
    const title=element('summary',c.title,d)
    element('small',c.name,title)
    element('p',c.summary,d)
    const slot=element('div','',d)
    d.ontoggle=()=>{
      unmountSample(d)
      if (d.open && d.isConnected) samples.set(d,mountSol(slot,c,{commands:()=>commands('commands'),settings:()=>pageTo('settings')}))
    }
    element('code',c.id,d)
    if(c.sduiNodeTypes.length)element('p','插件节点 · '+c.sduiNodeTypes.join(' · '),d)
    for (const rule of [c.focusRule,c.fallbackRule,c.accessibilityRule,c.reducedMotionRule,c.narrowScreenRule]) element('p',rule,d)
  }
}
$('layer').onchange=$('filter').oninput=filterCatalog
filterCatalog()
const titles={S0:'应用窗口',S1:'系统集成',S2:'桌面外壳'}
const routes={
  window:['窗口菜单',()=>openPanel('window')],
  clipboard:['预览复制操作',()=>{pageTo('overview');document.querySelector('[data-copy=payload]').focus()}],
  notification:['添加示例通知',()=>notify('示例项目已保存')],
  tray:['打开托盘菜单',()=>{
    show('托盘菜单')
    action('显示窗口',()=>pageTo(page),'window').focus()
    action('偏好设置',()=>pageTo('settings'),'sliders')
    action('隐藏窗口',()=>{dismiss();run('min')},'minus')
  }],
  island:['展开任务状态',()=>{
    show('任务状态')
    element('p',$('phase').textContent,body)
    action('查看工作区',()=>pageTo('overview'),'layers').focus()
  }],
  shortcut:['查找命令',()=>commands('commands')],
  approval:['审核示例请求',()=>ask('允许示例操作？','仅记录本次选择，不会授予系统权限。','仅允许一次',()=>notify('已确认示例操作'))],
  desktop:['显示桌面',()=>run('min')],
  launcher:['打开启动器',()=>commands('launcher')],
  taskbar:['最小化到任务栏',()=>run('min')],
  status:['查看状态',()=>openPanel('inbox')],
  control:['打开控制中心',()=>openPanel('control')],
  inbox:['打开通知中心',()=>openPanel('inbox')],
  settings:['打开偏好设置',()=>pageTo('settings')],
  lock:['锁定预览',()=>run('lock')]
}
function dropExample(parent, mode) {
  const label=element('label',mode==='native'?'拖入或选择文件':'选择文件',parent)
  label.className='drop'
  const input=element('input','',label)
  input.type='file'
  const result=element('small','仅预览文件名，不读取内容',parent)
  result.setAttribute('role','status')
  const select=file=>{result.textContent=file ? '已选择 '+file.name : '未选择文件'}
  input.onchange=()=>select(input.files[0])
  label.ondragover=e=>{e.preventDefault();e.dataTransfer.dropEffect=mode==='native'?'copy':'none'}
  label.ondrop=e=>{
    e.preventDefault()
    if(mode==='native'){input.value='';select(e.dataTransfer.files[0])}
  }
}
function renderSurfaces() {
  const simulated=$('simulateLock').checked, platform=$('platform').value, access=$('access').value
  const states={native:'可用',blocked:'解锁后操作',manual:'手动操作','in-app':'应用内入口',review:'回到任务审核',reference:'交互预览'}
  const expanded=new Set([...$('surfaces').querySelectorAll('details[open]')].map(d=>d.dataset.surface))
  $('surfaces').replaceChildren()
  $('policy').textContent='仅模拟平台行为，不更改系统权限。'+(simulated?'锁屏时暂停敏感操作。':'')
  for(const s of system.surfaces){
    const key=s.id
    const mode=s.scope==='S2'?'reference':capability(key,access,simulated,platform)
    const d=element('details','',$('surfaces'))
    d.dataset.surface=key
    d.dataset.mode=mode
    d.open=expanded.has(key)
    const title=element('summary',s.title,d)
    element('small',s.scope+' · '+titles[s.scope]+' · '+states[mode],title)
    element('p',mode==='blocked'?'请先解锁，再核对当前目标。':'不可用时'+s.fallback,d)
    if(mode==='blocked')continue
    if(key==='drop'){dropExample(d,mode);continue}
    const row=element('div','',d)
    row.className='row'
    const fallback=mode==='in-app'||mode==='review'
    if(key==='tile'&&!fallback){
      const toggle=element('button',$('phase').textContent+' · '+$('toggle').textContent,row)
      toggle.dataset.runtime=''
      toggle.disabled=$('toggle').disabled
      toggle.className='outline'
      toggle.onclick=()=>$('toggle').click()
    } else {
      const [name,callback]=fallback?['查看工作区',()=>pageTo('overview')]:routes[key]
      const b=element('button',name,row)
      b.className='outline'
      b.onclick=callback
    }
    element('small',key+' / '+s.layer,row)
  }
}
$('platform').value=os
for(const id of ['platform','access','simulateLock']) $(id).onchange=renderSurfaces
renderSurfaces()
$('theme').onchange=()=>{if($('theme').value)html.dataset.theme=$('theme').value;else delete html.dataset.theme}
$('scale').oninput=()=>{html.style.fontSize='calc(var(--sol-type-body) * '+(Number($('scale').value)/100)+')';document.querySelector('output').value=$('scale').value+'%'}
for(const id of ['reduce','touch','solid']) $(id).onchange=()=>html.toggleAttribute('data-'+id,$(id).checked)
$('rtl').onchange=()=>{html.dir=$('rtl').checked?'rtl':'ltr'}
document.addEventListener('click',e=>{
  const button=e.target.closest('button')
  if(!button) return
  if(button.dataset.page) pageTo(button.dataset.page)
  if(button.dataset.open) openPanel(button.dataset.open)
  if(button.dataset.run) run(button.dataset.run)
})
$('lock').oncancel=e=>e.preventDefault()
panel.oncancel=e=>{e.preventDefault();dismiss()}
panel.onclick=e=>{if(e.target===panel && !panel.matches(':hover')) dismiss()}
panel.onkeydown=e=>{navigate(body,e,'button')}
document.addEventListener('keydown',e=>{
  if (locked || e.defaultPrevented || e.isComposing || document.querySelector('.sol-modal[open]')) return
  if(shortcut(e,os)&&e.key.toLowerCase()==='k') {
    e.preventDefault()
    if(!panel.open) commands('commands')
  }
  if(!panel.open && (e.key==='ContextMenu'||(e.shiftKey && e.key==='F10')) && !win.hidden){
    e.preventDefault();openPanel('window')
  }
})
$('bar').oncontextmenu=e=>{e.preventDefault();openPanel('window')}
$('bar').ondblclick=e=>{if(!e.target.closest('button'))run('max')}
const area=$('area')
let drag
$('bar').onpointerdown=e=>{
  if(e.button || e.target.closest('button') || win.classList.contains('max') || innerWidth<=620)return
  drag={x:e.clientX-win.offsetLeft,y:e.clientY-win.offsetTop}
  $('bar').setPointerCapture(e.pointerId)
}
function position(x,y){
  const frame=placeWindow({x,y,width:win.offsetWidth,height:win.offsetHeight},{width:area.clientWidth,height:area.clientHeight})
  win.style.left=frame.x+'px'
  win.style.top=frame.y+'px'
}
$('bar').onpointermove=e=>{if(drag)position(e.clientX-drag.x,e.clientY-drag.y)}
$('bar').onlostpointercapture=()=>drag=null
new ResizeObserver(()=>{if(win.style.left && !win.hidden)position(win.offsetLeft,win.offsetTop)}).observe(area)
bindSolClipboard(document)
