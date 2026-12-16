#!/usr/bin/env node
// FAQ 离线评测（A0 评测集 / A5 阈值校准）：与 KbFaqMatcher / KbFaqService.match 同口径，不访问 DB / 网络。
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const args = process.argv.slice(2);

function argValue(name, fallback) {
  const prefix = `--${name}=`;
  const hit = args.find((item) => item.startsWith(prefix));
  return hit ? hit.slice(prefix.length) : fallback;
}

const threshold = Number(argValue('threshold', '0.86'));
const margin = Number(argValue('margin', '0.04'));
const minLength = Number(argValue('min-length', '6'));
const datasetPath = resolve(
  root,
  argValue('dataset', 'payroll-tests/src/test/resources/kb-faq/faq-eval-cases.json')
);
const dataset = JSON.parse(readFileSync(datasetPath, 'utf8'));
const today = argValue('as-of', dataset.as_of);
const jsonOutput = args.includes('--json');

const EDGE = /^[\s\p{Z}\p{P}]$/u;
const SPACES = /[\s\p{Z}]+/gu;

function normalize(text) {
  if (text === null || text === undefined || text === '') return '';
  let value = String(text).normalize('NFKC').toLowerCase().replace(SPACES, ' ').trim();
  const cps = Array.from(value);
  let start = 0;
  let end = cps.length;
  while (start < end && EDGE.test(cps[start])) start++;
  while (end > start && EDGE.test(cps[end - 1])) end--;
  return cps.slice(start, end).join('').trim();
}

function sha256Hex(value) {
  return createHash('sha256').update(value, 'utf8').digest('hex');
}

function bigrams(normalized) {
  const cps = Array.from(normalized || '');
  if (cps.length === 0) return [];
  if (cps.length === 1) return [cps[0]];
  const result = [];
  const seen = new Set();
  for (let i = 0; i < cps.length - 1; i++) {
    const gram = cps[i] + cps[i + 1];
    if (!seen.has(gram)) {
      seen.add(gram);
      result.push(gram);
    }
  }
  return result;
}

function dice(left, right) {
  if (!left.length || !right.length) return 0;
  const set = new Set(left);
  const other = new Set(right);
  let common = 0;
  for (const gram of set) {
    if (other.has(gram)) common++;
  }
  return (2 * common) / (set.size + other.size);
}

function effective(faq) {
  if (faq.status !== 'ACTIVE') return false;
  if (faq.effective_from && today < faq.effective_from) return false;
  if (faq.effective_to && today > faq.effective_to) return false;
  return true;
}

const activeSeries = new Set(
  (dataset.series || []).filter((item) => item.status === 'ACTIVE').map((item) => item.series_id)
);
const faqs = dataset.faqs.filter((faq) => activeSeries.has(faq.series_id) && effective(faq));
const termsByHash = new Map();
for (const faq of faqs) {
  const entries = [
    { text: faq.question, type: 'QUESTION' },
    ...(faq.aliases || []).map((alias) => ({ text: alias, type: 'ALIAS' })),
  ];
  for (const entry of entries) {
    const normalized = normalize(entry.text);
    if (!normalized) continue;
    const hash = sha256Hex(normalized);
    if (!termsByHash.has(hash)) termsByHash.set(hash, []);
    termsByHash.get(hash).push({ faq, type: entry.type, normalized });
  }
}
const fuzzyCandidates = faqs.map((faq) => ({
  faq,
  bigrams: [faq.question, ...(faq.aliases || [])].flatMap((text) => [bigrams(normalize(text))]),
}));

function match(input) {
  const normalized = normalize(input);
  if (!normalized) return { result: 'miss', faqId: null, matchType: null, score: 0 };

  const exactMatches = termsByHash.get(sha256Hex(normalized)) || [];
  const distinct = new Map();
  for (const matchTerm of exactMatches) {
    if (!distinct.has(matchTerm.faq.faq_id)) distinct.set(matchTerm.faq.faq_id, matchTerm);
  }
  if (distinct.size > 1) {
    return { result: 'ambiguous', faqId: null, matchType: null, score: 1.0 };
  }
  if (distinct.size === 1) {
    const [only] = distinct.values();
    const alias = only.type === 'ALIAS';
    return {
      result: alias ? 'alias' : 'exact',
      faqId: only.faq.faq_id,
      matchType: alias ? 'ALIAS' : 'EXACT',
      score: 1.0,
    };
  }

  if (Array.from(normalized).length < minLength) {
    return { result: 'miss', faqId: null, matchType: null, score: 0 };
  }
  const inputBigrams = bigrams(normalized);
  const scores = fuzzyCandidates.map((candidate) => {
    const score = candidate.bigrams.reduce(
      (best, grams) => Math.max(best, dice(inputBigrams, grams)),
      0
    );
    return { faqId: candidate.faq.faq_id, score };
  });
  scores.sort((left, right) => right.score - left.score || left.faqId - right.faqId);
  if (!scores.length || scores[0].score < threshold) {
    return { result: 'miss', faqId: null, matchType: null, score: scores[0]?.score || 0 };
  }
  if (scores.length > 1 && scores[0].score - scores[1].score < margin) {
    return { result: 'ambiguous', faqId: null, matchType: null, score: scores[0].score };
  }
  return {
    result: 'fuzzy',
    faqId: scores[0].faqId,
    matchType: 'FUZZY',
    score: Number(scores[0].score.toFixed(4)),
  };
}

