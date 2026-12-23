const $ = s => document.querySelector(s);

// Session token lives strictly in browser memory — never localStorage, sessionStorage, or URL.
let authSessionToken = '';
let eventSocket = null;
let wsReconnectTimer = null;
let wsRefreshTimer = null;
let wsHealthTimer = null;
let currentView = 'overview';
let activeBatchOp = null;
let lastOverviewWsRefreshAt = 0;
const pendingWsBatch = {
  types: new Set(),
  signalIds: new Set(),
  cacheKeys: new Set(),
};

function showAuthModal(errMsg = '') {
  const overlay = $('#lan-auth-overlay');
  if (overlay) overlay.classList.remove('hidden');
  if ($('#lan-auth-error')) $('#lan-auth-error').textContent = errMsg;
  if ($('#lock-session-btn')) $('#lock-session-btn').style.display = 'none';
  if ($('#health')) $('#health').textContent = 'Locked — Pair with Android device';
  disconnectWebSocket();
}

function hideAuthModal() {
  const overlay = $('#lan-auth-overlay');
  if (overlay) overlay.classList.add('hidden');
  if ($('#lan-auth-error')) $('#lan-auth-error').textContent = '';
  if ($('#lock-session-btn')) $('#lock-session-btn').style.display = 'inline-block';
}

function api(u, o = {}) {
  const headers = {
    'Content-Type': 'application/json',
    'X-Requested-With': 'SignalAnalyzerDashboard',
    ...(o.headers || {}),
  };
  if (authSessionToken) {
    headers['Authorization'] = 'Bearer ' + authSessionToken;
  }
  return fetch(u, { ...o, headers }).then(async r => {
    let x = {};
    try { x = await r.json(); } catch (_) {}
    if (r.status === 401) {
      authSessionToken = '';
      showAuthModal(x.error || 'Session expired. Re-enter access token.');
      throw Error(x.error || 'Authentication required');
    }
    if (!r.ok) throw Error(x.error || x.detail || `Request failed (${r.status})`);
    return x;
  });
}

const esc = x => String(x ?? '').replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

function disconnectWebSocket() {
  if (wsReconnectTimer) { clearTimeout(wsReconnectTimer); wsReconnectTimer = null; }
  if (wsRefreshTimer) { clearTimeout(wsRefreshTimer); wsRefreshTimer = null; }
  if (wsHealthTimer) { clearTimeout(wsHealthTimer); wsHealthTimer = null; }
  pendingWsBatch.types.clear();
  pendingWsBatch.signalIds.clear();
  pendingWsBatch.cacheKeys.clear();
  if (eventSocket) {
    try { eventSocket.close(); } catch (_) {}
    eventSocket = null;
  }
}

function connectWebSocket() {
  disconnectWebSocket();
  if (!authSessionToken) return;
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const ws = new WebSocket(`${proto}//${location.host}/ws/events`);
  eventSocket = ws;
  ws.onopen = () => {
    ws.send(JSON.stringify({ type: 'auth', token: authSessionToken }));
  };
  ws.onmessage = ev => {
    try {
      const msg = JSON.parse(ev.data);
      if (msg.type === 'auth_ok') {
        $('#health').textContent = 'Connected (Live LAN sync)';
        return;
      }
      if (msg.type === 'auth_error') {
        authSessionToken = '';
        showAuthModal('WebSocket authorization failed.');
        return;
      }
      if (msg.type === 'batch.progress') {
        try {
          const p = typeof msg.detail === 'string' ? JSON.parse(msg.detail) : (msg.detail || {});
          updateBatchProgressUi(p);
        } catch (_) {}
        return;
      }
      // API health updates should NEVER force a Signals list/chart refresh
      if (msg.type === 'api.health.changed') {
        clearTimeout(wsHealthTimer);
        wsHealthTimer = setTimeout(() => {
          loadApiHealth().catch(() => {});
          if (currentView === 'logs') loadLogs().catch(() => {});
        }, 500);
        return;
      }
      if (activeBatchOp && (msg.type === 'signal.changed' || msg.type === 'schedule.changed' || msg.type === 'market.cache.changed')) {
        return;
      }
      // Coalesce data events and preserve which signal IDs / cache keys changed
      if (['signal.changed', 'sync.completed', 'schedule.changed', 'market.cache.changed', 'channel_group.changed'].includes(msg.type)) {
        pendingWsBatch.types.add(msg.type);
        if (msg.entity_id != null && !isNaN(Number(msg.entity_id))) {
          pendingWsBatch.signalIds.add(Number(msg.entity_id));
        }
        if (msg.type === 'market.cache.changed' && msg.detail) {
          pendingWsBatch.cacheKeys.add(String(msg.detail).trim().toUpperCase());
        }
        clearTimeout(wsRefreshTimer);
        wsRefreshTimer = setTimeout(() => {
          const batch = {
            types: new Set(pendingWsBatch.types),
            signalIds: new Set(pendingWsBatch.signalIds),
            cacheKeys: new Set(pendingWsBatch.cacheKeys),
          };
          pendingWsBatch.types.clear();
          pendingWsBatch.signalIds.clear();
          pendingWsBatch.cacheKeys.clear();
          signalsPageCache.clear();
          if (batch.types.has('sync.completed') || currentView === 'market') {
            loadApiHealth({ maxAgeMs: 2500 }).catch(() => {});
          }
          if (!$('#review-drawer-backdrop')?.classList.contains('open')) {
            refreshActiveView(batch);
          }
        }, 600);
      }
    } catch (_) {}
  };
  ws.onclose = () => {
    if (authSessionToken) {
      $('#health').textContent = 'Reconnecting live stream...';
      wsReconnectTimer = setTimeout(connectWebSocket, 3500);
    }
  };
}

function refreshActiveView(wsBatch = null) {
  if (!authSessionToken) return;
  if (currentView === 'overview') {
    if (wsBatch) {
      const hasOvChange = wsBatch.types.has('signal.changed') || wsBatch.types.has('sync.completed');
      const now = Date.now();
      if (!hasOvChange || (now - lastOverviewWsRefreshAt) < 2500) return;
      lastOverviewWsRefreshAt = now;
    }
    overview().catch(() => {});
  }
  else if (currentView === 'inbox') {
    if (wsBatch) {
      const hasInboxChange = wsBatch.types.has('signal.changed') || wsBatch.types.has('sync.completed');
      const now = Date.now();
      if (!hasInboxChange || inboxState.inFlightUserSwitch || (now - inboxState.lastWsRefreshAt) < 5000) {
        return;
      }
      inboxState.lastWsRefreshAt = now;
      refreshInboxView({ quiet: true }).catch(() => {});
    } else {
      refreshInboxView({ quiet: false }).catch(() => {});
    }
  }
  else if (currentView === 'signals') loadSignals({ fromWs: Boolean(wsBatch), wsBatch }).catch(() => {});
  else if (currentView === 'notifications') notificationLog().catch(() => {});
  else if (currentView === 'market') { loadApiHealth().catch(() => {}); coverage().catch(() => {}); }
  else if (currentView === 'analytics') loadAnalytics().catch(() => {});
  else if (currentView === 'analyzer') loadFormatTrainerView().catch(() => {});
  else if (currentView === 'logs') loadLogs().catch(() => {});
}

async function busy(button, label, task) {
  let original = button.textContent;
  button.disabled = true;
  button.textContent = label;
  try {
    return await task();
  } finally {
    button.disabled = false;
    button.textContent = original;
  }
}

function fmtDateTime(iso) {
  if (!iso) return '—';
  const d = new Date(iso);
  if (isNaN(d.getTime())) return String(iso);
  return d.toLocaleString('en-IN', {
    day: '2-digit', month: 'short', year: 'numeric',
    hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: true
  });
}

function fmtShortTime(iso) {
  if (!iso) return '';
  const d = new Date(iso);
  if (isNaN(d.getTime())) return String(iso);
  return d.toLocaleString('en-IN', {
    day: '2-digit', month: 'short',
    hour: '2-digit', minute: '2-digit', hour12: false
  });
}

function fmtPnl(amount, currency = 'INR') {
  const num = Number(amount || 0);
  const sym = currency === 'USD' ? '$' : '₹';
  const sign = num > 0 ? '+' : num < 0 ? '-' : '';
  const absStr = Math.abs(num).toLocaleString('en-IN', { minimumFractionDigits: 0, maximumFractionDigits: 2 });
  return `${sign}${sym}${absStr}`;
}

function table(d, f) {
  return d.length
    ? `<table><thead><tr>${f.map(x => `<th>${esc(x)}</th>`).join('')}</tr></thead><tbody>${d.map(r => `<tr>${f.map(x => `<td>${esc(Array.isArray(r[x]) ? r[x].join(', ') : r[x])}</td>`).join('')}</tr>`).join('')}</tbody></table>`
    : '<p class="muted">No data yet.</p>';
}

function bars(d) {
  const maxVal = Math.max(1, ...d.map(x => Number(x.value || 0)));
  return d.length
    ? d.map(x => `<div><span class="bar-label"><b>${esc(x.name)}</b><b>${esc(x.value)}</b></span><span class="bar"><i style="width:${Math.min(100, Math.round((Number(x.value || 0) / maxVal) * 100))}%"></i></span></div>`).join('')
    : '<p class="muted">No data yet.</p>';
}

let sf = { group_id: '', category: '', channel: '', status: '', tp_filter: '', pnl_basis: 'tp1', entry_mode: 'combined', execution_mode: 'standard', date_from: '', date_to: '', notification_filter: 'primary' };
let signalGroupsCache = [];
let signalSearchQuery = '';
let af = { group_id: '', category: '', channel: '', date_from: '', date_to: '', pnl_basis: 'tp1', entry_mode: 'combined', execution_mode: 'standard' };
let gf = { group_id: '', category: '', verification_status: '', date_from: '', date_to: '', pnl_basis: 'tp1', entry_mode: 'combined', execution_mode: 'standard' };
let cgState = { editingId: null, groups: [], availableChannels: [], channelItems: [], activeCategory: '', selectedChannels: new Set(), visibleChannels: [] };
let analyticsTableState = { rows: [], basisLbl: 'TP1', entryLbl: 'Default', search: '', sortBy: 'total', sortDir: 'desc' };
let selectedSignals = new Set();
let expandedSignals = new Set();
let chartCache = new Map();
const chartInstances = new Map(); // signalId -> CandlestickChartController
const chartInFlight = new Map();  // signalId -> Promise
const cardSignatures = new Map(); // signalId -> memoized structural signature (card DOM)
const cardChartSignatures = new Map(); // signalId -> memoized chart-relevant signature (excludes age_minutes & pnl_basis)
let lastSummarySignature = '';
let lastFiltersSignature = '';
let signalsLoadSeq = 0;
let lastSignalsData = [];
let lastSignalsSummary = null;
const SIGNALS_PAGE_SIZE = 50;
let signalsTotalCount = 0;
let signalsHasMore = false;
let signalsNeedsReviewCount = 0;
let signalsAbortController = null;
let signalSearchDebounceTimer = null;
const signalFullCache = new Map(); // signalId -> hydrated full signal (events + raw_levels)
const signalsPageCache = new Map(); // filterKey -> { items, totalCount, hasMore, needsReviewCount, summary, filters }
const viewVisitedCache = new Set(); // tabs with warm DOM snapshots
let activeViewSyncToken = 0;

function getSignalsFilterCacheKey() {
  return JSON.stringify([
    sf.category || '', sf.group_id || '', sf.channel || '', sf.status || '',
    sf.tp_filter || '', sf.pnl_basis || 'tp1', sf.entry_mode || 'combined',
    sf.execution_mode || 'standard', sf.date_from || '', sf.date_to || '',
    sf.notification_filter || 'primary', signalSearchQuery.trim().toLowerCase()
  ]);
}

function setViewSyncing(active, label = 'Syncing...') {
  const pill = $('#view-sync-pill');
  const txt = $('#view-sync-text');
  if (!pill) return;
  if (active) {
    if (txt) txt.textContent = label;
    pill.style.display = 'inline-flex';
  } else {
    pill.style.display = 'none';
  }
}
let reviewQueueIds = [];
let reviewQueueIdx = 0;
let reviewQueueMode = false;

function fmtCompactPrice(v) {
  if (v == null || v === '' || isNaN(Number(v))) return '—';
  const n = Number(v);
  const a = Math.abs(n);
  if (a >= 1000) return Number.isInteger(n) ? String(n) : n.toFixed(2);
  if (a >= 10) return Number(n.toFixed(2)).toString();
  if (a >= 1) return Number(n.toFixed(4)).toString();
  return Number(n.toFixed(5)).toString();
}

function isEditedSignal(r) {
  return String(r?.parsing_explanation || '').toLowerCase().includes('edited');
}

function buildSignalLadderHtml(r, compact = false) {
  const status = r.verification_status || '';
  const isSlHit = status === 'stop_loss_hit';
  const isSlAfterTp = Boolean(r.closed_by_sl_after_tp);
  const isEntryActive = status === 'entry_hit';
  const isEntryReached = isEntryActive || status === 'target_hit' || isSlHit || Number(r.trades_count || 0) > 0;
  const isMarketNow = r.entry_mode === 'market_now';
  const targets = Array.isArray(r.targets) ? r.targets : [];
  const shownTargets = targets.slice(0, 3);
  const extraCount = Math.max(0, targets.length - 3);
  const maxTpHit = Number(r.max_tp_hit || 0);

  const nodes = [
    {
      kind: 'sl',
      label: isSlAfterTp ? 'SL*' : 'SL',
      price: fmtCompactPrice(r.stop_loss),
      hit: isSlHit,
      active: false,
      warn: isSlAfterTp,
    },
    {
      kind: 'entry',
      label: isMarketNow ? 'MKT' : 'ENTRY',
      price: r.entry_price != null ? fmtCompactPrice(r.entry_price) : (isMarketNow ? 'MKT NOW' : '—'),
      hit: isEntryReached,
      active: isEntryActive,
      warn: false,
    },
  ];
  if (!shownTargets.length) {
    nodes.push({ kind: 'tp', label: 'TP1', price: '—', hit: false, active: false, warn: false });
  } else {
    shownTargets.forEach((p, i) => {
      const n = i + 1;
      const isHit = maxTpHit >= n || (status === 'target_hit' && n === 1 && maxTpHit === 0);
      nodes.push({
        kind: 'tp',
        label: (i === 2 && extraCount > 0) ? `TP3+${extraCount}` : `TP${n}`,
        price: fmtCompactPrice(p),
        hit: isHit,
        active: false,
        warn: false,
      });
    });
  }

  function segClass(left, right) {
    if (left.kind === 'sl' && left.hit) return 'lit-sl';
    if (left.kind === 'sl' && left.warn) return 'lit-warn';
    if (right.kind === 'tp' && right.hit) return 'lit-tp';
    if (left.kind === 'entry' && left.active && right.kind === 'tp') return 'lit-active';
    return '';
  }

  const stepsHtml = nodes.map((nd, idx) => {
    const leftSeg = idx > 0 ? `<span class="ladder-seg left ${segClass(nodes[idx - 1], nd)}"></span>` : '';
    const rightSeg = idx < nodes.length - 1 ? `<span class="ladder-seg right ${segClass(nd, nodes[idx + 1])}"></span>` : '';
    const dotCls = `ladder-dot kind-${nd.kind} ${nd.hit ? 'hit' : ''} ${nd.active ? 'active' : ''} ${nd.warn ? 'warn' : ''}`.trim();
    const lblCls = nd.kind === 'sl' ? (nd.hit ? 'lbl-sl-hit' : nd.warn ? 'lbl-warn' : 'lbl-sl')
      : nd.kind === 'entry' ? (nd.hit || nd.active ? 'lbl-entry' : '')
      : nd.hit ? 'lbl-tp-hit' : '';
    const priceCls = (nd.kind === 'tp' && nd.hit) ? 'price-hit'
      : (nd.kind === 'sl' && nd.hit) ? 'price-sl'
      : nd.warn ? 'price-warn'
      : nd.price === '—' ? 'price-muted' : '';
    const displayLbl = (nd.kind === 'tp' && nd.hit) ? `${nd.label} ✓` : nd.label;
    return `
      <div class="ladder-step">
        <div class="ladder-track-row">${leftSeg}${rightSeg}<span class="${dotCls}"></span></div>
        <span class="ladder-lbl ${lblCls}">${esc(displayLbl)}</span>
        <span class="ladder-price ${priceCls}">${esc(nd.price)}</span>
      </div>`;
  }).join('');

  return `<div class="tp-ladder ${compact ? 'compact' : ''}"><div class="ladder-nodes">${stepsHtml}</div></div>`;
}

function updateBatchBar() {
  const bar = $('#batch-action-bar');
  const lbl = $('#batch-count-label');
  if (!bar) return;
  const count = selectedSignals.size;
  if (count > 0 && currentView === 'signals') {
    bar.classList.remove('hidden');
    if (lbl) lbl.textContent = `${count} selected`;
  } else {
    bar.classList.add('hidden');
  }
}

function fmtNearCompact(r) {
  if (!r || r.closest_entry_gap == null) return '';
  const pts = fmtCompactPrice(Number(r.closest_entry_gap));
  const pct = r.closest_entry_pct != null
    ? Number(r.closest_entry_pct).toFixed(2)
    : (r.entry_price ? ((Number(r.closest_entry_gap) / Number(r.entry_price)) * 100).toFixed(2) : '');
  return pct ? `Δ${pts} / ${pct}%` : `Δ${pts}`;
}

function statusBadge(status, isManualNeeded, isAutoScheduled, closedBySlAfterTp = false, maxTpHit = 0, monitoringPhase = '', parsingStatus = '', signalRow = null) {
  if (parsingStatus === 'waiting_setup') {
    return '<span class="pill badge-orange">Waiting for Setup</span>';
  }
  if (parsingStatus === 'teaser_linked') {
    return '<span class="pill badge-muted">Linked Ref</span>';
  }
  if (status === 'target_hit' && closedBySlAfterTp) {
    return `<span class="pill badge-green">TP${Math.max(1, maxTpHit)} ✓ → SL Closed</span>`;
  }
  if (status === 'target_hit' && monitoringPhase === 'expired') {
    return `<span class="pill badge-green">${maxTpHit >= 1 ? `TP${maxTpHit} Hit · Closed` : 'TP Hit · Closed'}</span>`;
  }
  if (status === 'target_hit' && maxTpHit >= 1) {
    return `<span class="pill badge-green">TP${maxTpHit} Hit</span>`;
  }
  if (status === 'entry_hit' && monitoringPhase === 'expired') {
    return `<span class="pill badge-muted">Entry Hit · Closed</span>`;
  }
  if ((status === 'pending' || status === 'awaiting_market_data') && monitoringPhase === 'expired') {
    return `<span class="pill badge-muted">Closed</span>`;
  }
  if ((status === 'pending' || status === 'awaiting_market_data') && monitoringPhase === 'manual_required') {
    return `<span class="pill badge-orange">Manual Verify</span>`;
  }
  const nearDelta = fmtNearCompact(signalRow);
  if (status === 'missed_entry_tp') {
    const tpTag = signalRow?.missed_tp_level ? `TP${signalRow.missed_tp_level}` : 'TP';
    const lbl = nearDelta ? `Near ${nearDelta} → ${tpTag}` : `Near Entry → ${tpTag}`;
    return `<span class="pill badge-orange">${esc(lbl)}</span>`;
  }
  if (status === 'missed_entry_sl') {
    const lbl = nearDelta ? `Near ${nearDelta} → SL` : 'Near Entry → SL';
    return `<span class="pill badge-orange">${esc(lbl)}</span>`;
  }
  if (status === 'entry_not_hit') {
    const lbl = nearDelta ? `No Entry (${nearDelta})` : 'No Entry (Closed)';
    return `<span class="pill badge-muted">${esc(lbl)}</span>`;
  }
  const map = {
    target_hit: ['TP Hit', 'badge-green'],
    stop_loss_hit: ['SL Hit', 'badge-red'],
    entry_hit: ['Entry Hit', 'badge-blue'],
    breakeven_closed: ['BE Closed (0 P&L)', 'badge-green'],
    missed_reentry: ['Missed Re-entry (Flat)', 'badge-muted'],
    breakeven_waiting: ['Flat · Wait Re-entry', 'badge-blue'],
    ambiguous: ['Ambiguous', 'badge-orange'],
    manual_review: ['Manual Review (Pre-Entry)', 'badge-orange'],
    awaiting_market_data: ['Awaiting Data', 'badge-orange'],
    historical_data_missing: ['No Historical Data', 'badge-muted'],
    pending: [
      isManualNeeded ? 'Manual Needed' : isAutoScheduled ? 'Monitoring' : 'Pending',
      isManualNeeded ? 'badge-orange' : isAutoScheduled ? 'badge-blue' : 'badge-muted'
    ],
  };
  const [label, cls] = map[status] || [status || 'pending', 'badge-muted'];
  return `<span class="pill ${cls}">${esc(label)}</span>`;
}

function phaseBadge(phase) {
  const map = {
    idle_15m: ['Idle 15m', ''],
    fast_15m: ['15m Fast', ''],
    hourly_1h: ['1h Monitor', 'phase-hourly'],
    manual_required: ['Manual Needed', 'phase-hourly'],
    completed: ['Auto-Stopped', 'phase-done'],
    expired: ['Closed', 'phase-done'],
  };
  if (!map[phase]) return '';
  const [lbl, cls] = map[phase];
  return `<span class="phase-pill ${cls}">${esc(lbl)}</span>`;
}

function levelPnlStripHtml(r, basis = 'tp1') {
  const cur = r.pnl_currency || 'INR';
  const levels = Array.isArray(r.tp_levels) && r.tp_levels.length ? r.tp_levels.slice(0, 3) : [];
  const chips = levels.map((lv, idx) => {
    const lvlNum = lv.level ?? lv.index ?? (idx + 1);
    const lvlLabel = lv.label || `TP${lvlNum}`;
    const isBasis = (basis === `tp${lvlNum}`) || (basis === 'highest_tp' && lvlNum === r.max_tp_hit && lv.hit);
    const cls = `${lv.hit ? 'lvl-hit' : ''} ${isBasis ? 'lvl-basis' : ''}`.trim();
    return `<span class="lvl-chip ${cls}">${esc(lvlLabel)}${lv.hit ? ' ✓' : ''}: ${esc(fmtPnl(lv.money_pnl, cur))}</span>`;
  });
  if (r.stop_loss != null || Number(r.sl_pnl_amount || 0) !== 0) {
    const slHit = r.verification_status === 'stop_loss_hit';
    const slAfter = Boolean(r.closed_by_sl_after_tp);
    const slCls = slHit ? 'lvl-sl-hit' : slAfter ? 'lvl-sl-after' : 'lvl-sl-risk';
    const slLbl = slHit ? 'SL ✗' : slAfter ? 'SL* Closed' : 'SL Risk';
    chips.push(`<span class="lvl-chip ${slCls}">${slLbl}: ${esc(fmtPnl(r.sl_pnl_amount, cur))}</span>`);
  }
  return chips.length ? `<div class="level-pnl-strip">${chips.join('')}</div>` : '';
}

function pnlBadge(amount, currency, tradesCount) {
  const num = Number(amount || 0);
  if (!tradesCount && num === 0) return '';
  const cls = num > 0 ? 'pnl-pos' : num < 0 ? 'pnl-neg' : 'pnl-zero';
  const tradeTag = tradesCount > 1 ? `${tradesCount} trades • ` : '';
  return `<span class="pill ${cls}">${esc(tradeTag + fmtPnl(num, currency))}</span>`;
}

function buildLegsHtml(r) {
  const legs = Array.isArray(r.legs) ? r.legs : [];
  const avgLeg = r.average_leg || null;
  if (!legs.length && !avgLeg) return '';
  const fmtLegCard = (lg, labelText, isAvgMain = false) => {
    const entered = Boolean(lg.entered);
    const isManualRev = lg.outcome === 'manual_review';
    const isAnalysisOnly = Boolean(lg.analysis_only);
    const countsInPnl = entered && !isManualRev && !isAnalysisOnly;
    const showMoney = entered && !isManualRev;
    const mPnl = Number(lg.money_pnl || 0);
    const pnlCls = !countsInPnl ? 'muted' : mPnl > 0 ? 'green-txt' : mPnl < 0 ? 'red' : 'muted';
    const baseStatusLbl = !entered
      ? 'Not triggered'
      : isManualRev
        ? 'Manual Review (Pre-Entry TP/SL · 0 P&L)'
      : lg.outcome === 'target_hit'
        ? `TP${Math.max(...(lg.targets_hit || [1]))} Hit @ ${lg.exit_price}`
        : lg.outcome === 'stop_loss_hit'
          ? `SL Hit @ ${lg.exit_price}`
          : lg.outcome === 'breakeven_closed'
            ? `BE Closed @ ${lg.exit_price ?? lg.entry_price} (0 P&L)`
            : lg.outcome === 'missed_reentry'
              ? `Missed Re-entry while flat (0 P&L)`
              : lg.outcome === 'breakeven_waiting'
                ? 'Flat (Waiting Re-entry)'
          : lg.outcome === 'ambiguous'
            ? 'Ambiguous candle'
            : 'Open (Monitoring)';
    const showBeMeta = (r.execution_mode || sf.execution_mode || 'standard') !== 'standard';
    const beMeta = (showBeMeta && lg.breakeven_confidence_score != null)
      ? `<div class="leg-meta" style="margin-top:4px"><span style="color:${lg.breakeven_confidence_tier === 'HIGH' ? '#62d6a5' : lg.breakeven_confidence_tier === 'MEDIUM' ? '#60a5fa' : '#f59e0b'}">${lg.breakeven_cycles > 0 ? `BE&times;${esc(lg.breakeven_cycles)}` : 'BE Skipped (Strict)'} &bull; ${esc(lg.breakeven_confidence_tier || '')} (${esc(lg.breakeven_confidence_score)}/100) &bull; Dwell ${esc(lg.breakeven_dwell_bars || 0)}m, Buf ${esc(lg.breakeven_peak_buffer_pts || 0)}, Pullback ${esc(lg.breakeven_pullback_bars || 0)}m</span></div>`
      : '';
    const statusLbl = isAnalysisOnly ? `${baseStatusLbl} · Analysis Only (Post-TP)` : baseStatusLbl;
    return `
      <div class="leg-item ${countsInPnl ? 'leg-active' : 'leg-idle'}" ${isAvgMain ? 'style="border-color:rgba(245,158,11,0.55)"' : ''}>
        <div class="leg-head">
          <b ${isAvgMain ? 'style="color:#f59e0b"' : ''}>${esc(labelText)}: ${esc(lg.entry_price)}</b>
          <span class="${pnlCls}"><b>${showMoney ? esc(fmtPnl(mPnl, lg.currency || r.pnl_currency)) : '—'}</b></span>
        </div>
        <div class="leg-meta">
          <span>${esc(statusLbl)}</span>
          ${lg.position_label ? `<span>Size: ${esc(lg.position_label)}</span>` : ''}
        </div>${beMeta}
      </div>`;
  };
  const avgCard = avgLeg ? fmtLegCard(avgLeg, 'Average Entry (Analysis)', true) : '';
  const legCards = legs.map(lg => {
    const isRefLeg = Number(lg.leg) === 1 && r.reference_entry_price != null && Math.abs(Number(lg.entry_price) - Number(r.reference_entry_price)) < 1e-8;
    const legLabel = isRefLeg ? 'Entry 1 (Ref)' : `Entry ${lg.leg}`;
    return fmtLegCard(lg, legLabel, false);
  }).join('');
  return `
    <div class="legs-box">
      <div class="legs-title">Entry Breakdown — Entry 1, Entry 2 &amp; Average Entry (Analysis)</div>
      <div class="legs-grid">
        ${legCards}${avgCard}
      </div>
    </div>`;
}

function buildTimelineHtml(r) {
  const events = Array.isArray(r.events) ? r.events : [];
  const targets = Array.isArray(r.targets) ? r.targets : [];
  const tpEventsByNum = {};
  const entryEvents = [];
  let slEvent = null;
  let slAfterTpEvent = null;
  let ambEvent = null;
  const preEntryEvents = [];
  for (const ev of events) {
    if (ev.type === 'pre_entry_tp' || ev.type === 'pre_entry_sl') preEntryEvents.push(ev);
    if (ev.type === 'entry_hit') entryEvents.push(ev);
    if (ev.type === 'tp_hit') {
      const m = String(ev.label || '').match(/TP(\d+)/i);
      if (m && !tpEventsByNum[Number(m[1])]) tpEventsByNum[Number(m[1])] = ev;
    }
    if (ev.type === 'sl_hit' && !slEvent) slEvent = ev;
    if (ev.type === 'sl_after_tp' && !slAfterTpEvent) slAfterTpEvent = ev;
    if (ev.type === 'ambiguous' && !ambEvent) ambEvent = ev;
  }
  const allEntries = [r.entry_price, ...(r.additional_entries || [])].filter(v => v != null);
  const steps = [];
  if (r.reference_signal_time) {
    steps.push({
      state: 'done',
      title: 'Teaser Reference',
      price: r.reference_entry_price != null ? `Ref Entry @ ${r.reference_entry_price}` : 'Direction / Symbol alert',
      time: fmtDateTime(r.reference_signal_time)
    });
  }
  steps.push({
    state: 'done',
    title: r.reference_signal_time ? 'Full Setup Sent' : 'Signal Sent',
    price: allEntries.length ? `Entry @ ${allEntries.join(' / ')}` : '—',
    time: fmtDateTime(r.notification_time)
  });
  if (allEntries.length > 1) {
    allEntries.forEach((eVal, idx) => {
      const legNum = idx + 1;
      const hitEv = entryEvents.find(e => Number(e.leg) === legNum) || entryEvents[idx];
      const isRefLeg = legNum === 1 && r.reference_entry_price != null && Math.abs(Number(eVal) - Number(r.reference_entry_price)) < 1e-8;
      steps.push({ state: hitEv ? 'done' : 'wait', title: isRefLeg ? 'Entry 1 (Ref)' : `Entry ${legNum}`, price: `${eVal}`, time: hitEv ? fmtDateTime(hitEv.candle_time) : 'Not reached yet' });
    });
  } else {
    const entryEvent = entryEvents[0] || null;
    steps.push({ state: entryEvent ? 'done' : 'wait', title: 'Entry Hit', price: r.entry_price != null ? `${r.entry_price}` : 'Not parsed', time: entryEvent ? fmtDateTime(entryEvent.candle_time) : 'Not reached yet' });
  }
  if (targets.length) {
    targets.forEach((tVal, idx) => {
      const tpNum = idx + 1;
      const hit = tpEventsByNum[tpNum];
      steps.push({ state: hit ? 'win' : 'wait', title: `TP${tpNum}`, price: `${tVal}`, time: hit ? fmtDateTime(hit.candle_time) : 'Awaiting' });
    });
  } else {
    steps.push({ state: 'wait', title: 'Targets (TP)', price: 'None parsed', time: '—' });
  }
  if (slAfterTpEvent) {
    steps.push({ state: 'warn', title: 'SL Closed After TP (Profitable)', price: `${slAfterTpEvent.price ?? r.stop_loss ?? ''}`, time: fmtDateTime(slAfterTpEvent.candle_time) });
  } else {
    steps.push({ state: slEvent ? 'loss' : 'wait', title: 'Stop Loss (SL)', price: r.stop_loss != null ? `${r.stop_loss}` : 'None parsed', time: slEvent ? fmtDateTime(slEvent.candle_time) : 'Not hit' });
  }
  if (ambEvent) steps.push({ state: 'warn', title: 'Ambiguous Candle', price: 'TP & SL in same 1m bar', time: fmtDateTime(ambEvent.candle_time) });
  preEntryEvents.forEach(ev => {
    steps.push({ state: 'warn', title: `${ev.label || 'Pre-Entry Touch'} (Before Entry)`, price: ev.price != null ? `${ev.price}` : '—', time: fmtDateTime(ev.candle_time) });
  });
  events.filter(ev => ['breakeven_armed', 'breakeven_exit', 'reentry_hit', 'breakeven_closed', 'breakeven_rejected'].includes(ev.type)).forEach(ev => {
    const st = ev.type === 'breakeven_rejected' ? 'warn' : (ev.type === 'reentry_hit' ? 'done' : 'win');
    steps.push({ state: st, title: ev.label || ev.type, price: ev.price != null ? `${ev.price}` : '—', time: fmtDateTime(ev.candle_time) });
  });
  return `<div class="timeline-track">${steps.map(st => `
    <div class="tl-step tl-${st.state}">
      <div class="tl-dot"></div>
      <div class="tl-body">
        <div class="tl-head"><b>${esc(st.title)}</b><span class="tl-price">${esc(st.price)}</span></div>
        <div class="tl-time">${esc(st.time)}</div>
      </div>
    </div>`).join('')}</div>`;
}

function computeChartSignature(chartData, signalObj = null) {
  if (!chartData) return 'empty';
  const candles = chartData.candles || [];
  const first = candles[0];
  const last = candles[candles.length - 1];
  const mid = candles[candles.length >> 1];
  const cSig = candles.length
    ? `${candles.length}|${first.candle_timestamp}:${first.open},${first.high},${first.low},${first.close}|${mid?.candle_timestamp}:${mid?.close}|${last.candle_timestamp}:${last.open},${last.high},${last.low},${last.close}`
    : `0|${chartData.detail || ''}`;
  const evSig = (chartData.events || [])
    .map(e => `${e.type || ''}:${e.candle_time || ''}:${e.price ?? ''}:${e.label || ''}:${e.leg ?? ''}`)
    .join(';');
  const lvlSig = `${chartData.entry_price ?? ''}|${(chartData.additional_entries || []).join(',')}|${chartData.stop_loss ?? ''}|${(chartData.targets || []).join(',')}|${chartData.direction || ''}|${chartData.notification_time || ''}|${chartData.reference_signal_time || ''}|${chartData.reference_entry_price ?? ''}`;
  const metaSig = `${chartData.provider || ''}|${chartData.trading_symbol || ''}|${chartData.resolved_symbol || ''}|${chartData.expired_notice || ''}`;
  const hdrSig = signalObj
    ? `${signalObj.symbol || ''}|${signalObj.direction || ''}|${signalObj.verification_status || ''}|${signalObj.max_tp_hit || 0}|${signalObj.closed_by_sl_after_tp ? 1 : 0}|${signalObj.is_manual_needed ? 1 : 0}|${signalObj.is_auto_scheduled ? 1 : 0}|${signalObj.trades_count || 0}`
    : '';
  return `${metaSig}#${lvlSig}#${cSig}#${evSig}#${hdrSig}`;
}

function buildFsHeaderInnerHtml(chartData, signalObj) {
  if (!signalObj) return '';
  return `
    <div class="chart-fs-top">
      <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
        <strong style="font-size:16px;color:#fff">${esc(signalObj.symbol || chartData.trading_symbol || chartData.resolved_symbol)}</strong>
        ${signalObj.direction ? `<span class="dir-pill ${signalObj.direction === 'BUY' ? 'dir-buy' : 'dir-sell'}">${esc(signalObj.direction)}</span>` : ''}
        ${statusBadge(signalObj.verification_status, signalObj.is_manual_needed, signalObj.is_auto_scheduled, signalObj.closed_by_sl_after_tp, signalObj.max_tp_hit, signalObj.monitoring_phase)}
      </div>
      <span class="muted" style="font-size:11px">Scroll to zoom &bull; Drag to pan &bull; Double-click to reset &bull; Esc to exit</span>
    </div>
    ${buildSignalLadderHtml(signalObj, true)}`;
}

class CandlestickChartController {
  constructor(signalId, container, hoverOut) {
    this.signalId = signalId;
    this.container = container;
    this.hoverOut = hoverOut;
    this.placeholder = document.createComment(`chart-placeholder-${signalId}`);
    this.chartData = null;
    this.signalObj = null;
    this.candles = [];
    this.candleTimesMs = [];
    this.markers = [];
    this.markersByIdx = new Map();
    this.lastSignature = null;
    this.lastFsHeaderSig = null;
    this.hasInitializedViewport = false;
    this.mounted = false;
    this.destroyed = false;

    this.viewStart = 0;
    this.visibleCount = 1;
    this.minVisible = 1;
    this.maxVisible = 1;
    this.activeIdx = -1;
    this.includeAllLevelsInScale = false;
    this.mouseDown = false;
    this.dragStartX = 0;
    this.dragStartView = 0;
    this.rafId = 0;
    this.resizeObserver = null;

    // Stable bound listener references so destroy() cleans up with zero leaks
    this._onWindowMouseMove = e => {
      if (!this.mouseDown || this.destroyed || !this.canvas) return;
      this.includeAllLevelsInScale = false;
      this.viewStart = this.dragStartView - ((e.clientX - this.dragStartX) / Math.max(this.canvas.clientWidth - 82, 40)) * this.visibleCount;
      this.clampViewport();
      this.scheduleDraw();
    };
    this._onWindowMouseUp = () => { this.mouseDown = false; };
    this._onWindowResize = () => { if (!this.destroyed && this.mounted) this.scheduleDraw(); };
  }

  _ensureShell() {
    if (this.mounted) return;
    this.container.innerHTML = `
      <div class="chart-fs-header" style="display:none"></div>
      <div class="chart-toolbar">
        <div class="chart-btn-group">
          <button type="button" class="ch-btn" data-act="zoom-in">+</button>
          <button type="button" class="ch-btn" data-act="zoom-out">&minus;</button>
          <button type="button" class="ch-btn" data-act="focus">Focus Trade</button>
          <button type="button" class="ch-btn" data-act="fit">Fit All</button>
        </div>
        <div class="chart-toolbar-right">
          <span class="chart-inline-status"></span>
          <button type="button" class="ch-btn" data-act="fullscreen">&#x26F6; Full Screen</button>
        </div>
      </div>
      <div class="chart-fs-readout" style="display:none;font-size:11px;color:#9fb0cf;padding:2px 4px;"></div>
      <div class="chart-empty" style="display:none"></div>
      <div class="chart-canvas-holder" style="flex:1;min-height:0;width:100%;">
        <canvas class="ohlc-canvas"></canvas>
        <div class="chart-hud"></div>
      </div>`;

    this.toolbar = this.container.querySelector('.chart-toolbar');
    this.fsHeader = this.container.querySelector('.chart-fs-header');
    this.fsReadout = this.container.querySelector('.chart-fs-readout');
    this.fsBtn = this.container.querySelector('[data-act="fullscreen"]');
    this.inlineStatus = this.container.querySelector('.chart-inline-status');
    this.emptyBox = this.container.querySelector('.chart-empty');
    this.holder = this.container.querySelector('.chart-canvas-holder');
    this.hud = this.container.querySelector('.chart-hud');
    this.canvas = this.container.querySelector('canvas');
    this.ctx = this.canvas.getContext('2d');

    this.container._exitFullscreen = () => this.toggleFullscreen(true);
    this.container.querySelectorAll('.ch-btn').forEach(btn => {
      btn.onclick = e => {
        e.stopPropagation();
        if (!this.candles.length && btn.dataset.act !== 'fullscreen') return;
        const act = btn.dataset.act;
        if (act === 'zoom-in') this.zoomBy(0.65);
        else if (act === 'zoom-out') this.zoomBy(1.5);
        else if (act === 'focus') { this.focusTradeRange(); this.scheduleDraw(); }
        else if (act === 'fit') { this.fitAllRange(); this.scheduleDraw(); }
        else if (act === 'fullscreen') this.toggleFullscreen(false);
      };
    });

    this.canvas.addEventListener('mousedown', e => {
      this.mouseDown = true;
      this.dragStartX = e.clientX;
      this.dragStartView = this.viewStart;
    });
    this.canvas.addEventListener('mousemove', e => {
      if (this.mouseDown || !this.candles.length) return;
      const nextIdx = this.clientXToCandleIdx(e.clientX);
      if (nextIdx !== this.activeIdx) {
        this.activeIdx = nextIdx;
        this.scheduleDraw();
      }
    });
    this.canvas.addEventListener('mouseleave', () => {
      if (!this.mouseDown && this.activeIdx !== -1) {
        this.activeIdx = -1;
        this.scheduleDraw();
      }
    });
    this.canvas.addEventListener('dblclick', () => {
      if (!this.candles.length) return;
      this.activeIdx = -1;
      this.fitAllRange();
      this.scheduleDraw();
    });
    this.canvas.addEventListener('wheel', e => {
      if (!this.candles.length) return;
      e.preventDefault();
      const rect = this.canvas.getBoundingClientRect();
      const plotW = Math.max(rect.width - 82, 40);
      const ratio = Math.max(0, Math.min(1, (e.clientX - rect.left - 10) / plotW));
      this.zoomBy(e.deltaY > 0 ? 1.25 : 0.8, ratio);
    }, { passive: false });

    window.addEventListener('mousemove', this._onWindowMouseMove);
    window.addEventListener('mouseup', this._onWindowMouseUp);
    window.addEventListener('resize', this._onWindowResize);

    if (typeof ResizeObserver !== 'undefined') {
      this.resizeObserver = new ResizeObserver(() => {
        if (!this.destroyed && this.mounted && this.candles.length) this.scheduleDraw();
      });
      this.resizeObserver.observe(this.holder);
    }

    this.mounted = true;
  }

  setLoading(isLoading, label = 'Updating...') {
    if (this.destroyed) return;
    if (!this.mounted) {
      if (isLoading) {
        this.container.innerHTML = '<p class="muted" style="padding:12px">Loading OHLC candles &amp; markers...</p>';
      }
      return;
    }
    if (this.inlineStatus) {
      this.inlineStatus.textContent = label;
      this.inlineStatus.classList.toggle('visible', Boolean(isLoading));
    }
  }

  setError(message) {
    if (this.destroyed) return;
    if (!this.mounted || !this.candles.length) {
      this.mounted = false;
      this.lastSignature = null;
      this.container.innerHTML = `<p class="red" style="padding:12px">Chart error: ${esc(message)}</p>`;
    } else if (this.inlineStatus) {
      this.inlineStatus.textContent = `Refresh failed: ${message}`;
      this.inlineStatus.classList.add('visible');
      setTimeout(() => { if (!this.destroyed && this.inlineStatus) this.inlineStatus.classList.remove('visible'); }, 4500);
    }
  }

  _nearestIdx(iso) {
    if (!iso || !this.candleTimesMs.length) return -1;
    const targetMs = new Date(iso).getTime();
    if (isNaN(targetMs)) return -1;
    let best = 0, bestDiff = Infinity;
    for (let i = 0; i < this.candleTimesMs.length; i++) {
      const diff = Math.abs(this.candleTimesMs[i] - targetMs);
      if (diff < bestDiff) { bestDiff = diff; best = i; }
    }
    return best;
  }

  _rebuildDerivedSeries() {
    this.candleTimesMs = this.candles.map(c => (typeof c._tsMs === 'number' ? c._tsMs : new Date(c.candle_timestamp).getTime()));
    this.markers = [];
    this.markersByIdx = new Map();
    const addMarker = (idx, label, color, price, detailText) => {
      if (idx < 0 || idx >= this.candles.length) return;
      const item = { idx, label, color, price, detailText };
      this.markers.push(item);
      if (!this.markersByIdx.has(idx)) this.markersByIdx.set(idx, []);
      this.markersByIdx.get(idx).push(item);
    };
    this.refIdx = this.chartData.reference_signal_time ? this._nearestIdx(this.chartData.reference_signal_time) : -1;
    this.sigIdx = this._nearestIdx(this.chartData.notification_time);
    const hasRef = Boolean(this.chartData.reference_signal_time && this.refIdx >= 0);
    if (hasRef) {
      const refPrice = this.chartData.reference_entry_price != null ? Number(this.chartData.reference_entry_price) : this.candles[this.refIdx].close;
      const refDesc = this.chartData.reference_entry_price != null
        ? `Teaser Ref @ ${this.chartData.reference_entry_price} (${fmtDateTime(this.chartData.reference_signal_time)})`
        : `Teaser Ref Sent (${fmtDateTime(this.chartData.reference_signal_time)})`;
      addMarker(this.refIdx, 'REF', '#f59e0b', refPrice, refDesc);
    }
    if (this.sigIdx >= 0) {
      addMarker(
        this.sigIdx,
        hasRef ? 'FULL' : 'SIG',
        hasRef ? '#60a5fa' : '#94a3bd',
        this.candles[this.sigIdx].close,
        `${hasRef ? 'Full Setup Sent' : 'Signal Sent'} (${fmtDateTime(this.chartData.notification_time)})`
      );
    }
    for (const ev of (this.chartData.events || [])) {
      const idx = this._nearestIdx(ev.candle_time);
      if (idx < 0) continue;
      const isTp = ev.type === 'tp_hit';
      const isSlAfterTp = ev.type === 'sl_after_tp';
      const isSl = ev.type === 'sl_hit' || ev.type === 'ambiguous';
      const isNearMiss = ev.type === 'near_entry' || ev.type === 'missed_tp_hit' || ev.type === 'missed_sl_hit' || ev.type === 'pre_entry_tp' || ev.type === 'pre_entry_sl';
      const shortLbl = ev.type === 'entry_hit'
        ? (ev.leg ? `E${ev.leg}` : 'ENTRY')
        : ev.type === 'near_entry'
          ? 'NEAR'
          : ev.type === 'missed_tp_hit'
            ? '~TP'
            : ev.type === 'missed_sl_hit'
              ? '~SL'
              : ev.type === 'pre_entry_tp'
                ? 'PRE-TP'
                : ev.type === 'pre_entry_sl'
                  ? 'PRE-SL'
              : isTp
                ? String(ev.label || 'TP').split(' ')[0]
                : isSlAfterTp
                  ? 'SL*'
                  : ev.type === 'breakeven_armed'
                    ? 'BE+'
                    : ev.type === 'breakeven_exit'
                      ? 'BE0'
                      : ev.type === 'reentry_hit'
                        ? 'RE2'
                        : ev.type === 'breakeven_closed'
                          ? 'BEx'
                          : ev.type === 'breakeven_rejected'
                            ? '!BE'
                  : isSl
                    ? 'SL'
                    : ev.label;
      const col = (isTp || ev.type === 'breakeven_exit' || ev.type === 'breakeven_closed') ? '#62d6a5' : (isSlAfterTp || isNearMiss || ev.type === 'breakeven_rejected') ? '#f59e0b' : isSl ? '#ff7285' : '#60a5fa';
      addMarker(idx, shortLbl, col, ev.price ?? this.candles[idx].close, `${ev.label} @ ${ev.price ?? ''} (${fmtDateTime(ev.candle_time)})`);
    }
  }

  updateData(chartData, signalObj = null, { preserveViewport = true } = {}) {
    if (this.destroyed || !chartData) return false;
    const nextSig = computeChartSignature(chartData, signalObj);
    if (this.mounted && nextSig === this.lastSignature) {
      this.setLoading(false);
      return false; // Memoized strict NO-OP: identical candles, markers, levels, and header
    }

    const oldCandles = this.candles;
    const oldLen = oldCandles.length;
    const prevHoverTs = (this.activeIdx >= 0 && this.activeIdx < oldLen) ? oldCandles[this.activeIdx].candle_timestamp : null;
    const prevFirstTs = oldLen > 0 ? oldCandles[0].candle_timestamp : null;
    const wasAtRightEdge = oldLen > 0 && (this.viewStart + this.visibleCount >= oldLen - 1.5);
    const wasFitAll = oldLen > 0 && (this.visibleCount >= oldLen - 0.5);

    this._ensureShell();
    this.chartData = chartData;
    this.signalObj = signalObj;
    this.candles = chartData.candles || [];
    this.lastSignature = nextSig;
    this.setLoading(false);

    // Update fullscreen header only if its content changed
    const fsHeaderSig = signalObj
      ? `${signalObj.symbol}|${signalObj.direction}|${signalObj.verification_status}|${signalObj.max_tp_hit}|${signalObj.closed_by_sl_after_tp}|${signalObj.is_manual_needed}|${signalObj.is_auto_scheduled}|${signalObj.stop_loss}|${signalObj.entry_price}|${(signalObj.targets || []).join(',')}`
      : 'none';
    if (fsHeaderSig !== this.lastFsHeaderSig) {
      this.lastFsHeaderSig = fsHeaderSig;
      if (signalObj) {
        this.fsHeader.innerHTML = buildFsHeaderInnerHtml(chartData, signalObj);
        this.fsHeader.style.display = '';
      } else {
        this.fsHeader.innerHTML = '';
        this.fsHeader.style.display = 'none';
      }
    }

    if (!this.candles.length) {
      const label = chartData.trading_symbol ? `${chartData.trading_symbol} (token ${chartData.resolved_symbol})` : (chartData.resolved_symbol || chartData.symbol || '');
      const noticeTxt = chartData.expired_notice || chartData.detail || '';
      const noticeColor = chartData.expired_notice ? '#f87171' : '#ffbb66';
      const reasonHtml = noticeTxt ? `<div style="margin-top:6px;color:${noticeColor}">${esc(noticeTxt)}</div>` : '';
      this.emptyBox.innerHTML = `No cached 1m candles yet for <b>${esc(label)}</b> (${esc(chartData.provider)}).${reasonHtml}`;
      this.emptyBox.style.display = 'block';
      this.holder.style.display = 'none';
      if (this.hoverOut) this.hoverOut.textContent = chartData.expired_notice ? chartData.expired_notice : `No cached 1m candles yet (${chartData.provider || ''})`;
      return true;
    }

    this.emptyBox.style.display = 'none';
    this.holder.style.display = '';
    let expBanner = this.container.querySelector('.expired-chart-banner');
    if (chartData.expired_notice) {
      if (!expBanner) {
        expBanner = document.createElement('div');
        expBanner.className = 'expired-chart-banner';
        this.container.insertBefore(expBanner, this.holder);
      }
      expBanner.textContent = chartData.expired_notice;
    } else if (expBanner) {
      expBanner.remove();
    }

    this._rebuildDerivedSeries();
    this.minVisible = Math.min(8, this.candles.length);
    this.maxVisible = Math.max(this.candles.length, this.minVisible);

    if (!this.hasInitializedViewport || !preserveViewport || oldLen === 0) {
      if (this.candles.length > 45) this.focusTradeRange(); else this.fitAllRange();
      this.hasInitializedViewport = true;
    } else {
      // Shift viewStart if older bars were prepended on the left
      let prepended = 0;
      if (prevFirstTs) {
        const idxOfOldFirst = this.candles.findIndex(c => c.candle_timestamp === prevFirstTs);
        if (idxOfOldFirst > 0) prepended = idxOfOldFirst;
      }
      const addedTotal = this.candles.length - oldLen;
      const addedRight = Math.max(0, addedTotal - prepended);

      if (wasFitAll) {
        this.viewStart = 0;
        this.visibleCount = this.candles.length;
      } else {
        this.viewStart += prepended;
        if (wasAtRightEdge && addedRight > 0) {
          this.viewStart += addedRight;
        }
      }
      this.clampViewport();

      // Keep hover crosshair pinned to the exact same candle timestamp
      if (prevHoverTs) {
        const newHoverIdx = this.candles.findIndex(c => c.candle_timestamp === prevHoverTs);
        this.activeIdx = newHoverIdx;
      } else if (this.activeIdx >= this.candles.length) {
        this.activeIdx = -1;
      }
    }

    this.scheduleDraw();
    return true;
  }

  clampViewport() {
    this.visibleCount = Math.max(this.minVisible, Math.min(this.maxVisible, this.visibleCount));
    this.viewStart = Math.max(0, Math.min(Math.max(0, this.candles.length - this.visibleCount), this.viewStart));
  }

  focusTradeRange() {
    const ks = this.markers.map(m => m.idx);
    if (ks.length) {
      const firstEv = Math.min(...ks), lastEv = Math.max(...ks), span = Math.max(lastEv - firstEv + 1, 16), padBars = Math.max(5, Math.round(span * 0.25));
      this.viewStart = Math.max(0, firstEv - padBars);
      this.visibleCount = Math.min(this.candles.length, span + padBars * 2);
    } else {
      this.viewStart = 0;
      this.visibleCount = Math.min(this.candles.length, 60);
    }
    this.includeAllLevelsInScale = true;
    this.clampViewport();
  }

  fitAllRange() {
    this.viewStart = 0;
    this.visibleCount = this.candles.length;
    this.includeAllLevelsInScale = true;
    this.clampViewport();
  }

  zoomBy(factor, anchorRatio = 0.5) {
    this.includeAllLevelsInScale = false;
    const anchor = this.viewStart + anchorRatio * this.visibleCount;
    this.visibleCount = Math.max(this.minVisible, Math.min(this.maxVisible, this.visibleCount * factor));
    this.viewStart = anchor - anchorRatio * this.visibleCount;
    this.clampViewport();
    this.scheduleDraw();
  }

  clientXToCandleIdx(clientX) {
    const rect = this.canvas.getBoundingClientRect();
    const plotW = Math.max(rect.width - 82, 40);
    return Math.max(0, Math.min(this.candles.length - 1, Math.floor(this.viewStart + ((clientX - rect.left - 10) / plotW) * this.visibleCount)));
  }

  toggleFullscreen(forceExit = false) {
    if (!this.mounted) return;
    const enable = forceExit ? false : !this.container.classList.contains('chart-fullscreen');
    if (enable) {
      if (this.container.parentNode !== document.body && this.container.parentNode) {
        this.container.parentNode.insertBefore(this.placeholder, this.container);
        document.body.appendChild(this.container);
      }
      this.container.classList.add('chart-fullscreen');
      this.fsReadout.style.display = 'block';
      this.fsBtn.innerHTML = '&#x2715; Exit Full';
    } else if (this.container.classList.contains('chart-fullscreen')) {
      this.container.classList.remove('chart-fullscreen');
      this.fsReadout.style.display = 'none';
      this.fsBtn.innerHTML = '&#x26F6; Full Screen';
      if (this.placeholder.parentNode) {
        this.placeholder.parentNode.insertBefore(this.container, this.placeholder);
        this.placeholder.parentNode.removeChild(this.placeholder);
      }
    }
    this.scheduleDraw();
  }

  getDimensions() {
    if (this.container.classList.contains('chart-fullscreen')) {
      const topChrome = (this.fsHeader?.offsetHeight || 0) + (this.toolbar?.offsetHeight || 36) + (this.fsReadout?.offsetHeight || 20) + 34;
      return { width: Math.max(this.holder.clientWidth || window.innerWidth - 24, 260), height: Math.max(this.holder.clientHeight || (window.innerHeight - topChrome), 260) };
    }
    return { width: Math.max(this.holder.clientWidth || this.container.clientWidth || 320, 260), height: 280 };
  }

  updateHud(startIdx, endIdx) {
    if (!this.hud) return;
    if (this.activeIdx < startIdx || this.activeIdx > endIdx || this.activeIdx < 0 || this.activeIdx >= this.candles.length) {
      this.hud.style.display = 'none';
      return;
    }
    const c = this.candles[this.activeIdx];
    const isBull = c.close >= c.open;
    const isLeftHalf = (this.activeIdx - this.viewStart) < (this.visibleCount * 0.5);
    this.hud.classList.toggle('hud-right', isLeftHalf);
    let deltaHtml = '';
    const entryRef = Number(this.chartData.entry_price);
    if (this.chartData.entry_price != null && !isNaN(entryRef) && entryRef > 0) {
      const isSell = String(this.chartData.direction || '').toUpperCase() === 'SELL';
      const diff = isSell ? (entryRef - c.close) : (c.close - entryRef);
      const pct = (diff / entryRef) * 100;
      const sign = diff >= 0 ? '+' : '';
      deltaHtml = `<div class="chart-hud-delta ${diff >= 0 ? 'green-txt' : 'red'}">${sign}${pct.toFixed(2)}% vs Entry</div>`;
    }
    const evList = this.markersByIdx.get(this.activeIdx) || [];
    const evHtml = evList.length ? `<div class="chart-hud-note">&#x2605; ${esc(evList.map(e => e.detailText).join(' • '))}</div>` : '';
    this.hud.innerHTML = `
      <div class="chart-hud-head">
        <span>${esc(fmtShortTime(c.candle_timestamp))}</span>
        <span class="${isBull ? 'green-txt' : 'red'}">${isBull ? 'BULL' : 'BEAR'}</span>
      </div>
      <div class="chart-hud-ohlc">O:${esc(fmtCompactPrice(c.open))} H:${esc(fmtCompactPrice(c.high))}</div>
      <div class="chart-hud-ohlc">L:${esc(fmtCompactPrice(c.low))} <b class="${isBull ? 'green-txt' : 'red'}">C:${esc(fmtCompactPrice(c.close))}</b></div>
      ${deltaHtml}${evHtml}`;
    this.hud.style.display = 'block';
  }

  scheduleDraw() {
    if (this.destroyed || this.rafId) return;
    this.rafId = requestAnimationFrame(() => {
      this.rafId = 0;
      this.draw();
    });
  }

  draw() {
    if (this.destroyed || !this.mounted || !this.candles.length || !document.body.contains(this.container)) return;
    const { width, height } = this.getDimensions();
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    if (this.canvas.width !== Math.round(width * dpr) || this.canvas.height !== Math.round(height * dpr)) {
      this.canvas.width = Math.round(width * dpr);
      this.canvas.height = Math.round(height * dpr);
      this.canvas.style.width = width + 'px';
      this.canvas.style.height = height + 'px';
    }
    const ctx = this.ctx;
    const candles = this.candles;
    const chartData = this.chartData;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    const pad = { top: 22, right: 72, bottom: 26, left: 10 };
    const plotW = Math.max(width - pad.left - pad.right, 40), plotH = Math.max(height - pad.top - pad.bottom, 40);
    const startIdx = Math.max(0, Math.floor(this.viewStart)), endIdx = Math.min(candles.length - 1, Math.ceil(this.viewStart + this.visibleCount));
    let cMin = Infinity, cMax = -Infinity;
    for (let i = startIdx; i <= endIdx; i++) {
      if (candles[i].low < cMin) cMin = candles[i].low;
      if (candles[i].high > cMax) cMax = candles[i].high;
    }
    if (!isFinite(cMin) || !isFinite(cMax)) { cMin = 0; cMax = 1; }
    let minP = cMin, maxP = cMax;
    const cSpan = Math.max(cMax - cMin, Math.abs(cMax) * 0.002 || 1);
    const allLevels = [chartData.entry_price, ...(chartData.additional_entries || []), chartData.stop_loss, ...(chartData.targets || [])]
      .filter(v => v != null && !isNaN(Number(v))).map(Number);
    for (const lvl of allLevels) {
      if (this.includeAllLevelsInScale || (lvl >= cMin - cSpan * 0.6 && lvl <= cMax + cSpan * 0.6)) {
        if (lvl < minP) minP = lvl;
        if (lvl > maxP) maxP = lvl;
      }
    }
    if (minP === maxP) { minP -= 1; maxP += 1; }
    const margin = (maxP - minP) * 0.09; minP -= margin; maxP += margin;
    const yOf = p => pad.top + ((maxP - p) / (maxP - minP)) * plotH;
    const stepX = plotW / Math.max(this.visibleCount, 1), xOf = idx => pad.left + (idx - this.viewStart + 0.5) * stepX;
    const bodyW = Math.max(2, Math.min(14, stepX * 0.68));
    ctx.fillStyle = '#090f1d'; ctx.fillRect(0, 0, width, height);
    ctx.font = '10px ui-monospace, monospace'; ctx.textAlign = 'left';
    for (let g = 0; g <= 4; g++) {
      const p = minP + ((maxP - minP) * g) / 4, y = yOf(p);
      ctx.strokeStyle = '#1b2742'; ctx.lineWidth = 1; ctx.beginPath(); ctx.moveTo(pad.left, y); ctx.lineTo(width - pad.right, y); ctx.stroke();
      ctx.fillStyle = '#7f91b0'; ctx.fillText(fmtCompactPrice(p), width - pad.right + 5, y + 3);
    }
    ctx.save(); ctx.beginPath(); ctx.rect(pad.left, pad.top - 14, plotW, plotH + 14); ctx.clip();
    // Dual vertical dashed time guides for REF (teaser) & FULL (follow-up)
    if (chartData.reference_signal_time && this.refIdx >= 0) {
      const drawTimeGuide = (idx, label, color) => {
        if (idx < startIdx || idx > endIdx) return;
        const gx = xOf(idx);
        ctx.save();
        ctx.setLineDash([4, 4]);
        ctx.strokeStyle = color;
        ctx.lineWidth = 1.2;
        ctx.beginPath();
        ctx.moveTo(gx, pad.top);
        ctx.lineTo(gx, height - pad.bottom);
        ctx.stroke();
        ctx.restore();
        ctx.fillStyle = color;
        ctx.font = 'bold 9px ui-monospace, monospace';
        const tw = ctx.measureText(label).width + 8;
        const tx = Math.max(pad.left, Math.min(width - pad.right - tw, gx - tw / 2));
        ctx.fillRect(tx, pad.top - 13, tw, 12);
        ctx.fillStyle = '#090f1d';
        ctx.fillText(label, tx + 4, pad.top - 4);
        ctx.font = '10px ui-monospace, monospace';
      };
      drawTimeGuide(this.refIdx, 'REF', '#f59e0b');
      drawTimeGuide(this.sigIdx, 'FULL', '#60a5fa');
    }
    const drawLevel = (price, label, color) => {
      if (price == null || isNaN(Number(price))) return;
      const num = Number(price); if (num < minP || num > maxP) return;
      const y = yOf(num);
      ctx.save(); ctx.setLineDash([4, 4]); ctx.strokeStyle = color; ctx.lineWidth = 1; ctx.beginPath(); ctx.moveTo(pad.left, y); ctx.lineTo(width - pad.right, y); ctx.stroke(); ctx.restore();
      ctx.fillStyle = color; ctx.font = 'bold 10px ui-monospace, monospace'; ctx.fillText(`${label}: ${fmtCompactPrice(num)}`, pad.left + 4, Math.max(12, y - 3)); ctx.font = '10px ui-monospace, monospace';
    };
    const e1IsRef = chartData.reference_entry_price != null && chartData.entry_price != null &&
      Math.abs(Number(chartData.entry_price) - Number(chartData.reference_entry_price)) < 1e-8;
    drawLevel(chartData.entry_price, e1IsRef ? 'E1 (Ref)' : 'E1', e1IsRef ? '#f59e0b' : '#60a5fa');
    (chartData.additional_entries || []).forEach((eVal, i) => drawLevel(eVal, `E${i + 2}`, '#60a5fa'));
    if ((chartData.additional_entries || []).length > 0 && chartData.average_entry_price != null) {
      drawLevel(chartData.average_entry_price, 'AVG', '#f59e0b');
    }
    drawLevel(chartData.stop_loss, 'SL', '#ff7285');
    (chartData.targets || []).forEach((tVal, i) => drawLevel(tVal, `TP${i + 1}`, '#62d6a5'));
    for (let i = startIdx; i <= endIdx; i++) {
      const c = candles[i], cx = xOf(i), col = c.close >= c.open ? '#34d399' : '#f87171';
      ctx.strokeStyle = col; ctx.fillStyle = col; ctx.lineWidth = 1.2;
      ctx.beginPath(); ctx.moveTo(cx, yOf(c.high)); ctx.lineTo(cx, yOf(c.low)); ctx.stroke();
      const topY = yOf(Math.max(c.open, c.close)), botY = yOf(Math.min(c.open, c.close));
      ctx.fillRect(cx - bodyW / 2, topY, bodyW, Math.max(1.5, botY - topY));
    }
    this.markers.forEach((m, mOrder) => {
      if (m.idx < startIdx - 1 || m.idx > endIdx + 1) return;
      const cx = xOf(m.idx), cy = yOf(m.price);
      ctx.fillStyle = m.color; ctx.beginPath(); ctx.arc(cx, cy, 4.5, 0, Math.PI * 2); ctx.fill();
      ctx.strokeStyle = '#090f1d'; ctx.lineWidth = 1.5; ctx.stroke();
      ctx.font = 'bold 9px system-ui, sans-serif';
      const tagW = ctx.measureText(m.label).width + 8;
      const tagX = Math.max(pad.left + 2, Math.min(width - pad.right - tagW - 2, cx - tagW / 2));
      const tagY = Math.max(15, Math.min(height - pad.bottom - 6, cy - 10 - (mOrder % 2) * 14));
      ctx.fillStyle = m.color; ctx.fillRect(tagX, tagY - 10, tagW, 13);
      ctx.fillStyle = '#06131f'; ctx.fillText(m.label, tagX + 4, tagY);
    });
    if (this.activeIdx >= startIdx && this.activeIdx <= endIdx) {
      const c = candles[this.activeIdx], cx = xOf(this.activeIdx), cy = yOf(c.close);
      ctx.save(); ctx.setLineDash([3, 3]); ctx.strokeStyle = 'rgba(231,237,249,0.75)'; ctx.lineWidth = 1;
      ctx.beginPath(); ctx.moveTo(cx, pad.top); ctx.lineTo(cx, height - pad.bottom); ctx.moveTo(pad.left, cy); ctx.lineTo(width - pad.right, cy); ctx.stroke(); ctx.restore();
      ctx.fillStyle = '#60a5fa'; ctx.beginPath(); ctx.arc(cx, cy, 3.5, 0, Math.PI * 2); ctx.fill();
    }
    ctx.restore();
    if (this.activeIdx >= startIdx && this.activeIdx <= endIdx) {
      const c = candles[this.activeIdx], cx = xOf(this.activeIdx), cy = yOf(c.close);
      const pTxt = fmtCompactPrice(c.close);
      ctx.fillStyle = '#60a5fa';
      const pillY = Math.max(pad.top, Math.min(height - pad.bottom - 16, cy - 8));
      ctx.fillRect(width - pad.right + 2, pillY, pad.right - 4, 16);
      ctx.fillStyle = '#061324'; ctx.font = 'bold 10px ui-monospace, monospace';
      ctx.fillText(pTxt, width - pad.right + 5, pillY + 11);

      const tTxt = fmtShortTime(c.candle_timestamp);
      const tW = ctx.measureText(tTxt).width + 10;
      const tX = Math.max(pad.left, Math.min(width - pad.right - tW, cx - tW / 2));
      ctx.fillStyle = '#e7edf9';
      ctx.fillRect(tX, height - pad.bottom + 4, tW, 16);
      ctx.fillStyle = '#061324';
      ctx.fillText(tTxt, tX + 5, height - pad.bottom + 15);
    } else {
      ctx.fillStyle = '#7f91b0'; ctx.font = '10px ui-monospace, monospace';
      ctx.fillText(fmtShortTime(candles[startIdx].candle_timestamp), pad.left, height - 8);
      const endLbl = fmtShortTime(candles[endIdx].candle_timestamp);
      ctx.fillText(endLbl, Math.max(pad.left, width - pad.right - ctx.measureText(endLbl).width), height - 8);
    }
    this.updateHud(startIdx, endIdx);
    const statusText = (this.activeIdx >= 0 && this.activeIdx < candles.length)
      ? (() => {
          const c = candles[this.activeIdx], evList = this.markersByIdx.get(this.activeIdx) || [];
          const evNote = evList.length ? `  |  ★ ${evList.map(e => e.detailText).join(' • ')}` : '';
          return `${fmtDateTime(c.candle_timestamp)}  |  O: ${c.open}  H: ${c.high}  L: ${c.low}  C: ${c.close}${evNote}`;
        })()
      : `Showing bars ${startIdx + 1}–${endIdx + 1} of ${candles.length} (${chartData.provider} • ${chartData.trading_symbol || chartData.resolved_symbol})`;
    if (this.hoverOut && this.hoverOut.textContent !== statusText) this.hoverOut.textContent = statusText;
    if (this.fsReadout && this.fsReadout.textContent !== statusText) this.fsReadout.textContent = statusText;
  }

  destroy() {
    if (this.destroyed) return;
    if (this.container?.classList.contains('chart-fullscreen')) {
      this.toggleFullscreen(true);
    }
    this.destroyed = true;
    if (this.rafId) { cancelAnimationFrame(this.rafId); this.rafId = 0; }
    window.removeEventListener('mousemove', this._onWindowMouseMove);
    window.removeEventListener('mouseup', this._onWindowMouseUp);
    window.removeEventListener('resize', this._onWindowResize);
    if (this.resizeObserver) { this.resizeObserver.disconnect(); this.resizeObserver = null; }
    if (this.container) this.container._exitFullscreen = null;
    if (chartInstances.get(this.signalId) === this) {
      chartInstances.delete(this.signalId);
    }
  }
}

function destroyChartInstance(signalId) {
  const inst = chartInstances.get(signalId);
  if (inst) inst.destroy();
}

function getOrCreateChartInstance(signalId, wrap, info) {
  const existing = chartInstances.get(signalId);
  if (existing && !existing.destroyed && existing.container === wrap) {
    existing.hoverOut = info;
    return existing;
  }
  if (existing) existing.destroy();
  const inst = new CandlestickChartController(signalId, wrap, info);
  chartInstances.set(signalId, inst);
  return inst;
}

function renderCandlestickChart(container, chartData, hoverOut, signalObj = null, options = {}) {
  const id = signalObj?.id ?? Number(container?.id?.replace('chart-wrap-', '') || 0);
  const ctrl = getOrCreateChartInstance(id, container, hoverOut);
  ctrl.updateData(chartData, signalObj, options);
  return ctrl;
}

const signalExpiriesCache = new Map();
const TWELVE_DATA_COMEX_SYMBOLS = new Set([
  'XAUUSD', 'XAGUSD', 'XCUUSD', 'XNGUSD', 'EURUSD', 'GBPUSD', 'USDJPY',
  'AUDUSD', 'USDCAD', 'USDCHF', 'NZDUSD',
  'USOIL', 'WTI', 'WTIUSD', 'XTIUSD', 'UKOIL', 'BRENT', 'XBRUSD',
  'NAS100', 'US100', 'USTEC', 'NASDAQ100', 'NDX',
  'US30', 'DJ30', 'DOW30', 'DJI', 'SPX500', 'US500', 'GER40', 'UK100'
]);

function isIndianContractSignal(r) {
  if (!r || !r.symbol) return false;
  const cleanSym = String(r.symbol).toUpperCase().replace(/[^A-Z0-9]/g, '');
  if (TWELVE_DATA_COMEX_SYMBOLS.has(cleanSym)) return false;
  const cat = String(r.category || '').trim().toLowerCase().replace(/_/g, ' ');
  if (['crypto', 'cryptocurrency', 'forex', 'fx'].includes(cat)) return false;
  return true;
}

const OIL_FEED_SYMBOLS = new Set([
  'USOIL', 'UKOIL', 'WTI', 'WTIUSD', 'XTIUSD', 'BRENT', 'BRENTUSD', 'XBRUSD', 'USO', 'CL'
]);
const OIL_FEED_OPTIONS = [
  { id: '', label: 'Default (Auto USOIL)' },
  { id: 'OIL_CL=F', label: 'WTI Crude Futures (CL=F • NYMEX)' },
  { id: 'OIL_BZ=F', label: 'Brent Crude Futures (BZ=F • ICE)' },
  { id: 'OIL_WTI_USD', label: 'WTI Spot (WTI/USD • Twelve Data)' },
  { id: 'OIL_XBR_USD', label: 'Brent Spot (XBR/USD • Twelve Data)' },
  { id: 'OIL_USO', label: 'US Oil ETF (USO • Twelve Data)' },
  { id: 'OIL_CL', label: 'Twelve Data CL' },
];
let defaultOilFeed = '';

function isOilFeedSignal(r) {
  if (!r || !r.symbol) return false;
  const cleanSym = String(r.symbol).toUpperCase().replace(/[^A-Z0-9]/g, '');
  if (OIL_FEED_SYMBOLS.has(cleanSym)) return true;
  const cat = String(r.category || '').trim().toLowerCase().replace(/_/g, ' ');
  return (cat === 'forex' || cat === 'fx') &&
    (cleanSym.includes('OIL') || cleanSym.includes('WTI') || cleanSym.includes('BRENT'));
}

function currentOilFeedId(r) {
  const raw = String(r?.resolved_contract_symbol || '').trim().toUpperCase();
  const hit = OIL_FEED_OPTIONS.find(o => o.id && o.id.toUpperCase() === raw);
  return hit ? hit.id : '';
}

function buildOilFeedOptionsHtml(selectedId) {
  return OIL_FEED_OPTIONS.map(o => {
    const defTag = o.id === defaultOilFeed ? ' ★ Default' : '';
    return `<option value="${esc(o.id)}" ${selectedId === o.id ? 'selected' : ''}>${esc(o.label + defTag)}</option>`;
  }).join('');
}

function syncOilFeedDefaultButton(card, id, selectedId) {
  const btn = card?.querySelector(`[data-oil-feed-default="${id}"]`);
  if (!btn) return;
  const isDef = selectedId === defaultOilFeed;
  btn.textContent = isDef ? 'Default ✓' : 'Set Default';
  btn.disabled = isDef;
  btn.title = isDef
    ? 'This crude oil feed is the default for future oil signals'
    : 'Save this crude oil feed as default for all future oil signals';
}

function syncAllOpenOilFeedPickers() {
  document.querySelectorAll('[data-oil-feed-select]').forEach(sel => {
    const id = Number(sel.dataset.oilFeedSelect);
    const curVal = String(sel.value || '');
    sel.innerHTML = buildOilFeedOptionsHtml(curVal);
    sel.value = curVal;
    const card = sel.closest('.signal-card') || sel.closest('.inbox-preview-body') || sel.parentElement;
    syncOilFeedDefaultButton(card, id, curVal);
  });
}

function renderSignalExpiryPicker(signalId, payload, rootEl = null, prefix = '') {
  const scope = rootEl || document;
  const row = scope.querySelector(`#${prefix}expiry-picker-${signalId}`) || document.querySelector(`#${prefix}expiry-picker-${signalId}`);
  const sel = scope.querySelector(`#${prefix}expiry-select-${signalId}`) || document.querySelector(`#${prefix}expiry-select-${signalId}`);
  const statusEl = scope.querySelector(`#${prefix}expiry-status-${signalId}`) || document.querySelector(`#${prefix}expiry-status-${signalId}`);
  if (!row || !sel) return;
  if (!payload || !payload.eligible) {
    row.style.display = 'none';
    return;
  }
  row.style.display = 'flex';
  const expiries = Array.isArray(payload.expiries) ? payload.expiries : [];
  if (!expiries.length) {
    const curLabel = [payload.current_expiry, payload.current_contract].filter(Boolean).join(' • ');
    sel.innerHTML = curLabel
      ? `<option value="">${esc(curLabel)} (refresh Instrument Master for other expiries)</option>`
      : '<option value="">No contracts in master (refresh Instrument Master)</option>';
    sel.disabled = true;
    if (statusEl) statusEl.textContent = '';
    return;
  }
  sel.innerHTML = expiries.map(opt => {
    const val = `${opt.expiry_date}|${opt.contract_symbol || ''}|${opt.provider || ''}`;
    const provTag = opt.provider === 'fyers' ? 'FYERS' : 'ANGEL';
    const warnTag = opt.is_expired_at_signal ? ' [Before Signal]' : '';
    const text = `${opt.label} • ${opt.trading_symbol || opt.contract_symbol} (${provTag})${warnTag}`;
    return `<option value="${esc(val)}" ${opt.is_selected ? 'selected' : ''}>${esc(text)}</option>`;
  }).join('');
  sel.disabled = false;
  if (statusEl) statusEl.textContent = `${expiries.length} expiry${expiries.length > 1 ? ' options' : ''}`;
}

async function loadSignalExpiries(signalId, force = false, rootEl = null, prefix = '') {
  const scope = rootEl || document;
  const row = scope.querySelector(`#${prefix}expiry-picker-${signalId}`) || document.querySelector(`#${prefix}expiry-picker-${signalId}`);
  if (!row) return;
  if (!force && signalExpiriesCache.has(signalId)) {
    renderSignalExpiryPicker(signalId, signalExpiriesCache.get(signalId), rootEl, prefix);
  }
  try {
    const data = await api(`/api/v1/signals/${signalId}/expiries`);
    signalExpiriesCache.set(signalId, data);
    renderSignalExpiryPicker(signalId, data, rootEl, prefix);
  } catch (err) {
    const statusEl = scope.querySelector(`#${prefix}expiry-status-${signalId}`) || document.querySelector(`#${prefix}expiry-status-${signalId}`);
    if (statusEl) statusEl.textContent = 'Expiry load error';
  }
}

function normalizeChartData(chart) {
  if (!chart || typeof chart !== 'object') return chart;
  if (!Array.isArray(chart.candles) && Array.isArray(chart.candles_compact)) {
    const arr = chart.candles_compact;
    const expanded = new Array(arr.length);
    for (let i = 0; i < arr.length; i++) {
      const row = arr[i];
      const rawTs = row[0];
      const isNum = typeof rawTs === 'number';
      const tsMs = isNum ? rawTs : new Date(rawTs).getTime();
      const iso = isNum ? new Date(tsMs).toISOString().replace('.000Z', 'Z') : String(rawTs || '');
      expanded[i] = {
        candle_timestamp: iso,
        _tsMs: tsMs,
        open: row[1],
        high: row[2],
        low: row[3],
        close: row[4],
        volume: row[5] ?? 0
      };
    }
    chart.candles = expanded;
  }
  return chart;
}

function buildSignalQueryParams(extra = {}) {
  const qp = new URLSearchParams();
  Object.entries(sf).forEach(([k, v]) => {
    if (v !== '' && v != null) qp.set(k, String(v));
  });
  Object.entries(extra).forEach(([k, v]) => {
    if (v !== '' && v != null) qp.set(k, String(v));
  });
  return qp;
}

async function refreshSignalsSummaryInBackground() {
  try {
    signalsPageCache.clear();
    const qp = buildSignalQueryParams();
    const searchTrim = signalSearchQuery.trim();
    if (searchTrim) qp.set('search', searchTrim);
    const summary = await api('/api/v1/signals/summary?' + qp.toString());
    if (summary && typeof summary === 'object') {
      lastSignalsSummary = summary;
      renderSignalsPnlSummary(summary);
    }
  } catch (_) {}
}

async function loadCardChart(signalId, forceRefreshOrOpts = false) {
  const opts = typeof forceRefreshOrOpts === 'boolean'
    ? { forceRefresh: forceRefreshOrOpts, silent: false, preserveViewport: true }
    : { forceRefresh: false, silent: false, preserveViewport: true, ...forceRefreshOrOpts };

  const prefix = opts.idPrefix || '';
  const instKey = opts.instanceKey !== undefined ? opts.instanceKey : signalId;
  const scope = opts.rootCardEl || document;
  const wrap = opts.containerEl || scope.querySelector(`#${prefix}chart-wrap-${signalId}`) || document.querySelector(`#${prefix}chart-wrap-${signalId}`);
  const info = opts.hoverEl || scope.querySelector(`#${prefix}chart-hover-${signalId}`) || document.querySelector(`#${prefix}chart-hover-${signalId}`);
  if (!wrap) return;

  const isStillOpen = () => (typeof opts.isOpenCheck === 'function' ? opts.isOpenCheck() : expandedSignals.has(signalId));
  const ctrl = getOrCreateChartInstance(instKey, wrap, info);
  const sigObj = opts.signalObj || signalFullCache.get(signalId) || lastSignalsData.find(x => x.id === signalId) || null;
  if (isIndianContractSignal(sigObj)) {
    loadSignalExpiries(signalId, opts.forceRefresh, opts.rootCardEl || null, prefix);
  }

  // Immediately render cached chart on first mount so expanding feels instant
  if (!ctrl.mounted && chartCache.has(signalId)) {
    ctrl.updateData(chartCache.get(signalId), sigObj, { preserveViewport: true });
  }

  // Coalesce duplicate in-flight fetches for the same signal (unless forceRefresh)
  if (chartInFlight.has(signalId) && !opts.forceRefresh) {
    const shared = await chartInFlight.get(signalId);
    if (!ctrl.destroyed && isStillOpen() && shared?.data) {
      ctrl.updateData(shared.data, shared.freshSigObj || sigObj, { preserveViewport: opts.preserveViewport !== false });
      ctrl.setLoading(false);
    }
    return shared;
  }

  if (!opts.silent || !ctrl.mounted) {
    ctrl.setLoading(true, opts.forceRefresh ? 'Fetching...' : 'Updating...');
  }

  const task = (async () => {
    try {
      let data;
      let freshSigObj = sigObj;
      if (opts.forceRefresh) {
        const qp = new URLSearchParams();
        if (sf.pnl_basis) qp.set('pnl_basis', sf.pnl_basis);
        if (sf.entry_mode) qp.set('entry_mode', sf.entry_mode);
        if (sf.execution_mode) qp.set('execution_mode', sf.execution_mode);
        qp.set('compact', '1');
        const res = await api(`/api/v1/signals/${signalId}/verify-and-chart?${qp.toString()}`, { method: 'POST' });
        data = normalizeChartData(res?.chart);
        if (res?.signal && res.signal.id) {
          freshSigObj = res.signal;
          signalFullCache.set(signalId, freshSigObj);
          const idx = lastSignalsData.findIndex(x => x.id === signalId);
          if (idx >= 0) lastSignalsData[idx] = freshSigObj;
          const cardEl = document.querySelector(`.signal-card[data-card-id="${signalId}"]`);
          if (cardEl) {
            patchSignalCardInPlace(cardEl, freshSigObj);
            cardSignatures.set(signalId, computeCardSignature(freshSigObj, sf.pnl_basis));
            cardChartSignatures.set(signalId, computeCardChartSignature(freshSigObj));
          }
          if (typeof opts.onSignalUpdated === 'function') {
            opts.onSignalUpdated(freshSigObj);
          }
        }
      } else {
        data = normalizeChartData(await api(`/api/v1/signals/${signalId}/chart?compact=1`));
        freshSigObj = signalFullCache.get(signalId) || lastSignalsData.find(x => x.id === signalId) || sigObj;
      }
      if (data) chartCache.set(signalId, data);
      if (ctrl.destroyed || !isStillOpen()) return { data, freshSigObj };
      ctrl.updateData(data, freshSigObj, { preserveViewport: opts.preserveViewport !== false });
      return { data, freshSigObj };
    } catch (e) {
      if (!ctrl.destroyed) ctrl.setError(e.message);
      return null;
    } finally {
      if (!ctrl.destroyed) ctrl.setLoading(false);
      chartInFlight.delete(signalId);
    }
  })();

  chartInFlight.set(signalId, task);
  return task;
}

function computeCardChartSignature(r) {
  const evSig = (r.events || []).map(e => `${e.type}:${e.candle_time}:${e.price}:${e.label}`).join(';');
  return [
    r.id, r.updated_at || '', r.symbol || '', r.direction || '', r.entry_mode || '',
    r.entry_price ?? '', r.average_entry_price ?? '', (r.additional_entries || []).join(','), r.stop_loss ?? '', (r.targets || []).join(','),
    r.option_type || '', r.strike_price ?? '', r.expiry_date || '', r.resolved_contract_symbol || '',
    r.verification_status || '', r.max_tp_hit || 0, r.closed_by_sl_after_tp ? 1 : 0,
    r.notification_time || '', evSig
  ].join('|');
}

function computeCardSignature(r, pnlBasis) {
  const avgLeg = r.average_leg || {};
  const legsSig = (r.legs || []).map(l => `${l.leg}:${l.outcome}:${l.money_pnl}:${(l.targets_hit || []).join(',')}:${l.breakeven_cycles || 0}:${l.breakeven_confidence_score ?? ''}`).join(';');
  const avgSig = `${avgLeg.entry_price ?? ''}:${avgLeg.outcome || ''}:${avgLeg.money_pnl ?? ''}:${(avgLeg.targets_hit || []).join(',')}:${avgLeg.breakeven_cycles || 0}`;
  const evSig = (r.events || []).map(e => `${e.type}:${e.candle_time}:${e.price}:${e.label}`).join(';');
  const tpSig = (r.tp_levels || []).map(t => `${t.index}:${t.hit ? 1 : 0}:${t.money_pnl}`).join(';');
  return [
    r.id, r.updated_at || '', r.symbol || '', r.direction || '', r.entry_mode || '',
    r.entry_price ?? '', r.average_entry_price ?? '', (r.additional_entries || []).join(','), r.stop_loss ?? '', (r.targets || []).join(','),
    r.option_type || '', r.strike_price ?? '', r.expiry_date || '',
    r.parsing_status || '', r.parsing_explanation || '', r.verification_status || '',
    r.final_result || '', r.basis_pnl_amount ?? '', r.pnl_amount ?? '', r.entry1_pnl_amount ?? '', r.entry2_pnl_amount ?? '', r.avg_entry_pnl_amount ?? '', r.pnl_currency || '',
    r.entry_mode_filter || 'combined', r.execution_mode || sf.execution_mode || 'standard',
    r.breakeven_cycles || 0, r.breakeven_confidence_score ?? '', r.breakeven_confidence_tier || '',
    r.trades_count || 0, r.max_tp_hit || 0, r.all_targets_hit ? 1 : 0, r.closed_by_sl_after_tp ? 1 : 0,
    r.monitoring_phase || '', r.age_minutes ?? '', r.is_manual_needed ? 1 : 0, r.is_auto_scheduled ? 1 : 0,
    r.is_historical ? 1 : 0, r.next_scheduled_at || '', r.status_reason || '',
    r.channel || '', r.category || '', r.notification_time || '', r.reference_signal_time || '', r.reference_entry_price ?? '',
    r.closest_entry_price ?? '', r.closest_entry_gap ?? '', r.closest_entry_pct ?? '', r.missed_tp_level ?? '', r.message || '',
    pnlBasis || 'tp1', avgSig, legsSig, evSig, tpSig
  ].join('|');
}

function formatScaleLabel(factor) {
  if (factor == null || !isFinite(factor) || factor <= 0) return '';
  const exp = Math.round(Math.log10(factor));
  if (exp < 0) return `÷${Math.pow(10, -exp).toLocaleString('en-US')}`;
  if (exp > 0) return `×${Math.pow(10, exp).toLocaleString('en-US')}`;
  return '×1';
}

function formatRawLevelsSummary(raw) {
  if (!raw || typeof raw !== 'object') return '';
  const entries = [raw.entry_price, ...(Array.isArray(raw.additional_entries) ? raw.additional_entries : [])].filter(v => v != null);
  const tps = Array.isArray(raw.targets) ? raw.targets : [];
  const parts = [];
  if (entries.length) parts.push(`E: ${entries.join(', ')}`);
  if (raw.stop_loss != null) parts.push(`SL: ${raw.stop_loss}`);
  if (tps.length) parts.push(`TP: ${tps.join(' / ')}`);
  return parts.join(' | ');
}

function buildCardHeaderInnerHtml(r, isExpanded, isChecked) {
  const dirClass = r.direction === 'BUY' ? 'dir-buy' : r.direction === 'SELL' ? 'dir-sell' : 'dir-none';
  const isMarketNow = r.entry_mode === 'market_now';
  const isEdited = isEditedSignal(r);
  const needsReview = r.parsing_status === 'needs_review' || r.manual_review_status === 'required' || r.verification_status === 'manual_review';
  const optionMeta = (r.strike_price || r.option_type) ? ` ${r.strike_price || ''} ${r.option_type || ''}` : '';
  const showNearLine = ['entry_not_hit', 'missed_entry_tp', 'missed_entry_sl'].includes(r.verification_status) && r.closest_entry_price != null;
  const nearPct = r.closest_entry_pct != null
    ? ` (${Number(r.closest_entry_pct).toFixed(2)}%)`
    : (r.entry_price && r.closest_entry_gap != null ? ` (${((Number(r.closest_entry_gap) / Number(r.entry_price)) * 100).toFixed(2)}%)` : '');
  const nearHtml = showNearLine
    ? `<div class="near-entry-line">Closest Candle: ${esc(fmtCompactPrice(r.closest_entry_price))} (&Delta;${esc(fmtCompactPrice(r.closest_entry_gap))} pts${esc(nearPct)} from Entry ${esc(fmtCompactPrice(r.entry_price))}) &bull; 0 P&amp;L</div>`
    : '';
  const dteCls = r.is_expired_contract ? 'dte-expired' : (r.is_expiry_day || (r.dte_days != null && r.dte_days <= 1) ? 'dte-expiry-day' : 'dte-active');
  const dteBadgeHtml = r.dte_label ? `<span class="dte-pill ${dteCls}" title="Resolved expiry: ${esc(r.resolved_expiry_date || r.expiry_date || '')}">${esc(r.dte_label)}</span>` : '';
  return `
      <label class="card-check" onclick="event.stopPropagation()">
        <input class="signal-select" data-id="${r.id}" type="checkbox" ${isChecked ? 'checked' : ''}>
      </label>
      <div class="card-main-info">
        <div class="card-top-row">
          <span class="card-id">#${r.id}</span>
          <strong class="card-symbol">${esc(r.symbol || 'UNPARSED')}${esc(optionMeta)}</strong>
          ${r.direction ? `<span class="dir-pill ${dirClass}">${esc(r.direction)}</span>` : ''}
          ${dteBadgeHtml}
          ${isMarketNow ? '<span class="micro-badge micro-mkt">MKT</span>' : ''}
          ${r.reference_signal_time ? '<span class="micro-badge micro-edited">REF</span>' : ''}
          ${r.price_scale_factor != null ? `<span class="micro-badge micro-mkt" title="Auto decimal scaled vs market candles">SCALED ${esc(formatScaleLabel(r.price_scale_factor))}</span>` : ''}
          ${isEdited ? '<span class="micro-badge micro-edited">EDITED</span>' : ''}
          <span class="cat-pill">${esc(r.category || '')}</span>
          <span class="card-channel">${esc(r.channel || '')}</span>
          <span class="card-time-meta">${esc(fmtShortTime(r.notification_time))} &bull; ${esc(r.age_minutes)}m ago</span>
        </div>
        ${buildSignalLadderHtml(r)}
        ${levelPnlStripHtml(r, sf.pnl_basis)}
        ${nearHtml}
      </div>
      <div class="card-right-badges">
        ${(() => {
          const mode = r.entry_mode_filter || 'combined';
          const modeTrades = mode === 'combined'
            ? r.trades_count
            : (mode === 'avg'
              ? (r.average_leg?.entered ? 1 : 0)
              : ((r.legs || []).find(l => Number(l.leg) === (mode === 'entry1' ? 1 : 2))?.entered ? 1 : 0));
          return pnlBadge(r.basis_pnl_amount ?? r.pnl_amount, r.pnl_currency, modeTrades);
        })()}
        ${phaseBadge(r.monitoring_phase)}
        ${(r.execution_mode || sf.execution_mode || 'standard') !== 'standard' && r.breakeven_cycles > 0 ? `<span class="pill ${r.breakeven_confidence_tier === 'HIGH' ? 'badge-green' : r.breakeven_confidence_tier === 'MEDIUM' ? 'badge-blue' : 'badge-orange'}">BE&times;${esc(r.breakeven_cycles)}${r.breakeven_confidence_score != null ? ` ${esc(r.breakeven_confidence_tier || '')} ${esc(r.breakeven_confidence_score)}` : ''}</span>` : ''}
        ${needsReview ? `<button type="button" class="quick-fix-chip" data-quick-fix="${r.id}">Quick Fix &#x270E;</button>` : ''}
        ${statusBadge(r.verification_status, r.is_manual_needed, r.is_auto_scheduled, r.closed_by_sl_after_tp, r.max_tp_hit, r.monitoring_phase, r.parsing_status, r)}
        <span class="chevron">${isExpanded ? '▲' : '▼'}</span>
      </div>`;
}

function buildCardStatusHtml(r) {
  const refStrip = r.reference_signal_time
    ? `<div class="muted" style="margin-top:4px;color:#f59e0b"><b>REF → FULL:</b> Teaser ${esc(fmtShortTime(r.reference_signal_time))}${r.reference_entry_price != null ? ` @ ${esc(r.reference_entry_price)}` : ''} &rarr; Full ${esc(fmtShortTime(r.notification_time))}</div>`
    : '';
  const nearStrip = r.closest_entry_price != null
    ? `<div style="margin-top:4px;color:#ffbb66"><b>Near Entry (No Fill):</b> Closest candle ${esc(fmtCompactPrice(r.closest_entry_price))}${r.closest_entry_gap != null ? ` (&Delta;${esc(fmtCompactPrice(r.closest_entry_gap))} pts${r.entry_price ? ` / ${((Number(r.closest_entry_gap) / Number(r.entry_price)) * 100).toFixed(2)}%` : ''} from Entry ${esc(fmtCompactPrice(r.entry_price))})` : ''}${r.closest_entry_time ? ` at ${esc(fmtShortTime(r.closest_entry_time))}` : ''} &bull; Not counted in P&amp;L</div>`
    : '';
  const isWarn = r.is_manual_needed || r.parsing_status === 'waiting_setup' || r.verification_status === 'missed_entry_tp' || r.verification_status === 'missed_entry_sl' || r.verification_status === 'manual_review';
  return `
      <div class="status-banner ${isWarn ? 'banner-warn' : 'banner-info'}">
        <b>Status &amp; Schedule:</b> ${esc(r.status_reason)}
        ${refStrip}${nearStrip}
        ${r.next_scheduled_at ? `<div class="muted" style="margin-top:4px">Next automatic candle fetch: <b>${esc(fmtDateTime(r.next_scheduled_at))}</b></div>` : ''}
      </div>`;
}

function buildCardParsedHtml(r) {
  const isMarketNow = r.entry_mode === 'market_now';
  const targetsText = Array.isArray(r.targets) && r.targets.length ? r.targets.join(' / ') : '—';
  return `
          <h4>Parsed Data</h4>
          <div class="kv-grid">
            <div><span>Symbol</span><b>${esc(r.symbol || '—')}</b></div>
            <div><span>Direction</span><b>${esc(r.direction || '—')}</b></div>
            <div><span>Entry 1</span><b>${esc(r.entry_price ?? (isMarketNow ? 'Market Now' : '—'))}</b></div>
            <div><span>Extra Entries</span><b>${esc((r.additional_entries || []).join(', ') || '—')}</b></div>
            <div><span>Average Entry</span><b>${esc(r.average_entry_price ?? r.entry_price ?? '—')}</b></div>
            <div><span>Stop Loss</span><b>${esc(r.stop_loss ?? '—')}</b></div>
            <div><span>Targets</span><b>${esc(targetsText)}</b></div>
            <div><span>Realized P&amp;L</span><b>${r.trades_count ? esc(fmtPnl(r.pnl_amount, r.pnl_currency)) : '—'}</b></div>
            <div><span>Option &amp; DTE</span><b>${esc([r.option_type, r.strike_price, r.resolved_expiry_date || r.expiry_date, r.dte_label].filter(Boolean).join(' • ') || '—')}</b></div>
            <div><span>Lot Size</span><b>${r.lot_size != null ? esc(`${r.lot_size} (${fmtLotSourceLabel(r.lot_size_source)})`) : '—'}</b></div>
          </div>
          ${r.price_scale_factor != null && r.raw_levels ? `<p style="font-size:11px;margin:8px 0 0;color:#60a5fa"><b>Decimal Scaled (${esc(formatScaleLabel(r.price_scale_factor))}):</b> Raw (${esc(formatRawLevelsSummary(r.raw_levels))})</p>` : ''}
          <p class="muted" style="font-size:11px;margin:8px 0 0">${esc(r.parsing_explanation || '')}</p>`;
}

function buildCardRawHtml(r) {
  return `
          <h4>Original Raw Notification</h4>
          <p class="muted" style="font-size:11px;margin:0 0 6px"><b>Sent:</b> ${esc(fmtDateTime(r.notification_time))} &bull; <b>Channel:</b> ${esc(r.channel)}</p>
          <pre class="raw-msg-box">${esc(r.message)}</pre>`;
}

function buildCardBodyHtml(r, opts = {}) {
  const prefix = opts.prefix || '';
  const chartPlaceholder = opts.chartPlaceholder || null;
  const chartPanelInner = chartPlaceholder
    ? `<div class="inbox-preview-empty-chart">${chartPlaceholder}</div>`
    : `<div id="${prefix}chart-hover-${r.id}" class="muted" style="font-size:11px;margin-bottom:6px">Expand to load 1m OHLC chart...</div>
       <div id="${prefix}chart-wrap-${r.id}" class="chart-box"></div>`;
  return `
      <div class="card-status-slot">${buildCardStatusHtml(r)}</div>
      <div class="card-legs-slot">${buildLegsHtml(r)}</div>
      <div class="dropdown-grid">
        <div class="dd-panel"><h4>Trade Execution Timeline</h4><div class="card-timeline-slot">${r.is_lean && !(r.events && r.events.length) ? '<p class="muted">Loading trade timeline...</p>' : buildTimelineHtml(r)}</div></div>
        <div class="dd-panel">
          <div class="toolbar" style="margin-bottom:6px">
            <h4 style="margin:0">Candle Chart &amp; Trade Markers</h4>
            <div style="display:flex;gap:6px;flex-wrap:wrap">
              <button type="button" class="chart-refresh-btn" data-review-card="${r.id}">Quick Fix / Edit</button>
              <button type="button" class="chart-refresh-btn" data-chart-id="${r.id}">Fetch &amp; Refresh Chart</button>
              <button type="button" class="chart-refresh-btn btn-danger" data-delete-id="${r.id}">Delete</button>
            </div>
          </div>
          <div id="${prefix}expiry-picker-${r.id}" class="expiry-picker-row" style="display:${isIndianContractSignal(r) ? 'flex' : 'none'}">
            <label class="expiry-picker-label" for="${prefix}expiry-select-${r.id}">Contract Expiry</label>
            <select id="${prefix}expiry-select-${r.id}" class="expiry-select" data-expiry-select="${r.id}" disabled>
              <option value="">Loading expiries...</option>
            </select>
            <button type="button" class="chart-refresh-btn" data-expiry-reload="${r.id}" title="Reload available expiries from master">&#x21bb;</button>
            <span id="${prefix}expiry-status-${r.id}" class="expiry-picker-status"></span>
          </div>
          <div id="${prefix}oil-feed-picker-${r.id}" class="expiry-picker-row" style="display:${isOilFeedSignal(r) ? 'flex' : 'none'}">
            <label class="expiry-picker-label" for="${prefix}oil-feed-select-${r.id}">Crude Oil Feed</label>
            <select id="${prefix}oil-feed-select-${r.id}" class="expiry-select" data-oil-feed-select="${r.id}">
              ${buildOilFeedOptionsHtml(currentOilFeedId(r))}
            </select>
            <button type="button" class="chart-refresh-btn" data-oil-feed-default="${r.id}" ${currentOilFeedId(r) === defaultOilFeed ? 'disabled' : ''} title="${currentOilFeedId(r) === defaultOilFeed ? 'This crude oil feed is the default for future oil signals' : 'Save this crude oil feed as default for all future oil signals'}">${currentOilFeedId(r) === defaultOilFeed ? 'Default ✓' : 'Set Default'}</button>
            <span id="${prefix}oil-feed-status-${r.id}" class="expiry-picker-status"></span>
          </div>
          ${chartPanelInner}
        </div>
      </div>
      <div class="dropdown-grid" style="margin-top:12px">
        <div class="dd-panel card-parsed-slot">${buildCardParsedHtml(r)}</div>
        <div class="dd-panel card-raw-slot">${buildCardRawHtml(r)}</div>
      </div>`;
}

function mergeHydratedFields(r) {
  if (!r || !r.is_lean) return r;
  const cached = signalFullCache.get(r.id);
  if (cached && cached.updated_at === r.updated_at) {
    return { ...r, events: cached.events || [], raw_levels: cached.raw_levels ?? null, is_lean: false };
  }
  return r;
}

async function hydrateLeanSignal(signalId, card) {
  const cur = lastSignalsData.find(x => x.id === signalId);
  if (!cur || !cur.is_lean) return;
  const cached = signalFullCache.get(signalId);
  if (cached && cached.updated_at === cur.updated_at) {
    const merged = mergeHydratedFields(cur);
    const idx = lastSignalsData.findIndex(x => x.id === signalId);
    if (idx >= 0) lastSignalsData[idx] = merged;
    if (card) patchSignalCardInPlace(card, merged);
    return;
  }
  try {
    const qp = new URLSearchParams();
    if (sf.pnl_basis) qp.set('pnl_basis', sf.pnl_basis);
    if (sf.entry_mode) qp.set('entry_mode', sf.entry_mode);
    if (sf.execution_mode) qp.set('execution_mode', sf.execution_mode);
    const full = await api(`/api/v1/signals/${signalId}?${qp.toString()}`);
    if (!full || !full.id) return;
    signalFullCache.set(signalId, full);
    const idx = lastSignalsData.findIndex(x => x.id === signalId);
    if (idx >= 0) lastSignalsData[idx] = full;
    if (card && expandedSignals.has(signalId)) {
      patchSignalCardInPlace(card, full);
      cardSignatures.set(signalId, computeCardSignature(full, sf.pnl_basis));
    }
  } catch (_) {
    const tlSlot = card?.querySelector('.card-timeline-slot');
    if (tlSlot && tlSlot.textContent.includes('Loading trade timeline')) {
      tlSlot.innerHTML = buildTimelineHtml(cur);
    }
  }
}

function createSignalCardElement(rawSig) {
  const r = mergeHydratedFields(rawSig);
  const isExpanded = expandedSignals.has(r.id);
  const isChecked = selectedSignals.has(r.id);
  const needsReview = r.parsing_status === 'needs_review' || r.manual_review_status === 'required' || r.verification_status === 'manual_review';
  const card = document.createElement('div');
  card.className = `signal-card ${isExpanded ? 'open' : ''} ${needsReview ? 'card-needs-review' : ''}`;
  card.dataset.cardId = String(r.id);
  card.innerHTML = `
    <div class="signal-card-header" data-toggle-id="${r.id}">
      ${buildCardHeaderInnerHtml(r, isExpanded, isChecked)}
    </div>
    <div class="signal-card-body" data-hydrated="${isExpanded ? '1' : '0'}" style="display:${isExpanded ? 'block' : 'none'}">
      ${isExpanded ? buildCardBodyHtml(r) : ''}
    </div>`;

  bindSignalCardEvents(card, r.id);
  if (isExpanded) {
    bindCardBodyEvents(card, r.id);
    if (r.is_lean) hydrateLeanSignal(r.id, card);
  }
  return card;
}

function ensureCardBodyRendered(card, r) {
  const body = card.querySelector('.signal-card-body');
  if (!body || body.dataset.hydrated === '1') return;
  const sig = mergeHydratedFields(r || lastSignalsData.find(x => x.id === Number(card.dataset.cardId)));
  if (!sig) return;
  body.innerHTML = buildCardBodyHtml(sig);
  body.dataset.hydrated = '1';
  bindCardBodyEvents(card, sig.id);
}

function bindCardHeaderEvents(headerEl, id) {
  const chk = headerEl.querySelector('.signal-select');
  if (chk) {
    chk.onchange = () => {
      if (chk.checked) selectedSignals.add(id); else selectedSignals.delete(id);
      updateBatchBar();
    };
  }
  const qf = headerEl.querySelector('[data-quick-fix]');
  if (qf) {
    qf.onclick = e => { e.stopPropagation(); reviewParse(id, null); };
  }
}

function bindSignalCardEvents(card, id) {
  const hdr = card.querySelector('.signal-card-header');
  if (hdr) {
    bindCardHeaderEvents(hdr, id);
    hdr.onclick = () => {
      const body = card.querySelector('.signal-card-body');
      const chev = card.querySelector('.chevron');
      if (expandedSignals.has(id)) {
        expandedSignals.delete(id);
        card.classList.remove('open');
        body.style.display = 'none';
        if (chev) chev.textContent = '▼';
        destroyChartInstance(id);
      } else {
        const sigObj = lastSignalsData.find(x => x.id === id) || null;
        ensureCardBodyRendered(card, sigObj);
        expandedSignals.add(id);
        card.classList.add('open');
        body.style.display = 'block';
        if (chev) chev.textContent = '▲';
        if (sigObj?.is_lean) hydrateLeanSignal(id, card);
        loadCardChart(id, { forceRefresh: false, silent: false, preserveViewport: true });
      }
    };
  }
}

function bindCardBodyEvents(card, id, opts = {}) {
  const prefix = opts.prefix || '';
  const instKey = opts.instanceKey !== undefined ? opts.instanceKey : id;
  const chartOptsBase = opts.chartOpts || { idPrefix: prefix, instanceKey: instKey, rootCardEl: card };
  const revBtn = card.querySelector('[data-review-card]');
  if (revBtn) revBtn.onclick = e => { e.stopPropagation(); reviewParse(id, null); };

  const refreshBtn = card.querySelector('.chart-refresh-btn[data-chart-id]');
  if (refreshBtn) {
    refreshBtn.onclick = e => {
      e.stopPropagation();
      busy(refreshBtn, 'Fetching...', async () => {
        await loadCardChart(id, { ...chartOptsBase, forceRefresh: true, silent: false, preserveViewport: true });
        if (typeof opts.onAfterRefresh === 'function') opts.onAfterRefresh();
        else refreshSignalsSummaryInBackground();
      });
    };
  }

  const expiryReloadBtn = card.querySelector(`[data-expiry-reload="${id}"]`);
  if (expiryReloadBtn) {
    expiryReloadBtn.onclick = e => {
      e.stopPropagation();
      loadSignalExpiries(id, true, card, prefix);
    };
  }

  const expirySel = card.querySelector(`[data-expiry-select="${id}"]`);
  if (expirySel) {
    expirySel.onclick = e => e.stopPropagation();
    expirySel.onchange = async e => {
      e.stopPropagation();
      const rawVal = String(expirySel.value || '');
      if (!rawVal) return;
      const [expiryDate, contractSymbol, provider] = rawVal.split('|');
      const statusEl = card.querySelector(`#${prefix}expiry-status-${id}`);
      expirySel.disabled = true;
      if (statusEl) statusEl.textContent = 'Switching & verifying...';
      try {
        const res = await api(`/api/v1/signals/${id}/expiry`, {
          method: 'POST',
          body: JSON.stringify({
            expiry_date: expiryDate,
            contract_symbol: contractSymbol || null,
            provider: provider || null,
            reverify: true
          })
        });
        if (res?.chart) {
          chartCache.set(id, res.chart);
          const wrap = card.querySelector(`#${prefix}chart-wrap-${id}`);
          const info = card.querySelector(`#${prefix}chart-hover-${id}`);
          if (wrap) {
            const ctrl = getOrCreateChartInstance(instKey, wrap, info);
            ctrl.updateData(res.chart, res.signal || signalFullCache.get(id) || lastSignalsData.find(x => x.id === id) || null, { preserveViewport: false });
          }
        }
        if (Array.isArray(res?.expiries)) {
          const payload = { eligible: true, expiries: res.expiries };
          signalExpiriesCache.set(id, payload);
          renderSignalExpiryPicker(id, payload, card, prefix);
        }
        if (res?.signal) {
          signalFullCache.set(id, res.signal);
          const idx = lastSignalsData.findIndex(x => x.id === id);
          if (idx >= 0) lastSignalsData[idx] = res.signal;
          if (typeof opts.onSignalUpdated === 'function') opts.onSignalUpdated(res.signal);
          else patchSignalCardInPlace(card, res.signal);
        }
        if (typeof opts.onAfterMutate === 'function') await opts.onAfterMutate();
        else await loadSignals({ skipChartRefresh: true });
      } catch (err) {
        if (statusEl) statusEl.textContent = err?.message || 'Switch failed';
        expirySel.disabled = false;
      }
    };
  }

  const oilSel = card.querySelector(`[data-oil-feed-select="${id}"]`);
  const oilDefBtn = card.querySelector(`[data-oil-feed-default="${id}"]`);
  if (oilSel) {
    oilSel.onclick = e => e.stopPropagation();
    oilSel.onchange = async e => {
      e.stopPropagation();
      const feedId = String(oilSel.value || '');
      const statusEl = card.querySelector(`#${prefix}oil-feed-status-${id}`);
      oilSel.disabled = true;
      if (oilDefBtn) oilDefBtn.disabled = true;
      if (statusEl) statusEl.textContent = 'Fetching & verifying...';
      try {
        const res = await api(`/api/v1/signals/${id}/oil-feed`, {
          method: 'POST',
          body: JSON.stringify({ oil_feed: feedId, reverify: true, set_as_default: false })
        });
        if (typeof res?.default_oil_feed === 'string') {
          defaultOilFeed = res.default_oil_feed;
        }
        if (res?.chart) {
          chartCache.set(id, res.chart);
          const wrap = card.querySelector(`#${prefix}chart-wrap-${id}`);
          const info = card.querySelector(`#${prefix}chart-hover-${id}`);
          if (wrap) {
            const ctrl = getOrCreateChartInstance(instKey, wrap, info);
            ctrl.updateData(res.chart, res.signal || signalFullCache.get(id) || lastSignalsData.find(x => x.id === id) || null, { preserveViewport: false });
          }
        }
        if (res?.signal) {
          signalFullCache.set(id, res.signal);
          const idx = lastSignalsData.findIndex(x => x.id === id);
          if (idx >= 0) lastSignalsData[idx] = res.signal;
          if (typeof opts.onSignalUpdated === 'function') opts.onSignalUpdated(res.signal);
          else patchSignalCardInPlace(card, res.signal);
        }
        if (statusEl) {
          const bars = Array.isArray(res?.chart?.candles) ? res.chart.candles.length : 0;
          statusEl.textContent = bars > 0 ? `Loaded ${bars} bars` : 'No candles returned';
        }
        if (typeof opts.onAfterMutate === 'function') await opts.onAfterMutate();
        else await loadSignals({ skipChartRefresh: true });
      } catch (err) {
        if (statusEl) statusEl.textContent = err?.message || 'Oil feed switch failed';
      } finally {
        oilSel.disabled = false;
        syncOilFeedDefaultButton(card, id, String(oilSel.value || ''));
      }
    };
  }

  if (oilDefBtn && oilSel) {
    oilDefBtn.onclick = async e => {
      e.stopPropagation();
      const feedId = String(oilSel.value || '');
      const statusEl = card.querySelector(`#${prefix}oil-feed-status-${id}`);
      oilDefBtn.disabled = true;
      oilDefBtn.textContent = 'Saving...';
      try {
        const res = await api(`/api/v1/signals/${id}/oil-feed`, {
          method: 'POST',
          body: JSON.stringify({ oil_feed: feedId, reverify: false, set_as_default: true })
        });
        defaultOilFeed = typeof res?.default_oil_feed === 'string' ? res.default_oil_feed : feedId;
        syncAllOpenOilFeedPickers();
        if (statusEl) statusEl.textContent = 'Saved as default for future signals ✓';
      } catch (err) {
        if (statusEl) statusEl.textContent = err?.message || 'Failed to save default';
        syncOilFeedDefaultButton(card, id, feedId);
      }
    };
  }

  const delBtn = card.querySelector('[data-delete-id]');
  if (delBtn) {
    delBtn.onclick = e => {
      e.stopPropagation();
      if (!confirm(`Delete signal #${id}?`)) return;
      busy(delBtn, 'Deleting...', async () => {
        await api(`/api/v1/signals/${id}`, { method: 'DELETE' });
        selectedSignals.delete(id);
        expandedSignals.delete(id);
        destroyChartInstance(id);
        destroyChartInstance('inbox');
        chartCache.delete(id);
        signalFullCache.delete(id);
        signalExpiriesCache.delete(id);
        if (typeof opts.onDeleted === 'function') await opts.onDeleted(id);
        else await loadSignals();
      });
    };
  }
}

function patchSignalCardInPlace(card, rawSig) {
  const r = mergeHydratedFields(rawSig);
  const isExpanded = expandedSignals.has(r.id);
  const isChecked = selectedSignals.has(r.id);
  const needsReview = r.parsing_status === 'needs_review' || r.manual_review_status === 'required' || r.verification_status === 'manual_review';
  card.classList.toggle('open', isExpanded);
  card.classList.toggle('card-needs-review', needsReview);

  const hdr = card.querySelector('.signal-card-header');
  if (hdr) {
    hdr.innerHTML = buildCardHeaderInnerHtml(r, isExpanded, isChecked);
    bindCardHeaderEvents(hdr, r.id);
  }
  const body = card.querySelector('.signal-card-body');
  if (body) {
    if (isExpanded && body.dataset.hydrated !== '1') {
      ensureCardBodyRendered(card, r);
    }
    body.style.display = isExpanded ? 'block' : 'none';
    if (body.dataset.hydrated === '1') {
      const statusSlot = card.querySelector('.card-status-slot');
      if (statusSlot) statusSlot.innerHTML = buildCardStatusHtml(r);

      const legsSlot = card.querySelector('.card-legs-slot');
      if (legsSlot) legsSlot.innerHTML = buildLegsHtml(r);

      const tlSlot = card.querySelector('.card-timeline-slot');
      if (tlSlot) tlSlot.innerHTML = (r.is_lean && !(r.events && r.events.length))
        ? '<p class="muted">Loading trade timeline...</p>'
        : buildTimelineHtml(r);

      const parsedSlot = card.querySelector('.card-parsed-slot');
      if (parsedSlot) parsedSlot.innerHTML = buildCardParsedHtml(r);

      const rawSlot = card.querySelector('.card-raw-slot');
      if (rawSlot) rawSlot.innerHTML = buildCardRawHtml(r);

      const oilPicker = card.querySelector(`#oil-feed-picker-${r.id}`);
      const oilSelect = card.querySelector(`#oil-feed-select-${r.id}`);
      if (oilPicker) oilPicker.style.display = isOilFeedSignal(r) ? 'flex' : 'none';
      if (oilSelect && !oilSelect.disabled) {
        const selId = currentOilFeedId(r);
        oilSelect.innerHTML = buildOilFeedOptionsHtml(selId);
        oilSelect.value = selId;
        syncOilFeedDefaultButton(card, r.id, selId);
      }
    }
  }

  // Note: #chart-wrap-{id} and #chart-hover-{id} are intentionally untouched!
}

function syncSelectionCheckboxes() {
  document.querySelectorAll('#signals-list .signal-select').forEach(chk => {
    const id = Number(chk.dataset.id);
    const shouldCheck = selectedSignals.has(id);
    if (chk.checked !== shouldCheck) chk.checked = shouldCheck;
  });
  updateBatchBar();
}

function getFilteredVisibleSignals() {
  const q = signalSearchQuery.trim().toLowerCase();
  if (!q) return lastSignalsData;
  return lastSignalsData.filter(r =>
    String(r.symbol || '').toLowerCase().includes(q) ||
    String(r.channel || '').toLowerCase().includes(q) ||
    String(r.category || '').toLowerCase().includes(q) ||
    String(r.message || '').toLowerCase().includes(q) ||
    (`#${r.id}`).includes(q)
  );
}

function ensureSignalsListShell(container) {
  if (container.querySelector('#signals-section-recent')) return;
  container.innerHTML = `
    <div id="signals-empty-state" class="review-empty-state" style="display:none">
      <p class="muted" style="margin:0">No signals match the active filters or search.</p>
    </div>
    <div id="signals-section-recent" style="display:none">
      <div class="signal-section-header">
        <div>
          <h3 id="signals-recent-title">Recent &amp; Scheduled Signals (0)</h3>
          <p class="muted">Signals within 1 hour or running automatic verification.</p>
        </div>
        <button type="button" id="select-live-group">Select recent (0)</button>
      </div>
      <div class="cards-stack" data-group="recent"></div>
    </div>
    <div id="signals-section-older" style="display:none">
      <div class="signal-section-header older-header">
        <div>
          <h3 id="signals-older-title">Older &amp; Completed Signals (0)</h3>
          <p class="muted">Select checkboxes to re-parse, process, or delete.</p>
        </div>
        <button type="button" id="select-older-group">Select older (0)</button>
      </div>
      <div class="cards-stack" data-group="older"></div>
    </div>`;
}

function shouldSilentlyRefreshExpandedChart(id, chartDataRelevantChanged, options) {
  if (options.skipChartRefresh) return false;
  const ctrl = chartInstances.get(id);
  if (!ctrl || !ctrl.mounted) return true; // Not mounted yet — load it
  if (!options.fromWs) return true;        // Manual refresh — check silently in place
  if (chartDataRelevantChanged) return true; // Signal status / events / levels actually changed
  const batch = options.wsBatch;
  if (!batch) return true;
  if (batch.signalIds?.has(id)) return true;
  if (batch.cacheKeys?.size) {
    const cached = chartCache.get(id);
    if (cached) {
      const p = String(cached.provider || '').toUpperCase();
      const s = String(cached.resolved_symbol || cached.symbol || '').toUpperCase();
      if (batch.cacheKeys.has(`${p}:${s}`)) return true;
      const tail = s.includes(':') ? s.split(':').pop() : s;
      if (batch.cacheKeys.has(`${p}:${tail}`)) return true;
    }
  }
  return false;
}

function renderSignalTable(data, options = {}) {
  const container = $('#signals-list');
  if (!container) return;
  updateBatchBar();
  ensureSignalsListShell(container);

  const emptyEl = container.querySelector('#signals-empty-state');
  const recentSec = container.querySelector('#signals-section-recent');
  const olderSec = container.querySelector('#signals-section-older');
  const recentStack = recentSec.querySelector('.cards-stack[data-group="recent"]');
  const olderStack = olderSec.querySelector('.cards-stack[data-group="older"]');

  // Map currently mounted cards by ID so we never rebuild unchanged DOM nodes
  const existingCards = new Map();
  container.querySelectorAll('.signal-card[data-card-id]').forEach(el => {
    existingCards.set(Number(el.dataset.cardId), el);
  });

  if (!data.length) {
    existingCards.forEach((el, id) => {
      destroyChartInstance(id);
      cardSignatures.delete(id);
      cardChartSignatures.delete(id);
      el.remove();
    });
    emptyEl.style.display = '';
    recentSec.style.display = 'none';
    olderSec.style.display = 'none';
    return;
  }

  emptyEl.style.display = 'none';
  const recentLive = data.filter(r => !r.is_historical);
  const olderManual = data.filter(r => r.is_historical);

  recentSec.style.display = recentLive.length ? '' : 'none';
  olderSec.style.display = olderManual.length ? '' : 'none';
  if (recentLive.length) {
    const t = container.querySelector('#signals-recent-title');
    if (t) t.textContent = `Recent & Scheduled Signals (${recentLive.length})`;
    const b = container.querySelector('#select-live-group');
    if (b) {
      b.textContent = `Select recent (${recentLive.length})`;
      b.onclick = () => { recentLive.forEach(x => selectedSignals.add(x.id)); syncSelectionCheckboxes(); };
    }
  }
  if (olderManual.length) {
    const t = container.querySelector('#signals-older-title');
    if (t) t.textContent = `Older & Completed Signals (${olderManual.length})`;
    const b = container.querySelector('#select-older-group');
    if (b) {
      b.textContent = `Select older (${olderManual.length})`;
      b.onclick = () => { olderManual.forEach(x => selectedSignals.add(x.id)); syncSelectionCheckboxes(); };
    }
  }

  const visibleIds = new Set(data.map(r => r.id));
  const changedCardIds = new Set();
  const chartRelevantChangedIds = new Set();

  // Remove cards that are no longer in the visible set first
  existingCards.forEach((el, id) => {
    if (!visibleIds.has(id)) {
      destroyChartInstance(id);
      cardSignatures.delete(id);
      cardChartSignatures.delete(id);
      el.remove();
      existingCards.delete(id);
    }
  });

  const reconcileGroup = (rows, stack) => {
    rows.forEach((r, targetIdx) => {
      const nextSig = computeCardSignature(r, sf.pnl_basis);
      const nextChartSig = computeCardChartSignature(r);
      let cardEl = existingCards.get(r.id);
      if (!cardEl) {
        cardEl = createSignalCardElement(r);
        cardSignatures.set(r.id, nextSig);
        cardChartSignatures.set(r.id, nextChartSig);
        changedCardIds.add(r.id);
        chartRelevantChangedIds.add(r.id);
      } else {
        const prevSig = cardSignatures.get(r.id);
        const prevChartSig = cardChartSignatures.get(r.id);
        if (prevChartSig !== nextChartSig) {
          cardChartSignatures.set(r.id, nextChartSig);
          chartRelevantChangedIds.add(r.id);
        }
        if (prevSig !== nextSig) {
          patchSignalCardInPlace(cardEl, r);
          cardSignatures.set(r.id, nextSig);
          changedCardIds.add(r.id);
        } else {
          // Keep checkbox & expand state synchronized without touching DOM content
          const chk = cardEl.querySelector('.signal-select');
          if (chk) chk.checked = selectedSignals.has(r.id);
          const isExp = expandedSignals.has(r.id);
          cardEl.classList.toggle('open', isExp);
          const body = cardEl.querySelector('.signal-card-body');
          if (isExp && body && body.dataset.hydrated !== '1') {
            ensureCardBodyRendered(cardEl, r);
            if (r.is_lean) hydrateLeanSignal(r.id, cardEl);
          }
          if (body && body.style.display !== (isExp ? 'block' : 'none')) {
            body.style.display = isExp ? 'block' : 'none';
          }
          const chev = cardEl.querySelector('.chevron');
          if (chev) chev.textContent = isExp ? '▲' : '▼';
        }
      }
      // Only move DOM node if its parent or position actually differs (avoid needless reflows)
      const currentAtPos = stack.children[targetIdx];
      if (currentAtPos !== cardEl) {
        stack.insertBefore(cardEl, currentAtPos || null);
      }
    });
  };

  reconcileGroup(recentLive, recentStack);
  reconcileGroup(olderManual, olderStack);

  // Silently update expanded charts ONLY when needed (never tearing down mounted canvases)
  expandedSignals.forEach(id => {
    if (!visibleIds.has(id)) return;
    const cardEl = container.querySelector(`.signal-card[data-card-id="${id}"]`);
    const sigObj = data.find(x => x.id === id) || null;
    if (cardEl && sigObj?.is_lean) {
      hydrateLeanSignal(id, cardEl);
    }
    const chartRelChanged = chartRelevantChangedIds.has(id);
    if (shouldSilentlyRefreshExpandedChart(id, chartRelChanged, options)) {
      loadCardChart(id, { forceRefresh: false, silent: true, preserveViewport: true });
    } else if (changedCardIds.has(id)) {
      // Update fullscreen header badges in place without a network call if already mounted
      const ctrl = chartInstances.get(id);
      const cached = chartCache.get(id);
      if (ctrl && ctrl.mounted && cached) {
        ctrl.updateData(cached, sigObj, { preserveViewport: true });
      }
    }
  });
}

async function openSignalInManagement(signalId) {
  sf = { group_id: '', category: '', channel: '', status: '', tp_filter: '', pnl_basis: 'tp1', entry_mode: 'avg', execution_mode: 'standard', date_from: '', date_to: '', notification_filter: 'all' };
  signalSearchQuery = '';
  if ($('#signal-search')) $('#signal-search').value = '';
  expandedSignals.add(Number(signalId));
  show('signals');
}

function closeReviewDrawer() {
  const backdrop = $('#review-drawer-backdrop');
  if (backdrop) backdrop.classList.remove('open');
  reviewQueueMode = false;
  reviewQueueIds = [];
  reviewQueueIdx = 0;
}

function openReviewQueue() {
  const queue = lastSignalsData.filter(r => r.parsing_status === 'needs_review' || r.manual_review_status === 'required' || r.verification_status === 'manual_review').map(r => r.id);
  reviewQueueMode = true;
  reviewQueueIds = queue;
  reviewQueueIdx = 0;
  if (!queue.length) {
    renderReviewDrawerEmpty();
  } else {
    reviewParse(queue[0], queue);
  }
}

function renderReviewDrawerEmpty() {
  const backdrop = $('#review-drawer-backdrop');
  const panel = $('#parse-review');
  const badge = $('#review-drawer-badge');
  const title = $('#review-drawer-title');
  if (backdrop) backdrop.classList.add('open');
  if (badge) { badge.className = 'pill badge-green'; badge.textContent = 'All Caught Up'; }
  if (title) title.textContent = 'Review Queue Complete';
  if ($('#review-prev-btn')) $('#review-prev-btn').style.display = 'none';
  if ($('#review-next-btn')) $('#review-next-btn').style.display = 'none';
  if (panel) {
    panel.innerHTML = `
      <div class="review-empty-state">
        <div class="review-empty-check">&#x2713;</div>
        <h3 style="margin:0">0 signals need review</h3>
        <p class="muted" style="margin:0">Every queued signal has been fixed and sent for verification.</p>
        <button type="button" class="primary" id="review-empty-done" style="margin-top:10px">Done</button>
      </div>`;
    $('#review-empty-done').onclick = closeReviewDrawer;
  }
}

async function reviewParse(id, queueIds = null) {
  const backdrop = $('#review-drawer-backdrop');
  const panel = $('#parse-review');
  const badge = $('#review-drawer-badge');
  const title = $('#review-drawer-title');
  const prevBtn = $('#review-prev-btn');
  const nextBtn = $('#review-next-btn');

  if (Array.isArray(queueIds)) {
    reviewQueueMode = true;
    reviewQueueIds = queueIds;
    reviewQueueIdx = Math.max(0, queueIds.indexOf(id));
  } else if (queueIds === null) {
    reviewQueueMode = false;
    reviewQueueIds = [id];
    reviewQueueIdx = 0;
  }

  if (backdrop) backdrop.classList.add('open');
  panel.innerHTML = '<p class="muted">Loading signal quick-fix drawer...</p>';

  if (prevBtn && nextBtn) {
    const showNav = reviewQueueMode && reviewQueueIds.length > 1;
    prevBtn.style.display = showNav ? 'inline-block' : 'none';
    nextBtn.style.display = showNav ? 'inline-block' : 'none';
    prevBtn.disabled = reviewQueueIdx <= 0;
    nextBtn.disabled = reviewQueueIdx >= reviewQueueIds.length - 1;
    prevBtn.onclick = () => { if (reviewQueueIdx > 0) { reviewQueueIdx--; reviewParse(reviewQueueIds[reviewQueueIdx], reviewQueueIds); } };
    nextBtn.onclick = () => { if (reviewQueueIdx < reviewQueueIds.length - 1) { reviewQueueIdx++; reviewParse(reviewQueueIds[reviewQueueIdx], reviewQueueIds); } };
  }

  if (window._reviewAbortController) {
    try { window._reviewAbortController.abort(); } catch (_) {}
  }
  const reviewCtrl = new AbortController();
  window._reviewAbortController = reviewCtrl;

  try {
    const x = await api('/api/v1/signals/' + id + '/parse-detail?lean=1', { signal: reviewCtrl.signal });
    const s = x.signal;
    const isOpt = /options/i.test(s.category || '') || Boolean(s.option_type) || s.strike_price != null;
    let curDir = (s.direction || '').toUpperCase();
    let curOptType = (s.option_type || '').toUpperCase();
    let useMarketNow = s.entry_mode === 'market_now' && s.entry_price == null;
    let lastAiHints = null;

    if (badge) {
      badge.className = `pill ${s.parsing_status === 'needs_review' ? 'badge-orange' : 'badge-blue'}`;
      badge.textContent = reviewQueueMode ? `Review ${reviewQueueIdx + 1} / ${reviewQueueIds.length}` : `Quick Fix #${s.id}`;
    }
    if (title) title.textContent = `${s.symbol || 'UNPARSED'} • ${s.category || ''}`;

    panel.innerHTML = `
      <div class="review-raw-card">
        <div class="review-raw-meta">
          <span><b>${esc(s.channel || 'Unknown')}</b> &bull; ${esc(fmtDateTime(s.notification_time))}</span>
          <div style="display:flex;gap:6px;align-items:center">
            ${isEditedSignal(s) ? '<span class="micro-badge micro-edited">EDITED</span>' : ''}
            <button type="button" class="ch-btn" id="modal-jump-signal">Open #${s.id}</button>
          </div>
        </div>
        <pre class="raw-msg-box" style="max-height:150px">${esc(s.message || '')}</pre>
        ${s.price_scale_factor != null && s.raw_levels ? `<div style="font-size:11px;color:#60a5fa;background:rgba(59,130,246,0.1);padding:6px 8px;border-radius:6px"><b>Decimal Scaled (${esc(formatScaleLabel(s.price_scale_factor))}):</b> Raw (${esc(formatRawLevelsSummary(s.raw_levels))})</div>` : ''}
        ${s.parsing_explanation ? `<div style="font-size:11px;color:var(--orange)"><b>Parser:</b> ${esc(s.parsing_explanation)}</div>` : ''}
      </div>

      <div class="qf-ai-bar">
        <button type="button" class="primary" id="qf-ai-fill-btn">&#x2728; AI Fill Fields</button>
        <select id="qf-ai-provider" style="width:auto;min-width:155px">
          <option value="auto">Auto Smart (Fallback)</option>
          <option value="gemini">Gemini AI</option>
          <option value="gemini_direct">Gemini Direct Key</option>
          <option value="groq">Groq AI</option>
          <option value="local_llm">Local / LAN LLM</option>
          <option value="on_device">Offline Smart</option>
          <option value="groq_first">Groq First</option>
        </select>
        <span id="qf-ai-msg" class="muted" style="font-size:11.5px;flex:1"></span>
      </div>

      <form id="modal-fix-form" style="display:grid;gap:10px">
        <div style="display:grid;grid-template-columns:1.2fr 1fr;gap:10px;align-items:end">
          <label>Symbol<input name="symbol" value="${esc(s.symbol || '')}" placeholder="e.g. BTCUSDT, NIFTY"></label>
          <div>
            <div style="font-size:12px;color:var(--muted);margin-bottom:6px">Direction</div>
            <div class="review-seg-group">
              <button type="button" class="seg-pill ${curDir === 'BUY' ? 'active-buy' : ''}" data-seg-dir="BUY">BUY</button>
              <button type="button" class="seg-pill ${curDir === 'SELL' ? 'active-sell' : ''}" data-seg-dir="SELL">SELL</button>
            </div>
          </div>
        </div>

        <div style="display:grid;grid-template-columns:1.25fr 0.95fr;gap:10px;align-items:end">
          <label>Entry Price<input id="qf-entry-input" name="entry_price" type="number" step="any" value="${useMarketNow ? '' : esc(s.entry_price ?? '')}" placeholder="${useMarketNow ? 'Candle open at signal time' : 'e.g. 0.2325'}" ${useMarketNow ? 'disabled' : ''}></label>
          <button type="button" id="qf-market-now-btn" class="seg-pill ${useMarketNow ? 'active-mkt' : ''}" style="height:38px">&#x26A1; Market Now</button>
        </div>

        <div style="display:grid;grid-template-columns:0.9fr 1.3fr;gap:10px">
          <label>Stop Loss<input name="stop_loss" type="number" step="any" value="${esc(s.stop_loss ?? '')}" placeholder="SL price"></label>
          <label>Targets (comma or /)<input name="targets" value="${esc((s.targets || []).join(', '))}" placeholder="TP1, TP2, TP3"></label>
        </div>

        <label>Additional Entries (optional, comma)<input name="additional_entries" value="${esc((s.additional_entries || []).join(', '))}" placeholder="2nd entry, 3rd entry"></label>

        ${isOpt ? `
        <div style="display:grid;grid-template-columns:1fr 1fr 1fr;gap:8px;align-items:end;padding-top:6px;border-top:1px solid var(--line)">
          <div>
            <div style="font-size:12px;color:var(--muted);margin-bottom:6px">Option</div>
            <div class="review-seg-group">
              <button type="button" class="seg-pill ${curOptType === 'CE' ? 'active-buy' : ''}" data-seg-opt="CE">CE</button>
              <button type="button" class="seg-pill ${curOptType === 'PE' ? 'active-sell' : ''}" data-seg-opt="PE">PE</button>
            </div>
          </div>
          <label>Strike<input name="strike_price" type="number" step="any" value="${esc(s.strike_price ?? '')}"></label>
          <label>Expiry<input name="expiry_date" value="${esc(s.expiry_date || '')}"></label>
        </div>` : ''}

        <div class="qf-learn-card" id="qf-learn-card">
          <label class="qf-learn-head">
            <div>
              <strong style="font-size:12.5px">Save &amp; Learn this Format for Future Signals</strong>
              <div class="muted" style="font-size:11px">Learns anchors from your fix and immediately re-parses matching Needs-Review signals.</div>
            </div>
            <input type="checkbox" id="qf-learn-toggle" style="width:18px;height:18px">
          </label>
          <div id="qf-learn-fields" style="display:none;grid-template-columns:1.2fr 1fr 1fr;gap:8px">
            <label>Template Name<input id="qf-learn-name" value="${esc(((s.channel || s.category || 'Custom') + ' Format').trim())}"></label>
            <label>Scope
              <select id="qf-learn-scope">
                <option value="channel" selected>This Channel</option>
                <option value="category">Category (${esc(s.category || 'All')})</option>
                <option value="global">Global</option>
              </select>
            </label>
            <label>Targets Mode
              <select id="qf-learn-offset">
                <option value="absolute" selected>Absolute</option>
                <option value="points_from_entry1">Points</option>
                <option value="pips_from_entry1">Pips</option>
              </select>
            </label>
          </div>
        </div>

        <div class="review-drawer-foot">
          <button type="button" id="modal-reparse-btn">&#x2728; Re-parse Auto</button>
          ${s.price_scale_factor != null && s.raw_levels ? `<button type="button" id="modal-revert-scale-btn">Revert to Raw</button>` : ''}
          <button type="submit" class="primary" id="qf-save-verify-btn">${reviewQueueMode && reviewQueueIds.length > 1 ? 'Save, Verify &amp; Next &rarr;' : 'Save &amp; Verify Now'}</button>
        </div>
      </form>

      <details style="margin-top:4px">
        <summary class="muted" style="cursor:pointer;font-size:12px">Re-parse history (${(x.history || []).length})</summary>
        <div class="table-wrap" style="margin-top:8px">${table(x.history || [], ['parsed_at', 'run_type', 'status', 'confidence', 'explanation'])}</div>
      </details>`;

    const qfLearnToggle = $('#qf-learn-toggle');
    const qfLearnFields = $('#qf-learn-fields');
    const qfLearnCard = $('#qf-learn-card');
    if (qfLearnToggle && qfLearnFields) {
      qfLearnToggle.onchange = () => {
        qfLearnFields.style.display = qfLearnToggle.checked ? 'grid' : 'none';
        if (qfLearnCard) qfLearnCard.classList.toggle('active', qfLearnToggle.checked);
      };
    }

    const qfAiBtn = $('#qf-ai-fill-btn');
    if (qfAiBtn) {
      qfAiBtn.onclick = () => busy(qfAiBtn, 'Analyzing...', async () => {
        const msgEl = $('#qf-ai-msg');
        if (msgEl) { msgEl.className = 'muted'; msgEl.textContent = 'Running AI format analysis on Android host...'; }
        try {
          const prov = $('#qf-ai-provider')?.value || 'auto';
          const aiRes = await api('/api/v1/parser-templates/ai-analyze', {
            method: 'POST',
            body: JSON.stringify({
              message: s.message || '',
              category: s.category || '',
              channel: s.channel || '',
              provider: prov
            })
          });
          const f = aiRes.expected_fields || {};
          const form = $('#modal-fix-form');
          if (form) {
            if (f.symbol && form.symbol) form.symbol.value = f.symbol;
            if (f.direction) {
              curDir = String(f.direction).toUpperCase();
              panel.querySelectorAll('[data-seg-dir]').forEach(b => {
                b.classList.remove('active-buy', 'active-sell');
                if (b.dataset.segDir === curDir) b.classList.add(curDir === 'BUY' ? 'active-buy' : 'active-sell');
              });
            }
            useMarketNow = f.entry_mode === 'market_now' && f.entry_price == null;
            const mktB = $('#qf-market-now-btn');
            const entI = $('#qf-entry-input');
            if (mktB) mktB.classList.toggle('active-mkt', useMarketNow);
            if (entI) {
              entI.disabled = useMarketNow;
              entI.value = useMarketNow ? '' : (f.entry_price ?? '');
            }
            if (form.stop_loss && f.stop_loss != null) form.stop_loss.value = f.stop_loss;
            if (form.targets && Array.isArray(f.targets) && f.targets.length) form.targets.value = f.targets.join(', ');
            if (form.additional_entries && Array.isArray(f.additional_entries) && f.additional_entries.length) {
              form.additional_entries.value = f.additional_entries.join(', ');
            }
            if (isOpt) {
              if (f.option_type) {
                curOptType = String(f.option_type).toUpperCase();
                panel.querySelectorAll('[data-seg-opt]').forEach(b => {
                  b.classList.remove('active-buy', 'active-sell');
                  if (b.dataset.segOpt === curOptType) b.classList.add(curOptType === 'CE' ? 'active-buy' : 'active-sell');
                });
              }
              if (form.strike_price && f.strike_price != null) form.strike_price.value = f.strike_price;
              if (form.expiry_date && f.expiry_date) form.expiry_date.value = f.expiry_date;
            }
          }
          if ($('#qf-learn-offset') && f.offset_mode) $('#qf-learn-offset').value = f.offset_mode;
          if ($('#qf-learn-name') && aiRes.suggested_name) $('#qf-learn-name').value = aiRes.suggested_name;
          lastAiHints = aiRes.anchor_hints || null;
          const provLabel = formatAiProviderLabel(aiRes.provider_used);
          if (msgEl) {
            msgEl.className = 'green';
            msgEl.textContent = `${provLabel} (${aiRes.model_used}): ${aiRes.explanation || 'Fields filled'}`;
          }
        } catch (err) {
          if (msgEl) { msgEl.className = 'red'; msgEl.textContent = `AI Error: ${err.message}`; }
        }
      });
    }

    panel.querySelectorAll('[data-seg-dir]').forEach(btn => {
      btn.onclick = () => {
        curDir = btn.dataset.segDir;
        panel.querySelectorAll('[data-seg-dir]').forEach(b => {
          b.classList.remove('active-buy', 'active-sell');
          if (b.dataset.segDir === curDir) b.classList.add(curDir === 'BUY' ? 'active-buy' : 'active-sell');
        });
      };
    });
    panel.querySelectorAll('[data-seg-opt]').forEach(btn => {
      btn.onclick = () => {
        curOptType = curOptType === btn.dataset.segOpt ? '' : btn.dataset.segOpt;
        panel.querySelectorAll('[data-seg-opt]').forEach(b => {
          b.classList.remove('active-buy', 'active-sell');
          if (b.dataset.segOpt === curOptType) b.classList.add(curOptType === 'CE' ? 'active-buy' : 'active-sell');
        });
      };
    });
    const mktBtn = $('#qf-market-now-btn');
    const entryInp = $('#qf-entry-input');
    if (mktBtn && entryInp) {
      mktBtn.onclick = () => {
        useMarketNow = !useMarketNow;
        mktBtn.classList.toggle('active-mkt', useMarketNow);
        entryInp.disabled = useMarketNow;
        if (useMarketNow) { entryInp.value = ''; entryInp.placeholder = 'Candle open at signal time'; }
        else { entryInp.placeholder = 'e.g. 0.2325'; entryInp.focus(); }
      };
    }

    $('#modal-jump-signal').onclick = () => { closeReviewDrawer(); openSignalInManagement(s.id); };
    $('#modal-reparse-btn').onclick = () => busy($('#modal-reparse-btn'), 'Re-parsing...', async () => {
      await api(`/api/v1/signals/${s.id}/reparse`, { method: 'POST' });
      await reviewParse(s.id, reviewQueueMode ? reviewQueueIds : null);
      refreshActiveView();
    });
    const revertBtn = $('#modal-revert-scale-btn');
    if (revertBtn) {
      revertBtn.onclick = () => busy(revertBtn, 'Reverting...', async () => {
        await api(`/api/v1/signals/${s.id}`, { method: 'PUT', body: JSON.stringify({ revert_to_raw_scale: true, manual_review_status: 'resolved' }) });
        await api(`/api/v1/signals/${s.id}/verify`, { method: 'POST' }).catch(() => {});
        await reviewParse(s.id, reviewQueueMode ? reviewQueueIds : null);
        refreshActiveView();
      });
    }
    $('#modal-fix-form').onsubmit = async e => {
      e.preventDefault();
      const saveBtn = $('#qf-save-verify-btn');
      await busy(saveBtn, 'Saving...', async () => {
        const fd = Object.fromEntries(new FormData(e.target));
        const parseNumList = str => String(str || '').split(/[,/]/).map(v => v.trim()).filter(Boolean).map(Number).filter(n => !isNaN(n));
        const entryNum = useMarketNow ? null : (fd.entry_price !== '' && fd.entry_price != null ? Number(fd.entry_price) : null);
        const payload = {
          symbol: (fd.symbol || '').trim().toUpperCase() || null,
          direction: curDir || null,
          entry_price: entryNum,
          additional_entries: parseNumList(fd.additional_entries),
          stop_loss: fd.stop_loss !== '' && fd.stop_loss != null ? Number(fd.stop_loss) : null,
          targets: parseNumList(fd.targets),
          option_type: isOpt ? (curOptType || null) : (s.option_type || null),
          strike_price: isOpt ? (fd.strike_price !== '' && fd.strike_price != null ? Number(fd.strike_price) : null) : s.strike_price,
          expiry_date: isOpt ? ((fd.expiry_date || '').trim().toUpperCase() || null) : s.expiry_date,
          entry_mode: useMarketNow ? 'market_now' : (entryNum != null ? 'limit' : (s.entry_mode || 'limit')),
          manual_review_status: 'resolved',
        };
        if ($('#qf-learn-toggle')?.checked) {
          payload.learn_format = {
            enabled: true,
            name: $('#qf-learn-name')?.value || '',
            scope: $('#qf-learn-scope')?.value || 'channel',
            offset_mode: $('#qf-learn-offset')?.value || 'absolute',
            async_reparse: true,
            ai_hints: lastAiHints
          };
        }
        const updRes = await api(`/api/v1/signals/${s.id}`, { method: 'PUT', body: JSON.stringify(payload) });
        // Fire market verification asynchronously so rate-limited broker APIs never block Save
        api(`/api/v1/signals/${s.id}/verify?async=1`, { method: 'POST' }).catch(() => {});
        signalFullCache.delete(s.id);
        signalsPageCache.clear();
        inboxState.messagesCache.clear();
        inboxState.statsCache.clear();
        const rrMsg = updRes?.forex_rr_note ? ` • ${updRes.forex_rr_note}` : '';
        setViewSyncing(true, (updRes?.learned_template ? 'Saved & learning in background' : 'Saved • Verifying in background') + rrMsg + '...');
        setTimeout(() => setViewSyncing(false), 2600);
        // Refresh the active view asynchronously without blocking closing the drawer
        Promise.resolve().then(() => {
          refreshActiveView();
          if (currentView === 'inbox' && inboxState.previewSignalId === s.id) {
            openInboxPreview(s.id, { forceRefresh: true });
          }
        });
        if (reviewQueueMode) {
          reviewQueueIds = reviewQueueIds.filter(qId => qId !== s.id);
          if (!reviewQueueIds.length) {
            renderReviewDrawerEmpty();
          } else {
            reviewQueueIdx = Math.min(reviewQueueIdx, reviewQueueIds.length - 1);
            await reviewParse(reviewQueueIds[reviewQueueIdx], reviewQueueIds);
          }
        } else {
          closeReviewDrawer();
        }
      });
    };
  } catch (e) {
    if (e && e.name === 'AbortError') return;
    panel.innerHTML = `<p class="red">Error: ${esc(e.message)}</p>`;
  }
}

async function notificationLog() {
  let q = new URLSearchParams({ limit: $('#notification-limit').value });
  const ps = $('#notification-parsing-status')?.value || '', nt = $('#notification-log-type')?.value || 'all',
    ch = $('#notification-channel').value, cat = $('#notification-category').value,
    df = $('#notification-date-from').value, dt = $('#notification-date-to').value;
  if (ps) q.set('parsing_status', ps);
  if (nt && nt !== 'all') q.set('notification_filter', nt);
  if (ch) q.set('channel', ch);
  if (cat) q.set('category', cat);
  if (df) q.set('date_from', df);
  if (dt) q.set('date_to', dt);
  let [items, syncs, filters] = await Promise.all([api('/api/v1/notifications?' + q), api('/api/v1/sync/logs'), api('/api/v1/notifications/filters')]);
  if ($('#notification-channel').options.length === 1) {
    $('#notification-channel').innerHTML = '<option value="">All channels</option>' + filters.channels.map(x => `<option>${esc(x)}</option>`).join('');
    $('#notification-category').innerHTML = '<option value="">All categories</option>' + filters.categories.map(x => `<option>${esc(x)}</option>`).join('');
  }
  const host = $('#notifications-table');
  if (!items.length) host.innerHTML = '<p class="muted">No notifications match.</p>';
  else {
    host.innerHTML = `<table><thead><tr><th>Actions</th><th>ID</th><th>Sent</th><th>Channel</th><th>Category</th><th>Parse</th><th>Summary</th><th>Verification</th><th>Raw Message</th></tr></thead><tbody>${items.map(x => {
      const pStatus = x.parsing_status || 'unparsed';
      const eList = [x.entry_price, ...(x.additional_entries || [])].filter(v => v != null);
      const summary = x.signal_id ? `${x.symbol || '—'} ${x.direction || ''} | E: ${eList.join('/') || '—'} | SL: ${x.stop_loss ?? '—'} | TP: ${(x.targets || []).join('/') || '—'}` : 'Not parsed';
      const act = x.signal_id ? `<button type="button" class="ch-btn" data-review-sig="${x.signal_id}">Review</button> <button type="button" class="ch-btn" data-goto-sig="${x.signal_id}">#${x.signal_id}</button>` : '—';
      return `<tr><td>${act}</td><td>${esc(x.id)}</td><td>${esc(fmtShortTime(x.notification_time || x.received_at))}</td><td>${esc(x.channel)}</td><td>${esc(x.category)}</td><td><span class="parse-pill ${pStatus === 'parsed' ? 'p-ok' : 'p-warn'}">${esc(pStatus)}</span></td><td style="font-size:11px">${esc(summary)}</td><td>${esc(x.verification_status || '—')}</td><td class="message">${esc(x.message)}</td></tr>`;
    }).join('')}</tbody></table>`;
    host.querySelectorAll('[data-review-sig]').forEach(b => b.onclick = () => reviewParse(+b.dataset.reviewSig));
    host.querySelectorAll('[data-goto-sig]').forEach(b => b.onclick = () => openSignalInManagement(+b.dataset.gotoSig));
  }
  $('#notification-sync-history').innerHTML = table(syncs, ['started_at', 'finished_at', 'status', 'imported_rows', 'duplicate_rows', 'skipped_rows', 'failed_rows', 'detail']);
  $('#notification-status').textContent = `Showing ${items.length} stored messages`;
}

let overviewCategory = '';
let overviewAbortController = null;
const overviewCache = new Map(); // categoryKey -> { data, ts }

function formatParsedSummaryLine(x) {
  if (!x || !x.signal_id) return 'Not parsed';
  const eList = [x.entry_price, ...(x.additional_entries || [])].filter(v => v != null);
  const entryStr = eList.length ? eList.join('/') : (x.entry_mode === 'market_now' ? 'MARKET NOW' : '—');
  return `${x.symbol || '—'} ${x.direction || ''} | E: ${entryStr} | SL: ${x.stop_loss ?? '—'} | TP: ${(x.targets || []).join('/') || '—'}`;
}

async function copyTextWithFallback(text) {
  if (navigator.clipboard && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch (_) {}
  }
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.setAttribute('readonly', '');
    ta.style.position = 'fixed';
    ta.style.left = '-9999px';
    document.body.appendChild(ta);
    ta.select();
    const ok = document.execCommand('copy');
    document.body.removeChild(ta);
    return ok;
  } catch (_) {
    return false;
  }
}

function renderOverviewUi(x) {
  const m = x.metrics || {};
  const cats = x.categories || [];
  const totalAllCats = cats.reduce((acc, c) => acc + Number(c.value || 0), 0);

  // Category tab bar
  const tabsHost = $('#overview-category-tabs');
  if (tabsHost) {
    tabsHost.innerHTML = [
      `<button type="button" class="ov-cat-tab ${overviewCategory === '' ? 'active' : ''}" data-ov-cat="">All Categories <span class="ov-tab-cnt">${totalAllCats}</span></button>`,
      ...cats.map(c => `<button type="button" class="ov-cat-tab ${overviewCategory === c.name ? 'active' : ''}" data-ov-cat="${esc(c.name)}">${esc(c.name)} <span class="ov-tab-cnt">${Number(c.value || 0)}</span></button>`)
    ].join('');
    tabsHost.querySelectorAll('[data-ov-cat]').forEach(btn => {
      btn.onclick = () => {
        overviewCategory = btn.dataset.ovCat || '';
        overview().catch(() => {});
      };
    });
  }

  const scopeLabel = overviewCategory || 'All Categories';
  if ($('#overview-scope-badge')) $('#overview-scope-badge').textContent = scopeLabel;

  const parseRate = m.notifications > 0 ? Math.round((Number(m.parsed || 0) / Number(m.notifications || 1)) * 100) : 0;
  const pnlInrCls = Number(m.pnl_inr || 0) >= 0 ? 'green' : 'red';
  const pnlUsdCls = Number(m.pnl_usd || 0) >= 0 ? 'green' : 'red';

  const metricCards = [
    {
      label: overviewCategory ? `Today (${overviewCategory})` : 'Today’s Signals',
      value: m.today ?? 0,
      sub: `${m.today_parsed ?? 0} parsed perfectly today`,
      cls: 'metric-today'
    },
    { label: 'Notifications', value: m.notifications ?? 0, sub: 'Primary messages' },
    { label: 'Parsed Perfectly', value: m.parsed ?? 0, sub: `${parseRate}% parse accuracy` },
    { label: 'Pending', value: m.pending ?? 0, sub: 'Awaiting outcome' },
    { label: 'Target Hits', value: m.target_hits ?? 0, valCls: 'green' },
    { label: 'Stop-Loss Hits', value: m.stop_loss_hits ?? 0, valCls: 'red' },
    { label: 'Win Rate', value: (m.win_rate ?? 0) + '%', valCls: 'amber' },
    { label: 'P&L (INR)', value: fmtPnl(m.pnl_inr, 'INR'), valCls: pnlInrCls },
    { label: 'P&L (USD)', value: fmtPnl(m.pnl_usd, 'USD'), valCls: pnlUsdCls },
  ];
  $('#metrics').innerHTML = metricCards.map(c =>
    `<div class="metric ${c.cls || ''}"><span>${esc(c.label)}</span><b class="${c.valCls || ''}">${esc(c.value)}</b>${c.sub ? `<small>${esc(c.sub)}</small>` : ''}</div>`
  ).join('');

  // Interactive Category Distribution bars
  const maxCat = Math.max(1, ...cats.map(c => Number(c.value || 0)));
  $('#categories').innerHTML = cats.length
    ? cats.map(c => {
      const val = Number(c.value || 0);
      const pct = totalAllCats > 0 ? Math.round((val / totalAllCats) * 100) : 0;
      const isAct = overviewCategory === c.name;
      return `<div class="bar-row-interactive ${isAct ? 'bar-active' : ''}" data-ov-bar-cat="${esc(c.name)}"><span class="bar-label"><b>${esc(c.name)}</b><b>${val}<span class="bar-pct">${pct}%</span></b></span><span class="bar"><i style="width:${Math.min(100, Math.round((val / maxCat) * 100))}%"></i></span></div>`;
    }).join('')
    : '<p class="muted">No data yet.</p>';
  $('#categories').querySelectorAll('[data-ov-bar-cat]').forEach(el => {
    el.onclick = () => {
      const target = el.dataset.ovBarCat || '';
      overviewCategory = (overviewCategory === target) ? '' : target;
      overview().catch(() => {});
    };
  });

  // Category-scoped Channel Contribution bars with % share
  const chans = x.channels || [];
  const totalChan = Math.max(1, Number(m.notifications || chans.reduce((a, b) => a + Number(b.value || 0), 0)));
  const maxChan = Math.max(1, ...chans.map(c => Number(c.value || 0)));
  if ($('#overview-channels-title')) {
    $('#overview-channels-title').textContent = overviewCategory ? `Channel contribution — ${overviewCategory}` : 'Channel contribution';
  }
  if ($('#overview-channels-sub')) {
    $('#overview-channels-sub').textContent = `${chans.length} active channel${chans.length === 1 ? '' : 's'}`;
  }
  $('#channels').innerHTML = chans.length
    ? chans.map(c => {
      const val = Number(c.value || 0);
      const share = Math.round((val / totalChan) * 100);
      return `<div><span class="bar-label"><b>${esc(c.name)}</b><b>${val}<span class="bar-pct">${share}%</span></b></span><span class="bar"><i style="width:${Math.min(100, Math.round((val / maxChan) * 100))}%"></i></span></div>`;
    }).join('')
    : `<p class="muted">No channels recorded for ${esc(scopeLabel)} yet.</p>`;

  // Recent parsed signals scoped to today (IST), newest sent time first
  const recent = x.recent_signals || [];
  const todayLabel = x.today_ist_label ? `Today (${x.today_ist_label} IST)` : 'Today (IST)';
  if ($('#overview-recent-title')) {
    $('#overview-recent-title').textContent = overviewCategory ? `Recent parsed signals — ${overviewCategory}` : 'Recent parsed signals';
  }
  if ($('#overview-recent-sub')) {
    $('#overview-recent-sub').textContent = `${todayLabel} · newest sent time first (${recent.length})`;
  }
  const recentHost = $('#recent-signals');
  if (!recent.length) {
    recentHost.innerHTML = `<p class="muted">No signals received ${esc(todayLabel)} for ${esc(scopeLabel)} yet.</p>`;
  } else {
    const fmtIstTime = (iso) => {
      if (!iso) return '—';
      const d = new Date(iso);
      if (Number.isNaN(d.getTime())) return String(iso).slice(11, 16);
      try {
        return d.toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit', hour12: true }) + ' IST';
      } catch (_) {
        return d.toISOString().slice(11, 16) + ' UTC';
      }
    };
    recentHost.innerHTML = `<table><thead><tr><th>Time (IST)</th><th>ID</th><th>Channel</th><th>Category</th><th>Symbol</th><th>Dir</th><th>Entry</th><th>Status</th><th>Actions</th></tr></thead><tbody>${recent.map(s => {
      const id = s.id;
      const entry = s.entry_price != null ? s.entry_price : (s.entry_mode || '—');
      const sentIso = s.notification_time || s.received_at || '';
      return `<tr><td><b>${esc(fmtIstTime(sentIso))}</b></td><td>#${esc(id)}</td><td>${esc(s.channel || '—')}</td><td>${esc(s.category || '—')}</td><td><b>${esc(s.symbol || '—')}</b></td><td>${esc(s.direction || '—')}</td><td>${esc(entry)}</td><td>${statusBadge(s.verification_status, s.is_manual_needed, s.is_auto_scheduled, s.closed_by_sl_after_tp, s.max_tp_hit, s.monitoring_phase, s.parsing_status, s)}</td><td><button type="button" class="ch-btn" data-ov-goto="${id}">Open</button> <button type="button" class="ch-btn" data-ov-rev="${id}">Review</button></td></tr>`;
    }).join('')}</tbody></table>`;
    recentHost.querySelectorAll('[data-ov-goto]').forEach(b => b.onclick = () => openSignalInManagement(+b.dataset.ovGoto));
    recentHost.querySelectorAll('[data-ov-rev]').forEach(b => b.onclick = () => reviewParse(+b.dataset.ovRev));
  }
}

async function overview() {
  const catKey = overviewCategory || '';
  const cached = overviewCache.get(catKey);
  if (cached?.data) {
    renderOverviewUi(cached.data);
  }
  if (overviewAbortController) {
    try { overviewAbortController.abort(); } catch (_) {}
  }
  const ctrl = new AbortController();
  overviewAbortController = ctrl;
  const qp = new URLSearchParams({ lean: '1' });
  if (catKey) qp.set('category', catKey);
  let x;
  try {
    x = await api('/api/v1/overview?' + qp.toString(), { signal: ctrl.signal });
  } catch (e) {
    if (e && e.name === 'AbortError') return;
    throw e;
  }
  if (ctrl.signal.aborted || (overviewCategory || '') !== catKey) return;
  overviewCache.set(catKey, { data: x, ts: Date.now() });
  renderOverviewUi(x);
}

// =========================================================================
// Telegram-Web-Style Channel Inbox + Inline Preview Pane + Stats Heatmap
// =========================================================================
const inboxState = {
  category: '',
  channelSearch: '',
  messageSearch: '',
  selectedDate: '', // 'YYYY-MM-DD' optional IST date filter from heatmap click
  allChannels: [],
  channels: [],
  categories: [],
  selectedChannel: null, // { channel, category }
  limit: 50,
  lastHistory: null,
  rawMessagesById: new Map(),
  rawRowsById: new Map(),
  messagesCache: new Map(),
  statsCache: new Map(),
  statsOpen: false,
  statsDays: 90,
  statsAbort: null,
  lastStats: null,
  previewSignalId: null,
  previewRawId: null,
  previewSignalObj: null,
  previewAbort: null,
  channelsAbort: null,
  messagesAbort: null,
  inFlightUserSwitch: false,
  lastWsRefreshAt: 0,
};

const INBOX_AVATAR_COLORS = ['#2563eb', '#0d9488', '#7c3aed', '#db2777', '#d97706', '#059669', '#4f46e5', '#0284c7'];

function channelAvatarColor(name) {
  let h = 0;
  const s = String(name || 'CH');
  for (let i = 0; i < s.length; i++) h = ((h << 5) - h + s.charCodeAt(i)) | 0;
  return INBOX_AVATAR_COLORS[Math.abs(h) % INBOX_AVATAR_COLORS.length];
}

function channelInitials(name) {
  const words = String(name || 'CH').replace(/[^a-zA-Z0-9\s]/g, ' ').trim().split(/\s+/).filter(Boolean);
  if (!words.length) return 'CH';
  if (words.length === 1) return words[0].slice(0, 2).toUpperCase();
  return (words[0][0] + words[1][0]).toUpperCase();
}

function fmtInboxDayLabel(iso) {
  if (!iso) return 'Unknown date';
  const d = new Date(iso);
  if (isNaN(d.getTime())) return String(iso).slice(0, 10);
  const now = new Date();
  const todayKey = now.toDateString();
  const yest = new Date(now);
  yest.setDate(now.getDate() - 1);
  if (d.toDateString() === todayKey) return 'Today';
  if (d.toDateString() === yest.toDateString()) return 'Yesterday';
  return d.toLocaleDateString('en-IN', { day: '2-digit', month: 'short', year: 'numeric' });
}

function fmtInboxClock(iso) {
  if (!iso) return '';
  const d = new Date(iso);
  if (isNaN(d.getTime())) return String(iso).slice(11, 16);
  return d.toLocaleTimeString('en-IN', { hour: '2-digit', minute: '2-digit', hour12: false });
}

function hideInboxHeatmapTooltip() {
  const tt = $('#inbox-hm-tooltip');
  if (tt) tt.style.display = 'none';
}

function showInboxHeatmapTooltip(targetEl, dayObj) {
  const tt = $('#inbox-hm-tooltip');
  if (!tt || !targetEl || !dayObj) return;
  const pnlParts = [];
  if (Number(dayObj.net_pnl_inr || 0) !== 0) pnlParts.push(`${Number(dayObj.net_pnl_inr) > 0 ? '+' : ''}₹${Number(dayObj.net_pnl_inr).toLocaleString('en-IN', { maximumFractionDigits: 2 })}`);
  if (Number(dayObj.net_pnl_usd || 0) !== 0) pnlParts.push(`${Number(dayObj.net_pnl_usd) > 0 ? '+' : ''}$${Number(dayObj.net_pnl_usd).toFixed(2)}`);
  const pnlStr = pnlParts.length ? pnlParts.join(' • ') : '₹0';
  const wrStr = dayObj.win_rate != null ? `${dayObj.win_rate}% Win` : 'No resolved trades';
  tt.innerHTML = `
    <div style="font-weight:800;color:#fff">${esc(dayObj.date)}</div>
    <div style="font-family:var(--mono);font-size:10.5px;color:${dayObj.wins > dayObj.losses ? '#62d6a5' : dayObj.losses > dayObj.wins ? '#ff7285' : '#ffbb66'}">
      ${dayObj.wins}W / ${dayObj.losses}L${dayObj.breakeven ? ` / ${dayObj.breakeven}BE` : ''} &bull; ${esc(wrStr)}
    </div>
    <div style="font-family:var(--mono);font-size:10.5px;color:#cbd5e1">Net P&amp;L: ${esc(pnlStr)}</div>
    <div style="font-size:10px;color:#94a3bd">Valid: ${dayObj.valid_signals} &bull; Entry Not Hit: ${dayObj.entry_not_hit}</div>
  `;
  tt.style.display = 'grid';
  const rect = targetEl.getBoundingClientRect();
  const ttRect = tt.getBoundingClientRect();
  const left = Math.max(8, Math.min(window.innerWidth - ttRect.width - 8, rect.left + (rect.width / 2) - (ttRect.width / 2)));
  const top = rect.top - ttRect.height - 8 >= 8 ? rect.top - ttRect.height - 8 : rect.bottom + 8;
  tt.style.left = `${Math.round(left)}px`;
  tt.style.top = `${Math.round(top)}px`;
}

function renderInboxDateFilterStrip() {
  const strip = $('#inbox-date-filter-strip');
  if (!strip) return;
  if (!inboxState.selectedDate) {
    strip.style.display = 'none';
    strip.innerHTML = '';
    return;
  }
  strip.style.display = 'flex';
  strip.innerHTML = `
    <span class="muted">Filtered to day:</span>
    <button type="button" id="inbox-clear-date-filter" class="inbox-date-pill" title="Clear date filter">Showing ${esc(inboxState.selectedDate)} &times;</button>
  `;
  $('#inbox-clear-date-filter')?.addEventListener('click', () => {
    inboxState.selectedDate = '';
    renderInboxDateFilterStrip();
    if (inboxState.lastStats) renderInboxStatsPopover(inboxState.lastStats);
    loadInboxMessages(false, true, { userInitiated: true }).catch(() => {});
  });
}

function renderInboxStatsPopover(stats, loading = false) {
  const host = $('#inbox-stats-popover');
  if (!host) return;
  if (!inboxState.statsOpen || !inboxState.selectedChannel) {
    host.style.display = 'none';
    hideInboxHeatmapTooltip();
    return;
  }
  host.style.display = 'grid';
  if (loading && !stats) {
    host.innerHTML = '<div class="muted" style="font-size:12px">Computing channel stats &amp; daily heatmap...</div>';
    return;
  }
  if (!stats) {
    host.innerHTML = '<div class="red" style="font-size:12px">Unable to load channel statistics.</div>';
    return;
  }
  inboxState.lastStats = stats;

  const pnlParts = [];
  if (Number(stats.net_pnl_inr || 0) !== 0) pnlParts.push(`${Number(stats.net_pnl_inr) > 0 ? '+' : ''}₹${Number(stats.net_pnl_inr).toLocaleString('en-IN', { maximumFractionDigits: 2 })}`);
  if (Number(stats.net_pnl_usd || 0) !== 0) pnlParts.push(`${Number(stats.net_pnl_usd) > 0 ? '+' : ''}$${Number(stats.net_pnl_usd).toFixed(2)}`);
  const pnlText = pnlParts.length ? pnlParts.join(' • ') : '₹0';
  const wrColor = stats.win_rate >= 50 ? 'color:#62d6a5' : (stats.resolved_count > 0 ? 'color:#ff7285' : 'color:#94a3bd');
  const daysArr = Array.isArray(stats.daily_heatmap) ? stats.daily_heatmap : [];

  host.innerHTML = `
    <div class="inbox-stats-top">
      <div>
        <strong style="font-size:13px">${esc(stats.channel)} Performance</strong>
        <span class="muted" style="font-size:11px;margin-left:6px">Last ${stats.days} days (IST)</span>
      </div>
      <div style="display:flex;align-items:center;gap:6px">
        <button type="button" id="inbox-stats-refresh" class="ch-btn" style="font-size:11px">Refresh</button>
        <button type="button" id="inbox-stats-close" class="ch-btn" style="font-size:11px">&times;</button>
      </div>
    </div>
    <div class="inbox-stats-grid">
      <div class="inbox-stat-tile">
        <span class="lbl">Success / Win Rate</span>
        <span class="val" style="${wrColor}">${Number(stats.win_rate || 0).toFixed(1)}%</span>
        <span class="sub">${stats.wins_count}W / ${stats.losses_count}L / ${stats.breakeven_count} BE (${stats.resolved_count} res)</span>
      </div>
      <div class="inbox-stat-tile">
        <span class="lbl">Messages vs Valid</span>
        <span class="val">${stats.valid_signals} <span style="font-size:11px;color:#94a3bd">/ ${stats.total_messages}</span></span>
        <span class="sub">Review: ${stats.needs_review_count} &bull; Teaser: ${stats.teaser_linked_count}</span>
      </div>
      <div class="inbox-stat-tile">
        <span class="lbl">Entry Execution</span>
        <span class="val">${stats.entry_hit_count} <span style="font-size:11px;color:#94a3bd">hit</span></span>
        <span class="sub">Not Hit: ${stats.entry_not_hit_count} (${stats.pending_count} pend / ${stats.missed_expired_count} miss)</span>
      </div>
      <div class="inbox-stat-tile">
        <span class="lbl">Targets vs SL</span>
        <span class="val" style="font-size:13px">TP1 ${stats.tp1_hits} &bull; TP2 ${stats.tp2_hits} &bull; TP3 ${stats.tp3_hits}</span>
        <span class="sub">SL Hits: ${stats.sl_hits} &bull; Active: ${stats.active_count}</span>
      </div>
      <div class="inbox-stat-tile">
        <span class="lbl">Net P&amp;L</span>
        <span class="val" style="font-size:13.5px;${(Number(stats.net_pnl_inr || 0) + Number(stats.net_pnl_usd || 0)) >= 0 ? 'color:#62d6a5' : 'color:#ff7285'}">${esc(pnlText)}</span>
        <span class="sub">${stats.duplicates_count} dups &bull; ${stats.unparsed_count} unparsed</span>
      </div>
    </div>
    <div class="inbox-hm-card">
      <div class="inbox-hm-head">
        <span style="font-size:11.5px;font-weight:700;color:#cbd5e1">Day-Wise Win / Loss Heatmap <span class="muted" style="font-weight:500">(click any day to filter chat)</span></span>
        <div class="inbox-hm-ranges">
          ${[30, 60, 90].map(d => `<button type="button" class="inbox-hm-range-btn ${inboxState.statsDays === d ? 'active' : ''}" data-hm-days="${d}">${d}d</button>`).join('')}
        </div>
      </div>
      <div class="inbox-hm-wrap">
        <div class="inbox-hm-grid" id="inbox-hm-grid">
          ${daysArr.map((d, idx) => {
            const col = Math.floor(idx / 7);
            const selCls = inboxState.selectedDate === d.date ? ' is-selected' : '';
            return `<button type="button" class="inbox-hm-day hm-${esc(d.bucket)}${selCls}" style="--col:${col}" data-hm-idx="${idx}" aria-label="${esc(d.date)}: ${d.wins} wins, ${d.losses} losses"></button>`;
          }).join('')}
        </div>
      </div>
      <div class="inbox-hm-legend">
        <span>${daysArr.length ? `${esc(daysArr[0].date)} → ${esc(daysArr[daysArr.length - 1].date)}` : ''}</span>
        <div class="inbox-hm-legend-scale">
          <span>Heavy Loss</span>
          <span class="inbox-hm-legend-dot" style="background:#a62639;border:1px solid #ff7285"></span>
          <span class="inbox-hm-legend-dot" style="background:#5c1922;border:1px solid #a62639"></span>
          <span class="inbox-hm-legend-dot" style="background:#664d2b;border:1px solid #ffbb66"></span>
          <span class="inbox-hm-legend-dot" style="background:#141c31;border:1px solid #1f2c4a"></span>
          <span class="inbox-hm-legend-dot" style="background:#1b4d3e;border:1px solid #2e856e"></span>
          <span class="inbox-hm-legend-dot" style="background:#2e856e;border:1px solid #62d6a5"></span>
          <span>Strong Win</span>
        </div>
      </div>
    </div>
  `;

  $('#inbox-stats-close')?.addEventListener('click', () => {
    inboxState.statsOpen = false;
    renderInboxStatsPopover(null);
    $('#inbox-stats-btn')?.classList.remove('active');
  });
  $('#inbox-stats-refresh')?.addEventListener('click', () => {
    inboxState.statsCache.clear();
    loadInboxChannelStats(true).catch(() => {});
  });
  host.querySelectorAll('[data-hm-days]').forEach(btn => {
    btn.onclick = () => {
      const nextDays = Number(btn.dataset.hmDays || 90);
      if (inboxState.statsDays === nextDays) return;
      inboxState.statsDays = nextDays;
      loadInboxChannelStats(false).catch(() => {});
    };
  });
  host.querySelectorAll('[data-hm-idx]').forEach(btn => {
    const dayObj = daysArr[Number(btn.dataset.hmIdx)];
    if (!dayObj) return;
    btn.addEventListener('mouseenter', () => showInboxHeatmapTooltip(btn, dayObj));
    btn.addEventListener('focus', () => showInboxHeatmapTooltip(btn, dayObj));
    btn.addEventListener('mouseleave', hideInboxHeatmapTooltip);
    btn.addEventListener('blur', hideInboxHeatmapTooltip);
    btn.addEventListener('click', () => {
      showInboxHeatmapTooltip(btn, dayObj);
      inboxState.selectedDate = inboxState.selectedDate === dayObj.date ? '' : dayObj.date;
      inboxState.limit = 200;
      renderInboxDateFilterStrip();
      renderInboxStatsPopover(stats);
      loadInboxMessages(false, true, { userInitiated: true }).catch(() => {});
    });
  });
}

async function loadInboxChannelStats(forceFresh = false) {
  const sel = inboxState.selectedChannel;
  if (!sel) return null;
  const cacheKey = `${sel.category || ''}||${sel.channel}||${inboxState.statsDays}`;
  if (!forceFresh && inboxState.statsCache.has(cacheKey)) {
    const cached = inboxState.statsCache.get(cacheKey);
    renderInboxChatHeader(sel, inboxState.lastHistory || { channel: sel.channel, category: sel.category }, cached);
    if (inboxState.statsOpen) renderInboxStatsPopover(cached, false);
    return cached;
  }
  if (inboxState.statsOpen) renderInboxStatsPopover(inboxState.lastStats, true);
  if (inboxState.statsAbort) {
    try { inboxState.statsAbort.abort(); } catch (_) {}
  }
  const ctrl = new AbortController();
  inboxState.statsAbort = ctrl;
  try {
    const q = new URLSearchParams({
      channel: sel.channel,
      category: sel.category || '',
      days: String(inboxState.statsDays)
    });
    const stats = await api('/api/v1/inbox/channel-stats?' + q.toString(), { signal: ctrl.signal });
    if (ctrl.signal.aborted) return null;
    if (inboxState.statsCache.size >= 24) {
      const oldest = inboxState.statsCache.keys().next().value;
      if (oldest !== undefined) inboxState.statsCache.delete(oldest);
    }
    inboxState.statsCache.set(cacheKey, stats);
    const cur = inboxState.selectedChannel;
    if (!cur || cur.channel !== sel.channel || (cur.category || '') !== (sel.category || '')) return null;
    renderInboxChatHeader(sel, inboxState.lastHistory || { channel: sel.channel, category: sel.category }, stats);
    if (inboxState.statsOpen) renderInboxStatsPopover(stats, false);
    return stats;
  } catch (e) {
    if (e && e.name === 'AbortError') return null;
    if (inboxState.statsOpen) renderInboxStatsPopover(null, false);
    return null;
  }
}

function closeInboxPreview() {
  if (inboxState.previewAbort) {
    try { inboxState.previewAbort.abort(); } catch (_) {}
    inboxState.previewAbort = null;
  }
  destroyChartInstance('inbox');
  inboxState.previewSignalId = null;
  inboxState.previewRawId = null;
  inboxState.previewSignalObj = null;
  $('#inbox-shell')?.classList.remove('has-preview');
  const pane = $('#inbox-preview-pane');
  if (pane) pane.setAttribute('aria-hidden', 'true');
  if ($('#inbox-preview-head')) $('#inbox-preview-head').innerHTML = '';
  if ($('#inbox-preview-body')) $('#inbox-preview-body').innerHTML = '';
  document.querySelectorAll('#inbox-messages .tg-bubble.preview-active').forEach(el => el.classList.remove('preview-active'));
}

function buildInboxPreviewHeaderHtml(s, signalId) {
  const sym = s ? (s.symbol || 'UNPARSED') : `Signal #${signalId}`;
  const optMeta = s && (s.strike_price || s.option_type) ? ` ${s.strike_price || ''} ${s.option_type || ''}` : '';
  const dirClass = s?.direction === 'BUY' ? 'dir-buy' : (s?.direction === 'SELL' ? 'dir-sell' : 'dir-none');
  const dteCls = s?.is_expired_contract ? 'dte-expired' : (s?.is_expiry_day || (s?.dte_days != null && s.dte_days <= 1) ? 'dte-expiry-day' : 'dte-active');
  const vStatus = s?.verification_status || s?.parsing_status || '';
  const vCls = vStatus === 'target_hit' ? 'badge-green' : (vStatus === 'stop_loss_hit' ? 'badge-red' : (vStatus === 'needs_review' ? 'badge-orange' : 'badge-blue'));
  return `
    <div class="inbox-preview-title">
      <h4>${esc(sym)}${esc(optMeta)}</h4>
      ${s?.direction ? `<span class="dir-pill ${dirClass}">${esc(s.direction)}</span>` : ''}
      ${s?.dte_label ? `<span class="dte-pill ${dteCls}">${esc(s.dte_label)}</span>` : ''}
      ${s?.category ? `<span class="cat-pill">${esc(s.category)}</span>` : ''}
      ${vStatus ? `<span class="pill ${vCls}" style="font-size:10.5px;padding:2px 7px">${esc(vStatus)}</span>` : ''}
    </div>
    <div style="display:flex;align-items:center;gap:6px">
      <button type="button" id="inbox-preview-jump" class="ch-btn" title="Open in Signals Management">Jump to Signals &rarr;</button>
      <button type="button" id="inbox-preview-close" class="ch-btn" aria-label="Close preview">&times;</button>
    </div>
  `;
}

function updateInboxPreviewHeaderAndBody(sigObj) {
  if (!sigObj || inboxState.previewSignalId !== sigObj.id) return;
  inboxState.previewSignalObj = sigObj;
  const headEl = $('#inbox-preview-head');
  const bodyEl = $('#inbox-preview-body');
  if (headEl) {
    headEl.innerHTML = buildInboxPreviewHeaderHtml(sigObj, sigObj.id);
    $('#inbox-preview-close')?.addEventListener('click', closeInboxPreview);
    $('#inbox-preview-jump')?.addEventListener('click', () => openSignalInManagement(sigObj.id));
  }
  if (bodyEl) {
    const statusSlot = bodyEl.querySelector('.card-status-slot');
    if (statusSlot) statusSlot.innerHTML = buildCardStatusHtml(sigObj);
    const legsSlot = bodyEl.querySelector('.card-legs-slot');
    if (legsSlot) legsSlot.innerHTML = buildLegsHtml(sigObj);
    const tlSlot = bodyEl.querySelector('.card-timeline-slot');
    if (tlSlot) tlSlot.innerHTML = buildTimelineHtml(sigObj);
    const parsedSlot = bodyEl.querySelector('.card-parsed-slot');
    if (parsedSlot) parsedSlot.innerHTML = buildCardParsedHtml(sigObj);
    const rawSlot = bodyEl.querySelector('.card-raw-slot');
    if (rawSlot) rawSlot.innerHTML = buildCardRawHtml(sigObj);
  }
}

async function openInboxPreview(signalId, opts = {}) {
  const numId = Number(signalId);
  if (!numId) return;
  if (inboxState.previewAbort) {
    try { inboxState.previewAbort.abort(); } catch (_) {}
  }
  destroyChartInstance('inbox');

  inboxState.previewSignalId = numId;
  inboxState.previewRawId = opts.rawId ? Number(opts.rawId) : null;
  const rawRow = opts.rawRow || (opts.rawId != null ? inboxState.rawRowsById.get(String(opts.rawId)) : null);

  $('#inbox-shell')?.classList.add('has-preview');
  const pane = $('#inbox-preview-pane');
  if (pane) pane.setAttribute('aria-hidden', 'false');
  document.querySelectorAll('#inbox-messages .tg-bubble').forEach(el => {
    el.classList.toggle('preview-active', Number(el.dataset.sigId) === numId);
  });

  const headEl = $('#inbox-preview-head');
  const bodyEl = $('#inbox-preview-body');
  if (!headEl || !bodyEl) return;

  const warm = !opts.forceRefresh ? (signalFullCache.get(numId) || lastSignalsData.find(x => x.id === numId && !x.is_lean)) : null;
  headEl.innerHTML = buildInboxPreviewHeaderHtml(warm || rawRow || null, numId);
  $('#inbox-preview-close')?.addEventListener('click', closeInboxPreview);
  $('#inbox-preview-jump')?.addEventListener('click', () => openSignalInManagement(numId));

  function mountPreviewSignal(sigObj) {
    if (inboxState.previewSignalId !== numId || currentView !== 'inbox') return;
    inboxState.previewSignalObj = sigObj;
    headEl.innerHTML = buildInboxPreviewHeaderHtml(sigObj, numId);
    $('#inbox-preview-close')?.addEventListener('click', closeInboxPreview);
    $('#inbox-preview-jump')?.addEventListener('click', () => openSignalInManagement(numId));

    const isTeaser = sigObj.parsing_status === 'teaser_linked' ||
      (sigObj.entry_mode === 'teaser_waiting' && sigObj.entry_price == null && sigObj.stop_loss == null && !(sigObj.targets && sigObj.targets.length));
    const dupReason = String(sigObj.duplicate_reason || rawRow?.duplicate_reason || '');
    const linkedMatch = dupReason.match(/signal\s*#(\d+)/i);
    const linkedId = linkedMatch ? Number(linkedMatch[1]) : null;
    const chartPlaceholder = isTeaser
      ? `<div><strong>No entry / SL / TP yet</strong><div class="muted" style="margin-top:4px">${linkedId ? `This teaser was linked into Signal #${linkedId}.` : 'Awaiting follow-up setup details.'}</div></div>${linkedId ? `<div><button type="button" class="primary" id="inbox-preview-open-linked" style="font-size:12px">Open Linked Signal #${linkedId}</button></div>` : ''}`
      : null;

    bodyEl.innerHTML = buildCardBodyHtml(sigObj, { prefix: 'inbox-', chartPlaceholder });
    if (isTeaser && linkedId) {
      $('#inbox-preview-open-linked')?.addEventListener('click', () => openInboxPreview(linkedId));
    }
    bindCardBodyEvents(bodyEl, numId, {
      prefix: 'inbox-',
      instanceKey: 'inbox',
      chartOpts: {
        idPrefix: 'inbox-',
        instanceKey: 'inbox',
        rootCardEl: bodyEl,
        signalObj: sigObj,
        isOpenCheck: () => inboxState.previewSignalId === numId && currentView === 'inbox',
        onSignalUpdated: updated => updateInboxPreviewHeaderAndBody(updated)
      },
      onSignalUpdated: updated => updateInboxPreviewHeaderAndBody(updated),
      onAfterRefresh: () => {
        inboxState.statsCache.clear();
        if (inboxState.statsOpen) loadInboxChannelStats(true).catch(() => {});
      },
      onAfterMutate: async () => {
        inboxState.messagesCache.clear();
        inboxState.statsCache.clear();
        await refreshInboxView({ quiet: true });
      },
      onDeleted: async () => {
        closeInboxPreview();
        inboxState.messagesCache.clear();
        inboxState.statsCache.clear();
        await refreshInboxView({ quiet: false });
      }
    });
    if (!isTeaser) {
      loadCardChart(numId, {
        idPrefix: 'inbox-',
        instanceKey: 'inbox',
        rootCardEl: bodyEl,
        signalObj: sigObj,
        forceRefresh: false,
        silent: false,
        preserveViewport: true,
        isOpenCheck: () => inboxState.previewSignalId === numId && currentView === 'inbox',
        onSignalUpdated: updated => updateInboxPreviewHeaderAndBody(updated)
      });
    }
  }

  if (warm) {
    mountPreviewSignal(warm);
    return;
  }

  bodyEl.innerHTML = '<div class="inbox-preview-empty-chart">Loading signal card &amp; 1m chart...</div>';
  const ctrl = new AbortController();
  inboxState.previewAbort = ctrl;
  try {
    const qp = new URLSearchParams({
      pnl_basis: sf.pnl_basis || 'tp1',
      entry_mode: sf.entry_mode || 'avg',
      execution_mode: sf.execution_mode || 'standard'
    });
    const full = await api(`/api/v1/signals/${numId}?${qp.toString()}`, { signal: ctrl.signal });
    if (ctrl.signal.aborted || inboxState.previewSignalId !== numId) return;
    if (full && full.id) {
      signalFullCache.set(numId, full);
      mountPreviewSignal(full);
    } else {
      bodyEl.innerHTML = '<div class="inbox-preview-empty-chart red">Signal details unavailable.</div>';
    }
  } catch (e) {
    if (e && e.name === 'AbortError') return;
    bodyEl.innerHTML = `<div class="inbox-preview-empty-chart red">Failed to load preview: ${esc(e.message || String(e))}</div>`;
  }
}

function applyInboxCategoryFilter(preserveSelection = true, autoLoadMessages = true) {
  inboxState.channels = inboxState.category
    ? inboxState.allChannels.filter(c => c.category === inboxState.category)
    : inboxState.allChannels.slice();
  renderInboxCategoryPills();

  const prevSel = inboxState.selectedChannel;
  if (preserveSelection && inboxState.selectedChannel) {
    const stillExists = inboxState.channels.some(c =>
      c.channel === inboxState.selectedChannel.channel && c.category === inboxState.selectedChannel.category
    );
    if (!stillExists) inboxState.selectedChannel = null;
  }

  let selectionChanged = false;
  if (!inboxState.selectedChannel && inboxState.channels.length && window.innerWidth > 760) {
    const first = inboxState.channels[0];
    inboxState.selectedChannel = { channel: first.channel, category: first.category };
    inboxState.limit = 50;
    inboxState.messageSearch = '';
    inboxState.selectedDate = '';
    selectionChanged = true;
  } else if (prevSel && !inboxState.selectedChannel) {
    selectionChanged = true;
  }

  renderInboxChannelList();

  if (!inboxState.selectedChannel) {
    closeInboxPreview();
    inboxState.statsOpen = false;
    renderInboxStatsPopover(null);
    renderInboxDateFilterStrip();
    if ($('#inbox-chat-header')) {
      $('#inbox-chat-header').dataset.channelKey = '';
      $('#inbox-chat-header').innerHTML = '<div class="inbox-chat-empty-head"><span class="muted">Select a channel to open message history</span></div>';
    }
    if ($('#inbox-messages')) {
      $('#inbox-messages').dataset.renderedKey = '';
      $('#inbox-messages').innerHTML = '<div class="inbox-empty-state"><div class="inbox-empty-icon">&#128172;</div><h3>Telegram-Style Channel Inbox</h3><p class="muted">Pick any category and channel on the left to inspect every received signal, copy raw text in one click, and cross-check the Parsed Summary box.</p></div>';
    }
    return false;
  }

  if (autoLoadMessages && (selectionChanged || !inboxState.lastHistory ||
      inboxState.lastHistory.channel !== inboxState.selectedChannel.channel ||
      inboxState.lastHistory.category !== inboxState.selectedChannel.category)) {
    if (selectionChanged) closeInboxPreview();
    const chObj = inboxState.channels.find(c =>
      c.channel === inboxState.selectedChannel.channel && c.category === inboxState.selectedChannel.category
    );
    if (chObj) {
      renderInboxChatHeader(inboxState.selectedChannel, {
        channel: chObj.channel,
        category: chObj.category,
        total_count: chObj.total_messages,
        parsed_count: chObj.parsed_count,
        needs_review_count: chObj.needs_review_count,
        win_rate: chObj.win_rate,
      });
    }
    loadInboxMessages(true, false, { userInitiated: true }).catch(() => {});
    if (inboxState.statsOpen) loadInboxChannelStats(false).catch(() => {});
    return true;
  }
  return false;
}

function renderInboxCategoryPills() {
  const host = $('#inbox-category-pills');
  if (!host) return;
  const totalAll = inboxState.categories.reduce((acc, c) => acc + Number(c.value || 0), 0);
  host.innerHTML = [
    `<button type="button" class="inbox-cat-pill ${inboxState.category === '' ? 'active' : ''}" data-ib-cat="">All <span>${totalAll}</span></button>`,
    ...inboxState.categories.map(c =>
      `<button type="button" class="inbox-cat-pill ${inboxState.category === c.name ? 'active' : ''}" data-ib-cat="${esc(c.name)}">${esc(c.name)} <span>${Number(c.value || 0)}</span></button>`
    )
  ].join('');
  host.querySelectorAll('[data-ib-cat]').forEach(btn => {
    btn.onclick = () => {
      const nextCat = btn.dataset.ibCat || '';
      if (inboxState.category === nextCat) return;
      inboxState.category = nextCat;
      if (inboxState.allChannels.length) {
        applyInboxCategoryFilter(true, true);
      } else {
        loadInboxChannels(true, true).catch(() => {});
      }
    };
  });
}

function renderInboxChannelList() {
  const host = $('#inbox-channel-list');
  if (!host) return;
  const q = inboxState.channelSearch.trim().toLowerCase();
  const list = q
    ? inboxState.channels.filter(c => c.channel.toLowerCase().includes(q) || c.category.toLowerCase().includes(q))
    : inboxState.channels;

  if ($('#inbox-channel-count')) {
    $('#inbox-channel-count').textContent = `${list.length} chat${list.length === 1 ? '' : 's'}`;
  }

  if (!list.length) {
    host.innerHTML = '<p class="muted" style="padding:16px;font-size:12px">No channels match this category or search.</p>';
    return;
  }

  host.innerHTML = list.map((c, idx) => {
    const isSel = inboxState.selectedChannel &&
      inboxState.selectedChannel.channel === c.channel &&
      inboxState.selectedChannel.category === c.category;
    const preview = String(c.last_message || '').replace(/\s+/g, ' ').trim().slice(0, 72) || '(empty message)';
    const wrPill = c.win_rate != null
      ? `<span class="inbox-wr-pill ${Number(c.win_rate) < 50 ? 'low' : ''}">${Number(c.win_rate).toFixed(0)}% W</span>`
      : '';
    return `<button type="button" class="inbox-ch-row ${isSel ? 'active' : ''}" data-ib-ch-idx="${idx}">
      <div class="inbox-avatar" style="background:${channelAvatarColor(c.channel)}">${esc(channelInitials(c.channel))}</div>
      <div class="inbox-ch-meta">
        <div class="inbox-ch-top">
          <span class="inbox-ch-name">${esc(c.channel)}</span>
          <span class="inbox-ch-time">${esc(fmtShortTime(c.last_time))}</span>
        </div>
        <div class="inbox-ch-preview">${esc(preview)}</div>
        <div class="inbox-ch-badges">
          <span class="inbox-mini-tag">${esc(c.category)}</span>
          <span class="inbox-cnt-pill">${Number(c.total_messages || 0)} msgs</span>
          ${wrPill}
          ${c.needs_review_count > 0 ? `<span class="inbox-rev-pill">${c.needs_review_count} review</span>` : ''}
        </div>
      </div>
    </button>`;
  }).join('');

  host.querySelectorAll('[data-ib-ch-idx]').forEach(btn => {
    btn.onclick = () => {
      const ch = list[+btn.dataset.ibChIdx];
      if (!ch) return;
      closeInboxPreview();
      inboxState.selectedChannel = { channel: ch.channel, category: ch.category };
      inboxState.limit = 50;
      inboxState.messageSearch = '';
      inboxState.selectedDate = '';
      renderInboxDateFilterStrip();
      renderInboxChannelList();
      renderInboxChatHeader(inboxState.selectedChannel, {
        channel: ch.channel,
        category: ch.category,
        total_count: ch.total_messages,
        parsed_count: ch.parsed_count,
        needs_review_count: ch.needs_review_count,
        win_rate: ch.win_rate,
      });
      $('#inbox-shell')?.classList.add('mobile-chat-open');
      loadInboxMessages(true, false, { userInitiated: true }).catch(() => {});
      if (inboxState.statsOpen) loadInboxChannelStats(false).catch(() => {});
    };
  });
}

function renderInboxChatHeader(sel, data, stats = null) {
  const headHost = $('#inbox-chat-header');
  if (!headHost || !sel) return;
  const chKey = `${sel.category || ''}||${sel.channel}`;
  const chObj = inboxState.channels.find(c => c.channel === sel.channel && c.category === sel.category);
  const winRateVal = stats?.win_rate ?? data?.win_rate ?? chObj?.win_rate ?? null;
  const validVal = stats?.valid_signals ?? data?.parsed_count ?? chObj?.parsed_count ?? 0;

  const statsHtml = `
    <span class="inbox-mini-tag">${esc((data && data.category) || sel.category)}</span>
    <span>Total: <b>${Number((data && data.total_count) || 0)}</b></span>
    <span>Parsed: <b class="green">${Number((data && data.parsed_count) || 0)}</b></span>
    ${(data && data.needs_review_count > 0) ? `<span>Review: <b class="amber">${data.needs_review_count}</b></span>` : ''}
  `;
  const shortcutChipHtml = `
    <span>&#x1F4CA; Stats</span>
    <span class="inbox-stats-chip ${winRateVal != null ? (Number(winRateVal) >= 50 ? 'win' : 'loss') : ''}">${winRateVal != null ? `${Number(winRateVal).toFixed(1)}% Win` : '—% Win'}</span>
    <span class="inbox-stats-chip">${Number(validVal)} Valid</span>
  `;

  if (headHost.dataset.channelKey === chKey && $('#inbox-chat-stats')) {
    $('#inbox-chat-stats').innerHTML = statsHtml;
    const statsBtn = $('#inbox-stats-btn');
    if (statsBtn) {
      statsBtn.innerHTML = shortcutChipHtml;
      statsBtn.classList.toggle('active', inboxState.statsOpen);
    }
    return;
  }

  headHost.dataset.channelKey = chKey;
  headHost.innerHTML = `
    <div class="inbox-chat-head-left">
      <button type="button" id="inbox-mobile-back" class="ch-btn inbox-back-btn">&larr; Chats</button>
      <div class="inbox-avatar" style="background:${channelAvatarColor(sel.channel)};width:36px;height:36px;font-size:12px">${esc(channelInitials(sel.channel))}</div>
      <div class="inbox-chat-head-title">
        <h3>${esc((data && data.channel) || sel.channel)}</h3>
        <div id="inbox-chat-stats" class="inbox-chat-stats">${statsHtml}</div>
      </div>
    </div>
    <div class="inbox-chat-head-right">
      <button type="button" id="inbox-stats-btn" class="inbox-stats-btn ${inboxState.statsOpen ? 'active' : ''}" title="Channel success metrics &amp; daily heatmap">${shortcutChipHtml}</button>
      <input id="inbox-msg-search" class="inbox-chat-search" type="search" placeholder="Search in chat..." value="${esc(inboxState.messageSearch)}">
      <button type="button" id="inbox-chat-refresh" class="ch-btn">Refresh</button>
    </div>
  `;

  $('#inbox-mobile-back')?.addEventListener('click', () => {
    $('#inbox-shell')?.classList.remove('mobile-chat-open');
  });
  $('#inbox-stats-btn')?.addEventListener('click', () => {
    inboxState.statsOpen = !inboxState.statsOpen;
    $('#inbox-stats-btn')?.classList.toggle('active', inboxState.statsOpen);
    if (inboxState.statsOpen) {
      loadInboxChannelStats(false).catch(() => {});
    } else {
      renderInboxStatsPopover(null);
    }
  });
  $('#inbox-chat-refresh')?.addEventListener('click', () => {
    loadInboxMessages(false, true, { userInitiated: true }).catch(() => {});
    if (inboxState.statsOpen) loadInboxChannelStats(true).catch(() => {});
  });
  let searchTimer = null;
  $('#inbox-msg-search')?.addEventListener('input', ev => {
    inboxState.messageSearch = ev.target.value;
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => loadInboxMessages(false, true, { userInitiated: true }).catch(() => {}), 260);
  });
}

async function loadInboxChannels(preserveSelection = true, forceNetwork = false, opts = {}) {
  const quiet = Boolean(opts.quiet);
  const listHost = $('#inbox-channel-list');
  const hadCached = inboxState.allChannels.length > 0;

  // Render cached channels immediately (0ms) when returning to Channel Inbox
  if (hadCached && !quiet) {
    applyInboxCategoryFilter(preserveSelection, false);
    if (!forceNetwork && inboxState.selectedChannel) {
      loadInboxMessages(false, false, { quiet: true }).catch(() => {});
    }
  } else if (!hadCached && listHost) {
    listHost.innerHTML = '<p class="muted" style="padding:16px;font-size:12px">Loading channels…</p>';
  }

  if (inboxState.channelsAbort) {
    try { inboxState.channelsAbort.abort(); } catch (_) {}
  }
  const ctrl = new AbortController();
  inboxState.channelsAbort = ctrl;

  try {
    // Always fetch full channel list once so switching categories is 0ms local
    const data = await api('/api/v1/inbox/channels', { signal: ctrl.signal });
    if (ctrl.signal.aborted) return;
    inboxState.categories = data.categories || [];
    inboxState.allChannels = data.channels || [];
    const triggeredMessages = applyInboxCategoryFilter(preserveSelection, !hadCached);
    if (forceNetwork && inboxState.selectedChannel && !triggeredMessages && !(quiet && inboxState.inFlightUserSwitch)) {
      await loadInboxMessages(false, true, { quiet });
    }
    if (inboxState.statsOpen && inboxState.selectedChannel) {
      loadInboxChannelStats(forceNetwork).catch(() => {});
    }
  } catch (e) {
    if (e && e.name === 'AbortError') return;
    if (!hadCached && listHost) {
      listHost.innerHTML = `<p class="red" style="padding:14px;font-size:12px">Failed to load channels: ${esc(e.message || String(e))}</p>`;
    }
  }
}

function renderInboxMessagesUi(data, sel, scrollToBottom, renderedKey) {
  const headHost = $('#inbox-chat-header');
  const msgHost = $('#inbox-messages');
  if (!headHost || !msgHost) return;

  inboxState.lastHistory = data;
  const msgs = data.messages || [];
  inboxState.rawMessagesById.clear();
  inboxState.rawRowsById.clear();
  msgs.forEach(m => {
    inboxState.rawMessagesById.set(String(m.id), m.message || '');
    inboxState.rawRowsById.set(String(m.id), m);
  });

  renderInboxChatHeader(sel, data, inboxState.lastStats);
  renderInboxDateFilterStrip();

  msgHost.dataset.renderedKey = renderedKey;
  if (!msgs.length) {
    const emptyMsg = inboxState.selectedDate
      ? `No messages recorded on ${inboxState.selectedDate}.`
      : (inboxState.messageSearch ? 'No messages match your search in this channel.' : 'No messages recorded for this channel yet.');
    msgHost.innerHTML = `<div class="inbox-empty-state"><p class="muted">${esc(emptyMsg)}</p></div>`;
    return;
  }

  let html = '';
  if (data.has_more && inboxState.limit < 1000) {
    html += `<div class="inbox-load-more-wrap"><button type="button" id="inbox-load-more" class="ch-btn">Load older messages (showing latest ${msgs.length} of ${data.total_count})</button></div>`;
  }

  let lastDay = '';
  for (const m of msgs) {
    const ts = m.notification_time || m.received_at;
    const dayLbl = fmtInboxDayLabel(ts);
    if (dayLbl !== lastDay) {
      html += `<div class="inbox-date-divider">${esc(dayLbl)}</div>`;
      lastDay = dayLbl;
    }

    const pStatus = m.parsing_status || 'unparsed';
    const isReview = pStatus === 'needs_review' || m.manual_review_status === 'required';
    const isParsed = pStatus === 'parsed' || pStatus === 'manually_corrected';
    const boxCls = isReview ? 'st-review' : (isParsed ? 'st-parsed' : 'st-unparsed');
    const summary = formatParsedSummaryLine(m);
    const vStatus = m.verification_status || '';
    const vCls = vStatus === 'target_hit' ? 'v-tp' : (vStatus === 'stop_loss_hit' ? 'v-sl' : (vStatus === 'pending' ? 'v-pend' : ''));
    const dupTag = m.is_duplicate ? '<span class="inbox-mini-tag">Duplicate</span>' : (String(m.duplicate_reason || '').startsWith('signal_update:') ? '<span class="inbox-mini-tag">Update</span>' : '');
    const isActivePreview = m.signal_id && Number(inboxState.previewSignalId) === Number(m.signal_id);

    html += `
      <div class="tg-bubble${isActivePreview ? ' preview-active' : ''}" data-sig-id="${esc(m.signal_id || '')}">
        <div class="tg-bubble-head">
          <div class="tg-bubble-meta">
            <span>#${esc(m.id)}</span>
            <span>${esc(fmtInboxClock(ts))}</span>
            ${dupTag}
          </div>
          <button type="button" class="tg-copy-btn" data-copy-raw="${esc(m.id)}">Copy</button>
        </div>
        <pre class="tg-raw-text">${esc(m.message || '')}</pre>
        <div class="tg-parsed-box ${boxCls}">
          <div class="tg-parsed-head">
            <div class="tg-parsed-tags">
              <span class="tg-parsed-lbl">Parsed Summary</span>
              <span class="parse-pill ${isParsed ? 'p-ok' : 'p-warn'}">${esc(pStatus)}</span>
              ${vStatus ? `<span class="tg-ver-pill ${vCls}">${esc(vStatus)}</span>` : ''}
            </div>
            <div class="tg-parsed-actions">
              ${m.signal_id ? `<button type="button" class="ch-btn" data-ib-preview="${m.signal_id}" data-ib-raw="${m.id}">Preview</button><button type="button" class="ch-btn" data-ib-review="${m.signal_id}">Quick Review</button><button type="button" class="ch-btn" data-ib-sig="${m.signal_id}">#${m.signal_id}</button>` : ''}
            </div>
          </div>
          <div class="tg-parsed-summary">${esc(summary)}</div>
        </div>
      </div>
    `;
  }

  msgHost.innerHTML = html;

  $('#inbox-load-more')?.addEventListener('click', () => {
    inboxState.limit = Math.min(1000, inboxState.limit + 100);
    loadInboxMessages(false, true).catch(() => {});
  });

  msgHost.querySelectorAll('[data-copy-raw]').forEach(btn => {
    btn.onclick = async () => {
      const raw = inboxState.rawMessagesById.get(String(btn.dataset.copyRaw)) || '';
      const ok = await copyTextWithFallback(raw);
      btn.textContent = ok ? 'Copied ✓' : 'Copy failed';
      if (ok) btn.classList.add('copied');
      setTimeout(() => {
        btn.textContent = 'Copy';
        btn.classList.remove('copied');
      }, 1500);
    };
  });

  msgHost.querySelectorAll('[data-ib-preview]').forEach(btn => {
    btn.onclick = () => {
      const sid = +btn.dataset.ibPreview;
      if (inboxState.previewSignalId === sid) {
        closeInboxPreview();
      } else {
        openInboxPreview(sid, { rawId: btn.dataset.ibRaw });
      }
    };
  });
  msgHost.querySelectorAll('[data-ib-review]').forEach(btn => {
    btn.onclick = () => reviewParse(+btn.dataset.ibReview);
  });
  msgHost.querySelectorAll('[data-ib-sig]').forEach(btn => {
    btn.onclick = () => openSignalInManagement(+btn.dataset.ibSig);
  });

  if (scrollToBottom) {
    msgHost.scrollTop = msgHost.scrollHeight;
  }
}

async function loadInboxMessages(scrollToBottom = false, forceFresh = false, opts = {}) {
  const sel = inboxState.selectedChannel;
  const headHost = $('#inbox-chat-header');
  const msgHost = $('#inbox-messages');
  if (!sel || !headHost || !msgHost) return;

  const userInitiated = Boolean(opts.userInitiated);
  const quiet = Boolean(opts.quiet);

  // Never let a background WebSocket refresh abort a user-initiated channel switch
  if (quiet && inboxState.inFlightUserSwitch) return;

  const trimmedSearch = inboxState.messageSearch.trim();
  const dateFilter = inboxState.selectedDate || '';
  const cacheKey = `${sel.category || ''}||${sel.channel}||${inboxState.limit}||${trimmedSearch}||${dateFilter}`;
  const cached = inboxState.messagesCache.get(cacheKey) || null;

  if (cached && (!forceFresh || quiet)) {
    renderInboxMessagesUi(cached, sel, scrollToBottom && !quiet, cacheKey);
  } else if (!quiet && msgHost.dataset.renderedKey !== cacheKey) {
    msgHost.innerHTML = '<div class="inbox-empty-state"><p class="muted">Loading messages…</p></div>';
  }

  if (inboxState.messagesAbort) {
    try { inboxState.messagesAbort.abort(); } catch (_) {}
  }
  const ctrl = new AbortController();
  inboxState.messagesAbort = ctrl;
  if (userInitiated) inboxState.inFlightUserSwitch = true;

  const q = new URLSearchParams({
    channel: sel.channel,
    category: sel.category || '',
    limit: String(inboxState.limit)
  });
  if (trimmedSearch) q.set('search', trimmedSearch);
  if (dateFilter) q.set('date', dateFilter);

  let data;
  try {
    data = await api('/api/v1/inbox/messages?' + q, { signal: ctrl.signal });
  } catch (e) {
    if (e && e.name === 'AbortError') return;
    if (!cached && !quiet) {
      msgHost.innerHTML = `<div class="inbox-empty-state"><p class="red">Failed to load messages: ${esc(e.message || String(e))}</p></div>`;
    }
    return;
  } finally {
    if (userInitiated && inboxState.messagesAbort === ctrl) {
      inboxState.inFlightUserSwitch = false;
    }
  }
  if (ctrl.signal.aborted) return;

  // Guard against channel switch while request was in flight
  const cur = inboxState.selectedChannel;
  if (!cur || cur.channel !== sel.channel || (cur.category || '') !== (sel.category || '')) {
    return;
  }

  if (inboxState.messagesCache.size >= 40) {
    const oldestKey = inboxState.messagesCache.keys().next().value;
    if (oldestKey !== undefined) inboxState.messagesCache.delete(oldestKey);
  }
  inboxState.messagesCache.set(cacheKey, data);

  renderInboxMessagesUi(data, sel, scrollToBottom && !cached, cacheKey);
}

async function loadInboxView() {
  await loadInboxChannels(true, false, { quiet: false });
}

async function refreshInboxView(opts = {}) {
  const quiet = Boolean(opts.quiet);
  if (!quiet) {
    inboxState.messagesCache.clear();
    inboxState.statsCache.clear();
  } else {
    inboxState.statsCache.clear();
  }
  await loadInboxChannels(true, true, { quiet });
}

$('#inbox-channel-search')?.addEventListener('input', ev => {
  inboxState.channelSearch = ev.target.value;
  renderInboxChannelList();
});
$('#inbox-refresh-btn')?.addEventListener('click', () => refreshInboxView({ quiet: false }).catch(() => {}));

function renderActiveFilterChips() {
  const chips = [];
  if (sf.group_id) {
    const gObj = signalGroupsCache.find(g => String(g.id) === String(sf.group_id))
      || (cgState.groups || []).find(g => String(g.id) === String(sf.group_id));
    chips.push({ lbl: `Group: ${gObj ? gObj.name : '#' + sf.group_id}`, clear: () => { sf.group_id = ''; } });
  }
  if (sf.channel) chips.push({ lbl: `Channel: ${sf.channel}`, clear: () => { sf.channel = ''; } });
  if (sf.status) chips.push({ lbl: `Status: ${sf.status}`, clear: () => { sf.status = ''; } });
  if (sf.tp_filter) chips.push({ lbl: `TP: ${sf.tp_filter}`, clear: () => { sf.tp_filter = ''; } });
  if (sf.date_from) chips.push({ lbl: `From: ${sf.date_from}`, clear: () => { sf.date_from = ''; } });
  if (sf.date_to) chips.push({ lbl: `To: ${sf.date_to}`, clear: () => { sf.date_to = ''; } });
  if (sf.notification_filter && sf.notification_filter !== 'primary') chips.push({ lbl: `Type: ${sf.notification_filter}`, clear: () => { sf.notification_filter = 'primary'; } });
  if (sf.pnl_basis && sf.pnl_basis !== 'tp1') chips.push({ lbl: `Basis: ${sf.pnl_basis.toUpperCase()}`, clear: () => { sf.pnl_basis = 'tp1'; } });
  if (sf.entry_mode && sf.entry_mode !== 'combined') chips.push({ lbl: `Entry: ${sf.entry_mode === 'avg' ? 'AVG' : sf.entry_mode.toUpperCase()}`, clear: () => { sf.entry_mode = 'combined'; } });
  if (sf.execution_mode && sf.execution_mode !== 'standard') chips.push({ lbl: `Mode: ${sf.execution_mode === 'breakeven_strict_manual' ? 'Strict Manual BE' : 'BE + Re-Entry'}`, clear: () => { sf.execution_mode = 'standard'; } });

  const badge = $('#active-filter-badge');
  const toggleBtn = $('#toggle-signal-filters');
  const resetBtn = $('#clear-signal-filters');
  if (badge) {
    badge.textContent = String(chips.length);
    badge.style.display = chips.length ? 'inline-flex' : 'none';
  }
  if (toggleBtn) toggleBtn.classList.toggle('has-active', chips.length > 0);
  if (resetBtn) resetBtn.style.display = (chips.length > 0 || sf.category || signalSearchQuery) ? 'inline-block' : 'none';

  const host = $('#active-filter-chips');
  if (!host) return;
  host.innerHTML = chips.map((c, idx) => `<button type="button" class="active-chip" data-clear-chip="${idx}">${esc(c.lbl)} &times;</button>`).join('');
  host.querySelectorAll('[data-clear-chip]').forEach(btn => {
    btn.onclick = () => { chips[+btn.dataset.clearChip].clear(); loadSignals(); };
  });
}

function renderSignalsPaginationBar() {
  const bar = $('#signals-pagination-bar');
  const statusEl = $('#signals-page-status');
  const loadMoreBtn = $('#signals-load-more-btn');
  const loadAllBtn = $('#signals-load-all-btn');
  if (!bar) return;

  const shown = lastSignalsData.length;
  const total = Math.max(signalsTotalCount, shown);
  if (total === 0) {
    bar.style.display = 'none';
    return;
  }
  bar.style.display = 'flex';
  if (statusEl) {
    statusEl.textContent = signalsHasMore
      ? `Showing ${shown.toLocaleString()} of ${total.toLocaleString()} signals`
      : `Showing all ${total.toLocaleString()} signal${total === 1 ? '' : 's'}`;
  }
  const remaining = Math.max(0, total - shown);
  if (loadMoreBtn) {
    loadMoreBtn.style.display = signalsHasMore ? 'inline-flex' : 'none';
    const nextStep = Math.min(SIGNALS_PAGE_SIZE, remaining);
    loadMoreBtn.textContent = `Load ${nextStep} More`;
    loadMoreBtn.onclick = () => busy(loadMoreBtn, 'Loading...', () => loadSignals({ append: true, skipChartRefresh: true }));
  }
  if (loadAllBtn) {
    loadAllBtn.style.display = (signalsHasMore && remaining > SIGNALS_PAGE_SIZE) ? 'inline-flex' : 'none';
    loadAllBtn.textContent = `Load All (${total.toLocaleString()})`;
    loadAllBtn.onclick = () => busy(loadAllBtn, 'Loading all...', () => loadSignals({ append: true, loadAll: true, skipChartRefresh: true }));
  }
}

function applySignalFiltersMeta(f) {
  if (!f) return;
  signalGroupsCache = Array.isArray(f.groups) ? f.groups : [];
  const groupsSig = signalGroupsCache.map(g => `${g.id}:${g.name}:${g.member_count ?? g.channel_count ?? 0}`).join(',');
  const filtersSig = `${sf.category}|${sf.group_id}|${(f.categories || []).join(',')}|${(f.channels || []).join(',')}|${groupsSig}`;
  if (filtersSig !== lastFiltersSignature) {
    lastFiltersSignature = filtersSig;
    const catButtons = [
      `<button class="category-filter ${sf.category === '' ? 'active' : ''}" data-cat="">All Categories</button>`,
      ...(f.categories || []).map(c => `<button class="category-filter ${c === sf.category ? 'active' : ''}" data-cat="${esc(c)}">${esc(c)}</button>`)
    ];
    $('#category-filters').innerHTML = catButtons.join('');
    const gfHost = $('#group-filters');
    if (gfHost) {
      if (signalGroupsCache.length > 0) {
        gfHost.style.display = 'flex';
        const groupButtons = [
          `<button class="category-filter ${sf.group_id === '' ? 'active' : ''}" data-sig-group="">All Groups</button>`,
          ...signalGroupsCache.map(g => `<button class="category-filter ${String(g.id) === String(sf.group_id) ? 'active' : ''}" data-sig-group="${esc(g.id)}">${esc(g.name)} (${esc(g.member_count ?? (g.channels || []).length ?? 0)})</button>`)
        ];
        gfHost.innerHTML = groupButtons.join('');
        gfHost.querySelectorAll('[data-sig-group]').forEach(b => {
          b.onclick = () => {
            const val = b.dataset.sigGroup || '';
            sf.group_id = (val && String(sf.group_id) === String(val)) ? '' : val;
            gfHost.querySelectorAll('[data-sig-group]').forEach(btn => {
              btn.classList.toggle('active', String(btn.dataset.sigGroup || '') === String(sf.group_id || ''));
            });
            loadSignals();
          };
        });
      } else {
        gfHost.style.display = 'none';
        gfHost.innerHTML = '';
      }
    }
    const gSel = $('#group-filter');
    if (gSel) {
      gSel.innerHTML = '<option value="">All groups</option>' +
        signalGroupsCache.map(g => `<option value="${esc(g.id)}">${esc(g.name)} (${esc(g.member_count ?? (g.channels || []).length ?? 0)} ch)</option>`).join('');
    }
    let s = $('#channel-filter');
    s.innerHTML = '<option value="">All channels</option>' + (f.channels || []).map(c => `<option>${esc(c)}</option>`).join('');
    document.querySelectorAll('[data-cat]').forEach(b => b.onclick = () => {
      sf.category = b.dataset.cat;
      sf.channel = '';
      document.querySelectorAll('[data-cat]').forEach(btn => {
        btn.classList.toggle('active', (btn.dataset.cat || '') === (sf.category || ''));
      });
      loadSignals();
    });
  }
  if ($('#group-filter')) $('#group-filter').value = String(sf.group_id || '');
  $('#channel-filter').value = sf.channel;
  $('#verification-filter').value = sf.status;
  if ($('#tp-filter')) $('#tp-filter').value = sf.tp_filter;
  if ($('#pnl-basis-filter')) $('#pnl-basis-filter').value = sf.pnl_basis;
  if ($('#entry-mode-filter')) $('#entry-mode-filter').value = sf.entry_mode;
  if ($('#execution-mode-filter')) $('#execution-mode-filter').value = sf.execution_mode;
  if ($('#signal-date-from')) $('#signal-date-from').value = sf.date_from;
  if ($('#signal-date-to')) $('#signal-date-to').value = sf.date_to;
  $('#notification-type-filter').value = sf.notification_filter;
  renderActiveFilterChips();
}

function renderSignalsPnlSummary(summary) {
  const sumHost = $('#signals-pnl-summary');
  if (!sumHost || !summary) return;
  const execMode = summary.execution_mode || sf.execution_mode || 'standard';
  const loadedCount = lastSignalsData.length;
  const sumSig = `${summary.basis}|${summary.entry_mode}|${execMode}|${loadedCount}|${summary.total_signals}|${summary.win_rate}|${summary.tp1_hits}|${summary.tp2_hits}|${summary.tp3_hits}|${summary.tp_then_sl_hits}|${summary.sl_only_hits}|${summary.active_monitoring}|${summary.breakeven_cycles || 0}|${summary.avg_breakeven_confidence ?? ''}|${summary.pnl_inr}|${summary.pnl_usd}|${summary.avg_entry_pnl_inr}|${summary.avg_entry_pnl_usd}`;
  if (sumSig === lastSummarySignature) return;
  lastSummarySignature = sumSig;
  const basisLbl = { tp1: 'TP1', tp2: 'TP2', tp3: 'TP3', highest_tp: 'Best TP' }[summary.basis] || 'TP1';
  const entryLbl = { combined: 'Default', avg: 'Avg Entry', entry1: 'Entry 1', entry2: 'Entry 2' }[summary.entry_mode] || 'Default';
  const execLbl = { standard: 'Standard', breakeven: 'BE + Re-Entry', breakeven_strict_manual: 'Strict Manual BE' }[execMode] || 'Standard';
  const inrCls = Number(summary.pnl_inr || 0) >= 0 ? 'green-txt' : 'red';
  const usdCls = Number(summary.pnl_usd || 0) >= 0 ? 'green-txt' : 'red';
  const avgParts = [
    Number(summary.avg_entry_pnl_inr || 0) !== 0 ? fmtPnl(summary.avg_entry_pnl_inr, 'INR') : null,
    Number(summary.avg_entry_pnl_usd || 0) !== 0 ? fmtPnl(summary.avg_entry_pnl_usd, 'USD') : null
  ].filter(Boolean).join(' / ');
  const e1Parts = [
    Number(summary.entry1_pnl_inr || 0) !== 0 ? fmtPnl(summary.entry1_pnl_inr, 'INR') : null,
    Number(summary.entry1_pnl_usd || 0) !== 0 ? fmtPnl(summary.entry1_pnl_usd, 'USD') : null
  ].filter(Boolean).join(' / ');
  const e2Parts = [
    Number(summary.entry2_pnl_inr || 0) !== 0 ? fmtPnl(summary.entry2_pnl_inr, 'INR') : null,
    Number(summary.entry2_pnl_usd || 0) !== 0 ? fmtPnl(summary.entry2_pnl_usd, 'USD') : null
  ].filter(Boolean).join(' / ');
  const sigCountHtml = signalsHasMore
    ? `<span><b>${esc(loadedCount)}</b> / <b>${esc(summary.total_signals)}</b> sigs</span>`
    : `<span><b>${esc(summary.total_signals)}</b> sigs</span>`;
  sumHost.innerHTML = `
    <div class="pnl-summary-metrics">
      ${sigCountHtml}
      <span>Win <b class="${Number(summary.win_rate) >= 50 ? 'green-txt' : ''}">${esc(summary.win_rate)}%</b></span>
      <button type="button" id="cycle-entry-mode-btn" class="basis-cycle-pill">Entry: ${esc(entryLbl)} &#x21BB;</button>
      <button type="button" id="cycle-pnl-basis-btn" class="basis-cycle-pill">Basis: ${esc(basisLbl)} &#x21BB;</button>
      <button type="button" id="cycle-execution-mode-btn" class="basis-cycle-pill">${esc(execLbl)} &#x21BB;</button>
      <span>TP1:<b>${esc(summary.tp1_hits)}</b></span>
      <span>TP2:<b>${esc(summary.tp2_hits)}</b></span>
      <span>TP3:<b>${esc(summary.tp3_hits)}</b></span>
      <span>TP→SL:<b>${esc(summary.tp_then_sl_hits)}</b></span>
      <span>SL:<b>${esc(summary.sl_only_hits)}</b></span>
      <span>Active:<b>${esc(summary.active_monitoring)}</b></span>
      ${Number(summary.breakeven_cycles || 0) > 0 ? `<span>BE:<b>${esc(summary.breakeven_cycles)}</b>${summary.avg_breakeven_confidence != null ? ` (${esc(summary.breakeven_confidence_tier || '')} ${esc(summary.avg_breakeven_confidence)})` : ''}</span>` : ''}
      ${avgParts ? `<span class="muted">Avg: <b>${esc(avgParts)}</b></span>` : ''}
      ${e1Parts ? `<span class="muted">E1: <b>${esc(e1Parts)}</b></span>` : ''}
      ${e2Parts ? `<span class="muted">E2: <b>${esc(e2Parts)}</b></span>` : ''}
    </div>
    <div class="pnl-summary-totals">
      <span class="${inrCls}">${esc(fmtPnl(summary.pnl_inr, 'INR'))}</span>
      ${Number(summary.pnl_usd || 0) !== 0 ? `<span class="${usdCls}">${esc(fmtPnl(summary.pnl_usd, 'USD'))}</span>` : ''}
    </div>`;
  const cycleEntryBtn = $('#cycle-entry-mode-btn');
  if (cycleEntryBtn) {
    cycleEntryBtn.onclick = () => {
      const order = ['combined', 'avg', 'entry1', 'entry2'];
      sf.entry_mode = order[(order.indexOf(sf.entry_mode) + 1) % order.length];
      loadSignals();
    };
  }
  const cycleBtn = $('#cycle-pnl-basis-btn');
  if (cycleBtn) {
    cycleBtn.onclick = () => {
      const order = ['tp1', 'tp2', 'tp3', 'highest_tp'];
      sf.pnl_basis = order[(order.indexOf(sf.pnl_basis) + 1) % order.length];
      loadSignals();
    };
  }
  const cycleExecBtn = $('#cycle-execution-mode-btn');
  if (cycleExecBtn) {
    cycleExecBtn.onclick = () => {
      const order = ['standard', 'breakeven', 'breakeven_strict_manual'];
      sf.execution_mode = order[(order.indexOf(sf.execution_mode) + 1) % order.length];
      loadSignals();
    };
  }
}

async function loadSignals(options = {}) {
  const isAppend = Boolean(options.append);
  const seq = isAppend ? signalsLoadSeq : ++signalsLoadSeq;

  if (!isAppend) {
    if (signalsAbortController) {
      try { signalsAbortController.abort(); } catch (_) {}
    }
    signalsAbortController = new AbortController();
  }
  const controller = signalsAbortController;
  const filterCacheKey = getSignalsFilterCacheKey();
  if (!isAppend && !options.fromWs && !options.loadAll && signalsPageCache.has(filterCacheKey)) {
    const cached = signalsPageCache.get(filterCacheKey);
    lastSignalsData = cached.items.slice();
    signalsTotalCount = cached.totalCount;
    signalsHasMore = cached.hasMore;
    signalsNeedsReviewCount = cached.needsReviewCount;
    if (cached.summary) lastSignalsSummary = cached.summary;
    if (cached.filters) applySignalFiltersMeta(cached.filters);
    renderSignalTable(getFilteredVisibleSignals(), { ...options, skipChartRefresh: true });
    renderSignalsPaginationBar();
  }

  if (currentView === 'signals') {
    const scopeLabel = sf.category ? `Syncing ${sf.category}...` : 'Syncing signals...';
    setViewSyncing(true, isAppend ? 'Loading more...' : scopeLabel);
  }

  let q = new URLSearchParams(sf);
  [...q].forEach(([k, v]) => !v && q.delete(k));
  const searchTrim = signalSearchQuery.trim();
  if (searchTrim) q.set('search', searchTrim);

  const offset = isAppend ? lastSignalsData.length : 0;
  const fetchLimit = options.loadAll
    ? 5000
    : (isAppend
      ? SIGNALS_PAGE_SIZE
      : (options.fromWs && lastSignalsData.length > SIGNALS_PAGE_SIZE ? Math.min(lastSignalsData.length, 500) : SIGNALS_PAGE_SIZE));
  q.set('offset', String(offset));
  q.set('limit', String(fetchLimit));
  q.set('include_summary', isAppend ? '0' : '1');
  q.set('include_filters', isAppend ? '0' : '1');
  q.set('lean', '1');

  let pageResp;
  try {
    pageResp = await api('/api/v1/signals/page?' + q.toString(), { signal: controller?.signal });
  } catch (err) {
    if (err && err.name === 'AbortError') return;
    if (currentView === 'signals') setViewSyncing(false);
    throw err;
  }
  if (!isAppend && seq !== signalsLoadSeq) return;
  if (typeof pageResp?.default_oil_feed === 'string') {
    defaultOilFeed = pageResp.default_oil_feed;
  }

  const pageItems = Array.isArray(pageResp?.items) ? pageResp.items.map(mergeHydratedFields) : [];
  if (pageResp?.filters) {
    applySignalFiltersMeta(pageResp.filters);
  } else {
    renderActiveFilterChips();
  }

  if (isAppend) {
    const existingIds = new Set(lastSignalsData.map(x => x.id));
    for (const item of pageItems) {
      if (!existingIds.has(item.id)) {
        lastSignalsData.push(item);
        existingIds.add(item.id);
      }
    }
  } else {
    lastSignalsData = pageItems;
  }
  signalsTotalCount = Number(pageResp?.total_count ?? lastSignalsData.length);
  signalsHasMore = Boolean(pageResp?.has_more);
  signalsNeedsReviewCount = Number(pageResp?.needs_review_count ?? 0);

  if (pageResp?.summary) {
    lastSignalsSummary = pageResp.summary;
  }
  const summary = lastSignalsSummary;
  if (!options.loadAll) {
    if (signalsPageCache.size >= 20) {
      const oldestKey = signalsPageCache.keys().next().value;
      if (oldestKey !== undefined) signalsPageCache.delete(oldestKey);
    }
    signalsPageCache.set(filterCacheKey, {
      items: lastSignalsData.slice(),
      totalCount: signalsTotalCount,
      hasMore: signalsHasMore,
      needsReviewCount: signalsNeedsReviewCount,
      summary: lastSignalsSummary,
      filters: pageResp?.filters || null
    });
  }

  // Update Needs-Review queue badge across the full matching filter set
  const reviewCount = signalsNeedsReviewCount;
  const revBtn = $('#open-review-queue-btn');
  const revCntEl = $('#review-queue-count');
  if (revBtn && revCntEl) {
    revCntEl.textContent = String(reviewCount);
    revBtn.style.display = reviewCount > 0 ? 'inline-flex' : 'none';
  }

  renderSignalsPnlSummary(summary);

  const visibleData = getFilteredVisibleSignals();
  renderSignalTable(visibleData, options);
  renderSignalsPaginationBar();
  viewVisitedCache.add('signals');
  if (currentView === 'signals') setViewSyncing(false);

  let selectCurrent = () => { getFilteredVisibleSignals().forEach(x => selectedSignals.add(x.id)); syncSelectionCheckboxes(); };
  $('#select-all').onclick = selectCurrent;
  if ($('#select-filtered')) $('#select-filtered').onclick = selectCurrent;
  $('#clear-selection').onclick = () => { selectedSignals.clear(); syncSelectionCheckboxes(); };
  $('#reparse-selected').onclick = () => runBatchWithProgress(
    'reparse',
    $('#reparse-selected'),
    [...selectedSignals],
    '/api/v1/signals/reparse',
    r => `Re-parsed ${(r.results || []).length} selected signals.`
  );
  $('#delete-selected').onclick = () => {
    const ids = [...selectedSignals];
    if (!ids.length || !confirm(`Delete ${ids.length} selected signal(s)?`)) return;
    busy($('#delete-selected'), 'Deleting...', async () => {
      const r = await api('/api/v1/signals/delete', { method: 'POST', body: JSON.stringify({ signal_ids: ids }) });
      ids.forEach(id => { selectedSignals.delete(id); expandedSignals.delete(id); destroyChartInstance(id); chartCache.delete(id); });
      $('#process-result').textContent = `Deleted ${r.deleted} signal(s).`;
      loadSignals();
    });
  };
  $('#process-selected').onclick = () => runBatchWithProgress(
    'process',
    $('#process-selected'),
    [...selectedSignals],
    '/api/v1/signals/process',
    r => {
      selectedSignals.clear();
      return `Processed ${(r.results || []).length} signal(s).`;
    }
  );
}

function updateBatchProgressUi(p) {
  if (!p) return;
  const op = activeBatchOp;
  if (op && p.job_id && p.job_id !== op.jobId) return;
  const total = Number(p.total || op?.total || 0);
  const completed = Number(p.completed || 0);
  if (total <= 0) return;
  const action = p.action || op?.action || 'process';
  const verb = action === 'reparse' ? 'Re-parsing' : 'Processing';
  const symPart = p.symbol ? ` (${p.symbol})` : '';
  const pct = Math.min(100, Math.max(0, Math.round((completed / total) * 100)));
  const countStr = `${completed}/${total}`;

  if (op && completed < op.completed && p.active) return;
  if (op) op.completed = Math.max(op.completed, completed);

  const wrap = $('#batch-progress-wrap');
  const txt = $('#batch-progress-text');
  const fill = $('#batch-progress-fill');
  if (wrap) wrap.classList.toggle('hidden', !p.active && !op);
  if (txt) {
    txt.textContent = p.phase === 'prefetch' && p.message
      ? `${verb} ${p.message}`
      : `${verb} ${countStr}${symPart}`;
  }
  if (fill) fill.style.width = `${pct}%`;

  const btn = op?.button;
  if (btn && p.active) {
    btn.textContent = p.phase === 'prefetch'
      ? `${verb} 0/${total} (Candles...)`
      : `${verb} ${countStr}`;
  }
  const outEl = $('#process-result');
  if (outEl && p.active) {
    outEl.textContent = p.message
      ? `${verb} ${p.message}`
      : `${verb} ${countStr}${symPart}...`;
  }
}

async function runBatchWithProgress(action, button, ids, endpoint, onDoneText) {
  if (!ids.length || activeBatchOp) return;
  const total = ids.length;
  const jobId = `${action}-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
  const verb = action === 'reparse' ? 'Re-parsing' : 'Processing';
  const actionBtns = ['#process-selected', '#reparse-selected', '#delete-selected'].map(sel => $(sel)).filter(Boolean);
  const originalLabel = button.textContent;
  actionBtns.forEach(b => { b.disabled = true; });
  button.textContent = `${verb} 0/${total}...`;

  const op = { jobId, action, total, completed: 0, button, originalLabel, pollTimer: null };
  activeBatchOp = op;
  updateBatchProgressUi({ active: true, action, job_id: jobId, completed: 0, total, phase: 'starting', message: `0/${total}` });

  op.pollTimer = setInterval(async () => {
    if (!activeBatchOp || activeBatchOp.jobId !== jobId) return;
    try {
      const st = await api('/api/v1/signals/batch-status');
      if (st && st.job_id === jobId) updateBatchProgressUi(st);
    } catch (_) {}
  }, 350);

  try {
    const res = await api(endpoint, {
      method: 'POST',
      body: JSON.stringify({ signal_ids: ids, job_id: jobId })
    });
    const doneMsg = onDoneText(res);
    if ($('#process-result')) $('#process-result').textContent = doneMsg;
    loadSignals();
  } catch (err) {
    if ($('#process-result')) $('#process-result').textContent = `${verb} failed: ${err.message}`;
  } finally {
    clearInterval(op.pollTimer);
    activeBatchOp = null;
    actionBtns.forEach(b => { b.disabled = false; });
    button.textContent = originalLabel;
    if ($('#batch-progress-wrap')) $('#batch-progress-wrap').classList.add('hidden');
  }
}

async function integrations() {
  let a = await api('/api/v1/integrations'), by = Object.fromEntries(a.map(x => [x.provider, x]));
  [['google_sheets', $('#sheets-form')], ['binance', $('#binance-config')], ['twelve_data', $('#twelve-form')], ['fyers', $('#fyers-form')]].forEach(([id, f]) =>
    f && Object.entries(by[id]?.config || {}).forEach(([k, v]) => f[k] && (f[k].value = Array.isArray(v) ? v.join(', ') : v))
  );
  const td = by['twelve_data'];
  const tdBadge = $('#twelve-backup-badge');
  if (tdBadge) {
    const hasB = !!td?.has_backup_secrets;
    tdBadge.textContent = hasB ? 'BACKUP READY (2 KEYS)' : (td?.has_primary_secrets ? 'PRIMARY ONLY (1 KEY)' : 'UNCONFIGURED');
    tdBadge.className = `pill ${hasB ? 'badge-green' : 'badge-muted'}`;
  }
  const tdForm = $('#twelve-form');
  if (tdForm) {
    if (tdForm.api_key) tdForm.api_key.placeholder = td?.has_primary_secrets ? 'Saved (leave empty to keep)' : 'Enter primary Twelve Data API key';
    if (tdForm.backup_api_key) tdForm.backup_api_key.placeholder = td?.has_backup_secrets ? 'Saved (leave empty to keep)' : 'Optional 2nd account key — used if Primary hits limit';
  }
  if ($('#twelve-test-backup')) $('#twelve-test-backup').style.display = td?.has_backup_secrets ? '' : 'none';
  if ($('#twelve-clear-backup')) $('#twelve-clear-backup').style.display = td?.has_backup_secrets ? '' : 'none';

  const ao = by['angel_one'];
  const aoBadge = $('#angel-backup-badge');
  if (aoBadge) {
    const hasB = !!ao?.has_backup_secrets;
    aoBadge.textContent = hasB ? 'BACKUP READY (2 ACCOUNTS)' : (ao?.has_primary_secrets ? 'PRIMARY ONLY' : 'UNCONFIGURED');
    aoBadge.className = `pill ${hasB ? 'badge-green' : 'badge-muted'}`;
  }
  const aoForm = $('#angel-form');
  if (aoForm) {
    const sf = new Set(ao?.secret_fields || []);
    ['api_key', 'client_id', 'password', 'totp_secret'].forEach(k => {
      if (aoForm[k]) aoForm[k].placeholder = sf.has(k) ? 'Saved (leave empty to keep)' : 'Not saved yet';
    });
    ['backup_api_key', 'backup_client_id', 'backup_password', 'backup_totp_secret'].forEach(k => {
      if (aoForm[k]) aoForm[k].placeholder = sf.has(k) ? 'Saved (leave empty to keep)' : 'Optional 2nd account credential';
    });
  }
  if ($('#angel-test-backup')) $('#angel-test-backup').style.display = ao?.has_backup_secrets ? '' : 'none';
  if ($('#angel-clear-backup')) $('#angel-clear-backup').style.display = ao?.has_backup_secrets ? '' : 'none';

  const fy = by['fyers'];
  const fyBadge = $('#fyers-backup-badge');
  if (fyBadge) {
    const hasB = !!fy?.has_backup_secrets;
    const hasAuto = !!fy?.has_auto_login;
    fyBadge.textContent = hasAuto && hasB ? 'AUTO + BACKUP'
      : (hasAuto ? 'AUTO-LOGIN READY'
      : (hasB ? 'BACKUP READY'
      : (fy?.has_primary_secrets ? 'MANUAL TOKEN' : 'OPTIONAL')));
    fyBadge.className = `pill ${(hasAuto || hasB || fy?.has_primary_secrets) ? 'badge-green' : 'badge-muted'}`;
  }
  const fyForm = $('#fyers-form');
  if (fyForm) {
    const sf = new Set(fy?.secret_fields || []);
    ['app_id', 'secret_id', 'totp_secret', 'pin', 'user_id', 'redirect_uri', 'access_token'].forEach(k => {
      if (fyForm[k]) {
        const hasVal = sf.has(k) || (k === 'user_id' && sf.has('fy_id'));
        fyForm[k].placeholder = hasVal ? 'Saved (leave empty to keep)' : (k === 'app_id' ? 'e.g. XXXXXXXX-100' : (k === 'access_token' ? 'Optional manual token fallback' : 'Not saved yet'));
      }
    });
    ['backup_app_id', 'backup_secret_id', 'backup_totp_secret', 'backup_pin', 'backup_user_id', 'backup_redirect_uri', 'backup_access_token'].forEach(k => {
      if (fyForm[k]) {
        const hasVal = sf.has(k) || (k === 'backup_user_id' && sf.has('backup_fy_id'));
        fyForm[k].placeholder = hasVal ? 'Saved (leave empty to keep)' : 'Optional 2nd account credential';
      }
    });
  }
  if ($('#fyers-generate-backup-token')) $('#fyers-generate-backup-token').style.display = fy?.has_backup_auto_login ? '' : 'none';
  if ($('#fyers-test-backup')) $('#fyers-test-backup').style.display = fy?.has_backup_secrets ? '' : 'none';
  if ($('#fyers-clear-backup')) $('#fyers-clear-backup').style.display = fy?.has_backup_secrets ? '' : 'none';
  try {
    const s = await api('/api/v1/settings');
    if ($('#fyers-routing-select') && s.indian_market_provider) {
      $('#fyers-routing-select').value = s.indian_market_provider;
    }
  } catch (_) {}
  await loadAiProvidersCard().catch(() => {});
}

async function coverage() {
  const rows = await api('/api/v1/market/coverage');
  const host = $('#coverage');
  if (!rows.length) { host.innerHTML = '<p class="muted">No cached candles yet.</p>'; return; }
  host.innerHTML = `<table><thead><tr><th>Provider</th><th>Symbol</th><th>Exchange</th><th>Interval</th><th>Candles</th><th>Earliest</th><th>Latest</th><th>Action</th></tr></thead><tbody>${rows.map(r => `<tr><td>${esc(r.provider)}</td><td>${esc(r.symbol)}</td><td>${esc(r.exchange)}</td><td>${esc(r.interval)}</td><td>${esc(r.candles)}</td><td>${esc(r.earliest)}</td><td>${esc(r.latest)}</td><td style="display:flex;gap:6px"><button type="button" class="ch-btn" data-export-candles="${esc(r.provider)}|${esc(r.raw_symbol || r.symbol)}|${esc(r.interval)}">CSV</button><button type="button" class="ch-btn btn-danger" data-del-cache="${esc(r.provider)}|${esc(r.raw_symbol || r.symbol)}" data-del-label="${esc(r.symbol)}">Delete</button></td></tr>`).join('')}</tbody></table>`;
  host.querySelectorAll('[data-export-candles]').forEach(b => {
    b.onclick = async () => {
      const [prov, sym, iv] = b.dataset.exportCandles.split('|');
      const qs = new URLSearchParams({ provider: prov, symbol: sym, interval: iv });
      await downloadAuthenticatedFile(`/api/v1/export/candles.csv?${qs.toString()}`, `candles_${prov}_${sym}_${iv}.csv`);
    };
  });
  host.querySelectorAll('[data-del-cache]').forEach(b => {
    b.onclick = async () => {
      const [prov, sym] = b.dataset.delCache.split('|');
      const label = b.dataset.delLabel || sym;
      if (!confirm(`Delete cached candles for ${prov}:${label}?`)) return;
      await api(`/api/v1/market/cache?provider=${encodeURIComponent(prov)}&symbol=${encodeURIComponent(sym)}`, { method: 'DELETE' });
      coverage();
    };
  });
}

const PROVIDER_INTERVALS = {
  angel_one: [['ONE_MINUTE', '1m (ONE_MINUTE)'], ['FIVE_MINUTE', '5m (FIVE_MINUTE)'], ['FIFTEEN_MINUTE', '15m (FIFTEEN_MINUTE)'], ['ONE_HOUR', '1h (ONE_HOUR)'], ['ONE_DAY', '1d (ONE_DAY)']],
  fyers: [['1', '1m (1)'], ['5', '5m (5)'], ['15', '15m (15)'], ['60', '1h (60)'], ['1D', '1d (1D)']],
  twelve_data: [['1min', '1min'], ['5min', '5min'], ['15min', '15min'], ['1h', '1h'], ['4h', '4h'], ['1day', '1day']],
  binance: [['1m', '1m'], ['3m', '3m'], ['5m', '5m'], ['15m', '15m'], ['30m', '30m'], ['1h', '1h'], ['4h', '4h'], ['1d', '1d']],
};

function syncResolvedSelection() {
  const p = $('#candle-provider').value, iv = $('#candle-interval').value;
  if (p === 'angel_one') {
    const opt = $('#ao-contract').options[$('#ao-contract').selectedIndex];
    $('#resolved-symbol').value = opt ? opt.value : '';
    $('#resolved-exchange').value = opt?.dataset?.exchange || ($('#ao-category').value.split('|')[0] || 'NFO');
    $('#resolved-preview').textContent = opt?.value ? `Angel One | ${$('#resolved-exchange').value}:${opt.value} (${opt.dataset.label || ''}) | ${iv}` : 'Refresh Angel One Master to select a contract.';
  } else if (p === 'fyers') {
    const fSym = ($('#fy-symbol')?.value || 'NSE:NIFTY50-INDEX').trim().toUpperCase();
    $('#resolved-symbol').value = fSym;
    $('#resolved-exchange').value = fSym.includes(':') ? fSym.split(':')[0] : 'NSE';
    $('#resolved-preview').textContent = `FYERS API v3 | ${fSym} | resolution=${iv}`;
  } else if (p === 'twelve_data') {
    $('#resolved-symbol').value = $('#td-symbol').value; $('#resolved-exchange').value = 'FOREX';
    $('#resolved-preview').textContent = `Twelve Data | ${$('#td-symbol').value} | ${iv}`;
  } else {
    $('#resolved-symbol').value = $('#bn-symbol').value; $('#resolved-exchange').value = 'USD-M';
    $('#resolved-preview').textContent = `Binance USD-M | ${$('#bn-symbol').value} | ${iv}`;
  }
}

async function loadAngelCatalog(resetU = false, resetE = false) {
  const [exchange, instrument_type] = $('#ao-category').value.split('|');
  const params = new URLSearchParams({ exchange, instrument_type });
  if (!resetU && $('#ao-underlying').value) params.set('underlying', $('#ao-underlying').value);
  if (!resetE && $('#ao-expiry').value) params.set('expiry', $('#ao-expiry').value);
  if ($('#ao-filter').value.trim()) params.set('q', $('#ao-filter').value.trim());
  try {
    const data = await api('/api/v1/angel-one/catalog?' + params);
    $('#ao-underlying').innerHTML = (data.underlyings || []).length ? data.underlyings.map(u => `<option value="${esc(u)}">${esc(u)}</option>`).join('') : '<option value="">No underlyings</option>';
    if (data.selected_underlying) $('#ao-underlying').value = data.selected_underlying;
    $('#ao-expiry').innerHTML = (data.expiries || []).length ? data.expiries.map(e => `<option value="${esc(e)}">${esc(e)}</option>`).join('') : '<option value="">Spot / No Expiry</option>';
    if (data.selected_expiry) $('#ao-expiry').value = data.selected_expiry;
    $('#ao-contract').innerHTML = (data.contracts || []).length ? data.contracts.map(c => `<option value="${esc(c.instrument_token)}" data-exchange="${esc(c.exchange_segment)}" data-label="${esc(c.trading_symbol)}">${esc(c.trading_symbol)} (${esc(c.instrument_token)})</option>`).join('') : '<option value="">No matching contracts</option>';
  } catch (err) { $('#ao-contract').innerHTML = `<option value="">Error: ${esc(err.message)}</option>`; }
  syncResolvedSelection();
}

function updateProviderUI() {
  const p = $('#candle-provider').value;
  document.querySelectorAll('.ao-field').forEach(el => el.style.display = p === 'angel_one' ? 'grid' : 'none');
  document.querySelectorAll('.fy-field').forEach(el => el.style.display = p === 'fyers' ? 'grid' : 'none');
  document.querySelectorAll('.td-field').forEach(el => el.style.display = p === 'twelve_data' ? 'grid' : 'none');
  document.querySelectorAll('.bn-field').forEach(el => el.style.display = p === 'binance' ? 'grid' : 'none');
  const opts = PROVIDER_INTERVALS[p] || PROVIDER_INTERVALS.binance;
  $('#candle-interval').innerHTML = opts.map(([v, l]) => `<option value="${v}">${l}</option>`).join('');
  if (p === 'angel_one') loadAngelCatalog(false, false); else syncResolvedSelection();
}

let defaultSlState = [];
let selectedDefaultSlCatKey = null;
let defaultSlSymFilter = '';
function fmtLotSourceLabel(src) {
  const s = String(src || '').trim().toLowerCase();
  if (!s) return 'Auto';
  if (s === 'manual') return 'Manual';
  if (s === 'builtin_default' || s === 'rule_default') return 'Built-in';
  if (s === 'angel_one_master' || s === 'angel_one_live_search') return 'Angel One';
  if (s === 'fyers_master') return 'FYERS';
  if (s === 'cached_lot_map') return 'Cached';
  if (s === 'fallback_default') return 'Fallback';
  return src;
}
function lotSourceBadgeClass(src, hasVal) {
  if (!hasVal) return 'lot-src-auto';
  const s = String(src || '').trim().toLowerCase();
  if (s === 'manual') return 'lot-src-manual';
  if (s === 'builtin_default' || s === 'rule_default') return 'lot-src-builtin';
  if (s.startsWith('angel_one') || s.startsWith('fyers')) return 'lot-src-broker';
  return 'lot-src-auto';
}
function renderDefaultSlCategories() {
  const host = $('#default-sl-categories');
  if (!host) return;
  if (!defaultSlState.length) {
    host.innerHTML = '<p class="muted" style="font-size:12px">No default rule categories loaded yet.</p>';
    return;
  }
  if (selectedDefaultSlCatKey && !defaultSlState.some(c => c.key === selectedDefaultSlCatKey)) {
    selectedDefaultSlCatKey = null;
  }

  const fmtVal = v => (v === '' || v == null ? '—' : esc(v));
  const selectorHtml = `
    <div class="sl-cat-selector-grid">
      ${defaultSlState.map(cat => {
        const isActive = cat.key === selectedDefaultSlCatKey;
        const isUsd = cat.sizing_mode === 'usd';
        const allowCatLot = cat.allow_category_lot_size !== false;
        const u = cat.unit === 'pips' ? 'pips' : cat.unit === 'pct' ? '%' : 'pts';
        const defaultLots = cat.key === 'FOREX' ? 0.01 : 1;
        const sizingTxt = isUsd
          ? `$${fmtVal(cat.usd_amount)}`
          : allowCatLot
            ? `${fmtVal(cat.lots || defaultLots)} × ${cat.lot_size === '' || cat.lot_size == null ? 'Auto' : esc(cat.lot_size)}`
            : `${fmtVal(cat.lots || defaultLots)} lot × Per-instrument`;
        return `
          <button type="button" class="sl-cat-chip ${isActive ? 'active' : ''}" data-select-sl-cat="${esc(cat.key)}">
            <div class="sl-cat-chip-top">
              <strong>${esc(cat.title)}</strong>
              <span class="sl-cat-count">${cat.symbols.length} instr ${isActive ? '&#x25BE;' : '&#x25B8;'}</span>
            </div>
            <div class="sl-cat-chip-meta">SL ${fmtVal(cat.category_default)}${cat.category_default != null && cat.category_default !== '' ? u : ''} &bull; TP ${fmtVal(cat.tp1)}/${fmtVal(cat.tp2)}/${fmtVal(cat.tp3)} &bull; ${sizingTxt}</div>
          </button>`;
      }).join('')}
    </div>`;

  const cIdx = selectedDefaultSlCatKey ? defaultSlState.findIndex(c => c.key === selectedDefaultSlCatKey) : -1;
  let detailHtml = '';
  if (cIdx >= 0) {
    const cat = defaultSlState[cIdx];
    const isUsd = cat.sizing_mode === 'usd';
    const allowCatLot = cat.allow_category_lot_size !== false;
    const u = cat.unit === 'pips' ? 'pips' : cat.unit === 'pct' ? '%' : 'pts';
    const q = defaultSlSymFilter.trim().toLowerCase();
    const filteredSymbols = cat.symbols
      .map((it, sIdx) => ({ it, sIdx }))
      .filter(({ it }) => !q || String(it.label || it.key || '').toLowerCase().includes(q));

    detailHtml = `
      <div class="sl-cat-card">
        <div class="sl-cat-header">
          <div>
            <h3>${esc(cat.title)}</h3>
            <span class="muted" style="font-size:11px">${esc(cat.unit_label)}</span>
          </div>
          <div class="sl-active-header-tools">
            ${cat.symbols.length ? `<input type="search" id="sl-sym-search-input" class="sl-sym-search" placeholder="Filter ${cat.symbols.length} instruments..." value="${esc(defaultSlSymFilter)}">` : ''}
            <button type="button" class="ch-btn" id="sl-collapse-cat-btn">Shrink</button>
          </div>
        </div>
        <div class="sl-cat-fallback-bar">
          <span class="muted" style="font-size:11px;font-weight:600">Category Fallback Defaults:</span>
          <div class="sl-cat-fallback-grid">
            <label>SL (${u})<input type="number" step="any" data-cat-field="category_default" data-cat-idx="${cIdx}" value="${esc(cat.category_default)}"></label>
            <label>TP1<input type="number" step="any" data-cat-field="tp1" data-cat-idx="${cIdx}" value="${esc(cat.tp1)}"></label>
            <label>TP2<input type="number" step="any" data-cat-field="tp2" data-cat-idx="${cIdx}" value="${esc(cat.tp2)}"></label>
            <label>TP3<input type="number" step="any" data-cat-field="tp3" data-cat-idx="${cIdx}" value="${esc(cat.tp3)}"></label>
            ${isUsd
              ? `<label>USD ($)<input type="number" step="any" data-cat-field="usd_amount" data-cat-idx="${cIdx}" value="${esc(cat.usd_amount)}"></label>`
              : allowCatLot
                ? `<label>Lots<input type="number" step="any" data-cat-field="lots" data-cat-idx="${cIdx}" value="${esc(cat.lots)}"></label><label>Lot Size<input type="number" step="any" data-cat-field="lot_size" data-cat-idx="${cIdx}" value="${esc(cat.lot_size)}"></label>`
                : `<label>Default Lots<input type="number" step="any" data-cat-field="lots" data-cat-idx="${cIdx}" value="${esc(cat.lots)}"></label>`}
          </div>
          ${!isUsd && !allowCatLot ? `<p class="muted" style="font-size:11px;margin:6px 0 0">Contract / Lot Size is locked per instrument below (non-empty values take priority over Angel One/FYERS; leave blank to auto-fetch from broker).</p>` : ''}
        </div>
        <div class="sl-symbols-grid">
          ${filteredSymbols.length
            ? filteredSymbols.map(({ it, sIdx }) => {
              const hasLot = it.lot_size !== '' && it.lot_size != null;
              const badgeCls = lotSourceBadgeClass(it.lot_size_source, hasLot);
              const badgeTxt = hasLot ? fmtLotSourceLabel(it.lot_size_source || 'manual') : 'Auto';
              return `
              <div class="sl-sym-item">
                <div class="sl-sym-top"><b>${esc(it.label)}</b><span>${esc(it.hint || u)}</span></div>
                <div class="sl-mini-grid">
                  <label>SL<input type="number" step="any" data-sym-field="sl" data-cat-idx="${cIdx}" data-sym-idx="${sIdx}" value="${esc(it.sl)}"></label>
                  <label>TP1<input type="number" step="any" data-sym-field="tp1" data-cat-idx="${cIdx}" data-sym-idx="${sIdx}" value="${esc(it.tp1)}"></label>
                  <label>TP2<input type="number" step="any" data-sym-field="tp2" data-cat-idx="${cIdx}" data-sym-idx="${sIdx}" value="${esc(it.tp2)}"></label>
                  <label>TP3<input type="number" step="any" data-sym-field="tp3" data-cat-idx="${cIdx}" data-sym-idx="${sIdx}" value="${esc(it.tp3)}"></label>
                  ${isUsd
                    ? `<label class="span-2">USD ($)<input type="number" step="any" data-sym-field="usd_amount" data-cat-idx="${cIdx}" data-sym-idx="${sIdx}" value="${esc(it.usd_amount)}"></label>`
                    : `<label>Lots<input type="number" step="any" data-sym-field="lots" data-cat-idx="${cIdx}" data-sym-idx="${sIdx}" value="${esc(it.lots)}"></label><label><span class="sl-lot-label"><span>Lot Size</span><span class="lot-src-badge ${badgeCls}" data-lot-badge="${cIdx}-${sIdx}">${esc(badgeTxt)}</span></span><input type="number" step="any" placeholder="Auto" data-sym-field="lot_size" data-cat-idx="${cIdx}" data-sym-idx="${sIdx}" value="${esc(it.lot_size)}"></label>`}
                </div>
              </div>`;
            }).join('')
            : `<p class="muted" style="font-size:12px;margin:4px 0">${cat.symbols.length ? 'No instruments match filter.' : 'No per-symbol overrides configured in this category yet.'}</p>`}
        </div>
      </div>`;
  } else {
    detailHtml = `<div class="sl-collapsed-hint">Select a category above (e.g. <b>Index Options</b>, <b>Forex</b>, <b>Crypto</b>) to open and edit its fallback rules and instrument boxes.</div>`;
  }

  host.innerHTML = selectorHtml + detailHtml;
  host.querySelectorAll('[data-select-sl-cat]').forEach(btn => {
    btn.onclick = () => {
      const k = btn.dataset.selectSlCat;
      selectedDefaultSlCatKey = (selectedDefaultSlCatKey === k) ? null : k;
      defaultSlSymFilter = '';
      renderDefaultSlCategories();
    };
  });
  $('#sl-collapse-cat-btn')?.addEventListener('click', () => {
    selectedDefaultSlCatKey = null;
    defaultSlSymFilter = '';
    renderDefaultSlCategories();
  });
  const srch = $('#sl-sym-search-input');
  if (srch) {
    srch.oninput = () => {
      const pos = srch.selectionStart ?? srch.value.length;
      defaultSlSymFilter = srch.value;
      renderDefaultSlCategories();
      const again = $('#sl-sym-search-input');
      if (again) {
        again.focus();
        again.setSelectionRange(pos, pos);
      }
    };
  }
  host.querySelectorAll('[data-cat-field]').forEach(inp => inp.oninput = () => { defaultSlState[+inp.dataset.catIdx][inp.dataset.catField] = inp.value; });
  host.querySelectorAll('[data-sym-field]').forEach(inp => inp.oninput = () => {
    const ci = +inp.dataset.catIdx;
    const si = +inp.dataset.symIdx;
    const fld = inp.dataset.symField;
    const item = defaultSlState[ci].symbols[si];
    item[fld] = inp.value;
    if (fld === 'lot_size') {
      const hasVal = inp.value.trim() !== '';
      item.lot_size_source = hasVal ? 'manual' : null;
      const badge = host.querySelector(`[data-lot-badge="${ci}-${si}"]`);
      if (badge) {
        badge.className = `lot-src-badge ${lotSourceBadgeClass(item.lot_size_source, hasVal)}`;
        badge.textContent = hasVal ? 'Manual' : 'Auto';
      }
    }
  });
}

async function loadDefaultSlSettings() {
  const res = await api('/api/v1/settings/default-sl');
  defaultSlState = res.categories || [];
  renderDefaultSlCategories();
}

function numOrNull(v) { if (v === '' || v == null) return null; const n = Number(v); return isNaN(n) ? null : n; }

let apiHealthInFlight = null;
let lastApiHealthAt = 0;
let lastApiHealthData = null;

async function loadApiHealth(opts = {}) {
  const maxAgeMs = Number(opts.maxAgeMs ?? 0);
  const nowMs = Date.now();
  let health;
  if (maxAgeMs > 0 && lastApiHealthData && (nowMs - lastApiHealthAt) < maxAgeMs) {
    health = lastApiHealthData;
  } else if (apiHealthInFlight) {
    health = await apiHealthInFlight;
  } else {
    apiHealthInFlight = api('/api/v1/api-health')
      .then(res => {
        lastApiHealthData = res;
        lastApiHealthAt = Date.now();
        return res;
      })
      .finally(() => { apiHealthInFlight = null; });
    health = await apiHealthInFlight;
  }
  const banner = $('#api-health-banner');
  if (banner) {
    const alerts = health.active_alerts || [];
    if (alerts.length) {
      const isErr = health.overall_status === 'error' || alerts.some(a => a.severity === 'error');
      banner.className = `api-alert-banner ${isErr ? 'alert-error' : ''}`;
      banner.style.display = 'flex';
      banner.innerHTML = `
        <div><b>API Health Alert (${alerts.length}):</b> ${esc(alerts[0].message)}${alerts.length > 1 ? ` (+${alerts.length - 1} more)` : ''}</div>
        <button type="button" class="ch-btn" id="jump-api-diagnostics">View Diagnostics</button>`;
      $('#jump-api-diagnostics').onclick = () => show('market');
    } else {
      banner.style.display = 'none';
      banner.innerHTML = '';
    }
  }

  const panel = $('#api-health-panel');
  if (panel) {
    const providers = health.providers || [];
    const u = health.twelve_data_usage || {};
    const minPct = Math.min(100, Math.round(((u.minute_used || 0) / Math.max(u.minute_allowance || 8, 1)) * 100));
    const dayPct = Math.min(100, Math.round(((u.daily_used || 0) / Math.max(u.daily_allowance || 800, 1)) * 100));
    const fu = health.fyers_usage || {};
    const fyMinPct = Math.min(100, Math.round(((fu.minute_used || 0) / Math.max(fu.minute_allowance || 45, 1)) * 100));
    const fyDayPct = Math.min(100, Math.round(((fu.daily_used || 0) / Math.max(fu.daily_allowance || 10000, 1)) * 100));
    const showFyersBar = (fu.configured_keys || 0) > 0 || (fu.daily_used || 0) > 0;
    const au = health.angel_one_usage || {};
    const aoCard = providers.find(p => p.provider === 'angel_one');
    const aoMinPct = Math.min(100, Math.round(((au.minute_used || 0) / Math.max(au.minute_allowance || 120, 1)) * 100));
    const aoDayPct = Math.min(100, Math.round(((au.daily_used || 0) / Math.max(au.daily_allowance || 5000, 1)) * 100));
    const showAngelBar = (au.configured_keys || 0) > 0 || (au.daily_used || 0) > 0 || ((aoCard?.calls_24h || 0) > 0);
    const badgeFor = st => ({
      healthy: ['HEALTHY', 'badge-green'],
      rate_limited: ['RATE LIMITED', 'badge-red'],
      error: ['ERROR', 'badge-red'],
      degraded: ['DEGRADED', 'badge-orange'],
      unconfigured: ['UNCONFIGURED', 'badge-muted'],
    }[st] || [st, 'badge-muted']);
    panel.innerHTML = `
      <div class="health-grid">
        ${providers.map(p => {
          const [lbl, cls] = badgeFor(p.status);
          const failoverBadge = p.active_slot === 'backup'
            ? '<span class="pill badge-orange">BACKUP ACTIVE</span>'
            : (p.backup_configured ? '<span class="pill badge-green">BACKUP READY</span>' : '');
          return `<div class="health-card">
            <div class="health-card-head"><b>${esc(p.display_name)}</b><span style="display:flex;gap:5px;align-items:center;flex-wrap:wrap">${failoverBadge}<span class="pill ${cls}">${esc(lbl)}</span></span></div>
            <div class="muted" style="font-size:11px">24h Calls: <b>${esc(p.calls_24h)}</b> &bull; Errors: <b>${esc(p.errors_24h)}</b> &bull; 429/Quota: <b>${esc(p.rate_limit_hits_24h)}</b></div>
            ${p.failover_note ? `<div style="font-size:11px;color:${p.active_slot === 'backup' ? '#fbbf24' : '#62d6a5'}">${esc(p.failover_note)}</div>` : ''}
            ${p.last_error_message ? `<div style="font-size:11px;color:${p.status === 'degraded' ? '#fbbf24' : '#ff7285'}">${esc(p.last_error_category || 'error')}${p.last_http_code ? ` (HTTP ${p.last_http_code})` : ''}: ${esc(p.last_error_message)}</div>` : '<div class="muted" style="font-size:11px">No recent errors.</div>'}
          </div>`;
        }).join('')}
      </div>
      <div class="quota-bar-wrap">
        <div class="muted" style="font-size:11px">Twelve Data Minute Quota${u.configured_keys > 1 ? ` (${Math.round(u.configured_keys)} keys combined)` : ''}: <b>${Math.round(u.minute_used || 0)} / ${Math.round(u.minute_allowance || 8)}</b> credits (${minPct}%)</div>
        <div class="quota-bar"><i style="width:${minPct}%;background:${minPct >= 90 ? '#ff7285' : minPct >= 70 ? '#f59e0b' : '#62d6a5'}"></i></div>
        <div class="muted" style="font-size:11px">Twelve Data Daily Quota${u.configured_keys > 1 ? ` (${Math.round(u.configured_keys)} keys combined)` : ''}: <b>${Math.round(u.daily_used || 0)} / ${Math.round(u.daily_allowance || 800)}</b> credits (${dayPct}%)</div>
        <div class="quota-bar"><i style="width:${dayPct}%;background:${dayPct >= 90 ? '#ff7285' : dayPct >= 75 ? '#f59e0b' : '#60a5fa'}"></i></div>
        ${showAngelBar ? `
        <div class="muted" style="font-size:11px;margin-top:4px">Angel One Minute Guard${au.configured_keys > 1 ? ` (${Math.round(au.configured_keys)} accounts combined)` : ''}: <b>${Math.round(au.minute_used || 0)} / ${Math.round(au.minute_allowance || 120)}</b> req/min (${aoMinPct}%)</div>
        <div class="quota-bar"><i style="width:${aoMinPct}%;background:${aoMinPct >= 90 ? '#ff7285' : aoMinPct >= 70 ? '#f59e0b' : '#62d6a5'}"></i></div>
        <div class="muted" style="font-size:11px">Angel One Daily Requests${au.configured_keys > 1 ? ` (${Math.round(au.configured_keys)} accounts combined)` : ''}: <b>${Math.round(au.daily_used || 0)} / ${Math.round(au.daily_allowance || 5000)}</b> req (${aoDayPct}%)</div>
        <div class="quota-bar"><i style="width:${aoDayPct}%;background:${aoDayPct >= 90 ? '#ff7285' : aoDayPct >= 75 ? '#f59e0b' : '#60a5fa'}"></i></div>
        ` : ''}
        ${showFyersBar ? `
        <div class="muted" style="font-size:11px;margin-top:4px">FYERS Minute Guard${fu.configured_keys > 1 ? ` (${Math.round(fu.configured_keys)} accounts combined)` : ''}: <b>${Math.round(fu.minute_used || 0)} / ${Math.round(fu.minute_allowance || 45)}</b> req/min (${fyMinPct}%)</div>
        <div class="quota-bar"><i style="width:${fyMinPct}%;background:${fyMinPct >= 90 ? '#ff7285' : fyMinPct >= 70 ? '#f59e0b' : '#62d6a5'}"></i></div>
        <div class="muted" style="font-size:11px">FYERS Daily Requests${fu.configured_keys > 1 ? ` (${Math.round(fu.configured_keys)} accounts combined)` : ''}: <b>${Math.round(fu.daily_used || 0)} / ${Math.round(fu.daily_allowance || 10000)}</b> req (${fyDayPct}%)</div>
        <div class="quota-bar"><i style="width:${fyDayPct}%;background:${fyDayPct >= 90 ? '#ff7285' : fyDayPct >= 75 ? '#f59e0b' : '#60a5fa'}"></i></div>
        ` : ''}
      </div>`;
  }

  const incHost = $('#api-incidents-table');
  if (incHost) {
    const incs = (health.recent_incidents || []).map(x => ({
      Time: fmtShortTime(x.requested_at),
      Provider: x.provider,
      Category: x.error_category,
      HTTP: x.http_code ?? '—',
      Endpoint: x.endpoint,
      Error: x.error,
    }));
    incHost.innerHTML = table(incs, ['Time', 'Provider', 'Category', 'HTTP', 'Endpoint', 'Error']);
  }
}

function fmtProfitFactor(pf, grossProfit) {
  if (pf != null && !isNaN(Number(pf))) return Number(pf).toFixed(2);
  return Number(grossProfit || 0) > 0 ? '∞' : '—';
}

function fmtOptMoneyHtml(val, currency, hasCurrencyActivity) {
  const num = Number(val || 0);
  if (!hasCurrencyActivity && num === 0) return '<span class="val-dim">—</span>';
  const cls = num > 0 ? 'val-pos' : num < 0 ? 'val-neg' : 'val-dim';
  return `<span class="${cls}">${esc(fmtPnl(num, currency))}</span>`;
}

function winRatePillHtml(winRate, decidedCount) {
  if (!decidedCount) return '<span class="win-pill w-none">—</span>';
  const w = Number(winRate || 0);
  const cls = w >= 60 ? 'w-hi' : w >= 45 ? 'w-mid' : 'w-low';
  return `<span class="win-pill ${cls}">${esc(w)}%</span>`;
}

function buildCgMergedItems() {
  const map = new Map();
  for (const item of (cgState.channelItems || [])) {
    if (!item?.channel) continue;
    map.set(item.channel.toLowerCase(), {
      channel: item.channel,
      categories: Array.isArray(item.categories) ? item.categories : [],
      signal_count: Number(item.signal_count || 0),
    });
  }
  for (const ch of [...(cgState.availableChannels || []), ...cgState.selectedChannels]) {
    const key = String(ch || '').trim().toLowerCase();
    if (!key || map.has(key)) continue;
    map.set(key, { channel: ch, categories: [], signal_count: 0 });
  }
  return [...map.values()].sort((a, b) => a.channel.localeCompare(b.channel));
}

function renderCgCategoryPills(allItems) {
  const host = $('#cg-category-pills');
  if (!host) return;
  const counts = new Map();
  for (const it of allItems) {
    const cats = it.categories.length ? it.categories : ['Uncategorized'];
    for (const c of cats) counts.set(c, (counts.get(c) || 0) + 1);
  }
  const preferredOrder = ['Index Options', 'Stock Options', 'MCX', 'Forex', 'Crypto'];
  const orderedCats = [
    ...preferredOrder.filter(c => counts.has(c)),
    ...[...counts.keys()].filter(c => !preferredOrder.includes(c)).sort(),
  ];
  const active = cgState.activeCategory || '';
  const selCnt = [...cgState.selectedChannels].length;
  host.innerHTML = [
    `<button type="button" class="cg-cat-pill ${active === '' ? 'active' : ''}" data-cg-cat="">All <span>${allItems.length}</span></button>`,
    ...orderedCats.map(c => `<button type="button" class="cg-cat-pill ${active === c ? 'active' : ''}" data-cg-cat="${esc(c)}">${esc(c)} <span>${counts.get(c)}</span></button>`),
    `<button type="button" class="cg-cat-pill ${active === '__SELECTED__' ? 'active' : ''}" data-cg-cat="__SELECTED__">Selected Only <span>${selCnt}</span></button>`,
  ].join('');
  host.querySelectorAll('.cg-cat-pill').forEach(btn => {
    btn.onclick = () => {
      cgState.activeCategory = btn.dataset.cgCat || '';
      renderCgChecklist();
    };
  });
}

function renderCgChecklist() {
  const host = $('#cg-channel-checklist');
  if (!host) return;
  const allItems = buildCgMergedItems();
  renderCgCategoryPills(allItems);

  const q = ($('#cg-channel-search')?.value || '').trim().toLowerCase();
  const activeCat = cgState.activeCategory || '';
  const selectedLower = new Set([...cgState.selectedChannels].map(s => s.toLowerCase()));

  const visible = allItems.filter(it => {
    if (activeCat === '__SELECTED__' && !selectedLower.has(it.channel.toLowerCase())) return false;
    if (activeCat && activeCat !== '__SELECTED__') {
      const cats = it.categories.length ? it.categories : ['Uncategorized'];
      if (!cats.some(c => c.toLowerCase() === activeCat.toLowerCase())) return false;
    }
    if (q && !it.channel.toLowerCase().includes(q)) return false;
    return true;
  });

  cgState.visibleChannels = visible.map(v => v.channel);
  if ($('#cg-selected-count')) $('#cg-selected-count').textContent = `${cgState.selectedChannels.size} selected`;
  if ($('#cg-visible-count')) $('#cg-visible-count').textContent = `(${visible.length} showing)`;

  if (!visible.length) {
    host.innerHTML = '<p class="muted" style="margin:6px">No channels match the current category and search filters.</p>';
    return;
  }
  host.innerHTML = visible.map(it => {
    const ch = it.channel;
    const isChecked = selectedLower.has(ch.toLowerCase());
    const metaParts = [];
    if (it.categories.length) metaParts.push(it.categories.join(', '));
    if (it.signal_count > 0) metaParts.push(`${it.signal_count} sig`);
    return `<label class="cg-check-item ${isChecked ? 'is-checked' : ''}">
      <input type="checkbox" class="cg-ch-box" data-channel="${esc(ch)}" ${isChecked ? 'checked' : ''}>
      <span class="cg-item-body">
        <span class="cg-item-name">${esc(ch)}</span>
        ${metaParts.length ? `<span class="cg-item-meta">${esc(metaParts.join(' • '))}</span>` : ''}
      </span>
    </label>`;
  }).join('');
  host.querySelectorAll('.cg-ch-box').forEach(box => {
    box.onchange = () => {
      const ch = box.dataset.channel;
      if (!ch) return;
      if (box.checked) cgState.selectedChannels.add(ch);
      else {
        for (const s of [...cgState.selectedChannels]) {
          if (s.toLowerCase() === ch.toLowerCase()) cgState.selectedChannels.delete(s);
        }
      }
      box.closest('.cg-check-item')?.classList.toggle('is-checked', box.checked);
      if ($('#cg-selected-count')) $('#cg-selected-count').textContent = `${cgState.selectedChannels.size} selected`;
      renderCgCategoryPills(allItems);
    };
  });
}

function openChannelGroupEditor(group = null) {
  const ed = $('#channel-group-editor');
  if (!ed) return;
  cgState.editingId = group ? group.id : null;
  cgState.activeCategory = '';
  cgState.selectedChannels = new Set(group && Array.isArray(group.channels) ? group.channels : []);
  if ($('#cg-editor-title')) $('#cg-editor-title').textContent = group ? `Edit Group: ${group.name}` : 'Create Channel Group';
  if ($('#cg-name')) $('#cg-name').value = group ? group.name : '';
  if ($('#cg-description')) $('#cg-description').value = group ? (group.description || '') : '';
  if ($('#cg-channel-search')) $('#cg-channel-search').value = '';
  if ($('#cg-custom-channel')) $('#cg-custom-channel').value = '';
  if ($('#cg-editor-msg')) $('#cg-editor-msg').textContent = '';
  if ($('#cg-delete-btn')) $('#cg-delete-btn').style.display = group ? '' : 'none';
  ed.style.display = '';
  renderCgChecklist();
}

function closeChannelGroupEditor() {
  const ed = $('#channel-group-editor');
  if (ed) ed.style.display = 'none';
  cgState.editingId = null;
}

async function loadChannelGroupsAndAnalytics(preloadedFilters = null) {
  const [filters, grpRes] = await Promise.all([
    preloadedFilters ? Promise.resolve(preloadedFilters) : api('/api/v1/signals/filters'),
    api('/api/v1/channel-groups'),
  ]);
  const groups = grpRes.groups || [];
  cgState.groups = groups;
  cgState.availableChannels = grpRes.available_channels || filters.channels || [];
  cgState.channelItems = grpRes.available_channel_items || [];
  if ($('#channel-group-editor')?.style.display !== 'none') renderCgChecklist();

  const gCatSel = $('#group-analytics-category');
  if (gCatSel) {
    gCatSel.innerHTML = '<option value="">All categories</option>' + (filters.categories || []).map(c => `<option>${esc(c)}</option>`).join('');
    gCatSel.value = gf.category;
  }
  const grpOpts = '<option value="">All groups (compare)</option>' + groups.map(g => `<option value="${esc(g.id)}">${esc(g.name)} (${esc(g.member_count)})</option>`).join('');
  if ($('#group-analytics-group')) {
    $('#group-analytics-group').innerHTML = grpOpts;
    $('#group-analytics-group').value = gf.group_id;
  }
  if ($('#analytics-group')) {
    $('#analytics-group').innerHTML = '<option value="">All groups</option>' + groups.map(g => `<option value="${esc(g.id)}">${esc(g.name)} (${esc(g.member_count)})</option>`).join('');
    $('#analytics-group').value = af.group_id;
  }
  if ($('#group-analytics-status')) $('#group-analytics-status').value = gf.verification_status;
  if ($('#group-analytics-date-from')) $('#group-analytics-date-from').value = gf.date_from;
  if ($('#group-analytics-date-to')) $('#group-analytics-date-to').value = gf.date_to;
  if ($('#group-analytics-pnl-basis')) $('#group-analytics-pnl-basis').value = gf.pnl_basis;
  if ($('#group-analytics-entry-mode')) $('#group-analytics-entry-mode').value = gf.entry_mode;
  if ($('#group-analytics-execution-mode')) $('#group-analytics-execution-mode').value = gf.execution_mode;

  const q = new URLSearchParams(gf);
  [...q].forEach(([k, v]) => !v && q.delete(k));
  const data = await api('/api/v1/analytics/channel-groups' + (q.size ? '?' + q : ''));
  const rows = data.groups || [];
  const host = $('#group-analytics-table');
  if (!host) return;
  if (!rows.length) {
    host.innerHTML = '<p class="muted" style="padding:14px">No channel groups yet. Click "+ New Group" to bundle related channels for grouped P&amp;L comparison.</p>';
    return;
  }
  const basisLbl = { tp1: 'TP1', tp2: 'TP2', tp3: 'TP3', highest_tp: 'Best TP' }[gf.pnl_basis] || 'TP1';
  const entryLbl = { combined: 'Default', avg: 'Avg Entry', entry1: 'Entry 1', entry2: 'Entry 2' }[gf.entry_mode] || 'Default';
  host.innerHTML = `<table><thead><tr>
    <th>Group</th><th class="num">Members</th><th class="num">Signals</th><th class="num">Trades</th><th class="num">Verified</th><th class="num">Win % (${esc(entryLbl)})</th>
    <th class="num">${esc(entryLbl)} ${esc(basisLbl)} INR</th><th class="num">${esc(entryLbl)} ${esc(basisLbl)} USD</th><th class="num">Entry Scenes (Avg / E1 / E2)</th><th class="num">PF (INR / USD)</th><th class="num">Avg Return</th><th class="num">Max Drawdown</th><th class="num">TP1+ / SL</th><th>Actions</th>
  </tr></thead><tbody>${rows.map(r => {
    const hasInr = Number(r.pnl_inr || 0) !== 0 || Number(r.gross_profit_inr || 0) > 0 || Number(r.gross_loss_inr || 0) > 0;
    const hasUsd = Number(r.pnl_usd || 0) !== 0 || Number(r.gross_profit_usd || 0) > 0 || Number(r.gross_loss_usd || 0) > 0;
    const pfStr = `${fmtProfitFactor(r.profit_factor_inr, r.gross_profit_inr)} / ${fmtProfitFactor(r.profit_factor_usd, r.gross_profit_usd)}`;
    const avgInr = hasInr ? fmtPnl(r.avg_return_inr, 'INR') : '—';
    const avgUsd = hasUsd ? fmtPnl(r.avg_return_usd, 'USD') : '—';
    const ddInr = Number(r.max_drawdown_inr || 0) > 0 ? fmtPnl(-r.max_drawdown_inr, 'INR') : '—';
    const ddUsd = Number(r.max_drawdown_usd || 0) > 0 ? fmtPnl(-r.max_drawdown_usd, 'USD') : '—';
    const fmtScenePnl = (inr, usd, wr) => {
      const m = hasInr ? fmtPnl(inr, 'INR') : (hasUsd ? fmtPnl(usd, 'USD') : '—');
      return `${wr}% (${m})`;
    };
    const scenesSummary = `Avg ${fmtScenePnl(r.avg_entry_pnl_inr, r.avg_entry_pnl_usd, r.avg_entry_win_rate)} | E1 ${fmtScenePnl(r.entry1_pnl_inr, r.entry1_pnl_usd, r.entry1_win_rate)} | E2 ${fmtScenePnl(r.entry2_pnl_inr, r.entry2_pnl_usd, r.entry2_win_rate)}`;
    const pills = (r.channels || []).slice(0, 4).map(c => `<span class="cg-pill">${esc(c)}</span>`).join('')
      + ((r.channels || []).length > 4 ? `<span class="cg-pill">+${r.channels.length - 4}</span>` : '');
    return `<tr>
      <td><strong>${esc(r.group_name)}</strong>${r.description ? `<div class="muted" style="font-size:11px">${esc(r.description)}</div>` : ''}<div class="cg-member-pills">${pills || '<span class="muted" style="font-size:11px">No channels</span>'}</div></td>
      <td class="num">${esc(r.member_count)} <span class="val-dim">(${esc(r.active_member_channels)})</span></td>
      <td class="num">${esc(r.signal_count)}</td>
      <td class="num">${esc(r.trade_count)} <span class="val-dim">(${esc(r.decided_trades)})</span></td>
      <td class="num">${esc(r.verified_count)}/${esc(r.signal_count)} <span class="val-dim">(${esc(r.verified_coverage_pct)}%)</span></td>
      <td class="num">${winRatePillHtml(r.win_rate, r.decided_trades)}</td>
      <td class="num">${fmtOptMoneyHtml(r.pnl_inr, 'INR', hasInr)}</td>
      <td class="num">${fmtOptMoneyHtml(r.pnl_usd, 'USD', hasUsd)}</td>
      <td class="num"><span class="val-dim" style="font-size:11px">${esc(scenesSummary)}</span></td>
      <td class="num">${esc(pfStr)}</td>
      <td class="num"><span class="val-dim">${esc(avgInr)} / ${esc(avgUsd)}</span></td>
      <td class="num"><span class="${(ddInr !== '—' || ddUsd !== '—') ? 'val-neg' : 'val-dim'}">${esc(ddInr)} / ${esc(ddUsd)}</span></td>
      <td class="num">${esc(r.tp1_hits)} / ${esc(r.sl_only_hits)}${Number(r.breakeven_cycles || 0) > 0 ? `<div style="margin-top:2px"><span class="pill ${r.breakeven_confidence_tier === 'HIGH' ? 'badge-green' : r.breakeven_confidence_tier === 'MEDIUM' ? 'badge-blue' : 'badge-orange'}">BE&times;${esc(r.breakeven_cycles)}${r.avg_breakeven_confidence != null ? ` ${esc(r.breakeven_confidence_tier || '')} ${esc(r.avg_breakeven_confidence)}` : ''}</span></div>` : ''}</td>
      <td class="actions">
        <button type="button" class="cg-focus-btn" data-id="${esc(r.group_id)}">Filter</button>
        <button type="button" class="cg-edit-btn" data-id="${esc(r.group_id)}">Edit</button>
        <button type="button" class="btn-danger cg-del-btn" data-id="${esc(r.group_id)}">Delete</button>
      </td>
    </tr>`;
  }).join('')}</tbody></table>`;

  host.querySelectorAll('.cg-focus-btn').forEach(b => {
    b.onclick = () => {
      af.group_id = b.dataset.id || '';
      loadAnalytics();
    };
  });
  host.querySelectorAll('.cg-edit-btn').forEach(b => {
    b.onclick = () => {
      const grp = cgState.groups.find(g => String(g.id) === String(b.dataset.id));
      if (grp) openChannelGroupEditor(grp);
    };
  });
  host.querySelectorAll('.cg-del-btn').forEach(b => {
    b.onclick = async () => {
      await api(`/api/v1/channel-groups/${encodeURIComponent(b.dataset.id)}`, { method: 'DELETE' });
      if (String(gf.group_id) === String(b.dataset.id)) gf.group_id = '';
      if (String(af.group_id) === String(b.dataset.id)) af.group_id = '';
      if (String(cgState.editingId) === String(b.dataset.id)) closeChannelGroupEditor();
      await loadAnalytics();
    };
  });
}

function renderAnalyticsTableAndKpis() {
  const basisLbl = analyticsTableState.basisLbl || 'TP1';
  const entryLbl = analyticsTableState.entryLbl || 'Default';
  const q = (analyticsTableState.search || '').trim().toLowerCase();
  const filtered = (analyticsTableState.rows || []).filter(r => !q || String(r.channel || '').toLowerCase().includes(q));

  const totSignals = filtered.reduce((s, r) => s + Number(r.total || 0), 0);
  const totTargets = filtered.reduce((s, r) => s + Number(r.targets || 0), 0);
  const totStops = filtered.reduce((s, r) => s + Number(r.stops || 0), 0);
  const totDecided = totTargets + totStops;
  const ovWin = totDecided > 0 ? ((totTargets / totDecided) * 100).toFixed(1) : null;
  const totInr = filtered.reduce((s, r) => s + Number(r.pnl_inr || 0), 0);
  const totUsd = filtered.reduce((s, r) => s + Number(r.pnl_usd || 0), 0);

  const kpiHost = $('#analytics-kpi-strip');
  if (kpiHost) {
    kpiHost.innerHTML = `
      <div class="akpi-card"><div class="akpi-lbl">Filtered Channels</div><div class="akpi-val">${esc(filtered.length)}</div></div>
      <div class="akpi-card"><div class="akpi-lbl">Entry Mode / Basis</div><div class="akpi-val" style="font-size:14px">${esc(entryLbl)} &bull; ${esc(basisLbl)}</div></div>
      <div class="akpi-card"><div class="akpi-lbl">Signals (${esc(totDecided)} decided)</div><div class="akpi-val">${esc(totSignals)}</div></div>
      <div class="akpi-card"><div class="akpi-lbl">Overall Win Rate</div><div class="akpi-val ${ovWin != null && Number(ovWin) >= 50 ? 'green-txt' : ''}">${ovWin != null ? esc(ovWin) + '%' : '—'}</div></div>
      <div class="akpi-card"><div class="akpi-lbl">Net ${esc(basisLbl)} INR</div><div class="akpi-val ${totInr > 0 ? 'green-txt' : totInr < 0 ? 'red' : ''}">${totInr !== 0 ? esc(fmtPnl(totInr, 'INR')) : '—'}</div></div>
      <div class="akpi-card"><div class="akpi-lbl">Net ${esc(basisLbl)} USD</div><div class="akpi-val ${totUsd > 0 ? 'green-txt' : totUsd < 0 ? 'red' : ''}">${totUsd !== 0 ? esc(fmtPnl(totUsd, 'USD')) : '—'}</div></div>`;
  }

  const host = $('#analytics-table');
  if (!host) return;
  if (!filtered.length) {
    host.innerHTML = '<p class="muted" style="padding:14px">No channel analytics match the active filters.</p>';
    return;
  }

  const sortKey = analyticsTableState.sortBy || 'total';
  const dirMult = analyticsTableState.sortDir === 'asc' ? 1 : -1;
  const sorted = [...filtered].sort((a, b) => {
    const valOf = (x) => {
      switch (sortKey) {
        case 'channel': return String(x.channel || '').toLowerCase();
        case 'win_rate': return Number(x.win_rate || 0);
        case 'tp1_hits': return Number(x.tp1_hits ?? x.targets ?? 0);
        case 'stops': return Number(x.stops || 0);
        case 'pnl_inr': return Number(x.pnl_inr || 0);
        case 'pnl_usd': return Number(x.pnl_usd || 0);
        case 'today': return Number(x.today_tp || 0) - Number(x.today_sl || 0);
        default: return Number(x.total || 0);
      }
    };
    const va = valOf(a), vb = valOf(b);
    if (va < vb) return -1 * dirMult;
    if (va > vb) return 1 * dirMult;
    return String(a.channel || '').localeCompare(String(b.channel || ''));
  });

  const thSort = (key, label, isNum = true) => {
    const active = sortKey === key;
    const arrow = active ? (analyticsTableState.sortDir === 'asc' ? ' ▲' : ' ▼') : '';
    return `<th class="${isNum ? 'num ' : ''}sortable ${active ? 'sort-active' : ''}" data-sort="${esc(key)}">${esc(label)}${arrow}</th>`;
  };

  host.innerHTML = `<table><thead><tr>
    ${thSort('channel', 'Channel', false)}${thSort('total', 'Total')}${thSort('win_rate', `Win % (${entryLbl})`)}
    ${thSort('tp1_hits', 'TP1+')}<th class="num">TP2+</th><th class="num">TP3+</th><th class="num">All TPs</th><th class="num">TP→SL</th>
    ${thSort('stops', 'SL Only')}<th class="num">BE Cycles / Conf</th>${thSort('pnl_inr', `${basisLbl} INR`)}${thSort('pnl_usd', `${basisLbl} USD`)}<th class="num">Avg / E1 / E2</th>${thSort('today', 'Today TP/SL')}
  </tr></thead><tbody>${sorted.map(r => {
    const cats = Array.isArray(r.categories) ? r.categories : [];
    const grps = Array.isArray(r.groups) ? r.groups : [];
    const hasInr = Number(r.pnl_inr || 0) !== 0 || Number(r.today_pnl_inr || 0) !== 0 || cats.some(c => ['Index Options', 'Stock Options', 'MCX'].includes(c));
    const hasUsd = Number(r.pnl_usd || 0) !== 0 || Number(r.today_pnl_usd || 0) !== 0 || cats.some(c => ['Forex', 'Crypto'].includes(c));
    const fmtChScene = (inr, usd, wr) => {
      const m = hasInr ? fmtPnl(inr, 'INR') : (hasUsd ? fmtPnl(usd, 'USD') : '—');
      return `${wr}% ${m}`;
    };
    const chSceneLine = `Avg ${fmtChScene(r.avg_entry_pnl_inr, r.avg_entry_pnl_usd, r.avg_entry_win_rate)} | E1 ${fmtChScene(r.entry1_pnl_inr, r.entry1_pnl_usd, r.entry1_win_rate)} | E2 ${fmtChScene(r.entry2_pnl_inr, r.entry2_pnl_usd, r.entry2_win_rate)}`;
    const decided = Number(r.targets || 0) + Number(r.stops || 0);
    const catTags = cats.map(c => `<span class="ch-cat-tag">${esc(c)}</span>`).join('');
    const grpTags = grps.slice(0, 2).map(g => `<span class="ch-grp-tag">${esc(g)}</span>`).join('')
      + (grps.length > 2 ? `<span class="ch-grp-tag">+${grps.length - 2}</span>` : '');
    const todayTp = Number(r.today_tp || 0), todaySl = Number(r.today_sl || 0);
    const todayCell = (todayTp || todaySl) ? `<span class="val-pos">${todayTp}</span> / <span class="val-neg">${todaySl}</span>` : '<span class="val-dim">0 / 0</span>';
    return `<tr>
      <td><div class="ch-cell-title">${esc(r.channel)}</div>${(catTags || grpTags) ? `<div class="ch-cell-tags">${catTags}${grpTags}</div>` : ''}</td>
      <td class="num">${esc(r.total)}</td>
      <td class="num">${winRatePillHtml(r.win_rate, decided)}</td>
      <td class="num">${esc(r.tp1_hits ?? r.targets ?? 0)}</td>
      <td class="num">${esc(r.tp2_hits ?? 0)}</td>
      <td class="num">${esc(r.tp3_hits ?? 0)}</td>
      <td class="num">${esc(r.all_tp_hits ?? 0)}</td>
      <td class="num">${esc(r.tp_then_sl_hits ?? 0)}</td>
      <td class="num">${Number(r.stops || 0) > 0 ? `<span class="val-neg">${esc(r.stops)}</span>` : '<span class="val-dim">0</span>'}</td>
      <td class="num">${Number(r.breakeven_cycles || 0) > 0 ? `<span class="pill ${r.breakeven_confidence_tier === 'HIGH' ? 'badge-green' : r.breakeven_confidence_tier === 'MEDIUM' ? 'badge-blue' : 'badge-orange'}">BE&times;${esc(r.breakeven_cycles)}${r.avg_breakeven_confidence != null ? ` &bull; ${esc(r.breakeven_confidence_tier || '')} ${esc(r.avg_breakeven_confidence)}` : ''}</span>` : '<span class="val-dim">—</span>'}</td>
      <td class="num">${fmtOptMoneyHtml(r.pnl_inr, 'INR', hasInr)}</td>
      <td class="num">${fmtOptMoneyHtml(r.pnl_usd, 'USD', hasUsd)}</td>
      <td class="num"><span class="val-dim" style="font-size:11px">${esc(chSceneLine)}</span></td>
      <td class="num">${todayCell}</td>
    </tr>`;
  }).join('')}</tbody></table>`;

  host.querySelectorAll('th.sortable').forEach(th => {
    th.onclick = () => {
      const k = th.dataset.sort;
      if (!k) return;
      if (analyticsTableState.sortBy === k) {
        analyticsTableState.sortDir = analyticsTableState.sortDir === 'desc' ? 'asc' : 'desc';
      } else {
        analyticsTableState.sortBy = k;
        analyticsTableState.sortDir = k === 'channel' ? 'asc' : 'desc';
      }
      renderAnalyticsTableAndKpis();
    };
  });
}

async function loadAnalytics() {
  const filters = await api('/api/v1/signals/filters' + (af.category ? '?category=' + encodeURIComponent(af.category) : ''));
  await loadChannelGroupsAndAnalytics(af.category ? null : filters);
  const catSel = $('#analytics-category');
  const chanSel = $('#analytics-channel');
  if (catSel) {
    catSel.innerHTML = '<option value="">All categories</option>' + filters.categories.map(c => `<option>${esc(c)}</option>`).join('');
    catSel.value = af.category;
  }
  if (chanSel) {
    chanSel.innerHTML = '<option value="">All channels</option>' + filters.channels.map(c => `<option>${esc(c)}</option>`).join('');
    chanSel.value = af.channel;
  }
  if ($('#analytics-group')) $('#analytics-group').value = af.group_id;
  if ($('#analytics-date-from')) $('#analytics-date-from').value = af.date_from;
  if ($('#analytics-date-to')) $('#analytics-date-to').value = af.date_to;
  if ($('#analytics-pnl-basis')) $('#analytics-pnl-basis').value = af.pnl_basis;
  if ($('#analytics-entry-mode')) $('#analytics-entry-mode').value = af.entry_mode;
  if ($('#analytics-execution-mode')) $('#analytics-execution-mode').value = af.execution_mode;

  const q = new URLSearchParams(af);
  [...q].forEach(([k, v]) => !v && q.delete(k));
  const data = await api('/api/v1/analytics/channels' + (q.size ? '?' + q : ''));
  const basisLbl = { tp1: 'TP1', tp2: 'TP2', tp3: 'TP3', highest_tp: 'Best TP' }[af.pnl_basis] || 'TP1';
  const entryLbl = { combined: 'Default', avg: 'Average Entry', entry1: 'Entry 1', entry2: 'Entry 2' }[af.entry_mode] || 'Default';
  analyticsTableState.rows = Array.isArray(data) ? data : [];
  analyticsTableState.basisLbl = basisLbl;
  analyticsTableState.entryLbl = entryLbl;
  analyticsTableState.search = $('#analytics-search')?.value || '';
  renderAnalyticsTableAndKpis();
}

let bgHealthWindowMins = 360;
let lastBgHealthData = null;

function fmtBgDuration(sec) {
  const s = Math.max(0, Math.floor(sec || 0));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const r = s % 60;
  if (h > 0) return `${h}h ${m}m`;
  if (m > 0) return `${m}m ${r}s`;
  return `${r}s`;
}

function fmtBgTime(ms, withDate) {
  if (!ms) return '—';
  const d = new Date(ms);
  return withDate
    ? d.toLocaleString(undefined, { day: '2-digit', month: 'short', hour: '2-digit', minute: '2-digit', second: '2-digit' })
    : d.toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' });
}

function renderBackgroundHealth(data) {
  const panel = $('#bg-health-panel');
  if (!panel) return;
  if (!data || !data.available) {
    panel.innerHTML = '<p class="muted">Background watchdog telemetry is unavailable.</p>';
    return;
  }
  const nowMs = Date.now();
  const winMins = bgHealthWindowMins;
  const slotMins = winMins <= 60 ? 1 : (winMins <= 360 ? 5 : 15);
  const slotCount = Math.floor(winMins / slotMins);
  const endMin = Math.floor(nowMs / 60000);
  const startMin = endMin - winMins + 1;
  const bucketMap = new Map((data.buckets || []).map(b => [b.minute_epoch, b]));
  const liveStallStartMin = (data.expected_running && data.last_heartbeat_ms && (nowMs - data.last_heartbeat_ms) > 45000)
    ? Math.floor(data.last_heartbeat_ms / 60000)
    : Number.MAX_SAFE_INTEGER;

  const slots = [];
  for (let i = 0; i < slotCount; i++) {
    const sMin = startMin + i * slotMins;
    const eMin = sMin + slotMins - 1;
    let st = 'unknown', maxGap = 0, maxTick = 0;
    for (let m = sMin; m <= eMin; m++) {
      const b = bucketMap.get(m);
      const cur = b ? b.status : (m >= liveStallStartMin && m <= endMin ? 'stalled' : 'unknown');
      if (b) {
        maxGap = Math.max(maxGap, b.gap_seconds || 0);
        maxTick = Math.max(maxTick, b.max_tick_ms || 0);
      }
      if (st === 'stalled' || cur === 'stalled') st = 'stalled';
      else if (st === 'busy' || cur === 'busy') st = 'busy';
      else if (st === 'active' || cur === 'active') st = 'active';
      else if (st === 'stopped' || cur === 'stopped') st = 'stopped';
    }
    slots.push({ startMs: sMin * 60000, endMs: (eMin + 1) * 60000, status: st, maxGap, maxTick });
  }

  const uptimePct = Number(data.uptime_24h_pct ?? 100);
  const uptimeCls = uptimePct >= 98 ? 'green' : (uptimePct >= 90 ? 'amber' : 'red');
  const outages = Number(data.outage_count_24h || 0);
  const hbAgeSec = data.last_heartbeat_ms ? Math.max(0, Math.floor((nowMs - data.last_heartbeat_ms) / 1000)) : null;
  const liveStatus = (data.live_stall_seconds > 0)
    ? `<span class="pill badge-red">STALLED (${fmtBgDuration(data.live_stall_seconds)})</span>`
    : (data.service_running
      ? `<span class="pill badge-green">HEALTHY${hbAgeSec !== null ? ` • ${hbAgeSec}s ago` : ''}</span>`
      : `<span class="pill badge-orange">STOPPED</span>`);

  const barsHtml = slots.map((s, idx) =>
    `<div class="bg-bar st-${s.status}" data-slot-idx="${idx}" title="${fmtBgTime(s.startMs, false)}–${fmtBgTime(s.endMs, false)} • ${s.status.toUpperCase()}"></div>`
  ).join('');

  const osBanner = data.last_os_exit_reason
    ? `<div class="bg-os-banner"><strong>Last Android OS Process Termination:</strong> ${esc(data.last_os_exit_reason)}</div>`
    : '';

  const incRows = (data.incidents || []).slice(0, 30).map(inc => ({
    Type: inc.kind.replace(/_/g, ' ').toUpperCase(),
    'Went Inactive': fmtBgTime(inc.started_at_ms, true),
    Resumed: inc.ended_at_ms > inc.started_at_ms ? fmtBgTime(inc.ended_at_ms, true) : '—',
    Duration: inc.duration_sec > 0 ? fmtBgDuration(inc.duration_sec) : '—',
    Detail: inc.detail
  }));

  const winLabel = winMins <= 60 ? '1h' : (winMins <= 360 ? '6h' : '24h');
  const midLabel = winMins <= 60 ? '-30m' : (winMins <= 360 ? '-3h' : '-12h');

  panel.innerHTML = `
    <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
      <div>${liveStatus}</div>
      <div class="muted" style="font-size:12px">Last pulse: ${fmtBgTime(data.last_heartbeat_ms, true)}${data.last_scheduler_duration_ms ? ` • Last verify: ${data.last_scheduler_duration_ms}ms` : ''}</div>
    </div>
    <div class="bg-kpi-grid">
      <div class="bg-kpi"><div class="lbl">24h Uptime</div><div class="val ${uptimeCls}">${uptimePct.toFixed(1)}%</div></div>
      <div class="bg-kpi"><div class="lbl">Stalls / OS Kills (24h)</div><div class="val ${outages > 0 ? 'red' : 'green'}">${outages}</div></div>
      <div class="bg-kpi"><div class="lbl">Total Downtime (24h)</div><div class="val ${data.downtime_seconds_24h > 0 ? 'red' : ''}">${fmtBgDuration(data.downtime_seconds_24h)}</div></div>
      <div class="bg-kpi"><div class="lbl">OS Battery Mode</div><div class="val ${data.ignoring_battery_optimizations ? 'green' : 'amber'}">${data.ignoring_battery_optimizations ? 'Unrestricted' : 'Optimized'}</div></div>
    </div>
    <div class="bg-hud" id="bg-health-hud">
      <span>Hover any timeline bar to inspect exact minute status &amp; gap duration</span>
      <span class="muted">Max gap: ${fmtBgDuration(data.longest_gap_seconds_24h)}</span>
    </div>
    <div class="bg-timeline" id="bg-health-timeline">${barsHtml}</div>
    <div class="bg-axis"><span>-${winLabel}</span><span>${midLabel}</span><span>Now (${fmtBgTime(nowMs, false)})</span></div>
    <div class="bg-legend">
      <span><i class="bg-dot" style="background:#62d6a5"></i>Active</span>
      <span><i class="bg-dot" style="background:#60a5fa"></i>Busy / Slow Verify</span>
      <span><i class="bg-dot" style="background:#ff7285"></i>Stalled / Freeze / OS Killed</span>
      <span><i class="bg-dot" style="background:rgba(255,187,102,.65)"></i>Stopped</span>
    </div>
    ${osBanner}
    <h3 style="margin:6px 0 8px;font-size:13px">Recorded Stalls, OS Kills &amp; Lifecycle Events (${(data.incidents || []).length})</h3>
    <div class="table-wrap">${incRows.length ? table(incRows, ['Type', 'Went Inactive', 'Resumed', 'Duration', 'Detail']) : '<p class="muted">No stalls or unexpected kills recorded yet.</p>'}</div>
  `;

  const tl = $('#bg-health-timeline');
  const hud = $('#bg-health-hud');
  if (tl && hud) {
    tl.addEventListener('mouseover', ev => {
      const bar = ev.target.closest('.bg-bar');
      if (!bar) return;
      const s = slots[Number(bar.dataset.slotIdx)];
      if (!s) return;
      const metric = s.maxGap > 0 ? `Gap ${fmtBgDuration(s.maxGap)}` : (s.maxTick > 0 ? `Tick ${s.maxTick}ms` : 'Normal');
      hud.innerHTML = `<span>${fmtBgTime(s.startMs, false)}–${fmtBgTime(s.endMs, false)} • <strong>${s.status.toUpperCase()}</strong></span><span class="muted">${metric}</span>`;
    });
  }
}

async function loadBackgroundHealth() {
  try {
    lastBgHealthData = await api('/api/v1/service/health');
    renderBackgroundHealth(lastBgHealthData);
  } catch (_) {}
}

if ($('#bg-health-window-btns')) {
  $('#bg-health-window-btns').addEventListener('click', ev => {
    const btn = ev.target.closest('[data-bg-win]');
    if (!btn) return;
    bgHealthWindowMins = Number(btn.dataset.bgWin) || 360;
    $('#bg-health-window-btns').querySelectorAll('.ch-btn').forEach(b => b.classList.toggle('active', b === btn));
    if (lastBgHealthData) renderBackgroundHealth(lastBgHealthData);
  });
}
if ($('#bg-health-refresh-btn')) $('#bg-health-refresh-btn').onclick = () => loadBackgroundHealth();
if ($('#bg-health-clear-btn')) {
  $('#bg-health-clear-btn').onclick = async () => {
    await api('/api/v1/service/health/clear', { method: 'POST' });
    await loadBackgroundHealth();
  };
}

async function loadLogs() {
  await Promise.all([
    loadBackgroundHealth().catch(() => {}),
    loadApiHealth().catch(() => {})
  ]);
  $('#logs-table').innerHTML = table(await api('/api/v1/logs'), ['created_at', 'severity', 'source', 'message']);
}

function show(view) {
  if (view !== 'signals') {
    const fsChart = document.querySelector('.chart-box.chart-fullscreen');
    if (fsChart && typeof fsChart._exitFullscreen === 'function') fsChart._exitFullscreen();
    if (signalsAbortController) {
      try { signalsAbortController.abort(); } catch (_) {}
      signalsAbortController = null;
    }
  }
  if (view !== 'inbox') {
    closeInboxPreview();
    hideInboxHeatmapTooltip();
  }
  currentView = view;
  document.querySelectorAll('nav button,.view').forEach(x => x.classList.remove('active'));
  document.querySelector(`[data-view="${view}"]`).classList.add('active');
  $('#' + view).classList.add('active');
  $('#page-title').textContent = document.querySelector(`[data-view="${view}"]`).textContent;
  updateBatchBar();
  if (!authSessionToken) return;
  if (view !== 'market') {
    loadApiHealth({ maxAgeMs: 10000 }).catch(() => {});
  }

  const syncToken = ++activeViewSyncToken;
  const loaderMap = {
    overview,
    inbox: loadInboxView,
    notifications: notificationLog,
    integrations,
    signals: () => loadSignals(),
    multistrike: loadMultiStrikeView,
    playground: () => (typeof window.loadPlaygroundView === 'function' ? window.loadPlaygroundView() : Promise.resolve()),
    analyzer: loadFormatTrainerView,
    market: async () => { await loadApiHealth(); await coverage(); updateProviderUI(); },
    analytics: loadAnalytics,
    logs: loadLogs,
    settings: async () => {
      let x = await api('/api/v1/settings');
      Object.entries(x).forEach(([k, v]) => $('#settings-form')[k] && ($('#settings-form')[k].value = v));
      await loadDefaultSlSettings();
    }
  };
  const fn = loaderMap[view];
  if (!fn) {
    setViewSyncing(false);
    return;
  }
  const hasWarmSnapshot = viewVisitedCache.has(view);
  setViewSyncing(true, hasWarmSnapshot ? 'Refreshing...' : 'Loading...');
  Promise.resolve()
    .then(() => fn())
    .then(() => { viewVisitedCache.add(view); })
    .catch(err => {
      if (err && err.name !== 'AbortError') console.error(`Failed loading view ${view}:`, err);
    })
    .finally(() => {
      if (syncToken === activeViewSyncToken) setViewSyncing(false);
    });
}

// Event bindings
$('#close-parse-review').onclick = closeReviewDrawer;
if ($('#review-drawer-backdrop')) {
  $('#review-drawer-backdrop').onclick = e => {
    if (e.target === $('#review-drawer-backdrop')) closeReviewDrawer();
  };
}
window.addEventListener('keydown', e => {
  if (e.key === 'Escape') {
    const fsChart = document.querySelector('.chart-box.chart-fullscreen');
    if (fsChart && typeof fsChart._exitFullscreen === 'function') { fsChart._exitFullscreen(); return; }
    if ($('#review-drawer-backdrop')?.classList.contains('open')) { closeReviewDrawer(); return; }
    if (currentView === 'inbox' && inboxState.previewSignalId != null) { closeInboxPreview(); return; }
    if (currentView === 'inbox' && inboxState.statsOpen) {
      inboxState.statsOpen = false;
      renderInboxStatsPopover(null);
      $('#inbox-stats-btn')?.classList.remove('active');
    }
  }
});
document.querySelectorAll('nav button').forEach(b => b.onclick = () => show(b.dataset.view));
$('#lock-session-btn').onclick = () => { authSessionToken = ''; showAuthModal('Session locked.'); };

$('#lan-auth-form').onsubmit = async e => {
  e.preventDefault();
  const btn = $('#lan-pair-submit');
  const rawToken = ($('#lan-token-input').value || '').trim();
  $('#lan-auth-error').textContent = '';
  await busy(btn, 'Connecting...', async () => {
    try {
      const resp = await fetch('/api/v1/auth/pair', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Requested-With': 'SignalAnalyzerDashboard' },
        body: JSON.stringify({ token: rawToken }),
      });
      const data = await resp.json();
      if (!resp.ok || !data.session_token) {
        $('#lan-auth-error').textContent = data.error || 'Invalid access token.';
        return;
      }
      authSessionToken = data.session_token;
      $('#lan-token-input').value = '';
      hideAuthModal();
      connectWebSocket();
      show(currentView);
    } catch (err) {
      $('#lan-auth-error').textContent = 'Could not reach Android host: ' + err.message;
    }
  });
};

function resetAllSignalFilters() {
  sf = { group_id: '', category: '', channel: '', status: '', tp_filter: '', pnl_basis: 'tp1', entry_mode: 'combined', execution_mode: 'standard', date_from: '', date_to: '', notification_filter: 'primary' };
  signalSearchQuery = '';
  if ($('#signal-search')) $('#signal-search').value = '';
  loadSignals();
}

$('#refresh-signals').onclick = () => busy($('#refresh-signals'), 'Refreshing...', loadSignals);
if ($('#open-review-queue-btn')) $('#open-review-queue-btn').onclick = openReviewQueue;
if ($('#toggle-signal-filters')) {
  $('#toggle-signal-filters').onclick = () => {
    const drawer = $('#signal-filter-drawer');
    if (drawer) drawer.classList.toggle('open');
  };
}
if ($('#drawer-done-filters')) {
  $('#drawer-done-filters').onclick = () => $('#signal-filter-drawer')?.classList.remove('open');
}
if ($('#drawer-reset-filters')) $('#drawer-reset-filters').onclick = resetAllSignalFilters;
if ($('#signal-search')) {
  $('#signal-search').oninput = e => {
    signalSearchQuery = e.target.value || '';
    renderActiveFilterChips();
    renderSignalTable(getFilteredVisibleSignals(), { skipChartRefresh: true });
    clearTimeout(signalSearchDebounceTimer);
    signalSearchDebounceTimer = setTimeout(() => {
      loadSignals({ skipChartRefresh: true }).catch(() => {});
    }, 250);
  };
}
if ($('#group-filter')) $('#group-filter').onchange = e => { sf.group_id = e.target.value; loadSignals(); };
$('#channel-filter').onchange = e => { sf.channel = e.target.value; loadSignals(); };
$('#verification-filter').onchange = e => { sf.status = e.target.value; loadSignals(); };
if ($('#tp-filter')) $('#tp-filter').onchange = e => { sf.tp_filter = e.target.value; loadSignals(); };
if ($('#pnl-basis-filter')) $('#pnl-basis-filter').onchange = e => { sf.pnl_basis = e.target.value; loadSignals(); };
if ($('#entry-mode-filter')) $('#entry-mode-filter').onchange = e => { sf.entry_mode = e.target.value; loadSignals(); };
if ($('#execution-mode-filter')) $('#execution-mode-filter').onchange = e => { sf.execution_mode = e.target.value; loadSignals(); };
if ($('#signal-date-from')) $('#signal-date-from').onchange = e => { sf.date_from = e.target.value; loadSignals(); };
if ($('#signal-date-to')) $('#signal-date-to').onchange = e => { sf.date_to = e.target.value; loadSignals(); };
$('#notification-type-filter').onchange = e => { sf.notification_filter = e.target.value; loadSignals(); };
$('#clear-signal-filters').onclick = resetAllSignalFilters;

if ($('#new-channel-group-btn')) $('#new-channel-group-btn').onclick = () => openChannelGroupEditor(null);
if ($('#refresh-group-analytics')) $('#refresh-group-analytics').onclick = () => busy($('#refresh-group-analytics'), 'Refreshing...', loadChannelGroupsAndAnalytics);
if ($('#group-analytics-group')) $('#group-analytics-group').onchange = e => { gf.group_id = e.target.value; loadChannelGroupsAndAnalytics(); };
if ($('#group-analytics-category')) $('#group-analytics-category').onchange = e => { gf.category = e.target.value; loadChannelGroupsAndAnalytics(); };
if ($('#group-analytics-status')) $('#group-analytics-status').onchange = e => { gf.verification_status = e.target.value; loadChannelGroupsAndAnalytics(); };
if ($('#group-analytics-date-from')) $('#group-analytics-date-from').onchange = e => { gf.date_from = e.target.value; loadChannelGroupsAndAnalytics(); };
if ($('#group-analytics-date-to')) $('#group-analytics-date-to').onchange = e => { gf.date_to = e.target.value; loadChannelGroupsAndAnalytics(); };
if ($('#group-analytics-pnl-basis')) $('#group-analytics-pnl-basis').onchange = e => { gf.pnl_basis = e.target.value; loadChannelGroupsAndAnalytics(); };
if ($('#group-analytics-entry-mode')) $('#group-analytics-entry-mode').onchange = e => { gf.entry_mode = e.target.value; loadChannelGroupsAndAnalytics(); };
if ($('#group-analytics-execution-mode')) $('#group-analytics-execution-mode').onchange = e => { gf.execution_mode = e.target.value; loadChannelGroupsAndAnalytics(); };
if ($('#clear-group-analytics-filters')) $('#clear-group-analytics-filters').onclick = () => { gf = { group_id: '', category: '', verification_status: '', date_from: '', date_to: '', pnl_basis: 'tp1', entry_mode: 'combined', execution_mode: 'standard' }; loadChannelGroupsAndAnalytics(); };
if ($('#cg-channel-search')) $('#cg-channel-search').oninput = () => renderCgChecklist();
if ($('#cg-add-custom-btn')) $('#cg-add-custom-btn').onclick = () => {
  const ch = ($('#cg-custom-channel')?.value || '').trim();
  if (!ch) return;
  cgState.selectedChannels.add(ch);
  if (!cgState.availableChannels.includes(ch)) cgState.availableChannels.push(ch);
  if ($('#cg-custom-channel')) $('#cg-custom-channel').value = '';
  renderCgChecklist();
};
if ($('#cg-select-visible-btn')) $('#cg-select-visible-btn').onclick = () => {
  (cgState.visibleChannels || []).forEach(ch => cgState.selectedChannels.add(ch));
  renderCgChecklist();
};
if ($('#cg-clear-visible-btn')) $('#cg-clear-visible-btn').onclick = () => {
  const visLower = new Set((cgState.visibleChannels || []).map(c => c.toLowerCase()));
  for (const s of [...cgState.selectedChannels]) {
    if (visLower.has(s.toLowerCase())) cgState.selectedChannels.delete(s);
  }
  renderCgChecklist();
};
if ($('#cg-clear-members-btn')) $('#cg-clear-members-btn').onclick = () => { cgState.selectedChannels.clear(); renderCgChecklist(); };
if ($('#cg-cancel-btn')) $('#cg-cancel-btn').onclick = closeChannelGroupEditor;
if ($('#cg-save-btn')) $('#cg-save-btn').onclick = () => busy($('#cg-save-btn'), 'Saving...', async () => {
  const msg = $('#cg-editor-msg');
  const name = ($('#cg-name')?.value || '').trim();
  const description = ($('#cg-description')?.value || '').trim();
  const channels = [...cgState.selectedChannels];
  if (!name) { if (msg) msg.textContent = 'Group name is required.'; return; }
  try {
    if (cgState.editingId != null) {
      await api(`/api/v1/channel-groups/${encodeURIComponent(cgState.editingId)}`, { method: 'PUT', body: JSON.stringify({ name, description }) });
      await api(`/api/v1/channel-groups/${encodeURIComponent(cgState.editingId)}/members`, { method: 'PUT', body: JSON.stringify({ channels }) });
    } else {
      await api('/api/v1/channel-groups', { method: 'POST', body: JSON.stringify({ name, description, channels }) });
    }
    closeChannelGroupEditor();
    await loadAnalytics();
  } catch (e) {
    if (msg) msg.textContent = e.message || 'Failed to save channel group.';
  }
});
if ($('#cg-delete-btn')) $('#cg-delete-btn').onclick = () => busy($('#cg-delete-btn'), 'Deleting...', async () => {
  if (cgState.editingId == null) return;
  await api(`/api/v1/channel-groups/${encodeURIComponent(cgState.editingId)}`, { method: 'DELETE' });
  if (String(gf.group_id) === String(cgState.editingId)) gf.group_id = '';
  if (String(af.group_id) === String(cgState.editingId)) af.group_id = '';
  closeChannelGroupEditor();
  await loadAnalytics();
});

if ($('#refresh-analytics')) $('#refresh-analytics').onclick = () => busy($('#refresh-analytics'), 'Refreshing...', loadAnalytics);
if ($('#analytics-search')) $('#analytics-search').oninput = e => { analyticsTableState.search = e.target.value || ''; renderAnalyticsTableAndKpis(); };
if ($('#analytics-group')) $('#analytics-group').onchange = e => { af.group_id = e.target.value; loadAnalytics(); };
if ($('#analytics-category')) $('#analytics-category').onchange = e => { af.category = e.target.value; af.channel = ''; loadAnalytics(); };
if ($('#analytics-channel')) $('#analytics-channel').onchange = e => { af.channel = e.target.value; loadAnalytics(); };
if ($('#analytics-date-from')) $('#analytics-date-from').onchange = e => { af.date_from = e.target.value; loadAnalytics(); };
if ($('#analytics-date-to')) $('#analytics-date-to').onchange = e => { af.date_to = e.target.value; loadAnalytics(); };
if ($('#analytics-pnl-basis')) $('#analytics-pnl-basis').onchange = e => { af.pnl_basis = e.target.value; loadAnalytics(); };
if ($('#analytics-entry-mode')) $('#analytics-entry-mode').onchange = e => { af.entry_mode = e.target.value; loadAnalytics(); };
if ($('#analytics-execution-mode')) $('#analytics-execution-mode').onchange = e => { af.execution_mode = e.target.value; loadAnalytics(); };
if ($('#clear-analytics-filters')) $('#clear-analytics-filters').onclick = () => { af = { group_id: '', category: '', channel: '', date_from: '', date_to: '', pnl_basis: 'tp1', entry_mode: 'combined', execution_mode: 'standard' }; if ($('#analytics-search')) $('#analytics-search').value = ''; loadAnalytics(); };
if ($('#refresh-api-health')) $('#refresh-api-health').onclick = () => busy($('#refresh-api-health'), 'Refreshing...', loadApiHealth);

$('#refresh-notifications').onclick = () => busy($('#refresh-notifications'), 'Refreshing...', notificationLog);
['#notification-limit', '#notification-parsing-status', '#notification-log-type', '#notification-channel', '#notification-category', '#notification-date-from', '#notification-date-to'].forEach(id => { if ($(id)) $(id).onchange = notificationLog; });
$('#clear-notification-filters').onclick = () => {
  ['#notification-parsing-status', '#notification-channel', '#notification-category', '#notification-date-from', '#notification-date-to'].forEach(id => { if ($(id)) $(id).value = ''; });
  if ($('#notification-log-type')) $('#notification-log-type').value = 'all';
  $('#notification-limit').value = '50';
  notificationLog();
};

$('#sheets-form').onsubmit = async e => {
  e.preventDefault();
  let d = Object.fromEntries(new FormData(e.target));
  await api('/api/v1/integrations/google_sheets', { method: 'POST', body: JSON.stringify({ config: { apps_script_url: d.apps_script_url, worksheets: d.worksheets.split(',').map(x => x.trim()).filter(Boolean) }, secrets: { access_token: d.access_token } }) });
  await api('/api/v1/settings', { method: 'POST', body: JSON.stringify({ sync_interval_seconds: d.sync_interval_seconds, google_sheets_auto_sync: d.auto_sync }) });
  $('#sheets-result').textContent = 'Saved.';
};
$('#sheets-test').onclick = () => busy($('#sheets-test'), 'Syncing...', async () => { try { $('#sheets-result').textContent = JSON.stringify(await api('/api/v1/sync', { method: 'POST' })); } catch (e) { $('#sheets-result').textContent = e.message; } });
$('#sheets-history').onclick = $('#sheets-test').onclick;
$('#binance-config').onsubmit = async e => { e.preventDefault(); await api('/api/v1/integrations/binance', { method: 'POST', body: JSON.stringify({ config: Object.fromEntries(new FormData(e.target)), secrets: {} }) }); $('#binance-result').textContent = 'Saved.'; };
$('#binance-test').onclick = () => busy($('#binance-test'), 'Testing...', async () => { try { $('#binance-result').textContent = JSON.stringify(await api('/api/v1/binance/test', { method: 'POST' })); } catch (e) { $('#binance-result').textContent = e.message; } });
$('#twelve-form').onsubmit = async e => {
  e.preventDefault(); let d = Object.fromEntries(new FormData(e.target));
  const secrets = {};
  if ((d.api_key || '').trim()) secrets.api_key = d.api_key.trim();
  if ((d.backup_api_key || '').trim()) secrets.backup_api_key = d.backup_api_key.trim();
  await api('/api/v1/integrations/twelve_data', { method: 'POST', body: JSON.stringify({ config: { base_url: d.base_url, symbols: d.symbols.split(',').map(x => x.trim()).filter(Boolean), timezone: d.timezone, outputsize: 5000 }, secrets }) });
  e.target.api_key.value = '';
  if (e.target.backup_api_key) e.target.backup_api_key.value = '';
  $('#twelve-result').textContent = 'Saved; API key(s) encrypted in Android Keystore.';
  await integrations();
  loadApiHealth();
};
if ($('#twelve-test-primary')) $('#twelve-test-primary').onclick = () => busy($('#twelve-test-primary'), 'Testing...', async () => {
  try { $('#twelve-result').textContent = JSON.stringify(await api('/api/v1/twelve-data/test', { method: 'POST', body: JSON.stringify({ slot: 'primary' }) })); loadApiHealth(); } catch (e) { $('#twelve-result').textContent = e.message; }
});
if ($('#twelve-test-backup')) $('#twelve-test-backup').onclick = () => busy($('#twelve-test-backup'), 'Testing...', async () => {
  try { $('#twelve-result').textContent = JSON.stringify(await api('/api/v1/twelve-data/test', { method: 'POST', body: JSON.stringify({ slot: 'backup' }) })); loadApiHealth(); } catch (e) { $('#twelve-result').textContent = e.message; }
});
if ($('#twelve-clear-backup')) $('#twelve-clear-backup').onclick = async () => {
  if (!confirm('Remove saved Backup Twelve Data API key?')) return;
  try {
    await api('/api/v1/integrations/twelve_data/backup', { method: 'DELETE' });
    $('#twelve-result').textContent = 'Cleared Backup Twelve Data API key.';
    await integrations();
    loadApiHealth();
  } catch (e) { $('#twelve-result').textContent = e.message; }
};
$('#angel-form').onsubmit = async e => {
  e.preventDefault();
  const raw = Object.fromEntries(new FormData(e.target));
  const secrets = {};
  Object.entries(raw).forEach(([k, v]) => { if ((v || '').trim()) secrets[k] = v.trim(); });
  await api('/api/v1/integrations/angel_one', { method: 'POST', body: JSON.stringify({ config: {}, secrets }) });
  e.target.reset();
  $('#angel-result').textContent = 'Saved; credentials encrypted in Android Keystore.';
  await integrations();
  loadApiHealth();
};
$('#angel-test').onclick = () => busy($('#angel-test'), 'Testing...', async () => {
  try { $('#angel-result').textContent = JSON.stringify(await api('/api/v1/angel-one/test', { method: 'POST', body: JSON.stringify({ slot: 'primary' }) })); loadApiHealth(); } catch (e) { $('#angel-result').textContent = e.message; }
});
if ($('#angel-test-backup')) $('#angel-test-backup').onclick = () => busy($('#angel-test-backup'), 'Testing...', async () => {
  try { $('#angel-result').textContent = JSON.stringify(await api('/api/v1/angel-one/test', { method: 'POST', body: JSON.stringify({ slot: 'backup' }) })); loadApiHealth(); } catch (e) { $('#angel-result').textContent = e.message; }
});
if ($('#angel-clear-backup')) $('#angel-clear-backup').onclick = async () => {
  if (!confirm('Remove saved Backup Angel One credentials?')) return;
  try {
    await api('/api/v1/integrations/angel_one/backup', { method: 'DELETE' });
    $('#angel-result').textContent = 'Cleared Backup Angel One credentials.';
    await integrations();
    loadApiHealth();
  } catch (e) { $('#angel-result').textContent = e.message; }
};
$('#master-refresh').onclick = async () => { try { $('#angel-result').textContent = JSON.stringify(await api('/api/v1/angel-one/instruments/refresh', { method: 'POST' })); } catch (e) { $('#angel-result').textContent = e.message; } };
if ($('#fyers-form')) $('#fyers-form').onsubmit = async e => {
  e.preventDefault();
  const raw = Object.fromEntries(new FormData(e.target));
  const fyersSecretKeys = [
    'app_id', 'secret_id', 'totp_secret', 'pin', 'user_id', 'redirect_uri', 'access_token',
    'backup_app_id', 'backup_secret_id', 'backup_totp_secret', 'backup_pin', 'backup_user_id', 'backup_redirect_uri', 'backup_access_token'
  ];
  const secrets = {};
  fyersSecretKeys.forEach(k => {
    if ((raw[k] || '').trim()) secrets[k] = raw[k].trim();
  });
  const baseUrl = (raw.base_url || 'https://api-t1.fyers.in').trim();
  const routing = (raw.indian_market_provider || 'angel_one_then_fyers').trim();
  await api('/api/v1/integrations/fyers', { method: 'POST', body: JSON.stringify({ config: { base_url: baseUrl }, secrets }) });
  await api('/api/v1/settings', { method: 'POST', body: JSON.stringify({ indian_market_provider: routing }) });
  fyersSecretKeys.forEach(k => {
    if (e.target[k]) e.target[k].value = '';
  });
  $('#fyers-result').textContent = 'Saved; FYERS credentials encrypted in Android Keystore.';
  await integrations();
  loadApiHealth();
};
if ($('#fyers-routing-select')) $('#fyers-routing-select').onchange = async () => {
  try {
    await api('/api/v1/settings', { method: 'POST', body: JSON.stringify({ indian_market_provider: $('#fyers-routing-select').value }) });
    $('#fyers-result').textContent = `Routing updated: ${$('#fyers-routing-select').value}`;
  } catch (e) { $('#fyers-result').textContent = e.message; }
};
if ($('#fyers-open-login')) $('#fyers-open-login').onclick = async () => {
  try {
    const r = await api('/api/v1/fyers/login-url?slot=primary');
    window.open(r.url, '_blank', 'noopener');
    $('#fyers-result').textContent = 'Opened FYERS login in new tab. Copy the redirected URL (containing auth_code=) and paste it below to exchange for a daily token.';
  } catch (e) { $('#fyers-result').textContent = e.message; }
};
if ($('#fyers-exchange-code')) $('#fyers-exchange-code').onclick = () => busy($('#fyers-exchange-code'), 'Exchanging...', async () => {
  const val = ($('#fyers-auth-code-input')?.value || '').trim();
  if (!val) { $('#fyers-result').textContent = 'Paste the redirected URL or auth_code first.'; return; }
  try {
    const res = await api('/api/v1/fyers/exchange-authcode', { method: 'POST', body: JSON.stringify({ slot: 'primary', auth_code: val }) });
    if ($('#fyers-auth-code-input')) $('#fyers-auth-code-input').value = '';
    $('#fyers-result').textContent = JSON.stringify(res);
    await integrations();
    loadApiHealth();
  } catch (e) { $('#fyers-result').textContent = e.message; }
});
if ($('#fyers-generate-token')) $('#fyers-generate-token').onclick = () => busy($('#fyers-generate-token'), 'Generating...', async () => {
  try { $('#fyers-result').textContent = JSON.stringify(await api('/api/v1/fyers/token', { method: 'POST', body: JSON.stringify({ slot: 'primary' }) })); await integrations(); loadApiHealth(); } catch (e) { $('#fyers-result').textContent = e.message; }
});
if ($('#fyers-generate-backup-token')) $('#fyers-generate-backup-token').onclick = () => busy($('#fyers-generate-backup-token'), 'Generating...', async () => {
  try { $('#fyers-result').textContent = JSON.stringify(await api('/api/v1/fyers/token', { method: 'POST', body: JSON.stringify({ slot: 'backup' }) })); await integrations(); loadApiHealth(); } catch (e) { $('#fyers-result').textContent = e.message; }
});
if ($('#fyers-test')) $('#fyers-test').onclick = () => busy($('#fyers-test'), 'Testing...', async () => {
  try { $('#fyers-result').textContent = JSON.stringify(await api('/api/v1/fyers/test', { method: 'POST', body: JSON.stringify({ slot: 'primary' }) })); loadApiHealth(); } catch (e) { $('#fyers-result').textContent = e.message; }
});
if ($('#fyers-test-backup')) $('#fyers-test-backup').onclick = () => busy($('#fyers-test-backup'), 'Testing...', async () => {
  try { $('#fyers-result').textContent = JSON.stringify(await api('/api/v1/fyers/test', { method: 'POST', body: JSON.stringify({ slot: 'backup' }) })); loadApiHealth(); } catch (e) { $('#fyers-result').textContent = e.message; }
});
if ($('#fyers-clear-backup')) $('#fyers-clear-backup').onclick = async () => {
  if (!confirm('Remove saved Backup FYERS credentials?')) return;
  try {
    await api('/api/v1/integrations/fyers/backup', { method: 'DELETE' });
    $('#fyers-result').textContent = 'Cleared Backup FYERS credentials.';
    await integrations();
    loadApiHealth();
  } catch (e) { $('#fyers-result').textContent = e.message; }
};
if ($('#fyers-master-refresh')) $('#fyers-master-refresh').onclick = () => busy($('#fyers-master-refresh'), 'Refreshing...', async () => {
  try { $('#fyers-result').textContent = JSON.stringify(await api('/api/v1/fyers/instruments/refresh', { method: 'POST' })); } catch (e) { $('#fyers-result').textContent = e.message; }
});
$('#market-master-refresh').onclick = () => busy($('#market-master-refresh'), 'Refreshing...', async () => { try { const r = await api('/api/v1/angel-one/instruments/refresh', { method: 'POST' }); $('#candle-result').textContent = `Updated ${r.count} instruments.`; await loadAngelCatalog(true, true); } catch (e) { $('#candle-result').textContent = e.message; } });
$('#candle-provider').onchange = updateProviderUI;
$('#ao-category').onchange = () => { $('#ao-filter').value = ''; loadAngelCatalog(true, true); };
$('#ao-underlying').onchange = () => { $('#ao-filter').value = ''; loadAngelCatalog(false, true); };
$('#ao-expiry').onchange = () => loadAngelCatalog(false, false);
let aoTimer = null;
$('#ao-filter').oninput = () => { clearTimeout(aoTimer); aoTimer = setTimeout(() => loadAngelCatalog(false, false), 250); };
$('#ao-contract').onchange = syncResolvedSelection;
if ($('#fy-symbol')) $('#fy-symbol').oninput = syncResolvedSelection;
$('#td-symbol').onchange = syncResolvedSelection;
$('#bn-symbol').onchange = syncResolvedSelection;
$('#candle-interval').onchange = syncResolvedSelection;

$('#candle-form').onsubmit = async e => {
  e.preventDefault(); syncResolvedSelection();
  let d = Object.fromEntries(new FormData(e.target));
  let url = d.provider === 'twelve_data' ? '/api/v1/twelve-data/candles'
    : d.provider === 'angel_one' ? '/api/v1/angel-one/candles'
    : d.provider === 'fyers' ? '/api/v1/fyers/candles'
    : '/api/v1/candles/fetch';
  let body = d.provider === 'twelve_data' ? { symbol: d.symbol, interval: d.interval, start: d.start, end: d.end }
    : d.provider === 'angel_one' ? { exchange: d.exchange, instrument_token: d.symbol, interval: d.interval, start: d.start, end: d.end }
    : d.provider === 'fyers' ? { symbol: d.symbol, interval: d.interval, start: d.start, end: d.end }
    : { provider: 'binance', symbol: d.symbol, timeframe: d.interval, start: d.start, end: d.end };
  try {
    $('#candle-result').textContent = JSON.stringify(await api(url, { method: 'POST', body: JSON.stringify(body) }));
    if (d.provider === 'twelve_data') {
      let u = await api('/api/v1/twelve-data/usage');
      $('#twelve-usage').textContent = `Twelve Data credits: ${u.daily_used}/${u.daily_allowance} today; ${u.minute_used}/${u.minute_allowance} this minute.`;
    }
    coverage();
  } catch (err) { $('#candle-result').textContent = err.message; }
};

$('#instrument-form').onsubmit = async e => {
  e.preventDefault();
  let x = await api('/api/v1/angel-one/instruments?' + new URLSearchParams(Object.fromEntries(new FormData(e.target))));
  $('#instruments').innerHTML = table(x, ['trading_symbol', 'instrument_token', 'exchange_segment', 'instrument_type', 'expiry', 'strike', 'lot_size']);
};

let ftEditingId = null;
let ftLastSource = 'local_learned';
let ftReviewSamplesCache = [];
let ftTemplatesCache = [];

function ftParseNumList(str) {
  return String(str || '').split(/[,/\s]+/).map(v => v.trim()).filter(Boolean).map(Number).filter(n => !isNaN(n));
}

function ftReadExpectedFields() {
  const mode = $('#ft-entry-mode')?.value || 'limit';
  const e1Val = $('#ft-entry1')?.value;
  const slVal = $('#ft-sl')?.value;
  const strikeVal = $('#ft-strike')?.value;
  return {
    symbol: ($('#ft-symbol')?.value || '').trim().toUpperCase() || null,
    direction: ($('#ft-direction')?.value || 'BUY').trim().toUpperCase(),
    entry_mode: mode,
    entry_price: mode === 'market_now' ? null : (e1Val !== '' && e1Val != null ? Number(e1Val) : null),
    additional_entries: ftParseNumList($('#ft-extra-entries')?.value),
    stop_loss: slVal !== '' && slVal != null ? Number(slVal) : null,
    targets: ftParseNumList($('#ft-targets')?.value),
    offset_mode: $('#ft-offset-mode')?.value || 'absolute',
    option_type: ($('#ft-option-type')?.value || '').trim().toUpperCase() || null,
    strike_price: strikeVal !== '' && strikeVal != null ? Number(strikeVal) : null,
    expiry_date: ($('#ft-expiry')?.value || '').trim() || null
  };
}

function ftApplyExpectedFields(f) {
  if (!f) return;
  if ($('#ft-symbol') && f.symbol) $('#ft-symbol').value = f.symbol;
  if ($('#ft-direction') && f.direction) $('#ft-direction').value = String(f.direction).toUpperCase();
  if ($('#ft-entry-mode') && f.entry_mode) $('#ft-entry-mode').value = f.entry_mode;
  if ($('#ft-entry1')) $('#ft-entry1').value = f.entry_price != null ? f.entry_price : '';
  if ($('#ft-extra-entries')) $('#ft-extra-entries').value = Array.isArray(f.additional_entries) ? f.additional_entries.join(', ') : '';
  if ($('#ft-sl')) $('#ft-sl').value = f.stop_loss != null ? f.stop_loss : '';
  if ($('#ft-targets')) $('#ft-targets').value = Array.isArray(f.targets) ? f.targets.join(', ') : '';
  if ($('#ft-offset-mode') && f.offset_mode) $('#ft-offset-mode').value = f.offset_mode;
  if ($('#ft-option-type')) $('#ft-option-type').value = f.option_type || '';
  if ($('#ft-strike')) $('#ft-strike').value = f.strike_price != null ? f.strike_price : '';
  if ($('#ft-expiry')) $('#ft-expiry').value = f.expiry_date || '';
}

function ftRenderVerification(draft) {
  const box = $('#ft-verify-box');
  if (!box) return;
  if (!draft || !draft.verification) { box.style.display = 'none'; return; }
  const v = draft.verification;
  box.style.display = 'block';
  box.className = `ft-verify-box ${v.verified ? 'ft-verify-ok' : 'ft-verify-warn'}`;
  box.innerHTML = `<strong>${v.verified ? '&#x2705;' : '&#x26A0;'} ${esc(v.summary || '')}</strong><div style="margin-top:4px;opacity:.9">${esc(draft.explanation || '')}</div>`;
}

function ftResetForm() {
  ftEditingId = null;
  ftLastSource = 'local_learned';
  if ($('#ft-studio-title')) $('#ft-studio-title').textContent = 'Signal Format Trainer & Live Analyzer';
  ['ft-name', 'ft-symbol', 'ft-entry1', 'ft-extra-entries', 'ft-sl', 'ft-targets', 'ft-strike', 'ft-expiry'].forEach(id => {
    const el = $('#' + id);
    if (el) el.value = '';
  });
  if ($('#ft-direction')) $('#ft-direction').value = 'BUY';
  if ($('#ft-entry-mode')) $('#ft-entry-mode').value = 'limit';
  if ($('#ft-offset-mode')) $('#ft-offset-mode').value = 'absolute';
  if ($('#ft-option-type')) $('#ft-option-type').value = '';
  if ($('#ft-verify-box')) $('#ft-verify-box').style.display = 'none';
  if ($('#ft-ai-banner')) $('#ft-ai-banner').style.display = 'none';
  if ($('#ft-save-output')) $('#ft-save-output').textContent = '';
}

function ftRenderTemplates(items) {
  const host = $('#ft-templates-list');
  if (!host) return;
  if (!items || !items.length) {
    host.innerHTML = '<p class="muted">No custom signal formats saved yet. Paste a message above or toggle "Save &amp; Learn" inside Quick Fix.</p>';
    return;
  }
  const sourceBadge = src => {
    if (src === 'gemini_ai') return '<span class="pill badge-blue">Gemini AI</span>';
    if (src === 'groq_ai') return '<span class="pill badge-green">Groq AI</span>';
    if (src === 'quick_fix_learned') return '<span class="pill badge-orange">Quick Fix</span>';
    return '<span class="pill">Local Learned</span>';
  };
  const scopeLabel = t => {
    if (t.scope === 'channel') return `Channel: ${t.channel_name || '?'}`;
    if (t.scope === 'category') return `Category: ${t.category || '?'}`;
    return 'Global (All Channels)';
  };
  host.innerHTML = items.map(t => `
    <div class="ft-tpl-card ${t.enabled ? '' : 'disabled'}" data-ft-id="${t.id}">
      <div class="ft-tpl-head">
        <div>
          <strong>${esc(t.name)}</strong>
          <div class="muted" style="font-size:11.5px;color:#93c5fd">${esc(scopeLabel(t))}</div>
        </div>
        <label style="display:flex;align-items:center;gap:5px;font-size:11px;cursor:pointer">
          <input type="checkbox" class="ft-toggle-cb" data-id="${t.id}" ${t.enabled ? 'checked' : ''}> Active
        </label>
      </div>
      <div class="ft-tpl-meta">
        ${sourceBadge(t.source)}
        <span class="pill badge-green">Matched ${t.match_count || 0}</span>
        ${t.last_matched_at ? `<span class="muted" style="font-size:10.5px">Last: ${esc(fmtDateTime(t.last_matched_at))}</span>` : ''}
      </div>
      ${t.explanation ? `<div class="muted" style="font-size:11.5px">${esc(t.explanation)}</div>` : ''}
      ${t.sample_message ? `<pre class="ft-tpl-sample">${esc(t.sample_message)}</pre>` : ''}
      <div class="actions" style="margin-top:auto">
        <button type="button" class="ch-btn ft-load-btn" data-id="${t.id}">Load</button>
        <button type="button" class="ch-btn ft-reparse-btn" data-id="${t.id}">Re-Parse Scope</button>
        <button type="button" class="ch-btn btn-danger ft-delete-btn" data-id="${t.id}">Delete</button>
      </div>
    </div>
  `).join('');

  host.querySelectorAll('.ft-toggle-cb').forEach(cb => {
    cb.onchange = async () => {
      await api(`/api/v1/parser-templates/${cb.dataset.id}/toggle`, {
        method: 'POST',
        body: JSON.stringify({ enabled: cb.checked })
      });
      await loadFormatTrainerView();
    };
  });
  host.querySelectorAll('.ft-load-btn').forEach(btn => {
    btn.onclick = () => {
      const tpl = ftTemplatesCache.find(x => String(x.id) === String(btn.dataset.id));
      if (!tpl) return;
      ftEditingId = tpl.id;
      ftLastSource = tpl.source || 'local_learned';
      if ($('#ft-studio-title')) $('#ft-studio-title').textContent = `Edit Format Template #${tpl.id}`;
      if ($('#ft-name')) $('#ft-name').value = tpl.name || '';
      if ($('#ft-scope')) $('#ft-scope').value = tpl.scope || 'channel';
      if ($('#parse-category')) $('#parse-category').value = tpl.category || '';
      ftRenderChannelsAndSamplesForCategory(false);
      if (tpl.channel_name) ftSetChannelValue(tpl.channel_name);
      else if ($('#ft-channel')) $('#ft-channel').value = '';
      if ($('#parse-message')) $('#parse-message').value = tpl.sample_message || '';
      try {
        const spec = JSON.parse(tpl.template_json || '{}');
        if ($('#ft-offset-mode') && spec.offset_mode) $('#ft-offset-mode').value = spec.offset_mode;
      } catch (_) {}
      $('#parse-preview')?.click();
    };
  });
  host.querySelectorAll('.ft-reparse-btn').forEach(btn => {
    btn.onclick = () => busy(btn, 'Re-parsing...', async () => {
      const r = await api(`/api/v1/parser-templates/${btn.dataset.id}/reparse`, { method: 'POST' });
      if ($('#ft-save-output')) $('#ft-save-output').textContent = `Checked ${r.checked || 0} Needs-Review signals • Fixed ${r.fixed || 0}`;
      await loadFormatTrainerView();
    });
  });
  host.querySelectorAll('.ft-delete-btn').forEach(btn => {
    btn.onclick = async () => {
      if (!confirm('Delete this learned format template?')) return;
      await api(`/api/v1/parser-templates/${btn.dataset.id}`, { method: 'DELETE' });
      await loadFormatTrainerView();
    };
  });
}

function formatAiProviderLabel(code) {
  switch (String(code || '').toLowerCase()) {
    case 'gemini_ai': return 'Gemini (Firebase)';
    case 'gemini_direct': return 'Gemini Direct';
    case 'groq_ai': return 'Groq AI';
    case 'local_llm': return 'Local / LAN LLM';
    case 'on_device_smart': return 'Offline Smart';
    default: return code || 'AI';
  }
}

function formatAiReadinessParts(avail) {
  const parts = [];
  if (avail.gemini_device_key_configured) parts.push('Gemini(Key)');
  else if (avail.gemini_available) parts.push('Gemini');
  if (avail.groq_configured) parts.push(avail.groq_source === 'device_keystore' ? 'Groq(Key)' : 'Groq');
  if (avail.local_llm_configured) parts.push('Local LLM');
  if (avail.on_device_smart_available !== false) parts.push('Offline');
  return parts;
}

function applyAiProvidersState(avail) {
  if (!avail) return;
  const parts = formatAiReadinessParts(avail);
  const badge = $('#ai-providers-badge');
  if (badge) {
    const hasConfigured = avail.gemini_device_key_configured || avail.groq_configured || avail.local_llm_configured;
    badge.className = `pill ${hasConfigured ? 'badge-green' : 'badge-blue'}`;
    badge.textContent = parts.join(' • ') || 'Offline Ready';
  }
  const gemStatus = $('#ai-gemini-status');
  if (gemStatus) {
    gemStatus.className = `pill ${avail.gemini_device_key_configured ? 'badge-green' : 'badge-muted'}`;
    gemStatus.textContent = avail.gemini_device_key_configured ? 'Keystore Saved' : 'Firebase Only';
  }
  if ($('#ai-gemini-key')) {
    $('#ai-gemini-key').placeholder = avail.gemini_device_key_configured
      ? 'Saved in Keystore (leave blank to keep)'
      : 'Optional personal AI Studio key (encrypted in Keystore)';
  }
  if ($('#ai-gemini-model') && avail.gemini_direct_model) $('#ai-gemini-model').value = avail.gemini_direct_model;
  if ($('#ai-gemini-clear')) $('#ai-gemini-clear').style.display = avail.gemini_device_key_configured ? '' : 'none';

  const groqStatus = $('#ai-groq-status');
  if (groqStatus) {
    groqStatus.className = `pill ${avail.groq_configured ? 'badge-green' : 'badge-muted'}`;
    groqStatus.textContent = avail.groq_source === 'device_keystore'
      ? 'Keystore Saved'
      : (avail.groq_source === 'build_config' ? 'Build Default' : 'Not Set');
  }
  if ($('#ai-groq-key')) {
    $('#ai-groq-key').placeholder = avail.groq_source === 'device_keystore'
      ? 'Saved in Keystore (leave blank to keep)'
      : 'gsk_... (encrypted in Keystore)';
  }
  if ($('#ai-groq-model') && avail.groq_model) $('#ai-groq-model').value = avail.groq_model;
  if ($('#ai-groq-clear')) $('#ai-groq-clear').style.display = avail.groq_source === 'device_keystore' ? '' : 'none';

  const locStatus = $('#ai-local-status');
  if (locStatus) {
    locStatus.className = `pill ${avail.local_llm_configured ? 'badge-green' : 'badge-muted'}`;
    locStatus.textContent = avail.local_llm_configured ? 'Enabled' : (avail.local_llm_enabled ? 'Needs URL' : 'Disabled');
  }
  if ($('#ai-local-enabled')) $('#ai-local-enabled').value = avail.local_llm_enabled ? 'true' : 'false';
  if ($('#ai-local-url')) $('#ai-local-url').value = avail.local_llm_base_url || '';
  if ($('#ai-local-model') && avail.local_llm_model) $('#ai-local-model').value = avail.local_llm_model;
}

async function loadAiProvidersCard() {
  const avail = await api('/api/v1/ai-providers');
  applyAiProvidersState(avail);
}

async function runAiProviderSave(provider, payload, btn) {
  const out = $('#ai-providers-result');
  await busy(btn, 'Saving...', async () => {
    try {
      const res = await api(`/api/v1/ai-providers/${encodeURIComponent(provider)}`, {
        method: 'POST',
        body: JSON.stringify(payload)
      });
      if (res.ai_availability) applyAiProvidersState(res.ai_availability);
      if (provider === 'gemini_ai' && $('#ai-gemini-key')) $('#ai-gemini-key').value = '';
      if (provider === 'groq_ai' && $('#ai-groq-key')) $('#ai-groq-key').value = '';
      if (provider === 'local_llm' && $('#ai-local-key')) $('#ai-local-key').value = '';
      if (out) out.textContent = `Saved ${formatAiProviderLabel(provider)} settings on Android device.`;
    } catch (err) {
      if (out) out.textContent = `Save error: ${err.message}`;
    }
  });
}

async function runAiProviderTest(provider, btn) {
  const out = $('#ai-providers-result');
  await busy(btn, 'Testing...', async () => {
    try {
      const res = await api(`/api/v1/ai-providers/${encodeURIComponent(provider)}/test`, { method: 'POST' });
      const tag = res.ok ? 'PASS' : 'FAIL';
      if (out) out.textContent = `[${tag}] ${formatAiProviderLabel(res.provider)} (${res.model}) • ${res.latency_ms}ms — ${res.detail}`;
    } catch (err) {
      if (out) out.textContent = `[FAIL] Test error: ${err.message}`;
    }
  });
}

if ($('#ai-gemini-save')) {
  $('#ai-gemini-save').onclick = () => runAiProviderSave('gemini_ai', {
    api_key: ($('#ai-gemini-key')?.value || '').trim() || null,
    model: ($('#ai-gemini-model')?.value || '').trim()
  }, $('#ai-gemini-save'));
}
if ($('#ai-gemini-clear')) {
  $('#ai-gemini-clear').onclick = () => runAiProviderSave('gemini_ai', { clear_api_key: true }, $('#ai-gemini-clear'));
}
if ($('#ai-gemini-test')) {
  $('#ai-gemini-test').onclick = () => runAiProviderTest('gemini_direct', $('#ai-gemini-test'));
}
if ($('#ai-groq-save')) {
  $('#ai-groq-save').onclick = () => runAiProviderSave('groq_ai', {
    api_key: ($('#ai-groq-key')?.value || '').trim() || null,
    model: ($('#ai-groq-model')?.value || '').trim()
  }, $('#ai-groq-save'));
}
if ($('#ai-groq-clear')) {
  $('#ai-groq-clear').onclick = () => runAiProviderSave('groq_ai', { clear_api_key: true }, $('#ai-groq-clear'));
}
if ($('#ai-groq-test')) {
  $('#ai-groq-test').onclick = () => runAiProviderTest('groq_ai', $('#ai-groq-test'));
}
if ($('#ai-local-save')) {
  $('#ai-local-save').onclick = () => runAiProviderSave('local_llm', {
    enabled: ($('#ai-local-enabled')?.value || 'false') === 'true',
    base_url: ($('#ai-local-url')?.value || '').trim(),
    model: ($('#ai-local-model')?.value || '').trim(),
    api_key: ($('#ai-local-key')?.value || '').trim() || null
  }, $('#ai-local-save'));
}
if ($('#ai-local-test')) {
  $('#ai-local-test').onclick = () => runAiProviderTest('local_llm', $('#ai-local-test'));
}
if ($('#ai-offline-test')) {
  $('#ai-offline-test').onclick = () => runAiProviderTest('on_device', $('#ai-offline-test'));
}
if ($('#ai-firebase-test')) {
  $('#ai-firebase-test').onclick = () => runAiProviderTest('firebase_gemini', $('#ai-firebase-test'));
}

let ftAllChannelsCache = [];
let ftChannelsByCategoryCache = {};

function ftSetChannelValue(chName) {
  const sel = $('#ft-channel');
  if (!sel) return;
  const clean = (chName || '').trim();
  if (!clean) {
    sel.value = '';
    return;
  }
  const hasOpt = Array.from(sel.options).some(o => o.value === clean);
  if (!hasOpt) {
    const opt = document.createElement('option');
    opt.value = clean;
    opt.textContent = clean;
    sel.appendChild(opt);
  }
  sel.value = clean;
}

function ftLookupChannelsForCategory(cat) {
  const clean = (cat || '').trim();
  if (!clean) return ftAllChannelsCache;
  if (Array.isArray(ftChannelsByCategoryCache[clean])) return ftChannelsByCategoryCache[clean];
  const lower = clean.toLowerCase();
  const matchedKey = Object.keys(ftChannelsByCategoryCache).find(k => k.toLowerCase() === lower);
  if (matchedKey && Array.isArray(ftChannelsByCategoryCache[matchedKey])) {
    return ftChannelsByCategoryCache[matchedKey];
  }
  return [];
}

function ftRenderCategoryChannelChips(cat, list, selectedCh) {
  const wrap = $('#ft-category-channels-wrap');
  const lbl = $('#ft-category-channels-label');
  const bar = $('#ft-category-channels-bar');
  if (!wrap || !bar) return;
  if (!list.length && !cat) {
    wrap.style.display = 'none';
    return;
  }
  wrap.style.display = 'block';
  if (lbl) {
    lbl.textContent = cat
      ? `All ${cat} Channels (${list.length}) — click any channel to select`
      : `All Channels (${list.length}) — pick a Category above to filter`;
  }
  if (!list.length) {
    bar.innerHTML = `<span class="muted" style="font-size:12px">No channels found in ${esc(cat)} yet.</span>`;
    return;
  }
  const allActive = !selectedCh;
  bar.innerHTML = `<button type="button" class="ch-btn ${allActive ? 'primary' : ''}" data-ft-chip-ch="">All ${esc(cat || 'Channels')} (${list.length})</button>` +
    list.map(c => `<button type="button" class="ch-btn ${selectedCh === c ? 'primary' : ''}" data-ft-chip-ch="${esc(c)}">${esc(c)}</button>`).join('');
  bar.querySelectorAll('[data-ft-chip-ch]').forEach(btn => {
    btn.onclick = () => {
      const target = btn.dataset.ftChipCh || '';
      if (target) ftSetChannelValue(target);
      else if ($('#ft-channel')) $('#ft-channel').value = '';
      ftRenderCategoryChannelChips(cat, list, target);
      ftRenderReviewSamplesDropdown();
    };
  });
}

function ftRenderChannelsAndSamplesForCategory(preserveSelection = true) {
  const cat = ($('#parse-category')?.value || '').trim();
  const sel = $('#ft-channel');
  const prevChannel = preserveSelection && sel ? sel.value : '';

  const list = ftLookupChannelsForCategory(cat);

  if (sel) {
    const label = cat ? `-- All ${cat} Channels (${list.length}) --` : `-- All Channels (${list.length}) --`;
    sel.innerHTML = `<option value="">${esc(label)}</option>` +
      list.map(c => `<option value="${esc(c)}">${esc(c)}</option>`).join('');
    if (prevChannel && list.includes(prevChannel)) {
      sel.value = prevChannel;
    } else {
      sel.value = '';
    }
  }

  ftRenderCategoryChannelChips(cat, list, sel ? sel.value : '');
  ftRenderReviewSamplesDropdown();
}

function ftRenderReviewSamplesDropdown() {
  const sampleSel = $('#ft-review-sample');
  if (!sampleSel) return;
  const cat = ($('#parse-category')?.value || '').trim().toLowerCase();
  const ch = ($('#ft-channel')?.value || '').trim().toLowerCase();
  const filtered = ftReviewSamplesCache.filter(s => {
    if (cat && String(s.category || '').trim().toLowerCase() !== cat) return false;
    if (ch && String(s.channel || '').trim().toLowerCase() !== ch) return false;
    return true;
  });
  const scopeTag = ch ? ($('#ft-channel')?.value || '') : (cat ? ($('#parse-category')?.value || '') : '');
  const header = scopeTag
    ? `-- Pick a failing ${scopeTag} message (${filtered.length}) --`
    : `-- Pick a failing message (${filtered.length}) --`;
  sampleSel.innerHTML = `<option value="">${esc(header)}</option>` +
    filtered.map(s => `<option value="${s.id}">#${s.id} [${esc(s.channel || s.category || 'Unknown')}] ${esc((s.message || '').replace(/\s+/g, ' ').slice(0, 68))}</option>`).join('');
}

async function loadFormatTrainerView() {
  try {
    const res = await api('/api/v1/parser-templates');
    ftTemplatesCache = res.items || [];
    ftReviewSamplesCache = res.needs_review_samples || [];
    ftAllChannelsCache = Array.isArray(res.channels) ? res.channels : [];
    ftChannelsByCategoryCache = (res.channels_by_category && typeof res.channels_by_category === 'object') ? res.channels_by_category : {};
    const catSel = $('#parse-category');
    if (catSel && Array.isArray(res.categories) && res.categories.length) {
      const existingVals = new Set(Array.from(catSel.options).map(o => o.value.toLowerCase()));
      res.categories.forEach(c => {
        if (c && !existingVals.has(String(c).toLowerCase())) {
          const opt = document.createElement('option');
          opt.value = c;
          opt.textContent = c;
          catSel.appendChild(opt);
        }
      });
    }
    const avail = res.ai_availability || {};
    const statusPill = $('#ft-ai-status-pill');
    if (statusPill) {
      const parts = formatAiReadinessParts(avail);
      const hasAnyExtra = avail.gemini_device_key_configured || avail.groq_configured || avail.local_llm_configured;
      statusPill.className = `pill ${hasAnyExtra ? 'badge-green' : 'badge-blue'}`;
      statusPill.textContent = parts.join(' • ') || 'Offline Smart Ready';
    }
    if ($('#ft-ai-provider') && avail.default_provider) {
      $('#ft-ai-provider').value = avail.default_provider;
    }
    ftRenderChannelsAndSamplesForCategory(true);
    ftRenderTemplates(ftTemplatesCache);
  } catch (err) {
    if ($('#ft-templates-list')) $('#ft-templates-list').innerHTML = `<p class="red">Failed to load templates: ${esc(err.message)}</p>`;
  }
}

if ($('#parse-category')) {
  $('#parse-category').onchange = () => ftRenderChannelsAndSamplesForCategory(true);
}
if ($('#ft-channel')) {
  $('#ft-channel').onchange = () => {
    const cat = ($('#parse-category')?.value || '').trim();
    const list = ftLookupChannelsForCategory(cat);
    ftRenderCategoryChannelChips(cat, list, $('#ft-channel').value || '');
    ftRenderReviewSamplesDropdown();
  };
}
if ($('#ft-reset-btn')) $('#ft-reset-btn').onclick = ftResetForm;
if ($('#ft-refresh-templates')) $('#ft-refresh-templates').onclick = () => loadFormatTrainerView();
if ($('#ft-ai-provider')) {
  $('#ft-ai-provider').onchange = async () => {
    await api('/api/v1/parser-templates/ai-provider', {
      method: 'POST',
      body: JSON.stringify({ provider: $('#ft-ai-provider').value })
    }).catch(() => {});
  };
}
if ($('#ft-review-sample')) {
  $('#ft-review-sample').onchange = () => {
    const id = $('#ft-review-sample').value;
    const item = ftReviewSamplesCache.find(x => String(x.id) === String(id));
    if (!item) return;
    if ($('#parse-message')) $('#parse-message').value = item.message || '';
    if ($('#parse-category') && item.category) {
      $('#parse-category').value = item.category;
      ftRenderChannelsAndSamplesForCategory(false);
    }
    if (item.channel) ftSetChannelValue(item.channel);
    ftApplyExpectedFields({
      symbol: item.symbol,
      direction: item.direction || 'BUY',
      entry_price: item.entry_price,
      stop_loss: item.stop_loss
    });
    $('#parse-preview')?.click();
  };
}

$('#parse-preview').onclick = async () => {
  const res = await api('/api/v1/parse', {
    method: 'POST',
    body: JSON.stringify({
      message: $('#parse-message').value,
      category: $('#parse-category')?.value || '',
      channel: $('#ft-channel')?.value || ''
    })
  });
  const srcBadge = $('#ft-parser-source-badge');
  if (srcBadge) {
    if (res.matched_template_name) {
      srcBadge.className = 'pill badge-green';
      srcBadge.textContent = `Template: ${res.matched_template_name} (${res.matched_template_scope})`;
    } else {
      srcBadge.className = 'pill badge-blue';
      srcBadge.textContent = 'Built-in Parser';
    }
  }
  $('#parse-output').textContent = JSON.stringify(res, null, 2);
};

if ($('#ft-dry-run-btn')) {
  $('#ft-dry-run-btn').onclick = () => busy($('#ft-dry-run-btn'), 'Testing...', async () => {
    const res = await api('/api/v1/parser-templates/analyze-local', {
      method: 'POST',
      body: JSON.stringify({
        message: $('#parse-message').value,
        category: $('#parse-category')?.value || '',
        channel: $('#ft-channel')?.value || '',
        expected: ftReadExpectedFields()
      })
    });
    if (res.draft && res.draft.suggested_name && !$('#ft-name').value.trim()) {
      $('#ft-name').value = res.draft.suggested_name;
    }
    ftRenderVerification(res.draft);
    $('#parse-output').textContent = JSON.stringify(res, null, 2);
  });
}

if ($('#ft-ai-analyze-btn')) {
  $('#ft-ai-analyze-btn').onclick = () => busy($('#ft-ai-analyze-btn'), 'Analyzing with AI...', async () => {
    const banner = $('#ft-ai-banner');
    if (banner) banner.style.display = 'none';
    try {
      const res = await api('/api/v1/parser-templates/ai-analyze', {
        method: 'POST',
        body: JSON.stringify({
          message: $('#parse-message').value,
          category: $('#parse-category')?.value || '',
          channel: $('#ft-channel')?.value || '',
          provider: $('#ft-ai-provider')?.value || 'auto'
        })
      });
      ftLastSource = res.provider_used || 'gemini_ai';
      ftApplyExpectedFields(res.expected_fields);
      if ($('#ft-name') && res.suggested_name) $('#ft-name').value = res.suggested_name;
      ftRenderVerification(res.draft);
      const provLabel = formatAiProviderLabel(res.provider_used);
      if (banner) {
        banner.style.display = 'block';
        banner.className = 'ft-banner ft-banner-ok';
        banner.innerHTML = `<strong>&#x2728; ${esc(provLabel)} (${esc(res.model_used || '')}):</strong> ${esc(res.explanation || '')}`;
      }
      $('#parse-output').textContent = JSON.stringify(res, null, 2);
    } catch (err) {
      if (banner) {
        banner.style.display = 'block';
        banner.className = 'ft-banner ft-banner-err';
        banner.textContent = `AI Analysis Error: ${err.message}`;
      }
    }
  });
}

if ($('#ft-save-btn')) {
  $('#ft-save-btn').onclick = () => busy($('#ft-save-btn'), 'Saving & Re-parsing...', async () => {
    const out = $('#ft-save-output');
    try {
      const payload = {
        name: $('#ft-name')?.value || '',
        scope: $('#ft-scope')?.value || 'channel',
        channel_name: $('#ft-channel')?.value || '',
        category: $('#parse-category')?.value || '',
        sample_message: $('#parse-message')?.value || '',
        source: ftLastSource || 'local_learned',
        expected: ftReadExpectedFields(),
        reparse_matching_now: true
      };
      const url = ftEditingId ? `/api/v1/parser-templates/${ftEditingId}` : '/api/v1/parser-templates';
      const method = ftEditingId ? 'PUT' : 'POST';
      const res = await api(url, { method, body: JSON.stringify(payload) });
      ftEditingId = null;
      if ($('#ft-studio-title')) $('#ft-studio-title').textContent = 'Signal Format Trainer & Live Analyzer';
      if (out) {
        out.textContent = `Saved '${res.template?.name || 'Template'}' • Checked ${res.reparsed_count || 0} & fixed ${res.fixed_count || 0} Needs-Review signals`;
      }
      await loadFormatTrainerView();
    } catch (err) {
      if (out) out.textContent = `Error: ${err.message}`;
    }
  });
}

$('#settings-form').onsubmit = async e => {
  e.preventDefault();
  await api('/api/v1/settings', { method: 'POST', body: JSON.stringify(Object.fromEntries(new FormData(e.target))) });
  alert('Settings saved');
};

$('#save-default-sl').onclick = () => busy($('#save-default-sl'), 'Saving...', async () => {
  const rules = {};
  for (const cat of defaultSlState) {
    const allowCatLot = cat.allow_category_lot_size !== false;
    const defaultLots = cat.key === 'FOREX' ? 0.01 : 1;
    const syms = {};
    for (const it of cat.symbols) {
      const ls = numOrNull(it.lot_size);
      syms[it.key] = {
        sl: numOrNull(it.sl),
        tp1: numOrNull(it.tp1),
        tp2: numOrNull(it.tp2),
        tp3: numOrNull(it.tp3),
        lots: numOrNull(it.lots),
        lot_size: ls,
        lot_size_source: ls != null ? (it.lot_size_source || 'manual') : null,
        usd_amount: numOrNull(it.usd_amount)
      };
    }
    rules[cat.key] = {
      category_default: numOrNull(cat.category_default),
      tp1: numOrNull(cat.tp1),
      tp2: numOrNull(cat.tp2),
      tp3: numOrNull(cat.tp3),
      lots: numOrNull(cat.lots) || defaultLots,
      lot_size: allowCatLot ? numOrNull(cat.lot_size) : null,
      usd_amount: numOrNull(cat.usd_amount) || 100,
      symbols: syms
    };
  }
  const res = await api('/api/v1/settings/default-sl', { method: 'POST', body: JSON.stringify({ rules }) });
  const recalc = Number(res?.recalculated_trades || 0);
  $('#default-sl-result').textContent = recalc > 0
    ? `Default SL, TP1–TP3, and Position Sizing rules saved (recalculated ${recalc} verified trade${recalc === 1 ? '' : 's'}).`
    : 'Default SL, TP1–TP3, and Position Sizing rules saved.';
  await loadDefaultSlSettings();
  if (typeof loadSignals === 'function') loadSignals();
});

$('#apply-default-sl-existing').onclick = () => busy($('#apply-default-sl-existing'), 'Applying...', async () => {
  const res = await api('/api/v1/settings/default-sl/apply-missing', { method: 'POST' });
  $('#default-sl-result').textContent = `Checked ${res.checked} signals — updated ${res.updated}.`;
});

async function downloadAuthenticatedFile(endpoint, fallbackName, statusEl = $('#backup-result')) {
  try {
    const resp = await fetch(endpoint, {
      headers: { 'Authorization': 'Bearer ' + authSessionToken, 'X-Requested-With': 'SignalAnalyzerDashboard' }
    });
    if (!resp.ok) throw Error('Download failed (' + resp.status + ')');
    const disp = resp.headers.get('Content-Disposition') || '';
    const m = /filename="?([^"]+)"?/i.exec(disp);
    const filename = (m && m[1]) ? m[1] : fallbackName;
    const blob = await resp.blob();
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url; a.download = filename; a.click();
    URL.revokeObjectURL(url);
    if (statusEl) statusEl.textContent = `Downloaded ${filename}`;
  } catch (e) {
    if (statusEl) statusEl.textContent = e.message;
  }
}

document.querySelectorAll('[data-export]').forEach(btn => {
  btn.onclick = () => {
    const kind = btn.dataset.export;
    return downloadAuthenticatedFile(`/api/v1/export/${kind}.csv`, `${kind}.csv`);
  };
});

$('#backup').onclick = async () => { $('#backup-result').textContent = JSON.stringify(await api('/api/v1/backup', { method: 'POST' }), null, 2); };
if ($('#backup-download')) {
  $('#backup-download').onclick = () => busy($('#backup-download'), 'Preparing DB...', async () => {
    await downloadAuthenticatedFile('/api/v1/backup/download', 'signals-backup.sqlite3');
  });
}

{
  let f = $('#candle-form'), now = new Date(),
    end = new Date(now.getFullYear(), now.getMonth(), now.getDate(), 15, 30),
    start = new Date(now.getFullYear(), now.getMonth(), now.getDate(), 9, 15),
    localFmt = d => new Date(d.getTime() - d.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
  if (f && !f.start.value) f.start.value = localFmt(start);
  if (f && !f.end.value) f.end.value = localFmt(end);
}

// =========================================================================
// Dedicated Multi-Strike Comparison View (Separate from Signal Management)
// =========================================================================
const msState = {
  channel: '',
  date: '',
  signalId: null,
  overrides: {},
  lastSetup: null
};

async function loadMultiStrikeView() {
  const qs = new URLSearchParams();
  if (msState.channel) qs.set('channel', msState.channel);
  if (msState.date) qs.set('date', msState.date);
  const res = await api('/api/v1/multi-strike/signals' + (qs.toString() ? `?${qs.toString()}` : ''));
  const chSel = $('#ms-channel');
  if (chSel) {
    const curCh = msState.channel;
    chSel.innerHTML = `<option value="">All Channels</option>` + (res.channels || []).map(c => `<option value="${esc(c)}" ${c === curCh ? 'selected' : ''}>${esc(c)}</option>`).join('');
  }
  const sigSel = $('#ms-signal');
  const items = res.items || [];
  if (sigSel) {
    if (!items.length) {
      sigSel.innerHTML = '<option value="">No option signals match filters</option>';
      msState.signalId = null;
      renderMultiStrikeSetup(null);
      return;
    }
    if (!msState.signalId || !items.some(i => i.id === msState.signalId)) {
      msState.signalId = items[0].id;
      msState.overrides = {};
    }
    sigSel.innerHTML = items.map(s => {
      const optLbl = `${s.symbol || ''} ${s.strike_price ?? ''} ${s.option_type || ''}`.trim();
      const dteTxt = s.dte_label ? ` [${s.dte_label}]` : '';
      return `<option value="${s.id}" ${s.id === msState.signalId ? 'selected' : ''}>#${s.id} ${esc(optLbl)}${esc(dteTxt)} — ${esc(s.channel || '')} (${esc(fmtShortTime(s.notification_time))})</option>`;
    }).join('');
  }
  if (msState.signalId) {
    await runMultiStrikeCompare(false);
  }
}

async function runMultiStrikeCompare(fetchMissing = false) {
  if (!msState.signalId) return;
  const setup = await api(`/api/v1/multi-strike/${msState.signalId}/compare`, {
    method: 'POST',
    body: JSON.stringify({
      overrides: msState.overrides,
      fetch_missing: fetchMissing
    })
  });
  msState.lastSetup = setup;
  renderMultiStrikeSetup(setup);
}

function renderMultiStrikeSetup(setup) {
  const metaEl = $('#ms-signal-meta');
  const expEl = $('#ms-expired-banner');
  const ladCard = $('#ms-ladder-card');
  const resCard = $('#ms-results-card');
  if (!setup) {
    if (metaEl) metaEl.style.display = 'none';
    if (expEl) expEl.style.display = 'none';
    if (ladCard) ladCard.style.display = 'none';
    if (resCard) resCard.style.display = 'none';
    return;
  }

  const dteCls = setup.is_expired ? 'dte-expired' : (setup.dte_days === 0 ? 'dte-expiry-day' : 'dte-active');
  if (metaEl) {
    metaEl.style.display = '';
    metaEl.innerHTML = `
      <div style="display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px;margin-bottom:8px">
        <strong style="font-size:15px">${esc(setup.symbol)} ${esc(setup.signal_strike_price ?? '')} ${esc(setup.option_type)} (${esc(setup.direction)})</strong>
        ${setup.dte_label ? `<span class="dte-pill ${dteCls}">${esc(setup.dte_label)}</span>` : ''}
      </div>
      <div class="kv-grid">
        <div><span>Channel</span><b>${esc(setup.channel)}</b></div>
        <div><span>Signal / Entry Ts</span><b>${esc(fmtDateTime(setup.entry_timestamp))}</b></div>
        <div><span>Expiry Date</span><b>${esc(setup.expiry_date || '—')}</b></div>
        <div><span>Ref / Entry Price</span><b>${esc(setup.reference_entry_price ?? '—')}</b></div>
        <div><span>Strike Step</span><b>${esc(setup.strike_step)}</b></div>
        <div><span>Lot Size</span><b>${esc(setup.lot_size)} (${esc(fmtLotSourceLabel(setup.lot_size_source))})</b></div>
      </div>`;
  }

  if (expEl) {
    if (setup.is_expired || setup.expired_notice) {
      expEl.style.display = '';
      expEl.textContent = setup.expired_notice || `Contract expired on ${setup.expiry_date}. Strike overrides and new candle fetches are locked.`;
    } else {
      expEl.style.display = 'none';
    }
  }

  if (ladCard) {
    ladCard.style.display = '';
    const fetchBtn = $('#ms-fetch-compare');
    if (fetchBtn) fetchBtn.disabled = !setup.can_edit_strikes;
    const resetBtn = $('#ms-reset-overrides');
    if (resetBtn) resetBtn.disabled = !setup.can_edit_strikes;
    const strikes = setup.available_strikes || [];
    const ladEl = $('#ms-ladder');
    if (ladEl) {
      ladEl.innerHTML = (setup.default_ladder || []).map(slot => {
        const opts = strikes.map(st => `<option value="${st}" ${Number(st) === Number(slot.selected_strike) ? 'selected' : ''}>${esc(st)} ${esc(setup.option_type)}</option>`).join('');
        return `
          <div class="ms-bucket-tile">
            <div style="display:flex;justify-content:space-between;align-items:center">
              <span class="pill ${slot.bucket_group === 'ITM' ? 'badge-green' : 'badge-blue'}">${esc(slot.bucket_label)} (${esc(slot.bucket_code)})</span>
              ${slot.is_overridden ? `<span class="muted" style="font-size:10.5px">Default: ${esc(slot.default_strike)}</span>` : ''}
            </div>
            <select data-ms-bucket="${esc(slot.bucket_code)}" ${setup.can_edit_strikes ? '' : 'disabled'}>${opts}</select>
          </div>`;
      }).join('');
      ladEl.querySelectorAll('select[data-ms-bucket]').forEach(sel => {
        sel.onchange = () => {
          msState.overrides[sel.dataset.msBucket] = Number(sel.value);
          runMultiStrikeCompare(false).catch(() => {});
        };
      });
    }
  }

  if (resCard) {
    resCard.style.display = '';
    const rows = setup.rows || [];
    $('#ms-results').innerHTML = `
      <table>
        <thead>
          <tr>
            <th>Bucket</th>
            <th>Strike</th>
            <th>Contract</th>
            <th class="num">Entry Prem</th>
            <th class="num">Lot Size</th>
            <th class="num">Est. Lot Capital</th>
            <th class="num">MFE (pts / %)</th>
            <th class="num">MAE (pts / %)</th>
            <th class="num">Simulated P&amp;L</th>
            <th class="num">% Return</th>
            <th>Status</th>
          </tr>
        </thead>
        <tbody>
          ${rows.map(r => {
            const pnlCls = r.simulated_pnl_amount == null ? 'val-dim' : (r.simulated_pnl_amount >= 0 ? 'val-pos' : 'val-neg');
            const mfeTxt = r.mfe_points != null ? `+${fmtCompactPrice(r.mfe_points)} (${r.mfe_pct ?? 0}%)` : '—';
            const maeTxt = r.mae_points != null ? `${fmtCompactPrice(r.mae_points)} (${r.mae_pct ?? 0}%)` : '—';
            return `
              <tr>
                <td><span class="pill ${r.bucket_group === 'ITM' ? 'badge-green' : 'badge-blue'}">${esc(r.bucket_label)} (${esc(r.bucket_code)})</span></td>
                <td><b>${esc(r.strike_price)}</b>${r.is_overridden ? ' <span class="muted">(MOD)</span>' : ''}</td>
                <td style="font-size:11px">${esc(r.contract_symbol || r.provider || '—')}</td>
                <td class="num">${r.entry_premium != null ? esc(fmtCompactPrice(r.entry_premium)) : '—'}</td>
                <td class="num">${esc(r.lot_size)} <span class="muted" style="font-size:10px">(${esc(fmtLotSourceLabel(r.lot_size_source))})</span></td>
                <td class="num">${r.estimated_lot_capital != null ? esc('₹' + Number(r.estimated_lot_capital).toLocaleString('en-IN')) : '—'}</td>
                <td class="num val-pos">${esc(mfeTxt)}</td>
                <td class="num val-neg">${esc(maeTxt)}</td>
                <td class="num ${pnlCls}">${r.simulated_pnl_amount != null ? esc(fmtPnl(r.simulated_pnl_amount, 'INR')) : '—'}</td>
                <td class="num ${pnlCls}">${r.simulated_return_pct != null ? esc((r.simulated_return_pct >= 0 ? '+' : '') + r.simulated_return_pct + '%') : '—'}</td>
                <td style="font-size:11px">${esc(r.note || `${r.status} (${r.candle_count} bars)`)}</td>
              </tr>`;
          }).join('')}
        </tbody>
      </table>`;
  }
}

$('#ms-channel')?.addEventListener('change', e => {
  msState.channel = e.target.value;
  msState.signalId = null;
  msState.overrides = {};
  loadMultiStrikeView().catch(() => {});
});
$('#ms-date')?.addEventListener('change', e => {
  msState.date = e.target.value;
  msState.signalId = null;
  msState.overrides = {};
  loadMultiStrikeView().catch(() => {});
});
$('#ms-date-today')?.addEventListener('click', () => {
  const istToday = new Date(Date.now() + 330 * 60000).toISOString().slice(0, 10);
  msState.date = istToday;
  if ($('#ms-date')) $('#ms-date').value = istToday;
  msState.signalId = null;
  msState.overrides = {};
  loadMultiStrikeView().catch(() => {});
});
$('#ms-date-clear')?.addEventListener('click', () => {
  msState.date = '';
  if ($('#ms-date')) $('#ms-date').value = '';
  msState.signalId = null;
  msState.overrides = {};
  loadMultiStrikeView().catch(() => {});
});
$('#ms-signal')?.addEventListener('change', e => {
  msState.signalId = e.target.value ? Number(e.target.value) : null;
  msState.overrides = {};
  runMultiStrikeCompare(false).catch(() => {});
});
$('#ms-refresh-list')?.addEventListener('click', () => loadMultiStrikeView().catch(() => {}));
$('#ms-reset-overrides')?.addEventListener('click', () => {
  msState.overrides = {};
  runMultiStrikeCompare(false).catch(() => {});
});
$('#ms-fetch-compare')?.addEventListener('click', () => busy($('#ms-fetch-compare'), 'Fetching & Comparing...', () => runMultiStrikeCompare(true)));

showAuthModal('');
