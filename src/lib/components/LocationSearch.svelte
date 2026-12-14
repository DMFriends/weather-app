<script lang="ts">
  import { onMount } from "svelte";
  import {
    fetchCitySearchSuggestions,
    type CitySearchSuggestion,
  } from "$lib/citySearchSuggestions";
  import { buildQueryFromSuggestion, type FavoriteLocation } from "$lib/favoriteLocations";

  type Props = {
    favorites: FavoriteLocation[];
    isFavorite: (lat: number, lon: number, query?: string) => boolean;
    onSelectCurrent: () => void;
    onSelectPlace: (query: string) => void;
    onToggleFavorite: (s: CitySearchSuggestion) => void;
    onRemoveFavorite: (id: string) => void;
    onClose: () => void;
  };

  let {
    favorites,
    isFavorite,
    onSelectCurrent,
    onSelectPlace,
    onToggleFavorite,
    onRemoveFavorite,
    onClose,
  }: Props = $props();

  let query = $state("");
  let suggestions: CitySearchSuggestion[] = $state([]);
  let searching = $state(false);
  let searchError = $state("");
  let highlightedIdx = $state(-1);
  let root: HTMLDivElement;
  let input: HTMLInputElement;

  let showingSuggestions = $derived(query.trim().length >= 2);
  // Without a query the list is My Location followed by the favorites.
  let listLength = $derived(showingSuggestions ? suggestions.length : favorites.length + 1);

  onMount(() => {
    // preventScroll stops mobile browsers from scrolling the page to center the field.
    input.focus({ preventScroll: true });
    const closeOnOutsidePointer = (e: PointerEvent) => {
      const target = e.target as Element | null;
      // The header toggle closes the search itself; closing here as well would
      // make its click open the search again.
      if (!target || root.contains(target) || target.closest("[data-search-toggle]")) return;
      onClose();
    };
    document.addEventListener("pointerdown", closeOnOutsidePointer);
    return () => document.removeEventListener("pointerdown", closeOnOutsidePointer);
  });

  $effect(() => {
    const q = query.trim();
    highlightedIdx = -1;
    searchError = "";
    if (q.length < 2) {
      suggestions = [];
      searching = false;
      return;
    }

    const ctrl = new AbortController();
    const timer = setTimeout(async () => {
      searching = true;
      try {
        const results = await fetchCitySearchSuggestions(q, { signal: ctrl.signal });
        if (ctrl.signal.aborted) return;
        suggestions = results.slice(0, 150);
        if (suggestions.length === 0) searchError = "No matching places";
      } catch (e: unknown) {
        if (ctrl.signal.aborted) return;
        suggestions = [];
        searchError = e instanceof Error ? e.message : "Failed to load suggestions";
      } finally {
        if (!ctrl.signal.aborted) searching = false;
      }
    }, 300);
    return () => {
      clearTimeout(timer);
      ctrl.abort();
    };
  });

  function chooseIndex(idx: number) {
    if (showingSuggestions) onSelectPlace(buildQueryFromSuggestion(suggestions[idx]));
    else if (idx === 0) onSelectCurrent();
    else onSelectPlace(favorites[idx - 1].query);
  }

  function onKeyDown(e: KeyboardEvent) {
    if (e.key === "Escape") {
      e.preventDefault();
      onClose();
    } else if (e.key === "ArrowDown" && listLength > 0) {
      e.preventDefault();
      highlightedIdx = Math.min(listLength - 1, highlightedIdx + 1);
    } else if (e.key === "ArrowUp" && listLength > 0) {
      e.preventDefault();
      highlightedIdx = Math.max(0, highlightedIdx - 1);
    } else if (e.key === "Enter") {
      e.preventDefault();
      if (highlightedIdx >= 0 && highlightedIdx < listLength) chooseIndex(highlightedIdx);
      else if (query.trim()) onSelectPlace(query.trim());
    }
  }

  function toggleSuggestionFavorite(s: CitySearchSuggestion, e: MouseEvent) {
    e.stopPropagation();
    onToggleFavorite(s);
  }

  function removeFavorite(id: string, e: MouseEvent) {
    e.stopPropagation();
    onRemoveFavorite(id);
  }
</script>

