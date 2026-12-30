import React from 'react';
import type { LiveWatcherStatus, ScreenId } from '../types';

interface TopBarProps {
  activeScreen: ScreenId;
  onNavigate: (screen: ScreenId) => void;
  isRunning: boolean;
  watcherStatus: LiveWatcherStatus;
  onToggleRun: () => void;
}

const NAV_ITEMS: { id: ScreenId; label: string }[] = [
  { id: 'home', label: 'Control Panel' },
  { id: 'areas', label: 'Pickup / Drop' },
  { id: 'swipe', label: 'Swipe Zone' },
  { id: 'permissions', label: 'Permissions' },
  { id: 'license', label: 'License' },
];

export const TopBar: React.FC<TopBarProps> = ({
  activeScreen,
  onNavigate,
  isRunning,
  onToggleRun,
}) => {
  return (
    <header className="sticky top-0 z-30 border-b border-[#25303C] bg-[#0F1419]/95 backdrop-blur-md">
      <div className="mx-auto flex max-w-6xl items-center justify-between gap-4 px-4 py-3 sm:gap-8 sm:px-6">
        <button
          type="button"
          onClick={() => onNavigate('home')}
          className="font-display text-lg font-extrabold tracking-[0.14em] text-[#F1F5F9] whitespace-nowrap shrink-0 transition-colors hover:text-[#F59E0B] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#F59E0B]"
        >
          SWIFT<span className="text-[#F59E0B]">GATE</span>
        </button>

        <nav
          aria-label="Primary navigation"
          className="hidden md:flex items-center gap-6 text-sm font-medium"
        >
          {NAV_ITEMS.map((item) => {
            const active = activeScreen === item.id;
            return (
              <button
                key={item.id}
                type="button"
                onClick={() => onNavigate(item.id)}
                className={`relative py-1.5 whitespace-nowrap shrink-0 transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#F59E0B] ${
                  active ? 'text-[#F1F5F9]' : 'text-[#8A99A8] hover:text-[#F1F5F9]'
                }`}
              >
                {item.label}
                {active && (
                  <span className="absolute right-0 bottom-0 left-0 h-0.5 rounded-full bg-[#F59E0B]" />
                )}
              </button>
            );
          })}
        </nav>

        <div className="flex items-center shrink-0">
          <button
            type="button"
            onClick={onToggleRun}
            className={`min-h-[40px] rounded-xl px-4 py-2 text-xs font-bold tracking-wide transition-colors whitespace-nowrap shrink-0 active:scale-[0.97] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#F59E0B] ${
              isRunning
                ? 'bg-[#10B981] text-[#0A0D10] hover:bg-[#34D399]'
                : 'bg-[#EF4444] text-white hover:bg-[#DC2626]'
            }`}
          >
            {isRunning ? 'Active · ON' : 'Paused · OFF'}
          </button>
        </div>
      </div>

      {/* Mobile horizontal tab bar (compact, <= 15% viewport height) */}
      <nav
        aria-label="Mobile navigation"
        className="flex md:hidden items-center gap-1 overflow-x-auto border-t border-[#25303C]/70 px-3 py-1.5"
      >
        {NAV_ITEMS.map((item) => {
          const active = activeScreen === item.id;
          return (
            <button
              key={item.id}
              type="button"
              onClick={() => onNavigate(item.id)}
              className={`min-h-[38px] rounded-lg px-3 py-1.5 text-xs font-semibold whitespace-nowrap shrink-0 transition-colors active:scale-[0.97] ${
                active
                  ? 'bg-[#F59E0B] text-[#0A0D10]'
                  : 'text-[#8A99A8] hover:bg-[#1B232C] hover:text-[#F1F5F9]'
              }`}
            >
              {item.label}
            </button>
          );
        })}
      </nav>
    </header>
  );
};
