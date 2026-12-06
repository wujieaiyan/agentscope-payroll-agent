/** 深链 `?session=` 命中未删除会话时才采用，否则回落到会话列表首项。 */
export function pickInitialSession(sessions, querySession) {
  if (!Array.isArray(sessions) || !sessions.length) return null;
  const wanted = Number(querySession);
  if (Number.isFinite(wanted) && wanted > 0) {
    const matched = sessions.find((item) => Number(item.id) === wanted);
    if (matched) return matched;
  }
  return sessions[0];
}

/** 关键词高亮切分：大小写不敏感，返回 [{ text, hit }]，由模板渲染为安全文本。 */
export function splitHighlight(text, keyword) {
  const source = String(text ?? '');
  const needle = String(keyword ?? '').trim();
  if (!source || !needle) return source ? [{ text: source, hit: false }] : [];
  const lower = source.toLowerCase();
  const lowerNeedle = needle.toLowerCase();
  const segments = [];
  let cursor = 0;
  let index = lower.indexOf(lowerNeedle);
  while (index >= 0) {
    if (index > cursor) segments.push({ text: source.slice(cursor, index), hit: false });
    segments.push({ text: source.slice(index, index + needle.length), hit: true });
    cursor = index + needle.length;
    index = lower.indexOf(lowerNeedle, cursor);
  }
  if (cursor < source.length) segments.push({ text: source.slice(cursor), hit: false });
  return segments;
}
