import React, { useMemo, useState } from 'react';
import {
  ChevronDown,
  ChevronRight,
  Plus,
  RotateCcw,
  Search,
  Trash2,
} from 'lucide-react';
import {
  ALL_MARKER,
  addCustomLocality,
  getDropSelections,
  getMaxPickupKm,
  getPickupKeywords,
  getPickupSelections,
  removeCustomCity,
  setAllowPickupWhenKmMissing,
  setDropSelections,
  setMaxPickupKm,
  setPickupKeywords,
  setPickupSelections,
  setRejectDropSelections,
  setRejectPickupSelections,
} from '../lib/areaPrefs';
import { loadAllCitiesWithCustom, loadVerifiedCities } from '../lib/locationRepository';
import type { AreaTab, CityLocalitiesMap, SelectionMap } from '../types';

interface AreaPreferenceViewProps {
  onSaved: (message: string) => void;
  onNotify: (message: string) => void;
  onCancel?: () => void;
}

function cloneSelectionMap(src: SelectionMap): Record<string, Set<string>> {
  const out: Record<string, Set<string>> = {};
  for (const [city, list] of Object.entries(src)) {
    out[city] = new Set(list);
  }
  return out;
}

function serializeSelectionMap(src: Record<string, Set<string>>): SelectionMap {
  const out: SelectionMap = {};
  for (const [city, set] of Object.entries(src)) {
    if (set.size > 0) {
      out[city] = Array.from(set);
    }
  }
  return out;
}

function countMapEntries(map: Record<string, Set<string>>): number {
  return Object.keys(map).length;
}

