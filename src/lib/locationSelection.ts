import type { WeatherApiResponse } from "$lib/forecast";
import { FORECAST_CACHE_TTL_MS } from "$lib/weatherForecastCache";

/**
 * The location the home page shows: the device's current location, or a place
 * the user searched for or picked from favorites. Exactly one is selected at a
 * time, and every forecast load belongs to the selection that started it.
 */
export type LocationSelection = { kind: "current" } | { kind: "place"; query: string };

export const CURRENT_LOCATION: LocationSelection = { kind: "current" };

export function selectionKey(sel: LocationSelection): string {
  return sel.kind === "current" ? "current" : `place:${sel.query.trim().toLowerCase()}`;
}

export function isSameSelection(a: LocationSelection | null, b: LocationSelection | null): boolean {
  if (!a || !b) return a === b;
  return selectionKey(a) === selectionKey(b);
}

const SELECTION_STORAGE_KEY = "weatherApp.selection.v1";

/**
 * Persisted next to the forecast cache, so that a fresh launch knows which
 * location the cached forecast is for. The favorite star and the refresh
 * button act on that location while the device is still being located.
 */
export function readPersistedSelection(): LocationSelection | null {
  if (typeof localStorage === "undefined") return null;
  try {
    const o = JSON.parse(localStorage.getItem(SELECTION_STORAGE_KEY) ?? "null");
    if (o?.kind === "current") return CURRENT_LOCATION;
    if (o?.kind === "place" && typeof o.query === "string") return { kind: "place", query: o.query };
  } catch {
    /* corrupt value: treat as unknown */
  }
  return null;
}

/**
 * For a cached forecast saved without a persisted selection. Current-location
 * forecasts are fetched with a "lat,lon" query, and searches use place names.
 */
export function selectionFromCachedQuery(query: string): LocationSelection {
  return /^\s*-?\d+(\.\d+)?\s*,\s*-?\d+(\.\d+)?\s*$/.test(query)
    ? CURRENT_LOCATION
    : { kind: "place", query };
}

export function persistSelection(sel: LocationSelection): void {
  if (typeof localStorage === "undefined") return;
  try {
    localStorage.setItem(SELECTION_STORAGE_KEY, JSON.stringify(sel));
  } catch {
    /* quota / private mode */
  }
}

/*
 * Session state. Module scope persists while the home page is unmounted and
 * remounted during navigation, and resets when the app process restarts.
 */

let sessionSelection: LocationSelection | null = null;

export function getSessionSelection(): LocationSelection | null {
  return sessionSelection;
}

export function setSessionSelection(sel: LocationSelection): void {
  sessionSelection = sel;
}

export type SessionForecast = {
  query: string;
  response: WeatherApiResponse;
  savedAt: number;
};

/**
 * Forecasts loaded this session, by selection key, so switching back to a
 * location shows its forecast at once. Kept in memory only, because a 10-day
 * hourly forecast is large and localStorage holds only a few megabytes.
 */
const sessionForecasts = new Map<string, SessionForecast>();
const MAX_SESSION_FORECASTS = 10;

export function getSessionForecast(sel: LocationSelection): SessionForecast | undefined {
  return sessionForecasts.get(selectionKey(sel));
}

export function setSessionForecast(sel: LocationSelection, query: string, response: WeatherApiResponse): void {
  const key = selectionKey(sel);
  sessionForecasts.delete(key);
  sessionForecasts.set(key, { query, response, savedAt: Date.now() });
  while (sessionForecasts.size > MAX_SESSION_FORECASTS) {
    const oldest = sessionForecasts.keys().next().value;
    if (oldest === undefined) break;
    sessionForecasts.delete(oldest);
  }
}

export function isSessionForecastFresh(entry: SessionForecast): boolean {
  return Date.now() - entry.savedAt < FORECAST_CACHE_TTL_MS;
}
