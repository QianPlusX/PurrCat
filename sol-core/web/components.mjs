import {hold, navigate} from './sol.mjs'
import {bindSolClipboard} from './clipboard.mjs'

let nextSampleId = 0

// DOM reference for Sol. Text and values are data. Rendering a sample never requests a platform grant.
export function mountSol(host, spec, props = {}) {
  const id = spec.id
  const root = document.createElement('div')
  root.className = 'sol-example'
  root.dataset.sample = id
  host.replaceChildren(root)
  const cleanups = []
  function node(tag, text = '', className = '', parent = root) {
    const n = document.createElement(tag)
    n.className = className
    n.textContent = text
    parent.append(n)
    return n
  }
  const row = () => node('div','','row')
  const line = () => node('small','','sol-result')
  const status = line()
  status.setAttribute('role','status')
  const report = text => {
    status.textContent = text
    props.onChange?.(text)
  }
  function button(text, action, parent = root, type = 'outline') {
    const b = node('button',text,type,parent)
    b.type = 'button'
    b.disabled = !!props.disabled
    b.onclick = action || (()=>report(text))
    return b
  }
  function input(text, type, value = '') {
    const label = node('label',text)
    const control = node('input','','',label)
    control.type = type
    control.value = value
    control.disabled = !!props.disabled
    control.oninput = () => report(control.value)
    return control
  }
  function open(title, choices, onSelect, menu = false) {
    const modal = node('dialog','','sol-modal')
    modal.setAttribute('aria-label',title)
    node('h3',title,'',modal)
    const list = node('div','','sol-example',modal)
    if (menu) list.setAttribute('role','menu')
    const close = button('取消',()=>modal.close(),modal)
    for (const choice of choices) {
      const item = button(choice,()=>{modal.close(); onSelect(choice)},list)
      if (menu) item.setAttribute('role','menuitem')
    }
    modal.onkeydown = e=>{navigate(list,e,'button')}
    modal.onclose = () => modal.remove()
    modal.showModal()
    if (menu) list.firstElementChild?.focus()
    else close.focus()
  }
  const label = props.label || spec.title
  const options = props.options || ['全部','进行中','已完成']
  const value = Math.max(0,Math.min(100,props.value ?? 68))
  const text = props.text ?? '设计工作区'
  const motion = !matchMedia('(prefers-reduced-motion: reduce)').matches && !document.documentElement.hasAttribute('data-reduce')
  const range = (fn) => {
    const slider = input(label,'range',value)
    slider.oninput = () => {fn(slider.value);report(slider.value+'%')}
    fn(slider.value)
  }
  function choose(multi = false, tabs = false) {
    const controls = row()
    const items = []
    if (tabs) controls.setAttribute('role','tablist')
    const result = node('p')
    function select(index) {
      const selected = tabs ? 'aria-selected' : 'aria-pressed'
      for (const [i,b] of items.entries()) {
        if (multi && i!==index) continue
        b.setAttribute(selected,String(i===index && (!multi || b.getAttribute(selected)!=='true')))
        if (tabs) b.tabIndex = i===index ? 0 : -1
      }
      result.textContent = items.filter(b=>b.getAttribute(selected)==='true').map(b=>b.textContent).join(' · ') || '未选择'
    }
    options.forEach((option,i)=>{
      const b=button(option,()=>{select(i);props.onChange?.(result.textContent)},controls)
      if (tabs) b.setAttribute('role','tab')
      items.push(b)
      b.onkeydown=e=>{
        const delta=({ArrowLeft:-1,ArrowRight:1})[e.key]
        if (!delta) return
        e.preventDefault()
        const sign=getComputedStyle(b).direction==='rtl'?-1:1
        const next=(i+delta*sign+items.length)%items.length
        items[next].focus()
        if (!multi) items[next].click()
      }
    })
    select(0)
  }
  switch (id) {
    case 'sol-tokens': {
      const colors=row()
      for (const [key,role] of Object.entries({ink:'正文',accent:'强调',ok:'成功',danger:'危险',focus:'焦点'})) {
        const chip=node('span',role,'swatch',colors)
        chip.style.setProperty('--swatch','var(--sol-'+key+')')
      }
      break
    }
    case 'sol-ai-effect-policy': {
      const info = node('span')
      const t=input('等待时长','range',0)
      t.max=6
      t.oninput=()=>{info.textContent=t.value+' 秒 · '+(!motion || t.value<2?'静态提示':t.value<3?'思考指示器':'流光边框')}
      t.oninput()
      break
    }
    case 'sol-hold-primitive':
    case 'sol-hold-action-button': {
      const b=button('按住确认',null,root,'danger')
      b.onclick=null
      const target=()=>root.isConnected && !b.disabled ? props.target ?? id : null
      const commit=key=>{if(key===target())report('已确认示例操作')}
      cleanups.push(hold(b,target,commit,key=>open('确认本次示例操作？',['确认'],()=>commit(key))))
      break
    }
    case 'sol-disclosure-state':
    case 'sol-disclosure': {
      const d=node('details')
      node('summary',text,'',d)
      node('p',props.description||'项目文件和操作记录','',d)
      d.ontoggle=()=>report(d.open?'已展开':'已收起')
      break
    }
    case 'sol-selection-state':case 'sol-chip':choose(true);break
    case 'sol-segmented-control':choose();break
    case 'sol-tabs':choose(false,true);break
    case 'sol-single-line-text':node('div',text+' · '+spec.summary,'truncate');break
    case 'sol-action-strip':case 'sol-adaptive-action-row':case 'sol-approval-frame': {
      const group=row()
      if(id==='sol-approval-frame')node('b','允许本次示例操作？','',group)
      const labels=id==='sol-approval-frame'?['拒绝','仅允许一次']:['取消','预览','保存']
      labels.forEach((name,i)=>button(name,()=>report('已选择'+name),group,i===labels.length-1?'solid':'outline'))
      break
    }
    case 'sol-surface':case 'sol-card':case 'sol-card-header':case 'sol-label-block':case 'sol-text': {
      const box=node('div','',id==='sol-surface'?'inset':id==='sol-card'?'card':'')
      node('h3',text,'',box)
      node('small',spec.summary,'',box)
      if (id==='sol-card-header') button('更多',()=>open('更多操作',options,report,true),box)
      break
    }
    case 'sol-button':case 'sol-action-state': {
      const actions=row()
      button(props.label||'保存',()=>report('已保存'),actions,'solid')
      button('取消',()=>report('已取消'),actions)
      button('处理中',null,actions).disabled=true
      break
    }
    case 'sol-icon-button': {
      const b=button('＋',()=>report('已添加'))
      b.setAttribute('aria-label','添加')
      break
    }
    case 'sol-badge':node('span','已完成','pill');break
    case 'sol-tool-chip':button('查看命令',()=>report('git status'));break
    case 'sol-task-row':case 'sol-switch':case 'sol-checkbox':case 'sol-settings-toggle': {
      const box=input(props.label||'显示运行状态','checkbox')
      if (id==='sol-switch'||id==='sol-settings-toggle')box.setAttribute('role','switch')
      box.checked=!!props.checked
      box.oninput=()=>report(box.checked?'已开启':'已关闭')
      break
    }
    case 'sol-radio': {
      const name='group-'+(++nextSampleId)
      options.forEach((nameText,i)=>{const check=input(nameText,'radio',nameText);check.name=name;check.checked=!i})
      break
    }
    case 'sol-banner':case 'sol-callout':case 'sol-empty-state':
      node('span',props.description||'尚未选择项目','inset')
      button('选择项目',()=>open('选择示例项目',['示例项目 A','示例项目 B'],report,true))
      break
    case 'sol-kbd':node('kbd',document.documentElement.dataset.os==='macos'?'⌘ K':'Ctrl K');break
    case 'sol-context-meter':case 'sol-meter':case 'sol-linear-progress':case 'sol-progress-arc': {
      const bar=node(id==='sol-linear-progress'?'progress':'meter')
      bar.max=100
      bar.value=value
      bar.setAttribute('aria-label',label)
      if (id==='sol-progress-arc') {
        const arc=node('span',value+'%','arc')
        arc.style.setProperty('--value',value+'%')
        bar.hidden=true
      } else node('span',value+'%')
      break
    }
    case 'sol-border-beam':case 'sol-thinking-indicator':case 'sol-skeleton':case 'sol-liquid-sheen':
      node('span','正在加载预览', 'inset '+id)
      break
    case 'sol-citation-strip':case 'sol-stepper':case 'sol-breadcrumb': {
      const items=row()
      const names=id==='sol-citation-strip'?['设计规范','组件清单']:id==='sol-stepper'?['选择','检查','完成']:['工作区','设计','图标']
      for (const name of names)button(name,()=>report('已选中'+name),items)
      break
    }
    case 'sol-field':case 'sol-text-input':case 'sol-search-field':case 'sol-otp-field':case 'sol-number-field': {
      const control=input(label,id==='sol-number-field'?'number':id==='sol-search-field'?'search':'text')
      if(id==='sol-number-field'){control.value='1';control.min='0';control.max='99'}
      if(id==='sol-otp-field'){
        control.inputMode='numeric'
        control.maxLength=6
        control.placeholder='输入六位数字'
        control.oninput=()=>{control.value=control.value.replace(/\D/g,'');report('已输入 '+control.value.length+' 位')}
      }
      if(id==='sol-search-field'){
        const search=()=>report(options.filter(o=>o.includes(control.value.trim())).join(' · ')||'无结果')
        control.oninput=search
        search()
      }
      break
    }
    case 'sol-combobox': {
      const select=node('select')
      select.disabled=!!props.disabled
      select.setAttribute('aria-label',label)
      for(const option of options)node('option',option,'',select)
      select.onchange=()=>report(select.value)
      break
    }
    case 'sol-dialog-frame':case 'sol-sheet-frame':case 'sol-popover':case 'sol-menu':case 'sol-command-palette': {
      const reveal=()=>{
        if(id==='sol-command-palette' && props.commands)return props.commands()
        open(label,options,report,id==='sol-menu')
        const dialog=root.querySelector('dialog')
        if (id==='sol-sheet-frame') dialog.classList.add('sheet')
        if (id==='sol-popover') dialog.classList.add('popover')
      }
      const opener=button('打开'+label,reveal)
      opener.oncontextmenu=e=>{e.preventDefault();if(!opener.disabled)reveal()}
      opener.onkeydown=e=>{
        if(e.key==='ContextMenu'||(e.key==='F10' && e.shiftKey)){
          e.preventDefault()
          if(!e.repeat && !e.isComposing)reveal()
        }
      }
      break
    }
    case 'sol-toast-stack': {
      const notices=node('div','','notices')
      notices.setAttribute('aria-live','polite')
      let n=0
      button('添加通知',()=>{
        const item=node('div','示例通知 '+(++n),'row',notices)
        button('关闭',()=>item.remove(),item)
        if(notices.children.length>3)notices.firstElementChild.remove()
      })
      break
    }
    case 'sol-swipe-reveal-row': {
      const item=button('滑动或点按查看操作',()=>{commands.hidden=!commands.hidden})
      const commands=row()
      commands.hidden=true
      for(const name of ['置顶','隐藏'])button(name,()=>{report(name);commands.hidden=true},commands)
      item.style.touchAction='pan-y'
      let start, swiped=false
      item.onpointerdown=e=>{
        if(e.button!==0||!e.isPrimary)return
        swiped=false
        start=e.clientX
        item.setPointerCapture(e.pointerId)
      }
      item.onpointercancel=()=>{start=undefined;swiped=false}
      item.onpointerup=e=>{
        if(e.isPrimary && e.button===0 && Math.abs(start-e.clientX)>40) {
          commands.hidden=false
          swiped=true
        }
        start=undefined
      }
      item.addEventListener('click',e=>{
        if(swiped && e.detail>0)e.stopImmediatePropagation()
        swiped=false
      },{capture:true})
      break
    }
    case 'sol-sortable-list': {
      const group=node('div')
      const names=[...options]
      const render=()=>{
        group.replaceChildren()
        names.forEach((name,i)=>{
          const item=node('div',name,'row',group)
          function move(to){
            if(to<0 || to>=names.length)return
            names.splice(to,0,names.splice(i,1)[0]);render()
            group.children[to].querySelector('button:enabled')?.focus()
            report(names.join(' · '))
          }
          button('上移',()=>move(i-1),item).disabled=!!props.disabled||!i
          button('下移',()=>move(i+1),item).disabled=!!props.disabled||i===names.length-1
          if(props.disabled)return
          item.draggable=true
          item.ondragstart=e=>e.dataTransfer.setData('application/x-sol-row',String(i))
          item.ondragover=e=>e.preventDefault()
          item.ondrop=e=>{
            e.preventDefault()
            const data=e.dataTransfer.getData('application/x-sol-row')
            if(!/^\d+$/.test(data)||Number(data)>=names.length)return
            names.splice(i,0,names.splice(Number(data),1)[0]);render();report(names.join(' · '))
          }
        })
      }
      render()
      break
    }
    case 'sol-compare-slider':case 'sol-slider': {
      const preview=node('div','',id==='sol-compare-slider'?'compare':'')
      range(v=>preview.style.setProperty('--value',v+'%'))
      if(id==='sol-compare-slider')button('等宽对比',()=>{
        const slider=root.querySelector('input')
        slider.value='50'
        slider.oninput()
      })
      break
    }
    case 'sol-agent-branch-graph':case 'sol-flowchart-canvas':case 'sol-trace-waterfall': {
      const chart=node('div','','chart')
      const points=['规划','实现','验证']
      if(id==='sol-trace-waterfall') points.forEach((name,i)=>{
        const r=node('div',name+' · '+(i+1)+' s','trace',chart)
        r.style.marginInlineStart=i*18+'%';r.style.width=(24+i*15)+'%'
      })
      else {
        chart.classList.add(id==='sol-agent-branch-graph'?'branches':'sequence')
        points.forEach((name,i)=>button(name,()=>report('步骤 '+(i+1)+' · '+name),chart))
      }
      break
    }
    case 'sol-fluid-orb':case 'sol-voice-ring':case 'sol-grid-reveal':case 'sol-gooey-indicator': {
      const visual=node('div','','effect '+id)
      visual.setAttribute('aria-hidden','true')
      const count=id==='sol-grid-reveal'?12:id==='sol-gooey-indicator'?3:1
      for(let i=0;i<count;i++)node('i','','',visual).style.animationDelay=(i*70)+'ms'
      button('切换状态',()=>{visual.classList.toggle('active');report(visual.classList.contains('active')?'运行中':'待命中')})
      break
    }
    case 'sol-sound-kit': {
      let audio
      button('试听提示音',async()=>{
        try {
          audio??=new AudioContext()
          await audio.resume()
          const tone=audio.createOscillator(),amp=audio.createGain()
          amp.gain.setValueAtTime(.08,audio.currentTime)
          amp.gain.exponentialRampToValueAtTime(.001,audio.currentTime+.08)
          tone.frequency.value=540
          tone.frequency.linearRampToValueAtTime(810,audio.currentTime+.08)
          tone.connect(amp).connect(audio.destination)
          tone.start();tone.stop(audio.currentTime+.08);report('已请求播放')
        } catch {report('音频不可用')}
      })
      cleanups.push(()=>audio?.close().catch(()=>{}))
      break
    }
    case 'sol-avatar': {
      const group=row()
      for(const letter of ['林','许','徐'])node('span',letter,'avatar',group)
      break
    }
    case 'sol-scroll-edge-fade': {
      const list=node('div','','edges')
      list.tabIndex=0
      for(let i=1;i<=12;i++)node('p','记录 '+i,'',list)
      break
    }
    case 'sol-copy-action': {
      const src=node('code',text)
      src.tabIndex=0
      src.id='copy-'+(++nextSampleId)
      status.id=src.id+'-status'
      const btn=button('复制内容')
      btn.dataset.copy=src.id
      btn.setAttribute('aria-describedby',status.id)
      bindSolClipboard(document,undefined,root)
      break
    }
    case 'sol-settings-link':button('打开偏好设置',props.settings||(()=>report('已选择偏好设置')));break
    case 'sol-workspace-frame':case 'sol-page-frame': {
      const pane=node('div','','inset')
      node('h3',text,'',pane)
      if(id==='sol-workspace-frame')button('新建',()=>report('已新建演示项目'),pane)
      node('p',spec.summary,'',pane)
      break
    }
    default: throw Error('No Sol renderer for '+id)
  }
  return ()=>{for(const dispose of cleanups)dispose();root.remove()}
}