export const AreaPreferenceView: React.FC<AreaPreferenceViewProps> = ({
  onSaved,
  onNotify,
  onCancel,
}) => {
  const verifiedCityNames = useMemo(() => new Set(Object.keys(loadVerifiedCities())), []);
  const [allCities, setAllCities] = useState<CityLocalitiesMap>(() => loadAllCitiesWithCustom());

  const [currentTab, setCurrentTab] = useState<AreaTab>('PICKUP');

  // Accept (A) maps only — Reject (R) removed so users never block orders by mistake
  const [workingPickupA, setWorkingPickupA] = useState<Record<string, Set<string>>>(() =>
    cloneSelectionMap(getPickupSelections())
  );
  const [workingDropA, setWorkingDropA] = useState<Record<string, Set<string>>>(() =>
    cloneSelectionMap(getDropSelections())
  );

  const [keywordsText, setKeywordsText] = useState<string>(() =>
    getPickupKeywords().join(', ')
  );
  const [maxPickupKmText, setMaxPickupKmText] = useState<string>(() => {
    const saved = getMaxPickupKm();
    return saved > 0 ? String(saved) : '';
  });
  const [searchQuery, setSearchQuery] = useState<string>('');
  const [expandedCities, setExpandedCities] = useState<Record<string, boolean>>({});
  const [inlineInputs, setInlineInputs] = useState<Record<string, string>>({});

  // Modals
  const [showResetConfirm, setShowResetConfirm] = useState(false);
  const [deleteFolderCity, setDeleteFolderCity] = useState<string | null>(null);

  const activeAcceptMap = currentTab === 'PICKUP' ? workingPickupA : workingDropA;
  const setActiveAcceptMap = currentTab === 'PICKUP' ? setWorkingPickupA : setWorkingDropA;

  const query = searchQuery.trim().toLowerCase();
  const rawQuery = searchQuery.trim();

  const exactMatchExists = useMemo(() => {
    if (!rawQuery) return true;
    return Object.values(allCities).some((list) =>
      list.some((item) => item.toLowerCase() === rawQuery.toLowerCase())
    );
  }, [allCities, rawQuery]);

  const niceSearchName = useMemo(() => {
    return rawQuery
      .split(/\s+/)
      .filter(Boolean)
      .map((w) => w.charAt(0).toUpperCase() + w.slice(1))
      .join(' ');
  }, [rawQuery]);

  const toggleCityExpanded = (city: string) => {
    setExpandedCities((prev) => ({ ...prev, [city]: !prev[city] }));
  };

  const handleToggleAllCityAccept = (city: string) => {
    const isCurrentlyAll = activeAcceptMap[city]?.has(ALL_MARKER) ?? false;
    setActiveAcceptMap((prev) => {
      const next = { ...prev };
      if (isCurrentlyAll) delete next[city];
      else next[city] = new Set([ALL_MARKER]);
      return next;
    });
  };

  const handleToggleLocalityAccept = (city: string, locality: string) => {
    const hasOwn = activeAcceptMap[city]?.has(locality) ?? false;
    setActiveAcceptMap((prev) => {
      const next = { ...prev };
      const set = new Set(next[city] ?? []);
      if (hasOwn) set.delete(locality);
      else set.add(locality);
      if (set.size === 0) delete next[city];
      else next[city] = set;
      return next;
    });
  };

  const handleAddInlineLocality = (city: string) => {
    const value = (inlineInputs[city] ?? '').trim();
    if (!value) {
      onNotify('Area ka naam likhein');
      return;
    }
    addCustomLocality(city, value);
    setAllCities(loadAllCitiesWithCustom());
    setActiveAcceptMap((prev) => {
      const next = { ...prev };
      const set = new Set(next[city] ?? []);
      set.add(value);
      next[city] = set;
      return next;
    });
    setInlineInputs((prev) => ({ ...prev, [city]: '' }));
    onNotify(`"${value}" (${city}) [A] add aur select ho gaya`);
  };

  const handleQuickAddSearchToCity = (cityName: string) => {
    if (!niceSearchName) return;
    addCustomLocality(cityName, niceSearchName);
    setAllCities(loadAllCitiesWithCustom());
    setActiveAcceptMap((prev) => {
      const next = { ...prev };
      const set = new Set(next[cityName] ?? []);
      set.add(niceSearchName);
      next[cityName] = set;
      return next;
    });
    setSearchQuery('');
    onNotify(`${niceSearchName} (${cityName}) [A] jud gaya. SAVE dabao.`);
  };

  const handleConfirmResetAll = () => {
    setWorkingPickupA({});
    setWorkingDropA({});
    setKeywordsText('');
    setMaxPickupKmText('');
    setPickupSelections({});
    setDropSelections({});
    setRejectPickupSelections({});
    setRejectDropSelections({});
    setPickupKeywords([]);
    setMaxPickupKm(0);
    setAllowPickupWhenKmMissing(true);
    setShowResetConfirm(false);
    onNotify('Sab location aur distance hat gaye');
  };

  const handleConfirmDeleteFolder = () => {
    if (!deleteFolderCity) return;
    removeCustomCity(deleteFolderCity);
    for (const setter of [setWorkingPickupA, setWorkingDropA]) {
      setter((prev) => {
        if (!(deleteFolderCity in prev)) return prev;
        const next = { ...prev };
        delete next[deleteFolderCity];
        return next;
      });
    }
    setAllCities(loadAllCitiesWithCustom());
    onNotify(`"${deleteFolderCity}" hata diya gaya`);
    setDeleteFolderCity(null);
  };

  const handleSave = () => {
    const words = Array.from(
      new Set(
        keywordsText
          .split(/[,;\n]+/)
          .map((s) => s.trim())
          .filter(Boolean)
      )
    );
    const pickupAOut = serializeSelectionMap(workingPickupA);
    setPickupSelections(pickupAOut);
    setPickupKeywords(words);
    const parsedKm = Number(maxPickupKmText.trim().replace(',', '.'));
    const maxKm = Number.isFinite(parsedKm) && parsedKm > 0 ? parsedKm : 0;
    setMaxPickupKm(maxKm);
    setAllowPickupWhenKmMissing(true);

    const hasPickupLoc = Object.keys(pickupAOut).length > 0 || words.length > 0;
    const hasPickupKm = maxKm > 0;

    const dropAOut = serializeSelectionMap(workingDropA);
    setDropSelections(dropAOut);
    setRejectPickupSelections({});
    setRejectDropSelections({});

    if (Object.keys(dropAOut).length === 0) {
      onSaved('Dhyan dein: Drop (A) set kiye bina koi bhi order auto-accept nahi hoga');
    } else if (!hasPickupLoc && !hasPickupKm) {
      onSaved('Saved! Pickup: Kahin se bhi aur kitni bhi door se uthega');
    } else {
      onSaved('Saved (Accept & Distance rules updated)');
    }
  };

  const pickupACount = countMapEntries(workingPickupA);
  const dropACount = countMapEntries(workingDropA);
  const parsedPreviewKm = Number(maxPickupKmText.trim().replace(',', '.'));
  const activeMaxKm = Number.isFinite(parsedPreviewKm) && parsedPreviewKm > 0 ? parsedPreviewKm : 0;
  const hasPickupLocInput = pickupACount > 0 || keywordsText.trim().length > 0;

  return (
    <div className="mx-auto max-w-4xl px-4 py-6 sm:px-6">
      {/* Header */}
      <div className="mb-5 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 className="font-display text-2xl font-bold text-white">Pickup / Drop Set Karein</h1>
          <p className="mt-1 text-sm text-[#8A99A8]">
            Jis location ka order uthana hai uske aage{' '}
            <span className="font-bold text-[#34D399]">A (Accept)</span> dabayein
          </p>
          <p className="font-mono-tabular mt-1 text-xs text-[#CBD5E1]">
            Pickup:{' '}
            {!hasPickupLocInput && activeMaxKm <= 0
              ? 'Kahin se bhi (Any KM)'
              : `${hasPickupLocInput ? `${pickupACount} A` : 'Any Location'}${activeMaxKm > 0 ? ` · <= ${activeMaxKm} km` : ''}`}
            <span aria-hidden="true"> · </span>
            Drop: {dropACount} A
          </p>
        </div>
        {onCancel && (
          <button
            type="button"
            onClick={onCancel}
            className="min-h-[40px] rounded-lg border border-[#2E3B4A] px-4 py-2 text-xs font-medium text-[#CBD5E1] hover:bg-white/5 hover:text-white"
          >
            Wapas Jayein
          </button>
        )}
      </div>

      {/* PICKUP / DROP Tabs */}
      <div className="mb-4 grid grid-cols-2 gap-2 rounded-xl bg-[#141A21] p-1.5">
        <button
          type="button"
          onClick={() => setCurrentTab('PICKUP')}
          className={`min-h-[44px] rounded-lg text-sm font-bold tracking-wide transition-colors ${
            currentTab === 'PICKUP'
              ? 'bg-[#10B981] text-[#0A0D10]'
              : 'text-[#8A99A8] hover:text-white'
          }`}
        >
          PICKUP
        </button>
        <button
          type="button"
          onClick={() => setCurrentTab('DROP')}
          className={`min-h-[44px] rounded-lg text-sm font-bold tracking-wide transition-colors ${
            currentTab === 'DROP'
              ? 'bg-[#10B981] text-[#0A0D10]'
              : 'text-[#8A99A8] hover:text-white'
          }`}
        >
          DROP
        </button>
      </div>

      {/* Search bar */}
      <div className="relative mb-3">
        <Search className="pointer-events-none absolute top-1/2 left-3.5 h-4 w-4 -translate-y-1/2 text-[#8A99A8]" />
        <input
          type="text"
          value={searchQuery}
          onChange={(e) => setSearchQuery(e.target.value)}
          placeholder="Location / sector search ya type karein"
          className="h-12 w-full rounded-lg border border-[#25303C] bg-[#1B232C] pr-4 pl-10 text-sm text-white placeholder-[#A8B5C2] focus:border-[#10B981] focus:outline-none"
        />
      </div>

      {/* Unified Pickup Filter Box (KM + Khaas Naam + Niche Location) */}
      {currentTab === 'PICKUP' && (
        <div className="mb-4 space-y-3 rounded-xl border border-[#25303C] bg-[#141A21] p-4">
          <div>
            <p className="text-xs font-semibold text-[#34D399]">
              Pickup Filter (KM + Khaas Naam + Niche Location) — sab ek jagah:
            </p>
            <p className="mt-0.5 text-[11px] text-[#CBD5E1]">
              Location set ho to location se, KM set ho to KM meter se, aur dono khaali hon to Pickup kahin se bhi aur kitni bhi door se uth sakta hai.
            </p>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <input
              type="number"
              min="0"
              step="0.1"
              value={maxPickupKmText}
              onChange={(e) => setMaxPickupKmText(e.target.value)}
              placeholder="Pickup Max KM (jaise: 2, 3 ya 3.5 — khaali = koi limit nahi)"
              className="font-mono-tabular h-10 min-w-[160px] flex-1 rounded-lg border border-[#25303C] bg-[#1B232C] px-3 text-sm text-white placeholder-[#8A99A8] focus:border-[#10B981] focus:outline-none"
            />
            <button
              type="button"
              onClick={() => setMaxPickupKmText('')}
              className={`h-10 rounded-lg border px-3 text-xs font-bold transition-colors ${
                activeMaxKm <= 0
                  ? 'border-[#F87171] bg-[#EF4444] text-white'
                  : 'border-[#2E3B4A] bg-[#1B232C] text-[#CBD5E1] hover:text-white'
              }`}
            >
              OFF
            </button>
            {[0.5, 0.6, 1, 2, 3, 5].map((km) => (
              <button
                key={km}
                type="button"
                onClick={() => setMaxPickupKmText(String(km))}
                className={`h-10 rounded-lg border px-3 text-xs font-bold transition-colors ${
                  activeMaxKm === km
                    ? 'border-[#34D399] bg-[#10B981] text-[#0A0D10]'
                    : 'border-[#2E3B4A] bg-[#1B232C] text-[#CBD5E1] hover:text-white'
                }`}
              >
                {km}km
              </button>
            ))}
          </div>

          <input
            type="text"
            value={keywordsText}
            onChange={(e) => setKeywordsText(e.target.value)}
            placeholder="Khaas jagah ke naam (jaise: Mote Lala, Gurudwara, Lal Qila, Metro)"
            className="h-10 w-full rounded-lg border border-[#25303C] bg-[#1B232C] px-3 text-sm text-white placeholder-[#A8B5C2] focus:border-[#10B981] focus:outline-none"
          />

          {activeMaxKm > 0 && dropACount === 0 && (
            <p className="text-xs font-semibold text-[#F59E0B]">
              Dhyan dein: DROP tab me kam se kam 1 Drop area (A) select karein, warna koi order nahi uthega.
            </p>
          )}
        </div>
      )}

      {/* Quick-add unmatched query to any city with A */}
      {rawQuery && !exactMatchExists && (
        <div className="mb-4 rounded-xl border border-[#F59E0B]/30 bg-[#141A21] p-3.5">
          <p className="mb-2.5 text-sm text-[#F59E0B]">
            &ldquo;{niceSearchName}&rdquo; list me pura nahi mila? Kis city me Accept (A) ke saath jodna hai:
          </p>
          <div className="flex flex-wrap gap-2">
            {Object.keys(allCities).map((cityName) => (
              <div
                key={cityName}
                className="flex items-center gap-1 rounded-lg border border-[#25303C] bg-[#1B232C] p-1"
              >
                <span className="px-2 text-xs font-medium text-white">{cityName}</span>
                <button
                  type="button"
                  onClick={() => handleQuickAddSearchToCity(cityName)}
                  className="min-h-[30px] rounded bg-[#10B981] px-2.5 text-xs font-bold text-[#0A0D10] hover:bg-[#059669]"
                >
                  +A
                </button>
              </div>
            ))}
          </div>
        </div>
      )}

      {/* City Accordions */}
      <div className="space-y-2">
        {Object.entries(allCities).map(([city, allLocalities]) => {
          const cityMatchesQuery = city.toLowerCase().includes(query);
          const localities = !query
            ? allLocalities
            : allLocalities.filter(
                (loc) => cityMatchesQuery || loc.toLowerCase().includes(query)
              );

          if (query && localities.length === 0 && !cityMatchesQuery) {
            return null;
          }

          const acceptSet = activeAcceptMap[city] ?? new Set<string>();
          const isAllA = acceptSet.has(ALL_MARKER);
          const isExpanded = Boolean(expandedCities[city]) || Boolean(query);
          const isCustomFolder = !verifiedCityNames.has(city);

          const countA = isAllA ? allLocalities.length : acceptSet.size;

          return (
            <div
              key={city}
              className="overflow-hidden rounded-xl border border-[#25303C] bg-[#141A21]"
            >
              <div className="flex flex-wrap items-center justify-between gap-2 px-3 py-2.5 sm:px-4">
                <button
                  type="button"
                  onClick={() => toggleCityExpanded(city)}
                  className="flex min-h-[40px] flex-1 items-center gap-2 text-left text-base font-semibold text-white"
                >
                  {isExpanded ? (
                    <ChevronDown className="h-4 w-4 shrink-0 text-[#8A99A8]" />
                  ) : (
                    <ChevronRight className="h-4 w-4 shrink-0 text-[#8A99A8]" />
                  )}
                  <span className="truncate">{city}</span>
                  <span className="font-mono-tabular text-xs font-normal text-[#8A99A8]">
                    ({localities.length})
                    {countA > 0 ? ` · ${countA} A` : ''}
                  </span>
                </button>

                {/* City-level All A box */}
                <div className="flex items-center gap-1.5">
                  <span className="mr-1 hidden text-[11px] text-[#8A99A8] sm:inline">All:</span>
                  <button
                    type="button"
                    onClick={() => handleToggleAllCityAccept(city)}
                    title={`All ${city} — Accept (A)`}
                    className={`flex h-9 min-w-[40px] items-center justify-center rounded-lg border px-2.5 text-xs font-bold transition-colors ${
                      isAllA
                        ? 'border-[#34D399] bg-[#10B981] text-[#0A0D10]'
                        : 'border-[#2E3B4A] bg-[#1B232C] text-[#CBD5E1] hover:border-[#10B981] hover:text-white'
                    }`}
                  >
                    A
                  </button>

                  {isCustomFolder && (
                    <button
                      type="button"
                      onClick={() => setDeleteFolderCity(city)}
                      aria-label={`${city} folder hatayein`}
                      className="ml-1 flex h-9 w-9 items-center justify-center rounded-lg border border-[#F87171]/30 bg-[#F87171]/10 text-[#F87171] hover:bg-[#F87171]/20"
                    >
                      <Trash2 className="h-4 w-4" />
                    </button>
                  )}
                </div>
              </div>

              {isExpanded && (
                <div className="border-t border-[#25303C] bg-[#171717] px-3 py-3 sm:px-4">
                  {/* Inline Add Custom Area with +A */}
                  <div className="mb-3 flex gap-2">
                    <input
                      type="text"
                      value={inlineInputs[city] ?? ''}
                      onChange={(e) =>
                        setInlineInputs((prev) => ({ ...prev, [city]: e.target.value }))
                      }
                      onKeyDown={(e) => {
                        if (e.key === 'Enter') {
                          e.preventDefault();
                          handleAddInlineLocality(city);
                        }
                      }}
                      placeholder="Naya area/sector likhein"
                      className="h-10 flex-1 rounded-lg border border-[#25303C] bg-[#1B232C] px-3 text-sm text-white placeholder-[#8A99A8] focus:border-[#10B981] focus:outline-none"
                    />
                    <button
                      type="button"
                      onClick={() => handleAddInlineLocality(city)}
                      className="flex min-h-[40px] items-center gap-1 rounded-lg bg-[#10B981] px-3 text-xs font-bold text-[#0A0D10] hover:bg-[#059669]"
                    >
                      <Plus className="h-3.5 w-3.5" />
                      <span>A</span>
                    </button>
                  </div>

                  {/* Localities grid — Accept (A) box only */}
                  <div className="grid max-h-[380px] grid-cols-1 gap-1.5 overflow-y-auto pr-1 sm:grid-cols-2 lg:grid-cols-3">
                    {localities.map((locality) => {
                      const ownA = acceptSet.has(locality);
                      const activeA = isAllA || ownA;

                      const rowSurface = activeA
                        ? 'border-[#34D399]/60 bg-[#163529] text-white'
                        : 'border-transparent bg-[#171E26] text-[#E0E0E0]';

                      return (
                        <div
                          key={locality}
                          className={`flex min-h-[44px] items-center justify-between gap-2 rounded-lg border px-2.5 py-1.5 text-xs transition-colors ${rowSurface}`}
                        >
                          <span className="truncate font-medium">{locality}</span>

                          <div className="flex shrink-0 items-center gap-1.5">
                            <button
                              type="button"
                              disabled={isAllA && !ownA}
                              onClick={() => handleToggleLocalityAccept(city, locality)}
                              aria-label={`${locality} Accept (A)`}
                              aria-pressed={activeA}
                              className={`flex h-10 w-10 touch-manipulation select-none items-center justify-center rounded-md border text-xs font-bold transition-colors ${
                                activeA
                                  ? 'border-[#34D399] bg-[#10B981] text-[#0A0D10]'
                                  : 'border-[#2E3B4A] bg-[#161616] text-[#8A99A8] hover:border-[#10B981] hover:text-white'
                              } ${isAllA && !ownA ? 'opacity-65' : ''}`}
                            >
                              A
                            </button>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                </div>
              )}
            </div>
          );
        })}
      </div>

      {/* Bottom Action Bar */}
      <div className="mt-6 flex flex-col gap-3 sm:flex-row">
        <button
          type="button"
          onClick={() => setShowResetConfirm(true)}
          className="flex min-h-[48px] flex-1 items-center justify-center gap-2 rounded-xl border border-[#EF4444]/50 bg-[#EF4444]/15 px-4 py-3 text-sm font-bold text-[#F87171] transition-colors hover:bg-[#EF4444]/25"
        >
          <RotateCcw className="h-4 w-4" />
          <span>SAB LOCATION RESET (sab hata do)</span>
        </button>

        <button
          type="button"
          onClick={handleSave}
          className="flex min-h-[48px] flex-1 items-center justify-center rounded-xl bg-[#10B981] px-6 py-3 text-sm font-bold tracking-wide text-[#0A0D10] transition-colors hover:bg-[#059669]"
        >
          SAVE
        </button>
      </div>

      {/* Modal: Reset All Confirmation */}
      {showResetConfirm && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/75 p-4">
          <div className="w-full max-w-md rounded-2xl border border-[#2E3B4A] bg-[#141A21] p-6">
            <h2 className="font-display text-lg font-bold text-white">Sab location hatao?</h2>
            <p className="mt-2 text-sm text-[#CBD5E1]">
              Pickup (A), Drop (A) aur khaas naam sab hat jayenge. Naya Drop (A) set karne tak koi order auto-accept nahi hoga.
            </p>
            <div className="mt-6 flex justify-end gap-3">
              <button
                type="button"
                onClick={() => setShowResetConfirm(false)}
                className="min-h-[40px] rounded-lg px-4 py-2 text-sm font-medium text-[#CBD5E1] hover:bg-white/5"
              >
                Nahi
              </button>
              <button
                type="button"
                onClick={handleConfirmResetAll}
                className="min-h-[40px] rounded-lg bg-[#EF4444] px-4 py-2 text-sm font-bold text-white hover:bg-[#DC2626]"
              >
                Haan, sab hatao
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Modal: Delete Custom Folder Confirmation */}
      {deleteFolderCity && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/75 p-4">
          <div className="w-full max-w-md rounded-2xl border border-[#2E3B4A] bg-[#141A21] p-6">
            <h2 className="font-display text-lg font-bold text-white">
              &ldquo;{deleteFolderCity}&rdquo; folder hatayein?
            </h2>
            <p className="mt-2 text-sm text-[#CBD5E1]">
              Is poore folder ki sab jagah hat jayengi. Agar ye select kiya hua hai, to wo bhi hat jayega.
            </p>
            <div className="mt-6 flex justify-end gap-3">
              <button
                type="button"
                onClick={() => setDeleteFolderCity(null)}
                className="min-h-[40px] rounded-lg px-4 py-2 text-sm font-medium text-[#CBD5E1] hover:bg-white/5"
              >
                Nahi
              </button>
              <button
                type="button"
                onClick={handleConfirmDeleteFolder}
                className="min-h-[40px] rounded-lg bg-[#EF4444] px-4 py-2 text-sm font-bold text-white hover:bg-[#DC2626]"
              >
                Haan, hatao
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
