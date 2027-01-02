import React, { useRef, useState } from 'react';
import { playOrderSound } from '../lib/soundPlayer';
import {
  autoCalibrateSwipeZone,
  ensureAutoSwipeZoneCalibrated,
  saveManualSwipeZone,
} from '../lib/swipeZone';
import type { SwipeZoneConfig } from '../types';

interface SwipeZoneViewProps {
  onNotify: (message: string) => void;
  onZoneUpdated?: () => void;
  onClose: () => void;
}

interface PhonePreset {
  id: string;
  label: string;
  w: number;
  h: number;
  desc: string;
}

const PHONE_PRESETS: PhonePreset[] = [
  { id: 'user', label: 'Aapka Phone (20:9)', w: 360, h: 802, desc: '720x1604 · Standard' },
  { id: 'small', label: 'Chhota Phone (16:9)', w: 320, h: 569, desc: '480x854 / 720x1280' },
  { id: 'tall', label: 'Patla / Bada (21:9)', w: 384, h: 880, desc: '1080x2460 · Tall' },
  { id: 'wide', label: 'Choda / Wide Phone', w: 430, h: 820, desc: '1440x2800 · Wide' },
];

type DragMode = 'none' | 'start' | 'end' | 'line';

export const SwipeZoneView: React.FC<SwipeZoneViewProps> = ({
  onNotify,
  onZoneUpdated,
  onClose,
}) => {
  const [selectedPreset, setSelectedPreset] = useState<PhonePreset>(PHONE_PRESETS[0]);
  const [zone, setZone] = useState<SwipeZoneConfig>(() => ensureAutoSwipeZoneCalibrated());
  const [hasUnsavedEdit, setHasUnsavedEdit] = useState(false);
  const [testingOrbX, setTestingOrbX] = useState<number | null>(null);
  const [sliderDemoAccepted, setSliderDemoAccepted] = useState(false);

  const previewRef = useRef<HTMLDivElement | null>(null);
  const dragModeRef = useRef<DragMode>('none');

  const clampZone = (next: SwipeZoneConfig): SwipeZoneConfig => {
    const startX = Number(Math.max(5, Math.min(70, next.startX)).toFixed(1));
    const endX = Number(Math.max(startX + 22, Math.min(96, next.endX)).toFixed(1));
    const y = Number(Math.max(15, Math.min(88, next.y)).toFixed(1));
    return {
      startX,
      endX,
      y,
      manual: true,
    };
  };

  const handleSelectPreset = (preset: PhonePreset) => {
    setSelectedPreset(preset);
    const autoZone = autoCalibrateSwipeZone(preset.w, preset.h);
    setZone(autoZone);
    setHasUnsavedEdit(false);
    onZoneUpdated?.();
    onNotify(`${preset.label} ke hisab se Swipe Zone auto-fix ho gaya`);
  };

  const handleAutoFix = () => {
    const autoZone = autoCalibrateSwipeZone(selectedPreset.w, selectedPreset.h);
    setZone(autoZone);
    setHasUnsavedEdit(false);
    onZoneUpdated?.();
    onNotify('Swipe Zone phone screen ke hisab se AUTO-FIX & save ho gaya');
  };

  const handleSaveManual = () => {
    const saved = saveManualSwipeZone(zone);
    setZone(saved);
    setHasUnsavedEdit(false);
    onZoneUpdated?.();
    onNotify('Manual Swipe Zone SAVE ho gaya! Ab order isi line par swipe hoga.');
  };

  const handleNudgeY = (deltaPct: number) => {
    setZone((prev) => clampZone({ ...prev, y: prev.y + deltaPct }));
    setHasUnsavedEdit(true);
  };

  const updateFromPointer = (clientX: number, clientY: number, mode: DragMode) => {
    const el = previewRef.current;
    if (!el || mode === 'none') return;
    const rect = el.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return;

    const pctX = ((clientX - rect.left) / rect.width) * 100;
    const pctY = ((clientY - rect.top) / rect.height) * 100;

    setZone((prev) => {
      if (mode === 'start') {
        return clampZone({ ...prev, startX: pctX, y: pctY });
      }
      if (mode === 'end') {
        return clampZone({ ...prev, endX: pctX, y: pctY });
      }
      return clampZone({ ...prev, y: pctY });
    });
    setHasUnsavedEdit(true);
  };

  const handlePointerDown = (e: React.PointerEvent<HTMLElement>, mode: DragMode) => {
    e.stopPropagation();
    dragModeRef.current = mode;
    try {
      previewRef.current?.setPointerCapture(e.pointerId);
    } catch {
      // ignore if synthetic event
    }
    updateFromPointer(e.clientX, e.clientY, mode);
  };

  const handlePointerMove = (e: React.PointerEvent<HTMLDivElement>) => {
    if (dragModeRef.current === 'none') return;
    updateFromPointer(e.clientX, e.clientY, dragModeRef.current);
  };

  const handlePointerUp = (e: React.PointerEvent<HTMLDivElement>) => {
    if (dragModeRef.current === 'none') return;
    dragModeRef.current = 'none';
    try {
      previewRef.current?.releasePointerCapture(e.pointerId);
    } catch {
      // ignore
    }
  };

  const handleTest = () => {
    setSliderDemoAccepted(false);
    const start = zone.startX;
    const end = zone.endX;
    const duration = 120;
    const startedAt = performance.now();

    const step = (now: number) => {
      const f = Math.min(1, (now - startedAt) / duration);
      setTestingOrbX(start + (end - start) * f);
      if (f < 1) {
        requestAnimationFrame(step);
      } else {
        setTestingOrbX(null);
        setSliderDemoAccepted(true);
        playOrderSound();
        window.setTimeout(() => setSliderDemoAccepted(false), 1200);
      }
    };
    requestAnimationFrame(step);
  };

  return (
    <div className="mx-auto max-w-4xl px-4 py-6 sm:px-6">
      <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 className="font-display text-2xl font-bold text-white">
            Smart Auto + Manual Swipe Zone
          </h1>
          <p className="mt-1 text-sm text-[#8A99A8]">
            App har phone ki size par khud auto-fix aur real slider se auto-learn karta hai. Agar kisi phone par line thodi upar-neeche ho, to green line ko haath se drag karke SAVE kar sakte hain.
          </p>
        </div>
        <span
          className={`font-mono-tabular rounded-lg px-3 py-1 text-xs font-semibold ${
            hasUnsavedEdit
              ? 'bg-[#D97706]/25 text-[#F59E0B]'
              : zone.manual
                ? 'bg-[#1976D2]/25 text-[#64B5F6]'
                : 'bg-[#059669]/25 text-[#34D399]'
          }`}
        >
          {hasUnsavedEdit
            ? 'UNSAVED (SAVE DABAYE)'
            : zone.manual
              ? 'MANUAL SAVED ✅'
              : 'AUTO-FIXED ✅'}
        </span>
      </div>

      {/* Device size preview switcher */}
      <div className="mb-5 flex flex-wrap gap-2">
        {PHONE_PRESETS.map((preset) => (
          <button
            key={preset.id}
            type="button"
            onClick={() => handleSelectPreset(preset)}
            className={`min-h-[40px] rounded-xl px-3.5 py-2 text-xs font-semibold transition-colors ${
              selectedPreset.id === preset.id
                ? 'bg-[#F59E0B] text-[#0A0D10]'
                : 'bg-[#141A21] text-[#CBD5E1] hover:bg-[#1B232C] hover:text-white'
            }`}
          >
            {preset.label}
          </button>
        ))}
      </div>

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
        {/* Porter-style Popup Screen Preview with Interactive Drag */}
        <div className="lg:col-span-7">
          <div
            ref={previewRef}
            onPointerDown={(e) => handlePointerDown(e, 'line')}
            onPointerMove={handlePointerMove}
            onPointerUp={handlePointerUp}
            onPointerCancel={handlePointerUp}
            style={{ aspectRatio: `${selectedPreset.w} / ${selectedPreset.h}` }}
            className="relative mx-auto max-h-[560px] w-full max-w-[330px] cursor-ns-resize touch-none select-none overflow-hidden rounded-3xl border border-[#2E3B4A] bg-[#191C22] shadow-xl"
          >
            {/* Simulated Porter Popup anchored at top */}
            <div className="pointer-events-none m-3 mt-5 rounded-3xl bg-white p-3.5 text-[#1E293B] shadow-lg">
              <div className="rounded-2xl border border-slate-200 bg-slate-50 py-2.5 text-center shadow-sm">
                <span className="font-display text-2xl font-extrabold text-slate-900">
                  ₹902
                </span>
              </div>

              <div className="mt-3 space-y-2 px-1 text-left">
                <div>
                  <p className="text-[10px] font-bold tracking-wide text-emerald-600">
                    PICKUP · Mayapuri (4.8 km)
                  </p>
                  <p className="truncate text-[11px] text-slate-500">
                    Mayapuri Industrial Area Phase II, New Delhi
                  </p>
                </div>
                <div>
                  <p className="text-[10px] font-bold tracking-wide text-rose-600">
                    DROP · Prahlad Nagar (80.8 km)
                  </p>
                  <p className="truncate text-[11px] text-slate-500">
                    Garh Rd, Prahlad Nagar, Hapur, UP
                  </p>
                </div>
              </div>

              {/* Blue Accept Pill Slider */}
              <div
                className={`relative mt-3 flex h-11 items-center justify-center rounded-full transition-colors ${
                  sliderDemoAccepted ? 'bg-[#10B981]' : 'bg-[#0066FF]'
                }`}
              >
                <div className="absolute left-1.5 flex h-8 w-8 items-center justify-center rounded-full bg-white text-xs font-bold text-[#0066FF]">
                  »
                </div>
                <span className="text-xs font-bold tracking-wide text-white">
                  {sliderDemoAccepted ? 'Order Accepted!' : 'Accept in 4s'}
                </span>
              </div>
            </div>

            <div className="pointer-events-none flex justify-center">
              <span className="rounded-full bg-[#E11D48] px-4 py-1 text-[11px] font-bold text-white">
                Skip X
              </span>
            </div>

            {/* Horizontal subtle guide crosshair */}
            <div
              style={{ top: `${zone.y}%` }}
              className="pointer-events-none absolute inset-x-0 h-px bg-[#00DC5A]/40"
            />

            {/* Draggable Green Swipe Line */}
            <div
              style={{
                left: `${zone.startX}%`,
                width: `${zone.endX - zone.startX}%`,
                top: `${zone.y}%`,
              }}
              onPointerDown={(e) => handlePointerDown(e, 'line')}
              className="absolute -translate-y-1/2 cursor-grab active:cursor-grabbing"
            >
              <div className="h-3 w-full rounded-full bg-[#00DC5A]/90 shadow" />

              {/* Left Start Thumb Handle (>>) */}
              <button
                type="button"
                aria-label="Drag swipe start"
                onPointerDown={(e) => handlePointerDown(e, 'start')}
                className="absolute -left-3 top-1/2 flex h-7 w-7 -translate-y-1/2 cursor-move items-center justify-center rounded-full border-2 border-white bg-[#00B446] text-xs font-bold text-white shadow"
              >
                »
              </button>

              {/* Right End Handle */}
              <button
                type="button"
                aria-label="Drag swipe end"
                onPointerDown={(e) => handlePointerDown(e, 'end')}
                className="absolute -right-2.5 top-1/2 h-6 w-6 -translate-y-1/2 cursor-move rounded-full border-2 border-white bg-[#1976D2] shadow"
              />
            </div>

            {/* Animated Swipe Test Orb */}
            {testingOrbX !== null && (
              <div
                style={{
                  left: `${testingOrbX}%`,
                  top: `${zone.y}%`,
                }}
                className="pointer-events-none absolute h-6 w-6 -translate-x-1/2 -translate-y-1/2 rounded-full border-2 border-white bg-[#00DC5A]"
              />
            )}
          </div>
          <p className="mt-2.5 text-center text-xs text-[#8A99A8]">
            Tip: Green line ya dono gol handles ko drag karke exact slider ke upar rakhein
          </p>
        </div>

        {/* Calibration Controls */}
        <div className="flex flex-col justify-between rounded-2xl border border-[#25303C] bg-[#141A21] p-5 lg:col-span-5">
          <div>
            <h2 className="font-display text-base font-bold text-white">
              Auto + Manual Calibration
            </h2>
            <p className="mt-1 text-xs text-[#8A99A8]">
              Har company ke chhote, bade, patle ya wide phone par kaam karta hai. Android app me Swipe Zone button dabane par live screen ke upar draggable editor khulta hai.
            </p>

            <div className="mt-4 space-y-2.5 border-y border-[#25303C] py-4 text-sm">
              <div className="flex items-center justify-between">
                <span className="text-[#8A99A8]">Phone Profile</span>
                <span className="font-mono-tabular font-semibold text-white">
                  {selectedPreset.desc}
                </span>
              </div>
              <div className="flex items-center justify-between">
                <span className="text-[#8A99A8]">Start X (Thumb »)</span>
                <span className="font-mono-tabular font-semibold text-white">
                  {zone.startX.toFixed(1)}%
                </span>
              </div>
              <div className="flex items-center justify-between">
                <span className="text-[#8A99A8]">End X</span>
                <span className="font-mono-tabular font-semibold text-white">
                  {zone.endX.toFixed(1)}%
                </span>
              </div>
              <div className="flex items-center justify-between">
                <span className="text-[#8A99A8]">Vertical Y</span>
                <span className="font-mono-tabular font-semibold text-[#34D399]">
                  {zone.y.toFixed(1)}% ({zone.manual ? 'Manual' : 'Auto'})
                </span>
              </div>
            </div>

            {/* Fine Up/Down Nudge */}
            <div className="mt-4 grid grid-cols-2 gap-2">
              <button
                type="button"
                onClick={() => handleNudgeY(-0.5)}
                className="min-h-[40px] rounded-xl bg-[#1B232C] px-3 py-2 text-xs font-bold text-white hover:bg-[#25303C]"
              >
                ▲ Thoda Upar
              </button>
              <button
                type="button"
                onClick={() => handleNudgeY(0.5)}
                className="min-h-[40px] rounded-xl bg-[#1B232C] px-3 py-2 text-xs font-bold text-white hover:bg-[#25303C]"
              >
                ▼ Thoda Neeche
              </button>
            </div>
          </div>

          <div className="mt-5 grid grid-cols-2 gap-2.5">
            <button
              type="button"
              onClick={handleSaveManual}
              className="min-h-[44px] rounded-xl bg-[#059669] px-3 py-2.5 text-xs font-bold text-white hover:bg-[#0E2D22]"
            >
              SAVE MANUAL ✅
            </button>
            <button
              type="button"
              onClick={handleAutoFix}
              className="min-h-[44px] rounded-xl bg-[#F59E0B] px-3 py-2.5 text-xs font-bold text-[#0A0D10] hover:bg-[#D97706]"
            >
              AUTO-FIX
            </button>
            <button
              type="button"
              onClick={handleTest}
              className="col-span-2 min-h-[44px] rounded-xl bg-[#1976D2] px-3 py-2.5 text-xs font-bold text-white hover:bg-[#1565C0]"
            >
              TEST SWIPE (22ms)
            </button>
            <button
              type="button"
              onClick={onClose}
              className="col-span-2 min-h-[44px] rounded-xl border border-[#2E3B4A] bg-transparent px-3 py-2.5 text-xs font-bold text-[#CBD5E1] hover:bg-white/5 hover:text-white"
            >
              Wapas Dashboard
            </button>
          </div>
        </div>
      </div>
    </div>
  );
};
