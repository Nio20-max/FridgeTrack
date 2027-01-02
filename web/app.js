'use strict';

/* ==========================================================================
   FridgeTrack Web v2 App (Vanilla JS, no build step)
   Views: Kühlschrank, Essensplan, Rezepte, Einkauf, Ausgaben, Scannen
   ========================================================================== */

const API_BASE = '/api';
const THEME_KEY = 'fridgetrack_theme';
const AUTH_TOKEN_KEY = 'fridgetrack.app.access_token';
const THEME_ORDER = ['system', 'light', 'dark'];
const THEME_LABELS = { system: 'System', light: 'Hell', dark: 'Dunkel' };

(function initThemeEarly() {
  let theme = 'system';
  try { theme = localStorage.getItem(THEME_KEY) || 'system'; } catch { /* storage unavailable */ }
  if (!THEME_ORDER.includes(theme)) theme = 'system';
  document.documentElement.dataset.theme = theme;
})();

const LOCATION_LABELS = { fridge: 'Kühlschrank', freezer: 'Gefrierfach', pantry: 'Vorrat', household: 'Bad & Haushalt' };
const MEAL_SLOTS = [
  { type: 'breakfast', label: 'Frühstück' },
  { type: 'lunch', label: 'Mittagessen' },
  { type: 'dinner', label: 'Abendessen' },
  { type: 'snack', label: 'Snack' },
];
const MEAL_TYPE_LABELS = Object.fromEntries(MEAL_SLOTS.map((s) => [s.type, s.label]));
const DAY_NAMES = ['Mo', 'Di', 'Mi', 'Do', 'Fr', 'Sa', 'So'];

const state = {
  activeTab: 'inventory',
  authConfig: { auth_required: false, auth_mode: 'off', mode: 'off', registration_enabled: true, login_endpoint: '/api/auth/login' },
  authToken: (function(){ try { return sessionStorage.getItem(AUTH_TOKEN_KEY) || ''; } catch { return ''; } })(),
  authUser: null,
  authMode: 'off',
  items: [],
  inventoryLoading: true,
  expandedBatches: new Set(),
  inventoryLocation: 'all',
  inventoryExpiryFilter: 'all',
  inventoryFavoritesOnly: false,
  inventorySearch: '',

  mealWeekStart: mondayOf(new Date()),
  mealPlan: [],
  mealPlanLoading: true,
  mealServings: 2,

  recipes: [],
  recipesLoading: true,
  recipeSearch: '',
  useLeftovers: false,
  detailRecipeId: null,
  detailServings: 2,
  detailDoneSteps: new Set(),

  scanMode: 'in',
  scanHistory: loadScanHistory(),
  cameraRunning: false,
  cameraStarting: false,
  html5QrScanner: null,
  lastCameraCode: '',
  lastCameraAt: 0,

  shopping: [],
  shoppingLoading: true,
  shoppingQtyPending: new Set(),

  receipts: [],
  expensesSummary: null,
  expensesLoading: true,
  expensesError: null,

  confirmAction: null,
  theme: document.documentElement.dataset.theme || 'system',
};

/* ==================== Theme ==================== */

function applyTheme(theme) {
  const next = THEME_ORDER.includes(theme) ? theme : 'system';
  state.theme = next;
  document.documentElement.dataset.theme = next;
  try { localStorage.setItem(THEME_KEY, next); } catch { /* storage unavailable */ }
  $$('[data-theme-value]').forEach((el) => { el.textContent = THEME_LABELS[next]; });
  $$('[data-theme-toggle]').forEach((btn) => {
    btn.setAttribute('aria-label', `Design wechseln: aktuell ${THEME_LABELS[next]}`);
    btn.title = `Design: ${THEME_LABELS[next]} (klicken zum Wechseln)`;
  });
  const meta = $('meta[name="theme-color"]');
  if (meta) meta.setAttribute('content', next === 'light' ? '#0f766e' : '#121417');
}

function cycleTheme() {
  const idx = THEME_ORDER.indexOf(state.theme);
  applyTheme(THEME_ORDER[(idx + 1) % THEME_ORDER.length]);
}

/* ==================== Helpers ==================== */

function $(selector, root = document) { return root.querySelector(selector); }
function $$(selector, root = document) { return Array.from(root.querySelectorAll(selector)); }

function escapeHtml(value) {
  return String(value ?? '')
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

/* Only allow trusted absolute http(s) URLs from recipe data.
   Reject javascript:, data:, vbscript:, file:, protocol-relative and any other scheme.
   Plain http:// is permitted only for local/self-hosted loopback origins. */
function safeRecipeUrl(value) {
  if (value == null) return '';
  const raw = String(value).trim();
  if (!raw) return '';
  let parsed;
  try {
    parsed = new URL(raw);
  } catch {
    return '';
  }
  if (parsed.protocol === 'https:') return parsed.href;
  if (parsed.protocol === 'http:') {
    const host = parsed.hostname.toLowerCase();
    if (host === 'localhost' || host === '127.0.0.1' || host === '[::1]') return parsed.href;
  }
  return '';
}

function formatCurrency(amount) {
  const num = Number(amount);
  return new Intl.NumberFormat('de-DE', { style: 'currency', currency: 'EUR' }).format(Number.isFinite(num) ? num : 0);
}

function formatDateDE(isoDate) {
  if (!isoDate) return '';
  const raw = String(isoDate).trim();
  // Parse YYYY-MM-DD as a local date to avoid UTC-midnight off-by-one in local timezones.
  const m = raw.match(/^(\d{4})-(\d{2})-(\d{2})$/);
  const d = m ? new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3])) : new Date(raw);
  if (Number.isNaN(d.getTime())) return raw;
  return d.toLocaleDateString('de-DE', { day: '2-digit', month: '2-digit', year: 'numeric' });
}

