<script lang="ts">
  import { browser } from "$app/environment";
  import { page } from "$app/state";
  import { readForecastCache, writeForecastCache } from "$lib/weatherForecastCache";
  import { fetchWeatherForecast } from "$lib/weatherForecastApi";
  import {
    readAlertNotificationPrefs,
    setAlertNotificationPrefs,
    setAlertsPageOpen,
    syncAlertNotifications,
    type AlertNotificationPrefs,
  } from "$lib/weatherAlertNotifications";
  import {
    getRelevantAlerts,
    sortAlertsByEffectiveDesc,
    weatherAlertDedupKey,
    type WeatherApiAlert,
    type WeatherApiResponse,
  } from "$lib/forecast";
  import { onDestroy, onMount, tick } from "svelte";

  let locationName = $state("");
  let alerts: WeatherApiAlert[] = $state([]);
  let loaded = $state(false);
  let notifyPrefs: AlertNotificationPrefs = $state(readAlertNotificationPrefs());

  function updateNotifyPrefs(next: AlertNotificationPrefs) {
    notifyPrefs = next;
    void setAlertNotificationPrefs(next);
  }

  let highlightedKey = $derived(page.url.searchParams.get("alert") ?? "");

  function formatRange(effective?: string, expires?: string) {
    const fmt = (s?: string) => {
      if (!s) return "";
      const d = new Date(s);
      if (Number.isNaN(d.getTime())) return s;
      return d.toLocaleString([], {
        weekday: "short",
        month: "short",
        day: "numeric",
        hour: "numeric",
        minute: "2-digit",
      });
    };
    const a = fmt(effective);
    const b = fmt(expires);
    if (a && b) return `${a} → ${b}`;
    return a || b || "";
  }

  function severityClass(severity?: string) {
    const s = (severity || "").toLowerCase();
    if (s.includes("extreme")) return "severity-extreme";
    if (s.includes("severe")) return "severity-severe";
    if (s.includes("moderate")) return "severity-moderate";
    if (s.includes("minor")) return "severity-minor";
    return "severity-unknown";
  }

  onMount(() => {
    const cached = readForecastCache<WeatherApiResponse>();
    if (cached) {
      locationName = cached.response.location?.name ?? "";
      alerts = sortAlertsByEffectiveDesc(getRelevantAlerts(cached.response));
    }
    loaded = true;
    // Reading alerts here suppresses the notification staged for this same set on app exit.
    setAlertsPageOpen(true);
    void refreshForecastInBackground();
  });

  onDestroy(() => {
    setAlertsPageOpen(false);
  });

  async function refreshForecastInBackground() {
    const entry = readForecastCache<WeatherApiResponse>();
    if (!entry?.query) return;
    try {
      const resp = await fetchWeatherForecast(entry.query);
      writeForecastCache(entry.query, resp);
      locationName = resp.location?.name ?? "";
      alerts = sortAlertsByEffectiveDesc(getRelevantAlerts(resp));
      void syncAlertNotifications(getRelevantAlerts(resp), resp.location);
    } catch {
      /* keep cached UI on network failure */
    }
  }

  function revealHighlightedAlert(key: string, attempt = 0) {
    const esc =
      typeof CSS !== "undefined" && typeof CSS.escape === "function"
        ? CSS.escape(key)
        : key.replace(/\\/g, "\\\\").replace(/"/g, '\\"');
    const el = document.querySelector(`[data-alert-key="${esc}"]`);
    if (!(el instanceof HTMLElement)) {
      if (attempt < 6) setTimeout(() => revealHighlightedAlert(key, attempt + 1), 80);
      return;
    }
    el.scrollIntoView({ behavior: "smooth", block: "center" });
    el.querySelectorAll("details").forEach((d) => {
      (d as HTMLDetailsElement).open = true;
    });
  }

  $effect(() => {
    if (!browser || !loaded || !highlightedKey) return;
    const key = highlightedKey;
    void (async () => {
      await tick();
      requestAnimationFrame(() => {
        revealHighlightedAlert(key);
      });
    })();
  });
</script>

<div class="page">
  <header class="page-header">
    <div class="header-top">
      <a class="back-link" href="/" aria-label="Back to home">← Back</a>
      <div class="notify-toggles">
        {#if notifyPrefs.enabled}
          <button
            type="button"
            class="icon-toggle"
            aria-pressed={notifyPrefs.sound}
            aria-label="Alert notification sound"
            title={notifyPrefs.sound ? "Alert notifications play a sound" : "Alert notifications are silent"}
            onclick={() => updateNotifyPrefs({ ...notifyPrefs, sound: !notifyPrefs.sound })}
          >
            {#if notifyPrefs.sound}
              <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12,11.5ZM12,22q-0.82,0-1.41-0.59T10,20h4q0,0.82-0.59,1.41T12,22ZM4,19V17H6V10Q6,7.93 7.25,6.31T10.5,4.2V3.5q0-0.63 0.44-1.06T12,2t1.06,0.44T13.5,3.5V4.2q0.58,0.15 1.1,0.4t1,0.6q0,0-0.31,0.18T14.6,5.76T13.91,6.15T13.6,6.32q-0.38-0.18-0.78-0.25T12,6Q10.35,6 9.18,7.18T8,10v7h8V14.9q0,0 0.31,0t0.69,0t0.69,0t0.31,0V17h2v2H4Zm12.25-6V7h1.5v6h-1.5ZM13.5,11.5v-3H15v3H13.5Zm5.5,0v-3h1.5v3H19Z" /></svg>
            {:else}
              <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M16.25,13V7h1.5v6h-1.5ZM13.5,11.5v-3H15v3H13.5Zm5.5,0v-3h1.5v3H19ZM4,19V17H6V10Q6,9.17 6.21,8.38q0.21-0.8 0.64-1.53l1.5,1.5Q8.18,8.75 8.09,9.16T8,10v7h6.2L1.4,4.2L2.8,2.8L21.2,21.2l-1.4,1.4L16.15,19H4ZM9.65,6.8L8.2,5.35q0.5-0.4 1.07-0.7T10.5,4.2V3.5q0-0.63 0.44-1.06T12,2t1.06,0.44T13.5,3.5V4.2q0.58,0.15 1.1,0.4t1,0.6q0,0-0.31,0.18T14.6,5.76T13.91,6.15T13.6,6.32q-0.38-0.18-0.78-0.25T12,6q-0.65,0-1.25,0.2T9.65,6.8Zm1.45,7.1ZM12,22q-0.82,0-1.41-0.59T10,20h4q0,0.82-0.59,1.41T12,22ZM12.05,9.2Z" /></svg>
            {/if}
          </button>
        {/if}
        <button
          type="button"
          class="icon-toggle"
          aria-pressed={notifyPrefs.enabled}
          aria-label="Alert notifications"
          title={notifyPrefs.enabled ? "Alert notifications are on" : "Alert notifications are off"}
          onclick={() => updateNotifyPrefs({ ...notifyPrefs, enabled: !notifyPrefs.enabled })}
        >
          {#if notifyPrefs.enabled}
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M2,10Q2,7.5 3.11,5.41T6.1,1.95l1.17,1.6q-1.5,1.1-2.39,2.78T4,10H2Zm18,0q0-2-0.89-3.68T16.73,3.55l1.18-1.6q1.88,1.38 2.99,3.46T22,10H20ZM4,19V17H6V10Q6,7.93 7.25,6.31T10.5,4.2V3.5q0-0.63 0.44-1.06T12,2t1.06,0.44T13.5,3.5V4.2q2,0.5 3.25,2.11T18,10v7h2v2H4Zm8-7.5ZM12,22q-0.82,0-1.41-0.59T10,20h4q0,0.82-0.59,1.41T12,22ZM8,17h8V10q0-1.65-1.17-2.82T12,6T9.18,7.18T8,10v7Z" /></svg>
          {:else}
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4,19V17H6V10Q6,9.17 6.21,8.38q0.21-0.8 0.64-1.53l1.5,1.5Q8.18,8.75 8.09,9.16T8,10v7h6.2L1.4,4.2L2.8,2.8L21.2,21.2l-1.4,1.4L16.15,19H4Zm14-3.85l-2-2V10q0-1.65-1.17-2.82T12,6q-0.65,0-1.25,0.2T9.65,6.8L8.2,5.35q0.5-0.4 1.07-0.7T10.5,4.2V3.5q0-0.63 0.44-1.06T12,2t1.06,0.44T13.5,3.5V4.2q2,0.5 3.25,2.11T18,10v5.15ZM11.1,13.9ZM12,22q-0.82,0-1.41-0.59T10,20h4q0,0.82-0.59,1.41T12,22ZM12.83,9.98Z" /></svg>
          {/if}
        </button>
      </div>
    </div>
    <div class="page-header-intro">
      <h1>Weather alerts</h1>
      {#if locationName}
        <p class="location">
          {locationName}
          {#if loaded}· {alerts.length} active{/if}
        </p>
      {/if}
    </div>
  </header>

  {#if !loaded}
    <p class="empty">Loading…</p>
  {:else if !alerts.length}
    <div class="empty-card">
      <div class="empty-icon" aria-hidden="true">✅</div>
      <h2>No active alerts</h2>
      <p>There are no weather alerts for this area right now.</p>
    </div>
  {:else}
    <ul class="alert-list">
      {#each alerts as a (weatherAlertDedupKey(a))}
        <li class="alert-item" data-alert-key={weatherAlertDedupKey(a)}>
          <details
            class="alert-card {severityClass(a.severity)}"
            class:highlight={weatherAlertDedupKey(a) === highlightedKey}
          >
            <summary class="alert-summary">
              <span class="alert-summary-row">
                <span class="event">{a.event || a.headline || "Weather alert"}</span>
                {#if a.severity}
                  <span class="badge">{a.severity}</span>
                {/if}
              </span>
            </summary>

            <div class="alert-body">
              {#if a.headline && a.headline !== a.event}
                <div class="headline">{a.headline}</div>
              {/if}

              {#if a.areas}
                <div class="meta"><strong>Areas:</strong> {a.areas}</div>
              {/if}

              {#if a.effective || a.expires}
                <div class="meta"><strong>When:</strong> {formatRange(a.effective, a.expires)}</div>
              {/if}

              {#if a.urgency || a.certainty || a.category}
                <div class="meta tags">
                  {#if a.category}<span class="tag">{a.category}</span>{/if}
                  {#if a.urgency}<span class="tag">Urgency: {a.urgency}</span>{/if}
                  {#if a.certainty}<span class="tag">Certainty: {a.certainty}</span>{/if}
                </div>
              {/if}

              {#if a.desc}
                <details class="details">
                  <summary>Details</summary>
                  <p class="desc">{a.desc}</p>
                </details>
              {/if}

              {#if a.instruction}
                <details class="details">
                  <summary>Instructions</summary>
                  <p class="desc">{a.instruction}</p>
                </details>
              {/if}
            </div>
          </details>
        </li>
      {/each}
    </ul>
  {/if}
</div>

<style>
  .page {
    padding: clamp(0.75rem, 2vw, 1.25rem);
    font-family: sans-serif;
    max-width: 720px;
    margin: 0 auto;
    font-size: clamp(0.95rem, 0.85rem + 0.6vw, 1.1rem);
    line-height: 1.4;
  }

  .page-header {
    display: flex;
    flex-direction: column;
    align-items: stretch;
    gap: 0.65rem;
  }

  .page-header-intro {
    text-align: center;
  }

  .page-header h1 {
    margin: 0;
    font-size: clamp(1.2rem, 1rem + 1.2vw, 1.6rem);
  }

  .header-top {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
  }

  .notify-toggles {
    display: flex;
    align-items: center;
    gap: 0.15rem;
  }

  .icon-toggle {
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

  .icon-toggle:hover {
    background: rgba(0, 0, 0, 0.06);
  }

  .icon-toggle svg {
    width: 24px;
    height: 24px;
    fill: currentColor;
  }

  .back-link {
    text-decoration: none;
    color: inherit;
    padding: 0.35rem 0.6rem;
    border-radius: 8px;
    background: #f3f3f3;
    border: 1px solid rgba(15, 23, 42, 0.1);
    font-size: 0.9rem;
  }

  .back-link:hover {
    background: #ececec;
  }

  .location {
    margin: 0.35rem 0 0.75rem;
    opacity: 0.75;
    font-size: 0.95rem;
  }

  .empty {
    text-align: center;
    opacity: 0.7;
  }

  .empty-card {
    margin-top: 1.5rem;
    padding: 1.5rem 1rem;
    border-radius: 12px;
    background: #f3f3f3;
    text-align: center;
  }

  .empty-card h2 {
    margin: 0.25rem 0;
    font-size: 1.15rem;
  }

  .empty-card p {
    margin: 0.25rem 0 0.75rem;
    opacity: 0.75;
  }

  .empty-icon {
    font-size: 2rem;
  }

  .alert-list {
    list-style: none;
    padding: 0;
    margin: 0.5rem 0 0;
    display: flex;
    flex-direction: column;
    gap: 0.75rem;
  }

  .alert-item {
    margin: 0;
    padding: 0;
  }

  .alert-card {
    padding: 0;
    border-radius: 12px;
    border: 1px solid;
    background: #fff;
  }

  .alert-card.highlight {
    outline: 3px solid rgba(37, 99, 235, 0.55);
    outline-offset: 3px;
  }

  .severity-extreme {
    background: #fde2e2;
    border-color: #f17878;
    color: #5b0a0a;
  }
  .severity-severe {
    background: #ffe4cc;
    border-color: #f59149;
    color: #5a2a00;
  }
  .severity-moderate {
    background: #fff4cc;
    border-color: #e0b53b;
    color: #5b3f00;
  }
  .severity-minor {
    background: #e8f3ff;
    border-color: #79a8e6;
    color: #1d3a72;
  }
  .severity-unknown {
    background: #f3f3f3;
    border-color: rgba(15, 23, 42, 0.12);
    color: inherit;
  }

  .alert-summary {
    display: flex;
    align-items: flex-start;
    gap: 0.45rem;
    list-style: none;
    cursor: pointer;
    padding: 0.85rem 1rem;
  }

  .alert-summary::-webkit-details-marker {
    display: none;
  }

  .alert-summary::marker {
    content: "";
  }

  .alert-summary::before {
    content: "▸";
    flex-shrink: 0;
    margin-top: 0.35em;
    font-size: 0.65rem;
    opacity: 0.55;
    transition: transform 0.15s ease;
  }

  details.alert-card[open] > .alert-summary::before {
    transform: rotate(90deg);
  }

  .alert-summary-row {
    flex: 1;
    min-width: 0;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
  }

  .alert-body {
    padding: 0 1rem 0.85rem;
    border-top: 1px solid rgba(15, 23, 42, 0.08);
  }

  .event {
    font-weight: 700;
    font-size: clamp(1rem, 0.92rem + 0.4vw, 1.15rem);
  }

  .badge {
    font-size: 0.75rem;
    text-transform: uppercase;
    letter-spacing: 0.04em;
    padding: 0.15rem 0.5rem;
    border-radius: 999px;
    background: rgba(0, 0, 0, 0.08);
    font-weight: 600;
    white-space: nowrap;
  }

  .headline {
    font-size: 0.95rem;
    margin-bottom: 0.4rem;
  }

  .meta {
    font-size: 0.88rem;
    margin: 0.15rem 0;
    opacity: 0.9;
  }

  .meta strong {
    opacity: 0.8;
  }

  .tags {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .tag {
    background: rgba(0, 0, 0, 0.06);
    border-radius: 999px;
    padding: 0.1rem 0.55rem;
    font-size: 0.78rem;
  }

  .details {
    margin-top: 0.5rem;
  }

  .details summary {
    cursor: pointer;
    font-weight: 600;
    padding: 0.25rem 0;
  }

  .desc {
    margin: 0.25rem 0 0;
    white-space: pre-wrap;
    font-size: 0.92rem;
    line-height: 1.5;
  }
</style>
