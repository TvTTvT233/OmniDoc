const blockSelector = 'p,div,li,blockquote,pre,h1,h2,h3,h4,h5,h6,td,th'

function boundary(root, node, offset, isStart) {
  const element = node.nodeType === Node.ELEMENT_NODE ? node : node.parentElement
  const closest = element?.closest(blockSelector)
  const block = closest && root.contains(closest) ? closest : root
  const prefix = document.createRange()
  prefix.selectNodeContents(block)
  prefix.setEnd(node, offset)
  const position = prefix.toString().length
  const text = block.textContent
  const context = isStart ? text.slice(Math.max(0, position - 24), position) : text.slice(position, position + 24)
  return { block, node, position, context }
}

export function captureSelection(root, selection) {
  if (!root || !selection?.rangeCount || selection.isCollapsed) return null
  const range = selection.getRangeAt(0).cloneRange()
  if (!root.contains(range.startContainer) || !root.contains(range.endContainer)) return null
  const text = range.toString()
  if (!text.trim()) return null
  return {
    range, contents: range.cloneContents(), original: selection.toString(),
    start: boundary(root, range.startContainer, range.startOffset, true),
    end: boundary(root, range.endContainer, range.endOffset, false)
  }
}

function matchesBoundary(root, saved, node, offset, isStart) {
  const current = boundary(root, node, offset, isStart)
  if (current.block !== saved.block) return false
  // A live range follows adjacent edits. If the browser changes its container,
  // also require the original block offset and nearby text to agree.
  return current.node === saved.node ||
    (current.position === saved.position && current.context === saved.context)
}

export function resolveSelection(root, anchor) {
  if (!root || !anchor) return null
  const r = anchor.range
  if (!root.contains(r.startContainer) || !root.contains(r.endContainer) ||
      r.collapsed || !r.cloneContents().isEqualNode(anchor.contents)) return null
  if (!matchesBoundary(root, anchor.start, r.startContainer, r.startOffset, true) ||
      !matchesBoundary(root, anchor.end, r.endContainer, r.endOffset, false)) return null
  return r.cloneRange()
}

// Selection rewrites preview and insert the same visible text, including line breaks.
export function suggestionText(data) {
  if (data.contentFormat !== 'html') return String(data.content ?? '').replace(/\r\n?/g, '\n')
  const template = document.createElement('template')
  template.innerHTML = data.content
  const fragment = template.content
  fragment.querySelectorAll('script,style,template').forEach(el => el.remove())
  fragment.querySelectorAll('br').forEach(el => el.replaceWith('\n'))
  fragment.querySelectorAll(blockSelector).forEach(el => el.append('\n'))
  return fragment.textContent.trimEnd()
}

export function replaceSelection(range, text) {
  const fragment = document.createDocumentFragment()
  text.split('\n').forEach((line, i) => {
    if (i) fragment.append(document.createElement('br'))
    fragment.append(line)
  })
  range.deleteContents()
  range.insertNode(fragment)
}