function todayISO() {
  const now = new Date();
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-${String(now.getDate()).padStart(2, '0')}`;
}

function isoFromDate(d) {
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
}

function addDaysISO(days) {
  const d = new Date();
  d.setDate(d.getDate() + days);
  return isoFromDate(d);
}

function mondayOf(date) {
  const d = new Date(date.getFullYear(), date.getMonth(), date.getDate());
  const dow = (d.getDay() + 6) % 7;
  d.setDate(d.getDate() - dow);
  return d;
}

function addDaysToDate(date, days) {
  const d = new Date(date.getFullYear(), date.getMonth(), date.getDate());
  d.setDate(d.getDate() + days);
  return d;
}

function daysUntil(isoDate) {
  if (!isoDate) return null;
  // Parse YYYY-MM-DD as a local date, not UTC midnight (which shifts the day in negative timezones).
  const m = String(isoDate).trim().match(/^(\d{4})-(\d{2})-(\d{2})$/);
  const target = m ? new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3])) : new Date(String(isoDate));
  if (Number.isNaN(target.getTime())) return null;
  const now = new Date();
  const startToday = new Date(now.getFullYear(), now.getMonth(), now.getDate());
  const startTarget = new Date(target.getFullYear(), target.getMonth(), target.getDate());
  return Math.round((startTarget - startToday) / 86400000);
}

function getExpiryStatus(isoDate) {
  const diff = daysUntil(isoDate);
  if (diff === null) {
    return { key: 'fresh', label: 'Ohne Datum', cardClass: 'status-fresh', badgeClass: 'badge-neutral', icon: '•' };
  }
  if (diff < 0) {
    return { key: 'expired', label: `Abgelaufen (${Math.abs(diff)} T)`, cardClass: 'status-expired', badgeClass: 'badge-expired', icon: '✕' };
  }
  if (diff <= 3) {
    return { key: 'expiring', label: diff === 0 ? 'Bald ab · Heute' : `Bald ab · in ${diff} T`, cardClass: 'status-warning', badgeClass: 'badge-warning', icon: '◷' };
  }
  return { key: 'fresh', label: `Frisch · ${diff} T`, cardClass: 'status-fresh', badgeClass: 'badge-fresh', icon: '✓' };
}

function formatQuantity(qty) {
  const n = Number(qty);
  if (!Number.isFinite(n)) return '1';
  return Number.isInteger(n) ? String(n) : String(Math.round(n * 100) / 100).replace('.', ',');
}

function showToast(message, variant = 'info') {
  const container = $('#toast-container');
  if (!container) return;
  const el = document.createElement('div');
  el.className = `toast ${variant === 'warn' ? 'toast-warn' : variant === 'danger' ? 'toast-danger' : ''}`;
  el.textContent = message;
  container.appendChild(el);
  setTimeout(() => el.remove(), 3800);
}

/* Persistent, dismissible inline alerts (toasts vanish after 3.8s and are easy to miss). */
function showInlineAlert(box, message, variant = 'danger') {
  if (!box) return;
  const text = $('.inline-alert-text', box);
  if (text) text.textContent = message;
  else box.textContent = message;
  box.classList.toggle('danger', variant === 'danger');
  box.hidden = false;
}

function clearInlineAlert(box) {
  if (!box) return;
  const text = $('.inline-alert-text', box);
  if (text) text.textContent = '';
  else box.textContent = '';
  box.classList.remove('danger');
  box.hidden = true;
}

function setConnectionStatus(online, errorText = '') {
  const banner = $('#api-banner');
  const bannerText = $('#api-banner-text');
  if (banner) {
    banner.hidden = online;
    if (!online && bannerText && errorText) bannerText.textContent = errorText;
  }
}

/* ==================== Auth helpers (module scope, used by apiFetch) ==================== */

function setAuthToken(tok) {
  state.authToken = tok || '';
  try {
    if (tok) sessionStorage.setItem(AUTH_TOKEN_KEY, tok);
    else sessionStorage.removeItem(AUTH_TOKEN_KEY);
  } catch { /* storage unavailable */ }
}

function clearAuthToken() {
  setAuthToken('');
  state.authUser = null;
}

function isTokenAuthMode() {
  const mode = state.authConfig?.auth_mode || state.authConfig?.mode || 'off';
  return Boolean(state.authConfig?.auth_required) && mode === 'token';
}

function isAccountsAuthMode() {
  const mode = state.authConfig?.auth_mode || state.authConfig?.mode || 'off';
  return Boolean(state.authConfig?.auth_required) && mode === 'accounts';
}

function getAppShell() {
  return document.querySelector('.app-shell');
}

function showAuthOverlay() {
  const o = document.getElementById('auth-overlay');
  const shell = getAppShell();
  if (shell) shell.inert = true;
  if (o) o.hidden = false;
  updateLogoutVisibility();
  const firstInput = isTokenAuthMode()
    ? document.getElementById('auth-token')
    : document.getElementById('auth-username');
  if (firstInput) requestAnimationFrame(() => firstInput.focus());
}

function hideAuthOverlay() {
  const o = document.getElementById('auth-overlay');
  const shell = getAppShell();
  if (shell) shell.inert = false;
  if (o) o.hidden = true;
  updateLogoutVisibility();
}

function updateLogoutVisibility() {
  const authed = isAccountsAuthMode() && !!state.authToken;
  document.querySelectorAll('#btn-logout, [data-logout]').forEach((lb) => { lb.hidden = !authed; });
}

async function apiFetch(path, options = {}) {
  // Never send API credentials over plain http:// to a remote origin.
  let url;
  if (/^https?:\/\//i.test(path)) {
    const parsed = new URL(path);
    const isLocal = parsed.hostname === 'localhost' || parsed.hostname === '127.0.0.1' || parsed.hostname === '[::1]';
    if (parsed.protocol !== 'https:' && !isLocal) {
      throw new Error('Unsichere HTTP-API-Origin abgelehnt');
    }
    if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') {
      throw new Error('Ungültige API-Origin');
    }
    url = parsed.href;
  } else {
    url = `${API_BASE}${path}`;
  }
  let isApi = true;
  if (/^https?:\/\//i.test(path)) {
    try {
      const u = new URL(path, window.location.origin);
      isApi = u.origin === window.location.origin && (u.pathname === '/api' || u.pathname.startsWith('/api/'));
    } catch { isApi = false; }
  }
  const headers = { 'Content-Type': 'application/json', ...(options.headers || {}) };
  if (state.authToken && isApi) headers.Authorization = 'Bearer ' + state.authToken;
  const { headers: _h, ...rest } = options;
  const config = { ...rest, headers };
  const res = await fetch(url, config);
  if (res.status === 401 && state.authConfig && state.authConfig.auth_required) {
    clearAuthToken();
    showAuthOverlay();
    throw new Error('Nicht angemeldet');
  }
  if (!res.ok) {
    let msg = `HTTP ${res.status}`;
    try {
      const errBody = await res.json();
      msg = errBody.detail || errBody.error || errBody.message || msg;
      if (typeof msg !== 'string') msg = JSON.stringify(msg);
    } catch { /* non-JSON error body */ }
    throw new Error(msg);
  }
  setConnectionStatus(true);
  if (res.status === 204) return null;
  const text = await res.text();
  return text ? JSON.parse(text) : null;
}

function normalizeList(payload, ...keys) {
  if (Array.isArray(payload)) return payload;
  if (payload && typeof payload === 'object') {
    for (const key of keys) {
      if (Array.isArray(payload[key])) return payload[key];
    }
    if (Array.isArray(payload.data)) return payload.data;
    if (Array.isArray(payload.items)) return payload.items;
  }
  return [];
}

function openModal(id) {
  const dialog = document.getElementById(id);
  if (dialog && typeof dialog.showModal === 'function' && !dialog.open) dialog.showModal();
}

function closeModal(id) {
  if (id === 'modal-import-recipe') {
    stopImportJobPolling();
    importJobInFlight = false;
    setImportControlsDisabled(false);
    showImportJobStatus('');
  }
  const dialog = document.getElementById(id);
  if (dialog && dialog.open) dialog.close();
}

function askConfirm(title, text, action) {
  $('#modal-confirm-title').textContent = title;
  $('#modal-confirm-text').textContent = text;
  state.confirmAction = action;
  openModal('modal-confirm');
}

/* ==================== Navigation ==================== */

function switchTab(tab) {
  state.activeTab = tab;
  $$('[data-tab]').forEach((btn) => {
    const active = btn.dataset.tab === tab;
    btn.classList.toggle('active', active);
    btn.setAttribute('aria-selected', String(active));
    btn.tabIndex = active ? 0 : -1;
  });
  $$('.view').forEach((section) => {
    const isMatch = section.id === `view-${tab}`;
    section.hidden = !isMatch;
    section.classList.toggle('active', isMatch);
  });
  if (tab === 'scan') focusScannerInput();
  else if (state.cameraRunning) stopCameraScanner();
}

function focusScannerInput() {
  const input = $('#scan-barcode-input');
  if (!input || state.activeTab !== 'scan' || $('dialog[open]')) return;
  setTimeout(() => input.focus(), 50);
}

/* ==================== Tab 1: Kühlschrank ==================== */

function normalizeItem(raw) {
  return {
    id: raw.id,
    name: raw.name || 'Unbenannt',
    quantity: Number(raw.quantity ?? 1),
    unit: raw.unit || 'Stk',
    location: raw.location || 'fridge',
    category: raw.category || '',
    expiry_date: raw.expiry_date || raw.expiryDate || '',
    barcode: raw.barcode || '',
    is_favorite: Boolean(raw.is_favorite ?? raw.isFavorite ?? false),
    min_quantity: Math.max(0, Number(raw.min_quantity ?? raw.minQuantity ?? 0) || 0),
  };
}

async function loadInventory() {
  state.inventoryLoading = true;
  renderInventory();
  try {
    const data = await apiFetch('/items');
    state.items = normalizeList(data, 'items').map(normalizeItem);
  } catch (err) {
    setConnectionStatus(false, `Inventar konnte nicht geladen werden (${err.message}).`);
  } finally {
    state.inventoryLoading = false;
    renderInventory();
  }
}

function renderInventory() {
  const container = $('#inventory-list');
  if (!container) return;
  if (state.inventoryLoading) {
    container.innerHTML = Array.from({ length: 6 }, () => '<div class="skeleton-card"></div>').join('');
    return;
  }

  const expiringCount = state.items.filter((i) => getExpiryStatus(i.expiry_date).key === 'expiring').length;
  const expiredCount = state.items.filter((i) => getExpiryStatus(i.expiry_date).key === 'expired').length;
  $('#kpi-inv-total').textContent = String(state.items.length);
  const addBtnLabel = $('#btn-add-item span');
  if (addBtnLabel) addBtnLabel.textContent = state.items.length === 0 ? 'Ersten Artikel hinzufügen' : 'Artikel hinzufügen';
  $('#kpi-inv-expiring').textContent = String(expiringCount);
  $('#kpi-inv-expired').textContent = String(expiredCount);
  const badgeInv = $('#nav-badge-inventory');
  const alertTotal = expiringCount + expiredCount;
  if (badgeInv) { badgeInv.hidden = alertTotal === 0; badgeInv.textContent = String(alertTotal); }

  const query = state.inventorySearch.trim().toLowerCase();
  const filtered = state.items.filter((item) => {
    if (state.inventoryLocation !== 'all' && item.location !== state.inventoryLocation) return false;
    if (state.inventoryFavoritesOnly && !item.is_favorite) return false;
    const statusKey = getExpiryStatus(item.expiry_date).key;
    if (state.inventoryExpiryFilter === 'expiring' && statusKey !== 'expiring') return false;
    if (state.inventoryExpiryFilter === 'expired' && statusKey !== 'expired') return false;
    if (query) {
      const hay = `${item.name} ${item.category} ${item.barcode} ${item.location} ${LOCATION_LABELS[item.location] || ''}`.toLowerCase();
      if (!hay.includes(query)) return false;
    }
    return true;
  });

  if (filtered.length === 0) {
    const hasItems = state.items.length > 0;
    container.innerHTML = `
      <div class="empty-state">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75"><rect x="5" y="2" width="14" height="20" rx="3"/><line x1="5" y1="9" x2="19" y2="9"/><line x1="8" y1="12" x2="8" y2="16"/></svg>
        <h3>${hasItems ? 'Keine passenden Artikel' : 'Dein Kühlschrank ist noch leer'}</h3>
        <p>${hasItems ? 'Passe Suche oder Filter an, um deinen Bestand zu sehen.' : 'Füge deinen ersten Artikel hinzu oder scanne einen Barcode, um loszulegen.'}</p>
        ${hasItems ? '<button type="button" class="btn btn-secondary" id="btn-clear-inv-filters">Filter zurücksetzen</button>'
          : '<div class="empty-actions"><button type="button" class="btn btn-primary" data-action="add-first-item">Ersten Artikel hinzufügen</button><button type="button" class="btn btn-secondary" data-action="tab-scan">Barcode scannen</button></div>'}
      </div>`;
    return;
  }

  // Group batches of the same product (same barcode/name) within the same location.
  // Location is included so Kühlschrank vs Gefrierfach items never merge into one card.
  const groups = new Map();
  for (const item of filtered) {
    const identity = (item.barcode && item.barcode.trim())
      ? `bc:${item.barcode.trim()}`
      : `nm:${String(item.name || '').trim().toLowerCase()}`;
    const key = `${identity}|loc:${String(item.location || '').trim().toLowerCase()}`;
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(item);
  }

  // Sort batches within each group by soonest expiry (undated last)
  for (const batches of groups.values()) {
    batches.sort((a, b) => {
      if (!a.expiry_date && !b.expiry_date) return 0;
      if (!a.expiry_date) return 1;
      if (!b.expiry_date) return -1;
      return String(a.expiry_date).localeCompare(String(b.expiry_date));
    });
  }

  const renderBatchRow = (item, compact = false) => {
    const st = getExpiryStatus(item.expiry_date);
    const dateStr = item.expiry_date ? formatDateDE(item.expiry_date) : 'Kein Datum';
    return `
      <div class="batch-row ${compact ? 'batch-row-compact' : ''}" data-item-id="${escapeHtml(item.id)}">
        <div class="batch-row-info">
          <span class="batch-qty">${escapeHtml(formatQuantity(item.quantity))} ${escapeHtml(item.unit)}</span>
          <span class="badge ${st.badgeClass}" title="Ablaufdatum: ${escapeHtml(dateStr)}">${st.icon} ${escapeHtml(dateStr)}</span>
        </div>
        <div class="batch-row-actions">
          <div class="stepper stepper-sm" role="group" aria-label="Menge ändern für ${escapeHtml(item.name)}">
            <button type="button" class="stepper-btn" data-qty-delta="-1" data-id="${escapeHtml(item.id)}" aria-label="Menge verringern">−</button>
            <button type="button" class="stepper-btn" data-qty-delta="1" data-id="${escapeHtml(item.id)}" aria-label="Menge erhöhen">+</button>
          </div>
          <button type="button" class="btn btn-sm btn-ghost" data-edit-item="${escapeHtml(item.id)}" aria-label="${escapeHtml(item.name)} bearbeiten" title="Bearbeiten">✎ Bearbeiten</button>
        </div>
      </div>`;
  };

  container.innerHTML = Array.from(groups.values()).map((batches) => {
    const first = batches[0];
    const locLabel = LOCATION_LABELS[first.location] || first.location;
    const catBadge = first.category && first.category.toLowerCase() !== locLabel.toLowerCase()
      ? `<span class="badge badge-neutral">${escapeHtml(first.category)}</span>` : '';

    const minStockBadge = first.min_quantity > 0
      ? `<span class="badge badge-min-stock" title="Mindestbestand für Auto-Nachkauf">Min. ${escapeHtml(formatQuantity(first.min_quantity))}</span>` : '';

    if (batches.length === 1) {
      const item = batches[0];
      const st = getExpiryStatus(item.expiry_date);
      const dateStr = item.expiry_date ? formatDateDE(item.expiry_date) : 'Kein Datum';
      const favTitle = item.is_favorite ? 'Favorit entfernen' : 'Als Favorit markieren';
      return `
        <article class="item-card ${st.cardClass}" data-item-id="${escapeHtml(item.id)}">
          <div class="item-card-top">
            <div>
              <h3 class="item-title">${escapeHtml(item.name)}</h3>
              <div class="item-meta">
                <span class="badge badge-neutral">${escapeHtml(locLabel)}</span>
                ${catBadge}
                ${minStockBadge}
                <span class="badge ${st.badgeClass}">${st.icon} ${escapeHtml(st.label)}</span>
              </div>
            </div>
            <div class="item-card-actions">
              <button type="button" class="star-btn ${item.is_favorite ? 'is-favorite' : ''}" data-toggle-favorite="${escapeHtml(item.id)}" aria-pressed="${item.is_favorite}" aria-label="${favTitle}" title="${favTitle}">${item.is_favorite ? '★' : '☆'}</button>
              <button type="button" class="btn btn-icon btn-ghost" data-edit-item="${escapeHtml(item.id)}" aria-label="${escapeHtml(item.name)} bearbeiten" title="Bearbeiten">✎</button>
            </div>
          </div>
          <div class="item-card-bottom">
            <div class="stepper" role="group" aria-label="Menge ändern für ${escapeHtml(item.name)}">
              <button type="button" class="stepper-btn" data-qty-delta="-1" data-id="${escapeHtml(item.id)}" aria-label="Menge verringern">−</button>
              <span class="stepper-val">${escapeHtml(formatQuantity(item.quantity))} ${escapeHtml(item.unit)}</span>
              <button type="button" class="stepper-btn" data-qty-delta="1" data-id="${escapeHtml(item.id)}" aria-label="Menge erhöhen">+</button>
            </div>
            <span class="muted-text" title="Ablaufdatum">${escapeHtml(dateStr)}</span>
          </div>
        </article>`;
    }

    // Multiple batches: one combined card with sum quantity, soonest expiry badge, expandable batch list
    const totalQty = batches.reduce((sum, b) => sum + (Number(b.quantity) || 0), 0);
    const unit = first.unit || 'Stk';
    const mixedUnits = batches.some((b) => b.unit && b.unit !== unit);
    const qtyLabel = `${escapeHtml(formatQuantity(totalQty))} ${mixedUnits ? '' : escapeHtml(unit)}`.trim();
    const soonest = batches.find((b) => b.expiry_date) || null;
    const soonestSt = getExpiryStatus(soonest ? soonest.expiry_date : '');
    const soonestLabel = soonest
      ? `${soonestSt.icon} ${escapeHtml(formatDateDE(soonest.expiry_date))} · ${escapeHtml(soonestSt.label)}`
      : '• Kein Datum';
    // Prefer earliest expiry status for the card border color
    const worstSt = batches
      .filter((b) => b.expiry_date)
      .map((b) => getExpiryStatus(b.expiry_date))
      .sort((a, b) => (a.key === 'expired' ? -2 : a.key === 'expiring' ? -1 : 0) - (b.key === 'expired' ? -2 : b.key === 'expiring' ? -1 : 0))[0] || soonestSt;
    const groupIdentity = (batches[0].barcode && batches[0].barcode.trim())
      ? `bc:${batches[0].barcode.trim()}`
      : `nm:${String(first.name || '').trim().toLowerCase()}`;
    const groupKey = `${groupIdentity}|loc:${String(first.location || '').trim().toLowerCase()}`;
    const batchId = `batches-${escapeHtml(String(batches.map((b) => b.id).join('-')))}`;
    const batchExpanded = state.expandedBatches.has(groupKey);

    const isGroupFavorite = batches.some((b) => b.is_favorite);
    const groupMinStock = Math.max(0, ...batches.map((b) => b.min_quantity));
    const groupMinBadge = groupMinStock > 0
      ? `<span class="badge badge-min-stock" title="Mindestbestand für Auto-Nachkauf">Min. ${escapeHtml(formatQuantity(groupMinStock))}</span>` : '';
    const groupFavTitle = isGroupFavorite ? 'Favorit entfernen' : 'Als Favorit markieren';
    const groupFavId = batches.find((b) => b.is_favorite)?.id ?? first.id;

    return `
      <article class="item-card item-card-group ${worstSt.cardClass}" data-group-key="${escapeHtml(groupKey)}">
        <div class="item-card-top">
          <div>
            <h3 class="item-title">${escapeHtml(first.name)}</h3>
            <div class="item-meta">
              <span class="badge badge-neutral">${escapeHtml(locLabel)}</span>
              ${catBadge}
              ${groupMinBadge}
              <span class="badge badge-batches">${batches.length} Chargen</span>
              <span class="badge ${soonestSt.badgeClass}">${soonestLabel}</span>
            </div>
          </div>
          <div class="item-card-actions">
            <button type="button" class="star-btn ${isGroupFavorite ? 'is-favorite' : ''}" data-toggle-favorite="${escapeHtml(groupFavId)}" aria-pressed="${isGroupFavorite}" aria-label="${groupFavTitle}" title="${groupFavTitle}">${isGroupFavorite ? '★' : '☆'}</button>
          </div>
        </div>
        <div class="item-card-bottom">
          <div class="group-total" aria-label="Gesamtmenge">
            <span class="group-total-val">${qtyLabel}</span>
            <span class="muted-text">Gesamt</span>
          </div>
          <button type="button" class="btn btn-sm btn-secondary" data-toggle-batches="${batchId}" data-batch-group="${escapeHtml(groupKey)}" aria-expanded="${batchExpanded}" aria-controls="${batchId}">
            ${batchExpanded ? 'Chargen verbergen ▴' : 'Chargen anzeigen ▾'}
          </button>
        </div>
        <div class="batch-list" id="${batchId}" ${batchExpanded ? '' : 'hidden'}>
          ${batches.map((b) => renderBatchRow(b, true)).join('')}
        </div>
      </article>`;
  }).join('');
}

async function adjustItemQuantity(id, delta) {
  const item = state.items.find((i) => String(i.id) === String(id));
  if (!item) return;
  try {
    const res = await apiFetch(`/items/${encodeURIComponent(id)}/adjust`, {
      method: 'POST', body: JSON.stringify({ delta, auto_add_to_shopping: true }),
    });
    if (res && res.deleted) {
      await Promise.all([loadInventory(), loadShopping()]);
    } else {
      if (res && res.quantity !== undefined) item.quantity = Number(res.quantity);
      else if (res && res.item && res.item.quantity !== undefined) item.quantity = Number(res.item.quantity);
      else item.quantity = Math.max(0, Math.round(item.quantity + delta));
      renderInventory();
      if (res && res.added_to_shopping) loadShopping();
    }
    loadRecipes();
  } catch (err) {
    showToast(`Fehler beim Aktualisieren: ${err.message}`, 'danger');
  }
}

function getItemGroupBatches(item) {
  const identity = (item.barcode && item.barcode.trim())
    ? `bc:${item.barcode.trim()}`
    : `nm:${String(item.name || '').trim().toLowerCase()}`;
  const key = `${identity}|loc:${String(item.location || '').trim().toLowerCase()}`;
  return state.items.filter((other) => {
    const otherIdentity = (other.barcode && other.barcode.trim())
      ? `bc:${other.barcode.trim()}`
      : `nm:${String(other.name || '').trim().toLowerCase()}`;
    return `${otherIdentity}|loc:${String(other.location || '').trim().toLowerCase()}` === key;
  });
}

async function toggleItemFavorite(id) {
  const item = state.items.find((i) => String(i.id) === String(id));
  if (!item) return;
  const batches = getItemGroupBatches(item);
  const isGroupFavorite = batches.some((b) => b.is_favorite);
  const nextFavorite = !isGroupFavorite;
  try {
    await Promise.all(batches.map((b) => apiFetch(`/items/${encodeURIComponent(b.id)}`, {
      method: 'PUT',
      body: JSON.stringify({ is_favorite: nextFavorite }),
    })));
    batches.forEach((b) => { b.is_favorite = nextFavorite; });
    renderInventory();
    showToast(nextFavorite ? `★ ${item.name} als Favorit markiert.` : `Favorit für ${item.name} entfernt.`);
  } catch (err) {
    showToast(`Favorit konnte nicht gespeichert werden: ${err.message}`, 'danger');
  }
}

window.openItemModal = function openItemModal(item = null) {
  $('#modal-item-title').textContent = item ? 'Artikel bearbeiten' : 'Artikel hinzufügen';
  $('#item-id').value = item ? item.id : '';
  $('#item-name').value = item ? item.name : '';
  $('#item-qty').value = item ? item.quantity : 1;
  $('#item-unit').value = item ? item.unit : 'Stk';
  $('#item-location').value = item ? item.location : 'fridge';
  $('#item-category').value = item ? item.category : '';
  $('#item-expiry').value = item && item.expiry_date ? String(item.expiry_date).slice(0, 10) : '';
  $('#item-barcode').value = item ? item.barcode : '';
  $('#item-min-quantity').value = item ? item.min_quantity : 0;
  $('#item-is-favorite').checked = Boolean(item && item.is_favorite);
  $('#btn-delete-item').hidden = !item;
  openModal('modal-item');
};

async function handleSaveItem(event) {
  event.preventDefault();
  const submitBtn = $('#btn-save-item');
  if (submitBtn?.disabled) return;
  const originalText = submitBtn?.textContent;
  if (submitBtn) { submitBtn.disabled = true; submitBtn.textContent = 'Speichere…'; }
  const id = $('#item-id').value.trim();
  const payload = {
    name: $('#item-name').value.trim(),
    quantity: Math.max(1, Math.round(Number($('#item-qty').value) || 1)),
    unit: $('#item-unit').value.trim() || 'Stk',
    location: $('#item-location').value,
    category: $('#item-category').value.trim() || null,
    expiry_date: $('#item-expiry').value || null,
    barcode: $('#item-barcode').value.trim() || null,
    is_favorite: $('#item-is-favorite').checked,
    min_quantity: Math.max(0, Math.round(Number($('#item-min-quantity').value) || 0)),
  };
  try {
    if (id) {
      await apiFetch(`/items/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(payload) });
      showToast('Artikel aktualisiert.');
    } else {
      await apiFetch('/items', { method: 'POST', body: JSON.stringify(payload) });
      showToast('Artikel hinzugefügt.');
    }
    closeModal('modal-item');
    await Promise.all([loadInventory(), loadRecipes()]);
  } catch (err) {
    showToast(`Speichern fehlgeschlagen: ${err.message}`, 'danger');
  } finally {
    if (submitBtn) { submitBtn.disabled = false; submitBtn.textContent = originalText || 'Speichern'; }
  }
}

async function handleDeleteItem() {
  const id = $('#item-id').value.trim();
  if (!id) return;
  askConfirm('Artikel löschen?', 'Dieser Artikel wird aus dem Bestand entfernt.', async () => {
    try {
      await apiFetch(`/items/${encodeURIComponent(id)}`, { method: 'DELETE' });
      closeModal('modal-item');
      showToast('Artikel gelöscht.');
      await Promise.all([loadInventory(), loadRecipes()]);
    } catch (err) {
      showToast(`Löschen fehlgeschlagen: ${err.message}`, 'danger');
    }
  });
}

/* ==================== Tab 2: Essensplan ==================== */

function normalizeMealEntry(raw) {
  const date = raw.plan_date || raw.date || raw.day || '';
  const recipeRef = raw.recipe_id ?? raw.recipeId ?? null;
  const recipe = recipeRef !== null ? state.recipes.find((r) => String(r.id) === String(recipeRef)) : null;
  const title = raw.custom_title || raw.recipe_name || raw.title || raw.name || (recipe ? recipe.title : '');
  const type = raw.meal_type || raw.mealType || 'lunch';
  return {
    id: raw.id,
    date: String(date).slice(0, 10),
    meal_type: MEAL_TYPE_LABELS[type] ? type : 'lunch',
    title: title || 'Mahlzeit',
    recipe_id: recipeRef,
    servings: Number(raw.servings ?? 2),
    notes: raw.notes || '',
  };
}

