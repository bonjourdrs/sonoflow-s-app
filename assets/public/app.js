(function () {
  'use strict';

  var PRESETS = ['专业录音室', '低频舒缓', '低音增强', '人声', '古典', '播客', '沉浸', '电音', '嘻哈', '沙发音乐', '流行', '人声增强'];
  var CUSTOM_NAME = '自定义音效';
  var EQ_FREQ = ['68', '288', '682', '1.6k', '2k', '3.5k', '4.8k', '7.4k', '9.3k', '13.2k'];
  var EQ_BANDS = 10;

  var WAVE_SVG = '<svg viewBox="0 0 32 32" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"><path d="M5 17v6M10 11v14M15 7v18M20 12v12M25 15v8"/></svg>';
  var CHEV_SVG = '<svg viewBox="0 0 24 24" width="20" height="20" fill="none"><path d="m9 5 7 7-7 7" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>';

  var B = window.SonoBridge || null;
  var state = null;
  var stack = ['home'];
  var current = 'home';
  var pendingHome = false;
  var autoDevices = false;
  var customDraft = null;
  var customDirty = false;
  var pendingEq = null;
  var pendingEqTimer = null;
  var soundBuilt = false;
  var eqBuilt = false;
  var toastTimer = null;
  var lastLogText = null;

  function $(id) { return document.getElementById(id); }

  function bridge(method) {
    if (!B || typeof B[method] !== 'function') {
      toast('内部桥接不可用');
      return undefined;
    }
    try {
      var args = Array.prototype.slice.call(arguments, 1);
      return B[method].apply(B, args);
    } catch (e) {
      console.error('bridge ' + method + ' failed', e);
      return undefined;
    }
  }

  function toast(msg) {
    var el = $('toast');
    if (!el) return;
    el.textContent = msg;
    el.classList.add('show');
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { el.classList.remove('show'); }, 2200);
  }

  function escHtml(s) {
    return String(s == null ? '' : s).replace(/[&<>"]/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c];
    });
  }

  function setHtmlIfChanged(el, html) {
    if (el.__html === html) return;
    el.__html = html;
    el.innerHTML = html;
  }

  function presetName(p) {
    if (p >= 0 && p < PRESETS.length) return PRESETS[p];
    if (p === 12) return CUSTOM_NAME;
    return '—';
  }

  function listenName(m) {
    if (m === 0) return '关闭';
    if (m === 1) return '降噪';
    if (m === 3) return '通透';
    return '—';
  }

  function connName(c) {
    if (c === 0) return '标准';
    if (c === 1) return '游戏模式';
    if (c === 2) return 'LDAC';
    return '—';
  }

  // ---------------- 导航 ----------------
  function navigate(screen) {
    if (screen === current) return;
    stack.push(screen);
    current = screen;
    syncScreen();
    onEnter(screen);
  }

  function goBack() {
    if (stack.length > 1) {
      stack.pop();
      current = stack[stack.length - 1];
      syncScreen();
      onEnter(current);
      return true;
    }
    return false;
  }

  function resetToHome() {
    stack = ['home'];
    current = 'home';
    syncScreen();
    onEnter('home');
  }

  function syncScreen() {
    var list = document.querySelectorAll('.screen');
    for (var i = 0; i < list.length; i++) {
      list[i].classList.toggle('active', list[i].id === 'screen-' + current);
    }
    window.scrollTo(0, 0);
  }

  function onEnter(screen) {
    if (screen === 'devices') {
      bridge('refreshBonded');
      renderDevices();
    } else if (screen === 'custom') {
      initCustomDraft();
    } else if (screen === 'sound') {
      renderSound();
    } else if (screen === 'dual') {
      renderDual();
    } else if (screen === 'settings') {
      renderSettings();
    } else if (screen === 'home') {
      renderHome();
    }
  }

  function navigateDevices() {
    navigate('devices');
  }

  function ensureConnected() {
    if (state && state.connected) return true;
    toast('耳机未连接，请先连接耳机');
    if (current !== 'devices') navigateDevices();
    return false;
  }

  // ---------------- 主页渲染 ----------------
  function setSwitch(el, on, disabled) {
    if (!el) return;
    el.classList.toggle('on', !!on);
    el.classList.toggle('disabled', !!disabled);
    el.setAttribute('aria-checked', on ? 'true' : 'false');
  }

  function renderHome() {
    if (!state) return;
    var s = state;
    var chip = $('conn-chip');
    var chipText = $('conn-chip-text');
    chip.classList.remove('ok', 'warn');
    if (s.connected) {
      chip.classList.add('ok');
      chipText.textContent = '已连接 · ' + (s.deviceName || '1MORE SonoFlow S');
    } else if (s.connecting) {
      chip.classList.add('warn');
      chipText.textContent = '正在连接…';
    } else {
      chipText.textContent = '未连接 · 点击选择设备';
    }
    $('hero').classList.toggle('offline', !s.connected);

    var pct = typeof s.battery === 'number' ? s.battery : -1;
    $('battery-text').textContent = pct >= 0 ? (pct + '%') : '--%';
    var fill = $('battery-fill');
    fill.style.width = (pct >= 0 ? Math.max(4, Math.min(100, pct)) : 0) + '%';
    fill.style.opacity = pct >= 0 ? '1' : '0';

    var segItems = document.querySelectorAll('#segment .seg-item');
    for (var i = 0; i < segItems.length; i++) {
      var mode = Number(segItems[i].getAttribute('data-mode'));
      segItems[i].classList.toggle('active', !!s.connected && s.listenMode === mode);
    }
    $('segment').classList.toggle('dim', !s.connected);

    // 只在“未连接”或“明确互斥”时禁用；状态未知（-1，可能未及回读）不锁定，允许用户直接下发尝试
    setSwitch($('sw-spatial'), s.spatial === 1, !s.connected || s.connectionMode === 2);
    setSwitch($('sw-ldac'), s.connectionMode === 2, !s.connected || s.spatial === 1);
    setSwitch($('sw-game'), s.connectionMode === 1, !s.connected);

    $('preset-name').textContent = presetName(s.preset);
  }

  // ---------------- 设备页 ----------------
  function devRow(d, connected, connecting) {
    var bonded = d.bonded !== undefined ? d.bonded : true;
    var sub = escHtml(d.address || '');
    if (connected) sub += ' · 当前设备';
    else if (connecting) sub += ' · 正在连接…';
    else if (!bonded) sub += ' · 未配对';
    return '<button class="dev-row' + (connecting ? ' connecting' : '') + '" data-address="' + escHtml(d.address || '') + '">' +
      '<div class="dev-row-main"><div class="dev-row-name">' + escHtml(d.name || '未命名设备') + '</div>' +
      '<div class="dev-row-addr">' + sub + '</div></div>' +
      '<span class="chev">' + CHEV_SVG + '</span></button>';
  }

  function renderDevices() {
    if (!state) return;
    var s = state;
    $('bt-notice').hidden = !(s.btSupported && !s.btEnabled);

    var errEl = $('error-notice');
    if (!s.connected && !s.connecting && s.lastError) {
      $('error-text').textContent = s.lastError;
      errEl.hidden = false;
    } else {
      errEl.hidden = true;
    }

    var connEl = $('connecting-card');
    if (s.connecting) {
      $('connecting-name').textContent = s.deviceName || '1MORE SonoFlow S';
      $('connecting-sub').textContent = s.stage || '正在建立蓝牙连接，请稍候…';
      connEl.hidden = false;
    } else {
      connEl.hidden = true;
    }

    var connCard = $('connected-card');
    if (s.connected) {
      connCard.hidden = false;
      $('cur-dev-name').textContent = s.deviceName || '1MORE SonoFlow S';
      $('cur-dev-addr').textContent = s.deviceAddress || '';
    } else {
      connCard.hidden = true;
    }
    var connecting = s.connecting ? s.deviceAddress : '';

    var bonded = $('bonded-list');
    if (s.bonded && s.bonded.length) {
      setHtmlIfChanged(bonded, s.bonded.map(function (d) {
        return devRow(d, s.connected && d.address === s.deviceAddress, connecting && d.address === connecting);
      }).join(''));
    } else {
      setHtmlIfChanged(bonded, '<div class="empty">暂无已配对设备</div>');
    }

    var seen = {};
    var found = (s.scanResults || []).filter(function (d) {
      if (!d.address || seen[d.address]) return false;
      seen[d.address] = 1;
      return true;
    });
    var scan = $('scan-list');
    if (found.length) {
      setHtmlIfChanged(scan, found.map(function (d) {
        return devRow(d, s.connected && d.address === s.deviceAddress, connecting && d.address === connecting);
      }).join(''));
    } else {
      setHtmlIfChanged(scan, '<div class="empty">' + (s.scanning ? '正在搜索附近设备…' : '点击「搜索附近设备」查找耳机') + '</div>');
    }
    $('btn-scan').textContent = s.scanning ? '停止搜索' : '搜索附近设备';
    $('scan-tip').textContent = s.scanning ? '正在搜索…请保持耳机处于开机状态' : '';
  }

  function onDeviceListClick(ev) {
    var row = ev.target.closest ? ev.target.closest('.dev-row') : null;
    if (!row) return;
    var addr = row.getAttribute('data-address');
    if (!addr) return;
    if (state && state.connecting) {
      toast('正在连接，请稍候');
      return;
    }
    pendingHome = true;
    bridge('connectOrPair', addr);
  }

  // ---------------- 风格音效 ----------------
  function buildSoundGrid() {
    var html = '';
    for (var i = 0; i < PRESETS.length; i++) {
      html += '<button class="sound-tile" data-preset="' + i + '">' + WAVE_SVG +
        '<span class="sound-tile-name">' + PRESETS[i] + '</span></button>';
    }
    html += '<button class="sound-tile sound-tile-custom" data-custom="1" data-preset="12">' + WAVE_SVG +
      '<span class="sound-tile-name">' + CUSTOM_NAME + '</span><span class="chev">' + CHEV_SVG + '</span></button>';
    $('sound-grid').innerHTML = html;
    soundBuilt = true;
  }

  function renderSound() {
    if (!state) return;
    if (!soundBuilt) buildSoundGrid();
    var tiles = document.querySelectorAll('#sound-grid .sound-tile');
    for (var i = 0; i < tiles.length; i++) {
      var p = tiles[i].getAttribute('data-preset');
      var active = p !== null && Number(p) === state.preset;
      tiles[i].classList.toggle('active', active);
    }
    $('sound-sub').textContent = state.connected
      ? ('当前音效：' + presetName(state.preset))
      : '耳机未连接，无法切换音效';
  }

  // ---------------- 自定义 EQ ----------------
  function gainText(ui) {
    var db = (ui - 60) / 20;
    var rounded = Math.round(db * 100) / 100;
    var s = String(rounded);
    if (rounded === 0) return '0';
    return (rounded > 0 ? '+' : '') + s;
  }

  function buildEqColumns() {
    var html = '<div class="eq-zero"></div>';
    for (var i = 0; i < EQ_BANDS; i++) {
      html += '<div class="eq-col" data-idx="' + i + '">' +
        '<div class="eq-val">0</div>' +
        '<div class="eq-wrap"><input type="range" min="0" max="120" step="5" value="60" data-idx="' + i + '"></div>' +
        '<div class="eq-freq">' + EQ_FREQ[i] + '</div></div>';
    }
    $('eq-panel').innerHTML = html;
    var inputs = $('eq-panel').querySelectorAll('input[type=range]');
    for (var j = 0; j < inputs.length; j++) {
      inputs[j].addEventListener('input', function () {
        var idx = Number(this.getAttribute('data-idx'));
        if (!customDraft) customDraft = new Array(EQ_BANDS).fill(60);
        customDraft[idx] = Number(this.value);
        customDirty = true;
        updateEqColumn(idx);
      });
    }
    eqBuilt = true;
  }

  function sameEq(a, b) {
    if (!a || !b || a.length !== b.length) return false;
    for (var i = 0; i < a.length; i++) {
      if (Number(a[i]) !== Number(b[i])) return false;
    }
    return true;
  }

  function initCustomDraft() {
    if (!eqBuilt) buildEqColumns();
    if (!customDraft) customDraft = new Array(EQ_BANDS).fill(60);
    if (!customDirty && !pendingEq && state && state.eq) customDraft = state.eq.slice();
    syncEqUi();
  }

  function syncEqUi() {
    if (!customDraft) return;
    for (var i = 0; i < EQ_BANDS; i++) {
      var col = document.querySelector('#eq-panel .eq-col[data-idx="' + i + '"]');
      if (!col) continue;
      var input = col.querySelector('input');
      input.value = customDraft[i];
      updateEqColumn(i);
    }
  }

  function updateEqColumn(i) {
    var col = document.querySelector('#eq-panel .eq-col[data-idx="' + i + '"]');
    if (!col || !customDraft) return;
    col.querySelector('.eq-val').textContent = gainText(customDraft[i]);
  }

  function renderCustom() {
    if (!state) return;
    if (!eqBuilt) buildEqColumns();
    if (!customDraft) initCustomDraft();
    if (pendingEq) {
      // 已下发、等待耳机确认：确认前保持草稿显示，确认后切换到设备回读值
      if (state.eq && sameEq(state.eq, pendingEq)) {
        customDraft = state.eq.slice();
        pendingEq = null;
        customDirty = false;
        if (pendingEqTimer) { clearTimeout(pendingEqTimer); pendingEqTimer = null; }
        syncEqUi();
      }
    } else if (!customDirty && state.eq && !sameEq(customDraft, state.eq)) {
      customDraft = state.eq.slice();
      syncEqUi();
    }
    $('eq-apply').classList.toggle('disabled', !state.connected || !!pendingEq);
  }

  // ---------------- 双设备 ----------------
  function renderDual() {
    if (!state) return;
    setSwitch($('sw-dual'), state.dual === 1, !state.connected);
    var txt;
    if (state.dual === 1) txt = '已开启';
    else if (state.dual === 0) txt = '已关闭';
    else txt = state.connected ? '读取中…' : '未连接';
    $('dual-status').textContent = '当前状态：' + txt;
  }

  // ---------------- 连接信息 ----------------
  function renderSettings() {
    if (!state) return;
    var s = state;
    $('info-name').textContent = s.deviceName || '—';
    $('info-addr').textContent = s.deviceAddress || '—';
    $('info-conn').textContent = s.connected ? '已连接' : (s.connecting ? '正在连接…' : '未连接');
    $('info-fw').textContent = s.firmware || '—';
    $('info-battery').textContent = s.battery >= 0 ? (s.battery + '%') : '—';
    $('info-listen').textContent = listenName(s.listenMode);
    $('info-connmode').textContent = connName(s.connectionMode);
    $('info-preset').textContent = presetName(s.preset);

    var logArr = s.logs || [];
    var txt = logArr.join('\n');
    if (txt !== lastLogText) {
      lastLogText = txt;
      var pre = $('log-pre');
      pre.textContent = txt || '（暂无日志）';
      pre.scrollTop = pre.scrollHeight;
    }
  }

  // ---------------- 总渲染 ----------------
  function render() {
    if (!state) return;
    renderHome();
    if (current === 'devices') renderDevices();
    else if (current === 'sound') renderSound();
    else if (current === 'custom') renderCustom();
    else if (current === 'dual') renderDual();
    else if (current === 'settings') renderSettings();
  }

  // ---------------- 事件绑定 ----------------
  function bindEvents() {
    $('home-devices').addEventListener('click', function () { navigate('devices'); });
    $('home-settings').addEventListener('click', function () { navigate('settings'); });
    $('conn-chip').addEventListener('click', function () { navigate('devices'); });

    var backs = document.querySelectorAll('[data-back]');
    for (var i = 0; i < backs.length; i++) {
      backs[i].addEventListener('click', function () { goBack(); });
    }

    var segItems = document.querySelectorAll('#segment .seg-item');
    for (var j = 0; j < segItems.length; j++) {
      (function (btn) {
        btn.addEventListener('click', function () {
          if (!ensureConnected()) return;
          var mode = Number(btn.getAttribute('data-mode'));
          if (state.listenMode === mode) return;
          bridge('setListenMode', mode);
        });
      })(segItems[j]);
    }

    $('sw-spatial').addEventListener('click', function () {
      if (!ensureConnected()) return;
      bridge('setSpatial', state.spatial !== 1);
    });

    $('sw-ldac').addEventListener('click', function () {
      if (!ensureConnected()) return;
      bridge('setConnectionMode', state.connectionMode === 2 ? 0 : 2);
    });

    $('sw-game').addEventListener('click', function () {
      if (!ensureConnected()) return;
      bridge('setConnectionMode', state.connectionMode === 1 ? 0 : 1);
    });

    $('go-sound').addEventListener('click', function () { navigate('sound'); });
    $('go-dual').addEventListener('click', function () { navigate('dual'); });
    $('go-guide').addEventListener('click', function () { navigate('guide'); });

    // 设备页
    $('btn-enable-bt').addEventListener('click', function () { bridge('enableBluetooth'); });
    $('btn-bt-settings').addEventListener('click', function () { bridge('openBluetoothSettings'); });
    $('btn-scan').addEventListener('click', function () {
      if (state && state.scanning) bridge('stopScan');
      else bridge('startScan');
    });
    $('btn-disconnect').addEventListener('click', function () { bridge('disconnect'); });
    $('bonded-list').addEventListener('click', onDeviceListClick);
    $('scan-list').addEventListener('click', onDeviceListClick);

    // 风格音效
    $('sound-grid').addEventListener('click', function (ev) {
      var t = ev.target.closest ? ev.target.closest('.sound-tile') : null;
      if (!t) return;
      if (t.getAttribute('data-custom')) { navigate('custom'); return; }
      if (!ensureConnected()) return;
      bridge('setPreset', Number(t.getAttribute('data-preset')));
    });

    // 自定义 EQ
    $('eq-reset').addEventListener('click', function () {
      if (pendingEqTimer) { clearTimeout(pendingEqTimer); pendingEqTimer = null; }
      pendingEq = null;
      customDraft = new Array(EQ_BANDS).fill(60);
      customDirty = true;
      syncEqUi();
      renderCustom();
    });
    $('eq-apply').addEventListener('click', function () {
      if (!ensureConnected()) return;
      if (!customDraft || pendingEq) return;
      pendingEq = customDraft.slice();
      customDirty = false;
      bridge('applyCustomEq', JSON.stringify(customDraft));
      if (pendingEqTimer) clearTimeout(pendingEqTimer);
      pendingEqTimer = setTimeout(function () {
        pendingEqTimer = null;
        if (pendingEq) { pendingEq = null; renderCustom(); }
      }, 2500);
      renderCustom();
    });

    // 双设备
    $('sw-dual').addEventListener('click', function () {
      if (!ensureConnected()) return;
      bridge('setDualDevice', state.dual !== 1);
    });

    // 连接信息
    $('btn-refresh').addEventListener('click', function () { bridge('refresh'); toast('已重新读取状态'); });
    $('btn-settings-disconnect').addEventListener('click', function () { bridge('disconnect'); });
    $('btn-clear-logs').addEventListener('click', function () {
      lastLogText = null;
      bridge('clearLogs');
    });
    $('btn-copy-logs').addEventListener('click', function () {
      bridge('copyLogs');
    });
  }

  // ---------------- 对外回调（由 Java 调用） ----------------
  window.__onSonoState = function (json) {
    try {
      state = JSON.parse(json);
    } catch (e) {
      console.error('bad state json', e);
      return;
    }
    if (pendingHome && state.connected) {
      pendingHome = false;
      resetToHome();
    } else if (autoDevices && state.connected) {
      autoDevices = false;
      resetToHome();
    }
    render();
  };

  window.__onSonoToast = function (msg) {
    var s = String(msg == null ? '' : msg);
    // 自定义 EQ 下发被耳机拒绝/无响应/断开：立即解除待确认态并回读设备真实值，不等兜底定时器
    if (pendingEq && (s.indexOf('设置自定义音效失败') >= 0 || s.indexOf('切换自定义音效失败') >= 0
        || s.indexOf('耳机连接已断开') >= 0)) {
      if (pendingEqTimer) { clearTimeout(pendingEqTimer); pendingEqTimer = null; }
      pendingEq = null;
      renderCustom();
    }
    toast(s);
  };

  window.__handleBack = function () {
    return goBack();
  };

  // ---------------- 初始化 ----------------
  function init() {
    if (!B) {
      document.body.innerHTML = '<div style="padding:40px;font-size:15px;color:var(--sub)">SonoBridge 不可用</div>';
      return;
    }
    var ver = bridge('getVersion');
    if (ver) {
      var bn = document.getElementById('build-note');
      if (bn) bn.textContent = 'SonoFlow S 控制器 v' + ver + ' · 协议参考 1MORE App 2.4.6';
    }
    buildEqColumns();
    bindEvents();
    var raw = bridge('getState');
    if (raw) {
      try { state = JSON.parse(raw); } catch (e) { state = null; }
    }
    if (state && !state.connected && !state.connecting && !state.deviceAddress) {
      stack = ['home', 'devices'];
      current = 'devices';
      autoDevices = true;
    }
    syncScreen();
    render();
    bridge('refreshBonded');
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();