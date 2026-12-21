// Can also be embedded in the local pairing document without a module loader.
export function bindSolClipboard(root, clipboard = () => navigator.clipboard, container = root) {
  for (const button of container.querySelectorAll('button[data-copy]')) {
    const source = root.getElementById(button.dataset.copy)
    const live = root.getElementById(button.getAttribute('aria-describedby'))
    let busy = false
    button.onclick = async () => {
      if (busy) return
      const text = source.textContent
      busy = true
      button.setAttribute('aria-disabled', 'true')
      live.removeAttribute('data-error')
      live.textContent = '正在复制'
      try {
        await clipboard().writeText(text)
        live.textContent = source.textContent === text ? '已复制' : '内容已更新，请重新复制'
      } catch {
        live.dataset.error = 'true'
        live.textContent = '复制失败，请手动复制或重试'
        if (root.activeElement === button && source.textContent === text) {
          source.focus()
          root.getSelection()?.selectAllChildren(source)
        }
      } finally {
        busy = false
        button.removeAttribute('aria-disabled')
      }
    }
  }
}
