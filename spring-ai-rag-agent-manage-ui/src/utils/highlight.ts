/**
 * 引用原文安全高亮（P1.1 G8b）。
 *
 * 后端只返回原文偏移区间（start/end），这里负责：
 * 1) 校验/裁剪/排序/合并区间；
 * 2) **先转义原文片段，再插入 `<mark>`**——任何 `<script>` 等标签都只会以文本显示；
 * 3) 无有效区间时返回纯转义文本，不产生空 `<mark>`。
 *
 * 唯一允许 `v-html` 的地方是 `EvalRunListView`/`ChatView` 使用本函数产出的字符串。
 */
export interface TextRange {
  start: number
  end: number
}

const ESCAPE_MAP: Record<string, string> = {
  '&': '&amp;',
  '<': '&lt;',
  '>': '&gt;',
  '"': '&quot;',
  "'": '&#39;',
}

export function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/g, (ch) => ESCAPE_MAP[ch] ?? ch)
}

export function normalizeRanges(contentLength: number, ranges?: TextRange[] | null): TextRange[] {
  if (!ranges || !ranges.length) return []
  const valid = ranges
    .filter(
      (r) =>
        Number.isFinite(r.start) &&
        Number.isFinite(r.end) &&
        r.start >= 0 &&
        r.end <= contentLength &&
        r.start < r.end,
    )
    .sort((a, b) => a.start - b.start)
  const merged: TextRange[] = []
  for (const range of valid) {
    const last = merged[merged.length - 1]
    if (last && range.start <= last.end) {
      last.end = Math.max(last.end, range.end)
    } else {
      merged.push({ start: range.start, end: range.end })
    }
  }
  return merged
}

/**
 * 生成安全的原文 HTML：所有片段先转义，命中区间包 `<mark>`。
 * 例：content=`<script>x</script>` + 区间覆盖前 8 字 → `&lt;script&gt;` 纯文本，不会执行。
 */
export function renderHighlighted(content: string, ranges?: TextRange[] | null): string {
  const text = content ?? ''
  const merged = normalizeRanges(text.length, ranges)
  if (!merged.length) return escapeHtml(text)
  let html = ''
  let cursor = 0
  for (const range of merged) {
    html += escapeHtml(text.slice(cursor, range.start))
    html += `<mark>${escapeHtml(text.slice(range.start, range.end))}</mark>`
    cursor = range.end
  }
  html += escapeHtml(text.slice(cursor))
  return html
}