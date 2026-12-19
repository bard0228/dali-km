export interface DaliNativeBridgeApi {
  isNativeApp?: () => boolean;
  getAppVersion?: () => string;
  syncSettings?: (settingsJson: string) => void;
  consumeSharedPayload?: () => string;
  processUrlInEdgeHarvester?: (payloadJson: string) => void;
  cancelEdgeHarvester?: () => void;
  readClipboardText?: () => string;
  openExternalUrl?: (url: string) => void;
  saveMarkdownFile?: (filename: string, content: string) => boolean;
  deleteNoteInBackground?: (payloadJson: string) => void;
}

export interface NativeProgressEvent {
  stage:
    | 'fetching'
    | 'downloading'
    | 'gemini'
    | 'keyframes'
    | 'uploading'
    | 'done'
    | 'cancelled'
    | 'error';
  message: string;
  noteId?: string;
  url?: string;
}

declare global {
  interface Window {
    DaliNativeBridge?: DaliNativeBridgeApi;
    onDaliNativeProgress?: (ev: NativeProgressEvent) => void;
    onDaliNativeShared?: (payload: { url?: string; text?: string }) => void;
    onDaliNativeDeleteResult?: (res: { noteId: string; ok: boolean; message?: string }) => void;
    handleDaliNativeBack?: () => boolean;
  }
}

export function isNativeApkEnv(): boolean {
  try {
    return Boolean(window.DaliNativeBridge && window.DaliNativeBridge.isNativeApp?.());
  } catch {
    return false;
  }
}

export const REQUIRED_NATIVE_APK_VERSION = '2.0.19';

export function getInstalledApkVersion(): string | null {
  try {
    if (!isNativeApkEnv()) return null;
    return window.DaliNativeBridge?.getAppVersion?.()?.trim() || null;
  } catch {
    return null;
  }
}

export function isApkVersionOutdated(
  installed: string | null,
  required = REQUIRED_NATIVE_APK_VERSION
): boolean {
  if (!installed) return false;
  const a = installed.split('.').map((n) => parseInt(n, 10) || 0);
  const b = required.split('.').map((n) => parseInt(n, 10) || 0);
  const len = Math.max(a.length, b.length);
  for (let i = 0; i < len; i++) {
    const va = a[i] || 0;
    const vb = b[i] || 0;
    if (va < vb) return true;
    if (va > vb) return false;
  }
  return false;
}

export function openExternalUrl(url: string): void {
  const target = (url || '').trim();
  if (!target) return;
  try {
    if (isNativeApkEnv() && window.DaliNativeBridge?.openExternalUrl) {
      window.DaliNativeBridge.openExternalUrl(target);
      return;
    }
  } catch {
    // fallback to browser window.open
  }
  window.open(target, '_blank', 'noopener,noreferrer');
}
