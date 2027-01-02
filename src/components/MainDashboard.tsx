import React, { useMemo, useState } from 'react';
import {
  Lock,
  Play,
  ShieldAlert,
  Volume2,
} from 'lucide-react';
import {
  analyzeScreenText,
  getDropSelections,
  getMaxPickupKm,
  getPickupKeywords,
  getPickupSelections,
} from '../lib/areaPrefs';
import { getMissingSettings, isEverythingReady } from '../lib/permissionManager';
import { playOrderSound } from '../lib/soundPlayer';
import type {
  LiveWatcherStatus,
  PermissionState,
  ScreenId,
} from '../types';

interface MainDashboardProps {
  permissions: PermissionState;
  isPaused: boolean;
  isRunning: boolean;
  watcherStatus: LiveWatcherStatus;
  bubbleRunning: boolean;
  swipeZoneReady: boolean;
  swipeZoneManual?: boolean;
  debugOverlayEnabled: boolean;
  onToggleStartStop: () => void;
  onNavigate: (screen: ScreenId) => void;
  onToggleBubble: () => void;
  onToggleDebugOverlay: () => void;
  onSimulateWatcherAccept: (status: LiveWatcherStatus, debugMessage: string) => void;
}

const SAMPLE_ORDERS: { label: string; text: string }[] = [
  {
    label: 'Video Order ₹67 (Sec 11 -> Sec 10)',
    text: '₹67 | PICKUP | Sector 11 (2.8 km) | SCO-3, Sector 7, Sector 11, Gurugram, Haryana 122001, India | DROP | Sector 10 (3.5 km) | FX4W+HXW, Vikas Nagar, Sector 10, Gurugram, Haryana 122001, India | Accept in 8s',
  },
  {
    label: 'Delhi Central -> Noida Sec 18',
    text: 'Porter Order | Connaught Place, New Delhi (0.7 km) | Sector 18 Market, Noida (8.4 km) | Rs 385 | Accept in 8s',
  },
  {
    label: 'Rohini Sec 5 -> Gurugram DLF 3',
    text: 'Rohini Sector 5, Delhi (1.1 km) | DLF Phase 3, Gurugram (19.2 km) | Cash | Accept in 6s',
  },
  {
    label: 'Rohini Sec 50 (Word Boundary Test)',
    text: 'Karol Bagh, Delhi (0.5 km) | Rohini Sector 50, Delhi (14.0 km) | Accept in 9s',
  },
  {
    label: 'South Delhi Pincode 110017',
    text: 'Hauz Khas, New Delhi 110017 (0.9 km) | Greater Noida Alpha 1 (24.5 km) | Accept in 7s',
  },
  {
    label: 'Live Order Video Card (Sec 34 -> Sec 52)',
    text: '₹96 | PICKUP | Sector 34 (2.9 km) | A-17, Info Technology Park, Sector 34, Gurugram, Haryana 122004, India | DROP | Sector 52 (6.9 km) | 237sp, Indira Colony, Indira Colony 1, Sector 52, Gurugram, Haryana 122003, India | Accept in 9s',
  },
  {
    label: 'Porter Popup (No KM Shown)',
    text: 'Sector 10A | 153, Housing Board Colony, Sector 10A, Gurugram, Haryana 122001, India | Sector 10A | 153, Housing Board Colony, Sector 10A, Gurugram, Haryana 122001, India | Accept in 5s',
  },
  {
    label: 'Pickup 600 m (KM Filter Test)',
    text: 'Total 14.2 km | 600 m away | Connaught Place, New Delhi | 13.6 km | Sector 18 Market, Noida | Accept in 7s',
  },
  {
    label: 'Trip Details Guard (Cash to Collect)',
    text: 'Trip Details | Cash to Collect ₹188 | Trip Fare ₹213.0 | View Details | Call Customer | Porter Support | Nehru Place, New Delhi | Udyog Vihar, Gurugram',
  },
  {
    label: 'Active Trip Guard (End Trip >>>)',
    text: "Customer's Flat no./Shop name | first floor plot no 88 | Drop at | Udyog Vihar, Phase IV, Udyog Vihar, Sector 18, Gurugram, Haryana 122015, India | End Trip >>>",
  },
];