async function loadMealPlan() {
  state.mealPlanLoading = true;
  renderMealPlan();
  try {
    const start = isoFromDate(state.mealWeekStart);
    const end = isoFromDate(addDaysToDate(state.mealWeekStart, 6));
    const data = await apiFetch(`/meal-plan?start=${encodeURIComponent(start)}&end=${encodeURIComponent(end)}`);
    state.mealPlan = normalizeList(data, 'entries', 'meals', 'plan').map(normalizeMealEntry);
  } catch (err) {
    setConnectionStatus(false, `Essensplan konnte nicht geladen werden (${err.message}).`);
  } finally {
    state.mealPlanLoading = false;
    renderMealPlan();
  }
}

function renderMealPlan() {
  const board = $('#meal-plan-board');
  if (!board) return;
  const start = state.mealWeekStart;
  const days = Array.from({ length: 7 }, (_, i) => addDaysToDate(start, i));
  const today = todayISO();
  const isThisWeek = isoFromDate(start) === isoFromDate(mondayOf(new Date()));
  $('#week-label').textContent = isThisWeek ? 'Diese Woche' : `Woche vom ${formatDateDE(isoFromDate(start))}`;
  $('#week-range').textContent = `${formatDateDE(isoFromDate(days[0]))} – ${formatDateDE(isoFromDate(days[6]))}`;
  $('#btn-week-today').hidden = isThisWeek;

  if (state.mealPlanLoading) {
    board.innerHTML = '<div style="padding:var(--s5)"><div class="skeleton-card"></div></div>';
    return;
  }

  const header = `<div class="meal-grid-head" style="background:var(--surface-subtle)">Mahlzeit</div>` + days.map((d) => {
    const iso = isoFromDate(d);
    const isToday = iso === today;
    return `<div class="meal-grid-head ${isToday ? 'today' : ''}"><span class="day-name">${DAY_NAMES[(d.getDay() + 6) % 7]}${isToday ? ' · Heute' : ''}</span><span class="day-date">${d.getDate()}.${String(d.getMonth() + 1).padStart(2, '0')}</span></div>`;
  }).join('');

  const rows = MEAL_SLOTS.map((slot) => {
    let html = `<div class="meal-slot-label">${escapeHtml(slot.label)}</div>`;
    days.forEach((d) => {
      const iso = isoFromDate(d);
      const isToday = iso === today;
      const entries = state.mealPlan.filter((m) => m.date === iso && m.meal_type === slot.type);
      html += `<div class="meal-cell ${isToday ? 'today-col' : ''}">`;
      if (entries.length === 0) {
        html += `<button type="button" class="meal-add-empty" data-plan-date="${iso}" data-plan-slot="${escapeHtml(slot.type)}">+ Mahlzeit planen</button>`;
      } else {
        entries.forEach((m) => {
          html += `
            <div class="meal-entry">
              <span class="meal-entry-title">${escapeHtml(m.title)}</span>
              <div class="meal-entry-meta">
                <span>${m.servings} Pers.</span>
                <div class="meal-entry-actions">
                  <button type="button" data-edit-meal="${escapeHtml(m.id)}" aria-label="Eintrag bearbeiten" title="Bearbeiten">✎</button>
                  <button type="button" data-delete-meal="${escapeHtml(m.id)}" aria-label="Eintrag löschen" title="Löschen">✕</button>
                </div>
              </div>
            </div>`;
        });
        html += `<button type="button" class="meal-add-empty" data-plan-date="${iso}" data-plan-slot="${escapeHtml(slot.type)}">+ Weitere</button>`;
      }
      html += '</div>';
    });
    return html;
  }).join('');

  board.innerHTML = `<div class="meal-grid">${header}${rows}</div>`;
}

function setMealServings(value) {
  state.mealServings = Math.max(1, Math.min(20, Number(value) || 1));
  $('#meal-servings-val').textContent = `${state.mealServings} ${state.mealServings === 1 ? 'Person' : 'Personen'}`;
}

function refreshMealRecipeSelect() {
  const select = $('#meal-recipe');
  const prev = select.value;
  select.innerHTML = '<option value="">— Freie Mahlzeit —</option>' +
    state.recipes.map((r) => `<option value="${escapeHtml(r.id)}">${escapeHtml(r.title)}</option>`).join('');
  if (prev && Array.from(select.options).some((o) => o.value === prev)) select.value = prev;
  syncMealTitleFromRecipe();
}

function syncMealTitleFromRecipe() {
  const rid = $('#meal-recipe').value;
  const recipe = state.recipes.find((r) => String(r.id) === String(rid));
  if (recipe) {
    $('#meal-text').value = recipe.title;
    $('#meal-text').readOnly = true;
    setMealServings(recipe.servings);
  } else {
    $('#meal-text').readOnly = false;
  }
}

window.openMealModal = function openMealModal(entry = null, presetDate = null, presetSlot = null) {
  refreshMealRecipeSelect();
  $('#form-meal').reset();
  $('#meal-id').value = entry ? entry.id : '';
  $('#meal-date').value = entry ? entry.date : (presetDate || todayISO());
  const slotType = entry ? entry.meal_type : (presetSlot || 'lunch');
  $('#meal-slot').value = MEAL_TYPE_LABELS[slotType] ? slotType : 'lunch';
  $('#meal-recipe').value = entry && entry.recipe_id ? String(entry.recipe_id) : '';
  $('#meal-text').value = entry && !entry.recipe_id ? entry.title : '';
  setMealServings(entry ? entry.servings : 2);
  syncMealTitleFromRecipe();
  if (entry && entry.recipe_id) {
    // Restore the planned serving count after syncMealTitleFromRecipe() applies the recipe default.
    setMealServings(entry.servings);
    $('#meal-text').value = entry.title;
  }
  $('#btn-delete-meal').hidden = !entry;
  $('#modal-meal-title').textContent = entry ? 'Mahlzeit bearbeiten' : 'Mahlzeit planen';
  openModal('modal-meal');
};

