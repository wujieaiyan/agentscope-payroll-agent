#!/usr/bin/env node
// 语义影子报告：聚合 SemanticShadowRecorder 产出的 <yyyy-MM-dd>.jsonl，只输出标签分布、
// L0/L1/L2 分歧率与延迟分位，用于漂移预警。事件本身只含问题哈希，本脚本不再落原文。
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';

function parseArgs(argv) {
  const args = { dir: 'target/semantic-shadow', days: 7, json: false };
  for (let i = 0; i < argv.length; i += 2) {
    const key = argv[i];
    const value = argv[i + 1];
    if (!key?.startsWith('--') || value === undefined) {
      fail(`参数格式错误：${key ?? ''} ${value ?? ''}`);
    }
    if (key === '--dir') args.dir = value;
    else if (key === '--days') args.days = Number(value);
    else if (key === '--json') args.json = value === 'true';
    else fail(`未知参数：${key}`);
  }
  if (!Number.isInteger(args.days) || args.days <= 0) fail('--days 必须为正整数');
  return args;
}

function fail(message) {
  console.error(`[影子报告] ${message}`);
  process.exit(2);
}

const DATE_FILE = /^(\d{4}-\d{2}-\d{2})\.jsonl$/;

function recentFiles(dir, days) {
  let entries;
  try {
    entries = readdirSync(dir);
  } catch (error) {
    fail(`目录不可读：${dir}（${error.message}）`);
  }
  const cutoff = Date.now() - days * 86_400_000;
  const files = [];
  for (const name of entries) {
    const match = DATE_FILE.exec(name);
    if (!match) continue;
    const full = join(dir, name);
    // 用文件 mtime 判断“最近”，避免因时区差异把当天文件漏掉。
    if (statSync(full).mtimeMs >= cutoff) {
      files.push({ date: match[1], path: full });
    }
  }
  files.sort((left, right) => left.date.localeCompare(right.date));
  return files;
}

function summarize(path, acc) {
  let lines;
  try {
    lines = readFileSync(path, 'utf8').split(/\r?\n/);
  } catch (error) {
    fail(`文件不可读：${path}（${error.message}）`);
  }
  for (const line of lines) {
    if (!line.trim()) continue;
    let event;
    try {
      event = JSON.parse(line);
    } catch (error) {
      acc.malformed += 1;
      continue;
    }
    acc.total += 1;
    const l0 = event.l0 ?? {};
    const semantic = event.semantic ?? {};
    const l2 = event.l2 ?? {};
    const final = event.final ?? {};
    const env = event.env ?? {};

    acc.l0Decision[l0.decision ?? ''] = (acc.l0Decision[l0.decision ?? ''] ?? 0) + 1;
    if (l0.forced === true) acc.l0Forced += 1;

    const label = semantic.label || 'unavailable';
    acc.semanticLabel[label] = (acc.semanticLabel[label] ?? 0) + 1;
    if (semantic.confident === true) acc.semanticConfident += 1;
    const reason = semantic.reason_code || '';
    acc.semanticReason[reason] = (acc.semanticReason[reason] ?? 0) + 1;

    // L0 强制终止与 L1 高置信同时出现，说明两层判定重叠，需人工抽查。
    if (l0.forced === true && semantic.confident === true && label !== 'unavailable') {
      acc.l0l1Overlap += 1;
    }
    // L1 不可用时才有必要落到 L2 模型路由。
    if (label === 'unavailable') {
      acc.semanticUnavailable += 1;
    }
    if (l2.need === true) acc.l2Need += 1;
    if (final.need_kb === true) acc.finalNeedKb += 1;

    const latency = Number(final.latency_ms);
    if (Number.isFinite(latency) && latency >= 0) acc.latencies.push(latency);

    const digest = env.model_digest || '';
    if (digest) acc.modelDigest[digest] = (acc.modelDigest[digest] ?? 0) + 1;
    const fingerprint = env.seed_fingerprint || '';
    if (fingerprint) acc.seedFingerprint[fingerprint] = (acc.seedFingerprint[fingerprint] ?? 0) + 1;
    const threshold = env.threshold_version || '';
    if (threshold) acc.thresholdVersion[threshold] = (acc.thresholdVersion[threshold] ?? 0) + 1;
  }
}

