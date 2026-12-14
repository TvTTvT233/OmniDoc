import { describe, expect, it } from 'vitest'
import {
  captureSelection,
  replaceSelection,
  resolveSelection,
  suggestionText,
} from './selectionRewrite'

function selectRange(root, blockIndex, startOffset, endOffset) {
  const block = root.querySelectorAll('p')[blockIndex]
  const walker = document.createTreeWalker(block, window.NodeFilter.SHOW_TEXT)
  const range = document.createRange()
  let node
  let at = 0
  let started = false
  while ((node = walker.nextNode())) {
    const next = at + node.nodeValue.length
    if (!started && startOffset < next) {
      range.setStart(node, startOffset - at)
      started = true
    }
    if (started && endOffset <= next) {
      range.setEnd(node, endOffset - at)
      break
    }
    at = next
  }
  const selection = window.getSelection()
  selection.removeAllRanges()
  selection.addRange(range)
  return selection
}

describe('selectionRewrite DOM range anchor contract', () => {
  it('replaces only the targeted duplicate occurrence', () => {
    const root = document.createElement('div')
    root.innerHTML = '<p>相同原句</p><p>相同原句</p>'
    document.body.appendChild(root)
    try {
      const anchor = captureSelection(root, selectRange(root, 1, 0, 4))
      expect(anchor?.original).toBe('相同原句')
      const resolved = resolveSelection(root, anchor)
      expect(resolved).not.toBeNull()
      replaceSelection(resolved, '建议文本')
      expect(root.innerHTML).toBe('<p>相同原句</p><p>建议文本</p>')
    } finally {
      root.remove()
    }
  })

  it('preserves surrounding inline formatting and escapes HTML literals', () => {
    const root = document.createElement('div')
    root.innerHTML = '<p><i>前</i>甲<b>乙丙</b>丁<em>后</em></p>'
    document.body.appendChild(root)
    try {
      const anchor = captureSelection(root, selectRange(root, 0, 1, 5))
      expect(anchor?.original).toBe('甲乙丙丁')
      const resolved = resolveSelection(root, anchor)
      replaceSelection(resolved, '新<字>')
      expect(root.innerHTML).toBe('<p><i>前</i>新&lt;字&gt;<em>后</em></p>')
    } finally {
      root.remove()
    }
  })

  it('detects conflict when target paragraph text or inline formatting changes', () => {
    const root = document.createElement('div')
    root.innerHTML = '<p>甲<b>乙</b>丙</p>'
    document.body.appendChild(root)
    try {
      const anchor = captureSelection(root, selectRange(root, 0, 0, 3))
      const bold = root.querySelector('b')
      const em = document.createElement('em')
      em.textContent = bold.textContent
      bold.replaceWith(em)
      expect(resolveSelection(root, anchor)).toBeNull()
    } finally {
      root.remove()
    }
  })

  it('normalizes HTML and plain text rewrite suggestions consistently', () => {
    expect(suggestionText({ content: '第一行\r\n第二行', contentFormat: 'text' })).toBe('第一行\n第二行')
    expect(suggestionText({ content: '<p>第一段</p><script>evil()</script><p>第二段</p>', contentFormat: 'html' }))
      .toBe('第一段\n第二段')
  })
})