async function handleSaveMeal(event) {
  event.preventDefault();
  const form = $('#form-meal');
  const submitBtn = $('button[type="submit"]', form);
  if (submitBtn?.disabled) return;
  const recipeIdRaw = $('#meal-recipe').value;
  const recipeId = recipeIdRaw ? (Number(recipeIdRaw) || recipeIdRaw) : null;
  const customTitle = recipeId ? null : $('#meal-text').value.trim();
  if (!recipeId && !customTitle) { showToast('Bitte eine Mahlzeit wählen oder eingeben.', 'warn'); return; }
  const originalText = submitBtn?.textContent;
  if (submitBtn) { submitBtn.disabled = true; submitBtn.textContent = 'Speichere…'; }
  const payload = {
    plan_date: $('#meal-date').value,
    meal_type: $('#meal-slot').value,
    servings: state.mealServings,
    recipe_id: recipeId,
    custom_title: customTitle,
  };

  const id = $('#meal-id').value.trim();
  try {
    if (id) {
      await apiFetch(`/meal-plan/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(payload) });
      showToast('Mahlzeit aktualisiert.');
    } else {
      await apiFetch('/meal-plan', { method: 'POST', body: JSON.stringify(payload) });
      showToast('Mahlzeit eingeplant.');
    }
    closeModal('modal-meal');
    await loadMealPlan();
  } catch (err) {
    showToast(`Speichern fehlgeschlagen: ${err.message}`, 'danger');
  } finally {
    if (submitBtn) { submitBtn.disabled = false; submitBtn.textContent = originalText || 'Einplanen'; }
  }
}

async function handleDeleteMeal() {
  const id = $('#meal-id').value.trim();
  if (!id) return;
  try {
    await apiFetch(`/meal-plan/${encodeURIComponent(id)}`, { method: 'DELETE' });
    closeModal('modal-meal');
    showToast('Mahlzeit entfernt.');
    await loadMealPlan();
  } catch (err) {
    showToast(`Löschen fehlgeschlagen: ${err.message}`, 'danger');
  }
}

let mealPlanToShoppingInFlight = false;

async function handleMealPlanToShopping() {
  if (mealPlanToShoppingInFlight) return;
  const btn = $('#btn-mealplan-to-shopping');
  const originalHtml = btn?.innerHTML;
  mealPlanToShoppingInFlight = true;
  if (btn) { btn.disabled = true; btn.textContent = 'Erstelle…'; }
  const start = isoFromDate(state.mealWeekStart);
  const end = isoFromDate(addDaysToDate(state.mealWeekStart, 6));
  try {
    const res = await apiFetch('/meal-plan/to-shopping', {
      method: 'POST', body: JSON.stringify({ start, end }),
    });
    const count = res?.added ?? res?.added_count ?? res?.items?.length;
    showToast(count !== undefined ? `Wocheneinkauf erstellt: ${count} Artikel.` : 'Wocheneinkauf erstellt!');
    await loadShopping();
  } catch (err) {
    showToast(`Wocheneinkauf fehlgeschlagen: ${err.message}`, 'danger');
  } finally {
    mealPlanToShoppingInFlight = false;
    if (btn && originalHtml !== undefined) { btn.disabled = false; btn.innerHTML = originalHtml; }
  }
}

/* ==================== Tab 3: Rezepte ==================== */

function normalizeSteps(rawSteps, instructions) {
  if (Array.isArray(rawSteps) && rawSteps.length > 0) {
    return rawSteps.map((s) => (typeof s === 'string' ? s : (s.text || s.description || s.step || ''))).filter(Boolean);
  }
  if (typeof instructions === 'string' && instructions.trim()) {
    return instructions.split(/\r?\n+/).map((s) => s.replace(/^\s*\d+[.)]\s*/, '').trim()).filter(Boolean);
  }
  return [];
}

function normalizeRecipe(raw) {
  const ingredients = Array.isArray(raw.ingredients)
    ? raw.ingredients.map((ing) => ({
        name: ing.name || '',
        quantity: Number(ing.quantity ?? ing.amount ?? 1),
        unit: ing.unit || 'Stk',
        in_stock: Boolean(ing.in_stock ?? ing.inStock ?? false),
      }))
    : [];

  let matchPct = raw.match_percent ?? raw.match_percentage ?? raw.matchPercentage;
  if (matchPct === undefined || matchPct === null) {
    const inStockCount = ingredients.filter((i) => i.in_stock).length;
    matchPct = ingredients.length > 0 ? Math.round((inStockCount / ingredients.length) * 100) : 0;
  }

  return {
    id: raw.id,
    title: raw.title || raw.name || 'Rezept',
    description: raw.description || '',
    prep_minutes: Number(raw.prep_minutes ?? raw.prep_time ?? 0),
    cook_minutes: Number(raw.cook_minutes ?? raw.cook_time ?? 0),
    total_minutes: Number(raw.total_minutes ?? ((Number(raw.prep_minutes ?? 0) || 0) + (Number(raw.cook_minutes ?? 0) || 0))),
    servings: Number(raw.servings ?? 2),
    instructions: raw.instructions || '',
    steps: normalizeSteps(raw.steps, raw.instructions),
    image_url: safeRecipeUrl(raw.image_url || raw.imageUrl || ''),
    source_url: safeRecipeUrl(raw.source_url || raw.sourceUrl || ''),
    ingredients,
    match_percentage: Math.round(Number(matchPct) || 0),
    expiring_match_count: Math.max(0, Number(raw.expiring_match_count ?? 0) || 0),
    expiring_ingredients: Array.isArray(raw.expiring_ingredients) ? raw.expiring_ingredients.map(String) : [],
  };
}

async function loadRecipes() {
  state.recipesLoading = true;
  renderRecipes();
  try {
    const data = await apiFetch('/recipes');
    state.recipes = normalizeList(data, 'recipes').map(normalizeRecipe);
    refreshMealRecipeSelect();
    if (state.detailRecipeId !== null) renderRecipeDetail();
  } catch (err) {
    setConnectionStatus(false, `Rezepte konnten nicht geladen werden (${err.message}).`);
  } finally {
    state.recipesLoading = false;
    renderRecipes();
  }
}

function renderRecipes() {
  const container = $('#recipes-list');
  if (!container) return;
  if (state.recipesLoading) {
    container.innerHTML = Array.from({ length: 3 }, () => '<div class="skeleton-card"></div>').join('');
    return;
  }
  if (state.recipes.length === 0) {
    container.innerHTML = `
      <div class="empty-state">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75"><path d="M3 2v7c0 1.1.9 2 2 2h4a2 2 0 0 0 2-2V2"/><path d="M7 2v20"/><path d="M21 15V2a5 5 0 0 0-5 5v6c0 1.1.9 2 2 2h3Zm0 0v7"/></svg>
        <h3>Noch keine Rezepte gespeichert</h3>
        <p>Lege dein erstes Rezept an oder importiere eins von Chefkoch — dann siehst du sofort, welche Zutaten schon da sind.</p>
        <div class="empty-actions">
          <button type="button" class="btn btn-primary" data-action="new-recipe">+ Neues Rezept</button>
          <button type="button" class="btn btn-secondary" data-action="import-recipe">Rezept von Chefkoch importieren</button>
        </div>
      </div>`;
    return;
  }

  const leftoversCount = state.recipes.filter((r) => r.expiring_match_count > 0).length;
  const countBadge = $('#leftovers-count');
  if (countBadge) {
    countBadge.textContent = String(leftoversCount);
    countBadge.hidden = leftoversCount === 0;
  }

  const query = state.recipeSearch.trim().toLowerCase();
  const filteredRecipes = state.recipes.filter((recipe) => {
    if (!query) return true;
    const hay = `${recipe.title} ${recipe.description} ${recipe.ingredients.map((i) => i.name).join(' ')} ${recipe.instructions} ${recipe.steps.join(' ')}`.toLowerCase();
    return hay.includes(query);
  });

  if (filteredRecipes.length === 0 && query) {
    container.innerHTML = `
      <div class="empty-state">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75"><circle cx="11" cy="11" r="8"/><line x1="21" y1="21" x2="16.65" y2="16.65"/></svg>
        <h3>Keine passenden Rezepte</h3>
        <p>Für „${escapeHtml(state.recipeSearch.trim())}“ wurde kein Rezept gefunden.</p>
      </div>`;
    return;
  }

  const recipesToRender = (state.useLeftovers
    ? [...filteredRecipes].sort((a, b) =>
        (b.expiring_match_count - a.expiring_match_count) ||
        (b.match_percentage - a.match_percentage))
    : filteredRecipes);

  container.innerHTML = recipesToRender.map((recipe) => {
    const pct = recipe.match_percentage;
    const barTier = pct >= 75 ? 'high' : pct >= 40 ? 'medium' : 'low';
    const missingCount = recipe.ingredients.filter((i) => !i.in_stock).length;
    const timeText = recipe.total_minutes > 0 ? `${recipe.total_minutes} Min.` : '—';
    const expiringCount = recipe.expiring_match_count;
    const expiringNames = recipe.expiring_ingredients.length > 0
      ? recipe.expiring_ingredients.join(', ')
      : recipe.ingredients.filter((i) => i.in_stock).slice(0, expiringCount).map((i) => i.name).join(', ');
    const leftoversBadge = expiringCount > 0
      ? `<div class="recipe-leftovers-badge" title="Verwertet bald ablaufende Zutaten">
           <span>◷ Verwertet ${expiringCount} bald ablaufende ${expiringCount === 1 ? 'Zutat' : 'Zutaten'}</span>
           ${expiringNames ? `<span class="leftovers-names">${escapeHtml(expiringNames)}</span>` : ''}
         </div>` : '';
    const safeImageUrl = safeRecipeUrl(recipe.image_url);
    const safeSourceUrl = safeRecipeUrl(recipe.source_url);
    const cover = safeImageUrl
      ? `<img src="${escapeHtml(safeImageUrl)}" alt="${escapeHtml(recipe.title)}" loading="lazy" referrerpolicy="no-referrer" data-remove-on-error data-mark-parent-failed>`
      : `<div class="recipe-cover-placeholder"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><path d="M3 2v7c0 1.1.9 2 2 2h4a2 2 0 0 0 2-2V2"/><path d="M7 2v20"/><path d="M21 15V2a5 5 0 0 0-5 5v6c0 1.1.9 2 2 2h3Zm0 0v7"/></svg></div>`;
    return `
      <article class="card recipe-card ${state.useLeftovers && expiringCount > 0 ? 'leftovers-highlight' : ''}" data-open-recipe="${escapeHtml(recipe.id)}" tabindex="0" role="button" aria-label="${escapeHtml(recipe.title)} öffnen">
        <div class="recipe-cover">${cover}
          <div class="recipe-cover-tags">
            <span class="badge ${pct >= 75 ? 'badge-fresh' : pct >= 40 ? 'badge-warning' : 'badge-expired'}">${pct >= 75 ? '✓' : pct >= 40 ? '◷' : '✕'} ${pct}% da</span>
            ${safeSourceUrl ? '<span class="badge badge-neutral">↗ Import</span>' : ''}
          </div>
        </div>
        <div class="recipe-card-body">
          <div>
            <h2>${escapeHtml(recipe.title)}</h2>
            ${recipe.description ? `<p class="recipe-description">${escapeHtml(recipe.description)}</p>` : ''}
            ${leftoversBadge}
          </div>
          <div class="recipe-meta-row">
            <span class="meta-pill">◷ ${escapeHtml(timeText)}</span>
            <span class="meta-pill">◉ ${recipe.servings} ${recipe.servings === 1 ? 'Portion' : 'Portionen'}</span>
            <span class="meta-pill">${recipe.steps.length} ${recipe.steps.length === 1 ? 'Schritt' : 'Schritte'}</span>
          </div>
          <div class="progress-wrap">
            <div class="progress-label-row"><span>Vorrat-Abdeckung</span><span>${pct}% vorhanden</span></div>
            <div class="progress-track" role="progressbar" aria-valuenow="${pct}" aria-valuemin="0" aria-valuemax="100">
              <div class="progress-fill ${barTier}" style="width:${pct}%"></div>
            </div>
          </div>
          <div class="recipe-card-footer">
            <span>${missingCount === 0 ? '✓ Alles vorrätig' : `✕ ${missingCount} ${missingCount === 1 ? 'Zutat fehlt' : 'Zutaten fehlen'}`}</span>
            <span style="color:var(--teal)">Details →</span>
          </div>
        </div>
      </article>`;
  }).join('');
}

function openRecipeDetail(recipeId) {
  state.detailRecipeId = recipeId;
  const recipe = state.recipes.find((r) => String(r.id) === String(recipeId));
  if (!recipe) return;
  state.detailServings = recipe.servings;
  state.detailDoneSteps = new Set();
  renderRecipeDetail();
  openModal('modal-recipe-detail');
}

function setDetailServings(value) {
  state.detailServings = Math.max(1, Math.min(30, Number(value) || 1));
  renderRecipeDetail();
}

function renderRecipeDetail() {
  const recipe = state.recipes.find((r) => String(r.id) === String(state.detailRecipeId));
  const body = $('#detail-recipe-body');
  const footer = $('#detail-recipe-footer');
  if (!recipe || !body) return;

  const metaParts = [];
  if (recipe.prep_minutes > 0) metaParts.push(`Vorbereitung ${recipe.prep_minutes} Min.`);
  if (recipe.cook_minutes > 0) metaParts.push(`Kochzeit ${recipe.cook_minutes} Min.`);
  if (recipe.total_minutes > 0) metaParts.push(`Gesamt ${recipe.total_minutes} Min.`);
  $('#detail-recipe-title').textContent = recipe.title;
  $('#detail-recipe-meta').textContent = metaParts.join(' · ') || 'Rezept';
  const factor = state.detailServings / Math.max(1, recipe.servings);

  const ingredientsHtml = recipe.ingredients.length === 0
    ? '<div class="empty-state compact"><p>Für dieses Rezept sind noch keine Zutaten hinterlegt.</p></div>'
    : `<ul class="detail-ingredients">${recipe.ingredients.map((ing) => {
        const qty = formatQuantity(ing.quantity * factor);
        return `
          <li class="detail-ingredient ${ing.in_stock ? 'stock' : 'missing'}">
            <span class="detail-ingredient-name">${ing.in_stock ? '✓' : '✕'} ${escapeHtml(ing.name)}</span>
            <span class="detail-ingredient-qty">${escapeHtml(qty)} ${escapeHtml(ing.unit)} · ${ing.in_stock ? 'Vorrätig' : 'Fehlt'}</span>
          </li>`;
      }).join('')}</ul>`;

  const stepsHtml = recipe.steps.length === 0
    ? '<div class="empty-state compact"><p>Für dieses Rezept gibt es noch keine Schritt-für-Schritt-Anleitung.</p></div>'
    : `<ol class="steps-list">${recipe.steps.map((step, idx) => {
        const done = state.detailDoneSteps.has(idx);
        return `
          <li class="step-item ${done ? 'done' : ''}" data-toggle-step="${idx}" tabindex="0" role="checkbox" aria-checked="${done}">
            <span class="step-num">${done ? '✓' : idx + 1}</span>
            <span class="step-text">${escapeHtml(step)}</span>
          </li>`;
      }).join('')}</ol>`;

  const missingCount = recipe.ingredients.filter((i) => !i.in_stock).length;
  const safeImageUrl = safeRecipeUrl(recipe.image_url);
  const safeSourceUrl = safeRecipeUrl(recipe.source_url);
  body.innerHTML = `
    ${safeImageUrl ? `<div class="detail-hero"><img src="${escapeHtml(safeImageUrl)}" alt="${escapeHtml(recipe.title)}" referrerpolicy="no-referrer" data-remove-on-error></div>` : ''}
    ${recipe.description ? `<p class="muted-text" style="margin:0">${escapeHtml(recipe.description)}</p>` : ''}
    <div class="detail-servings-bar">
      <strong>Portionen anpassen</strong>
      <div class="stepper" role="group" aria-label="Personenanzahl">
        <button type="button" class="stepper-btn" data-detail-servings="-1" aria-label="Weniger Personen">−</button>
        <span class="stepper-val">${state.detailServings} ${state.detailServings === 1 ? 'Person' : 'Personen'}</span>
        <button type="button" class="stepper-btn" data-detail-servings="1" aria-label="Mehr Personen">+</button>
      </div>
    </div>
    ${safeSourceUrl ? `<a class="source-link" href="${escapeHtml(safeSourceUrl)}" target="_blank" rel="noopener noreferrer"><svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" style="vertical-align:-2px"><path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"/><path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/></svg> Quelle: ${escapeHtml(new URL(safeSourceUrl).hostname)} ↗</a>` : ''}
    <section class="detail-section">
      <h3>Zutaten <span class="muted-text">(${recipe.ingredients.length} · skaliert für ${state.detailServings} ${state.detailServings === 1 ? 'Person' : 'Personen'})</span></h3>
      ${ingredientsHtml}
    </section>
    <section class="detail-section">
      <h3>Schritt-für-Schritt-Anleitung <span class="muted-text">(${state.detailDoneSteps.size}/${recipe.steps.length} erledigt)</span></h3>
      ${stepsHtml}
    </section>
    ${recipe.instructions && recipe.steps.length > 0 ? `<section class="detail-section"><h3>Notizen</h3><p class="muted-text" style="margin:0">${escapeHtml(recipe.instructions)}</p></section>` : ''}`;

  footer.innerHTML = `
    <button type="button" class="btn btn-secondary" data-detail-edit="${escapeHtml(recipe.id)}">Bearbeiten</button>
    <button type="button" class="btn btn-danger-outline" data-detail-delete="${escapeHtml(recipe.id)}">Löschen</button>
    ${missingCount > 0 ? `<button type="button" class="btn btn-secondary" data-detail-missing="${escapeHtml(recipe.id)}">✕ Fehlende auf Einkaufsliste (${missingCount})</button>` : ''}
    <button type="button" class="btn btn-primary" data-detail-cook="${escapeHtml(recipe.id)}">✓ Gekocht (${state.detailServings} ${state.detailServings === 1 ? 'Person' : 'Personen'})</button>`;
}

window.openNewRecipeModal = function openNewRecipeModal(prefill = null) {
  $('#form-recipe').reset();
  $('#recipe-id').value = prefill?.id || '';
  $('#modal-recipe-title').textContent = prefill?.id ? 'Rezept bearbeiten' : (prefill ? 'Importiertes Rezept prüfen & speichern' : 'Neues Rezept');
  $('#recipe-title').value = prefill?.title || '';
  $('#recipe-description').value = prefill?.description || '';
  $('#recipe-prep').value = prefill?.prep_minutes ?? 15;
  $('#recipe-cook').value = prefill?.cook_minutes ?? 20;
  $('#recipe-servings').value = prefill?.servings ?? 2;
  $('#recipe-image-url').value = safeRecipeUrl(prefill?.image_url);
  $('#recipe-source-url').value = safeRecipeUrl(prefill?.source_url);
  $('#recipe-instructions').value = prefill?.instructions || '';

  const ingEditor = $('#recipe-ingredients-editor');
  ingEditor.innerHTML = '';
  const ings = Array.isArray(prefill?.ingredients) && prefill.ingredients.length > 0 ? prefill.ingredients : [{ name: '', quantity: 1, unit: 'Stk' }, { name: '', quantity: 1, unit: 'Stk' }];
  ings.forEach((i) => addIngredientRow(i.name, i.quantity, i.unit));

  const stepEditor = $('#recipe-steps-editor');
  stepEditor.innerHTML = '';
  const steps = Array.isArray(prefill?.steps) && prefill.steps.length > 0 ? prefill.steps : [''];
  steps.forEach((s) => addStepRow(s));

  const note = $('#recipe-import-note');
  if (prefill && !prefill.id) {
    note.textContent = 'Rezeptdaten wurden geladen. Prüfe Zutaten und Schritte und speichere das Rezept.';
    note.hidden = false;
  } else {
    note.hidden = true;
  }
  openModal('modal-recipe');
};

let importMode = 'url';

function setImportMode(mode) {
  importMode = mode === 'text' ? 'text' : 'url';
  const isUrl = importMode === 'url';
  $('#import-url-section').hidden = !isUrl;
  $('#import-text-section').hidden = isUrl;
  $('#import-url').required = isUrl;
  $('#import-text').required = !isUrl;
  const urlTab = $('#btn-import-mode-url');
  const textTab = $('#btn-import-mode-text');
  if (urlTab) { urlTab.classList.toggle('active', isUrl); urlTab.setAttribute('aria-selected', String(isUrl)); }
  if (textTab) { textTab.classList.toggle('active', !isUrl); textTab.setAttribute('aria-selected', String(!isUrl)); }
  const asyncBtn = $('#btn-import-async');
  if (asyncBtn) asyncBtn.hidden = !isUrl;
  const submit = $('#btn-import-submit');
  if (submit) submit.textContent = isUrl ? 'Rezept laden' : 'Rezepttext analysieren';
  clearImportError();
}

function showImportedRecipe(data, sourceUrl = '') {
  closeModal('modal-import-recipe');
  const prefill = normalizeRecipe({ ...data, source_url: data?.source_url || sourceUrl || '' });
  openNewRecipeModal(prefill);
}

window.openImportRecipeModal = function openImportRecipeModal() {
  $('#form-import-recipe').reset();
  clearImportError();
  showImportJobStatus('');
  stopImportJobPolling();
  importJobInFlight = false;
  setImportControlsDisabled(false);
  setImportMode('url');
  const asyncBtn = $('#btn-import-async');
  if (asyncBtn) asyncBtn.textContent = 'Im Hintergrund importieren';
  openModal('modal-import-recipe');
};

function addIngredientRow(name = '', qty = 1, unit = 'Stk') {
  const editor = $('#recipe-ingredients-editor');
  const row = document.createElement('div');
  row.className = 'editor-row';
  row.innerHTML = `
    <input type="text" class="ing-name" placeholder="Zutat (z. B. Tomaten)" value="${escapeHtml(name)}" required>
    <input type="number" class="ing-qty" min="0.1" step="any" value="${escapeHtml(qty)}" aria-label="Menge">
    <input type="text" class="ing-unit" placeholder="Einheit" value="${escapeHtml(unit)}" aria-label="Einheit">
    <button type="button" class="btn btn-icon btn-ghost" aria-label="Zutat entfernen">✕</button>`;
  $('button', row).addEventListener('click', () => row.remove());
  editor.appendChild(row);
}

function addStepRow(text = '') {
  const editor = $('#recipe-steps-editor');
  const row = document.createElement('div');
  row.className = 'step-editor-row';
  row.innerHTML = `
    <input type="text" class="step-text-input" placeholder="Schritt beschreiben…" value="${escapeHtml(text)}">
    <button type="button" class="btn btn-icon btn-ghost" aria-label="Schritt entfernen">✕</button>`;
  $('button', row).addEventListener('click', () => row.remove());
  editor.appendChild(row);
}

function setImportControlsDisabled(disabled) {
  const submit = $('#btn-import-submit');
  const asyncBtn = $('#btn-import-async');
  const urlInput = $('#import-url');
  const textInput = $('#import-text');
  if (submit) submit.disabled = disabled;
  if (asyncBtn) asyncBtn.disabled = disabled;
  if (urlInput) urlInput.disabled = disabled;
  if (textInput) textInput.disabled = disabled;
}

function showImportError(message) {
  showInlineAlert($('#import-error'), message, 'danger');
}

function clearImportError() {
  clearInlineAlert($('#import-error'));
}

function showReceiptError(message) {
  showInlineAlert($('#receipt-error'), message, 'danger');
}

function clearReceiptError() {
  clearInlineAlert($('#receipt-error'));
}

function showImportJobStatus(message, variant = 'info') {
  const box = $('#import-job-status');
  if (!box) return;
  box.textContent = message;
  box.classList.toggle('danger', variant === 'danger');
  box.hidden = !message;
}

async function handleImportRecipe(event) {
  event.preventDefault();
  const submit = $('#btn-import-submit');
  if (submit?.disabled) return;
  clearImportError();
  showImportJobStatus('');
  const originalText = submit?.textContent;

  if (importMode === 'text') {
    const rawText = $('#import-text').value.trim();
    if (!rawText) { showImportError('Bitte Rezepttext einfügen.'); return; }
    setImportControlsDisabled(true);
    if (submit) submit.textContent = 'Analysiere…';
    try {
      const data = await apiFetch('/recipes/parse-text', { method: 'POST', body: JSON.stringify({ raw_text: rawText }) });
      showImportedRecipe(data);
    } catch (err) {
      showImportError(`Rezepttext konnte nicht gelesen werden: ${err.message}`);
    } finally {
      setImportControlsDisabled(false);
      if (submit) submit.textContent = originalText || 'Rezepttext analysieren';
    }
    return;
  }

  const url = safeRecipeUrl($('#import-url').value.trim());
  if (!url) { showImportError('Bitte eine gültige https:// Rezept-URL eingeben.'); return; }
  setImportControlsDisabled(true);
  if (submit) submit.textContent = 'Lade…';
  try {
    const data = await apiFetch('/recipes/import', { method: 'POST', body: JSON.stringify({ url }) });
    showImportedRecipe(data, url);
  } catch (err) {
    showImportError(`Import fehlgeschlagen: ${err.message}`);
  } finally {
    setImportControlsDisabled(false);
    if (submit) submit.textContent = originalText || 'Rezept laden';
  }
}

let importJobPollTimer = null;
let importJobInFlight = false;

function stopImportJobPolling() {
  if (importJobPollTimer) {
    clearTimeout(importJobPollTimer);
    importJobPollTimer = null;
  }
}

function getImportJobId(job) {
  return job?.id ?? job?.job_id ?? job?.jobId ?? null;
}

function getImportJobStatus(job) {
  const raw = String(job?.status || job?.state || '').toLowerCase();
  if (['done', 'completed', 'success', 'succeeded', 'finished'].includes(raw)) return 'done';
  if (['failed', 'error'].includes(raw)) return 'failed';
  if (['running', 'processing', 'in_progress', 'started'].includes(raw)) return 'running';
  if (['queued', 'pending', 'new', 'created'].includes(raw)) return 'queued';
  return raw || 'unknown';
}

function extractImportedRecipe(payload) {
  if (!payload) return null;
  const candidate = payload.recipe || payload.result || payload.data || payload;
  if (candidate && (candidate.title || candidate.name) && (candidate.ingredients || candidate.steps || candidate.instructions)) {
    return candidate;
  }
  return null;
}

async function fetchImportJobs() {
  const data = await apiFetch('/recipes/import-jobs');
  return normalizeList(data, 'jobs', 'items', 'results');
}

async function pollImportJob(jobId, url) {
  stopImportJobPolling();
  const startedAt = Date.now();
  const maxMs = 5 * 60 * 1000;
  const tick = async () => {
    if (Date.now() - startedAt > maxMs) {
      setImportControlsDisabled(false);
      const submit = $('#btn-import-submit');
      if (submit) submit.textContent = 'Rezept laden';
      showImportJobStatus('Import läuft noch im Hintergrund. Du kannst das Fenster schließen und später unter Rezepte nachsehen.', 'info');
      return;
    }
    try {
      let job = null;
      try {
        job = await apiFetch(`/recipes/import-jobs/${encodeURIComponent(jobId)}`);
      } catch {
        const jobs = await fetchImportJobs();
        job = jobs.find((j) => String(getImportJobId(j)) === String(jobId)) || null;
      }
      if (!job) {
        showImportJobStatus('Import läuft im Hintergrund… (Status wird geprüft)', 'info');
      } else {
        const status = getImportJobStatus(job);
        if (status === 'done') {
          showImportJobStatus('Import abgeschlossen. Rezept wird geladen…', 'info');
          const recipe = extractImportedRecipe(job);
          await loadRecipes();
          if (recipe) {
            closeModal('modal-import-recipe');
            openNewRecipeModal(normalizeRecipe({ ...recipe, source_url: recipe.source_url || recipe.sourceUrl || url }));
          } else {
            closeModal('modal-import-recipe');
            showToast('Rezept wurde im Hintergrund importiert.');
          }
          setImportControlsDisabled(false);
          const submit = $('#btn-import-submit');
          if (submit) submit.textContent = 'Rezept laden';
          return;
        }
        if (status === 'failed') {
          const msg = job.error || job.message || 'Unbekannter Fehler';
          showImportError(`Hintergrund-Import fehlgeschlagen: ${msg}`);
          showImportJobStatus('');
          setImportControlsDisabled(false);
          const submit = $('#btn-import-submit');
          if (submit) submit.textContent = 'Rezept laden';
          return;
        }
        const label = status === 'running' ? 'Import läuft…' : 'Import ist in der Warteschlange…';
        showImportJobStatus(`${label} Das Rezept erscheint automatisch, sobald es fertig ist.`, 'info');
      }
    } catch (err) {
      // transient polling error: keep trying until timeout
      showImportJobStatus(`Import läuft im Hintergrund… (Statusprüfung fehlgeschlagen: ${err.message})`, 'info');
    }
    importJobPollTimer = setTimeout(tick, 2500);
  };
  importJobPollTimer = setTimeout(tick, 1200);
}

async function handleImportRecipeAsync() {
  if (importJobInFlight) return;
  const url = safeRecipeUrl($('#import-url').value.trim());
  if (!url) {
    showImportError('Bitte eine gültige https:// Rezept-URL eingeben.');
    return;
  }
  clearImportError();
  showImportJobStatus('');
  const asyncBtn = $('#btn-import-async');
  const originalText = asyncBtn?.textContent;
  importJobInFlight = true;
  setImportControlsDisabled(true);
  if (asyncBtn) asyncBtn.textContent = 'Wird gestartet…';
  try {
    const data = await apiFetch('/recipes/import-async', { method: 'POST', body: JSON.stringify({ url }) });
    const job = data?.job || data;
    const jobId = getImportJobId(job) || getImportJobId(data);
    if (!jobId) {
      // Fallback: some backends may return the recipe directly or only accept the request.
      const recipe = extractImportedRecipe(data);
      if (recipe) {
        closeModal('modal-import-recipe');
        openNewRecipeModal(normalizeRecipe({ ...recipe, source_url: recipe.source_url || url }));
        showToast('Rezept importiert.');
        return;
      }
      showImportJobStatus('Import im Hintergrund gestartet. Rezeptliste wird aktualisiert, sobald er fertig ist.', 'info');
      // Soft poll by refreshing recipes a few times.
      stopImportJobPolling();
      let attempts = 0;
      const refreshTick = async () => {
        attempts += 1;
        await loadRecipes().catch(() => {});
        if (attempts < 20) importJobPollTimer = setTimeout(refreshTick, 3000);
        else setImportControlsDisabled(false);
      };
      importJobPollTimer = setTimeout(refreshTick, 3000);
      return;
    }
    showImportJobStatus('Import wurde im Hintergrund gestartet. Du kannst warten oder das Fenster schließen.', 'info');
    if (asyncBtn) asyncBtn.textContent = 'Läuft…';
    // Keep controls disabled while polling this job to avoid duplicate jobs; cancel handled by close/reset.
    await pollImportJob(jobId, url);
  } catch (err) {
    showImportError(`Hintergrund-Import fehlgeschlagen: ${err.message}`);
    setImportControlsDisabled(false);
  } finally {
    importJobInFlight = false;
    if (asyncBtn) asyncBtn.textContent = originalText || 'Im Hintergrund importieren';
    // If no poll is active, re-enable controls.
    if (!importJobPollTimer) {
      const submit = $('#btn-import-submit');
      if (submit && submit.textContent === 'Lade…') submit.textContent = 'Rezept laden';
      // don't force-enable if a poll is still running; poll manages state
      if (!$('#import-job-status')?.textContent?.includes('läuft') && !$('#import-job-status')?.textContent?.includes('Warteschlange')) {
        setImportControlsDisabled(false);
      }
    }
  }
}

async function handleSaveRecipe(event) {
  event.preventDefault();
  const form = $('#form-recipe');
  const submitBtn = $('button[type="submit"]', form);
  if (submitBtn?.disabled) return;
  const originalText = submitBtn?.textContent;
  if (submitBtn) { submitBtn.disabled = true; submitBtn.textContent = 'Speichere…'; }
  const id = $('#recipe-id').value.trim();
  const ingredients = $$('#recipe-ingredients-editor .editor-row').map((row) => ({
    name: $('.ing-name', row).value.trim(),
    quantity: Number($('.ing-qty', row).value) || 1,
    unit: $('.ing-unit', row).value.trim() || 'Stk',
  })).filter((i) => i.name.length > 0);
  const steps = $$('#recipe-steps-editor .step-editor-row').map((row) => $('.step-text-input', row).value.trim()).filter(Boolean);

  const payload = {
    name: $('#recipe-title').value.trim(),
    description: $('#recipe-description').value.trim() || null,
    prep_minutes: Number($('#recipe-prep').value) || 0,
    cook_minutes: Number($('#recipe-cook').value) || 0,
    servings: Number($('#recipe-servings').value) || 2,
    image_url: safeRecipeUrl($('#recipe-image-url').value.trim()) || null,
    source_url: safeRecipeUrl($('#recipe-source-url').value.trim()) || null,
    instructions: $('#recipe-instructions').value.trim() || null,
    steps,
    ingredients,
  };
  try {
    if (id) {
      await apiFetch(`/recipes/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(payload) });
      showToast('Rezept aktualisiert.');
    } else {
      await apiFetch('/recipes', { method: 'POST', body: JSON.stringify(payload) });
      showToast('Rezept gespeichert.');
    }
    closeModal('modal-recipe');
    if ($('#modal-recipe-detail').open) closeModal('modal-recipe-detail');
    await Promise.all([loadRecipes(), loadMealPlan()]);
  } catch (err) {
    showToast(`Fehler beim Speichern: ${err.message}`, 'danger');
  } finally {
    if (submitBtn) { submitBtn.disabled = false; submitBtn.textContent = originalText || 'Rezept speichern'; }
  }
}

