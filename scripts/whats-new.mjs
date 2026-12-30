#!/usr/bin/env node
/**
 * Собирает понятные заметки для релиза «Что нового» прямо из сообщений коммитов
 * между прошлым тегом android-v* и HEAD — без ручного редактирования JSON.
 */
import { execFileSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';
import process from 'node:process';

const run = process.argv[2] || '0';
const out = process.argv[3] || '';

const NOISE =
  /(^Merge |^Revert |тест(ы|ов|а)?\b|TourTest|tablet\.py|InkViewTest|FloodFillTest|harness|gitleaks|HANDOFF|Что нового:|workflow|prettier|eslint|openapi|api-client|clippy|rustfmt|\bCI\b)/i;

function git(args) {
  return execFileSync('git', args, { encoding: 'utf8' }).trim();
}

function prevTag() {
  try {
    const tags = git(['tag', '--list', 'android-v*', '--sort=-version:refname'])
      .split('\n')
      .filter(Boolean);
    return tags[0] || '';
  } catch {
    return '';
  }
}

const from = prevTag();
const range = from ? `${from}..HEAD` : '-n 20';
const raw = from ? git(['log', '--format=%s', range]) : git(['log', '--format=%s', '-n', '20']);

const items = [];
const seen = new Set();
for (const line of raw.split('\n')) {
  const clean = line.replace(/\s+\(#\d+\)$/, '').trim();
  if (!clean || NOISE.test(clean) || seen.has(clean)) continue;
  seen.add(clean);
  items.push(`- ${clean}`);
}

const body = [
  items.length
    ? '### Что изменилось\n' + items.join('\n')
    : '### Что изменилось\n- Внутренние правки и исправления.',
  '',
  `Скачайте \`qubite-0.2.${run}-arm64-v8a.apk\` на планшет или телефон и откройте. Android спросит разрешение на установку из браузера: это нужно один раз. Дальше приложение обновляется само.`,
  '',
  'Файл с «full» на конце ещё и читает уведомления планшета. Из браузера его не даёт поставить Play Защита, поэтому его ставит само приложение: Настройки → Телефон (или Планшет) → Чужие уведомления во «Входящие».',
].join('\n');

if (out) writeFileSync(out, body + '\n', 'utf8');
else process.stdout.write(body + '\n');