export const MainDashboard: React.FC<MainDashboardProps> = ({
  permissions,
  isPaused,
  isRunning,
  watcherStatus,
  bubbleRunning,
  swipeZoneReady,
  swipeZoneManual,
  debugOverlayEnabled,
  onToggleStartStop,
  onNavigate,
  onToggleBubble,
  onToggleDebugOverlay,
  onSimulateWatcherAccept,
}) => {
  const [sampleScreenText, setSampleScreenText] = useState(SAMPLE_ORDERS[0].text);
  const [scanAnimActive, setScanAnimActive] = useState(false);
  const allReady = isEverythingReady(permissions);
  const missingSettings = getMissingSettings(permissions);

  const pickupSelections = getPickupSelections();
  const dropSelections = getDropSelections();
  const pickupKeywords = getPickupKeywords();
  const maxPickupKm = getMaxPickupKm();

  const pickupACount = Object.keys(pickupSelections).length;
  const dropACount = Object.keys(dropSelections).length;

  const liveAnalysis = useMemo(() => analyzeScreenText(sampleScreenText), [sampleScreenText]);

  const handleRunOrderScan = () => {
    if (!isRunning) {
      onSimulateWatcherAccept(
        'OFF',
        'Scan roka gaya: Auto-Accept OFF hai ya Accessibility ON nahi hai'
      );
      return;
    }

    const tStart = performance.now();
    const analysis = analyzeScreenText(sampleScreenText);
    const matchMs = Math.max(1, Math.round(performance.now() - tStart));

    if (analysis.isTripDetails) {
      onSimulateWatcherAccept(
        'READY',
        'Trip Details screen - yaha tap nahi (order pehle hi uth chuka)'
      );
      return;
    }

    if (analysis.rejected || !analysis.matched) {
      const msg = analysis.rejected
        ? `REJECT (R) match! ${analysis.reason}`
        : `NOT match: ${analysis.reason}`;
      onSimulateWatcherAccept('ORDER REJECTED', msg);
      window.setTimeout(() => {
        onSimulateWatcherAccept('READY', `Ignored: ${msg}`);
      }, 900);
      return;
    }

    if (!analysis.hasAcceptWord) {
      onSimulateWatcherAccept(
        'READY',
        'Location match hua, par screen par active Accept control nahi mila'
      );
      return;
    }

    onSimulateWatcherAccept(
      'ORDER UTHA RAHA',
      `Action Start: 0ms Wait (Match ${matchMs}ms) -> SWIPE AUTO A DONE 22ms | ${analysis.reason}`
    );
    playOrderSound();
    setScanAnimActive(true);
    window.setTimeout(() => {
      setScanAnimActive(false);
      onSimulateWatcherAccept('READY', `Last order accepted in 22ms (0ms action): ${analysis.reason}`);
    }, 22);
  };

  return (
    <div className="mx-auto max-w-4xl px-4 py-6 sm:px-6">
      {/* Main Title Block (from activity_main.xml) */}
      <div className="mb-5">
        <h1 className="font-display text-3xl font-bold tracking-wider text-white">SWIFTGATE</h1>
        <p className="mt-1 text-sm text-[#8A99A8]">Location-based Auto-Accept</p>
      </div>

      {/* Conditional Permission Warnings */}
      {!allReady && (
        <div className="mb-4 space-y-1.5 rounded-xl border border-[#F87171]/45 bg-[#141A21] p-4">
          <p className="text-xs font-semibold text-[#F59E0B]">
            Jab tak sabhi settings ON nahi hongi, Location set nahi hogi aur App OFF rahega:
          </p>
          {missingSettings.map((item) => (
            <p key={item} className="text-sm text-white">
              ❌ {item}: OFF
            </p>
          ))}
          <button
            type="button"
            onClick={() => onNavigate('permissions')}
            className="mt-2 min-h-[44px] w-full rounded-xl bg-[#F59E0B] px-4 py-2.5 text-sm font-bold text-[#0A0D10] hover:bg-[#FBBF24] active:scale-[0.98]"
          >
            Sabhi Settings ON Karein (Setup Baaki Hai)
          </button>
        </div>
      )}

      {/* Rules Summary Box (A, R & Distance rules) */}
      <div className="rounded-xl border border-[#25303C] bg-[#141A21] p-4 text-sm leading-relaxed">
        <p className="text-[#CBD5E1]">
          {pickupACount === 0 && pickupKeywords.length === 0 && maxPickupKm <= 0
            ? 'Pickup (A): Kahin se bhi (any distance)'
            : (pickupACount > 0 || pickupKeywords.length > 0) && maxPickupKm > 0
              ? `Pickup (A): ${[
                  pickupACount > 0 ? `${pickupACount} city set` : '',
                  pickupKeywords.length > 0 ? `${pickupKeywords.length} khaas naam` : '',
                  `<= ${maxPickupKm} km`,
                ]
                  .filter(Boolean)
                  .join(' + ')} (dono match zaroori)`
              : `Pickup (A): ${[
                  pickupACount > 0 ? `${pickupACount} city set` : '',
                  pickupKeywords.length > 0 ? `${pickupKeywords.length} khaas naam` : '',
                  maxPickupKm > 0 ? `<= ${maxPickupKm} km` : '',
                ]
                  .filter(Boolean)
                  .join(' · ')}`}
        </p>
        <p
          className={`mt-1 ${
            dropACount === 0 ? 'font-medium text-[#F59E0B]' : 'text-[#CBD5E1]'
          }`}
        >
          {dropACount === 0
            ? 'Drop (A): ABHI SET NAHI HAI (kuch bhi accept nahi hoga)'
            : `Drop (A): ${dropACount} city set`}
        </p>
      </div>

      {/* Primary 3-Button Row: ON/OFF | LOCATION | SWIPE ZONE */}
      <div className="mt-5 grid grid-cols-3 gap-2.5">
        <button
          type="button"
          onClick={onToggleStartStop}
          className={`flex min-h-[74px] flex-col items-center justify-center rounded-2xl px-2 text-sm font-extrabold tracking-wide active:scale-[0.97] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#F59E0B] ${
            isRunning
              ? 'bg-[#10B981] text-[#0A0D10] hover:bg-[#34D399]'
              : 'bg-[#EF4444] text-white hover:bg-[#DC2626]'
          }`}
        >
          <span>{!allReady || isPaused ? 'OFF' : 'ON'}</span>
          <span className={`mt-0.5 text-[11px] font-medium ${isRunning ? 'text-[#0A0D10]/75' : 'text-white/80'}`}>
            {!allReady || isPaused ? 'Paused' : 'Live · 18ms'}
          </span>
        </button>

        <button
          type="button"
          onClick={() => onNavigate('areas')}
          className={`flex min-h-[74px] items-center justify-center gap-1.5 rounded-2xl px-2 text-sm font-bold tracking-wide active:scale-[0.97] ${
            allReady
              ? 'bg-[#F59E0B] text-[#0A0D10] hover:bg-[#FBBF24]'
              : 'border border-[#25303C] bg-[#141A21] text-[#8A99A8] hover:bg-[#1B232C]'
          }`}
        >
          {!allReady && <Lock className="h-4 w-4 shrink-0" />}
          <span>Location</span>
        </button>

        <button
          type="button"
          onClick={() => onNavigate('swipe')}
          className={`flex min-h-[74px] flex-col items-center justify-center rounded-2xl border px-2 text-center text-sm font-bold tracking-wide active:scale-[0.97] ${
            allReady
              ? 'border-[#F59E0B]/45 bg-[#1B232C] text-[#F59E0B] hover:bg-[#222C37]'
              : 'border-[#25303C] bg-[#141A21] text-[#8A99A8] hover:bg-[#1B232C]'
          }`}
        >
          <span>Swipe Zone</span>
          {swipeZoneReady && (
            <span className="mt-0.5 text-[11px] font-medium text-[#CBD5E1]">
              {swipeZoneManual ? 'Manual locked' : 'Auto calibrated'}
            </span>
          )}
        </button>
      </div>

      {/* Floating Bubble toggle */}
      <div className="mt-3">
        <button
          type="button"
          onClick={onToggleBubble}
          className={`min-h-[48px] w-full rounded-2xl border px-4 py-2.5 text-sm font-semibold active:scale-[0.98] ${
            bubbleRunning
              ? 'border-[#10B981]/45 bg-[#13231D] text-[#34D399] hover:bg-[#163529]'
              : 'border-[#25303C] bg-[#141A21] text-[#CBD5E1] hover:bg-[#1B232C] hover:text-white'
          }`}
        >
          {bubbleRunning
            ? 'Floating Bubble: Active (Auto)'
            : 'Floating Bubble: Off — Tap to Enable'}
        </button>
      </div>

      {/* Live OrderWatcher Matching & Swipe Test Bench */}
      <div className="mt-5 rounded-2xl border border-[#25303C] bg-[#141A21] p-5">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h2 className="font-display text-base font-bold text-white">
              Order Watcher Live Test
            </h2>
            <p className="text-xs text-[#8A99A8]">
              Screen text parser, A/R matching aur Trip Details guard test karein
            </p>
          </div>
          <span
            className={`font-mono-tabular text-xs font-semibold ${
              watcherStatus === 'ORDER REJECTED'
                ? 'text-[#F87171]'
                : watcherStatus === 'ORDER FOUND'
                  ? 'text-[#F59E0B]'
                  : 'text-[#34D399]'
            }`}
          >
            {watcherStatus}
          </span>
        </div>

        {/* Preset Sample Order Buttons */}
        <div className="mt-3 flex flex-wrap gap-1.5">
          {SAMPLE_ORDERS.map((sample) => (
            <button
              key={sample.label}
              type="button"
              onClick={() => setSampleScreenText(sample.text)}
              className={`min-h-[34px] rounded-lg px-2.5 py-1 text-xs font-medium transition-colors ${
                sampleScreenText === sample.text
                  ? 'bg-[#10B981] text-[#0A0D10]'
                  : 'bg-[#1B232C] text-[#CBD5E1] hover:text-white'
              }`}
            >
              {sample.label}
            </button>
          ))}
        </div>

        <textarea
          rows={3}
          value={sampleScreenText}
          onChange={(e) => setSampleScreenText(e.target.value)}
          placeholder="Order screen text yahan paste karein..."
          className="mt-3 w-full rounded-xl border border-[#25303C] bg-[#0F1419] p-3 text-sm text-white placeholder-[#6B7C8D] focus:border-[#10B981] focus:outline-none"
        />

        {/* Real-time Split & Match Breakdown */}
        <div className="mt-3 grid grid-cols-1 gap-2 rounded-xl bg-[#0F1419] p-3 text-xs sm:grid-cols-3">
          <div>
            <span className="text-[#8A99A8]">Parsed Pickup Segment:</span>
            <p className="font-mono-tabular mt-0.5 truncate text-white">
              {liveAnalysis.pickupText || '—'}
            </p>
          </div>
          <div>
            <span className="text-[#8A99A8]">Pickup Dist / Rule:</span>
            <p className="font-mono-tabular mt-0.5 truncate text-[#34D399]">
              {liveAnalysis.pickupDistanceKm != null ? `${liveAnalysis.pickupDistanceKm} km` : '—'}
              {maxPickupKm > 0 ? ` (Max <= ${maxPickupKm} km)` : ' (Dist OFF)'}
            </p>
          </div>
          <div>
            <span className="text-[#8A99A8]">Parsed Drop Segment:</span>
            <p className="font-mono-tabular mt-0.5 truncate text-white">
              {liveAnalysis.dropText || '—'}
            </p>
          </div>
        </div>

        {/* Result & Execute Button */}
        <div className="mt-3 flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
          <div className="text-sm">
            {liveAnalysis.isTripDetails ? (
              <p className="font-medium text-[#F59E0B]">
                Trip Details screen detected — auto-accept safely blocked
              </p>
            ) : liveAnalysis.matched ? (
              <p className="font-medium text-[#34D399]">{liveAnalysis.reason}</p>
            ) : (
              <p className="flex items-center gap-1.5 font-medium text-[#F87171]">
                <ShieldAlert className="h-4 w-4 shrink-0" />
                <span>{liveAnalysis.reason}</span>
              </p>
            )}
          </div>

          <div className="flex items-center gap-2 shrink-0">
            <button
              type="button"
              onClick={playOrderSound}
              title="Order sound test karein"
              className="flex min-h-[42px] items-center gap-1.5 rounded-xl bg-[#1B232C] px-3 py-2 text-xs font-semibold text-white hover:bg-[#25303C]"
            >
              <Volume2 className="h-4 w-4" />
              <span>Chime</span>
            </button>

            <button
              type="button"
              onClick={handleRunOrderScan}
              className="flex min-h-[42px] items-center gap-2 rounded-xl bg-[#10B981] px-4 py-2 text-xs font-bold text-[#0A0D10] hover:bg-[#059669]"
            >
              <Play className="h-3.5 w-3.5" />
              <span>{scanAnimActive ? 'SWIPING...' : 'Scan & Execute'}</span>
            </button>
          </div>
        </div>

        {/* Visual Swipe Animation Bar */}
        {scanAnimActive && (
          <div className="mt-3 overflow-hidden rounded-full bg-[#1B232C] p-1">
            <div className="h-2.5 w-full origin-left animate-pulse rounded-full bg-[#00DC5A]" />
          </div>
        )}
      </div>

      {/* Debug Overlay Toggle */}
      <div className="mt-4">
        <button
          type="button"
          onClick={onToggleDebugOverlay}
          className="min-h-[42px] w-full rounded-xl border border-[#25303C] bg-[#141A21] px-4 py-2 text-xs font-semibold text-[#8A99A8] hover:bg-[#1B232C] hover:text-white"
        >
          {debugOverlayEnabled ? 'Debug Overlay BAND Karein' : 'Debug Overlay ON Karein'}
        </button>
      </div>
    </div>
  );
};