async function handleAddMissingToShopping(recipeId, servings) {
  const recipe = state.recipes.find((r) => String(r.id) === String(recipeId));
  if (!recipe) return;
  const missing = recipe.ingredients.filter((i) => !i.in_stock);
  if (missing.length === 0) { showToast('Alle Zutaten sind bereits vorrätig.'); return; }
  const factor = (servings || recipe.servings) / Math.max(1, recipe.servings);
  try {
    await apiFetch(`/recipes/${encodeURIComponent(recipeId)}/add-missing`, {
      method: 'POST', body: JSON.stringify({ servings: servings || recipe.servings }),
    });
    showToast(`${missing.length} fehlende Zutaten auf die Einkaufsliste gesetzt.`);
    await loadShopping();
  } catch {
    try {
      await Promise.all(missing.map((ing) => apiFetch('/shopping', {
        method: 'POST',
        body: JSON.stringify({ name: ing.name, quantity: Math.max(1, Math.round(ing.quantity * factor)), unit: ing.unit, category: 'Rezept' }),
      })));
      showToast(`${missing.length} fehlende Zutaten auf die Einkaufsliste gesetzt.`);
      await loadShopping();
    } catch (err2) {
      showToast(`Fehler: ${err2.message}`, 'danger');
    }
  }
}

async function handleCookRecipe(recipeId, servings) {
  try {
    await apiFetch(`/recipes/${encodeURIComponent(recipeId)}/cook`, {
      method: 'POST', body: JSON.stringify({ servings: servings || state.detailServings }),
    });
    closeModal('modal-recipe-detail');
    showToast('Guten Appetit! Zutaten wurden vom Bestand abgezogen.');
    await Promise.all([loadInventory(), loadRecipes()]);
  } catch (err) {
    showToast(`Fehler beim Buchen: ${err.message}`, 'danger');
  }
}

function handleDeleteRecipe(recipeId) {
  const recipe = state.recipes.find((r) => String(r.id) === String(recipeId));
  if (!recipe) return;
  askConfirm('Rezept löschen?', `„${recipe.title}“ wird dauerhaft entfernt.`, async () => {
    try {
      await apiFetch(`/recipes/${encodeURIComponent(recipeId)}`, { method: 'DELETE' });
      closeModal('modal-recipe-detail');
      showToast('Rezept gelöscht.');
      await Promise.all([loadRecipes(), loadMealPlan()]);
    } catch (err) {
      showToast(`Löschen fehlgeschlagen: ${err.message}`, 'danger');
    }
  });
}

/* ==================== Tab 4: Einkauf ==================== */

function normalizeShoppingItem(raw) {
  return {
    id: raw.id,
    name: raw.name || '',
    quantity: Number(raw.quantity ?? 1),
    unit: raw.unit || 'Stk',
    category: raw.category || 'Sonstiges',
    checked: Boolean(raw.checked ?? raw.is_checked ?? false),
  };
}

async function loadShopping() {
  state.shoppingLoading = true;
  renderShopping();
  try {
    const data = await apiFetch('/shopping');
    state.shopping = normalizeList(data, 'items').map(normalizeShoppingItem);
  } catch (err) {
    setConnectionStatus(false, `Einkaufsliste konnte nicht geladen werden (${err.message}).`);
  } finally {
    state.shoppingLoading = false;
    renderShopping();
  }
}

function renderShopping() {
  const container = $('#shopping-list-container');
  if (!container) return;
  const openCount = state.shopping.filter((i) => !i.checked).length;
  const checkedCount = state.shopping.length - openCount;
  const badge = $('#nav-badge-shopping');
  if (badge) { badge.hidden = openCount === 0; badge.textContent = String(openCount); }
  const checkoutBtn = $('#btn-open-checkout');
  if (checkoutBtn) checkoutBtn.disabled = checkedCount === 0;
  const checkoutCount = $('#checkout-checked-count');
  if (checkoutCount) checkoutCount.textContent = `${checkedCount} abgestrichen`;
  if (state.shoppingLoading) { container.innerHTML = '<div class="skeleton-card"></div>'; return; }
  if (state.shopping.length === 0) {
    container.innerHTML = `
      <div class="empty-state">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75"><circle cx="9" cy="21" r="1"/><circle cx="20" cy="21" r="1"/><path d="M1 1h4l2.68 13.39a2 2 0 0 0 2 1.61h9.72a2 2 0 0 0 2-1.61L23 6H6"/></svg>
        <h3>Deine Einkaufsliste ist leer</h3>
        <p>Füge oben Artikel hinzu, übernimm fehlende Zutaten aus Rezepten oder erstelle den Wocheneinkauf aus deinem Essensplan.</p>
        <div class="empty-actions"><button type="button" class="btn btn-primary" data-action="tab-meal-plan">Mahlzeit planen</button><button type="button" class="btn btn-secondary" data-action="tab-recipes">Rezepte ansehen</button></div>
      </div>`;
    return;
  }

  const groups = new Map();
  state.shopping.forEach((item) => {
    const key = item.category || 'Sonstiges';
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(item);
  });
  container.innerHTML = Array.from(groups.entries()).map(([category, items]) => {
    const sorted = [...items].sort((a, b) => Number(a.checked) - Number(b.checked));
    return `
      <div class="shopping-group">
        <h2 class="shopping-group-title">${escapeHtml(category)}</h2>
        <div class="shopping-list">${sorted.map((item) => `
          <div class="shopping-row ${item.checked ? 'checked' : ''}" data-shopping-row="${escapeHtml(item.id)}">
            <label class="shopping-check-label">
              <input type="checkbox" data-toggle-shopping="${escapeHtml(item.id)}" ${item.checked ? 'checked' : ''}>
              <span class="shopping-item-name"><strong>${escapeHtml(item.name)}</strong><span class="muted-text">(${escapeHtml(formatQuantity(item.quantity))} ${escapeHtml(item.unit)})</span></span>
            </label>
            <div class="shopping-row-actions">
              <div class="stepper stepper-sm" role="group" aria-label="Menge ändern für ${escapeHtml(item.name)}">
                <button type="button" class="stepper-btn" data-shopping-qty-delta="-1" data-shopping-qty-id="${escapeHtml(item.id)}" aria-label="Menge verringern" ${item.quantity <= 1 ? 'disabled' : ''}>−</button>
                <span class="stepper-val stepper-val-compact" data-shopping-qty-val="${escapeHtml(item.id)}">${escapeHtml(formatQuantity(item.quantity))}</span>
                <button type="button" class="stepper-btn" data-shopping-qty-delta="1" data-shopping-qty-id="${escapeHtml(item.id)}" aria-label="Menge erhöhen">+</button>
              </div>
              <button type="button" class="btn btn-icon btn-ghost" data-delete-shopping="${escapeHtml(item.id)}" aria-label="${escapeHtml(item.name)} entfernen" title="Entfernen">✕</button>
            </div>
          </div>`).join('')}
        </div>
      </div>`;
  }).join('');
}

let addShoppingInFlight = false;

async function handleAddShopping(event) {
  event.preventDefault();
  if (addShoppingInFlight) return;
  const nameInput = $('#shopping-name');
  const payload = {
    name: nameInput.value.trim(),
    quantity: Math.max(1, Math.round(Number($('#shopping-qty').value) || 1)),
    unit: $('#shopping-unit').value.trim() || 'Stk',
    category: $('#shopping-category').value,
  };
  if (!payload.name) return;
  const btn = event.target?.querySelector('button[type="submit"]');
  const originalText = btn?.textContent;
  addShoppingInFlight = true;
  if (btn) { btn.disabled = true; btn.textContent = 'Füge…'; }
  try {
    await apiFetch('/shopping', { method: 'POST', body: JSON.stringify(payload) });
    nameInput.value = '';
    nameInput.focus();
    await loadShopping();
  } catch (err) { showToast(`Fehler: ${err.message}`, 'danger'); }
  finally {
    addShoppingInFlight = false;
    if (btn) { btn.disabled = false; btn.textContent = originalText || 'Hinzufügen'; }
  }
}

