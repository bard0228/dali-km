import assert from 'node:assert/strict';
import test from 'node:test';
import fs from 'node:fs';
import path from 'node:path';

const root = path.resolve(import.meta.dirname, '..');

test('geminiThinking module exports THINKING_TIERS and clamp behavior', async () => {
  const mod = await import('../src/lib/geminiThinking.ts');

  assert.deepEqual(mod.THINKING_TIERS, ['minimal', 'low', 'medium', 'high', 'xhigh']);

  // 1. helium + minimal -> minimal
  const r1 = mod.clampThinkingTier('gemini-helium', 'minimal');
  assert.equal(r1.effectiveTier, 'minimal');
  assert.equal(r1.clamped, false);
  assert.equal(r1.knownModel, true);

  // 2. 3.8-flash + minimal -> low (auto-upgrade)
  const r2 = mod.clampThinkingTier('gemini-3.8-flash', 'minimal');
  assert.equal(r2.effectiveTier, 'low');
  assert.equal(r2.clamped, true);
  assert.equal(r2.knownModel, true);
  assert.match(r2.reason, /gemini-3\.8-flash.*minimal.*low/i);

  // 3. 3.8-flash + xhigh -> high (auto-downgrade)
  const r3 = mod.clampThinkingTier('gemini-3.8-flash', 'xhigh');
  assert.equal(r3.effectiveTier, 'high');
  assert.equal(r3.clamped, true);
  assert.equal(r3.knownModel, true);
  assert.match(r3.reason, /gemini-3\.8-flash.*xhigh.*high/i);

  // 4. custom prefix / whitespace / uppercase hits support table
  const r4 = mod.clampThinkingTier('  GEMINI-3.8-FLASH  ', 'minimal');
  assert.equal(r4.effectiveTier, 'low');
  assert.equal(r4.clamped, true);
  assert.equal(r4.knownModel, true);
  assert.equal(r4.matchedPrefix, 'gemini-3.8-flash');

  // 4b. models/ prefix + suffix variant
  const r4b = mod.clampThinkingTier('  models/GEMINI-3.8-FLASH-preview  ', 'xhigh');
  assert.equal(r4b.effectiveTier, 'high');
  assert.equal(r4b.clamped, true);
  assert.equal(r4b.matchedPrefix, 'gemini-3.8-flash');

  // 5. gemini-4-hydrogen supports low/medium/high
  const r5 = mod.clampThinkingTier('gemini-4-hydrogen', 'xhigh');
  assert.equal(r5.effectiveTier, 'high');
  assert.equal(r5.clamped, true);

  // 6. unknown model fallback keeps original normalized tier and warns
  const r6 = mod.clampThinkingTier('gemini-99-experimental', 'xhigh');
  assert.equal(r6.effectiveTier, 'xhigh');
  assert.equal(r6.clamped, false);
  assert.equal(r6.knownModel, false);
  assert.match(r6.warning, /未收錄此模型檔位表/);

  // 7. normalizeThinkingTier trims & lowercases
  assert.equal(mod.normalizeThinkingTier('  HIGH '), 'high');
  assert.equal(mod.normalizeThinkingTier('  MiNiMaL'), 'minimal');
});

test('MainActivity.kt implements WebChromeClient.onShowFileChooser for file inputs', () => {
  const kt = fs.readFileSync(
    path.join(root, 'android/app/src/main/java/tw/dali/km/MainActivity.kt'),
    'utf8'
  );
  assert.match(kt, /override\s+fun\s+onShowFileChooser\s*\(/);
  assert.match(kt, /onReceiveValue/);
  assert.match(kt, /EXTRA_ALLOW_MULTIPLE/);
});

test('MainActivity.kt and EdgeHarvesterService.kt support background note deletion', () => {
  const mainKt = fs.readFileSync(
    path.join(root, 'android/app/src/main/java/tw/dali/km/MainActivity.kt'),
    'utf8'
  );
  const svcKt = fs.readFileSync(
    path.join(root, 'android/app/src/main/java/tw/dali/km/EdgeHarvesterService.kt'),
    'utf8'
  );
  assert.match(mainKt, /fun\s+deleteNoteInBackground\s*\(/);
  assert.match(svcKt, /ACTION_DELETE_NOTE/);
});

test('KnowledgeBrowser.tsx closes delete dialog immediately before background deletion completes', () => {
  const kb = fs.readFileSync(
    path.join(root, 'src/components/KnowledgeBrowser.tsx'),
    'utf8'
  );
  const fnStart = kb.indexOf('const handleConfirmDelete');
  assert.ok(fnStart >= 0, 'handleConfirmDelete not found');
  const fnBody = kb.slice(fnStart, fnStart + 1600);
  const closeIdx = fnBody.indexOf('setDeleteTarget(null)');
  const awaitDeleteIdx = fnBody.indexOf('await deleteVaultNoteAndAssets');
  assert.ok(closeIdx >= 0, 'setDeleteTarget(null) not found');
  if (awaitDeleteIdx >= 0) {
    assert.ok(closeIdx < awaitDeleteIdx, 'setDeleteTarget(null) must run before awaiting deleteVaultNoteAndAssets');
  }
});