<div class="search" bind:this={root}>
  <input
    bind:this={input}
    bind:value={query}
    onkeydown={onKeyDown}
    type="search"
    placeholder="Search for a city…"
    enterkeyhint="search"
    autocomplete="off"
    role="combobox"
    aria-autocomplete="list"
    aria-expanded={!showingSuggestions || suggestions.length > 0}
    aria-controls="location-search-list"
  />

  {#if searching}
    <div class="suggest-hint">Searching…</div>
  {:else if searchError}
    <div class="suggest-hint error">{searchError}</div>
  {/if}

  {#if !showingSuggestions}
    <div id="location-search-list" class="suggestions" role="listbox" aria-label="Locations">
      <div class="suggestion-row">
        <button
          type="button"
          class="suggestion {highlightedIdx === 0 ? 'active' : ''}"
          role="option"
          aria-selected={highlightedIdx === 0}
          onclick={onSelectCurrent}
        >
          <div class="suggestion-name">➤ My Location</div>
          <div class="suggestion-meta">Use your device's location</div>
        </button>
      </div>
      {#if favorites.length > 0}
        <div class="suggestions-section-label">Favorites</div>
      {/if}
      {#each favorites as f, i (f.id)}
        {@const idx = i + 1}
        <div class="suggestion-row">
          <button
            type="button"
            class="suggestion {idx === highlightedIdx ? 'active' : ''}"
            role="option"
            aria-selected={idx === highlightedIdx}
            onclick={() => onSelectPlace(f.query)}
          >
            <div class="suggestion-name">{f.label.split(",")[0]}</div>
            <div class="suggestion-meta">
              {f.region ? `${f.region} • ` : ""}{f.country ?? ""}
            </div>
          </button>
          <button
            type="button"
            class="favorite-toggle is-favorite"
            aria-label="Remove {f.label} from favorites"
            onclick={(e) => removeFavorite(f.id, e)}
          >
            ★
          </button>
        </div>
      {/each}
    </div>
  {:else if suggestions.length > 0}
    <div id="location-search-list" class="suggestions" role="listbox" aria-label="Search results">
      {#each suggestions as s, idx (s.url || `${idx}|${String(s.lat)}|${String(s.lon)}|${s.name}|${s.country}`)}
        {@const fav = isFavorite(s.lat, s.lon, s.name)}
        <div class="suggestion-row">
          <button
            type="button"
            class="suggestion {idx === highlightedIdx ? 'active' : ''}"
            role="option"
            aria-selected={idx === highlightedIdx}
            onclick={() => chooseIndex(idx)}
          >
            <div class="suggestion-name">{s.name}</div>
            <div class="suggestion-meta">{s.region ? `${s.region} • ` : ""}{s.country}</div>
          </button>
          <button
            type="button"
            class="favorite-toggle {fav ? 'is-favorite' : ''}"
            aria-label="{fav ? 'Remove' : 'Add'} {s.name} {fav ? 'from' : 'to'} favorites"
            onclick={(e) => toggleSuggestionFavorite(s, e)}
          >
            {fav ? "★" : "☆"}
          </button>
        </div>
      {/each}
    </div>
  {/if}
</div>

<style>
  .search {
    width: 100%;
    max-width: 520px;
    margin: 0.25rem auto 0;
    position: relative;
    text-align: left;
  }

  input {
    padding: 0.55rem 0.7rem;
    width: 100%;
    box-sizing: border-box;
    border: 1px solid #ccc;
    border-radius: 10px;
    /* 16px+ avoids iOS Safari zoom-on-focus and stays readable on tiny screens. */
    font-size: clamp(1rem, 0.92rem + 0.4vw, 1.05rem);
    scroll-margin-block: 0;
  }

  .suggest-hint {
    margin-top: 0.25rem;
    font-size: clamp(0.78rem, 0.74rem + 0.2vw, 0.9rem);
    opacity: 0.75;
  }

  .suggest-hint.error {
    opacity: 1;
    color: #b00020;
  }

  .suggestions {
    position: absolute;
    top: calc(100% + 6px);
    left: 0;
    right: 0;
    background: white;
    border: 1px solid #e6e6e6;
    border-radius: 10px;
    box-shadow: 0 10px 28px rgba(0, 0, 0, 0.12);
    max-height: min(320px, 45vh);
    overflow-y: auto;
    overflow-x: hidden;
    overscroll-behavior: contain;
    -webkit-overflow-scrolling: touch;
    z-index: 10;
  }

  .suggestion-row {
    display: flex;
    align-items: stretch;
  }

  .suggestion {
    flex: 1;
    min-width: 0;
    width: 100%;
    text-align: left;
    border: 0;
    background: transparent;
    padding: 0.6rem 0.75rem;
    cursor: pointer;
    font: inherit;
  }

  .suggestion:hover,
  .suggestion.active {
    background: #f3f3f3;
  }

  .suggestions-section-label {
    padding: 0.45rem 0.75rem 0.25rem;
    font-size: clamp(0.72rem, 0.68rem + 0.15vw, 0.82rem);
    font-weight: 600;
    text-transform: uppercase;
    letter-spacing: 0.04em;
    opacity: 0.55;
  }

  .suggestion-name {
    font-weight: 600;
    font-size: clamp(0.9rem, 0.85rem + 0.3vw, 1rem);
  }

  .suggestion-meta {
    font-size: clamp(0.78rem, 0.74rem + 0.2vw, 0.9rem);
    opacity: 0.75;
    margin-top: 0.05rem;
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

  .favorite-toggle.is-favorite,
  .favorite-toggle:hover {
    color: #e6a800;
  }
</style>