function validate(testCase, outcome) {
  const hit = ['exact', 'alias', 'fuzzy'].includes(outcome.result);
  if (testCase.expected === 'hit') {
    if (!hit) return `期望命中 FAQ ${testCase.expected_faq_id}，实际 ${outcome.result}`;
    if (outcome.faqId !== testCase.expected_faq_id) {
      return `期望 FAQ ${testCase.expected_faq_id}，实际 FAQ ${outcome.faqId}`;
    }
    if (testCase.expected_match_type && outcome.matchType !== testCase.expected_match_type) {
      return `期望匹配类型 ${testCase.expected_match_type}，实际 ${outcome.matchType}`;
    }
    return null;
  }
  if (testCase.expected === 'ambiguous') {
    return outcome.result === 'ambiguous'
      ? null
      : `期望 ambiguous，实际 ${outcome.result}（faq=${outcome.faqId ?? '-'}）`;
  }
  if (testCase.expected === 'no_direct') {
    return hit ? `期望不直出，实际命中 FAQ ${outcome.faqId}（${outcome.result}）` : null;
  }
  return `未知期望: ${testCase.expected}`;
}

const results = dataset.cases.map((testCase) => {
  const outcome = match(testCase.input);
  const error = validate(testCase, outcome);
  return { testCase, outcome, error };
});
const failures = results.filter((item) => item.error);
const byResult = {};
const byCategory = {};
for (const item of results) {
  byResult[item.outcome.result] = (byResult[item.outcome.result] || 0) + 1;
  const stat = (byCategory[item.testCase.category] ||= { total: 0, pass: 0, hit: 0 });
  stat.total++;
  if (!item.error) stat.pass++;
  if (['exact', 'alias', 'fuzzy'].includes(item.outcome.result)) stat.hit++;
}
const payroll = results.filter(
  (item) => item.testCase.category === 'payroll_calculation_negative'
);
const payrollDirectHits = payroll.filter((item) =>
  ['exact', 'alias', 'fuzzy'].includes(item.outcome.result)
).length;

const report = {
  config: { threshold, margin, minLength, asOf: today },
  dataset: {
    path: datasetPath.replaceAll('\\', '/').split('/payroll-tests/').pop(),
    version: dataset.version,
    faqs: dataset.faqs.length,
    seedFaqs: dataset.faqs.filter((faq) => faq.seed).length,
    cases: dataset.cases.length,
  },
  totals: {
    passed: results.length - failures.length,
    failed: failures.length,
    payrollNegativeCases: payroll.length,
    payrollNegativeDirectHits: payrollDirectHits,
  },
  byResult,
  byCategory,
  failures: failures.map((item) => ({
    id: item.testCase.id,
    category: item.testCase.category,
    input: item.testCase.input,
    expected: item.testCase.expected,
    actual: item.outcome,
    error: item.error,
  })),
};

if (jsonOutput) {
  console.log(JSON.stringify(report, null, 2));
} else {
  console.log(
    `FAQ 评测 ${report.dataset.version} · faqs=${report.dataset.faqs} (seed=${report.dataset.seedFaqs}) · cases=${report.dataset.cases}`
  );
  console.log(
    `配置 threshold=${threshold} margin=${margin} minLength=${minLength} asOf=${today}`
  );
  console.log(
    `结果 passed=${report.totals.passed} failed=${report.totals.failed} · 命中分布 ${JSON.stringify(byResult)}`
  );
  console.log(
    `薪酬计算类负例 ${payroll.length} 题，直接命中 ${payrollDirectHits} 题`
  );
  console.table(
    Object.fromEntries(
      Object.entries(byCategory).map(([category, stat]) => [
        category,
        { total: stat.total, pass: stat.pass, hit: stat.hit },
      ])
    )
  );
  for (const failure of report.failures) {
    console.error(
      `FAIL ${failure.id} [${failure.category}] "${failure.input}" 期望=${failure.expected} 实际=${JSON.stringify(failure.actual)} — ${failure.error}`
    );
  }
}

const ok = failures.length === 0 && payrollDirectHits === 0;
process.exit(ok ? 0 : 1);