async function toggleShoppingItem(id, checked) {
  try {
    await apiFetch(`/shopping/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify({ checked }) });
    const item = state.shopping.find((i) => String(i.id) === String(id));
    if (item) item.checked = checked;
    renderShopping();
  } catch (err) { showToast(`Fehler: ${err.message}`, 'danger'); loadShopping(); }
}

async function adjustShoppingQuantity(id, delta) {
  const key = String(id);
  if (state.shoppingQtyPending.has(key)) return;
  const item = state.shopping.find((i) => String(i.id) === key);
  if (!item) return;
  const previous = item.quantity;
  const next = Math.max(1, Math.round((Number(previous) || 1) + delta));
  if (next === previous) return;

  state.shoppingQtyPending.add(key);
  item.quantity = next;
  renderShopping();
  try {
    const res = await apiFetch(`/shopping/${encodeURIComponent(id)}`, {
      method: 'PUT', body: JSON.stringify({ quantity: next }),
    });
    if (res && res.quantity !== undefined) item.quantity = Number(res.quantity);
    renderShopping();
  } catch (err) {
    item.quantity = previous;
    renderShopping();
    showToast(`Menge konnte nicht gespeichert werden: ${err.message}`, 'danger');
  } finally {
    state.shoppingQtyPending.delete(key);
    renderShopping();
  }
}

function deleteShoppingItem(id) {
  const item = state.shopping.find((i) => String(i.id) === String(id));
  askConfirm('Artikel entfernen?', `„${item?.name || 'Artikel'}“ wird von der Einkaufsliste entfernt.`, async () => {
    try {
      await apiFetch(`/shopping/${encodeURIComponent(id)}`, { method: 'DELETE' });
      state.shopping = state.shopping.filter((i) => String(i.id) !== String(id));
      renderShopping();
    } catch (err) { showToast(`Löschen fehlgeschlagen: ${err.message}`, 'danger'); }
  });
}

let shoppingCheckoutInFlight = false;

async function handleShoppingCheckout(event) {
  event.preventDefault();
  if (shoppingCheckoutInFlight) return;
  const btn = $('button[type="submit"]', $('#form-checkout'));
  const originalText = btn?.textContent;
  shoppingCheckoutInFlight = true;
  if (btn) { btn.disabled = true; btn.textContent = 'Schließe…'; }
  const store = $('#checkout-store').value.trim() || null;
  const totalRaw = $('#checkout-total').value;
  const total_cents = totalRaw !== '' ? Math.round(Number(totalRaw) * 100) : null;
  try {
    await apiFetch('/shopping/checkout', { method: 'POST', body: JSON.stringify({ store, total_cents }) });
    closeModal('modal-checkout');
    $('#form-checkout').reset();
    showToast('Einkauf abgeschlossen & übernommen!');
    await Promise.all([loadShopping(), loadInventory(), loadExpenses(), loadRecipes()]);
  } catch (err) { showToast(`Abschluss fehlgeschlagen: ${err.message}`, 'danger'); }
  finally {
    shoppingCheckoutInFlight = false;
    if (btn) { btn.disabled = false; btn.textContent = originalText || 'Abschließen'; }
  }
}

/* ==================== Tab 5: Ausgaben ==================== */

async function loadExpenses() {
  state.expensesLoading = true;
  state.expensesError = null;
  renderExpenses();
  try {
    const [receiptsRes, summaryRes] = await Promise.all([
      apiFetch('/receipts'),
      apiFetch('/stats/spending?months=6'),
    ]);
    state.receipts = normalizeList(receiptsRes, 'receipts');
    state.expensesSummary = summaryRes;
    clearInlineAlert($('#expenses-error'));
  } catch (err) {
    state.expensesError = err.message || 'Unbekannter Fehler';
    setConnectionStatus(false, `Ausgaben konnten nicht geladen werden (${err.message}).`);
  } finally {
    state.expensesLoading = false;
    renderExpenses();
  }
}

function computeExpensesFallback() {
  const now = new Date();
  const curYM = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`;
  const prevDate = new Date(now.getFullYear(), now.getMonth() - 1, 1);
  const prevYM = `${prevDate.getFullYear()}-${String(prevDate.getMonth() + 1).padStart(2, '0')}`;
  let currentMonthCents = 0, lastMonthCents = 0, totalCents = 0;
  const byCategory = {}, byMonth = {};
  state.receipts.forEach((r) => {
    const amtCents = r.total_cents !== undefined ? Number(r.total_cents || 0) : Math.round(Number(r.total ?? 0) * 100);
    totalCents += amtCents;
    const dateStr = String(r.receipt_date || r.date || r.created_at || '').slice(0, 7);
    if (dateStr === curYM) currentMonthCents += amtCents;
    if (dateStr === prevYM) lastMonthCents += amtCents;
    if (dateStr) byMonth[dateStr] = (byMonth[dateStr] || 0) + amtCents;
    const lines = Array.isArray(r.items) ? r.items : [];
    if (lines.length > 0) {
      lines.forEach((l) => {
        const cat = l.category || 'Sonstiges';
        const lineCents = l.price_cents !== undefined ? Number(l.price_cents || 0) : Math.round(Number(l.price ?? 0) * 100);
        byCategory[cat] = (byCategory[cat] || 0) + lineCents;
      });
    } else byCategory['Einkauf'] = (byCategory['Einkauf'] || 0) + amtCents;
  });
  const count = state.receipts.length;
  return {
    current_month_cents: currentMonthCents, previous_month_cents: lastMonthCents,
    avg_receipt_cents: count > 0 ? Math.round(totalCents / count) : 0,
    receipt_count: count, by_category: byCategory,
    by_month: Object.entries(byMonth).sort(([a], [b]) => a.localeCompare(b)).slice(-6).map(([month, total_cents]) => ({ month, total_cents })),
  };
}

function renderExpenses() {
  const errBox = $('#expenses-error');
  if (state.expensesError) {
    showInlineAlert(errBox, `Ausgaben konnten nicht geladen werden: ${state.expensesError}. Die angezeigten Werte sind nicht aktuell.`, 'danger');
  } else {
    clearInlineAlert(errBox);
  }
  if (state.expensesError) {
    ['#kpi-exp-current', '#kpi-exp-previous', '#kpi-exp-avg', '#kpi-exp-count'].forEach((sel) => {
      const el = $(sel); if (el) el.textContent = '—';
    });
    const chartCats = $('#chart-categories'), chartMonths = $('#chart-months');
    if (chartCats) chartCats.innerHTML = '<div class="empty-state compact"><p>Ausgaben konnten nicht geladen werden.</p></div>';
    if (chartMonths) chartMonths.innerHTML = '<div class="empty-state compact"><p>Ausgaben konnten nicht geladen werden.</p></div>';
    const storeCard = $('#card-by-store');
    if (storeCard) storeCard.hidden = true;
    renderReceiptsList();
    return;
  }
  const s = state.expensesSummary || computeExpensesFallback();
  const curVal = s.current_month_cents !== undefined ? Number(s.current_month_cents || 0) / 100 : Number(s.current_month ?? s.currentMonth ?? 0);
  const prevVal = s.previous_month_cents !== undefined ? Number(s.previous_month_cents || 0) / 100 : Number(s.last_month ?? s.lastMonth ?? 0);
  const avgVal = s.avg_receipt_cents !== undefined ? Number(s.avg_receipt_cents || 0) / 100 : Number(s.average_per_receipt ?? s.average ?? 0);
  $('#kpi-exp-current').textContent = formatCurrency(curVal);
  $('#kpi-exp-previous').textContent = formatCurrency(prevVal);
  $('#kpi-exp-avg').textContent = formatCurrency(avgVal);
  $('#kpi-exp-count').textContent = String(s.receipt_count ?? s.count ?? state.receipts.length);
  renderCategoryChart(s.by_category || s.categories || []);
  renderMonthChart(s.by_month || s.months || []);
  renderStoreChart(s.by_store);
  renderReceiptsList();
}

function renderStoreChart(byStore) {
  const card = $('#card-by-store');
  const box = $('#chart-stores');
  if (!card || !box) return;
  if (!byStore || (Array.isArray(byStore) && byStore.length === 0) || (typeof byStore === 'object' && !Array.isArray(byStore) && Object.keys(byStore).length === 0)) {
    card.hidden = true;
    return;
  }
  card.hidden = false;
  renderCategoryChart(byStore);
}

function renderCategoryChart(rawRows) {
  const box = $('#chart-categories');
  if (!box) return;
  let rows = [];
  if (Array.isArray(rawRows)) rows = rawRows.map((r) => ({ category: r.category || r.name || 'Sonstiges', val: r.total_cents !== undefined ? Number(r.total_cents || 0) / 100 : Number(r.total ?? r.amount ?? 0) }));
  else if (rawRows && typeof rawRows === 'object') rows = Object.entries(rawRows).map(([category, cents]) => ({ category, val: Number(cents || 0) / 100 }));
  if (rows.length === 0) { box.innerHTML = '<div class="empty-state compact"><p>Noch keine Kategorie-Daten vorhanden.</p></div>'; return; }
  const palette = ['var(--chart-1)', 'var(--chart-2)', 'var(--chart-3)', 'var(--chart-4)', 'var(--chart-5)', 'var(--chart-6)'];
  const maxVal = Math.max(...rows.map((r) => r.val), 1);
  box.innerHTML = `<div class="hbar-list">${rows.map((r, idx) => `
    <div class="hbar-row"><div class="hbar-head"><span>${escapeHtml(r.category)}</span><span>${formatCurrency(r.val)}</span></div>
    <div class="hbar-track"><div class="hbar-fill" style="width:${Math.round((r.val / maxVal) * 100)}%;background:${palette[idx % palette.length]}"></div></div></div>`).join('')}</div>`;
}

function renderMonthChart(rows) {
  const box = $('#chart-months');
  if (!box) return;
  if (!rows || rows.length === 0) { box.innerHTML = '<div class="empty-state compact"><p>Noch keine Monatsdaten vorhanden.</p></div>'; return; }
  const normalized = rows.map((r) => ({ label: String(r.month || r.label || '').slice(-5), val: r.total_cents !== undefined ? Number(r.total_cents || 0) / 100 : Number(r.total ?? r.amount ?? 0) }));
  const maxVal = Math.max(...normalized.map((r) => r.val), 1);
  box.innerHTML = `<div class="vbar-chart">${normalized.map((r) => `
    <div class="vbar-col"><span class="vbar-amount">${Math.round(r.val)}€</span>
    <div class="vbar-bar" style="height:${Math.max(4, Math.round((r.val / maxVal) * 100))}%" title="${escapeHtml(r.label)}: ${formatCurrency(r.val)}"></div>
    <span class="vbar-label">${escapeHtml(r.label)}</span></div>`).join('')}</div>`;
}

function renderReceiptsList() {
  const list = $('#receipts-list');
  if (!list) return;
  if (state.expensesLoading) { list.innerHTML = '<div class="skeleton-card"></div>'; return; }
  if (state.expensesError) { list.innerHTML = '<div class="empty-state compact"><p>Kassenbons konnten nicht geladen werden.</p><button type="button" class="btn btn-secondary" data-action="retry-expenses">Erneut versuchen</button></div>'; return; }
  if (state.receipts.length === 0) {
    list.innerHTML = `<div class="empty-state compact">
      <p>Noch keine Kassenbons gespeichert. Füge einen Bon ein, um Ausgaben und Kategorien zu verfolgen.</p>
      <button type="button" class="btn btn-secondary" data-action="open-receipt-modal">Bon-Text einfügen</button>
    </div>`;
    return;
  }
  list.innerHTML = state.receipts.map((r) => {
    const lines = Array.isArray(r.items) ? r.items : [];
    const receiptTotal = r.total_cents !== undefined ? (r.total_cents || 0) / 100 : (r.total || 0);
    return `
      <details class="receipt-item"><summary class="receipt-summary">
        <div><strong>${escapeHtml(r.store || 'Einkauf')}</strong><span class="muted-text"> · ${escapeHtml(formatDateDE(r.receipt_date || r.date || r.created_at))} · ${lines.length} Pos.</span></div>
        <div style="display:flex;align-items:center;gap:var(--s2)"><strong>${formatCurrency(receiptTotal)}</strong>
          <button type="button" class="btn btn-icon btn-ghost" data-delete-receipt="${escapeHtml(r.id)}" aria-label="Bon löschen" title="Löschen">✕</button></div>
      </summary><div class="receipt-lines">${lines.length > 0 ? lines.map((l) => {
        const linePrice = l.price_cents !== undefined ? (l.price_cents || 0) / 100 : (l.price || 0);
        return `<div class="receipt-line-row"><span>${escapeHtml(l.name)} (${escapeHtml(l.quantity ?? 1)} ${escapeHtml(l.unit || 'Stk')})</span><span>${formatCurrency(linePrice)}</span></div>`;
      }).join('') : '<span class="muted-text">Keine Einzelpositionen gespeichert.</span>'}</div></details>`;
  }).join('');
}

function openReceiptModal() {
  $('#form-receipt').reset();
  clearReceiptError();
  $('#receipt-parsed-section').hidden = true;
  $('#receipt-lines-editor').innerHTML = '';
  $('#btn-save-receipt').disabled = true;
  $('#receipt-date').value = todayISO();
  openModal('modal-receipt');
}

function addReceiptLineRow(line = {}) {
  const editor = $('#receipt-lines-editor');
  const row = document.createElement('div');
  row.className = 'editor-row';
  row.dataset.category = line.category || 'Sonstiges';
  const qtyVal = Math.max(1, Math.round(Number(line.quantity ?? 1)));
  const priceVal = line.price_cents !== undefined && line.price_cents !== null ? (Number(line.price_cents) / 100).toFixed(2) : (line.price ?? 0);
  row.innerHTML = `
    <input type="text" class="rl-name" placeholder="Artikel" value="${escapeHtml(line.name || '')}" required>
    <input type="number" class="rl-qty" min="1" step="1" value="${escapeHtml(qtyVal)}">
    <input type="number" class="rl-price" min="0" step="0.01" placeholder="€" value="${escapeHtml(priceVal)}">
    <button type="button" class="btn btn-icon btn-ghost" aria-label="Position entfernen">✕</button>`;
  $('button', row).addEventListener('click', () => row.remove());
  editor.appendChild(row);
}

let parseReceiptInFlight = false;

async function handleParseReceipt() {
  if (parseReceiptInFlight) return;
  clearReceiptError();
  const text = $('#receipt-raw-text').value.trim();
  if (!text) {
    const msg = 'Bitte zuerst Bon-Text eingeben oder Datei wählen.';
    showToast(msg, 'warn');
    showReceiptError(msg);
    return;
  }
  const btn = $('#btn-parse-receipt');
  const originalText = btn?.textContent;
  parseReceiptInFlight = true;
  if (btn) { btn.disabled = true; btn.textContent = 'Analysiere…'; }
  try {
    const parsed = await apiFetch('/receipts/parse', { method: 'POST', body: JSON.stringify({ raw_text: text }) });
    $('#receipt-store').value = parsed?.store || '';
    const parsedDate = parsed?.receipt_date || parsed?.date;
    $('#receipt-date').value = parsedDate ? String(parsedDate).slice(0, 10) : todayISO();
    $('#receipt-total').value = parsed?.total_cents !== undefined && parsed?.total_cents !== null ? (Number(parsed.total_cents) / 100).toFixed(2) : (parsed?.total ?? '');
    const editor = $('#receipt-lines-editor');
    editor.innerHTML = '';
    const items = Array.isArray(parsed?.items) ? parsed.items : [];
    if (items.length > 0) items.forEach((item) => addReceiptLineRow(item));
    else addReceiptLineRow();
    $('#receipt-parsed-section').hidden = false;
    $('#btn-save-receipt').disabled = false;
  } catch (err) {
    const msg = `Analyse fehlgeschlagen: ${err.message}`;
    showToast(msg, 'danger');
    showReceiptError(msg);
  } finally {
    parseReceiptInFlight = false;
    if (btn) { btn.disabled = false; btn.textContent = originalText || 'Bon analysieren'; }
  }
}

let saveReceiptInFlight = false;

async function handleSaveReceipt(event) {
  event.preventDefault();
  if (saveReceiptInFlight) return;
  const btn = $('#btn-save-receipt');
  const originalText = btn?.textContent;
  saveReceiptInFlight = true;
  if (btn) { btn.disabled = true; btn.textContent = 'Speichere…'; }
  const items = $$('#receipt-lines-editor .editor-row').map((row) => ({
    name: $('.rl-name', row).value.trim(),
    category: row.dataset.category || 'Sonstiges',
    quantity: Math.max(1, Math.round(Number($('.rl-qty', row).value) || 1)),
    price_cents: Math.round((Number($('.rl-price', row).value) || 0) * 100),
  })).filter((i) => i.name.length > 0);
  const totalRaw = $('#receipt-total').value.trim();
  const total = totalRaw === '' ? null : Number(totalRaw);
  if (total !== null && (!Number.isFinite(total) || total < 0)) {
    showToast('Bitte einen gültigen Gesamtbetrag eingeben.', 'warn');
    saveReceiptInFlight = false;
    if (btn) { btn.disabled = false; btn.textContent = originalText || 'Speichern'; }
    return;
  }
  const payload = {
    store: $('#receipt-store').value.trim() || 'Unbekannt',
    receipt_date: $('#receipt-date').value || todayISO(),
    total_cents: total === null ? null : Math.round(total * 100),
    items,
    add_to_inventory: $('#receipt-add-to-fridge').checked,
  };
  try {
    await apiFetch('/receipts', { method: 'POST', body: JSON.stringify(payload) });
    closeModal('modal-receipt');
    showToast('Kassenbon gespeichert!');
    await Promise.all([loadExpenses(), loadInventory(), loadRecipes()]);
  } catch (err) { showToast(`Speichern fehlgeschlagen: ${err.message}`, 'danger'); }
  finally {
    saveReceiptInFlight = false;
    if (btn) { btn.disabled = false; btn.textContent = originalText || 'Speichern'; }
  }
}

function handleDeleteReceipt(id) {
  askConfirm('Bon löschen?', 'Dieser Kassenbon und seine Ausgaben werden dauerhaft entfernt.', async () => {
    try {
      await apiFetch(`/receipts/${encodeURIComponent(id)}`, { method: 'DELETE' });
      showToast('Bon gelöscht.');
      await loadExpenses();
    } catch (err) { showToast(`Löschen fehlgeschlagen: ${err.message}`, 'danger'); }
  });
}

/* ==================== Tab 6: Scannen ==================== */

function loadScanHistory() {
  try { const raw = localStorage.getItem('fridgetrack_scan_history'); return raw ? JSON.parse(raw) : []; }
  catch { return []; }
}
function saveScanHistory() {
  try { localStorage.setItem('fridgetrack_scan_history', JSON.stringify(state.scanHistory.slice(0, 30))); }
  catch { /* storage unavailable */ }
}
function setScanMode(mode) {
  state.scanMode = mode === 'out' ? 'out' : 'in';
  const isIn = state.scanMode === 'in';
  const btnIn = $('#btn-mode-in'), btnOut = $('#btn-mode-out');
  btnIn.classList.toggle('active', isIn); btnIn.setAttribute('aria-checked', String(isIn)); btnIn.tabIndex = isIn ? 0 : -1;
  btnOut.classList.toggle('active', !isIn); btnOut.setAttribute('aria-checked', String(!isIn)); btnOut.tabIndex = isIn ? -1 : 0;
  $('#scan-expiry-row').hidden = !isIn;
  focusScannerInput();
}
function appendScanLog(entry) {
  state.scanHistory.unshift(entry);
  state.scanHistory = state.scanHistory.slice(0, 30);
  saveScanHistory();
  renderScanHistory();
}
function renderScanHistory() {
  const list = $('#scan-history-list');
  if (!list) return;
  if (state.scanHistory.length === 0) {
    list.innerHTML = '<div class="empty-state compact"><p>Noch keine Scans auf diesem Gerät.</p></div>';
    return;
  }
  list.innerHTML = state.scanHistory.map((entry) => {
    const isIn = entry.mode === 'in';
    return `<div class="scan-log-item"><div class="scan-log-main"><span class="scan-log-title">${escapeHtml(entry.label)}</span><span class="scan-log-sub">${escapeHtml(entry.barcode)} · ${escapeHtml(entry.time)}</span></div>
      <span class="badge ${isIn ? 'badge-fresh' : 'badge-expired'}">${isIn ? '✓ REIN' : '✕ RAUS'}</span></div>`;
  }).join('');
}

async function processBarcode(rawCode) {
  const code = String(rawCode || '').trim();
  if (!code) return;
  const nowTime = new Date().toLocaleTimeString('de-DE', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  const upperCode = code.toUpperCase();
  if (upperCode === 'FRIDGE:MODE:IN' || upperCode === 'FRIDGE:MODE:OUT') {
    const isIn = upperCode === 'FRIDGE:MODE:IN';
    setScanMode(isIn ? 'in' : 'out');
    showToast(isIn ? 'Modus gewechselt: Rein (Einlagern)' : 'Modus gewechselt: Raus (Entnehmen)', isIn ? 'info' : 'warn');
    appendScanLog({ barcode: code, label: isIn ? 'Modus → Rein' : 'Modus → Raus', mode: isIn ? 'in' : 'out', time: nowTime });
    return;
  }
  const expiryDate = state.scanMode === 'in' ? $('#scan-expiry-date').value || null : null;
  const quantity = Math.max(1, Math.round(Number($('#scan-quantity').value) || 1));
  const location = $('#scan-location').value || 'fridge';
  try {
    const result = await apiFetch('/scan', {
      method: 'POST',
      body: JSON.stringify({ code, mode: state.scanMode, quantity, location, expiry_date: expiryDate || null }),
    });
    const productName = result?.item?.name || result?.name || result?.product_name || code;
    const isIn = state.scanMode === 'in';
    showToast(`${isIn ? 'Eingelagert' : 'Entnommen'}: ${productName}`, isIn ? 'info' : 'warn');
    appendScanLog({ barcode: code, label: productName, mode: state.scanMode, time: nowTime });
    await Promise.all([loadInventory(), loadShopping(), loadRecipes()]);
  } catch (err) {
    showToast(`Scan-Fehler: ${err.message}`, 'danger');
    appendScanLog({ barcode: code, label: `Fehler: ${err.message}`, mode: state.scanMode, time: nowTime });
  }
}

async function toggleCameraScanner() {
  if (state.cameraStarting || state.cameraRunning) { await stopCameraScanner(); return; }
  const errBox = $('#camera-error');
  const toggleBtn = $('#btn-toggle-camera');
  errBox.hidden = true;
  if (!window.isSecureContext) {
    errBox.textContent = 'Kamera-Scan benötigt HTTPS (oder localhost). Für LAN bitte HTTPS-Reverse-Proxy einrichten.';
    errBox.hidden = false;
    return;
  }
  if (typeof window.Html5Qrcode === 'undefined') {
    errBox.textContent = 'Kamera-Bibliothek (html5-qrcode) konnte nicht geladen werden. Bitte USB/Bluetooth-Scanner oder manuelle Eingabe nutzen.';
    errBox.hidden = false;
    return;
  }
  state.cameraStarting = true;
  if (toggleBtn) toggleBtn.disabled = true;
  let scanner = null;
  try {
    const qrReader = $('#qr-reader');
    qrReader.innerHTML = '';
    $('#camera-placeholder').hidden = true;
    qrReader.hidden = false;
    scanner = new window.Html5Qrcode('qr-reader');
    state.html5QrScanner = scanner;
    await scanner.start({ facingMode: 'environment' }, { fps: 10, qrbox: { width: 230, height: 150 } }, (decodedText) => {
      const now = Date.now();
      if (decodedText === state.lastCameraCode && now - state.lastCameraAt < 2500) return;
      state.lastCameraCode = decodedText;
      state.lastCameraAt = now;
      processBarcode(decodedText);
    }, () => {});
    if (state.cameraStarting) {
      state.cameraRunning = true;
      if (toggleBtn) toggleBtn.textContent = 'Kamera stoppen';
    } else {
      // Stopped (tab switch / visibilitychange) while start() was still pending.
      try { await scanner.stop(); scanner.clear(); } catch { /* ignore */ }
      state.html5QrScanner = null;
    }
  } catch (err) {
    if (scanner) { try { scanner.clear(); } catch { /* ignore */ } }
    state.html5QrScanner = null;
    state.cameraRunning = false;
    $('#qr-reader').hidden = true;
    $('#camera-placeholder').hidden = false;
    if (toggleBtn) toggleBtn.textContent = 'Kamera starten';
    errBox.textContent = `Kamera nicht verfügbar: ${err.message || 'Zugriff verweigert oder kein Gerät gefunden.'}`;
    errBox.hidden = false;
  } finally {
    state.cameraStarting = false;
    if (toggleBtn) toggleBtn.disabled = false;
  }
}

async function stopCameraScanner() {
  state.cameraStarting = false;
  const scanner = state.html5QrScanner;
  state.html5QrScanner = null;
  const wasActive = Boolean(scanner && (state.cameraRunning || scanner.isScanning));
  state.cameraRunning = false;
  if (scanner && wasActive) {
    try { await scanner.stop(); scanner.clear(); } catch { /* ignore */ }
  }
  $('#qr-reader').hidden = true;
  $('#camera-placeholder').hidden = false;
  const toggleBtn = $('#btn-toggle-camera');
  if (toggleBtn) { toggleBtn.textContent = 'Kamera starten'; toggleBtn.disabled = false; }
}

function renderActionQRCodes() {
  [
    { el: $('#qr-code-in'), value: 'FRIDGE:MODE:IN' },
    { el: $('#qr-code-out'), value: 'FRIDGE:MODE:OUT' },
  ].forEach(({ el, value }) => {
    if (!el) return;
    if (typeof window.qrcode === 'function') {
      const qr = window.qrcode(0, 'M');
      qr.addData(value); qr.make();
      el.innerHTML = qr.createSvgTag({ scalable: true, margin: 2 });
    } else {
      el.innerHTML = `<span class="muted-text" style="font-family:var(--font-mono);font-size:0.8rem">${escapeHtml(value)}</span>`;
    }
  });
}

/* ==================== Data Export & Account Self-Service ==================== */

function setSettingsError(msg) {
  const el = $('#settings-error');
  if (el) el.textContent = msg || '';
}

async function handleExportJson() {
  setSettingsError('');
  const btn = $('#btn-export-json');
  const originalText = btn?.textContent;
  if (btn) { btn.disabled = true; btn.textContent = 'Exportiere…'; }
  try {
    const res = await fetch(`${API_BASE}/export`, {
      headers: state.authToken ? { Authorization: 'Bearer ' + state.authToken } : {},
    });
    if (!res.ok) {
      if (res.status === 401 && state.authConfig?.auth_required) {
        clearAuthToken();
        showAuthOverlay();
      }
      throw new Error(`HTTP ${res.status}`);
    }
    const blob = await res.blob();
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = `fridgetrack-export-${todayISO()}.json`;
    document.body.appendChild(link);
    link.click();
    link.remove();
    URL.revokeObjectURL(url);
    showToast('JSON-Export heruntergeladen.');
  } catch (err) {
    setSettingsError(`Export fehlgeschlagen: ${err.message}`);
    showToast(`Export fehlgeschlagen: ${err.message}`, 'danger');
  } finally {
    if (btn) { btn.disabled = false; btn.textContent = originalText || 'JSON-Export herunterladen'; }
  }
}

async function handleLogoutAllDevices() {
  setSettingsError('');
  askConfirm('Alle Geräte abmelden?', 'Alle aktiven Sitzungen werden beendet. Du musst dich danach erneut anmelden.', async () => {
    try {
      await apiFetch('/auth/sessions', { method: 'DELETE' });
      clearAuthToken();
      clearLocalData();
      showAuthOverlay();
      showToast('Alle Geräte wurden abgemeldet.');
    } catch (err) {
      setSettingsError(`Abmelden fehlgeschlagen: ${err.message}`);
      showToast(`Abmelden fehlgeschlagen: ${err.message}`, 'danger');
    }
  });
}

async function handleDeleteAccount() {
  setSettingsError('');
  askConfirm('Konto unwiderruflich löschen?', 'Dein Konto und alle zugehörigen Daten (Bestand, Rezepte, Bons, Essensplan) werden dauerhaft gelöscht.', async () => {
    try {
      await apiFetch('/auth/me', { method: 'DELETE' });
      clearAuthToken();
      clearLocalData();
      showAuthOverlay();
      showToast('Konto und Daten wurden gelöscht.');
    } catch (err) {
      setSettingsError(`Löschen fehlgeschlagen: ${err.message}`);
      showToast(`Löschen fehlgeschlagen: ${err.message}`, 'danger');
    }
  });
}

/* ==================== Event Wiring & Init ==================== */

function bindEvents() {
  // Delegated handlers replace inline onclick/onerror so CSP script-src 'self' needs no unsafe-inline.
  document.addEventListener('click', (e) => {
    const dismiss = e.target.closest('[data-dismiss-alert]');
    if (dismiss) {
      const alert = dismiss.closest('.inline-alert');
      if (alert) {
        clearInlineAlert(alert);
        if (alert.id === 'expenses-error') state.expensesError = null;
      }
      return;
    }
    const btn = e.target.closest('[data-action]');
    if (!btn) return;
    switch (btn.dataset.action) {
      case 'add-first-item': window.openItemModal(state.items.length === 0 ? null : undefined); break;
      case 'tab-scan': switchTab('scan'); break;
      case 'tab-meal-plan': switchTab('meal-plan'); break;
      case 'tab-recipes': switchTab('recipes'); break;
      case 'new-recipe': window.openNewRecipeModal(); break;
      case 'import-recipe': window.openImportRecipeModal(); break;
      case 'open-receipt-modal': openReceiptModal(); break;
      case 'retry-expenses': loadExpenses(); break;
      default: break;
    }
  });
  document.addEventListener('error', (e) => {
    const img = e.target;
    if (!(img instanceof HTMLImageElement)) return;
    if (img.hasAttribute('data-mark-parent-failed')) {
      img.parentElement?.classList.add('image-failed');
    }
    if (img.hasAttribute('data-remove-on-error')) img.remove();
  }, true);

  $$('[data-tab]').forEach((btn) => btn.addEventListener('click', () => switchTab(btn.dataset.tab)));
  // Roving tabindex + arrow/Home/End navigation for both tablists (desktop + mobile).
  $$('[role="tablist"]').forEach((list) => {
    list.addEventListener('keydown', (e) => {
      const keys = ['ArrowRight', 'ArrowLeft', 'ArrowDown', 'ArrowUp', 'Home', 'End'];
      if (!keys.includes(e.key)) return;
      const tabs = $$('[role="tab"]', list);
      const idx = tabs.indexOf(document.activeElement);
      if (idx === -1) return;
      e.preventDefault();
      let next = idx;
      if (e.key === 'Home') next = 0;
      else if (e.key === 'End') next = tabs.length - 1;
      else if (e.key === 'ArrowRight' || e.key === 'ArrowDown') next = (idx + 1) % tabs.length;
      else next = (idx - 1 + tabs.length) % tabs.length;
      tabs[next].focus();
      switchTab(tabs[next].dataset.tab);
    });
  });
  // Arrow-key navigation for the scan mode radiogroup.
  $('.mode-switch[role="radiogroup"]')?.addEventListener('keydown', (e) => {
    const keys = ['ArrowRight', 'ArrowDown', 'ArrowLeft', 'ArrowUp'];
    if (!keys.includes(e.key)) return;
    const radios = $$('[role="radio"]', e.currentTarget);
    const idx = radios.indexOf(document.activeElement);
    if (idx === -1) return;
    e.preventDefault();
    const forward = e.key === 'ArrowRight' || e.key === 'ArrowDown';
    const next = (idx + (forward ? 1 : -1) + radios.length) % radios.length;
    setScanMode(radios[next].id === 'btn-mode-out' ? 'out' : 'in');
    radios[next].focus();
  });
  $$('[data-close]').forEach((btn) => btn.addEventListener('click', () => closeModal(btn.dataset.close)));
  $('#btn-refresh-all')?.addEventListener('click', refreshAll);
  $('#btn-retry-api')?.addEventListener('click', refreshAll);
  $$('[data-theme-toggle]').forEach((btn) => btn.addEventListener('click', cycleTheme));

  $('#btn-confirm-yes')?.addEventListener('click', () => {
    const fn = state.confirmAction;
    state.confirmAction = null;
    closeModal('modal-confirm');
    if (typeof fn === 'function') fn();
  });

  // Inventory
  $('#btn-add-item')?.addEventListener('click', () => window.openItemModal(state.items.length === 0 ? null : undefined));
  $('#form-item')?.addEventListener('submit', handleSaveItem);
  $('#btn-delete-item')?.addEventListener('click', handleDeleteItem);
  $$('.expiry-quick').forEach((btn) => btn.addEventListener('click', () => {
    const input = $('#item-expiry');
    if (!input) return;
    input.value = btn.dataset.expiryClear ? '' : addDaysISO(Number(btn.dataset.expiryDays || 0));
  }));
  $$('#inventory-kpis .kpi-card').forEach((card) => card.addEventListener('click', () => {
    state.inventoryExpiryFilter = card.dataset.expiryFilter;
    $$('#inventory-kpis .kpi-card').forEach((c) => {
      const active = c === card;
      c.classList.toggle('active-filter', active);
      c.setAttribute('aria-pressed', String(active));
    });
    renderInventory();
  }));
  $$('[data-location]').forEach((chip) => chip.addEventListener('click', () => {
    state.inventoryLocation = chip.dataset.location;
    $$('[data-location]').forEach((c) => {
      const active = c === chip;
      c.classList.toggle('active', active);
      c.setAttribute('aria-pressed', String(active));
    });
    renderInventory();
  }));
  $('#chip-favorites')?.addEventListener('click', (e) => {
    state.inventoryFavoritesOnly = !state.inventoryFavoritesOnly;
    e.currentTarget.classList.toggle('active', state.inventoryFavoritesOnly);
    e.currentTarget.setAttribute('aria-pressed', String(state.inventoryFavoritesOnly));
    renderInventory();
  });
  $('#inventory-search')?.addEventListener('input', (e) => { state.inventorySearch = e.target.value; renderInventory(); });
  $('#inventory-list')?.addEventListener('click', (e) => {
    const favBtn = e.target.closest('[data-toggle-favorite]');
    if (favBtn) { toggleItemFavorite(favBtn.dataset.toggleFavorite); return; }
    const clear = e.target.closest('#btn-clear-inv-filters');
    if (clear) {
      state.inventorySearch = ''; state.inventoryLocation = 'all'; state.inventoryExpiryFilter = 'all';
      state.inventoryFavoritesOnly = false;
      $('#inventory-search').value = '';
      const favChip = $('#chip-favorites');
      if (favChip) { favChip.classList.remove('active'); favChip.setAttribute('aria-pressed', 'false'); }
      $$('[data-location]').forEach((c) => {
        const active = c.dataset.location === 'all';
        c.classList.toggle('active', active);
        c.setAttribute('aria-pressed', String(active));
      });
      $$('#inventory-kpis .kpi-card').forEach((c) => {
        const active = c.dataset.expiryFilter === 'all';
        c.classList.toggle('active-filter', active);
        c.setAttribute('aria-pressed', String(active));
      });
      renderInventory(); return;
    }
    const toggle = e.target.closest('[data-toggle-batches]');
    if (toggle) {
      const panel = document.getElementById(toggle.dataset.toggleBatches);
      if (panel) {
        const expanded = toggle.getAttribute('aria-expanded') === 'true';
        const groupKey = toggle.dataset.batchGroup;
        if (groupKey) {
          if (expanded) state.expandedBatches.delete(groupKey);
          else state.expandedBatches.add(groupKey);
        }
        panel.hidden = expanded;
        toggle.setAttribute('aria-expanded', String(!expanded));
        toggle.textContent = expanded ? 'Chargen anzeigen ▾' : 'Chargen verbergen ▴';
      }
      return;
    }
    const qtyBtn = e.target.closest('[data-qty-delta]');
    if (qtyBtn) { adjustItemQuantity(qtyBtn.dataset.id, Number(qtyBtn.dataset.qtyDelta)); return; }
    const editBtn = e.target.closest('[data-edit-item]');
    if (editBtn) {
      const item = state.items.find((i) => String(i.id) === String(editBtn.dataset.editItem));
      if (item) window.openItemModal(item);
    }
  });

  // Meal plan
  $('#btn-week-prev')?.addEventListener('click', () => { state.mealWeekStart = addDaysToDate(state.mealWeekStart, -7); loadMealPlan(); });
  $('#btn-week-next')?.addEventListener('click', () => { state.mealWeekStart = addDaysToDate(state.mealWeekStart, 7); loadMealPlan(); });
  $('#btn-week-today')?.addEventListener('click', () => { state.mealWeekStart = mondayOf(new Date()); loadMealPlan(); });
  $('#btn-plan-meal')?.addEventListener('click', () => window.openMealModal());
  $('#btn-mealplan-to-shopping')?.addEventListener('click', handleMealPlanToShopping);
  $('#form-meal')?.addEventListener('submit', handleSaveMeal);
  $('#meal-recipe')?.addEventListener('change', syncMealTitleFromRecipe);
  $('#meal-servings-minus')?.addEventListener('click', () => setMealServings(state.mealServings - 1));
  $('#meal-servings-plus')?.addEventListener('click', () => setMealServings(state.mealServings + 1));
  $('#btn-delete-meal')?.addEventListener('click', handleDeleteMeal);
  $('#meal-plan-board')?.addEventListener('click', (e) => {
    const add = e.target.closest('[data-plan-date]');
    if (add) { window.openMealModal(null, add.dataset.planDate, add.dataset.planSlot); return; }
    const edit = e.target.closest('[data-edit-meal]');
    if (edit) {
      const entry = state.mealPlan.find((m) => String(m.id) === String(edit.dataset.editMeal));
      if (entry) window.openMealModal(entry); return;
    }
    const del = e.target.closest('[data-delete-meal]');
    if (del) {
      const entry = state.mealPlan.find((m) => String(m.id) === String(del.dataset.deleteMeal));
      if (entry) askConfirm('Mahlzeit löschen?', `„${entry.title}“ am ${formatDateDE(entry.date)} entfernen?`, async () => {
        try { await apiFetch(`/meal-plan/${encodeURIComponent(entry.id)}`, { method: 'DELETE' }); showToast('Mahlzeit entfernt.'); await loadMealPlan(); }
        catch (err) { showToast(`Löschen fehlgeschlagen: ${err.message}`, 'danger'); }
      });
    }
  });

  // Recipes
  $('#recipe-search')?.addEventListener('input', (e) => { state.recipeSearch = e.target.value; renderRecipes(); });
  $('#btn-import-mode-url')?.addEventListener('click', () => setImportMode('url'));
  $('#btn-import-mode-text')?.addEventListener('click', () => setImportMode('text'));
  $('#modal-import-recipe')?.addEventListener('close', () => {
    stopImportJobPolling();
    importJobInFlight = false;
    setImportControlsDisabled(false);
    showImportJobStatus('');
  });
  $('#btn-export-json')?.addEventListener('click', handleExportJson);
  $('#btn-logout-all-devices')?.addEventListener('click', handleLogoutAllDevices);
  $('#btn-delete-account')?.addEventListener('click', handleDeleteAccount);
  $('#btn-use-leftovers')?.addEventListener('click', (e) => {
    state.useLeftovers = !state.useLeftovers;
    e.currentTarget.classList.toggle('active', state.useLeftovers);
    e.currentTarget.setAttribute('aria-pressed', String(state.useLeftovers));
    renderRecipes();
  });
  $('#btn-new-recipe')?.addEventListener('click', () => window.openNewRecipeModal());
  $('#btn-import-recipe')?.addEventListener('click', () => window.openImportRecipeModal());
  $('#form-import-recipe')?.addEventListener('submit', handleImportRecipe);
  $('#btn-import-async')?.addEventListener('click', handleImportRecipeAsync);
  $('#btn-add-ingredient-row')?.addEventListener('click', () => addIngredientRow());
  $('#btn-add-step-row')?.addEventListener('click', () => addStepRow());
  $('#form-recipe')?.addEventListener('submit', handleSaveRecipe);
  $('#recipes-list')?.addEventListener('click', (e) => {
    const card = e.target.closest('[data-open-recipe]');
    if (card) openRecipeDetail(card.dataset.openRecipe);
  });
  $('#recipes-list')?.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' && e.key !== ' ') return;
    const card = e.target.closest('[data-open-recipe]');
    if (card) { e.preventDefault(); openRecipeDetail(card.dataset.openRecipe); }
  });

  // Recipe detail
  $('#detail-recipe-body')?.addEventListener('click', (e) => {
    const sv = e.target.closest('[data-detail-servings]');
    if (sv) { setDetailServings(state.detailServings + Number(sv.dataset.detailServings)); return; }
    const step = e.target.closest('[data-toggle-step]');
    if (step) {
      const idx = Number(step.dataset.toggleStep);
      if (state.detailDoneSteps.has(idx)) state.detailDoneSteps.delete(idx);
      else state.detailDoneSteps.add(idx);
      renderRecipeDetail();
    }
  });
  $('#detail-recipe-body')?.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' && e.key !== ' ') return;
    const step = e.target.closest('[data-toggle-step]');
    if (step) { e.preventDefault(); step.click(); }
  });
  $('#detail-recipe-footer')?.addEventListener('click', (e) => {
    const edit = e.target.closest('[data-detail-edit]');
    if (edit) {
      const r = state.recipes.find((x) => String(x.id) === String(edit.dataset.detailEdit));
      if (r) window.openNewRecipeModal(r); return;
    }
    const del = e.target.closest('[data-detail-delete]');
    if (del) { handleDeleteRecipe(del.dataset.detailDelete); return; }
    const miss = e.target.closest('[data-detail-missing]');
    if (miss) { handleAddMissingToShopping(miss.dataset.detailMissing, state.detailServings); return; }
    const cook = e.target.closest('[data-detail-cook]');
    if (cook) handleCookRecipe(cook.dataset.detailCook, state.detailServings);
  });

  // Scan
  $('#btn-mode-in')?.addEventListener('click', () => setScanMode('in'));
  $('#btn-mode-out')?.addEventListener('click', () => setScanMode('out'));
  $('#scan-form')?.addEventListener('submit', (e) => {
    e.preventDefault();
    const input = $('#scan-barcode-input');
    const code = input.value;
    input.value = '';
    processBarcode(code);
    focusScannerInput();
  });
  $$('.preset-chips [data-days]').forEach((chip) => chip.addEventListener('click', () => {
    $('#scan-expiry-date').value = addDaysISO(Number(chip.dataset.days));
    focusScannerInput();
  }));
  $('#btn-clear-scan-date')?.addEventListener('click', () => { $('#scan-expiry-date').value = ''; focusScannerInput(); });
  $('#btn-toggle-camera')?.addEventListener('click', toggleCameraScanner);
  $('#btn-clear-scan-history')?.addEventListener('click', () => { state.scanHistory = []; saveScanHistory(); renderScanHistory(); });
  $('#btn-print-qr')?.addEventListener('click', () => { $('#action-qr-details').open = true; window.print(); });

  // Shopping
  $('#shopping-add-form')?.addEventListener('submit', handleAddShopping);
  $('#shopping-list-container')?.addEventListener('change', (e) => {
    const cb = e.target.closest('[data-toggle-shopping]');
    if (cb) toggleShoppingItem(cb.dataset.toggleShopping, cb.checked);
  });
  $('#shopping-list-container')?.addEventListener('click', (e) => {
    const qtyBtn = e.target.closest('[data-shopping-qty-delta]');
    if (qtyBtn) {
      adjustShoppingQuantity(qtyBtn.dataset.shoppingQtyId, Number(qtyBtn.dataset.shoppingQtyDelta) || 0);
      return;
    }
    const del = e.target.closest('[data-delete-shopping]');
    if (del) deleteShoppingItem(del.dataset.deleteShopping);
  });
  $('#btn-open-checkout')?.addEventListener('click', () => openModal('modal-checkout'));
  $('#form-checkout')?.addEventListener('submit', handleShoppingCheckout);

  // Expenses
  $('#btn-open-receipt-modal')?.addEventListener('click', openReceiptModal);
  $('#btn-parse-receipt')?.addEventListener('click', handleParseReceipt);
  $('#btn-add-receipt-line')?.addEventListener('click', () => addReceiptLineRow());
  $('#form-receipt')?.addEventListener('submit', handleSaveReceipt);
  $('#receipt-file-input')?.addEventListener('change', async (e) => {
    const file = e.target.files?.[0];
    if (file) $('#receipt-raw-text').value = await file.text();
  });
  $('#receipts-list')?.addEventListener('click', (e) => {
    const delBtn = e.target.closest('[data-delete-receipt]');
    if (delBtn) { e.preventDefault(); handleDeleteReceipt(delBtn.dataset.deleteReceipt); }
  });
}

