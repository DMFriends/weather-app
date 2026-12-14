<script lang="ts">
    import { Geolocation } from "@capacitor/geolocation";
    import type { CitySearchSuggestion } from "$lib/citySearchSuggestions";
    import LocationSearch from "$lib/components/LocationSearch.svelte";
    import {
      favoriteFromSuggestion,
      favoriteFromWeatherLocation,
      matchesFavoriteLocation,
      readFavoriteLocations,
      removeFavoriteLocation,
      syncFavoriteWithWeatherLocation,
      toggleFavoriteLocation,
      type FavoriteLocation,
    } from "$lib/favoriteLocations";
    import { fetchWeatherForecast } from "$lib/weatherForecastApi";
    import { readForecastCache, writeForecastCache } from "$lib/weatherForecastCache";
    import { persistAndroidNotificationTempPreference, syncWeatherNotification } from "$lib/weatherNotification";
    import { syncAlertNotifications } from "$lib/weatherAlertNotifications";
    import {
      buildDaily,
      buildHourly,
      currentPrecipChanceFromHourly,
      formatTempPrecise,
      formatWindSpeed,
      getRelevantAlerts,
      loadInitialTempUnit,
      TEMP_UNIT_STORAGE_KEY,
      type DailyForecast,
      type HourlyForecast,
      type TempUnit,
      type WeatherApiResponse,
    } from "$lib/forecast";
    import {
      androidBackgroundNeedsPrompt,
      persistAndroidBackgroundLocationDismiss,
      requestAndroidBackgroundLocation,
    } from "$lib/androidBackgroundLocation";
    import {
      isBootstrapped,
      markBootstrapped,
      registerHomeRefresh,
      unregisterHomeRefresh,
    } from "$lib/sessionState";
    import {
      CURRENT_LOCATION,
      getSessionForecast,
      getSessionSelection,
      isSameSelection,
      isSessionForecastFresh,
      persistSelection,
      readPersistedSelection,
      selectionFromCachedQuery,
      setSessionForecast,
      setSessionSelection,
      type LocationSelection,
    } from "$lib/locationSelection";
    import { onDestroy, onMount } from "svelte";

    function haversineMeters(lat1: number, lon1: number, lat2: number, lon2: number) {
      const R = 6371000;
      const toRad = (d: number) => (d * Math.PI) / 180;
      const dLat = toRad(lat2 - lat1);
      const dLon = toRad(lon2 - lon1);
      const a =
        Math.sin(dLat / 2) ** 2 +
        Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLon / 2) ** 2;
      return R * (2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a)));
    }

    function buildHourlyAndDaily(resp: WeatherApiResponse) {
      hourly = buildHourly(resp);
      daily = buildDaily(resp);
      currentPrecipChancePct = currentPrecipChanceFromHourly(
        hourly,
        resp.current?.last_updated_epoch
      );
    }

    let data: WeatherApiResponse | null = $state(null);
    /** The query that produced `data`. */
    let currentQuery: string | null = $state(null);
    let hourly: HourlyForecast[] = $state([]);
    let daily: DailyForecast[] = $state([]);
    let currentPrecipChancePct: number | null = $state(null);
    /** The location the user asked for. While it loads, the page can still show another one. */
    let selection: LocationSelection | null = $state(null);
    /** The location that `data` is for. */
    let shownSelection: LocationSelection | null = $state(null);
    /** "locating" waits for a GPS fix; "loading" waits for the forecast API. */
    let loadStatus: "idle" | "locating" | "loading" = $state("idle");
    let error = $state("");
    let tempUnit: TempUnit = $state(loadInitialTempUnit());
    /** Last snapshot for the ongoing weather notification; posting is gated by {@link notificationSyncEnabled}. */
    let notificationPayload: { weather: WeatherApiResponse; precipPct: number | null } | null =
      $state(null);
    /** True after a forecast apply with {@link applyForecastResponse} `notify: true` this session. */
    let notificationSyncEnabled = $state(false);

    let alertCount = $derived(getRelevantAlerts(data).length);

    $effect(() => {
      if (typeof localStorage === "undefined") return;
      localStorage.setItem(TEMP_UNIT_STORAGE_KEY, tempUnit);
      void persistAndroidNotificationTempPreference(tempUnit);
    });

    $effect(() => {
      const p = notificationPayload;
      const u = tempUnit;
      if (!p || !notificationSyncEnabled) return;
      void syncWeatherNotification(p.weather, p.precipPct, u);
    });

    let favorites: FavoriteLocation[] = $state(readFavoriteLocations());
    let searchOpen = $state(false);

    function isLatLonFavorite(lat: number, lon: number, query?: string): boolean {
      return matchesFavoriteLocation(favorites, { lat, lon, query });
    }

    let isCurrentFavorite = $derived.by(() => {
      const d = data;
      if (!d) return false;
      return matchesFavoriteLocation(favorites, {
        lat: d.location.lat,
        lon: d.location.lon,
        query: currentQuery ?? undefined,
        nearbyName: shownSelection?.kind === "current" ? d.location.name : undefined,
      });
    });

    let locationWatchId: string | undefined;
    let lastWatchLat: number | null = null;
    let lastWatchLon: number | null = null;
    let lastWatchFetchAt = 0;

    /**
     * Owned by the current selection. Selecting another location or unmounting
     * the page aborts it, and every async step checks it before it changes the
     * page, so a slow load for an old selection can never replace a newer one.
     */
    let activeLoad: AbortController | undefined;

    let bgLocPromptOpen = $state(false);
    let bgPromptOfferedThisSession = $state(false);
    let bgConsentBusy = $state(false);

    // Horizontal accuracy (meters). Prefer GPS-class fixes but accept network/cached sooner.
    // 250 m is well within what a city/area-level forecast needs, and lets the watch
    // resolve on the first or second callback instead of holding out for a tight GPS lock.
    const PRECISE_TARGET_M = 250;
    const PRECISE_ACCEPTABLE_M = 800;
    /** Ignore readings worse than this when precise is granted. */
    const PRECISE_CANDIDATE_MAX_M = 3_000;

    const APPROX_TARGET_M = 10_000;
    const APPROX_ACCEPTABLE_M = 25_000;
    const APPROX_MAX_M = 150_000;

    type GeoPrecisionMode = "precise" | "approximate";

    type GeoPosition = Awaited<ReturnType<typeof Geolocation.getCurrentPosition>>;

    type PositionStrategy = {
      enableHighAccuracy: boolean;
      /** Android: allow network/cell path when GPS is slow to warm up. */
      enableLocationFallback: boolean;
      /** Reuse a recent platform fix instead of always cold-starting GPS. */
      maximumAgeMs: number;
      targetM: number;
      acceptableM: number;
      maxM: number;
      /** Accept an "acceptable" fix immediately if it lands within this window (i.e. a cached platform fix). */
      instantAcceptWindowMs: number;
      initialWaitMs: number;
      maxWaitMs: number;
    };

    function strategyForPrecisionMode(mode: GeoPrecisionMode): PositionStrategy {
      if (mode === "approximate") {
        return {
          enableHighAccuracy: false,
          enableLocationFallback: true,
          maximumAgeMs: 120_000,
          targetM: APPROX_TARGET_M,
          acceptableM: APPROX_ACCEPTABLE_M,
          maxM: APPROX_MAX_M,
          instantAcceptWindowMs: 1_000,
          initialWaitMs: 1_500,
          maxWaitMs: 12_000,
        };
      }
      return {
        enableHighAccuracy: true,
        enableLocationFallback: true,
        maximumAgeMs: 90_000,
        targetM: PRECISE_TARGET_M,
        acceptableM: PRECISE_ACCEPTABLE_M,
        maxM: PRECISE_CANDIDATE_MAX_M,
        instantAcceptWindowMs: 1_200,
        initialWaitMs: 2_000,
        maxWaitMs: 10_000,
      };
    }

    /**
     * True when fine/precise location is not granted — coarse / approximate path only.
     */
    async function useApproximateLocationStrategy(): Promise<boolean> {
      try {
        const p = await Geolocation.checkPermissions();
        return p.location !== "granted";
      } catch {
        return false;
      }
    }

    async function desiredPrecisionMode(): Promise<GeoPrecisionMode> {
      return (await useApproximateLocationStrategy()) ? "approximate" : "precise";
    }

    /**
     * Stream fixes and return the best within deadlines. Uses watchPosition when
     * available; network fallback and maximumAge allow a fast first fix when GPS is cold.
     */
    async function getInitialPositionWithStrategy(mode: GeoPrecisionMode): Promise<GeoPosition> {
      const s = strategyForPrecisionMode(mode);

      return await new Promise<GeoPosition>((resolve, reject) => {
        const startedAt = Date.now();
        let best: GeoPosition | null = null;
        let watchId: string | undefined;
        let settled = false;
        let initialTimer: ReturnType<typeof setTimeout> | undefined;
        let overallTimer: ReturnType<typeof setTimeout> | undefined;

        const cleanup = () => {
          if (initialTimer) clearTimeout(initialTimer);
          if (overallTimer) clearTimeout(overallTimer);
          if (watchId) {
            const id = watchId;
            watchId = undefined;
            Geolocation.clearWatch({ id }).catch(() => {});
          }
        };

        const finish = (pos: GeoPosition) => {
          if (settled) return;
          settled = true;
          cleanup();
          resolve(pos);
        };

        const fail = (err: unknown) => {
          if (settled) return;
          settled = true;
          cleanup();
          reject(err);
        };

        (async () => {
          try {
            watchId = await Geolocation.watchPosition(
              {
                enableHighAccuracy: s.enableHighAccuracy,
                maximumAge: s.maximumAgeMs,
                timeout: s.maxWaitMs,
                enableLocationFallback: s.enableLocationFallback,
              },
              (position, err) => {
                if (err || !position) return;
                const acc = position.coords.accuracy;
                if (!Number.isFinite(acc) || acc > s.maxM) return;
                if (!best || acc < best.coords.accuracy) best = position;
                if (acc <= s.targetM) {
                  finish(position);
                  return;
                }
                // A good-enough fix that arrives almost instantly is a cached platform
                // fix; take it now rather than waiting out initialWaitMs for a tighter lock.
                if (acc <= s.acceptableM && Date.now() - startedAt <= s.instantAcceptWindowMs) {
                  finish(position);
                }
              }
            );
            // A fix can settle the promise before watchPosition returns its id,
            // and cleanup() cannot clear a watch without an id.
            if (settled && watchId) {
              const id = watchId;
              watchId = undefined;
              Geolocation.clearWatch({ id }).catch(() => {});
            }
          } catch {
            try {
              const pos = await Geolocation.getCurrentPosition({
                enableHighAccuracy: s.enableHighAccuracy,
                maximumAge: s.maximumAgeMs,
                timeout: s.maxWaitMs,
                enableLocationFallback: s.enableLocationFallback,
              });
              if (
                Number.isFinite(pos.coords.accuracy) &&
                pos.coords.accuracy <= s.maxM
              ) {
                finish(pos);
              } else {
                fail(new Error("Location accuracy too low"));
              }
            } catch (err2) {
              fail(err2);
            }
          }
        })();

        initialTimer = setTimeout(() => {
          if (best && best.coords.accuracy <= s.acceptableM) finish(best);
        }, s.initialWaitMs);

        overallTimer = setTimeout(() => {
          if (mode === "approximate") {
            if (best) finish(best);
            else fail(new Error("Timed out waiting for an accurate location"));
            return;
          }
          if (best && Number.isFinite(best.coords.accuracy) && best.coords.accuracy <= s.acceptableM) {
            finish(best);
            return;
          }
          fail(new Error("Timed out waiting for an accurate location"));
        }, s.maxWaitMs);
      });
    }

    /**
     * Fine permission → prefer high-accuracy GPS but accept network/cached fixes under deadlines.
     * Approximate OS setting → coarse pipeline only.
     */
    async function getAccurateInitialPosition(): Promise<GeoPosition> {
      const mode = await desiredPrecisionMode();
      return await getInitialPositionWithStrategy(mode);
    }

    async function clearWatchQuietly(id: string) {
      try {
        await Geolocation.clearWatch({ id });
      } catch {
        /* clearWatch may be unavailable on web */
      }
    }

    async function stopGpsWatch() {
      if (!locationWatchId) return;
      const id = locationWatchId;
      locationWatchId = undefined;
      await clearWatchQuietly(id);
      lastWatchLat = null;
      lastWatchLon = null;
    }

    /** Refreshes the current-location forecast when the device moves, until `load` is aborted. */
    async function startGpsWatch(initialLat: number, initialLon: number, load: AbortController) {
      await stopGpsWatch();
      if (load.signal.aborted) return;
      lastWatchLat = initialLat;
      lastWatchLon = initialLon;
      lastWatchFetchAt = Date.now();

      const mode = await desiredPrecisionMode();
      const s = strategyForPrecisionMode(mode);

      try {
        const watchId = await Geolocation.watchPosition(
          {
            enableHighAccuracy: s.enableHighAccuracy,
            timeout: mode === "precise" ? 40000 : 25000,
            maximumAge: mode === "precise" ? 0 : 10000,
            interval: 30000,
            minimumUpdateInterval: 25000,
            enableLocationFallback: s.enableLocationFallback,
          },
          async (position, err) => {
            if (err || !position || load.signal.aborted) return;
            // Reject fixes worse than our ceiling so one wildly uncertain reading
            // does not jump the forecast to the wrong area.
            const acc = position.coords.accuracy;
            if (!Number.isFinite(acc) || acc > s.maxM) return;
            const lat = position.coords.latitude;
            const lon = position.coords.longitude;
            if (lastWatchLat === null || lastWatchLon === null) {
              lastWatchLat = lat;
              lastWatchLon = lon;
              return;
            }
            const movedM = haversineMeters(lastWatchLat, lastWatchLon, lat, lon);
            const now = Date.now();
            // Require movement to clearly exceed reported uncertainty so GPS
            // jitter around a stationary user doesn't trigger a refetch.
            if (movedM < Math.max(900, acc * 2)) return;
            if (now - lastWatchFetchAt < 50000) return;

            lastWatchFetchAt = now;
            lastWatchLat = lat;
            lastWatchLon = lon;

            try {
              const q = `${lat},${lon}`;
              const resp = await fetchWeatherForecast(q, { signal: load.signal });
              if (load.signal.aborted) return;
              commitForecast(CURRENT_LOCATION, q, resp);
            } catch (e) {
              if (!load.signal.aborted) console.error(e);
            }
          }
        );
        // Registration is async, so the selection can change before it finishes.
        // stopGpsWatch cannot clear a watch that has no id yet, so clear it here.
        if (load.signal.aborted) {
          await clearWatchQuietly(watchId);
          return;
        }
        locationWatchId = watchId;
      } catch (e) {
        console.error(e);
      }
    }

    /** After foreground GPS succeeds, optionally offer ACCESS_BACKGROUND_LOCATION (Android Q+). */
    async function maybeOfferAndroidBackgroundLocation() {
      if (bgPromptOfferedThisSession) return;
      bgPromptOfferedThisSession = true;
      try {
        if (await androidBackgroundNeedsPrompt()) bgLocPromptOpen = true;
      } catch {
        /* native plugin unavailable or web — ignore */
      }
    }

    /** While the rationale sheet is visible, hide it if Settings granted “Always”. */
    async function closeBgPromptIfGranted() {
      if (!bgLocPromptOpen) return;
      try {
        if (!(await androidBackgroundNeedsPrompt())) bgLocPromptOpen = false;
      } catch {
        /* ignore */
      }
    }

    async function confirmBackgroundLocationPrompt() {
      bgConsentBusy = true;
      try {
        await requestAndroidBackgroundLocation();
      } catch (e) {
        console.error(e);
      } finally {
        bgConsentBusy = false;
      }
      try {
        if (!(await androidBackgroundNeedsPrompt())) {
          bgLocPromptOpen = false;
          return;
        }
      } catch {
        /* noop */
      }
      persistAndroidBackgroundLocationDismiss();
      bgLocPromptOpen = false;
    }

    function declineBackgroundLocationPrompt() {
      persistAndroidBackgroundLocationDismiss();
      bgLocPromptOpen = false;
    }

    /**
     * Layout invokes when the native app resumes from background. Resuming must
     * not auto-trigger the current-location fetch (that only happens on a fresh
     * launch), so this only runs lightweight housekeeping. The active GPS watch
     * started on the initial load keeps the forecast current as the user moves.
     */
    async function onAppResumed() {
      await closeBgPromptIfGranted();
    }

    function applyForecastResponse(
      resp: WeatherApiResponse,
      query: string,
      opts?: { notify?: boolean }
    ) {
      data = resp;
      currentQuery = query;
      buildHourlyAndDaily(resp);
      notificationPayload = { weather: resp, precipPct: currentPrecipChancePct };
      const notify = opts?.notify ?? true;
      if (notify) {
        notificationSyncEnabled = true;
        void syncAlertNotifications(getRelevantAlerts(resp), resp.location);
      }
    }

    function clearForecast() {
      data = null;
      shownSelection = null;
      currentQuery = null;
      notificationPayload = null;
      notificationSyncEnabled = false;
      hourly = [];
      daily = [];
      currentPrecipChancePct = null;
    }

    /**
     * Shows a forecast for `sel` and saves it to the persisted cache, which the
     * hourly, daily and alerts pages read. `entry.savedAt` is kept so that an
     * older forecast does not look fresh to those pages.
     */
    function showForecast(
      sel: LocationSelection,
      entry: { query: string; response: WeatherApiResponse; savedAt: number },
      opts?: { notify?: boolean }
    ) {
      writeForecastCache(entry.query, entry.response, entry.savedAt);
      persistSelection(sel);
      shownSelection = sel;
      applyForecastResponse(entry.response, entry.query, opts);
    }

    function commitForecast(sel: LocationSelection, query: string, resp: WeatherApiResponse) {
      setSessionForecast(sel, query, resp);
      if (sel.kind === "place") {
        syncFavoriteWithWeatherLocation(query, resp.location);
        refreshFavorites();
      }
      showForecast(sel, { query, response: resp, savedAt: Date.now() });
    }

    async function ensureLocationPermission(): Promise<boolean> {
      try {
        const checked = await Geolocation.checkPermissions();
        if (checked.location === "granted" || checked.coarseLocation === "granted") {
          return true;
        }
        try {
          const requested = await Geolocation.requestPermissions();
          if (requested.location !== "granted" && requested.coarseLocation !== "granted") {
            return false;
          }
        } catch {
          // Web: requestPermissions is unimplemented; getCurrentPosition will trigger the browser prompt.
        }
      } catch {
        // checkPermissions unavailable in this environment — still try the position read.
      }
      return true;
    }

    /**
     * The only way to change the location the home page shows. It aborts the
     * load of the previous selection, shows a forecast this session already has
     * for the new one, and then loads a fresh forecast if needed. The current
     * location is always located again, because the device may have moved.
     */
    /**
     * `keepShown` leaves the current forecast on screen until the new one loads,
     * instead of an empty page. A launch uses it to show the last forecast while
     * the device is located.
     */
    async function selectLocation(
      sel: LocationSelection,
      opts?: { forceRefresh?: boolean; keepShown?: boolean }
    ) {
      activeLoad?.abort();
      const load = new AbortController();
      activeLoad = load;
      selection = sel;
      setSessionSelection(sel);
      error = "";
      void stopGpsWatch();

      const known = getSessionForecast(sel);
      const needsFetch =
        opts?.forceRefresh || sel.kind === "current" || !known || !isSessionForecastFresh(known);
      if (known) {
        showForecast(sel, known, { notify: !needsFetch });
      } else if (!opts?.keepShown && !isSameSelection(shownSelection, sel)) {
        clearForecast();
      }
      if (!needsFetch) {
        loadStatus = "idle";
        return;
      }

      loadStatus = sel.kind === "current" ? "locating" : "loading";
      try {
        if (sel.kind === "current") {
          await loadCurrentLocation(load);
        } else {
          const resp = await fetchWeatherForecast(sel.query, { signal: load.signal });
          if (load.signal.aborted) return;
          commitForecast(sel, sel.query, resp);
        }
      } catch (e: unknown) {
        if (load.signal.aborted) return;
        console.error(e);
        const msg = e instanceof Error ? e.message : String(e);
        error =
          msg ||
          (sel.kind === "current"
            ? "Could not get your location. Search for a city instead."
            : "Request failed");
      } finally {
        if (activeLoad === load) loadStatus = "idle";
      }
    }

    async function loadCurrentLocation(load: AbortController) {
      const permitted = await ensureLocationPermission();
      if (load.signal.aborted) return;
      if (!permitted) {
        error = "Location permission denied. Search for a city instead.";
        return;
      }
      const pos = await getAccurateInitialPosition();
      if (load.signal.aborted) return;
      loadStatus = "loading";
      const { latitude, longitude } = pos.coords;
      const q = `${latitude},${longitude}`;
      const resp = await fetchWeatherForecast(q, { signal: load.signal });
      if (load.signal.aborted) return;
      commitForecast(CURRENT_LOCATION, q, resp);
      void startGpsWatch(latitude, longitude, load);
      void maybeOfferAndroidBackgroundLocation();
    }

    /** Fresh launch: show the last forecast, whatever location it was for, while locating the device. */
    function loadOnLaunch() {
      markBootstrapped();
      const cached = readForecastCache<WeatherApiResponse>();
      if (cached) {
        const cachedSel = readPersistedSelection() ?? selectionFromCachedQuery(cached.query);
        selection = cachedSel;
        showForecast(cachedSel, cached, { notify: false });
      }
      void selectLocation(CURRENT_LOCATION, { keepShown: true });
    }

    /**
     * Back-navigation remounts this page. Restore the session's selection
     * without a new request when its forecast is still fresh.
     */
    function restoreOnRemount() {
      const sel = getSessionSelection() ?? CURRENT_LOCATION;
      const known = getSessionForecast(sel);
      if (!known || !isSessionForecastFresh(known)) {
        void selectLocation(sel);
        return;
      }
      // The alerts page refreshes the persisted cache, so it can be newer.
      const persisted = readForecastCache<WeatherApiResponse>();
      const entry =
        persisted && persisted.query === known.query && persisted.savedAt > known.savedAt
          ? persisted
          : known;
      selection = sel;
      showForecast(sel, entry, { notify: false });
      if (sel.kind === "current") {
        activeLoad = new AbortController();
        void startGpsWatch(entry.response.location.lat, entry.response.location.lon, activeLoad);
      }
    }

    onDestroy(() => {
      activeLoad?.abort();
      void stopGpsWatch();
      unregisterHomeRefresh(onAppResumed);
    });

    onMount(() => {
      registerHomeRefresh(onAppResumed);
      if (isBootstrapped()) restoreOnRemount();
      else loadOnLaunch();
    });

    function refreshFavorites() {
      favorites = readFavoriteLocations();
    }

    function toggleFavoriteForSuggestion(s: CitySearchSuggestion) {
      toggleFavoriteLocation(favoriteFromSuggestion(s));
      refreshFavorites();
    }

    function toggleFavoriteForCurrent() {
      if (!data) return;
      const query = currentQuery ?? `${data.location.lat},${data.location.lon}`;
      toggleFavoriteLocation(favoriteFromWeatherLocation(data.location, query), {
        nearbyName: shownSelection?.kind === "current" ? data.location.name : undefined,
      });
      refreshFavorites();
    }

    function removeFavorite(id: string) {
      removeFavoriteLocation(id);
      refreshFavorites();
    }

    function selectPlace(query: string) {
      searchOpen = false;
      void selectLocation({ kind: "place", query });
    }

    function selectCurrentLocation() {
      searchOpen = false;
      void selectLocation(CURRENT_LOCATION);
    }

    function refreshShownLocation() {
      // The button is on the card, so it refreshes the card's location even
      // when a launch is still locating the device for another one.
      void selectLocation(shownSelection ?? selection ?? CURRENT_LOCATION, { forceRefresh: true });
    }
