/* Kamera-Ansicht: Übersicht (bis 8 Kameras) und Einzelansicht mit Zeitstrahl.
 * Quellen: Home Assistant (Kameras, Live-Bild, Reolink-Aufnahmen) und UniFi Protect direkt (Daueraufnahme, Ereignisse). */
(function () {
  'use strict';
  const A = window.Android || { getConfig: () => '{}', saveConfig: () => {}, camPort: () => 8766, protectReady: () => false, close: () => {} };
  const P = 'http://127.0.0.1:' + A.camPort();
  let cfg = {};
  try { cfg = JSON.parse(A.getConfig()); } catch (e) {}
  const qs = new URLSearchParams(location.search);
  const $ = (id) => document.getElementById(id);
  const el = (tag, cls, html) => { const e = document.createElement(tag); if (cls) e.className = cls; if (html !== undefined) e.innerHTML = html; return e; };
  const esc = (s) => String(s == null ? '' : s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

  const TYPES = {
    person: ['Person', '#8b6cff'], vehicle: ['Fahrzeug', '#00b8d9'], animal: ['Tier', '#f472b6'], package: ['Paket', '#2ecc71'],
    ring: ['Klingeln', '#ffb020'], face: ['Gesicht', '#c084fc'], audio: ['Geräusch', '#94a3b8'], motion: ['Bewegung', '#4a90e2']
  };
  const ZOOMS = [['24 Std', 864e5], ['6 Std', 216e5], ['1 Std', 36e5], ['10 Min', 6e5]];
  const CHUNK = 60000;
  const DAY = 864e5;

  const S = {
    cams: [], events: [], view: 'ov', layout: cfg.camLayout === 'grid' ? 'grid' : 'list',
    protectOk: false, reolinkRoot: null,
    ov: { zone: 'grid', i: 0 },
    one: { row: 'line', chip: 0, thumb: -1, side: 0 },
    cam: null, src: 'unifi', day: 0, zoom: 0, cursor: 0, live: true, ch: 1, chunk: null,
    scrubbing: false, dayEvents: [], reolinkFiles: {}
  };

  // ------------------------------------------------------------------ Hilfen
  // Bildschirmgröße in CSS-Pixeln (WebView meldet innerWidth je nach Gerät in echten Pixeln – daher clientWidth)
  function vw() { return document.documentElement.clientWidth || window.innerWidth; }
  function vh() { return document.documentElement.clientHeight || window.innerHeight; }
  /** Echte Bildschirmauflösung: 4K-Fernseher bekommen mehr Kameras und schärfere Bilder. */
  const PHYS_W = Math.round((window.screen.width || vw()) * (window.devicePixelRatio || 1));
  const IS_4K = PHYS_W >= 3000;
  const MAX_CAMS = IS_4K ? 16 : 8;
  const IMG_K = IS_4K ? 2 : 1;
  function fit() {
    const s = Math.min(vw() / 1920, vh() / 1080);
    const st = $('stage');
    st.style.transform = 'scale(' + s + ')';
    st.style.left = Math.round((vw() - 1920 * s) / 2) + 'px';
    st.style.top = Math.round((vh() - 1080 * s) / 2) + 'px';
  }
  window.addEventListener('resize', fit);
  const startOfDay = (t) => { const d = new Date(t); d.setHours(0, 0, 0, 0); return d.getTime(); };
  const pad = (n) => String(n).padStart(2, '0');
  const hm = (t) => { const d = new Date(t); return pad(d.getHours()) + ':' + pad(d.getMinutes()); };
  const hms = (t) => { const d = new Date(t); return hm(t) + ':' + pad(d.getSeconds()); };
  const WD = ['So', 'Mo', 'Di', 'Mi', 'Do', 'Fr', 'Sa'];
  const MO = ['Jan', 'Feb', 'März', 'Apr', 'Mai', 'Juni', 'Juli', 'Aug', 'Sep', 'Okt', 'Nov', 'Dez'];
  function dayLabel(t) {
    const today = startOfDay(Date.now());
    if (t === today) return 'Heute';
    if (t === today - DAY) return 'Gestern';
    const d = new Date(t);
    return WD[d.getDay()] + '., ' + d.getDate() + '. ' + MO[d.getMonth()];
  }
  function ago(t) {
    const m = Math.round((Date.now() - t) / 60000);
    if (m < 1) return 'gerade eben';
    if (m < 60) return 'vor ' + m + ' Min.';
    const h = Math.round(m / 60);
    return h < 24 ? 'vor ' + h + ' Std.' : dayLabel(startOfDay(t)) + ' ' + hm(t);
  }
  const getJSON = (u) => fetch(u).then((r) => (r.ok ? r.json() : null)).catch(() => null);
  function tick() {
    const d = new Date();
    const s = WD[d.getDay()] + '., ' + d.getDate() + '. ' + MO[d.getMonth()] + ' · ' + hm(d.getTime());
    $('clock1').textContent = s; $('clock2').textContent = hm(d.getTime());
  }

  // ------------------------------------------------------------------ Kameras einsammeln
  const norm = (m) => String(m || '').toLowerCase().replace(/[^0-9a-f]/g, '');
  const devMac = (d) => { const c = (d && d.connections || []).find((x) => x[0] === 'mac'); return c ? norm(c[1]) : ''; };
  const devHost = (d) => { try { return d && d.configuration_url ? new URL(d.configuration_url).hostname : ''; } catch (e) { return ''; } };
  function entScore(e) {
    const id = e.entity_id; let s = 0;
    if (/schnappsch|snapshot/.test(id)) s += 20;
    if (/package|paket/.test(id)) s += 20;
    if (/insecure|unsicher/.test(id)) s += 5;
    if (/tele/.test(id)) s += 6;
    if (e.platform === 'reolink' && /klar|clear|main/.test(id)) s += 2;
    if (e.platform === 'unifiprotect' && /low|medium|niedrig|mittel/.test(id)) s += 2;
    return s;
  }

  async function loadCams() {
    const [devs, ents, states] = await Promise.all([
      HA.cmd({ type: 'config/device_registry/list' }).catch(() => []),
      HA.cmd({ type: 'config/entity_registry/list' }).catch(() => []),
      HA.listStates().catch(() => [])
    ]);
    const st = {}; states.forEach((s) => { st[s.entity_id] = s; HA.states[s.entity_id] = s; });
    const devById = {}; devs.forEach((d) => { devById[d.id] = d; });
    const byDev = {};
    ents.filter((e) => e.entity_id.startsWith('camera.') && (e.platform === 'unifiprotect' || e.platform === 'reolink') && !e.disabled_by && st[e.entity_id])
      .forEach((e) => { (byDev[e.device_id] = byDev[e.device_id] || []).push(e); });
    const haCams = Object.keys(byDev).map((did) => {
      const list = byDev[did].sort((a, b) => entScore(a) - entScore(b));
      const d = devById[did] || {};
      return { platform: list[0].platform, entity: list[0].entity_id, dev: d, mac: devMac(d), host: devHost(d),
        name: d.name_by_user || d.name || (st[list[0].entity_id].attributes || {}).friendly_name || list[0].entity_id };
    });

    S.protectOk = false;
    let pc = null;
    if (A.protectReady()) {
      pc = await getJSON(P + '/p/cameras');
      S.protectOk = Array.isArray(pc);
      if (!S.protectOk) { const s = await getJSON(P + '/p/status'); S.protectErr = (s && s.error) || 'nicht erreichbar'; }
    }

    const cams = [];
    (pc || []).forEach((p) => cams.push({ key: 'p_' + p.id, name: p.name, protectId: p.id, mac: norm(p.mac), host: p.host || '',
      smart: p.smart || [], thirdParty: !!p.thirdParty, connected: p.connected !== false, upEntity: null, reolink: null }));
    haCams.filter((c) => c.platform === 'unifiprotect').forEach((c) => {
      const m = cams.find((x) => x.mac && x.mac === c.mac);
      if (m) m.upEntity = c.entity;
      else cams.push({ key: 'u_' + c.entity, name: c.name, protectId: null, mac: c.mac, host: '', smart: [], upEntity: c.entity, reolink: null, connected: true });
    });
    haCams.filter((c) => c.platform === 'reolink').forEach((c) => {
      const r = { entity: c.entity, name: c.dev.name || c.name, base: null };
      // Doppelt eingebunden? Gleiche MAC-Adresse oder gleiche IP wie eine Protect-Kamera.
      const m = cams.find((x) => (x.mac && x.mac === c.mac) || (x.host && c.host && x.host === c.host));
      if (m) { m.reolink = r; m.dup = true; }
      else cams.push({ key: 'r_' + c.entity, name: c.name, protectId: null, mac: c.mac, host: c.host, smart: [], upEntity: null, reolink: r, connected: true });
    });
    S.cams = cams.slice(0, MAX_CAMS);

    // Reolink-Aufnahmen: Einstieg je Kamera im Medienbrowser suchen
    if (S.cams.some((c) => c.reolink)) {
      try {
        const root = await HA.cmd({ type: 'media_source/browse_media', media_content_id: 'media-source://reolink' });
        const kids = (root && root.children) || [];
        S.cams.filter((c) => c.reolink).forEach((c) => {
          const k = kids.find((x) => x.title === c.reolink.name) || kids.find((x) => x.title && c.reolink.name && (x.title.includes(c.reolink.name) || c.reolink.name.includes(x.title))) || (kids.length === 1 ? kids[0] : null);
          const id = k && String(k.media_content_id).split('/').pop();
          const parts = id ? id.split('|') : [];
          if (parts[0] === 'CAM') c.reolink.base = { entry: parts[1], ch: parts[2], stream: 'sub' };
        });
      } catch (e) { /* Reolink ohne Aufnahmen */ }
    }
  }

  // ------------------------------------------------------------------ Ereignisse
  function protectType(e) {
    if (e.type === 'ring') return 'ring';
    const s = e.smart || [];
    for (const k of ['person', 'vehicle', 'animal', 'package', 'face']) if (s.includes(k)) return k;
    if (e.type === 'smartAudioDetect') return 'audio';
    return 'motion';
  }
  function reolinkType(title) {
    const t = String(title || '').toLowerCase();
    if (/doorbell|visitor|ring/.test(t)) return 'ring';
    if (/person|people|face/.test(t)) return 'person';
    if (/vehicle|car/.test(t)) return 'vehicle';
    if (/animal|pet|dog|cat/.test(t)) return 'animal';
    if (/package/.test(t)) return 'package';
    return 'motion';
  }
  const idTime = (s) => new Date(+s.slice(0, 4), +s.slice(4, 6) - 1, +s.slice(6, 8), +s.slice(8, 10), +s.slice(10, 12), +s.slice(12, 14)).getTime();

  async function reolinkFiles(cam, day) {
    const b = cam.reolink && cam.reolink.base;
    if (!b) return [];
    const key = cam.key + '|' + day;
    const cached = S.reolinkFiles[key];
    if (cached && (day < startOfDay(Date.now()) || Date.now() - cached.at < 60000)) return cached.files;
    const d = new Date(day);
    let res = null;
    for (const stream of [b.stream, 'main']) {
      try {
        res = await HA.cmd({ type: 'media_source/browse_media', media_content_id: 'media-source://reolink/DAY|' + b.entry + '|' + b.ch + '|' + stream + '|' + d.getFullYear() + '|' + (d.getMonth() + 1) + '|' + d.getDate() });
        b.stream = stream; break;
      } catch (e) { res = null; }
    }
    const files = [];
    ((res && res.children) || []).forEach((c) => {
      const id = String(c.media_content_id).split('/').pop();
      const p = id.split('|');
      if (p[0] !== 'FILE' || p.length < 7) return;
      const start = idTime(p[5]); const end = idTime(p[6]);
      files.push({ id: c.media_content_id, start, end: Math.max(end, start + 1000), type: reolinkType(c.title), thumb: c.thumbnail || '' });
    });
    files.sort((x, y) => x.start - y.start);
    S.reolinkFiles[key] = { at: Date.now(), files };
    return files;
  }

  /** Ereignisse beider Quellen für einen Zeitraum einsammeln und zusammenführen. */
  async function loadEvents(from, to, onlyCam) {
    const out = [];
    const cams = onlyCam ? [onlyCam] : S.cams;
    if (S.protectOk && cams.some((c) => c.protectId)) {
      const ev = await getJSON(P + '/p/events?start=' + Math.floor(from) + '&end=' + Math.floor(to));
      (ev || []).forEach((e) => {
        const cam = cams.find((c) => c.protectId === e.camera);
        if (!cam) return;
        out.push({ cam, src: 'unifi', type: protectType(e), start: e.start, end: e.end || e.start, thumb: P + '/p/thumb?w=360&id=' + encodeURIComponent(e.id) });
      });
    }
    for (const cam of cams.filter((c) => c.reolink && c.reolink.base)) {
      for (let day = startOfDay(from); day < to; day += DAY) {
        const files = await reolinkFiles(cam, day);
        files.filter((f) => f.end >= from && f.start <= to).forEach((f) => out.push({ cam, src: 'reolink', type: f.type, start: f.start, end: f.end,
          thumb: f.thumb ? P + '/h/img?path=' + encodeURIComponent(f.thumb) : (cam.protectId && S.protectOk ? P + '/p/snap?w=360&cam=' + cam.protectId + '&ts=' + (f.start + 2000) : ''), file: f }));
      }
    }
    out.sort((a, b) => b.start - a.start);
    const res = [];
    for (const e of out) {
      if (e.file && res.some((x) => x.file && x.file.id === e.file.id)) continue;
      // Gleiches Geschehen von beiden Quellen (doppelt eingebundene Kamera): zusammenlegen, genauere Art behalten.
      const d = res.find((x) => x.cam === e.cam && x.src !== e.src && Math.abs(x.start - e.start) < 20000);
      if (d) {
        if (d.type === 'motion' && e.type !== 'motion') d.type = e.type;
        if (!d.file && e.file) d.file = e.file;
        if (!d.thumb || (d.src === 'reolink' && e.src === 'unifi')) d.thumb = e.thumb || d.thumb;
        d.both = true;
        continue;
      }
      res.push(e);
    }
    return res;
  }

  // ------------------------------------------------------------------ Übersicht
  let snapTimer = null;
  function tileUrl(cam, w) {
    if (cam.protectId && S.protectOk) return P + '/p/snap?w=' + w + '&ts=0&cam=' + cam.protectId + '&_=' + Date.now();
    const ent = cam.upEntity || (cam.reolink && cam.reolink.entity);
    const s = ent && HA.get(ent);
    if (!s || !s.attributes || !s.attributes.access_token) return '';
    return HA.url + '/api/camera_proxy/' + ent + '?width=' + w + '&token=' + s.attributes.access_token + '&_=' + Date.now();
  }
  function swapImg(img, url) {
    if (!url) return;
    const n = new Image();
    n.onload = () => { img.src = url; };
    n.src = url;
  }
  function gridRect() {
    return S.layout === 'list' ? { x: 0, y: 0, w: 1246, h: 900 } : { x: 0, y: 0, w: 1808, h: 900 };
  }
  /** Spalten/Zeilen so wählen, dass die Bilder (16:9) möglichst groß werden. */
  function gridDims(n) {
    const R = gridRect(); let best = [1, 1]; let bw = 0;
    for (let c = 1; c <= Math.max(1, n); c++) {
      const r = Math.ceil(n / c);
      const w = Math.min((R.w - 20 * (c - 1)) / c, ((R.h - 20 * (r - 1)) / r) * 16 / 9);
      if (w > bw + 1) { bw = w; best = [c, r]; }
    }
    return best;
  }

  function renderOverview() {
    const g = $('grid'); g.innerHTML = '';
    const n = S.cams.length;
    $('evPanel').hidden = S.layout !== 'list';
    $('layoutBtn').textContent = 'Ansicht: ' + (S.layout === 'list' ? 'Liste' : 'Raster');
    if (!n) {
      g.appendChild(el('div', 'empty', HA.connected ? 'Keine Kameras gefunden. Eingebunden werden Kameras aus UniFi Protect und Reolink.' : 'Verbinde mit Home Assistant …'));
      return;
    }
    const [cols, rows] = gridDims(n);
    const R = gridRect(); const gap = 20;
    const w = Math.floor((R.w - gap * (cols - 1)) / cols); const h = Math.floor((R.h - gap * (rows - 1)) / rows);
    S.cams.forEach((cam, i) => {
      const t = el('div', 'tile');
      t.style.left = (i % cols) * (w + gap) + 'px'; t.style.top = Math.floor(i / cols) * (h + gap) + 'px';
      t.style.width = w + 'px'; t.style.height = h + 'px';
      const img = el('img'); t.appendChild(img);
      const srcs = [cam.protectId || cam.upEntity ? 'UniFi Protect' : '', cam.reolink ? 'Reolink' : ''].filter(Boolean).join(' + ');
      t.appendChild(el('div', 'tl', '<span class="pill">● LIVE</span><span class="pill src">' + srcs + '</span>'));
      const last = S.events.find((e) => e.cam === cam);
      t.appendChild(el('div', 'cap', '<b>' + esc(cam.name) + '</b><span>' + (last ? esc(TYPES[last.type][0]) + ' · ' + ago(last.start) : '') + '</span>'));
      t.dataset.i = i;
      cam._img = img;
      swapImg(img, tileUrl(cam, Math.min(1920, (w > 900 ? 960 : 640) * IMG_K)));
      g.appendChild(t);
    });
    renderEvList();
    ovFocus();
  }

  function renderEvList() {
    const box = $('evList'); box.innerHTML = '';
    const list = S.events.slice(0, 7);
    if (!list.length) box.appendChild(el('div', 'empty', S.protectOk || S.cams.some((c) => c.reolink) ? 'Heute noch keine Ereignisse.' : 'Für Ereignisse und Zeitstrahl UniFi Protect am Handy unter „Einrichtung“ eintragen.'));
    list.forEach((e, i) => {
      const r = el('div', 'ev');
      r.dataset.i = i;
      r.innerHTML = '<div class="th" style="background-image:url(\'' + e.thumb + '\')"></div><div><div class="t"><span class="dot" style="background:' + TYPES[e.type][1] + '"></span>' + TYPES[e.type][0] + '</div><div class="s">' + esc(e.cam.name) + ' · ' + hm(e.start) + '</div></div>';
      box.appendChild(r);
    });
  }

  function ovFocus() {
    document.querySelectorAll('.f').forEach((x) => x.classList.remove('f'));
    const z = S.ov.zone;
    if (z === 'head') $('layoutBtn').classList.add('f');
    else if (z === 'grid') { const t = $('grid').children[S.ov.i]; if (t) t.classList.add('f'); }
    else if (z === 'events') { const t = $('evList').children[S.ov.i]; if (t && t.classList.contains('ev')) t.classList.add('f'); else { S.ov.zone = 'grid'; S.ov.i = 0; ovFocus(); } }
  }

  function ovKey(k) {
    const n = S.cams.length; const [cols] = gridDims(n || 1);
    const z = S.ov.zone; const i = S.ov.i;
    if (z === 'head') {
      if (k === 'down') { S.ov.zone = 'grid'; S.ov.i = 0; }
      else if (k === 'ok') { S.layout = S.layout === 'list' ? 'grid' : 'list'; A.saveConfig(JSON.stringify({ camLayout: S.layout })); renderOverview(); return; }
    } else if (z === 'grid') {
      if (k === 'left' && i % cols > 0) S.ov.i--;
      else if (k === 'right') {
        if (i % cols < cols - 1 && i + 1 < n) S.ov.i++;
        else if (S.layout === 'list' && S.events.length) { S.ov.zone = 'events'; S.ov.i = 0; }
      } else if (k === 'up') { if (i - cols >= 0) S.ov.i -= cols; else S.ov.zone = 'head'; }
      else if (k === 'down' && i + cols < n) S.ov.i += cols;
      else if (k === 'ok' && S.cams[i]) { openOne(S.cams[i], 0); return; }
    } else if (z === 'events') {
      const m = Math.min(7, S.events.length);
      if (k === 'up') { if (i > 0) S.ov.i--; else S.ov.zone = 'head'; }
      else if (k === 'down' && i < m - 1) S.ov.i++;
      else if (k === 'left') { S.ov.zone = 'grid'; S.ov.i = 0; }
      else if (k === 'ok') { const e = S.events[i]; if (e) { openOne(e.cam, e.start - 3000, e.src); return; } }
    }
    ovFocus();
  }

  function ovStatus() {
    const parts = [];
    if (!HA.connected) parts.push('Home Assistant: ' + HA.status);
    if (!A.protectReady()) parts.push('UniFi Protect: am Handy einrichten');
    else if (!S.protectOk) parts.push('UniFi Protect: ' + (S.protectErr || 'verbinde …'));
    const dups = S.cams.filter((c) => c.dup).length;
    if (dups) parts.push(dups + (dups === 1 ? ' Kamera doppelt eingebunden – zusammengefasst' : ' Kameras doppelt eingebunden – zusammengefasst'));
    $('ovStatus').textContent = parts.join(' · ');
  }

  async function refreshOverviewEvents() {
    const now = Date.now();
    S.events = await loadEvents(now - DAY, now + 10000);
    if (S.view === 'ov') { renderEvList(); ovFocus(); S.cams.forEach((cam, i) => { const t = $('grid').children[i]; const last = S.events.find((e) => e.cam === cam); if (t && last) t.querySelector('.cap span').textContent = TYPES[last.type][0] + ' · ' + ago(last.start); }); }
  }

  function startSnaps() {
    clearInterval(snapTimer);
    snapTimer = setInterval(() => {
      if (S.view === 'ov') S.cams.forEach((c) => c._img && swapImg(c._img, tileUrl(c, (S.cams.length <= 2 ? 960 : 640) * IMG_K)));
      else if (S.view === 'one' && S.live && S.snapLive) swapImg($('snapLive'), tileUrl(S.cam, 1280 * IMG_K));
    }, 2000);
  }

  // ------------------------------------------------------------------ Einzelansicht
  const vid = $('vid');
  let hls = null;
  function stopVideo() {
    if (hls) { try { hls.destroy(); } catch (e) {} hls = null; }
    vid.onloadedmetadata = vid.onerror = vid.onended = vid.ontimeupdate = null;
    try { vid.pause(); } catch (e) {}
    vid.removeAttribute('src'); try { vid.load(); } catch (e) {}
    S.snapLive = false; $('snapLive').style.display = 'none';
  }
  function busy(on) { $('busy').style.display = on ? 'flex' : 'none'; }
  function showErr(t) { const e = $('err'); e.textContent = t || ''; e.style.display = t ? 'block' : 'none'; busy(false); }

  function playHls(url, offsetSec, onEnd) {
    if (window.Hls && window.Hls.isSupported()) {
      hls = new window.Hls({ liveSyncDurationCount: 2, maxBufferLength: 12, enableWorker: true });
      hls.loadSource(url); hls.attachMedia(vid);
      hls.on(window.Hls.Events.MANIFEST_PARSED, () => { if (offsetSec) vid.currentTime = offsetSec; vid.play().catch(() => {}); });
      hls.on(window.Hls.Events.ERROR, (ev, d) => { if (d && d.fatal) showErr('Video lässt sich nicht abspielen (' + d.details + ')'); });
    } else { vid.src = url; vid.play().catch(() => {}); }
    vid.onplaying = () => { busy(false); showErr(''); };
    vid.onended = onEnd || null;
  }

  function liveEntity() {
    const c = S.cam;
    if (S.src === 'reolink' && c.reolink) return c.reolink.entity;
    return c.upEntity || (c.reolink && c.reolink.entity) || null;
  }

  async function playLive() {
    S.live = true; S.chunk = null; S.cursor = Date.now();
    stopVideo(); showErr(''); busy(true); hideScrub();
    updatePills();
    const ent = liveEntity();
    if (ent) {
      try {
        const r = await HA.cmd({ type: 'camera/stream', entity_id: ent });
        if (r && r.url) { playHls((/^https?:/.test(r.url) ? '' : HA.url) + r.url); renderTimeline(); return; }
      } catch (e) { /* Ausweichen auf Einzelbilder */ }
    }
    S.snapLive = true; const img = $('snapLive'); img.style.display = 'block'; swapImg(img, tileUrl(S.cam, 1280 * IMG_K)); busy(false);
    renderTimeline();
  }

  function videoUrl(cs) { return P + '/p/video?cam=' + S.cam.protectId + '&start=' + cs + '&end=' + (cs + CHUNK) + '&ch=' + S.ch; }

  /** Ab Zeitpunkt t abspielen (Daueraufnahme von Protect oder Reolink-Clips). */
  function playAt(t) {
    if (t >= Date.now() - 6000) return playLive();
    S.live = false; S.cursor = t; updatePills(); renderTimeline();
    if (S.src === 'reolink') return playReolinkAt(t);
    if (!S.cam.protectId || !S.protectOk) { stopVideo(); showErr(A.protectReady() ? 'UniFi Protect ist nicht erreichbar.' : 'Für die Daueraufnahme UniFi Protect am Handy unter „Einrichtung“ eintragen.'); return; }
    stopVideo(); showErr(''); busy(true);
    const cs = Math.floor(t / CHUNK) * CHUNK;
    S.chunk = { start: cs, prefetched: false, tried0: S.ch === 0 };
    vid.src = videoUrl(cs);
    vid.onloadedmetadata = () => { try { vid.currentTime = Math.max(0, (t - cs) / 1000); } catch (e) {} vid.play().catch(() => {}); };
    vid.onplaying = () => { busy(false); hideScrub(); };
    vid.onerror = () => {
      if (!S.chunk.tried0) { S.ch = 0; S.chunk.tried0 = true; return playAt(t); }
      fetch(P + '/p/status').then((r) => r.json()).then((s) => showErr((s && s.error) || 'Für diese Zeit gibt es keine Aufnahme.')).catch(() => showErr('Video konnte nicht geladen werden.'));
    };
    vid.onended = () => { const n = cs + CHUNK; if (n < Date.now() - 6000) playAt(n); else playLive(); };
    vid.ontimeupdate = () => {
      if (S.live || S.scrubbing || !S.chunk) return;
      S.cursor = S.chunk.start + vid.currentTime * 1000;
      renderTimeline(true);
      if (!S.chunk.prefetched && vid.currentTime > CHUNK / 2000) { S.chunk.prefetched = true; fetch(videoUrl(cs + CHUNK), { headers: { Range: 'bytes=0-1' } }).catch(() => {}); }
    };
  }

  async function playReolinkAt(t) {
    stopVideo(); showErr(''); busy(true);
    const files = await reolinkFiles(S.cam, startOfDay(t));
    let f = files.find((x) => x.start <= t && x.end >= t) || files.find((x) => x.start > t);
    if (!f) { busy(false); showErr('Reolink hat zu dieser Zeit keine Aufnahme (nimmt nur bei Ereignissen auf).'); return; }
    try {
      const r = await HA.cmd({ type: 'media_source/resolve_media', media_content_id: f.id });
      const url = (/^https?:/.test(r.url) ? '' : HA.url) + r.url;
      const off = Math.max(0, (t - f.start) / 1000);
      S.chunk = { start: f.start, reolink: f };
      playHls(url, off, () => { const n = files.find((x) => x.start > f.end - 500); if (n) playReolinkAt(n.start); });
      vid.ontimeupdate = () => { if (!S.scrubbing && S.chunk && S.chunk.reolink === f) { S.cursor = f.start + vid.currentTime * 1000; renderTimeline(true); } };
    } catch (e) { busy(false); showErr('Reolink-Aufnahme konnte nicht geladen werden.'); }
  }

  function updatePills() {
    const mp = $('modePill');
    if (S.live) { mp.textContent = '● LIVE'; mp.className = 'pill'; }
    else { mp.textContent = '⏵ ' + (S.day === startOfDay(Date.now()) ? '' : dayLabel(startOfDay(S.cursor)) + ' · ') + hms(S.cursor); mp.className = 'pill rec'; }
    $('srcPill').textContent = S.src === 'reolink' ? 'Quelle: Reolink' : 'Quelle: UniFi Protect';
  }

  async function openOne(cam, t, src) {
    S.view = 'one'; S.cam = cam;
    $('ov').hidden = true; $('one').hidden = false;
    $('camName').textContent = cam.name;
    // Spulen läuft über die Daueraufnahme von Protect am flüssigsten – Reolink nur, wenn es keine Protect-Quelle gibt.
    S.src = (cam.protectId && S.protectOk) || !cam.reolink ? 'unifi' : 'reolink';
    if (src === 'reolink' && cam.reolink && !(cam.protectId && S.protectOk)) S.src = 'reolink';
    S.day = startOfDay(t || Date.now()); S.cursor = t || Date.now(); S.zoom = t ? 2 : 0;
    S.one = { row: 'line', chip: 0, thumb: -1, side: S.cams.indexOf(cam) };
    S.userZoom = false;
    renderSide(); renderChips(); updatePills();
    S.dayEvents = []; renderTimeline();
    loadDayEvents();
    if (t) playAt(t); else playLive();
  }

  function closeOne() {
    stopVideo(); hideScrub();
    S.view = 'ov'; $('one').hidden = true; $('ov').hidden = false;
    renderOverview(); refreshOverviewEvents();
  }

  async function loadDayEvents() {
    const cam = S.cam; const day = S.day;
    const ev = await loadEvents(day, Math.min(day + DAY, Date.now() + 10000), cam);
    if (S.cam === cam && S.day === day) { S.dayEvents = ev.slice().sort((a, b) => a.start - b.start); renderTimeline(); }
  }

  function renderSide() {
    const box = $('camList'); box.innerHTML = '';
    S.cams.forEach((c, i) => {
      const r = el('div', 'cam' + (c === S.cam ? ' cur' : ''));
      const src = [c.protectId || c.upEntity ? 'UniFi Protect' : '', c.reolink ? 'Reolink' : ''].filter(Boolean).join(' + ');
      r.innerHTML = '<div class="th"></div><div><b>' + esc(c.name) + '</b><span>' + src + '</span></div>';
      const u = tileUrl(c, 320); if (u) r.firstChild.style.backgroundImage = "url('" + u + "')";
      box.appendChild(r);
    });
  }

  function chipDefs() {
    const c = S.cam; const out = [];
    out.push({ id: 'live', t: '● Live', on: S.live });
    if (c && (c.protectId || c.upEntity) && c.reolink) {
      out.push({ sep: 1 });
      out.push({ id: 'src_unifi', t: 'UniFi Protect', on: S.src === 'unifi' });
      out.push({ id: 'src_reolink', t: 'Reolink', on: S.src === 'reolink' });
    }
    out.push({ sep: 1 });
    ZOOMS.forEach((z, i) => out.push({ id: 'zoom_' + i, t: z[0], on: S.zoom === i }));
    out.push({ sep: 1 });
    out.push({ id: 'prev', t: '◀' });
    out.push({ id: 'day', t: dayLabel(S.day), on: true, dis: true });
    out.push({ id: 'next', t: '▶', dis: S.day >= startOfDay(Date.now()) });
    return out;
  }
  function renderChips() {
    const box = $('chips'); box.innerHTML = '';
    S._chips = [];
    chipDefs().forEach((d) => {
      if (d.sep) { box.appendChild(el('div', 'sep')); return; }
      const e = el('div', 'chip' + (d.on ? ' on' : '') + (d.dis && d.id !== 'day' ? ' dis' : ''), esc(d.t));
      e.dataset.id = d.id;
      box.appendChild(e);
      if (d.id !== 'day') S._chips.push({ el: e, id: d.id });
    });
    oneFocus();
  }

  function windowRange() {
    const span = ZOOMS[S.zoom][1];
    const lo = S.day; const hi = S.day + DAY;
    if (span >= DAY) return [lo, hi];
    let a = S.cursor - span / 2;
    if (a < lo) a = lo;
    if (a + span > hi) a = hi - span;
    return [a, a + span];
  }

  let lastTl = 0;
  function renderTimeline(fromPlayback) {
    if (S.view !== 'one') return;
    if (fromPlayback && Date.now() - lastTl < 400) return;
    lastTl = Date.now();
    const [a, b] = windowRange(); const W = 1756; const x = (t) => ((t - a) / (b - a)) * W;
    const now = Date.now();
    // Aufnahme-Balken
    const bar = $('lineBar'); bar.innerHTML = '';
    if (S.src === 'unifi' && S.cam.protectId && S.protectOk) {
      const e = Math.min(b, now);
      if (e > a) bar.appendChild(Object.assign(el('i'), { style: 'left:0;width:' + Math.max(0, x(e)) + 'px' }));
    } else if (S.src === 'reolink') {
      (S.reolinkFiles[S.cam.key + '|' + S.day] || { files: [] }).files.forEach((f) => {
        if (f.end < a || f.start > b) return;
        const l = Math.max(0, x(f.start)); const r = Math.min(W, x(f.end));
        bar.appendChild(Object.assign(el('i'), { style: 'left:' + l + 'px;width:' + Math.max(3, r - l) + 'px' }));
      });
    }
    // Ereignisse
    const marks = $('lineMarks'); marks.innerHTML = '';
    const vis = S.dayEvents.filter((e) => e.start >= a && e.start <= b);
    vis.forEach((e) => { const m = el('i'); m.style.left = x(e.start) + 'px'; m.style.background = TYPES[e.type][1]; marks.appendChild(m); });
    // Zeiger
    $('lineCur').style.left = Math.max(0, Math.min(W, x(S.live ? now : S.cursor))) + 'px';
    // Beschriftung
    const lbl = $('lineLbl'); lbl.innerHTML = '';
    const span = b - a; const step = span >= DAY ? 3 * 36e5 : span >= 216e5 ? 36e5 : span >= 36e5 ? 6e5 : 12e4;
    for (let t = Math.ceil(a / step) * step; t <= b; t += step) {
      const s = el('span'); s.style.left = x(t) + 'px'; s.textContent = t === S.day + DAY ? '24:00' : hm(t); lbl.appendChild(s);
    }
    renderThumbs(vis, x);
    updatePills();
  }

  function renderThumbs(vis, x) {
    const box = $('thumbs'); box.innerHTML = '';
    if (!vis.length) { box.appendChild(el('div', 'empty', S.dayEvents.length ? 'Keine Ereignisse in diesem Ausschnitt.' : 'Keine Ereignisse an diesem Tag.')); S._thumbs = []; return; }
    // bis zu 10 Ereignisse rund um den Zeiger
    const cur = S.live ? Date.now() : S.cursor;
    let idx = vis.findIndex((e) => e.start >= cur); if (idx < 0) idx = vis.length - 1;
    let from = Math.max(0, idx - 5); const to = Math.min(vis.length, from + 10); from = Math.max(0, to - 10);
    const list = vis.slice(from, to);
    S._thumbs = list;
    if (S.one.thumb >= list.length) S.one.thumb = list.length - 1;
    const slot = 1756 / 10;
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('width', '1756'); svg.setAttribute('height', '130');
    list.forEach((e, i) => {
      const left = Math.round(i * slot + (slot - 150) / 2);
      const t = el('div', 'tb');
      t.style.left = left + 'px';
      t.innerHTML = '<div class="th"' + (e.thumb ? ' style="background-image:url(\'' + e.thumb + '\')"' : '') + '></div><div class="bar" style="background:' + TYPES[e.type][1] + '"></div><div class="lb">' + hm(e.start) + ' · ' + TYPES[e.type][0] + '</div>';
      box.appendChild(t);
      const ln = document.createElementNS('http://www.w3.org/2000/svg', 'line');
      ln.setAttribute('x1', left + 75); ln.setAttribute('y1', 112); ln.setAttribute('x2', x(e.start)); ln.setAttribute('y2', 128);
      ln.setAttribute('stroke', '#3a4049'); ln.setAttribute('stroke-width', '2');
      svg.appendChild(ln);
    });
    box.appendChild(svg);
    oneFocus();
  }

  function oneFocus() {
    document.querySelectorAll('.f').forEach((e) => e.classList.remove('f'));
    const r = S.one.row;
    if (r === 'line') $('line').classList.add('f');
    else if (r === 'chips') { const c = (S._chips || [])[S.one.chip]; if (c) c.el.classList.add('f'); }
    else if (r === 'thumbs') { const t = $('thumbs').querySelectorAll('.tb')[S.one.thumb]; if (t) t.classList.add('f'); else { S.one.row = 'line'; oneFocus(); } }
    else if (r === 'side') { const c = $('camList').children[S.one.side]; if (c) c.classList.add('f'); }
  }

  // Spulen
  let previewT = null; let commitT = null;
  function hideScrub() { $('scrubImg').style.display = 'none'; $('scrubTime').style.display = 'none'; }
  function showPreview() {
    $('scrubTime').textContent = (S.day === startOfDay(Date.now()) ? '' : dayLabel(S.day) + ' · ') + hms(S.cursor) + (S.stepTxt ? '   ' + S.stepTxt : '');
    $('scrubTime').style.display = 'block';
    clearTimeout(previewT);
    previewT = setTimeout(() => {
      let u = '';
      if (S.src === 'unifi' && S.cam.protectId && S.protectOk) u = P + '/p/snap?w=' + (960 * IMG_K) + '&cam=' + S.cam.protectId + '&ts=' + Math.floor(S.cursor);
      else {
        const f = ((S.reolinkFiles[S.cam.key + '|' + S.day] || { files: [] }).files).reduce((best, x) => (!best || Math.abs(x.start - S.cursor) < Math.abs(best.start - S.cursor) ? x : best), null);
        if (f && f.thumb) u = P + '/h/img?path=' + encodeURIComponent(f.thumb);
      }
      if (u) { const im = $('scrubImg'); const n = new Image(); n.onload = () => { if (S.scrubbing) { im.src = u; im.style.display = 'block'; } }; n.src = u; }
    }, 160);
  }
  /** Spulen wie in der UniFi-App: erst fein, schneller bei schnellem Drücken oder Gedrückthalten. */
  const STEPS = [5e3, 1e4, 3e4, 6e4, 3e5, 9e5, 18e5];
  const stepLabel = (ms) => (ms < 6e4 ? ms / 1000 + ' s' : ms / 6e4 + ' Min');
  function scrub(dir, repeat) {
    const now = Date.now();
    if (!S.scrubbing) { S.scrubbing = true; try { vid.pause(); } catch (e) {} if (S.live) { S.live = false; S.cursor = now; } S.combo = 0; }
    let lvl;
    if (repeat) {
      S.rep = (S.rep || 0) + 1;
      lvl = Math.min(STEPS.length - 1, 1 + Math.floor(S.rep / 8));
    } else {
      S.rep = 0;
      S.combo = (S.lastDir === dir && now - (S.lastPress || 0) < 600) ? (S.combo || 0) + 1 : 0;
      lvl = Math.min(STEPS.length - 1, Math.floor(S.combo / 2));
    }
    S.lastDir = dir; S.lastPress = now;
    const step = STEPS[lvl];
    S.stepTxt = (dir < 0 ? '◀◀ ' : '▶▶ ') + stepLabel(step);
    S.cursor = Math.max(S.day, Math.min(Math.min(S.day + DAY, now), S.cursor + dir * step));
    // Zeitstrahl-Ausschnitt passend mitführen, damit der Zeiger sichtbar bleibt
    const want = step <= 1e4 ? 3 : step <= 6e4 ? 2 : step <= 3e5 ? 1 : 0;
    if (S.zoom < want && !S.userZoom) { S.zoom = want; renderChips(); }
    renderTimeline(); showPreview();
    clearTimeout(commitT);
    commitT = setTimeout(commitScrub, 1100);
  }
  function commitScrub() {
    clearTimeout(commitT);
    if (!S.scrubbing) return;
    S.scrubbing = false;
    playAt(S.cursor);
  }

  function chipAction(id) {
    if (id === 'live') { S.day = startOfDay(Date.now()); renderChips(); loadDayEvents(); playLive(); }
    else if (id.startsWith('src_')) { S.src = id.slice(4); renderChips(); renderTimeline(); if (S.live) playLive(); else playAt(S.cursor); if (S.src === 'reolink') reolinkFiles(S.cam, S.day).then(() => renderTimeline()); }
    else if (id.startsWith('zoom_')) { S.zoom = +id.slice(5); S.userZoom = true; renderChips(); renderTimeline(); }
    else if (id === 'prev' || id === 'next') {
      const nd = S.day + (id === 'prev' ? -DAY : DAY);
      if (nd > startOfDay(Date.now())) return;
      S.day = nd; S.zoom = 0;
      const sameTime = S.cursor - startOfDay(S.cursor);
      S.cursor = Math.min(nd + sameTime, Date.now());
      renderChips(); S.dayEvents = []; renderTimeline(); loadDayEvents();
      if (S.src === 'reolink') reolinkFiles(S.cam, S.day).then(() => renderTimeline());
      playAt(S.cursor);
    }
  }

  function oneKey(k, repeat) {
    const r = S.one.row;
    if (r === 'line') {
      if (k === 'left' || k === 'right') { scrub(k === 'left' ? -1 : 1, repeat); return; }
      if (k === 'ok') { if (S.scrubbing) commitScrub(); else if (S.live) { S.cursor = Date.now() - 60000; playAt(S.cursor); } else { if (vid.paused) vid.play().catch(() => {}); else vid.pause(); } return; }
      if (k === 'up') { S.one.row = (S._thumbs && S._thumbs.length) ? 'thumbs' : 'chips'; if (S.one.row === 'thumbs' && S.one.thumb < 0) S.one.thumb = Math.max(0, S._thumbs.findIndex((e) => e.start >= S.cursor)); }
    } else if (r === 'thumbs') {
      const n = (S._thumbs || []).length;
      if (k === 'left' && S.one.thumb > 0) S.one.thumb--;
      else if (k === 'right' && S.one.thumb < n - 1) S.one.thumb++;
      else if (k === 'down') S.one.row = 'line';
      else if (k === 'up') S.one.row = 'chips';
      else if (k === 'ok') { const e = S._thumbs[S.one.thumb]; if (e) { if (e.src === 'reolink' && !(S.cam.protectId && S.protectOk) && S.src !== 'reolink') { S.src = 'reolink'; renderChips(); } playAt(e.start - 3000); } }
    } else if (r === 'chips') {
      const n = (S._chips || []).length;
      if (k === 'left' && S.one.chip > 0) S.one.chip--;
      else if (k === 'right' && S.one.chip < n - 1) S.one.chip++;
      else if (k === 'down') S.one.row = (S._thumbs && S._thumbs.length) ? 'thumbs' : 'line';
      else if (k === 'up') S.one.row = 'side';
      else if (k === 'ok') { const c = S._chips[S.one.chip]; if (c) chipAction(c.id); }
    } else if (r === 'side') {
      if (k === 'up' && S.one.side > 0) S.one.side--;
      else if (k === 'down') { if (S.one.side < S.cams.length - 1) S.one.side++; else S.one.row = 'chips'; }
      else if (k === 'left') S.one.row = 'chips';
      else if (k === 'ok') { const c = S.cams[S.one.side]; if (c && c !== S.cam) { const t = S.live ? 0 : S.cursor; openOne(c, t); return; } }
    }
    oneFocus();
  }

  // ------------------------------------------------------------------ Tasten
  const KEYMAP = { ArrowLeft: 'left', ArrowRight: 'right', ArrowUp: 'up', ArrowDown: 'down', Enter: 'ok', ' ': 'ok' };
  document.addEventListener('keydown', (e) => {
    let k = KEYMAP[e.key];
    if (!k && (e.keyCode === 23 || e.keyCode === 66 || e.keyCode === 13)) k = 'ok';
    if (!k) {
      if (S.view === 'one' && (e.key === 'MediaPlayPause' || e.keyCode === 85)) { if (vid.paused) vid.play().catch(() => {}); else vid.pause(); e.preventDefault(); }
      return;
    }
    e.preventDefault();
    if (S.view === 'ov') ovKey(k); else oneKey(k, e.repeat);
  });
  document.addEventListener('keyup', (e) => { if (KEYMAP[e.key] === 'left' || KEYMAP[e.key] === 'right') S.rep = 0; });

  window.camBack = function () {
    if (S.view === 'one') {
      if (S.one.row !== 'line') { S.one.row = 'line'; oneFocus(); return true; }
      closeOne(); return true;
    }
    return false;
  };
  window.camPause = function () { stopVideo(); clearInterval(snapTimer); };
  window.camResume = function () { startSnaps(); if (S.view === 'one') { if (S.live) playLive(); else playAt(S.cursor); } };

  // ------------------------------------------------------------------ Start
  let started = false;
  async function start() {
    if (started) return; started = true;
    await loadCams();
    ovStatus();
    renderOverview();
    startSnaps();
    const ent = qs.get('entity'); const t = +qs.get('t') || 0;
    const target = ent && S.cams.find((c) => c.upEntity === ent || (c.reolink && c.reolink.entity === ent));
    const evP = refreshOverviewEvents().then(() => ovStatus());
    if (target) openOne(target, t);
    await evP;
    setInterval(() => { if (S.view === 'ov') refreshOverviewEvents(); else if (S.day === startOfDay(Date.now())) loadDayEvents(); }, 60000);
    setInterval(() => { if (S.view === 'one' && S.live && !S.scrubbing) { S.cursor = Date.now(); renderTimeline(); } }, 1000);
    // Zugriffsschlüssel der Kamerabilder erneuern sich in Home Assistant regelmäßig
    setInterval(() => { HA.listStates().then((l) => l.forEach((x) => { HA.states[x.entity_id] = x; })).catch(() => {}); }, 120000);
  }

  fit(); window.addEventListener('load', fit); setTimeout(fit, 300); setTimeout(fit, 1500);
  tick(); setInterval(tick, 10000);
  HA.onChange(() => { ovStatus(); if (HA.connected) start(); else if (!started) renderOverview(); });
  HA.configure([cfg.haUrl].concat(cfg.haUrlAlt || []), cfg.haToken, []);
  renderOverview(); ovStatus();
})();