async function refreshAll() {
  await Promise.all([loadInventory(), loadShopping(), loadRecipes(), loadMealPlan(), loadExpenses()]);
}

/* ==================== Auth (module scope) ==================== */

let authRegisterMode = false;

function setAuthError(msg) {
  const el = document.getElementById('auth-error');
  if (el) el.textContent = msg || '';
}

function validateCreds(u, p, registering = false) {
  if (!u || !p || !/\p{L}/u.test(u)) return false;
  if (registering) return p.length >= 10 && /\p{L}/u.test(p) && /\d/.test(p);
  return true;
}

function configureAuthOverlay() {
  const tokenMode = isTokenAuthMode();
  const accounts = isAccountsAuthMode();
  const regEnabled = Boolean(state.authConfig?.registration_enabled);
  const credsRow = document.getElementById('auth-credentials');
  const tokenRow = document.getElementById('auth-token-row');
  const toggle = document.getElementById('auth-toggle-mode');
  const submit = document.getElementById('auth-submit');
  const hint = document.getElementById('auth-hint');
  const title = document.getElementById('auth-title');
  const confirmRow = document.getElementById('auth-confirm-row');
  const usernameInput = document.getElementById('auth-username');
  const passwordInput = document.getElementById('auth-password');

  if (credsRow) credsRow.hidden = tokenMode;
  if (tokenRow) tokenRow.hidden = !tokenMode;
  if (toggle) toggle.hidden = tokenMode || !accounts || !regEnabled;
  if (confirmRow) confirmRow.hidden = !authRegisterMode || tokenMode;
  if (usernameInput) usernameInput.required = !tokenMode;
  if (passwordInput) {
    passwordInput.required = !tokenMode;
    passwordInput.minLength = authRegisterMode && !tokenMode ? 10 : 1;
    passwordInput.autocomplete = authRegisterMode ? 'new-password' : 'current-password';
  }
  if (title) title.textContent = tokenMode ? 'API-Token eingeben' : (authRegisterMode ? 'Registrieren' : 'Anmelden');
  if (submit) submit.textContent = tokenMode ? 'Token prüfen' : (authRegisterMode ? 'Registrieren' : 'Anmelden');
  if (hint) {
    hint.textContent = tokenMode
      ? 'Gib den Bearer-API-Token ein. Er wird nur für diese Sitzung im Browser gespeichert.'
      : '';
    hint.hidden = !tokenMode;
  }
  const accountBtns = ['#btn-logout-all-devices', '#btn-delete-account'];
  accountBtns.forEach((sel) => { const el = $(sel); if (el) el.hidden = !accounts || !state.authToken; });
}