</script>

<div class="page">
  <header class="page-header">
    <h1>Weather App</h1>
    <button
      type="button"
      class="icon-button search-toggle"
      data-search-toggle
      aria-label={searchOpen ? "Close search" : "Search locations"}
      aria-expanded={searchOpen}
      onclick={() => (searchOpen = !searchOpen)}
    >
      {#if searchOpen}
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6.4,19L5,17.6l5.6-5.6L5,6.4L6.4,5l5.6,5.6L17.6,5L19,6.4L13.4,12l5.6,5.6L17.6,19L12,13.4L6.4,19Z" /></svg>
      {:else}
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19.6,21l-6.3-6.3q-0.75,0.6-1.72,0.95T9.5,16q-2.72,0-4.61-1.89Q3,12.23 3,9.5Q3,6.77 4.89,4.89T9.5,3t4.61,1.89T16,9.5q0,1.1-0.35,2.07T14.7,13.3L21,19.6L19.6,21ZM9.5,14q1.88,0 3.19-1.31T14,9.5T12.69,6.31T9.5,5T6.31,6.31T5,9.5t1.31,3.19T9.5,14Z" /></svg>
      {/if}
    </button>
  </header>

  {#if searchOpen}
    <LocationSearch
      {favorites}
      isFavorite={isLatLonFavorite}
      onSelectCurrent={selectCurrentLocation}
      onSelectPlace={selectPlace}
      onToggleFavorite={toggleFavoriteForSuggestion}
      onRemoveFavorite={removeFavorite}
      onClose={() => (searchOpen = false)}
    />
  {/if}

  <div class="actions">
    <label class="unit-select">
      <span class="unit-label">Units</span>
      <select bind:value={tempUnit} aria-label="Measurement units">
        <option value="F">Standard (US)</option>
        <option value="C">Metric</option>
      </select>
    </label>
  </div>

  {#if error}
    <p style="color:red">{error}</p>
  {/if}

  {#if loadStatus !== "idle"}
    <div class="location-loading" role="status" aria-live="polite" aria-busy="true">
      <span class="location-loading-spinner" aria-hidden="true"></span>
      <span class="location-loading-label">
        {loadStatus === "locating" ? "Finding your location…" : "Loading…"}
      </span>
    </div>
  {/if}

  {#if bgLocPromptOpen}
    <div
      class="bg-loc-backdrop"
      role="dialog"
      aria-modal="true"
      aria-labelledby="bg-loc-title"
    >
      <div class="bg-loc-dialog">
        <h2 id="bg-loc-title" class="bg-loc-title">Use location in the background?</h2>
        <p class="bg-loc-body">
          If you allow location <strong>all the time</strong>, the optional weather notification and
          alert checks can update when the app is not open. You can change this anytime in system
          settings.
        </p>
        <div class="bg-loc-actions">
          <button
            type="button"
            class="bg-loc-primary"
            disabled={bgConsentBusy}
            onclick={() => void confirmBackgroundLocationPrompt()}
          >
            {bgConsentBusy ? "Opening…" : "Continue"}
          </button>
          <button
            type="button"
            class="bg-loc-secondary"
            disabled={bgConsentBusy}
            onclick={declineBackgroundLocationPrompt}
          >
            Not now
          </button>
        </div>
      </div>
    </div>
  {/if}

  {#if data}
    <div class="card">
      <button
        type="button"
        class="icon-button card-refresh"
        class:spinning={loadStatus !== "idle"}
        aria-label="Refresh {data.location.name} forecast"
        disabled={loadStatus !== "idle"}
        onclick={refreshShownLocation}
      >
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12,20q-3.35,0-5.68-2.32T4,12T6.33,6.32T12,4q1.73,0 3.3,0.71Q16.88,5.43 18,6.75V4h2v7H13V9h4.2q-0.8-1.4-2.19-2.2T12,6Q9.5,6 7.75,7.75T6,12t1.75,4.25T12,18q1.93,0 3.48-1.1T17.65,14h2.1q-0.7,2.65-2.85,4.32T12,20Z" /></svg>
      </button>
      <div class="card-header">
        <h2>{data.location.name}</h2>
        <button
          type="button"
          class="favorite-toggle card-favorite {isCurrentFavorite ? 'is-favorite' : ''}"
          aria-label="{isCurrentFavorite ? 'Remove' : 'Add'} {data.location.name} {isCurrentFavorite ? 'from' : 'to'} favorites"
          onclick={toggleFavoriteForCurrent}
        >
          {isCurrentFavorite ? "★" : "☆"}
        </button>
      </div>
      <p>🌡️ {formatTempPrecise(data.current.temp_f, tempUnit)}</p>
      <p>🌡️ High: {formatTempPrecise(data.forecast.forecastday[0].day.maxtemp_f, tempUnit)} / Low: {formatTempPrecise(data.forecast.forecastday[0].day.mintemp_f, tempUnit)}</p>
      <p>
        💨 {formatWindSpeed(data.current.wind_mph, tempUnit)} {data.current.wind_dir} ({Math.round(
          data.current.wind_degree
        )}°)
      </p>
      <p>☔ {currentPrecipChancePct ?? 0}% precip</p>
    </div>
  {/if}

  {#if data}
    <nav class="forecast-nav" aria-label="Forecast sections">
      <a class="nav-link" href="/hourly">
        <span class="nav-icon" aria-hidden="true">⏱️</span>
        <span class="nav-label">Hourly</span>
        <span class="nav-meta">Next 72 hours</span>
      </a>
      <a class="nav-link" href="/daily">
        <span class="nav-icon" aria-hidden="true">🗓️</span>
        <span class="nav-label">Daily</span>
        <span class="nav-meta">Next 3 days</span>
      </a>
      <a class="nav-link" href="/alerts" class:has-alerts={alertCount > 0}>
        <span class="nav-icon" aria-hidden="true">⚠️</span>
        <span class="nav-label">Alerts</span>
        <span class="nav-meta">
          {#if alertCount > 0}
            {alertCount} active
          {:else}
            None active
          {/if}
        </span>
      </a>
    </nav>
  {/if}
</div>

<style>
  .page {
    padding: clamp(1rem, 3vw, 2rem);
    font-family: sans-serif;
    text-align: center;
    max-width: 720px;
    margin: 0 auto;
    display: flex;
    flex-direction: column;
    /* Keep content full-width so horizontal scrollers can overflow. */
    align-items: stretch;
    /* Fluid base font size: scales with viewport, clamped for tiny / large screens. */
    font-size: clamp(0.95rem, 0.85rem + 0.6vw, 1.1rem);
    line-height: 1.4;
  }

  .page h1 {
    font-size: clamp(1.4rem, 1.1rem + 1.8vw, 2rem);
    line-height: 1.2;
    margin: 0.2rem 0 0.6rem;
  }

  .page h2 {
    font-size: clamp(1.15rem, 0.95rem + 1.2vw, 1.6rem);
    line-height: 1.25;
    margin: 0 0 0.5rem;
  }

  .page-header {
    position: relative;
    display: flex;
    align-items: center;
    justify-content: center;
    /* Room for the search button so a long title never runs under it. */
    padding-inline: 2.75rem;
  }

  .icon-button {
    display: inline-grid;
    place-items: center;
    width: 2.4rem;
    height: 2.4rem;
    padding: 0;
    border: 0;
    border-radius: 50%;
    background: transparent;
    color: #1f1f1f;
    cursor: pointer;
  }

  .icon-button:hover:not(:disabled) {
    background: rgba(0, 0, 0, 0.06);
  }

  .icon-button svg {
    width: 24px;
    height: 24px;
    fill: currentColor;
  }

  .search-toggle {
    position: absolute;
    right: 0;
    top: 50%;
    transform: translateY(-50%);
  }

  .card-refresh {
    position: absolute;
    top: 0.4rem;
    right: 0.4rem;
    width: 2.1rem;
    height: 2.1rem;
  }

  .card-refresh:disabled {
    cursor: default;
  }

  .card-refresh.spinning svg {
    animation: location-spin 0.8s linear infinite;
  }

  .actions {
    display: flex;
    gap: 0.5rem;
    justify-content: center;
    margin: 0.75rem 0 0.25rem;
    flex-wrap: wrap;
  }

  button {
    padding: 0.5rem 1rem;
    font-size: clamp(0.9rem, 0.84rem + 0.3vw, 1rem);
  }

  .unit-select {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
    font-size: clamp(0.85rem, 0.8rem + 0.25vw, 0.95rem);
  }

  .unit-label {
    opacity: 0.75;
  }

  .unit-select select {
    padding: 0.4rem 0.5rem;
    border-radius: 6px;
    border: 1px solid #ccc;
    background: white;
    font-size: inherit;
  }

  .favorite-toggle {
    flex-shrink: 0;
    border: 0;
    background: transparent;
    padding: 0 0.65rem;
    cursor: pointer;
    font-size: 1.15rem;
    line-height: 1;
    color: #aaa;
  }

  .favorite-toggle.is-favorite {
    color: #e6a800;
  }

  .favorite-toggle:hover {
    color: #e6a800;
  }

  .card-header {
    /* Room for the refresh button in the card's corner. */
    padding-inline: 2.25rem;
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 0.35rem;
    margin-bottom: 0.5rem;
  }

  .card-header h2 {
    margin: 0;
  }

  .card-favorite {
    padding: 0.15rem 0.35rem;
  }

  .card {
    position: relative;
    margin-top: 1rem;
    padding: 1rem;
    border-radius: 12px;
    background: #f3f3f3;
  }

  .location-loading {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 0.5rem;
    margin: 0.65rem auto 0;
    font-size: clamp(0.85rem, 0.8rem + 0.25vw, 0.95rem);
    opacity: 0.88;
    max-width: 100%;
  }

  .location-loading-spinner {
    box-sizing: border-box;
    width: 1.05em;
    height: 1.05em;
    flex-shrink: 0;
    border: 2px solid #d4d4d4;
    border-top-color: #555;
    border-radius: 50%;
    animation: location-spin 0.65s linear infinite;
  }

  @keyframes location-spin {
    to {
      transform: rotate(360deg);
    }
  }

  @media (prefers-reduced-motion: reduce) {
    .card-refresh.spinning svg {
      animation: none;
    }

    .location-loading-spinner {
      animation: none;
      border-color: #888;
      border-top-color: #888;
      opacity: 0.9;
    }
  }

  .forecast-nav {
    display: grid;
    grid-template-columns: repeat(3, 1fr);
    gap: 0.6rem;
    margin-top: 1rem;
  }

  @media (max-width: 480px) {
    .forecast-nav {
      grid-template-columns: 1fr;
    }
  }

  .nav-link {
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 0.2rem;
    padding: 0.85rem 0.5rem;
    border-radius: 12px;
    background: #f3f3f3;
    border: 1px solid #9ca3af;
    color: inherit;
    text-decoration: none;
    transition: transform 0.08s ease, background 0.12s ease, border-color 0.12s ease;
  }

  .nav-link:hover {
    background: #ececec;
    border-color: #4b5563;
  }

  .nav-link:active {
    transform: scale(0.98);
  }

  .nav-link.has-alerts {
    background: #fff4e5;
    border: 1px solid #d97706;
    color: #7a3d00;
  }

  .nav-link.has-alerts:hover {
    background: #ffe9cc;
    border-color: #b45309;
  }

  .nav-icon {
    font-size: 1.4rem;
    line-height: 1;
  }

  .nav-label {
    font-weight: 600;
    font-size: clamp(0.95rem, 0.88rem + 0.3vw, 1.05rem);
  }

  .nav-meta {
    font-size: clamp(0.75rem, 0.7rem + 0.2vw, 0.85rem);
    opacity: 0.75;
  }

  .bg-loc-backdrop {
    position: fixed;
    inset: 0;
    z-index: 80;
    display: grid;
    place-items: center;
    padding: 1rem;
    background: rgba(0, 0, 0, 0.45);
    backdrop-filter: blur(2px);
    -webkit-backdrop-filter: blur(2px);
  }

  .bg-loc-dialog {
    max-width: min(440px, 100%);
    padding: clamp(1rem, 3vw, 1.35rem);
    border-radius: 14px;
    background: white;
    box-shadow: 0 16px 40px rgba(0, 0, 0, 0.2);
    border: 1px solid #e0e0e0;
    text-align: left;
  }

  .bg-loc-title {
    font-size: clamp(1.05rem, 0.92rem + 0.65vw, 1.35rem);
    margin: 0 0 0.6rem;
    line-height: 1.25;
    text-align: center;
  }

  .bg-loc-body {
    margin: 0 0 1rem;
    font-size: clamp(0.85rem, 0.82rem + 0.35vw, 0.96rem);
    line-height: 1.45;
    color: #333;
    text-align: left;
  }

  .bg-loc-actions {
    display: flex;
    gap: 0.5rem;
    flex-wrap: wrap;
    justify-content: center;
    margin-top: 0.5rem;
  }

  .bg-loc-actions button {
    min-width: 7rem;
  }

  button.bg-loc-primary {
    background: #1565c0;
    border-color: #0d47a1;
    color: #fff;
    font-weight: 600;
  }

  button.bg-loc-secondary {
    background: #f3f3f3;
    border: 1px solid #cfcfcf;
  }

  button.bg-loc-primary:disabled,
  button.bg-loc-secondary:disabled {
    opacity: 0.65;
    cursor: not-allowed;
  }

  button.bg-loc-primary:not(:disabled):hover {
    background: #185a9f;
    border-color: #0d47a1;
  }
</style>
