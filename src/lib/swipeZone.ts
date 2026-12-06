import type { SwipeZoneConfig } from '../types';

const SWIPE_ZONE_KEY = 'clicker_swipe_zone';
const AUTO_ZONE_VERSION = 4;

export const DEFAULT_SWIPE_ZONE: SwipeZoneConfig = {
  startX: 18.5,
  endX: 90.0,
  y: 43.2,
  manual: false,
};

interface StoredSwipeZone extends SwipeZoneConfig {
  ver?: number;
  manual?: boolean;
}

export function computeAutoSwipeZone(width?: number, height?: number): SwipeZoneConfig {
  const w =
    typeof width === 'number' && width > 0
      ? width
      : typeof window !== 'undefined'
        ? Math.max(320, window.innerWidth)
        : 360;
  const h =
    typeof height === 'number' && height > 0
      ? height
      : typeof window !== 'undefined'
        ? Math.max(560, window.innerHeight)
        : 802;

  const isWideTablet = w > 600;
  let startX: number;
  let endX: number;
  if (isWideTablet) {
    const cardW = Math.min(w * 0.92, 440);
    const cardLeft = (w - cardW) / 2;
    startX = ((cardLeft + cardW * 0.18) / w) * 100;
    endX = ((cardLeft + cardW * 0.91) / w) * 100;
  } else {
    const cardMargin = 14;
    const cardW = Math.max(w * 0.85, w - 2 * cardMargin);
    startX = Math.max(14.0, Math.min(24.0, ((cardMargin + cardW * 0.185) / w) * 100));
    endX = Math.max(86.0, Math.min(92.0, ((w - cardMargin - cardW * 0.065) / w) * 100));
  }

  const minSide = Math.min(w, h);
  const maxSide = Math.max(w, h);
  const aspect = maxSide / Math.max(1, minSide);
  const statusBarDp = 28;
  const narrowShiftDp = w < 355 ? 18 : 0;
  const dpBasedY = ((318 + statusBarDp + narrowShiftDp) / h) * 100;
  const ratioBasedY =
    aspect >= 2.1
      ? 41.5
      : aspect >= 1.95
        ? 43.5
        : aspect >= 1.8
          ? 46.0
          : 50.0;
  const y = Math.max(34.0, Math.min(64.0, (dpBasedY + ratioBasedY) * 0.5));

  return {
    startX: Number(startX.toFixed(1)),
    endX: Number(endX.toFixed(1)),
    y: Number(y.toFixed(1)),
    manual: false,
  };
}

export function getSavedSwipeZone(): SwipeZoneConfig | null {
  try {
    const raw = localStorage.getItem(SWIPE_ZONE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<StoredSwipeZone>;
    if (
      parsed.ver === AUTO_ZONE_VERSION &&
      typeof parsed.startX === 'number' &&
      typeof parsed.endX === 'number' &&
      typeof parsed.y === 'number'
    ) {
      return {
        startX: parsed.startX,
        endX: parsed.endX,
        y: parsed.y,
        manual: Boolean(parsed.manual),
      };
    }
    return null;
  } catch {
    return null;
  }
}

export function isSwipeZoneSet(): boolean {
  return getSavedSwipeZone() !== null;
}

export function isManualSwipeZone(): boolean {
  return Boolean(getSavedSwipeZone()?.manual);
}

export function saveSwipeZone(zone: SwipeZoneConfig): void {
  const payload: StoredSwipeZone = {
    startX: Number(zone.startX.toFixed(1)),
    endX: Number(zone.endX.toFixed(1)),
    y: Number(zone.y.toFixed(1)),
    manual: Boolean(zone.manual),
    ver: AUTO_ZONE_VERSION,
  };
  localStorage.setItem(SWIPE_ZONE_KEY, JSON.stringify(payload));
}

export function saveManualSwipeZone(zone: SwipeZoneConfig): SwipeZoneConfig {
  const startX = Math.max(5, Math.min(72, zone.startX));
  const endX = Math.max(startX + 22, Math.min(96, zone.endX));
  const y = Math.max(15, Math.min(88, zone.y));
  const clean: SwipeZoneConfig = {
    startX: Number(startX.toFixed(1)),
    endX: Number(endX.toFixed(1)),
    y: Number(y.toFixed(1)),
    manual: true,
  };
  saveSwipeZone(clean);
  return clean;
}

export function autoCalibrateSwipeZone(width?: number, height?: number): SwipeZoneConfig {
  const zone = computeAutoSwipeZone(width, height);
  saveSwipeZone(zone);
  return zone;
}

export function ensureAutoSwipeZoneCalibrated(): SwipeZoneConfig {
  return getSavedSwipeZone() ?? autoCalibrateSwipeZone();
}

export function clearSwipeZone(): void {
  localStorage.removeItem(SWIPE_ZONE_KEY);
}
