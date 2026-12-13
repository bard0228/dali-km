export const DEFAULT_GEMINI_MODEL = 'gemini-3.8-flash';

export function normalizeGeminiModelId(raw: string): string {
  return String(raw ?? '')
    .trim()
    .replace(/^models\//i, '');
}

export function validateGeminiModelId(
  raw: string
): { ok: true; modelId: string } | { ok: false; error: string } {
  const modelId = normalizeGeminiModelId(raw);
  if (!modelId) {
    return { ok: false, error: '請輸入 GEMINI 模型 ID（不可留空）。' };
  }
  if (/\s/.test(modelId)) {
    return { ok: false, error: 'GEMINI 模型 ID 不可包含空白字元。' };
  }
  if (!/^[a-zA-Z0-9._-]+$/.test(modelId)) {
    return {
      ok: false,
      error: 'GEMINI 模型 ID 僅允許英數字、點（.）、底線（_）與連字號（-）。',
    };
  }
  return { ok: true, modelId };
}

export type AiProvider = 'gemini' | 'openrouter';

export interface ByokSettings {
  openrouterApiKey: string;
  geminiApiKey: string;
  aiProvider: AiProvider;
  geminiModel: string;
  defaultDetailLevel: 'detailed' | 'concise';
  githubPat: string;
  githubOwner: string;
  githubRepo: string;
  githubBranch: string;
}

const STORAGE_KEY = 'kb_pwa_byok_settings_v1';

export const DEFAULT_SETTINGS: ByokSettings = {
  openrouterApiKey: '',
  geminiApiKey: '',
  aiProvider: 'gemini',
  geminiModel: DEFAULT_GEMINI_MODEL,
  defaultDetailLevel: 'detailed',
  githubPat: '',
  githubOwner: '',
  githubRepo: 'dali-km-vault',
  githubBranch: 'main',
};

export function loadSettings(): ByokSettings {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return { ...DEFAULT_SETTINGS };
    const parsed = JSON.parse(raw) as Partial<ByokSettings>;
    const normalizedModel = normalizeGeminiModelId(String(parsed.geminiModel ?? ''));
    return {
      openrouterApiKey: String(parsed.openrouterApiKey ?? '').trim(),
      geminiApiKey: String(parsed.geminiApiKey ?? '').trim(),
      aiProvider: parsed.aiProvider === 'openrouter' ? 'openrouter' : 'gemini',
      geminiModel: normalizedModel || DEFAULT_GEMINI_MODEL,
      defaultDetailLevel: parsed.defaultDetailLevel === 'concise' ? 'concise' : 'detailed',
      githubPat: String(parsed.githubPat ?? '').trim(),
      githubOwner: String(parsed.githubOwner ?? '').trim(),
      githubRepo: String(parsed.githubRepo || 'dali-km-vault').trim(),
      githubBranch: String(parsed.githubBranch || 'main').trim(),
    };
  } catch {
    return { ...DEFAULT_SETTINGS };
  }
}

export function saveSettings(settings: ByokSettings): void {
  const normalizedModel = normalizeGeminiModelId(settings.geminiModel);
  const clean: ByokSettings = {
    ...settings,
    openrouterApiKey: settings.openrouterApiKey.trim(),
    geminiApiKey: settings.geminiApiKey.trim(),
    geminiModel: normalizedModel || DEFAULT_GEMINI_MODEL,
    githubPat: settings.githubPat.trim(),
    githubOwner: settings.githubOwner.trim(),
    githubRepo: (settings.githubRepo || 'dali-km-vault').trim(),
    githubBranch: (settings.githubBranch || 'main').trim(),
  };
  localStorage.setItem(STORAGE_KEY, JSON.stringify(clean));
  try {
    const bridge = (window as unknown as { DaliNativeBridge?: { syncSettings?: (s: string) => void } })
      .DaliNativeBridge;
    bridge?.syncSettings?.(JSON.stringify(clean));
  } catch {
    // ignore when running in regular browser
  }
}

export function clearSettings(): void {
  localStorage.removeItem(STORAGE_KEY);
}

export function isGithubConfigured(s: ByokSettings): boolean {
  return Boolean(s.githubPat.trim() && s.githubOwner.trim() && s.githubRepo.trim());
}

/** Format current time in Asia/Taipei (UTC+8) ISO 8601 */
export function nowTaipeiIso(): string {
  const now = new Date();
  const fmt = new Intl.DateTimeFormat('sv-SE', {
    timeZone: 'Asia/Taipei',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
  });
  const parts = fmt.format(now).replace(' ', 'T');
  return `${parts}+08:00`;
}

export function nowTaipeiStamp(): string {
  return nowTaipeiIso()
    .slice(0, 19)
    .replace(/[-:T]/g, '');
}
