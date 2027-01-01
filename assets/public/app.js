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
  var soundBuiltKey = '';
  var eqBuilt = false;
  var toastTimer = null;
  var lastLogText = null;
  var gestureSheetTarget = null;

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

  // ---------------- 能力模型（后端 DeviceProfile 输出，前端不再按协议分支） ----------------
  function features() {
    return (state && state.features) || {};
  }

  function featureObj(name) {
    var f = features();
    return (f && f[name]) || null;
  }

  function featureOn(name) {
    return features()[name] === true;
  }

  function spatialFeature() { return featureObj('spatial') || {}; }
  function qualityFeature() { return featureObj('audioQuality') || {}; }
  function equalizerFeature() { return featureObj('equalizer') || {}; }
  function batteryFeature() { return featureObj('battery') || {}; }
  function dualFeature() { return featureObj('dualDevice') || {}; }

  function modelLabel() {
    if (state && state.model) return state.model;
    if (state && state.deviceName) return state.deviceName;
    return '耳机';
  }

  function presetName(p) {
    if (p >= 0 && p < PRESETS.length) return PRESETS[p];
    if (p === 12) return CUSTOM_NAME;
    return '—';
  }

  function masterPresetName(id) {
    if (!state || !state.eqPresets) return id >= 0 ? ('音效 ' + id) : '—';
    for (var i = 0; i < state.eqPresets.length; i++) {
      if (Number(state.eqPresets[i].id) === Number(id)) return state.eqPresets[i].name || ('音效 ' + id);
    }
    return id >= 0 ? ('音效 ' + id) : '—';
  }

  function currentPresetName() {
    if (!state) return '—';
    if (equalizerFeature().style === 'master') return masterPresetName(state.preset);
    return presetName(state.preset);
  }

  function ancLevelName(level) {
    if (level === 7) return '智能动态';
    if (level === 4) return '深度降噪';
    if (level === 5) return '中度降噪';
    if (level === 6) return '轻度降噪';
    return '';
  }

  function listenName(m) {
    var base = '—';
    if (m === 0) base = '关闭';
    else if (m === 1) base = '降噪';
    else if (m === 3) base = '通透';
    if (m === 1 && state && state.ancLevel >= 0) {
      var lv = ancLevelName(state.ancLevel);
      if (lv) base = lv;
    }
    return base;
  }

  function spatialModeName(mode) {
    if (mode === 0) return '关闭';
    if (mode === 1) return '固定空间音效';
    if (mode === 2) return '头部跟踪';
    return '—';
  }

  function qualityLabel() {
    return qualityFeature().label || '高清音频';
  }

  function connectionInfoText(s) {
    var parts = [];
    if (featureOn('gameMode')) {
      parts.push('游戏模式：' + (s.gameMode === 1 ? '开' : (s.gameMode === 0 ? '关' : '—')));
    }
    var q = qualityFeature();
    if (q.supported === true) {
      parts.push(qualityLabel() + '：' + (s.highQualityAudio === 1 ? '开' : (s.highQualityAudio === 0 ? '关' : '—')));
    }
    if (parts.length) return parts.join(' · ');
    if (s.connectionMode === 0) return '标准';
    if (s.connectionMode === 1) return '游戏模式';
    if (s.connectionMode === 2) return qualityLabel();
    return '—';
  }

  function formatBattery(v) {
    return (typeof v === 'number' && v >= 0) ? (v + '%') : '--%';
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
    } else if (screen === 'spatial') {
      renderSpatial();
    } else if (screen === 'dual') {
      renderDual();
    } else if (screen === 'gestures') {
      renderGestures();
    } else if (screen === 'settings') {
      // 日志不再随每条 TX/RX 触发整页重绘，进入设置页时主动拉一次最新快照
      var raw = bridge('getState');
      if (raw) {
        try { state = JSON.parse(raw); } catch (e) {}
      }
      renderSettings();
    } else if (screen === 'home') {
      renderHome();
    }
  }

  function ensureConnected() {
    if (state && state.connected) return true;
    toast('耳机未连接，请先连接耳机');
    if (current !== 'devices') navigate('devices');
    return false;
  }

  // ---------------- 主页渲染 ----------------
  function setSwitch(el, on, disabled) {
    if (!el) return;
    el.classList.toggle('on', !!on);
    el.classList.toggle('disabled', !!disabled);
    el.setAttribute('aria-checked', on ? 'true' : 'false');
  }

  function setPod(prefix, pct) {
    var text = $(prefix + '-text');
    var fill = $(prefix + '-fill');
    if (text) text.textContent = formatBattery(pct);
    if (fill) {
      fill.style.width = (pct >= 0 ? Math.max(4, Math.min(100, pct)) : 0) + '%';
      fill.style.opacity = pct >= 0 ? '1' : '0';
    }
  }

  function renderHome() {
    if (!state) return;
    var s = state;
    var chip = $('conn-chip');
    var chipText = $('conn-chip-text');
    chip.classList.remove('ok', 'warn');
    if (s.connected) {
      chip.classList.add('ok');
      chipText.textContent = '已连接 · ' + (s.deviceName || modelLabel());
    } else if (s.connecting) {
      chip.classList.add('warn');
      chipText.textContent = s.deviceName ? ('正在连接 · ' + s.deviceName) : '正在连接…';
    } else {
      chipText.textContent = s.userDisconnected ? '已手动断开 · 点击选择耳机重连' : '未连接 · 点击选择设备';
    }

    $('top-title').textContent = modelLabel();
    $('hero').classList.toggle('offline', !s.connected);
    var heroImg = $('hero-img');
    var heroSrc = s.heroImage || 'img/headphones.png';
    if (heroImg.getAttribute('src') !== heroSrc) heroImg.setAttribute('src', heroSrc);
    heroImg.alt = modelLabel();
    heroImg.classList.toggle('oppo', heroSrc.indexOf('enco') >= 0 || heroSrc.indexOf('realme') >= 0);

    var batteryComponents = batteryFeature().style === 'components';
    $('battery-single').hidden = batteryComponents;
    $('pod-battery').hidden = !batteryComponents;
    if (batteryComponents) {
      setPod('pod-left', typeof s.batteryLeft === 'number' ? s.batteryLeft : -1);
      setPod('pod-right', typeof s.batteryRight === 'number' ? s.batteryRight : -1);
      setPod('pod-case', typeof s.batteryCase === 'number' ? s.batteryCase : -1);
    } else {
      var pct = typeof s.battery === 'number' ? s.battery : -1;
      $('battery-text').textContent = pct >= 0 ? (pct + '%') : '--%';
      var fill = $('battery-fill');
      fill.style.width = (pct >= 0 ? Math.max(4, Math.min(100, pct)) : 0) + '%';
      fill.style.opacity = pct >= 0 ? '1' : '0';
    }

    var segItems = document.querySelectorAll('#segment .seg-item');
    for (var i = 0; i < segItems.length; i++) {
      var mode = Number(segItems[i].getAttribute('data-mode'));
      segItems[i].classList.toggle('active', !!s.connected && s.listenMode === mode);
    }
    $('segment').classList.toggle('dim', !s.connected);

    var levels = $('anc-levels');
    var showLevels = featureObj('anc') && featureObj('anc').levels === true;
    levels.hidden = !showLevels;
    if (showLevels) {
      var chips = levels.querySelectorAll('.chip');
      for (var k = 0; k < chips.length; k++) {
        var lv = Number(chips[k].getAttribute('data-anc-level'));
        chips[k].classList.toggle('active', !!s.connected && s.listenMode === 1 && s.ancLevel === lv);
        chips[k].classList.toggle('dim', !s.connected);
      }
    }

    var sp = spatialFeature();
    var spSupported = sp.supported === true;
    var spModes = spSupported && sp.modes === true;
    var q = qualityFeature();
    var qSupported = q.supported === true;
    var conflict = spSupported && qSupported && q.conflictsWithSpatial === true;

    $('row-spatial').hidden = !spSupported;
    if (spSupported) {
      $('row-spatial').classList.toggle('mode-link', spModes);
      $('spatial-value').hidden = !spModes;
      $('spatial-chev').hidden = !spModes;
      $('sw-spatial').hidden = spModes;
      if (spModes) {
        $('spatial-value').textContent = spatialModeName(s.spatialMode);
      } else {
        setSwitch($('sw-spatial'), s.spatial === 1, !s.connected || (conflict && s.highQualityAudio === 1));
      }
    }

    $('row-quality').hidden = !qSupported;
    if (qSupported) {
      $('quality-label').textContent = qualityLabel();
      setSwitch($('sw-quality'), s.highQualityAudio === 1, !s.connected || (conflict && s.spatial === 1));
    }

    var gameSupported = featureOn('gameMode');
    $('row-game').hidden = !gameSupported;
    if (gameSupported) {
      setSwitch($('sw-game'), s.gameMode === 1, !s.connected);
    }

    var hint = $('mode-hint');
    if (conflict) {
      hint.hidden = false;
      hint.textContent = '空间音效与 ' + qualityLabel() + ' 不可同时开启';
    } else {
      hint.hidden = true;
    }

    var personalNoise = featureOn('personalNoise');
    var wearDetection = featureOn('wearDetection');
    var findEarbuds = featureOn('findEarbuds');
    var gestures = featureOn('gestures');
    $('row-personal-noise').hidden = !personalNoise;
    if (personalNoise) {
      setSwitch($('sw-personal-noise'), s.personalNoise === 1, !s.connected);
    }
    $('row-wear').hidden = !wearDetection;
    if (wearDetection) {
      setSwitch($('sw-wear'), s.wearDetection === 1, !s.connected);
    }
    $('row-find').hidden = !findEarbuds;
    if (findEarbuds) {
      $('find-value').textContent = s.finding ? '响铃中 · 点击停止' : '播放提示音';
    }
    $('go-gestures').hidden = !gestures;
    $('more-card').hidden = !(personalNoise || wearDetection || findEarbuds || gestures);
    $('personal-noise-hint').hidden = !personalNoise;

    $('sound-label').textContent = equalizerFeature().label || '风格音效';
    $('preset-name').textContent = currentPresetName();
    $('go-sound').hidden = !(equalizerFeature().presets === true);
    $('go-dual').hidden = dualFeature().supported !== true;
    $('row-guide-card').hidden = !featureOn('guide');

    var homeNote = $('home-build-note');
    if (homeNote) homeNote.textContent = '本地直连，无需联网 · v' + (bridge('getVersion') || '1.6.0');
  }

  // ---------------- 设备页 ----------------
  function devRow(d, connected, connecting) {
    var bonded = d.bonded !== undefined ? d.bonded : true;
    var sub = escHtml(d.address || '');
    if (connected) sub += ' · 当前设备';
    else if (connecting) sub += ' · 正在连接…';
    else if (d.active) sub += ' · 已连接手机';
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

    var fallbackName = s.model || '耳机';
    var connEl = $('connecting-card');
    if (s.connecting) {
      $('connecting-name').textContent = s.deviceName || fallbackName;
      $('connecting-sub').textContent = s.stage || '正在建立蓝牙连接，请稍候…';
      connEl.hidden = false;
    } else {
      connEl.hidden = true;
    }

    var connCard = $('connected-card');
    if (s.connected) {
      connCard.hidden = false;
      $('cur-dev-name').textContent = s.deviceName || fallbackName;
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

  // ---------------- 音效 ----------------
  function soundBuildKey() {
    var eq = equalizerFeature();
    if (eq.style === 'master') {
      var arr = (state && state.eqPresets) || [];
      return 'master:' + arr.map(function (p) { return p.id + ':' + p.name; }).join('|');
    }
    return 'grid:' + (eq.custom === true ? '1' : '0');
  }

  function buildSoundGrid() {
    var eq = equalizerFeature();
    var html = '';
    if (eq.style === 'master') {
      var presets = (state && state.eqPresets) || [];
      for (var i = 0; i < presets.length; i++) {
        html += '<button class="sound-tile" data-preset="' + escHtml(presets[i].id) + '">' + WAVE_SVG +
          '<span class="sound-tile-name">' + escHtml(presets[i].name || ('音效 ' + presets[i].id)) + '</span></button>';
      }
      if (!presets.length) {
        html = '<div class="empty" style="grid-column:1/-1">' + (state && state.connected ? '正在读取音效列表…' : '连接耳机后可查看内置音效') + '</div>';
      }
    } else {
      for (var j = 0; j < PRESETS.length; j++) {
        html += '<button class="sound-tile" data-preset="' + j + '">' + WAVE_SVG +
          '<span class="sound-tile-name">' + PRESETS[j] + '</span></button>';
      }
      if (eq.custom === true) {
        html += '<button class="sound-tile sound-tile-custom" data-custom="1" data-preset="12">' + WAVE_SVG +
          '<span class="sound-tile-name">' + CUSTOM_NAME + '</span><span class="chev">' + CHEV_SVG + '</span></button>';
      }
    }
    $('sound-grid').innerHTML = html;
    soundBuiltKey = soundBuildKey();
  }

  function renderSound() {
    if (!state) return;
    var eq = equalizerFeature();
    var key = soundBuildKey();
    if (key !== soundBuiltKey) buildSoundGrid();
    var tiles = document.querySelectorAll('#sound-grid .sound-tile');
    for (var i = 0; i < tiles.length; i++) {
      var p = tiles[i].getAttribute('data-preset');
      var active = p !== null && Number(p) === state.preset;
      tiles[i].classList.toggle('active', active);
    }
    $('sound-title').textContent = eq.label || '风格音效';
    $('sound-note').textContent = eq.style === 'master'
      ? '音效预设由耳机内置，切换后会自动回读确认。'
      : '「自定义音效」可调节 10 段均衡器（±3 dB）。';
    $('sound-sub').textContent = state.connected
      ? ('当前音效：' + currentPresetName())
      : '耳机未连接，无法切换音效';
  }

  // ---------------- 空间音效模式 ----------------
  function renderSpatial() {
    if (!state) return;
    var rows = document.querySelectorAll('#screen-spatial .option-row');
    for (var i = 0; i < rows.length; i++) {
      var mode = Number(rows[i].getAttribute('data-spatial-mode'));
      rows[i].classList.toggle('active', state.spatialMode === mode);
      rows[i].classList.toggle('dim', !state.connected);
    }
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
    var df = dualFeature();
    var dualSupported = df.supported === true;
    var peersEnabled = df.peers === true;
    $('dual-switch-card').hidden = !dualSupported;
    $('dual-status').hidden = !dualSupported;
    if (dualSupported) {
      setSwitch($('sw-dual'), state.dual === 1, !state.connected);
      var txt;
      if (state.dual === 1) txt = '已开启';
      else if (state.dual === 0) txt = '已关闭';
      else txt = state.connected ? (state.ready ? '设备未报告该状态' : '读取中…') : '未连接';
      $('dual-status').textContent = '当前状态：' + txt;
    }
    if (!dualSupported) {
      $('dual-desc').textContent = '当前耳机未报告双设备连接开关。';
      $('peers-wrap').hidden = true;
      return;
    }
    $('dual-desc').textContent = peersEnabled
      ? '开启后，耳机可同时保持与两台设备的蓝牙连接，并在两台设备之间切换音频。下方显示耳机当前报告的已连接设备。'
      : '开启后，耳机可同时保持与两台设备（例如手机 + 电脑）的蓝牙连接，并在两台设备之间切换音频。切换时耳机可能会短暂断开并重新连接。';
    if (!peersEnabled) {
      $('peers-wrap').hidden = true;
      return;
    }
    var peers = state.peers || [];
    var wrap = $('peers-wrap');
    var list = $('peers-list');
    if (!state.connected && !peers.length) {
      wrap.hidden = true;
      return;
    }
    wrap.hidden = false;
    if (!peers.length) {
      setHtmlIfChanged(list, '<div class="empty">' + (state.connected ? '暂未读取到设备列表' : '耳机未连接') + '</div>');
      return;
    }
    setHtmlIfChanged(list, peers.map(function (p) {
      var sub = p.connected ? (p.audioActive ? '已连接 · 音频活动中' : '已连接') : '未连接';
      var self = p.thisDevice ? '<span class="peer-self">本机</span>' : '';
      return '<div class="dev-row peer-row"><div class="dev-row-main">' +
        '<div class="dev-row-name">' + escHtml(p.name || '未命名设备') + self + '</div>' +
        '<div class="dev-row-addr">' + escHtml(sub) + '</div></div>' +
        (p.connected ? '<span class="pill ok">已连接</span>' : '') + '</div>';
    }).join(''));
  }

  // ---------------- 耳机操控 ----------------
  function findGesture(deviceType, button, action) {
    var list = (state && state.gestures) || [];
    for (var i = 0; i < list.length; i++) {
      var g = list[i];
      if (Number(g.deviceType) === deviceType && Number(g.button) === button && Number(g.action) === action) return g;
    }
    return null;
  }

  function renderGestures() {
    if (!state) return;
    var wrap = $('gestures-wrap');
    if (!state.connected) {
      setHtmlIfChanged(wrap, '<div class="card list-card"><div class="empty">耳机未连接，连接后可读取耳机操控设置</div></div>');
      return;
    }
    var list = state.gestures || [];
    if (!list.length) {
      setHtmlIfChanged(wrap, '<div class="card list-card"><div class="empty">' +
        (state.ready ? '尚未读取到耳机操控设置，点击下方按钮重试' : '正在读取耳机操控设置…') + '</div></div>');
      return;
    }
    var order = [];
    var groups = {};
    for (var i = 0; i < list.length; i++) {
      var g = list[i];
      var side = g.sideLabel || ('设备 ' + g.deviceType);
      if (!groups[side]) { groups[side] = []; order.push(side); }
      groups[side].push(g);
    }
    var html = '';
    for (var k = 0; k < order.length; k++) {
      var sideName = order[k];
      html += '<div class="section-label">' + escHtml(sideName) + '</div><div class="card">';
      var items = groups[sideName];
      for (var j = 0; j < items.length; j++) {
        var it = items[j];
        html += '<button class="row row-link gesture-row" data-g-device="' + escHtml(it.deviceType) +
          '" data-g-button="' + escHtml(it.button) + '" data-g-action="' + escHtml(it.action) + '">' +
          '<span class="row-label">' + escHtml(it.actionLabel || '手势') + '</span>' +
          '<span class="row-value">' + escHtml(it.fnLabel || '—') + '</span>' +
          '<span class="chev">' + CHEV_SVG + '</span></button>';
      }
      html += '</div>';
    }
    setHtmlIfChanged(wrap, html);
  }

  function openGestureSheet(g) {
    gestureSheetTarget = {
      deviceType: Number(g.deviceType),
      button: Number(g.button),
      action: Number(g.action)
    };
    $('gesture-sheet-title').textContent = (g.sideLabel ? g.sideLabel + ' · ' : '') + (g.actionLabel || '选择功能');
    var choices = g.choices || [];
    var html = '';
    for (var i = 0; i < choices.length; i++) {
      var c = choices[i];
      html += '<button class="sheet-option' + (Number(c.fn) === Number(g.fn) ? ' active' : '') +
        '" data-fn="' + escHtml(c.fn) + '"><span>' + escHtml(c.label) + '</span><span class="sheet-check">✓</span></button>';
    }
    $('gesture-sheet-options').innerHTML = html;
    $('gesture-sheet').hidden = false;
  }

  function closeGestureSheet() {
    gestureSheetTarget = null;
    $('gesture-sheet').hidden = true;
  }

  // ---------------- 连接信息 ----------------
  function podBatteryText(s) {
    var l = s.batteryLeft >= 0 ? (s.batteryLeft + '%') : '--';
    var r = s.batteryRight >= 0 ? (s.batteryRight + '%') : '--';
    var c = s.batteryCase >= 0 ? (s.batteryCase + '%') : '--';
    return '左 ' + l + ' · 右 ' + r + ' · 盒 ' + c;
  }

  function renderSettings() {
    if (!state) return;
    var s = state;
    $('info-name').textContent = s.deviceName || '—';
    $('info-model').textContent = s.model || '—';
    $('info-addr').textContent = s.deviceAddress || '—';
    $('info-conn').textContent = s.connected ? '已连接' : (s.connecting ? '正在连接…' : '未连接');
    $('info-fw').textContent = s.firmware || '—';
    $('info-battery').textContent = !s.connected ? '—'
      : (batteryFeature().style === 'components' ? podBatteryText(s) : (s.battery >= 0 ? (s.battery + '%') : '—'));
    $('info-listen').textContent = listenName(s.listenMode);
    $('info-connmode').textContent = s.connected ? connectionInfoText(s) : '—';
    $('info-preset').textContent = currentPresetName();

    var bn = $('build-note');
    if (bn) {
      var ver = bridge('getVersion') || '1.6.0';
      bn.textContent = '耳机控制 v' + ver + ' · 本地直连，无需联网';
    }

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
    else if (current === 'spatial') renderSpatial();
    else if (current === 'custom') renderCustom();
    else if (current === 'dual') renderDual();
    else if (current === 'gestures') renderGestures();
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
          // 已处于降噪子档时再点「降噪」应能回到普通降噪主模式
          if (state.listenMode === mode && !(mode === 1 && state.ancLevel >= 0)) return;
          bridge('setListenMode', mode);
        });
      })(segItems[j]);
    }

    var ancChips = document.querySelectorAll('#anc-levels .chip');
    for (var c = 0; c < ancChips.length; c++) {
      (function (btn) {
        btn.addEventListener('click', function () {
          if (!ensureConnected()) return;
          var level = Number(btn.getAttribute('data-anc-level'));
          bridge('setAncLevel', level);
        });
      })(ancChips[c]);
    }

    $('row-spatial').addEventListener('click', function () {
      var sp = spatialFeature();
      if (sp.supported === true && sp.modes === true) {
        if (!ensureConnected()) return;
        navigate('spatial');
      }
    });

    $('sw-spatial').addEventListener('click', function (ev) {
      if (ev && ev.stopPropagation) ev.stopPropagation();
      if (spatialFeature().modes === true) return;
      if (!ensureConnected()) return;
      bridge('setSpatial', state.spatial !== 1);
    });

    $('sw-quality').addEventListener('click', function () {
      if (!ensureConnected()) return;
      bridge('setHighQualityAudio', state.highQualityAudio !== 1);
    });

    $('sw-game').addEventListener('click', function () {
      if (!ensureConnected()) return;
      bridge('setGameMode', state.gameMode !== 1);
    });

    var spatialRows = document.querySelectorAll('#screen-spatial .option-row');
    for (var spIdx = 0; spIdx < spatialRows.length; spIdx++) {
      (function (btn) {
        btn.addEventListener('click', function () {
          if (!ensureConnected()) return;
          var mode = Number(btn.getAttribute('data-spatial-mode'));
          bridge('setSpatialMode', mode);
        });
      })(spatialRows[spIdx]);
    }

    $('sw-personal-noise').addEventListener('click', function () {
      if (!ensureConnected()) return;
      bridge('setPersonalNoise', state.personalNoise !== 1);
    });

    $('sw-wear').addEventListener('click', function () {
      if (!ensureConnected()) return;
      bridge('setWearDetection', state.wearDetection !== 1);
    });

    $('row-find').addEventListener('click', function () {
      if (!ensureConnected()) return;
      bridge('setFindEarbuds', !state.finding);
    });

    $('go-gestures').addEventListener('click', function () { navigate('gestures'); });
    $('go-sound').addEventListener('click', function () { navigate('sound'); });
    $('go-dual').addEventListener('click', function () { navigate('dual'); });
    $('go-guide').addEventListener('click', function () { navigate('guide'); });

    $('btn-gestures-refresh').addEventListener('click', function () {
      bridge('refresh');
      toast('已重新读取状态');
    });

    $('gestures-wrap').addEventListener('click', function (ev) {
      var row = ev.target.closest ? ev.target.closest('.gesture-row') : null;
      if (!row) return;
      if (!ensureConnected()) return;
      var g = findGesture(Number(row.getAttribute('data-g-device')),
        Number(row.getAttribute('data-g-button')), Number(row.getAttribute('data-g-action')));
      if (g) openGestureSheet(g);
    });

    $('gesture-sheet-options').addEventListener('click', function (ev) {
      var opt = ev.target.closest ? ev.target.closest('.sheet-option') : null;
      if (!opt || !gestureSheetTarget) return;
      var target = gestureSheetTarget;
      var fn = Number(opt.getAttribute('data-fn'));
      closeGestureSheet();
      bridge('setGesture', target.deviceType, target.button, target.action, fn);
    });

    $('gesture-sheet-cancel').addEventListener('click', closeGestureSheet);
    $('gesture-sheet').addEventListener('click', function (ev) {
      if (ev.target === $('gesture-sheet')) closeGestureSheet();
    });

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

    // 音效
    $('sound-grid').addEventListener('click', function (ev) {
      var t = ev.target.closest ? ev.target.closest('.sound-tile') : null;
      if (!t) return;
      if (t.getAttribute('data-custom')) { navigate('custom'); return; }
      var p = t.getAttribute('data-preset');
      if (p === null) return;
      if (!ensureConnected()) return;
      bridge('setPreset', Number(p));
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
    if (pendingEq && (s.indexOf('设置自定义音效失败') >= 0 || s.indexOf('切换自定义音效失败') >= 0
        || s.indexOf('耳机连接已断开') >= 0)) {
      if (pendingEqTimer) { clearTimeout(pendingEqTimer); pendingEqTimer = null; }
      pendingEq = null;
      renderCustom();
    }
    toast(s);
  };

  window.__handleBack = function () {
    if (!$('gesture-sheet').hidden) {
      closeGestureSheet();
      return true;
    }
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
      if (bn) bn.textContent = '耳机控制 v' + ver + ' · 本地直连，无需联网';
      var hn = document.getElementById('home-build-note');
      if (hn) hn.textContent = '本地直连，无需联网 · v' + ver;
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
    // 停留设置页时每秒只刷新日志文本，避免每条 TX/RX 都触发整页重绘
    setInterval(function () {
      if (current !== 'settings' || !state) return;
      var raw = bridge('getState');
      if (!raw) return;
      try {
        var latest = JSON.parse(raw);
        var txt = (latest.logs || []).join('\n');
        if (txt !== lastLogText) {
          lastLogText = txt;
          var pre = $('log-pre');
          if (pre) {
            pre.textContent = txt || '（暂无日志）';
            pre.scrollTop = pre.scrollHeight;
          }
        }
      } catch (e) {}
    }, 1000);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
