export function isFaqCitation(cite) {
  return Boolean(cite) && (cite.source_type === 'FAQ' || Number(cite.faq_id) > 0);
}

export function citationKey(cite) {
  return isFaqCitation(cite)
    ? `${cite.series_id}-faq-${cite.faq_id}`
    : `${cite.series_id}-${cite.chunk_id}`;
}

export function citationMeta(cite) {
  if (isFaqCitation(cite)) {
    return `FAQ #${cite.faq_id}`;
  }
  const parts = [];
  if (cite.page_no) parts.push(`第 ${cite.page_no} 页`);
  if (cite.title_path) parts.push(cite.title_path);
  if (cite.chunk_seq) parts.push(`分块 #${cite.chunk_seq}`);
  return parts.join(' · ') || '位置未标注';
}

export function citationHeadline(cite) {
  if (isFaqCitation(cite)) {
    return [cite.series_name || '未知知识库', 'FAQ 标准答案', cite.title_path || '问题未标注'].join(' › ');
  }
  const parts = [cite.series_name || '未知知识库', cite.document_name || '未知文档'];
  if (cite.page_no) parts.push(`第 ${cite.page_no} 页`);
  if (cite.title_path) parts.push(cite.title_path);
  if (cite.chunk_seq) parts.push(`分块 #${cite.chunk_seq}`);
  return parts.join(' › ');
}
