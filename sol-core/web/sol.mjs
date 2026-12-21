import system from './system.mjs'

export function runtimeState(wire, operation) {
  const [label, action] = Object.hasOwn(system.phases, wire) ? system.phases[wire] : system.phases.unknown
  const op = Object.hasOwn(system.operations, operation) && system.operations[operation]
  return {label: op && op[0] === wire ? op[1] : label, action}
}

export function capability(name, access, locked = false, platform) {
  if (!Object.hasOwn(system.capabilities,name)) return 'blocked'
  const rule = system.capabilities[name]
  if (locked && rule.requiresUnlock) return 'blocked'
  if (access !== 'available' || (platform && rule.platforms && !rule.platforms.includes(platform))) return rule.fallback
  return 'native'
}

export function shortcut(event, platform) {
  const primary = platform === 'macos' ? event.metaKey && !event.ctrlKey : event.ctrlKey && !event.metaKey
  return primary && !event.altKey && !event.shiftKey && !event.repeat && !event.isComposing
}

// Disabled or hidden rows never acquire focus. Key repeat moves but never commits.
export function navigate(root, event, selector) {
  const rows = [...root.querySelectorAll(selector)].filter(el => !el.disabled && el.getClientRects().length)
  if (!rows.length || event.isComposing) return false
  const index = rows.indexOf(event.target)
  const next = {ArrowUp:index <= 0 ? rows.length - 1 : index - 1,
    ArrowDown:(index + 1) % rows.length, Home:0, End:rows.length - 1}
  if (!Object.hasOwn(next, event.key)) return false
  if (index < 0 && ['Home','End'].includes(event.key)) return false
  event.preventDefault()
  rows[next[event.key]].focus()
  return true
}

// Bind a hold to the observed target, not to the latest selection. A short click opens
// a separate accessible confirmation. Lost capture, release, Escape and blur cancel.
export function hold(button, target, commit, confirm, ms = 1200) {
  let pending = null, frame
  const scope = new AbortController()
  const listen = (node, name, fn) => node.addEventListener(name, fn, {signal:scope.signal})
  function reset() {
    pending = null
    cancelAnimationFrame(frame)
    button.style.removeProperty('--progress')
    button.removeAttribute('data-holding')
  }
  function down(key) {
    if (pending || button.disabled) return
    const id = target()
    if (id == null) return
    pending = {key, id, start:performance.now()}
    button.setAttribute('data-holding','')
    const tick = now => {
      if (!pending || id !== target() || button.disabled || !button.isConnected || document.hidden) return reset()
      const progress = Math.max(0, (now - pending.start) / ms)
      if (progress < 1) {
        button.style.setProperty('--progress', (progress * 100) + '%')
        frame = requestAnimationFrame(tick)
      } else {
        reset()
        commit(id)
      }
    }
    frame = requestAnimationFrame(tick)
  }
  listen(button,'pointerdown',e => {
    if (e.button !== 0 || !e.isPrimary || pending) return
    button.setPointerCapture(e.pointerId)
    down(e.pointerId)
  })
  listen(button,'pointermove',e => {
    if (pending?.key !== e.pointerId) return
    const r = button.getBoundingClientRect()
    if (e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom) reset()
  })
  listen(button,'keydown',e => {
    if (e.key === 'Escape') { reset(); return }
    if (!['Enter',' '].includes(e.key)) return
    e.preventDefault()
    if (!e.repeat) down(e.key)
  })
  function release(key) {
    if (!pending || pending.key !== key) return
    const {id} = pending
    reset()
    if (!button.disabled && id === target()) confirm(id)
  }
  listen(button,'pointerup',e => release(e.pointerId))
  listen(button,'keyup',e => { if (['Enter',' '].includes(e.key)) {e.preventDefault(); release(e.key)} })
  listen(button,'click',e => {
    // Native keyboard clicks are prevented above. A screen reader can activate without key events.
    if (e.detail === 0 && !button.disabled && !pending && target() != null) confirm(target())
  })
  for (const event of ['pointercancel','lostpointercapture','blur']) listen(button,event,reset)
  listen(window,'blur',reset)
  listen(document,'visibilitychange',reset)
  return () => {reset(); scope.abort()}
}

export function placeWindow(frame, workArea, scale = 1) {
  const bound = (value, max) => Math.max(0,Math.min(value,max))
  const width = bound(Math.round(frame.width * scale), workArea.width)
  const height = bound(Math.round(frame.height * scale), workArea.height)
  return {width, height, x:bound(frame.x,workArea.width-width), y:bound(frame.y,workArea.height-height)}
}
