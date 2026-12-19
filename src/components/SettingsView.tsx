import React, { useMemo, useState } from 'react';
import {
  clampThinkingTier,
  DEFAULT_THINKING_TIER,
  normalizeThinkingTier,
  THINKING_TIERS,
} from '../lib/geminiThinking';
import { testGeminiConnection } from '../lib/geminiWebApi';
import { testVaultConnection } from '../lib/githubApi';
import { isNativeApkEnv } from '../lib/nativeBridge';
import {
  clearSettings,
  DEFAULT_GEMINI_MODEL,
  DEFAULT_SETTINGS,
  saveSettings,
  validateGeminiModelId,
  type ByokSettings,
} from '../lib/storage';

interface SettingsViewProps {
  settings: ByokSettings;
  onChange: (next: ByokSettings) => void;
}

export const SettingsView: React.FC<SettingsViewProps> = ({ settings, onChange }) => {
  const [draft, setDraft] = useState<ByokSettings>(settings);
  const [tierInput, setTierInput] = useState<string>(
    settings.geminiThinkingLevel || settings.geminiDesiredThinkingLevel || DEFAULT_THINKING_TIER
  );
  const [testing, setTesting] = useState(false);
  const [testingGemini, setTestingGemini] = useState(false);
  const [geminiFeedback, setGeminiFeedback] = useState<{ ok: boolean; text: string } | null>(null);
  const [feedback, setFeedback] = useState<{ ok: boolean; text: string } | null>(null);
  const isNative = isNativeApkEnv();

  const desiredTier =
    normalizeThinkingTier(draft.geminiDesiredThinkingLevel || draft.geminiThinkingLevel) ||
    DEFAULT_THINKING_TIER;

  const clampInfo = useMemo(
    () => clampThinkingTier(draft.geminiModel, desiredTier),
    [draft.geminiModel, desiredTier]
  );

  const applyClamp = (nextModel: string, nextDesiredTier: string) => {
    const cleanDesired = normalizeThinkingTier(nextDesiredTier) || DEFAULT_THINKING_TIER;
    const res = clampThinkingTier(nextModel, cleanDesired);
    setTierInput(res.effectiveTier);
    setDraft((prev) => ({
      ...prev,
      geminiModel: nextModel,
      geminiDesiredThinkingLevel: res.desiredTier,
      geminiThinkingLevel: res.effectiveTier,
    }));
    return res;
  };

  const handleSave = (e: React.FormEvent) => {
    e.preventDefault();
    const modelCheck = validateGeminiModelId(draft.geminiModel);
    if (!modelCheck.ok) {
      setFeedback({ ok: false, text: modelCheck.error });
      return;
    }

    const res = clampThinkingTier(modelCheck.modelId, desiredTier);
    const nextDraft: ByokSettings = {
      ...draft,
      geminiModel: modelCheck.modelId,
      geminiDesiredThinkingLevel: res.desiredTier,
      geminiThinkingLevel: res.effectiveTier,
    };
    setDraft(nextDraft);
    setTierInput(res.effectiveTier);
    saveSettings(nextDraft);
    onChange(nextDraft);
    setFeedback({
      ok: true,
      text: isNative
        ? '已儲存至本機並同步給 Android 原生擷取引擎。'
        : '已儲存至本機瀏覽器 localStorage（不會上傳至任何伺服器）。',
    });
  };

  const handleTest = async () => {
    setTesting(true);
    setFeedback(null);
    try {
      const res = await testVaultConnection(draft);
      setFeedback({ ok: res.ok, text: res.message });
    } catch (err) {
      setFeedback({
        ok: false,
        text: err instanceof Error ? err.message : '連線測試失敗',
      });
    } finally {
      setTesting(false);
    }
  };

  const handleTestGemini = async () => {
    setTestingGemini(true);
    setGeminiFeedback(null);
    try {
      const clamp = applyClamp(draft.geminiModel, desiredTier);
      const res = await testGeminiConnection(
        draft.geminiApiKey,
        draft.geminiModel,
        clamp.effectiveTier
      );
      if (res.modelId && res.modelId !== draft.geminiModel) {
        setDraft((prev) => ({ ...prev, geminiModel: res.modelId }));
      }
      setGeminiFeedback({ ok: res.ok, text: res.message });
    } catch (err) {
      setGeminiFeedback({
        ok: false,
        text: err instanceof Error ? err.message : 'Gemini 連線測試失敗',
      });
    } finally {
      setTestingGemini(false);
    }
  };

  const handleClear = () => {
    clearSettings();
    const empty: ByokSettings = { ...DEFAULT_SETTINGS };
    setDraft(empty);
    setTierInput(empty.geminiThinkingLevel);
    onChange(empty);
    setGeminiFeedback(null);
    setFeedback({ ok: true, text: '已清除本機憑證。' });
  };

  return (
    <section className="space-y-4">
      <form onSubmit={handleSave} className="space-y-3.5">
        <div>
          <label className="block text-[11px] tracking-[0.14em] text-[#9A9E9C] uppercase mb-1.5">
            GITHUB OWNER（帳號名稱）
          </label>
          <input
            type="text"
            value={draft.githubOwner}
            onChange={(e) => setDraft({ ...draft, githubOwner: e.target.value })}
            placeholder="例如：bard0228"
            className="dj-input"
          />
        </div>

        <div className="grid grid-cols-2 gap-2">
          <div>
            <label className="block text-[11px] tracking-[0.14em] text-[#9A9E9C] uppercase mb-1.5">
              VAULT REPO
            </label>
            <input
              type="text"
              value={draft.githubRepo}
              onChange={(e) => setDraft({ ...draft, githubRepo: e.target.value })}
              placeholder="dali-km-vault"
              className="dj-input"
            />
          </div>
          <div>
            <label className="block text-[11px] tracking-[0.14em] text-[#9A9E9C] uppercase mb-1.5">
              BRANCH
            </label>
            <input
              type="text"
              value={draft.githubBranch}
              onChange={(e) => setDraft({ ...draft, githubBranch: e.target.value })}
              placeholder="main"
              className="dj-input"
            />
          </div>
        </div>

        <div>
          <label className="block text-[11px] tracking-[0.14em] text-[#9A9E9C] uppercase mb-1.5">
            GITHUB PAT（需 repo + workflow 權限）
          </label>
          <input
            type="password"
            value={draft.githubPat}
            onChange={(e) => setDraft({ ...draft, githubPat: e.target.value })}
            placeholder="ghp_... 或 github_pat_..."
            className="dj-input"
          />
        </div>

        <div>
          <label className="block text-[11px] tracking-[0.14em] text-[#9A9E9C] uppercase mb-1.5">
            預設分析引擎
          </label>
          <div className="grid grid-cols-2 gap-2">
            <button
              type="button"
              onClick={() => setDraft({ ...draft, aiProvider: 'gemini' })}
              className={`py-2 px-3 border text-xs transition-colors ${
                draft.aiProvider === 'gemini'
                  ? 'border-[#6FA88B] bg-[#6FA88B]/15 text-[#F4F4F0]'
                  : 'border-[#252A2C] bg-[#0B0D0F] text-[#9A9E9C]'
              }`}
            >
              Gemini API（推薦）
            </button>
            <button
              type="button"
              onClick={() => setDraft({ ...draft, aiProvider: 'openrouter' })}
              className={`py-2 px-3 border text-xs transition-colors ${
                draft.aiProvider === 'openrouter'
                  ? 'border-[#6FA88B] bg-[#6FA88B]/15 text-[#F4F4F0]'
                  : 'border-[#252A2C] bg-[#0B0D0F] text-[#9A9E9C]'
              }`}
            >
              OpenRouter (openrouter/free)
            </button>
          </div>
        </div>

        <div>
          <label className="block text-[11px] tracking-[0.14em] text-[#9A9E9C] uppercase mb-1.5">
            GEMINI API KEY
          </label>
          <input
            type="password"
            value={draft.geminiApiKey}
            onChange={(e) => setDraft({ ...draft, geminiApiKey: e.target.value })}
            placeholder="AIzaSy...（至 aistudio.google.com/apikey 免費取得）"
            className="dj-input"
          />
        </div>

        <div>
          <label className="block text-[11px] tracking-[0.14em] text-[#9A9E9C] uppercase mb-1.5">
            GEMINI 模型 ID
          </label>
          <input
            type="text"
            value={draft.geminiModel}
            onChange={(e) => setDraft({ ...draft, geminiModel: e.target.value })}
            onBlur={() => applyClamp(draft.geminiModel, desiredTier)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') {
                e.preventDefault();
                applyClamp(draft.geminiModel, desiredTier);
              }
            }}
            placeholder={`例如：${DEFAULT_GEMINI_MODEL}`}
            autoCapitalize="none"
            autoCorrect="off"
            spellCheck={false}
            className="dj-input text-xs"
          />

          <div className="mt-3">
            <div className="flex items-center justify-between gap-2 mb-1.5">
              <label className="block text-[11px] tracking-[0.14em] text-[#9A9E9C] uppercase">
                GEMINI 思考程度 (thinkingLevel)
              </label>
              {clampInfo.clamped && (
                <button
                  type="button"
                  data-testid="thinking-restore-btn"
                  onClick={() => applyClamp(draft.geminiModel, clampInfo.desiredTier)}
                  className="text-[11px] text-[#6FA88B] underline underline-offset-2 shrink-0"
                >
                  期望：{clampInfo.desiredTier}（重新套用）
                </button>
              )}
            </div>
            <input
              type="text"
              data-testid="thinking-tier-input"
              value={tierInput}
              onChange={(e) => setTierInput(e.target.value)}
              onBlur={() => applyClamp(draft.geminiModel, tierInput)}
              onKeyDown={(e) => {
                if (e.key === 'Enter') {
                  e.preventDefault();
                  applyClamp(draft.geminiModel, tierInput);
                }
              }}
              placeholder="minimal / low / medium / high / xhigh"
              autoCapitalize="none"
              autoCorrect="off"
              spellCheck={false}
              className="dj-input text-xs"
            />
            <div className="grid grid-cols-5 gap-1.5 mt-2">
              {THINKING_TIERS.map((tier) => {
                const isActive = clampInfo.effectiveTier === tier;
                const isDesired = clampInfo.desiredTier === tier && clampInfo.clamped;
                return (
                  <button
                    key={tier}
                    type="button"
                    onClick={() => applyClamp(draft.geminiModel, tier)}
                    className={`py-1.5 px-1 border text-[11px] transition-colors ${
                      isActive
                        ? 'border-[#6FA88B] bg-[#6FA88B]/15 text-[#F4F4F0]'
                        : isDesired
                        ? 'border-[#C9A96E]/60 bg-[#C9A96E]/10 text-[#C9A96E]'
                        : 'border-[#252A2C] bg-[#0B0D0F] text-[#9A9E9C]'
                    }`}
                  >
                    {tier}
                  </button>
                );
              })}
            </div>
            {(clampInfo.reason || clampInfo.warning) && (
              <div
                data-testid="thinking-tier-hint"
                className="text-[11px] mt-1.5 text-[#C9A96E] truncate"
                title={clampInfo.reason || clampInfo.warning}
              >
                {clampInfo.reason || clampInfo.warning}
              </div>
            )}
          </div>

          <button
            type="button"
            onClick={handleTestGemini}
            disabled={testingGemini}
            className="dj-btn w-full mt-2.5 text-xs"
          >
            {testingGemini ? 'Gemini 連線測試中...' : '測試 Gemini 連線'}
          </button>
          {geminiFeedback && (
            <div
              data-testid="gemini-probe-feedback"
              className={`dj-card p-3 mt-2 text-xs ${
                geminiFeedback.ok
                  ? 'border-l-2 border-l-[#6FA88B]'
                  : 'border-l-2 border-l-[#D47A7A]'
              }`}
            >
              {geminiFeedback.text}
            </div>
          )}
        </div>

        <div>
          <label className="block text-[11px] tracking-[0.14em] text-[#9A9E9C] uppercase mb-1.5">
            OPENROUTER API KEY（固定使用 openrouter/free）
          </label>
          <input
            type="password"
            value={draft.openrouterApiKey}
            onChange={(e) => setDraft({ ...draft, openrouterApiKey: e.target.value })}
            placeholder="sk-or-v1-..."
            className="dj-input"
          />
        </div>

        <div>
          <label className="block text-[11px] tracking-[0.14em] text-[#9A9E9C] uppercase mb-1.5">
            預設重點整理詳細程度
          </label>
          <div className="grid grid-cols-2 gap-2">
            {(['detailed', 'concise'] as const).map((lvl) => (
              <button
                key={lvl}
                type="button"
                onClick={() => setDraft({ ...draft, defaultDetailLevel: lvl })}
                className={`py-2 px-3 border text-xs transition-colors ${
                  draft.defaultDetailLevel === lvl
                    ? 'border-[#6FA88B] bg-[#6FA88B]/15 text-[#F4F4F0]'
                    : 'border-[#252A2C] bg-[#0B0D0F] text-[#9A9E9C]'
                }`}
              >
                {lvl === 'detailed' ? '詳細模式 (10~20條)' : '精簡模式 (5~8條)'}
              </button>
            ))}
          </div>
        </div>

        {feedback && (
          <div
            className={`dj-card p-3 text-xs ${
              feedback.ok ? 'border-l-2 border-l-[#6FA88B]' : 'border-l-2 border-l-[#D47A7A]'
            }`}
          >
            {feedback.text}
          </div>
        )}

        <div className="grid grid-cols-2 gap-2 pt-1">
          <button
            type="button"
            onClick={handleTest}
            disabled={testing}
            className="dj-btn text-xs"
          >
            {testing ? '測試中...' : '測試倉庫連線'}
          </button>
          <button type="submit" className="dj-btn dj-btn-primary text-xs">
            儲存設定
          </button>
        </div>

        <button
          type="button"
          onClick={handleClear}
          className="dj-btn w-full text-xs text-[#9A9E9C]"
        >
          清除本機憑證
        </button>
      </form>
    </section>
  );
};
