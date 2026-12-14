export interface DaliNativeBridgeApi {
  isNativeApp?: () => boolean;
  getAppVersion?: () => string;
  syncSettings?: (settingsJson: string) => void;
  consumeSharedPayload?: () => string;
  processUrlInEdgeHarvester?: (payloadJson: string) => void;
  cancelEdgeHarvester?: () => void;
  readClipboardText?: () => string;
  openExternalUrl?: (url: string) => void;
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
