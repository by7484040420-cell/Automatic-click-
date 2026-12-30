import React, { useState } from 'react';
import { OEM_AUTOSTART_GUIDES, getMissingSettings, isEverythingReady } from '../lib/permissionManager';
import type { PermissionState } from '../types';

interface PermissionSetupViewProps {
  permissions: PermissionState;
  onUpdatePermissions: (next: PermissionState) => void;
  onNotify: (message: string) => void;
  onDone: () => void;
}

export const PermissionSetupView: React.FC<PermissionSetupViewProps> = ({
  permissions,
  onUpdatePermissions,
  onNotify,
  onDone,
}) => {
  const [wizardStep, setWizardStep] = useState<number | null>(null);
  const allReady = isEverythingReady(permissions);
  const missing = getMissingSettings(permissions);

  const togglePerm = (key: keyof Pick<PermissionState, 'accessibility' | 'overlay' | 'notification' | 'battery' | 'autostart'>) => {
    const next = { ...permissions, [key]: !permissions[key] };
    onUpdatePermissions(next);
  };

  const handleNotificationRequest = async () => {
    if (typeof window !== 'undefined' && 'Notification' in window && Notification.permission === 'default') {
      try {
        const res = await Notification.requestPermission();
        if (res === 'granted') {
          onUpdatePermissions({ ...permissions, notification: true });
          onNotify('Notifications: Allowed');
          return;
        }
      } catch {
        // Fallback to manual toggle
      }
    }
    togglePerm('notification');
  };

  const runSetupWizard = () => {
    const steps: Array<{
      key: keyof Pick<PermissionState, 'accessibility' | 'overlay' | 'battery' | 'autostart' | 'notification'>;
      msg: string;
    }> = [
      {
        key: 'accessibility',
        msg: "1) 'SwiftGate' dhoondo aur ON karo (Accessibility Service)",
      },
      {
        key: 'overlay',
        msg: "2) 'Display over other apps' ON karo",
      },
      {
        key: 'battery',
        msg: '3) Battery: Allow / Unrestricted dabao',
      },
      {
        key: 'autostart',
        msg: '4) Autostart / Background ko ON karo',
      },
      {
        key: 'notification',
        msg: '5) Notifications Allow karo',
      },
    ];

    const firstPending = steps.findIndex((s) => !permissions[s.key]);
    if (firstPending === -1) {
      setWizardStep(null);
      onNotify('Setup poora. Bubble ON hai to screen band nahi hogi.');
      return;
    }
    setWizardStep(firstPending);
    onNotify(steps[firstPending].msg);
  };

  const oemGuide = OEM_AUTOSTART_GUIDES[permissions.manufacturer] ?? OEM_AUTOSTART_GUIDES['Generic / Web'];

  return (
    <div className="mx-auto max-w-3xl px-4 py-6 sm:px-6">
      <div className="mb-6 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 className="font-display text-2xl font-bold text-white">Permission Setup</h1>
          <p className="mt-1 text-sm text-[#8A99A8]">
            Har permission/service ka status yahan manage karein.
          </p>
        </div>
        <button
          type="button"
          onClick={runSetupWizard}
          className="min-h-[42px] rounded-xl bg-[#10B981] px-4 py-2 text-xs font-bold text-[#0A0D10] hover:bg-[#059669]"
        >
          Auto Setup Chalayein
        </button>
      </div>

      <div
        className={`mb-5 rounded-xl border p-4 text-sm ${
          allReady
            ? 'border-[#10B981]/45 bg-[#1B3320] text-[#34D399]'
            : 'border-[#F59E0B]/40 bg-[#141A21] text-[#F59E0B]'
        }`}
      >
        {allReady
          ? '✅ Sabhi settings ON hain! Ab Location set kar sakte hain aur App ON kar sakte hain.'
          : `Jab tak sabhi settings ON nahi hongi (${missing.join(', ')}), tab tak Location set nahi hogi aur App OFF rahega.`}
      </div>

      {wizardStep !== null && (
        <div className="mb-5 rounded-xl border border-[#F59E0B]/40 bg-[#141A21] p-4 text-sm text-[#F59E0B]">
          Setup Step {wizardStep + 1} of 5 — Neeche di gayi setting ko ON karein, phir dobara &ldquo;Auto Setup Chalayein&rdquo; dabayein.
        </div>
      )}

      <div className="space-y-4">
        {/* 1. Accessibility */}
        <div className="rounded-xl border border-[#25303C] bg-[#141A21] p-4">
          <p className="text-sm font-medium text-white">
            {permissions.accessibility
              ? '✅ Accessibility Service: ON'
              : '❌ Accessibility Service: OFF (order auto-accept nahi hoga)'}
          </p>
          <button
            type="button"
            onClick={() => togglePerm('accessibility')}
            className="mt-3 min-h-[44px] w-full rounded-lg bg-[#1B232C] px-4 py-2.5 text-sm font-semibold text-white hover:bg-[#25303C]"
          >
            {permissions.accessibility
              ? 'Accessibility Service OFF Karein'
              : 'Accessibility Settings Kholein (Allow)'}
          </button>
        </div>

        {/* 2. Overlay */}
        <div className="rounded-xl border border-[#25303C] bg-[#141A21] p-4">
          <p className="text-sm font-medium text-white">
            {permissions.overlay
              ? '✅ Display over other apps: Allowed'
              : '❌ Display over other apps: Not Allowed (bubble nahi dikhega)'}
          </p>
          <button
            type="button"
            onClick={() => togglePerm('overlay')}
            className="mt-3 min-h-[44px] w-full rounded-lg bg-[#1B232C] px-4 py-2.5 text-sm font-semibold text-white hover:bg-[#25303C]"
          >
            {permissions.overlay
              ? 'Overlay Permission Revoke Karein'
              : 'Overlay Permission Kholein (Allow)'}
          </button>
        </div>

        {/* 3. Notification */}
        <div className="rounded-xl border border-[#25303C] bg-[#141A21] p-4">
          <p className="text-sm font-medium text-white">
            {permissions.notification
              ? '✅ Notifications: Allowed'
              : '❌ Notifications: Not Allowed (status icon nahi dikhega)'}
          </p>
          <button
            type="button"
            onClick={handleNotificationRequest}
            className="mt-3 min-h-[44px] w-full rounded-lg bg-[#1B232C] px-4 py-2.5 text-sm font-semibold text-white hover:bg-[#25303C]"
          >
            {permissions.notification
              ? 'Notification Permission OFF Karein'
              : 'Notification Permission Allow Karein'}
          </button>
        </div>

        {/* 4. Battery & OEM Autostart (SetupWizard / DeviceAutoStartHelper) */}
        <div className="rounded-xl border border-[#25303C] bg-[#141A21] p-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <p className="text-sm font-medium text-white">
              {permissions.battery && permissions.autostart
                ? '✅ Battery & Autostart: Unrestricted'
                : '⚠️ Battery Saver / Autostart Setup'}
            </p>
            <select
              value={permissions.manufacturer}
              onChange={(e) =>
                onUpdatePermissions({ ...permissions, manufacturer: e.target.value })
              }
              aria-label="Phone brand"
              className="h-9 rounded-lg border border-[#2E3B4A] bg-[#1B232C] px-2.5 text-xs text-white focus:outline-none"
            >
              {Object.keys(OEM_AUTOSTART_GUIDES).map((oem) => (
                <option key={oem} value={oem}>
                  {oem}
                </option>
              ))}
            </select>
          </div>
          <p className="mt-2 text-xs text-[#CBD5E1]">{oemGuide}</p>
          <div className="mt-3 grid grid-cols-1 gap-2 sm:grid-cols-2">
            <button
              type="button"
              onClick={() => togglePerm('battery')}
              className="min-h-[42px] rounded-lg bg-[#1B232C] px-3 py-2 text-xs font-semibold text-white hover:bg-[#25303C]"
            >
              {permissions.battery ? '✅ Battery: Unrestricted' : 'Battery Exemption Allow Karein'}
            </button>
            <button
              type="button"
              onClick={() => togglePerm('autostart')}
              className="min-h-[42px] rounded-lg bg-[#1B232C] px-3 py-2 text-xs font-semibold text-white hover:bg-[#25303C]"
            >
              {permissions.autostart ? '✅ Autostart: ON' : 'Autostart / Background ON Karein'}
            </button>
          </div>
        </div>
      </div>

      <button
        type="button"
        onClick={onDone}
        className="mt-6 min-h-[48px] w-full rounded-xl bg-[#10B981] px-6 py-3 text-sm font-bold tracking-wide text-[#0A0D10] hover:bg-[#059669]"
      >
        DONE / WAPAS JAYEIN
      </button>
    </div>
  );
};
