/* Strategy Playground & Signal Lab — Responsive LAN Web Controller (v2.14) */
(function () {
  'use strict';

  const PG_CATEGORIES = ['All', 'Index Options', 'Stock Options', 'MCX', 'Forex', 'Crypto'];
  const FRICTION_LABELS = {
    OPTIONS: 'Index Options (INR)',
    STOCK_OPTIONS: 'Stock Options (INR)',
    MCX: 'MCX Commodities (INR)',
    FOREX: 'Forex (Pips / USD)',
    CRYPTO: 'Crypto (Bps / %)'
  };

  let pgInitialized = false;
  let pgMeta = null;
  let pgLastReport = null;
  let pgPresets = [];
  let pgSelectedCategory = '';
  let pgFrictionProfiles = {};
  let pgSimTimer = null;
  let pgSimAbort = null;
  let pgEquityHitList = [];
  let pgScatterHitList = [];

  const q = id => document.getElementById(id);

  function fmtCur(v, currency = 'INR') {
    const n = Number(v) || 0;
    const sym = currency === 'INR' ? '₹' : '$';
    const sign = n > 0 ? '+' : (n < 0 ? '-' : '');
    const abs = Math.abs(n);
    return `${sign}${sym}${abs.toLocaleString(undefined, { maximumFractionDigits: 2 })}`;
  }

  function fmtNum(v, digits = 2) {
    const n = Number(v);
    if (!Number.isFinite(n)) return '0';
    return n.toLocaleString(undefined, { maximumFractionDigits: digits });
  }

  function setStatus(msg, isErr = false) {
    const el = q('pg-status-banner');
    if (!el) return;
    if (!msg) {
      el.style.display = 'none';
      el.textContent = '';
      return;
    }
    el.style.display = 'block';
    el.style.borderColor = isErr ? 'rgba(255,114,133,0.45)' : 'rgba(96,165,250,0.4)';
    el.style.color = isErr ? '#ff8fa0' : '#93c5fd';
    el.textContent = msg;
  }

  function readFilterPayload() {
    return {
      category: pgSelectedCategory,
      symbol: (q('pg-filter-symbol')?.value || '').trim(),
      channel: (q('pg-filter-channel')?.value || '').trim(),
      date_from: (q('pg-filter-from')?.value || '').trim(),
      date_to: (q('pg-filter-to')?.value || '').trim()
    };
  }

  function readRulesPayload() {
    const activeModeBtn = document.querySelector('#pg-mode-toggle button.active');
    const mode = activeModeBtn ? activeModeBtn.dataset.mode : 'normal';
    return {
      mode,
      reverse_trigger: q('pg-reverse-trigger')?.value || 'entry',
      override_sl_tp: !!q('pg-override-sltp')?.checked,
      override_unit: q('pg-override-unit')?.value || 'points',
      sl_distance: parseFloat(q('pg-sl-dist')?.value || '0') || 0,
      tp1_distance: parseFloat(q('pg-tp1-dist')?.value || '0') || 0,
      tp2_distance: parseFloat(q('pg-tp2-dist')?.value || '0') || 0,
      tp3_distance: parseFloat(q('pg-tp3-dist')?.value || '0') || 0,
      pullback_exit_enabled: !!q('pg-pullback-enabled')?.checked,
      pullback_arm_mode: q('pg-pullback-arm-mode')?.value || 'tp1',
      pullback_arm_value: parseFloat(q('pg-pullback-arm-val')?.value || '15') || 0,
      pullback_buffer_value: parseFloat(q('pg-pullback-buf')?.value || '0') || 0,
      reentry_enabled: !!q('pg-reentry-enabled')?.checked,
      reentry_arm_mode: q('pg-reentry-arm-mode')?.value || 'points',
      reentry_arm_value: parseFloat(q('pg-reentry-arm-val')?.value || '10') || 0,
      reentry_max_count: parseInt(q('pg-reentry-k')?.value || '2', 10) || 2,
      move_sl_to_entry_after_tp1: !!q('pg-move-sl-tp1')?.checked,
      trailing_sl_enabled: !!q('pg-trail-enabled')?.checked,
      trailing_sl_unit: q('pg-trail-unit')?.value || 'points',
      trailing_sl_value: parseFloat(q('pg-trail-val')?.value || '15') || 0,
      tp1_split_pct: parseFloat(q('pg-split-tp1')?.value || '100') || 0,
      tp2_split_pct: parseFloat(q('pg-split-tp2')?.value || '0') || 0,
      tp3_split_pct: parseFloat(q('pg-split-tp3')?.value || '0') || 0,
      tie_breaker: q('pg-tie-breaker')?.value || 'pessimistic',
      apply_friction: !!q('pg-apply-friction')?.checked,
      feed_mode: q('pg-feed-mode')?.value || '1m_candle',
      friction_profiles: pgFrictionProfiles
    };
  }

  function applyRulesToControls(rules) {
    if (!rules) return;
    const mode = rules.mode === 'reverse' ? 'reverse' : 'normal';
    document.querySelectorAll('#pg-mode-toggle button').forEach(btn => {
      btn.classList.toggle('active', btn.dataset.mode === mode);
    });
    if (q('pg-reverse-trigger-wrap')) q('pg-reverse-trigger-wrap').style.display = mode === 'reverse' ? 'block' : 'none';
    if (q('pg-reverse-trigger')) q('pg-reverse-trigger').value = rules.reverse_trigger || 'entry';

    if (q('pg-override-sltp')) q('pg-override-sltp').checked = !!rules.override_sl_tp;
    if (q('pg-sltp-fields')) q('pg-sltp-fields').style.display = rules.override_sl_tp ? 'flex' : 'none';
    if (q('pg-override-unit')) q('pg-override-unit').value = rules.override_unit || 'points';
    if (q('pg-sl-dist')) q('pg-sl-dist').value = rules.sl_distance ?? 20;
    if (q('pg-tp1-dist')) q('pg-tp1-dist').value = rules.tp1_distance ?? 30;
    if (q('pg-tp2-dist')) q('pg-tp2-dist').value = rules.tp2_distance ?? 50;
    if (q('pg-tp3-dist')) q('pg-tp3-dist').value = rules.tp3_distance ?? 75;

    if (q('pg-pullback-enabled')) q('pg-pullback-enabled').checked = !!rules.pullback_exit_enabled;
    if (q('pg-pullback-fields')) q('pg-pullback-fields').style.display = rules.pullback_exit_enabled ? 'flex' : 'none';
    if (q('pg-pullback-arm-mode')) q('pg-pullback-arm-mode').value = rules.pullback_arm_mode || 'tp1';
    if (q('pg-pullback-arm-val')) q('pg-pullback-arm-val').value = rules.pullback_arm_value ?? 15;
    if (q('pg-pullback-buf')) q('pg-pullback-buf').value = rules.pullback_buffer_value ?? 0;
    if (q('pg-pullback-buf-lbl')) q('pg-pullback-buf-lbl').textContent = String(rules.pullback_buffer_value ?? 0);

    if (q('pg-reentry-enabled')) q('pg-reentry-enabled').checked = !!rules.reentry_enabled;
    if (q('pg-reentry-fields')) q('pg-reentry-fields').style.display = rules.reentry_enabled ? 'flex' : 'none';
    if (q('pg-reentry-arm-mode')) q('pg-reentry-arm-mode').value = rules.reentry_arm_mode || 'points';
    if (q('pg-reentry-arm-val')) q('pg-reentry-arm-val').value = rules.reentry_arm_value ?? 10;
    if (q('pg-reentry-k')) q('pg-reentry-k').value = rules.reentry_max_count ?? 2;
    if (q('pg-reentry-k-lbl')) q('pg-reentry-k-lbl').textContent = String(rules.reentry_max_count ?? 2);

    if (q('pg-move-sl-tp1')) q('pg-move-sl-tp1').checked = !!rules.move_sl_to_entry_after_tp1;
    if (q('pg-trail-enabled')) q('pg-trail-enabled').checked = !!rules.trailing_sl_enabled;
    if (q('pg-trail-fields')) q('pg-trail-fields').style.display = rules.trailing_sl_enabled ? 'flex' : 'none';
    if (q('pg-trail-unit')) q('pg-trail-unit').value = rules.trailing_sl_unit || 'points';
    if (q('pg-trail-val')) q('pg-trail-val').value = rules.trailing_sl_value ?? 15;

    if (q('pg-split-tp1')) q('pg-split-tp1').value = rules.tp1_split_pct ?? 100;
    if (q('pg-split-tp2')) q('pg-split-tp2').value = rules.tp2_split_pct ?? 0;
    if (q('pg-split-tp3')) q('pg-split-tp3').value = rules.tp3_split_pct ?? 0;

    if (q('pg-tie-breaker')) q('pg-tie-breaker').value = rules.tie_breaker || 'pessimistic';
    if (q('pg-apply-friction')) q('pg-apply-friction').checked = rules.apply_friction !== false;
    if (q('pg-feed-mode')) q('pg-feed-mode').value = rules.feed_mode || '1m_candle';

    if (rules.friction_profiles && typeof rules.friction_profiles === 'object') {
      pgFrictionProfiles = JSON.parse(JSON.stringify(rules.friction_profiles));
      renderFrictionEditor();
    }
  }

  function renderCategoryPills() {
    const wrap = q('pg-category-pills');
    if (!wrap) return;
    wrap.innerHTML = PG_CATEGORIES.map(cat => {
      const val = cat === 'All' ? '' : cat;
      const active = pgSelectedCategory === val ? 'active' : '';
      return `<button type="button" class="category-filter ${active}" data-pg-cat="${esc(val)}">${esc(cat)}</button>`;
    }).join('');
    wrap.querySelectorAll('button').forEach(btn => {
      btn.onclick = () => {
        pgSelectedCategory = btn.dataset.pgCat || '';
        renderCategoryPills();
        scheduleSimulation(60);
      };
    });
  }

  function renderFrictionEditor() {
    const host = q('pg-friction-editor');
    if (!host) return;
    const keys = Object.keys(FRICTION_LABELS);
    host.innerHTML = keys.map(k => {
      const p = pgFrictionProfiles[k] || {
        category_key: k,
        flat_brokerage_per_order: 20,
        fee_pct_per_side: 0.05,
        spread_in_unit: 0.5,
        slippage_in_unit: 0.5,
        unit_label: 'pts'
      };
      return `
        <div class="pg-fric-card" data-fric-key="${esc(k)}">
          <h4>${esc(FRICTION_LABELS[k])}</h4>
          <div class="pg-two-col">
            <label>Flat Fee/Order<input type="number" step="0.5" min="0" data-f="flat_brokerage_per_order" value="${p.flat_brokerage_per_order ?? 0}"></label>
            <label>Tax/Fee % /side<input type="number" step="0.01" min="0" data-f="fee_pct_per_side" value="${p.fee_pct_per_side ?? 0}"></label>
            <label>Spread (${esc(p.unit_label || 'pts')})<input type="number" step="0.1" min="0" data-f="spread_in_unit" value="${p.spread_in_unit ?? 0}"></label>
            <label>Slippage (${esc(p.unit_label || 'pts')})<input type="number" step="0.1" min="0" data-f="slippage_in_unit" value="${p.slippage_in_unit ?? 0}"></label>
          </div>
        </div>
      `;
    }).join('');

    host.querySelectorAll('.pg-fric-card input').forEach(inp => {
      inp.oninput = () => {
        const card = inp.closest('.pg-fric-card');
        const key = card?.dataset.fricKey;
        const field = inp.dataset.f;
        if (!key || !field) return;
        pgFrictionProfiles[key] = pgFrictionProfiles[key] || { category_key: key };
        pgFrictionProfiles[key][field] = parseFloat(inp.value) || 0;
        scheduleSimulation(180);
      };
    });
  }

  function scheduleSimulation(delayMs = 150) {
    if (pgSimTimer) clearTimeout(pgSimTimer);
    pgSimTimer = setTimeout(() => { runSimulation(); }, delayMs);
  }

  async function runSimulation() {
    if (pgSimAbort) {
      try { pgSimAbort.abort(); } catch (_) {}
    }
    pgSimAbort = new AbortController();
    const payload = {
      filter: readFilterPayload(),
      rules: readRulesPayload()
    };
    try {
      const report = await api('/api/v1/playground/simulate', {
        method: 'POST',
        body: JSON.stringify(payload),
        signal: pgSimAbort.signal
      });
      pgLastReport = report;
      renderReport(report);
    } catch (e) {
      if (e && e.name === 'AbortError') return;
      setStatus(`Simulation error: ${e.message || e}`, true);
    }
  }

  function deltaPill(diff, suffix = '', invertGood = false, currency = null) {
    const n = Number(diff) || 0;
    if (Math.abs(n) < 0.005) return `<span class="pg-delta pg-delta-neu">0${suffix}</span>`;
    const isGood = invertGood ? n < 0 : n > 0;
    const cls = isGood ? 'pg-delta-pos' : 'pg-delta-neg';
    const txt = currency ? fmtCur(n, currency) : `${n > 0 ? '+' : ''}${fmtNum(n, 2)}${suffix}`;
    return `<span class="pg-delta ${cls}">${txt}</span>`;
  }

  function renderReport(r) {
    const cov = q('pg-coverage-pill');
    if (cov) {
      cov.textContent = `1m Cache: ${r.signals_with_candles} / ${r.matched_signals_total} signals`;
      cov.className = `pill ${r.signals_with_candles > 0 ? 'badge-blue' : 'badge-orange'}`;
    }
    const spd = q('pg-speed-pill');
    if (spd) {
      spd.style.display = 'inline-flex';
      spd.textContent = `${r.compute_ms} ms • ${r.feed_mode}`;
    }
    const fetchBtn = q('pg-fetch-missing-btn');
    if (fetchBtn) {
      fetchBtn.textContent = r.signals_missing_candles > 0
        ? `Fetch Missing 1m (${r.signals_missing_candles})`
        : 'All 1m Cached';
      fetchBtn.disabled = r.signals_missing_candles <= 0;
    }

    const base = r.baseline || {};
    const sim = r.simulated || {};
    const cur = sim.primary_currency || base.primary_currency || 'INR';

    const kpiHtml = [
      {
        label: 'Win Rate',
        simVal: `${fmtNum(sim.win_rate_pct, 1)}%`,
        baseVal: `Base ${fmtNum(base.win_rate_pct, 1)}%`,
        delta: deltaPill((sim.win_rate_pct || 0) - (base.win_rate_pct || 0), '%')
      },
      {
        label: 'Net P&L',
        simVal: fmtCur(sim.net_pnl, cur),
        baseVal: `Base ${fmtCur(base.net_pnl, cur)}`,
        delta: deltaPill((sim.net_pnl || 0) - (base.net_pnl || 0), '', false, cur),
        cls: (sim.net_pnl || 0) >= 0 ? 'green-txt' : 'red'
      },
      {
        label: 'Profit Factor',
        simVal: fmtNum(sim.profit_factor, 2),
        baseVal: `Base ${fmtNum(base.profit_factor, 2)}`,
        delta: deltaPill((sim.profit_factor || 0) - (base.profit_factor || 0))
      },
      {
        label: 'Max Drawdown',
        simVal: fmtCur(-(sim.max_drawdown || 0), cur),
        baseVal: `Base ${fmtCur(-(base.max_drawdown || 0), cur)}`,
        delta: deltaPill((sim.max_drawdown || 0) - (base.max_drawdown || 0), '', true, cur),
        cls: 'red'
      },
      {
        label: 'Net Expectancy',
        simVal: fmtCur(sim.expectancy, cur),
        baseVal: `Base ${fmtCur(base.expectancy, cur)}`,
        delta: deltaPill((sim.expectancy || 0) - (base.expectancy || 0), '', false, cur)
      },
      {
        label: 'Total Trades',
        simVal: String(sim.total_trades || 0),
        baseVal: `Base ${base.total_trades || 0} (${sim.triggered_signals || 0} sigs)`,
        delta: deltaPill((sim.total_trades || 0) - (base.total_trades || 0), '')
      }
    ].map(k => `
      <div class="pg-kpi-card">
        <div class="pg-kpi-label">${k.label}</div>
        <div class="pg-kpi-sim ${k.cls || ''}">${k.simVal}</div>
        <div class="pg-kpi-sub"><span>${k.baseVal}</span>${k.delta}</div>
      </div>
    `).join('');
    if (q('pg-kpi-strip')) q('pg-kpi-strip').innerHTML = kpiHtml;

    if (q('pg-impact-ribbon')) {
      q('pg-impact-ribbon').innerHTML = `
        <div class="pg-impact-item"><span>Breakeven Exits</span><b>${sim.breakeven_exits || 0}</b></div>
        <div class="pg-impact-item"><span>Avoided SL Hits</span><b class="green-txt">${sim.avoided_sl_hits || 0}</b></div>
        <div class="pg-impact-item"><span>Re-Entry Trades</span><b>${sim.reentry_trades || 0}</b></div>
        <div class="pg-impact-item"><span>Re-Entry Win Rate</span><b class="green-txt">${fmtNum(sim.reentry_win_rate_pct, 1)}%</b></div>
        <div class="pg-impact-item"><span>Friction &amp; Costs</span><b class="red">${fmtCur(-(sim.total_friction_cost || 0), cur)}</b></div>
        <div class="pg-impact-item"><span>W / L / BE</span><b>${sim.wins || 0} / ${sim.losses || 0} / ${sim.breakevens || 0}</b></div>
      `;
    }

    renderRecommender(r.recommendation, cur);
    renderExcursionSummary(r.excursions);
    renderHistograms(r.excursions);
    drawEquityCurve(r.equity_curve || [], cur);
    drawScatterPlot(r.excursions?.scatter_points || []);
    renderLedger(r.trades || []);
  }

  function renderRecommender(rec, cur) {
    const el = q('pg-recommender-card');
    if (!el || !rec) return;
    const modeTag = rec.mode === 'reverse'
      ? `Reverse • ${(rec.trigger || 'entry').toUpperCase()}`
      : 'Normal Mode';
    const u = rec.unit || 'points';
    el.innerHTML = `
      <div class="pg-rec-head">
        <div>
          <h2 style="margin:0 0 3px">Automated Statistical SL &amp; TP Recommender <span class="pill badge-orange" style="margin-left:6px">${esc(modeTag)}</span></h2>
          <p class="muted" style="margin:0;font-size:12px">${esc(rec.rationale || '')}</p>
        </div>
        <button type="button" id="pg-apply-optimal-btn" class="primary" ${rec.sample_size > 0 ? '' : 'disabled'}>
          Apply Optimal ${rec.mode === 'reverse' ? 'Reverse' : 'Normal'} SL &amp; TP
        </button>
      </div>
      <div class="pg-rec-grid">
        <div class="pg-rec-tile sl"><span>Ideal SL (P78 Noise)</span><b>${fmtNum(rec.ideal_sl, 2)} ${esc(u)}</b></div>
        <div class="pg-rec-tile"><span>Ideal TP1 (P50)</span><b>${fmtNum(rec.ideal_tp1, 2)} ${esc(u)}</b></div>
        <div class="pg-rec-tile"><span>Ideal TP2 (P75)</span><b>${fmtNum(rec.ideal_tp2, 2)} ${esc(u)}</b></div>
        <div class="pg-rec-tile"><span>Ideal TP3 (P90)</span><b>${fmtNum(rec.ideal_tp3, 2)} ${esc(u)}</b></div>
        <div class="pg-rec-tile meta"><span>Expected Win Rate</span><b>${fmtNum(rec.expected_win_rate_pct, 1)}%</b></div>
        <div class="pg-rec-tile meta"><span>TP1 Risk : Reward</span><b>1 : ${fmtNum(rec.expected_risk_reward, 2)}</b></div>
        <div class="pg-rec-tile meta"><span>Expected Expectancy</span><b>${fmtCur(rec.expected_net_expectancy, cur)}</b></div>
        <div class="pg-rec-tile meta"><span>Expected Profit Factor</span><b>${fmtNum(rec.expected_profit_factor, 2)}</b></div>
      </div>
    `;
    const btn = q('pg-apply-optimal-btn');
    if (btn) {
      btn.onclick = () => {
        if (q('pg-override-sltp')) q('pg-override-sltp').checked = true;
        if (q('pg-sltp-fields')) q('pg-sltp-fields').style.display = 'flex';
        if (q('pg-override-unit')) q('pg-override-unit').value = rec.unit || 'points';
        if (q('pg-sl-dist')) q('pg-sl-dist').value = rec.ideal_sl;
        if (q('pg-tp1-dist')) q('pg-tp1-dist').value = rec.ideal_tp1;
        if (q('pg-tp2-dist')) q('pg-tp2-dist').value = rec.ideal_tp2;
        if (q('pg-tp3-dist')) q('pg-tp3-dist').value = rec.ideal_tp3;
        setStatus(`Applied optimal ${rec.mode} SL/TP (${rec.ideal_sl} / ${rec.ideal_tp1} / ${rec.ideal_tp2} / ${rec.ideal_tp3} ${rec.unit}).`);
        scheduleSimulation(30);
      };
    }
  }

  function renderExcursionSummary(ex) {
    const el = q('pg-excursion-summary');
    if (!el || !ex) return;
    const gb1 = ex.post_tp1_giveback || {};
    const gb2 = ex.post_tp2_giveback || {};
    const ov = ex.post_sl_overshoot || {};
    el.innerHTML = `
      <div class="pg-exc-tile">
        <h4>Avg MFE / MAE (${ex.total_with_entry || 0} entered)</h4>
        <div class="pg-exc-row"><span>MFE (Pts / Pips / %)</span><b class="green-txt">${fmtNum(ex.avg_mfe_pts)} / ${fmtNum(ex.avg_mfe_pips, 1)} / ${fmtNum(ex.avg_mfe_pct)}%</b></div>
        <div class="pg-exc-row"><span>MAE (Pts / Pips / %)</span><b class="red">${fmtNum(ex.avg_mae_pts)} / ${fmtNum(ex.avg_mae_pips, 1)} / ${fmtNum(ex.avg_mae_pct)}%</b></div>
        <div class="pg-exc-row"><span>Hits (TP1 / TP2 / TP3 / SL)</span><b>${ex.tp1_hit_count || 0} / ${ex.tp2_hit_count || 0} / ${ex.tp3_hit_count || 0} / ${ex.sl_hit_count || 0}</b></div>
      </div>
      <div class="pg-exc-tile">
        <h4>Post-TP Reversal / Giveback</h4>
        <div class="pg-exc-row"><span>TP1 → Entry / SL</span><b>${fmtNum(ex.tp1_rev_to_entry_pct, 1)}% (${ex.tp1_rev_to_entry_count || 0}) / ${fmtNum(ex.tp1_rev_to_sl_pct, 1)}%</b></div>
        <div class="pg-exc-row"><span>TP2 → Entry / SL</span><b>${fmtNum(ex.tp2_rev_to_entry_pct, 1)}% (${ex.tp2_rev_to_entry_count || 0}) / ${fmtNum(ex.tp2_rev_to_sl_pct, 1)}%</b></div>
        <div class="pg-exc-row"><span>TP3 → Entry / SL</span><b>${fmtNum(ex.tp3_rev_to_entry_pct, 1)}% (${ex.tp3_rev_to_entry_count || 0}) / ${fmtNum(ex.tp3_rev_to_sl_pct, 1)}%</b></div>
      </div>
      <div class="pg-exc-tile">
        <h4>Post-TP Pullback Depth</h4>
        <div class="pg-exc-row"><span>After TP1 (P50 / P75 / P90)</span><b>${fmtNum(gb1.p50)} / ${fmtNum(gb1.p75)} / ${fmtNum(gb1.p90)} pts</b></div>
        <div class="pg-exc-row"><span>After TP2 (P50 / P75 / P90)</span><b>${fmtNum(gb2.p50)} / ${fmtNum(gb2.p75)} / ${fmtNum(gb2.p90)} pts</b></div>
        <div class="pg-exc-row"><span>Avg Giveback (TP1 / TP2)</span><b>${fmtNum(gb1.avg)} / ${fmtNum(gb2.avg)} pts</b></div>
      </div>
      <div class="pg-exc-tile">
        <h4>Post-SL Stop-Hunt Tracker</h4>
        <div class="pg-exc-row"><span>SL → Reversed to Entry</span><b style="color:var(--orange)">${fmtNum(ex.post_sl_rev_to_entry_pct, 1)}% (${ex.post_sl_rev_to_entry_count || 0})</b></div>
        <div class="pg-exc-row"><span>SL → Reversed to TP1 / TP2</span><b class="green-txt">${fmtNum(ex.post_sl_rev_to_tp1_pct, 1)}% / ${fmtNum(ex.post_sl_rev_to_tp2_pct, 1)}%</b></div>
        <div class="pg-exc-row"><span>Overshoot Past SL (P50/75/90)</span><b class="red">${fmtNum(ov.p50)} / ${fmtNum(ov.p75)} / ${fmtNum(ov.p90)} pts</b></div>
      </div>
    `;
  }

  function renderHistograms(ex) {
    const el = q('pg-histograms');
    if (!el || !ex) return;

    function buildHistHtml(title, bins, stats, isSl) {
      const pTxt = stats && stats.sample_count > 0
        ? `P50: ${fmtNum(stats.p50)} • P75: ${fmtNum(stats.p75)} • P90: ${fmtNum(stats.p90)} pts (n=${stats.sample_count})`
        : 'No samples yet';
      if (!bins || !bins.length) {
        return `<div class="pg-hist-box"><div class="pg-hist-title"><span>${title}</span><span class="muted" style="font-size:10.5px">${pTxt}</span></div><p class="muted" style="margin:6px 0;font-size:11.5px">No qualifying signals in this filter.</p></div>`;
      }
      const maxC = Math.max(1, ...bins.map(b => b.count || 0));
      const cols = bins.map(b => {
        const hPct = Math.max(4, Math.round(((b.count || 0) / maxC) * 100));
        return `
          <div class="pg-hist-col" title="${esc(b.label)} pts: ${b.count} signals">
            <span class="pg-hist-cnt">${b.count}</span>
            <div class="pg-hist-fill ${isSl ? 'sl' : ''}" style="height:${hPct}%"></div>
            <span class="pg-hist-lbl">${esc(b.label)}</span>
          </div>
        `;
      }).join('');
      return `
        <div class="pg-hist-box">
          <div class="pg-hist-title"><span>${title}</span><span class="muted mono" style="font-size:10.5px">${pTxt}</span></div>
          <div class="pg-hist-bars">${cols}</div>
        </div>
      `;
    }

    el.innerHTML =
      buildHistHtml('Post-TP1 Giveback Depth (pts)', ex.giveback_histogram, ex.post_tp1_giveback, false) +
      buildHistHtml('Post-SL Overshoot Beyond SL (pts)', ex.overshoot_histogram, ex.post_sl_overshoot, true);
  }

  function setupCanvas(canvas, heightPx) {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const widthPx = Math.max(280, Math.floor(canvas.parentElement.clientWidth - 16));
    canvas.width = widthPx * dpr;
    canvas.height = heightPx * dpr;
    canvas.style.width = widthPx + 'px';
    canvas.style.height = heightPx + 'px';
    const ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    return { ctx, w: widthPx, h: heightPx };
  }

  function drawEquityCurve(points, currency) {
    const canvas = q('pg-equity-canvas');
    if (!canvas) return;
    const { ctx, w, h } = setupCanvas(canvas, 240);
    ctx.clearRect(0, 0, w, h);
    pgEquityHitList = [];

    if (!points.length) {
      ctx.fillStyle = '#94a3bd';
      ctx.font = '12px system-ui, sans-serif';
      ctx.textAlign = 'center';
      ctx.fillText('No triggered trades with local 1-minute candles in this filter.', w / 2, h / 2);
      return;
    }

    const pad = { l: 58, r: 16, t: 16, b: 26 };
    const pw = w - pad.l - pad.r;
    const ph = h - pad.t - pad.b;

    const allVals = [0];
    points.forEach(p => { allVals.push(p.baseline_cum_pnl, p.simulated_cum_pnl); });
    let minV = Math.min(...allVals);
    let maxV = Math.max(...allVals);
    if (Math.abs(maxV - minV) < 1e-6) { minV -= 10; maxV += 10; }
    const span = maxV - minV;
    minV -= span * 0.08;
    maxV += span * 0.08;

    const xOf = i => pad.l + (points.length === 1 ? pw / 2 : (i / (points.length - 1)) * pw);
    const yOf = v => pad.t + ((maxV - v) / (maxV - minV)) * ph;

    // Horizontal grid + Y labels
    ctx.strokeStyle = '#1b2b4a';
    ctx.lineWidth = 1;
    ctx.fillStyle = '#8aa0c4';
    ctx.font = '10.5px ui-monospace, monospace';
    ctx.textAlign = 'right';
    for (let g = 0; g <= 4; g++) {
      const val = minV + ((maxV - minV) * g) / 4;
      const y = yOf(val);
      ctx.beginPath();
      ctx.moveTo(pad.l, y);
      ctx.lineTo(w - pad.r, y);
      ctx.stroke();
      ctx.fillText(fmtCur(val, currency), pad.l - 6, y + 3.5);
    }

    // Zero baseline
    const y0 = yOf(0);
    ctx.strokeStyle = 'rgba(148,163,189,0.45)';
    ctx.setLineDash([4, 4]);
    ctx.beginPath();
    ctx.moveTo(pad.l, y0);
    ctx.lineTo(w - pad.r, y0);
    ctx.stroke();
    ctx.setLineDash([]);

    // Baseline curve (Blue dashed)
    ctx.strokeStyle = '#60a5fa';
    ctx.lineWidth = 2;
    ctx.setLineDash([5, 4]);
    ctx.beginPath();
    points.forEach((p, i) => {
      const x = xOf(i), y = yOf(p.baseline_cum_pnl);
      if (i === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
    });
    ctx.stroke();
    ctx.setLineDash([]);

    // Simulated curve (Emerald solid + gradient fill)
    const grad = ctx.createLinearGradient(0, pad.t, 0, h - pad.b);
    grad.addColorStop(0, 'rgba(98,214,165,0.28)');
    grad.addColorStop(1, 'rgba(98,214,165,0.02)');
    ctx.beginPath();
    points.forEach((p, i) => {
      const x = xOf(i), y = yOf(p.simulated_cum_pnl);
      if (i === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
      pgEquityHitList.push({ x, y, p, currency });
    });
    ctx.strokeStyle = '#62d6a5';
    ctx.lineWidth = 2.4;
    ctx.stroke();

    ctx.lineTo(xOf(points.length - 1), y0);
    ctx.lineTo(xOf(0), y0);
    ctx.closePath();
    ctx.fillStyle = grad;
    ctx.fill();

    // X-axis trade index labels
    ctx.fillStyle = '#8aa0c4';
    ctx.textAlign = 'center';
    const xTicks = [0, Math.floor((points.length - 1) / 2), points.length - 1];
    xTicks.forEach(idx => {
      const pt = points[idx];
      if (!pt) return;
      ctx.fillText(`#${pt.index} ${(pt.timestamp || '').slice(5, 10)}`, xOf(idx), h - 8);
    });
  }

  function drawScatterPlot(points) {
    const canvas = q('pg-scatter-canvas');
    if (!canvas) return;
    const { ctx, w, h } = setupCanvas(canvas, 230);
    ctx.clearRect(0, 0, w, h);
    pgScatterHitList = [];

    if (!points.length) {
      ctx.fillStyle = '#94a3bd';
      ctx.font = '12px system-ui, sans-serif';
      ctx.textAlign = 'center';
      ctx.fillText('No entered signals with 1-minute excursions to plot.', w / 2, h / 2);
      return;
    }

    const unit = q('pg-scatter-unit')?.value || 'pts';
    const mfeKey = unit === 'pct' ? 'mfe_pct' : (unit === 'pips' ? 'mfe_pips' : 'mfe_pts');
    const maeKey = unit === 'pct' ? 'mae_pct' : (unit === 'pips' ? 'mae_pips' : 'mae_pts');

    const pad = { l: 48, r: 16, t: 14, b: 30 };
    const pw = w - pad.l - pad.r;
    const ph = h - pad.t - pad.b;

    const maxX = Math.max(1, ...points.map(p => Number(p[maeKey]) || 0)) * 1.1;
    const maxY = Math.max(1, ...points.map(p => Number(p[mfeKey]) || 0)) * 1.1;

    const xOf = v => pad.l + (v / maxX) * pw;
    const yOf = v => pad.t + ph - (v / maxY) * ph;

    // Grid
    ctx.strokeStyle = '#1b2b4a';
    ctx.lineWidth = 1;
    for (let g = 0; g <= 4; g++) {
      const y = pad.t + (ph * g) / 4;
      const x = pad.l + (pw * g) / 4;
      ctx.beginPath(); ctx.moveTo(pad.l, y); ctx.lineTo(w - pad.r, y); ctx.stroke();
      ctx.beginPath(); ctx.moveTo(x, pad.t); ctx.lineTo(x, pad.t + ph); ctx.stroke();
    }

    // 1:1 diagonal reference (MFE == MAE)
    const diagMax = Math.min(maxX, maxY);
    ctx.strokeStyle = 'rgba(255,187,102,0.35)';
    ctx.setLineDash([4, 4]);
    ctx.beginPath();
    ctx.moveTo(xOf(0), yOf(0));
    ctx.lineTo(xOf(diagMax), yOf(diagMax));
    ctx.stroke();
    ctx.setLineDash([]);

    // Dots
    points.forEach(p => {
      const x = xOf(Number(p[maeKey]) || 0);
      const y = yOf(Number(p[mfeKey]) || 0);
      const col = p.outcome === 'win' ? '#62d6a5' : (p.outcome === 'loss' ? '#ff7285' : '#ffbb66');
      ctx.fillStyle = col;
      ctx.globalAlpha = 0.82;
      ctx.beginPath();
      ctx.arc(x, y, 4.2, 0, Math.PI * 2);
      ctx.fill();
      pgScatterHitList.push({ x, y, p, mfe: p[mfeKey], mae: p[maeKey], unit });
    });
    ctx.globalAlpha = 1;

    // Axis labels
    ctx.fillStyle = '#8aa0c4';
    ctx.font = '10.5px ui-monospace, monospace';
    ctx.textAlign = 'center';
    ctx.fillText(`MAE (${unit}) — Adverse →`, pad.l + pw / 2, h - 7);
    ctx.save();
    ctx.translate(13, pad.t + ph / 2);
    ctx.rotate(-Math.PI / 2);
    ctx.fillText(`MFE (${unit}) — Favorable →`, 0, 0);
    ctx.restore();
  }

  function renderLedger(trades) {
    const el = q('pg-ledger-table');
    const sub = q('pg-ledger-sub');
    if (sub) sub.textContent = `Showing latest ${trades.length} simulated signals (1m candle replay).`;
    if (!el) return;
    if (!trades.length) {
      el.innerHTML = '<p class="muted" style="padding:10px 0">No simulated signals match the current filter.</p>';
      return;
    }
    const rows = trades.map(t => {
      const dirLabel = t.original_direction === t.trade_direction
        ? esc(t.trade_direction)
        : `${esc(t.original_direction)} → <b>${esc(t.trade_direction)}</b>`;
      const badgeCls = t.outcome === 'win' ? 'badge-green' : (t.outcome === 'loss' ? 'badge-red' : 'badge-orange');
      const pnlCls = t.net_pnl > 0 ? 'green-txt' : (t.net_pnl < 0 ? 'red' : 'muted');
      return `
        <tr>
          <td class="mono">#${t.signal_id}</td>
          <td><b>${esc(t.symbol)}</b><br><span class="muted" style="font-size:10.5px">${esc(t.category)}</span></td>
          <td style="max-width:160px;overflow:hidden;text-overflow:ellipsis">${esc(t.channel)}</td>
          <td class="mono">${dirLabel}</td>
          <td class="mono">${fmtNum(t.entry_price, 4)}</td>
          <td><span class="pill ${badgeCls}">${esc(t.outcome)}</span> <span class="muted" style="font-size:10.5px">${esc(t.exit_reason)}</span></td>
          <td class="mono ${pnlCls}"><b>${fmtCur(t.net_pnl, t.currency)}</b><br><span class="muted" style="font-size:10px">Fee ${fmtCur(-(t.friction_cost || 0), t.currency)}</span></td>
          <td class="mono">${t.trades_executed}${t.reentry_trades > 0 ? ` (+${t.reentry_trades} re)` : ''}${t.avoided_sl ? ' • <span class="green-txt">SL Saved</span>' : ''}</td>
          <td class="mono"><span class="green-txt">${fmtNum(t.mfe_pts)}</span> / <span class="red">${fmtNum(t.mae_pts)}</span></td>
        </tr>
      `;
    }).join('');
    el.innerHTML = `
      <table>
        <thead>
          <tr><th>ID</th><th>Symbol</th><th>Channel</th><th>Dir</th><th>Entry</th><th>Outcome</th><th>Net P&amp;L</th><th>Trades</th><th>MFE / MAE</th></tr>
        </thead>
        <tbody>${rows}</tbody>
      </table>
    `;
  }

  function renderPresets() {
    const el = q('pg-presets-list');
    if (!el) return;
    if (!pgPresets.length) {
      el.innerHTML = '<p class="muted" style="font-size:12px">No saved presets yet. Tune rules or click "Apply Optimal SL &amp; TP", then export &amp; save to your local database.</p>';
      return;
    }
    el.innerHTML = pgPresets.map(p => {
      const s = p.summary || {};
      const scopeLabel = p.scope_type === 'global' ? 'Global' : `${p.scope_type}: ${p.scope_value || 'All'}`;
      return `
        <div class="pg-preset-card" data-preset-id="${p.id}">
          <div class="pg-preset-head">
            <div>
              <b>${esc(p.name)}</b>
              <div style="display:flex;gap:5px;margin-top:4px;flex-wrap:wrap">
                <span class="pill ${p.mode === 'reverse' ? 'badge-orange' : 'badge-blue'}">${esc((p.mode || 'normal').toUpperCase())}</span>
                <span class="pill badge-blue">${esc(scopeLabel)}</span>
              </div>
            </div>
            <button type="button" class="ch-btn btn-danger pg-del-preset" data-id="${p.id}" style="padding:3px 7px;font-size:11px">Delete</button>
          </div>
          <div class="pg-exc-row"><span>Win Rate / Net P&amp;L</span><b class="mono">${fmtNum(s.win_rate_pct, 1)}% • ${fmtCur(s.net_pnl || 0, s.primary_currency || 'INR')}</b></div>
          <div class="actions">
            <button type="button" class="ch-btn pg-load-preset" data-id="${p.id}">Load</button>
            <button type="button" class="ch-btn pg-copy-preset" data-id="${p.id}">Copy JSON</button>
            <button type="button" class="ch-btn pg-dl-preset" data-id="${p.id}">Download</button>
          </div>
        </div>
      `;
    }).join('');

    el.querySelectorAll('.pg-load-preset').forEach(btn => {
      btn.onclick = () => {
        const preset = pgPresets.find(x => String(x.id) === String(btn.dataset.id));
        if (!preset) return;
        applyRulesToControls(preset.rules);
        setStatus(`Loaded preset "${preset.name}".`);
        scheduleSimulation(20);
      };
    });
    el.querySelectorAll('.pg-copy-preset').forEach(btn => {
      btn.onclick = async () => {
        const preset = pgPresets.find(x => String(x.id) === String(btn.dataset.id));
        if (!preset) return;
        await copyText(JSON.stringify(buildExportEnvelope(preset.name, preset.scope_type, preset.scope_value, preset.rules, preset.summary), null, 2));
        setStatus(`Copied JSON for "${preset.name}".`);
      };
    });
    el.querySelectorAll('.pg-dl-preset').forEach(btn => {
      btn.onclick = () => {
        const preset = pgPresets.find(x => String(x.id) === String(btn.dataset.id));
        if (!preset) return;
        downloadJson(preset.name, buildExportEnvelope(preset.name, preset.scope_type, preset.scope_value, preset.rules, preset.summary));
      };
    });
    el.querySelectorAll('.pg-del-preset').forEach(btn => {
      btn.onclick = async () => {
        try {
          await api(`/api/v1/playground/presets/${btn.dataset.id}`, { method: 'DELETE' });
          pgPresets = pgPresets.filter(x => String(x.id) !== String(btn.dataset.id));
          renderPresets();
          setStatus('Preset deleted.');
        } catch (e) {
          setStatus(`Delete failed: ${e.message}`, true);
        }
      };
    });
  }

  function buildExportEnvelope(name, scopeType, scopeValue, rules, summary) {
    return {
      schema_version: 'strategy_playground_v1',
      preset_name: name || 'Untitled Strategy Preset',
      exported_at: new Date().toISOString(),
      scope: { type: scopeType || 'global', value: scopeValue || '' },
      rules: rules || readRulesPayload(),
      backtest_summary: summary || (pgLastReport?.simulated || {})
    };
  }

  async function copyText(txt) {
    try {
      await navigator.clipboard.writeText(txt);
    } catch (_) {
      const ta = document.createElement('textarea');
      ta.value = txt;
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      ta.remove();
    }
  }

  function downloadJson(name, obj) {
    const slug = (name || 'strategy_preset').toLowerCase().replace(/[^a-z0-9]+/g, '_').replace(/^_|_$/g, '');
    const blob = new Blob([JSON.stringify(obj, null, 2)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `${slug || 'strategy_preset'}.json`;
    a.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  function resolveCurrentScopeValue(scopeType) {
    const f = readFilterPayload();
    if (scopeType === 'category') return f.category;
    if (scopeType === 'symbol') return f.symbol;
    if (scopeType === 'channel') return f.channel;
    return '';
  }

  function refreshExportModalPreview() {
    const name = (q('pg-preset-name')?.value || '').trim() || 'Playground Strategy';
    const scopeType = q('pg-preset-scope-type')?.value || 'global';
    const scopeValue = resolveCurrentScopeValue(scopeType);
    const payload = buildExportEnvelope(name, scopeType, scopeValue, readRulesPayload(), pgLastReport?.simulated || {});
    if (q('pg-preset-json-preview')) {
      q('pg-preset-json-preview').value = JSON.stringify(payload, null, 2);
    }
  }

  function openExportModal() {
    const modal = q('pg-preset-modal');
    if (!modal) return;
    const f = readFilterPayload();
    const rules = readRulesPayload();
    const suggestedScope = f.channel ? 'channel' : (f.symbol ? 'symbol' : (f.category ? 'category' : 'global'));
    if (q('pg-preset-scope-type')) q('pg-preset-scope-type').value = suggestedScope;
    const scopeLbl = f.symbol || f.channel || f.category || 'Global';
    if (q('pg-preset-name') && !q('pg-preset-name').value.trim()) {
      q('pg-preset-name').value = `${scopeLbl} ${rules.mode === 'reverse' ? 'Reverse ' + rules.reverse_trigger.toUpperCase() : 'Normal'} Lab`;
    }
    if (q('pg-preset-modal-msg')) q('pg-preset-modal-msg').textContent = '';
    refreshExportModalPreview();
    modal.classList.remove('hidden');
  }

  function bindCanvasTooltips() {
    const eqCanvas = q('pg-equity-canvas');
    const eqTip = q('pg-equity-tooltip');
    if (eqCanvas && eqTip) {
      eqCanvas.onmousemove = ev => {
        if (!pgEquityHitList.length) return;
        const rect = eqCanvas.getBoundingClientRect();
        const mx = ev.clientX - rect.left;
        let best = pgEquityHitList[0], bestDist = Infinity;
        for (const h of pgEquityHitList) {
          const d = Math.abs(h.x - mx);
          if (d < bestDist) { bestDist = d; best = h; }
        }
        if (bestDist > 26) { eqTip.style.display = 'none'; return; }
        eqTip.style.display = 'block';
        eqTip.style.left = Math.min(rect.width - 190, Math.max(8, best.x + 10)) + 'px';
        eqTip.style.top = Math.max(8, best.y - 44) + 'px';
        eqTip.innerHTML = `#${best.p.signal_id} ${esc(best.p.label)}<br>Sim: <b class="green-txt">${fmtCur(best.p.simulated_cum_pnl, best.currency)}</b><br>Base: <b style="color:var(--blue)">${fmtCur(best.p.baseline_cum_pnl, best.currency)}</b>`;
      };
      eqCanvas.onmouseleave = () => { eqTip.style.display = 'none'; };
    }

    const scCanvas = q('pg-scatter-canvas');
    const scTip = q('pg-scatter-tooltip');
    if (scCanvas && scTip) {
      scCanvas.onmousemove = ev => {
        if (!pgScatterHitList.length) return;
        const rect = scCanvas.getBoundingClientRect();
        const mx = ev.clientX - rect.left;
        const my = ev.clientY - rect.top;
        let best = null, bestDist = 14;
        for (const h of pgScatterHitList) {
          const d = Math.hypot(h.x - mx, h.y - my);
          if (d < bestDist) { bestDist = d; best = h; }
        }
        if (!best) { scTip.style.display = 'none'; return; }
        scTip.style.display = 'block';
        scTip.style.left = Math.min(rect.width - 200, Math.max(8, best.x + 10)) + 'px';
        scTip.style.top = Math.max(8, best.y - 48) + 'px';
        scTip.innerHTML = `#${best.p.signal_id} ${esc(best.p.symbol)} (${esc(best.p.outcome)})<br>${esc(best.p.channel)}<br>MFE: <b class="green-txt">${fmtNum(best.mfe)} ${best.unit}</b> • MAE: <b class="red">${fmtNum(best.mae)} ${best.unit}</b>`;
      };
      scCanvas.onmouseleave = () => { scTip.style.display = 'none'; };
    }
  }

  function bindPlaygroundEvents() {
    if (pgInitialized) return;
    pgInitialized = true;

    // Mode switch
    document.querySelectorAll('#pg-mode-toggle button').forEach(btn => {
      btn.onclick = () => {
        document.querySelectorAll('#pg-mode-toggle button').forEach(b => b.classList.remove('active'));
        btn.classList.add('active');
        const isRev = btn.dataset.mode === 'reverse';
        if (q('pg-reverse-trigger-wrap')) q('pg-reverse-trigger-wrap').style.display = isRev ? 'block' : 'none';
        scheduleSimulation(40);
      };
    });

    // Sub-section visibility toggles
    const togglePairs = [
      ['pg-override-sltp', 'pg-sltp-fields'],
      ['pg-pullback-enabled', 'pg-pullback-fields'],
      ['pg-reentry-enabled', 'pg-reentry-fields'],
      ['pg-trail-enabled', 'pg-trail-fields']
    ];
    togglePairs.forEach(([chkId, boxId]) => {
      const chk = q(chkId);
      if (!chk) return;
      chk.onchange = () => {
        if (q(boxId)) q(boxId).style.display = chk.checked ? 'flex' : 'none';
        scheduleSimulation(40);
      };
    });

    // Live slider value labels
    if (q('pg-pullback-buf')) {
      q('pg-pullback-buf').oninput = e => {
        if (q('pg-pullback-buf-lbl')) q('pg-pullback-buf-lbl').textContent = e.target.value;
        scheduleSimulation(120);
      };
    }
    if (q('pg-reentry-k')) {
      q('pg-reentry-k').oninput = e => {
        if (q('pg-reentry-k-lbl')) q('pg-reentry-k-lbl').textContent = e.target.value;
        scheduleSimulation(120);
      };
    }

    // All rule inputs trigger debounced simulation
    const ruleInputIds = [
      'pg-reverse-trigger', 'pg-override-unit', 'pg-sl-dist', 'pg-tp1-dist', 'pg-tp2-dist', 'pg-tp3-dist',
      'pg-pullback-arm-mode', 'pg-pullback-arm-val', 'pg-reentry-arm-mode', 'pg-reentry-arm-val',
      'pg-move-sl-tp1', 'pg-trail-unit', 'pg-trail-val', 'pg-split-tp1', 'pg-split-tp2', 'pg-split-tp3',
      'pg-tie-breaker', 'pg-apply-friction', 'pg-feed-mode'
    ];
    ruleInputIds.forEach(id => {
      const el = q(id);
      if (!el) return;
      el.addEventListener(el.tagName === 'INPUT' && el.type === 'number' ? 'input' : 'change', () => scheduleSimulation(140));
    });

    // Filter inputs
    ['pg-filter-symbol', 'pg-filter-channel', 'pg-filter-from', 'pg-filter-to'].forEach(id => {
      const el = q(id);
      if (el) el.onchange = () => scheduleSimulation(60);
    });

    if (q('pg-scatter-unit')) {
      q('pg-scatter-unit').onchange = () => {
        if (pgLastReport?.excursions?.scatter_points) drawScatterPlot(pgLastReport.excursions.scatter_points);
      };
    }

    // Mobile drawer
    const openDrawer = () => {
      q('pg-controls-drawer')?.classList.add('open');
      q('pg-drawer-backdrop')?.classList.add('open');
    };
    const closeDrawer = () => {
      q('pg-controls-drawer')?.classList.remove('open');
      q('pg-drawer-backdrop')?.classList.remove('open');
    };
    if (q('pg-mobile-rules-btn')) q('pg-mobile-rules-btn').onclick = openDrawer;
    if (q('pg-close-drawer-btn')) q('pg-close-drawer-btn').onclick = closeDrawer;
    if (q('pg-drawer-backdrop')) q('pg-drawer-backdrop').onclick = closeDrawer;

    // Reset buttons
    if (q('pg-reset-filters-btn')) {
      q('pg-reset-filters-btn').onclick = () => {
        pgSelectedCategory = '';
        if (q('pg-filter-symbol')) q('pg-filter-symbol').value = '';
        if (q('pg-filter-channel')) q('pg-filter-channel').value = '';
        if (q('pg-filter-from')) q('pg-filter-from').value = '';
        if (q('pg-filter-to')) q('pg-filter-to').value = '';
        renderCategoryPills();
        scheduleSimulation(30);
      };
    }
    if (q('pg-reset-rules-btn')) {
      q('pg-reset-rules-btn').onclick = () => {
        applyRulesToControls({
          mode: 'normal',
          reverse_trigger: 'entry',
          override_sl_tp: false,
          override_unit: 'points',
          sl_distance: 20, tp1_distance: 30, tp2_distance: 50, tp3_distance: 75,
          pullback_exit_enabled: false, pullback_arm_mode: 'tp1', pullback_arm_value: 15, pullback_buffer_value: 0,
          reentry_enabled: false, reentry_arm_mode: 'points', reentry_arm_value: 10, reentry_max_count: 2,
          move_sl_to_entry_after_tp1: false, trailing_sl_enabled: false, trailing_sl_unit: 'points', trailing_sl_value: 15,
          tp1_split_pct: 100, tp2_split_pct: 0, tp3_split_pct: 0,
          tie_breaker: 'pessimistic', apply_friction: true, feed_mode: '1m_candle',
          friction_profiles: pgMeta?.default_friction_profiles || pgFrictionProfiles
        });
        setStatus('Reset rules to default baseline configuration.');
        scheduleSimulation(30);
      };
    }

    // Rebuild cache
    if (q('pg-rebuild-cache-btn')) {
      q('pg-rebuild-cache-btn').onclick = async () => {
        const btn = q('pg-rebuild-cache-btn');
        btn.disabled = true;
        setStatus('Rebuilding 1-minute excursion cache from local candles...');
        try {
          const res = await api('/api/v1/playground/cache/rebuild', { method: 'POST', body: JSON.stringify({ force: true }) });
          setStatus(`Cache rebuilt in ${res.elapsed_ms} ms (${res.signals_with_candles}/${res.total_signals} signals with 1m data).`);
          await runSimulation();
        } catch (e) {
          setStatus(`Cache rebuild failed: ${e.message}`, true);
        } finally {
          btn.disabled = false;
        }
      };
    }

    // Opt-in Fetch Missing 1m Candles
    if (q('pg-fetch-missing-btn')) {
      q('pg-fetch-missing-btn').onclick = async () => {
        const btn = q('pg-fetch-missing-btn');
        btn.disabled = true;
        setStatus('Fetching missing 1-minute candles (up to 20 signals per batch)...');
        try {
          const res = await api('/api/v1/playground/fetch-missing', {
            method: 'POST',
            body: JSON.stringify({ filter: readFilterPayload(), max_batch: 20 })
          });
          setStatus(`Fetched 1m candles for ${res.fetched_with_candles}/${res.attempted} signals (${res.remaining_missing} still missing).`);
          await runSimulation();
        } catch (e) {
          setStatus(`Fetch missing candles failed: ${e.message}`, true);
        } finally {
          btn.disabled = false;
        }
      };
    }

    // Export / Save Preset modal
    if (q('pg-open-export-btn')) q('pg-open-export-btn').onclick = openExportModal;
    if (q('pg-save-preset-inline-btn')) q('pg-save-preset-inline-btn').onclick = openExportModal;
    if (q('pg-preset-modal-close')) q('pg-preset-modal-close').onclick = () => q('pg-preset-modal')?.classList.add('hidden');
    if (q('pg-preset-name')) q('pg-preset-name').oninput = refreshExportModalPreview;
    if (q('pg-preset-scope-type')) q('pg-preset-scope-type').onchange = refreshExportModalPreview;

    if (q('pg-preset-copy-btn')) {
      q('pg-preset-copy-btn').onclick = async () => {
        await copyText(q('pg-preset-json-preview')?.value || '{}');
        if (q('pg-preset-modal-msg')) q('pg-preset-modal-msg').textContent = 'Copied Live Auto-Trader rule JSON to clipboard.';
      };
    }
    if (q('pg-preset-download-btn')) {
      q('pg-preset-download-btn').onclick = () => {
        const name = (q('pg-preset-name')?.value || 'strategy_preset').trim();
        const obj = JSON.parse(q('pg-preset-json-preview')?.value || '{}');
        downloadJson(name, obj);
        if (q('pg-preset-modal-msg')) q('pg-preset-modal-msg').textContent = 'Downloaded JSON preset file.';
      };
    }
    if (q('pg-preset-save-btn')) {
      q('pg-preset-save-btn').onclick = async () => {
        const name = (q('pg-preset-name')?.value || '').trim();
        if (!name) {
          if (q('pg-preset-modal-msg')) q('pg-preset-modal-msg').textContent = 'Please enter a preset name.';
          return;
        }
        const scopeType = q('pg-preset-scope-type')?.value || 'global';
        const scopeValue = resolveCurrentScopeValue(scopeType);
        try {
          const res = await api('/api/v1/playground/presets', {
            method: 'POST',
            body: JSON.stringify({
              name,
              scope_type: scopeType,
              scope_value: scopeValue,
              rules: readRulesPayload(),
              summary: pgLastReport?.simulated || {}
            })
          });
          if (res.preset) {
            pgPresets = [res.preset, ...pgPresets.filter(x => x.id !== res.preset.id)];
            renderPresets();
          }
          if (q('pg-preset-modal-msg')) q('pg-preset-modal-msg').textContent = `Saved "${name}" to local database.`;
          setStatus(`Saved preset "${name}" to SQLite preset library.`);
        } catch (e) {
          if (q('pg-preset-modal-msg')) q('pg-preset-modal-msg').textContent = `Save failed: ${e.message}`;
        }
      };
    }

    bindCanvasTooltips();

    // Redraw canvases on resize when Playground is active
    window.addEventListener('resize', () => {
      if (q('playground')?.classList.contains('active') && pgLastReport) {
        const cur = pgLastReport.simulated?.primary_currency || 'INR';
        drawEquityCurve(pgLastReport.equity_curve || [], cur);
        drawScatterPlot(pgLastReport.excursions?.scatter_points || []);
      }
    });
  }

  window.loadPlaygroundView = async function loadPlaygroundView() {
    bindPlaygroundEvents();
    renderCategoryPills();
    try {
      const meta = await api('/api/v1/playground/filters');
      pgMeta = meta;
      if (!Object.keys(pgFrictionProfiles).length && meta.default_friction_profiles) {
        pgFrictionProfiles = JSON.parse(JSON.stringify(meta.default_friction_profiles));
        renderFrictionEditor();
      }
      const symSel = q('pg-filter-symbol');
      if (symSel) {
        const prev = symSel.value;
        symSel.innerHTML = '<option value="">All Symbols</option>' +
          (meta.symbols || []).map(s => `<option value="${esc(s)}">${esc(s)}</option>`).join('');
        symSel.value = prev;
      }
      const chSel = q('pg-filter-channel');
      if (chSel) {
        const prev = chSel.value;
        chSel.innerHTML = '<option value="">All Channels</option>' +
          (meta.channels || []).map(c => `<option value="${esc(c)}">${esc(c)}</option>`).join('');
        chSel.value = prev;
      }
      pgPresets = meta.presets || [];
      renderPresets();
      await runSimulation();
    } catch (e) {
      setStatus(`Failed loading Playground: ${e.message || e}`, true);
    }
  };
})();
