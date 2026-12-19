export const THINKING_TIERS = ['minimal', 'low', 'medium', 'high', 'xhigh'] as const;

export type ThinkingTier = (typeof THINKING_TIERS)[number];

export const DEFAULT_THINKING_TIER: ThinkingTier = 'medium';

/**
 * Model prefix -> supported thinking tiers (ordered ascending).
 * Sorted by prefix length descending during lookup so more specific prefixes match first.
 */
export const MODEL_THINKING_SUPPORT: Readonly<Record<string, readonly ThinkingTier[]>> = {
  'gemini-helium': ['minimal', 'low', 'medium', 'high', 'xhigh'],
  'gemini-3.8-flash': ['low', 'medium', 'high'],
  'gemini-4-hydrogen': ['low', 'medium', 'high'],
};

export interface ThinkingClampResult {
  /** Normalized model ID used for lookup (lowercased, trimmed, `models/` stripped). */
  normalizedModel: string;
  /** Normalized desired tier (trimmed & lowercased). */
  desiredTier: string;
  /** Effective tier after clamping (or original desired tier for unknown models). */
  effectiveTier: string;
  /** Whether the model matched a known prefix in MODEL_THINKING_SUPPORT. */
  knownModel: boolean;
  /** Matched prefix if knownModel is true. */
  matchedPrefix: string | null;
  /** Whether clamping changed the tier from desiredTier to effectiveTier. */
  clamped: boolean;
  /** Single-line UI explanation when clamped. */
  reason: string;
  /** Single-line warning when model is unknown or tier input is custom/unrecognized. */
  warning: string;
}

export function normalizeThinkingTier(raw: string): string {
  return String(raw ?? '').trim().toLowerCase();
}

export function isKnownThinkingTier(tier: string): tier is ThinkingTier {
  return (THINKING_TIERS as readonly string[]).includes(tier);
}

export function lookupModelThinkingSupport(rawModelId: string): {
  normalizedModel: string;
  matchedPrefix: string | null;
  supported: readonly ThinkingTier[] | null;
} {
  const normalizedModel = String(rawModelId ?? '')
    .trim()
    .replace(/^models\//i, '')
    .toLowerCase();

  if (!normalizedModel) {
    return { normalizedModel, matchedPrefix: null, supported: null };
  }

  const prefixes = Object.keys(MODEL_THINKING_SUPPORT).sort((a, b) => b.length - a.length);
  for (const prefix of prefixes) {
    if (normalizedModel === prefix || normalizedModel.startsWith(prefix)) {
      return {
        normalizedModel,
        matchedPrefix: prefix,
        supported: MODEL_THINKING_SUPPORT[prefix],
      };
    }
  }

  return { normalizedModel, matchedPrefix: null, supported: null };
}

/**
 * Clamp a desired thinking tier to the nearest supported tier for a given model.
 * - Preserves `desiredTier` separately so switching back to a higher-capability model can restore it.
 * - Tie-breaking: when two supported tiers have equal distance, prefers downgrade (lower index).
 * - Unknown models: keep normalized desiredTier unblocked and emit a warning message.
 */
export function clampThinkingTier(
  rawModelId: string,
  rawDesiredTier: string
): ThinkingClampResult {
  const desiredTier = normalizeThinkingTier(rawDesiredTier) || DEFAULT_THINKING_TIER;
  const { normalizedModel, matchedPrefix, supported } = lookupModelThinkingSupport(rawModelId);

  if (!supported || !matchedPrefix) {
    return {
      normalizedModel,
      desiredTier,
      effectiveTier: desiredTier,
      knownModel: false,
      matchedPrefix: null,
      clamped: false,
      reason: '',
      warning: '未收錄此模型檔位表，將以伺服器驗證為準',
    };
  }

  // Exact match inside supported list
  if ((supported as readonly string[]).includes(desiredTier)) {
    return {
      normalizedModel,
      desiredTier,
      effectiveTier: desiredTier,
      knownModel: true,
      matchedPrefix,
      clamped: false,
      reason: '',
      warning: '',
    };
  }

  const desiredIdx = (THINKING_TIERS as readonly string[]).indexOf(desiredTier);
  if (desiredIdx < 0) {
    // Unrecognized tier string for a known model: keep unblocked with warning
    return {
      normalizedModel,
      desiredTier,
      effectiveTier: desiredTier,
      knownModel: true,
      matchedPrefix,
      clamped: false,
      reason: '',
      warning: `「${desiredTier}」非標準檔位（${THINKING_TIERS.join(' / ')}），將以伺服器驗證為準`,
    };
  }

  // Find nearest supported tier by ordered index (0..4); tie favors lower index (downgrade).
  let bestTier: ThinkingTier = supported[0];
  let bestIdx = THINKING_TIERS.indexOf(bestTier);
  let bestDist = Math.abs(bestIdx - desiredIdx);

  for (let i = 1; i < supported.length; i++) {
    const candidate = supported[i];
    const candIdx = THINKING_TIERS.indexOf(candidate);
    const dist = Math.abs(candIdx - desiredIdx);
    if (dist < bestDist || (dist === bestDist && candIdx < bestIdx)) {
      bestTier = candidate;
      bestIdx = candIdx;
      bestDist = dist;
    }
  }

  return {
    normalizedModel,
    desiredTier,
    effectiveTier: bestTier,
    knownModel: true,
    matchedPrefix,
    clamped: bestTier !== desiredTier,
    reason: `${matchedPrefix} 不支援 ${desiredTier}，已自動調整為 ${bestTier}`,
    warning: '',
  };
}
