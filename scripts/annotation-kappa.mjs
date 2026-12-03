#!/usr/bin/env node
// 双人标注一致性：读取两份 JSONL（每行 {"id":"q-001","label":"kb_read"}），
// 输出 Cohen's κ 与分歧清单；κ 低于阈值时以非零码退出，避免把不可信标签放进校准集。
import { readFileSync } from 'node:fs';

const LABELS = ['kb_read', 'kb_admin', 'other'];

function parseArgs(argv) {
  const args = { minKappa: 0.8 };
  for (let i = 0; i < argv.length; i += 2) {
    const key = argv[i];
    const value = argv[i + 1];
    if (!key?.startsWith('--') || value === undefined) {
      fail(`参数格式错误：${key ?? ''} ${value ?? ''}`);
    }
    if (key === '--a') args.a = value;
    else if (key === '--b') args.b = value;
    else if (key === '--min-kappa') args.minKappa = Number(value);
    else if (key === '--json') args.json = value === 'true';
    else fail(`未知参数：${key}`);
  }
  if (!args.a || !args.b) fail('用法：annotation-kappa.mjs --a a.jsonl --b b.jsonl [--min-kappa 0.80]');
  if (!Number.isFinite(args.minKappa) || args.minKappa < 0 || args.minKappa > 1) {
    fail('--min-kappa 必须位于 [0,1]');
  }
  return args;
}

function fail(message) {
  console.error(`[标注一致性] ${message}`);
  process.exit(2);
}

function load(file) {
  const map = new Map();
  const lines = readFileSync(file, 'utf8').split(/\r?\n/);
  lines.forEach((line, index) => {
    if (!line.trim()) return;
    let row;
    try {
      row = JSON.parse(line);
    } catch (error) {
      fail(`${file}:${index + 1} 不是合法 JSON：${error.message}`);
    }
    const id = String(row.id ?? '').trim();
    const label = String(row.label ?? '').trim();
    if (!id) fail(`${file}:${index + 1} 缺少 id`);
    if (!LABELS.includes(label)) fail(`${file}:${index + 1} 标签非法：${label}`);
    if (map.has(id)) fail(`${file}:${index + 1} id 重复：${id}`);
    map.set(id, label);
  });
  return map;
}

function kappa(pairs) {
  const total = pairs.length;
  if (total === 0) return { value: 0, po: 0, pe: 0, total };
  let agree = 0;
  const countsA = Object.fromEntries(LABELS.map((label) => [label, 0]));
  const countsB = Object.fromEntries(LABELS.map((label) => [label, 0]));
  for (const [a, b] of pairs) {
    if (a === b) agree += 1;
    countsA[a] += 1;
    countsB[b] += 1;
  }
  const po = agree / total;
  const pe = LABELS.reduce((sum, label) => sum + (countsA[label] / total) * (countsB[label] / total), 0);
  const value = pe === 1 ? 1 : (po - pe) / (1 - pe);
  return { value, po, pe, total };
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  const a = load(args.a);
  const b = load(args.b);
  const ids = [...new Set([...a.keys(), ...b.keys()])].sort();
  const missing = ids.filter((id) => !a.has(id) || !b.has(id));
  if (missing.length > 0) {
    fail(`两份标注样本不一致：${missing.slice(0, 10).join(', ')}${missing.length > 10 ? ' …' : ''}`);
  }
  const pairs = ids.map((id) => [a.get(id), b.get(id)]);
  const stats = kappa(pairs);
  const disagreements = ids
    .map((id) => ({ id, a: a.get(id), b: b.get(id) }))
    .filter((row) => row.a !== row.b);

  if (args.json) {
    console.log(
      JSON.stringify(
        {
          total: stats.total,
          agreement: Number(stats.po.toFixed(4)),
          expected_agreement: Number(stats.pe.toFixed(4)),
          kappa: Number(stats.value.toFixed(4)),
          min_kappa: args.minKappa,
          pass: stats.value >= args.minKappa,
          disagreements,
        },
        null,
        2,
      ),
    );
  } else {
    console.log(`[标注一致性] 样本=${stats.total}，一致率=${stats.po.toFixed(3)}，κ=${stats.value.toFixed(4)}`);
    console.log(`[标注一致性] 门槛 κ≥${args.minKappa}，结论=${stats.value >= args.minKappa ? '通过' : '不通过'}`);
    if (disagreements.length > 0) {
      console.log(`[标注一致性] 分歧 ${disagreements.length} 条：`);
      for (const row of disagreements) {
        console.log(`  - ${row.id}: ${row.a} vs ${row.b}`);
      }
    }
  }
  if (stats.value < args.minKappa) process.exit(1);
}

main();