function emptyAcc() {
  return {
    total: 0,
    malformed: 0,
    l0Forced: 0,
    l0Decision: {},
    semanticLabel: {},
    semanticConfident: 0,
    semanticReason: {},
    semanticUnavailable: 0,
    l0l1Overlap: 0,
    l2Need: 0,
    finalNeedKb: 0,
    latencies: [],
    modelDigest: {},
    seedFingerprint: {},
    thresholdVersion: {},
  };
}

function percentile(sorted, p) {
  if (sorted.length === 0) return 0;
  const index = Math.min(sorted.length - 1, Math.max(0, Math.ceil(p * sorted.length) - 1));
  return sorted[index];
}

function toReport(acc, days) {
  const sorted = [...acc.latencies].sort((left, right) => left - right);
  const confidentRate = acc.total === 0 ? 0 : acc.semanticConfident / acc.total;
  const overlapRate = acc.semanticConfident === 0 ? 0 : acc.l0l1Overlap / acc.semanticConfident;
  return {
    windowDays: days,
    total: acc.total,
    malformed: acc.malformed,
    l0: { forced: acc.l0Forced, decision: acc.l0Decision },
    semantic: {
      label: acc.semanticLabel,
      confident: acc.semanticConfident,
      confidentRate: Number(confidentRate.toFixed(4)),
      unavailable: acc.semanticUnavailable,
      reason: acc.semanticReason,
    },
    divergences: {
      l0L1Overlap: acc.l0l1Overlap,
      l0L1OverlapRate: Number(overlapRate.toFixed(4)),
      semanticUnavailable: acc.semanticUnavailable,
    },
    l2: { need: acc.l2Need, finalNeedKb: acc.finalNeedKb },
    latencyMs: {
      p50: percentile(sorted, 0.5),
      p95: percentile(sorted, 0.95),
      max: sorted.length === 0 ? 0 : sorted[sorted.length - 1],
    },
    env: {
      modelDigest: acc.modelDigest,
      seedFingerprint: acc.seedFingerprint,
      thresholdVersion: acc.thresholdVersion,
    },
  };
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  const files = recentFiles(args.dir, args.days);
  const acc = emptyAcc();
  for (const file of files) summarize(file.path, acc);
  const report = toReport(acc, args.days);

  if (args.json) {
    console.log(JSON.stringify(report, null, 2));
    return;
  }
  console.log(`[影子报告] 目录=${args.dir}，最近 ${args.days} 天，文件 ${files.length} 个，事件 ${report.total} 条`);
  if (report.malformed > 0) console.log(`[影子报告] 跳过无法解析的行：${report.malformed}`);
  console.log(`[影子报告] L0 强制=${report.l0.forced}；语义高置信=${report.semantic.confident}（${(report.semantic.confidentRate * 100).toFixed(1)}%）`);
  console.log(`[影子报告] 语义标签分布：${formatDistribution(report.semantic.label)}`);
  console.log(`[影子报告] 语义不可用=${report.semantic.unavailable}；L0/L1 重叠=${report.divergences.l0L1Overlap}（占高置信 ${(report.divergences.l0L1OverlapRate * 100).toFixed(1)}%）`);
  console.log(`[影子报告] L2 需要检索=${report.l2.need}；最终需要检索=${report.l2.finalNeedKb}`);
  console.log(`[影子报告] 延迟 p50=${report.latencyMs.p50}ms，p95=${report.latencyMs.p95}ms，max=${report.latencyMs.max}ms`);
  console.log(`[影子报告] 模型 digest：${formatDistribution(report.env.modelDigest)}`);
  console.log(`[影子报告] 种子指纹：${formatDistribution(report.env.seedFingerprint)}`);
}

function formatDistribution(distribution) {
  const entries = Object.entries(distribution);
  if (entries.length === 0) return '（无）';
  return entries.map(([key, count]) => `${key || '空'}=${count}`).join('，');
}

main();