async function probeAuthConfig() {
  try {
    const r = await fetch('/api/auth/config');
    if (!r.ok) {
      state.authConfig = { auth_required: false, auth_mode: 'off', mode: 'off', registration_enabled: true };
    } else {
      state.authConfig = (await r.json()) || state.authConfig;
    }
    state.authMode = state.authConfig.auth_mode || state.authConfig.mode || 'off';
  } catch {
    state.authConfig = { auth_required: false, auth_mode: 'off', mode: 'off', registration_enabled: true };
    state.authMode = 'off';
  }
  configureAuthOverlay();
}

async function doLogin(username, password) {
  const r = await apiFetch('/auth/login', { method: 'POST', body: JSON.stringify({ username, password }) });
  setAuthToken(r.access_token);
  state.authUser = r.user || null;
  hideAuthOverlay();
  configureAuthOverlay();
  await refreshAll();
}

async function doRegister(username, password) {
  const r = await apiFetch('/auth/register', { method: 'POST', body: JSON.stringify({ username, password }) });
  setAuthToken(r.access_token);
  state.authUser = r.user || null;
  hideAuthOverlay();
  configureAuthOverlay();
  await refreshAll();
}

async function doLoginToken(token) {
  setAuthToken(token);
  await apiFetch('/items');
  hideAuthOverlay();
  configureAuthOverlay();
  await refreshAll();
}

function clearLocalData() {
  state.items = [];
  state.shopping = [];
  state.recipes = [];
  state.mealPlan = [];
  state.receipts = [];
  state.spending = [];
  state.expensesSummary = null;
  state.expandedBatches.clear();
  state.scanHistory = [];
  try { localStorage.removeItem('fridgetrack_scan_history'); } catch { /* storage unavailable */ }
  renderInventory();
  renderShopping();
  renderRecipes();
  renderMealPlan();
  renderExpenses();
  renderScanHistory();
}

async function doLogout() {
  try { await apiFetch('/auth/logout', { method: 'POST' }); } catch { /* ignore */ }
  clearAuthToken();
  clearLocalData();
  configureAuthOverlay();
  showAuthOverlay();
}

function bindAuthEvents() {
  const authToggle = document.getElementById('auth-toggle-mode');
  if (authToggle) authToggle.addEventListener('click', () => {
    authRegisterMode = !authRegisterMode;
    configureAuthOverlay();
    setAuthError('');
  });
  const authForm = document.getElementById('auth-form');
  if (authForm) authForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    setAuthError('');
    if (isTokenAuthMode()) {
      const token = document.getElementById('auth-token').value.trim();
      if (!token) { setAuthError('Bitte einen API-Token eingeben.'); return; }
      const submit = document.getElementById('auth-submit');
      if (submit) { submit.disabled = true; submit.textContent = 'Prüfe…'; }
      try { await doLoginToken(token); }
      catch (err) { clearAuthToken(); setAuthError(err.message || 'Token ungültig'); }
      finally { configureAuthOverlay(); }
      return;
    }
    const u = document.getElementById('auth-username').value.trim();
    const p = document.getElementById('auth-password').value;
    const p2 = document.getElementById('auth-password2').value;
    if (!validateCreds(u, p, authRegisterMode)) {
      setAuthError(authRegisterMode
        ? 'Benutzername/Passwort ungültig (min. 10 Zeichen, Buchstabe+Ziffer).'
        : 'Bitte Benutzername und Passwort eingeben.');
      return;
    }
    try {
      if (authRegisterMode) {
        if (p !== p2) { setAuthError('Passwörter stimmen nicht überein.'); return; }
        await doRegister(u, p);
      } else {
        await doLogin(u, p);
      }
    } catch (err) {
      setAuthError(err.message || (authRegisterMode ? 'Registrierung fehlgeschlagen' : 'Anmeldung fehlgeschlagen'));
    }
  });
  document.querySelectorAll('#btn-logout, [data-logout]').forEach((lb) => {
    lb.addEventListener('click', async () => { await doLogout(); });
  });
}

function registerServiceWorker() {
  if (!('serviceWorker' in navigator)) return;
  window.addEventListener('load', () => {
    navigator.serviceWorker.register('./sw.js', { scope: './' }).catch(() => { /* offline support optional */ });
  });
}

document.addEventListener('DOMContentLoaded', () => {
  applyTheme(state.theme);
  bindEvents();
  bindAuthEvents();
  registerServiceWorker();
  renderScanHistory();
  renderActionQRCodes();
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) {
      stopCameraScanner().catch(() => { /* ignore */ });
    }
  });
  const params = new URLSearchParams(window.location.search);
  const tabParam = params.get('tab');
  if (tabParam && ['inventory', 'meal-plan', 'recipes', 'shopping', 'expenses', 'scan'].includes(tabParam)) {
    switchTab(tabParam);
  }

  // startup ordering
  (async () => {
    await probeAuthConfig();
    const accounts = isAccountsAuthMode();
    const tokenMode = isTokenAuthMode();
    if (!accounts && !tokenMode) {
      hideAuthOverlay();
      await refreshAll();
      const recipeParam = new URLSearchParams(window.location.search).get('recipe');
      if (recipeParam) openRecipeDetail(recipeParam);
      return;
    }
    if (!state.authToken) { configureAuthOverlay(); showAuthOverlay(); return; }
    try {
      if (tokenMode) await apiFetch('/items');
      else await apiFetch('/auth/me');
      hideAuthOverlay();
      configureAuthOverlay();
      await refreshAll();
      const recipeParam = new URLSearchParams(window.location.search).get('recipe');
      if (recipeParam) openRecipeDetail(recipeParam);
    } catch {
      clearAuthToken();
      configureAuthOverlay();
      showAuthOverlay();
    }
  })();
});
