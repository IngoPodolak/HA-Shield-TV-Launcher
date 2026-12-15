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
    cams: [], events: [], view: 'ov', layout: cfg.camLayout === 'grid' ? 'grid' : 'list', evCols: [4, 5, 6].includes(+cfg.camEvCols) ? +cfg.camEvCols : 5,
    protectOk: false, reolinkRoot: null,
    ov: { zone: 'grid', i: 0 },
    one: { row: 'line', chip: 0, thumb: -1, side: 0 },
    cam: null, src: 'unifi', day: 0, zoom: 0, cursor: 0, live: true, ch: 0, chunk: null, liveSeq: 0,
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
    $('clock1').textContent = s; const c3 = $('clock3'); if (c3) c3.textContent = s;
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
    if (e.platform === 'reolink' && /fliessend|flie\u00dfend|fluent|sub|ausgewogen|balanced/.test(id)) s += 2; // Hauptstream (Klar) zuerst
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
      return { platform: list[0].platform, entity: list[0].entity_id, alts: list.filter((e) => entScore(e) < 20).map((e) => e.entity_id), dev: d, mac: devMac(d), host: devHost(d),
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
      if (m) { m.upEntity = c.entity; m.upAlts = c.alts; }
      else cams.push({ key: 'u_' + c.entity, name: c.name, protectId: null, mac: c.mac, host: '', smart: [], upEntity: c.entity, upAlts: c.alts, reolink: null, connected: true });
    });
    haCams.filter((c) => c.platform === 'reolink').forEach((c) => {
      const r = { entity: c.entity, alts: c.alts, name: c.dev.name || c.name, base: null };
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
        out.push({ cam, src: 'unifi', id: e.id, type: protectType(e), start: e.start, end: e.end || e.start, thumb: P + '/p/thumb?w=360&id=' + encodeURIComponent(e.id), closeup: ['person', 'vehicle', 'animal', 'package', 'face'].includes(protectType(e)) });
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
        if (!d.thumb || (d.src === 'reolink' && e.src === 'unifi')) { d.thumb = e.thumb || d.thumb; d.closeup = !!e.closeup; }
        if (!d.id && e.id) d.id = e.id;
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
      swapImg(img, tileUrl(cam, Math.min(1920, Math.round(w * IMG_K))));
      g.appendChild(t);
    });
    startOvVideos();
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
    if (z === 'head') $(S.ov.h === 1 ? 'allEvBtn' : 'layoutBtn').classList.add('f');
    else if (z === 'grid') { const t = $('grid').children[S.ov.i]; if (t) t.classList.add('f'); }
    else if (z === 'events') { const t = $('evList').children[S.ov.i]; if (t && t.classList.contains('ev')) t.classList.add('f'); else { S.ov.zone = 'grid'; S.ov.i = 0; ovFocus(); } }
  }

  function ovKey(k) {
    const n = S.cams.length; const [cols] = gridDims(n || 1);
    const z = S.ov.zone; const i = S.ov.i;
    if (z === 'head') {
      if (k === 'down') { S.ov.zone = 'grid'; S.ov.i = 0; }
      else if (k === 'right') S.ov.h = 1;
      else if (k === 'left') S.ov.h = 0;
      else if (k === 'ok' && S.ov.h === 1) { openEvents(null); return; }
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

  // Übersicht als echtes Live-Video (beste Auflösung), solange es höchstens 4 Kameras sind; sonst Standbilder.
  const OV = new Map();
  function camEntities(cam) {
    const u = cam.upEntity ? (cam.upAlts || [cam.upEntity]) : [];
    const r = cam.reolink ? (cam.reolink.alts || [cam.reolink.entity]) : [];
    return u.length ? u : r;
  }
  function stopOvVideos() {
    OV.forEach((o, cam) => { try { o.hls && o.hls.destroy(); } catch (e) {} try { o.v.pause(); o.v.removeAttribute('src'); o.v.load(); } catch (e) {} o.v.remove(); cam._vidOk = false; });
    OV.clear();
  }
  function startOvVideos() {
    stopOvVideos();
    if (S.view !== 'ov' || S.cams.length > 4 || !(window.Hls && window.Hls.isSupported())) return;
    S.cams.forEach((cam) => {
      const ents = camEntities(cam); if (!ents.length || !cam._img) return;
      const tile = cam._img.parentNode;
      const v = el('video', 'ovvid'); v.muted = true; v.setAttribute('playsinline', ''); v.poster = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7';
      tile.insertBefore(v, cam._img.nextSibling);
      const o = { v, hls: null }; OV.set(cam, o);
      HA.cmd({ type: 'camera/stream', entity_id: ents[0] }).then((r) => {
        if (OV.get(cam) !== o || !r || !r.url) return;
        const hl = new window.Hls({ liveSyncDurationCount: 2, maxBufferLength: 8, enableWorker: true }); o.hls = hl;
        hl.loadSource((/^https?:/.test(r.url) ? '' : HA.url) + r.url); hl.attachMedia(v);
        hl.on(window.Hls.Events.MANIFEST_PARSED, () => { if (hl.levels && hl.levels.length) hl.currentLevel = hl.levels.length - 1; v.play().catch(() => {}); });
        hl.on(window.Hls.Events.ERROR, (e, d) => { if (d && d.fatal) { try { hl.destroy(); } catch (x) {} v.remove(); cam._vidOk = false; OV.delete(cam); } });
        v.onplaying = () => { v.classList.add('on'); cam._vidOk = true; };
      }).catch(() => {});
    });
  }
  function startSnaps() {
    clearInterval(snapTimer);
    snapTimer = setInterval(() => {
      if (S.view === 'ov') S.cams.forEach((c) => c._img && !c._vidOk && swapImg(c._img, tileUrl(c, Math.min(1920, Math.round((c._img.clientWidth || 640) * IMG_K)))));
      else if (S.view === 'one' && S.live && S.snapLive) swapImg($('snapLive'), tileUrl(S.cam, 1280 * IMG_K));
    }, 2000);
  }

  // ------------------------------------------------------------------ Einzelansicht
  const vid = $('vid');
  let hls = null;
  function stopVideo() {
    vid.poster = BLANK;
    if (hls) { try { hls.destroy(); } catch (e) {} hls = null; }
    vid.onloadedmetadata = vid.onerror = vid.onended = vid.ontimeupdate = null;
    try { vid.pause(); } catch (e) {}
    vid.removeAttribute('src'); try { vid.load(); } catch (e) {}
    S.snapLive = false; $('snapLive').style.display = 'none';
  }
  // Übergänge wie in der Protect-App: letztes Bild bzw. Standbild stehen lassen, neues Video weich einblenden.
  const BLANK = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7';
  function grabFrame() {
    try {
      if (!vid.videoWidth || vid.readyState < 2) return '';
      const c = document.createElement('canvas'); c.width = vid.videoWidth; c.height = vid.videoHeight;
      c.getContext('2d').drawImage(vid, 0, 0); return c.toDataURL('image/jpeg', 0.85);
    } catch (e) { return ''; }
  }
  function hold(url) {
    const h = $('hold'); const f = grabFrame();
    if (f) { h.src = f; h.classList.add('on'); }
    if (url) { const n = new Image(); n.onload = () => { if (vid.classList.contains('hide')) { h.src = url; h.classList.add('on'); } }; n.src = url; }
    vid.classList.add('hide');
  }
  function reveal() { vid.classList.remove('hide'); setTimeout(() => { if (!vid.classList.contains('hide')) $('hold').classList.remove('on'); }, 380); }
  function busy(on) { const b = $('busy'); b.style.display = on ? 'flex' : 'none'; b.classList.toggle('mini', on && $('hold').classList.contains('on')); }
  function showErr(t) { const e = $('err'); e.textContent = t || ''; e.style.display = t ? 'block' : 'none'; busy(false); }

  function playHls(url, offsetSec, onEnd, onFail) {
    const fail = (why) => { if (onFail) onFail(); else showErr('Video lässt sich nicht abspielen (' + why + ')'); };
    if (window.Hls && window.Hls.isSupported()) {
      hls = new window.Hls({ liveSyncDurationCount: 2, maxBufferLength: 12, enableWorker: true, startLevel: -1, capLevelToPlayerSize: false });
      hls.loadSource(url); hls.attachMedia(vid);
      hls.on(window.Hls.Events.MANIFEST_PARSED, () => { if (hls && hls.levels && hls.levels.length) hls.currentLevel = hls.levels.length - 1; if (offsetSec) vid.currentTime = offsetSec; vid.play().catch(() => {}); });
      hls.on(window.Hls.Events.ERROR, (ev, d) => { if (d && d.fatal) fail(d.details); });
    } else { vid.src = url; vid.onerror = () => fail('Codec'); vid.play().catch(() => {}); }
    vid.onplaying = () => { busy(false); showErr(''); reveal(); };
    vid.onended = onEnd || null;
  }

  function liveEntities() {
    const c = S.cam; const r = c.reolink ? (c.reolink.alts || [c.reolink.entity]) : [];
    const u = c.upEntity ? (c.upAlts || [c.upEntity]) : [];
    return S.src === 'reolink' && r.length ? r : (u.length ? u : r);
  }

  async function playLive(alt) {
    alt = alt || 0;
    S.live = true; S.chunk = null; S.cursor = Date.now();
    if (!alt) hold(tileUrl(S.cam, 1280 * IMG_K));
    stopVideo(); showErr(''); busy(true); hideScrub();
    updatePills();
    const ents = liveEntities(); const my = ++S.liveSeq;
    for (let i = alt; i < ents.length; i++) {
      try {
        const r = await HA.cmd({ type: 'camera/stream', entity_id: ents[i] });
        if (my !== S.liveSeq) return;
        if (r && r.url) {
          // Bester Stream zuerst; spielt er nicht (z. B. Codec), automatisch auf den nächsten wechseln.
          playHls((/^https?:/.test(r.url) ? '' : HA.url) + r.url, 0, null, i + 1 < ents.length ? () => { if (S.live && my === S.liveSeq) playLive(i + 1); } : null);
          renderTimeline(); return;
        }
      } catch (e) { /* nächsten Stream versuchen */ }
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
    const cs = Math.floor(t / CHUNK) * CHUNK;
    if (!(S.chunk && S.chunk.alt)) hold(P + '/p/snap?w=' + (1280 * IMG_K) + '&cam=' + S.cam.protectId + '&ts=' + Math.floor(t));
    stopVideo(); showErr(''); busy(true);
    const alt = S.chunk && S.chunk.alt;
    S.chunk = { start: cs, prefetched: false, alt: false };
    vid.src = videoUrl(cs);
    vid.onloadedmetadata = () => { try { vid.currentTime = Math.max(0, (t - cs) / 1000); } catch (e) {} vid.play().catch(() => {}); };
    vid.onplaying = () => { busy(false); hideScrub(); reveal(); };
    vid.onerror = () => {
      // Hohe Auflösung (Kanal 0) zuerst; gibt es die nicht, mittlere (Kanal 1).
      if (!alt) { S.ch = S.ch === 0 ? 1 : 0; S.chunk = { alt: true }; return playAt(t); }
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
    hold(''); stopVideo(); showErr(''); busy(true);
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
    stopOvVideos();
    S.view = 'one'; S.cam = cam;
    $('ov').hidden = true; $('one').hidden = false;
    $('camName').textContent = cam.name;
    // Spulen läuft über die Daueraufnahme von Protect am flüssigsten – Reolink nur, wenn es keine Protect-Quelle gibt.
    S.src = (cam.protectId && S.protectOk) || !cam.reolink ? 'unifi' : 'reolink';
    if (src === 'reolink' && cam.reolink && !(cam.protectId && S.protectOk)) S.src = 'reolink';
    S.day = startOfDay(t || Date.now()); S.cursor = t || Date.now(); S.zoom = t ? 2 : 1;
    S.one = { row: 'line', chip: 0, ev: null }; S.peek = null; TL.disp = 0; TL.dirty = true;
    S.userZoom = false;
    renderChips(); updatePills();
    S.dayEvents = []; renderTimeline();
    loadDayEvents();
    if (t) playAt(t); else playLive();
  }

  function closeOne() {
    stopVideo(); hideScrub();
    $('one').hidden = true;
    if (S.fromEv) { S.fromEv = false; S.view = 'ev'; $('evs').hidden = false; evFocus(); return; }
    S.view = 'ov'; $('ov').hidden = false;
    renderOverview(); refreshOverviewEvents();
  }

  async function loadDayEvents() {
    const cam = S.cam; const day = S.day;
    const ev = await loadEvents(day - 6 * 36e5, Math.min(day + DAY + 6 * 36e5, Date.now() + 10000), cam);
    if (S.cam === cam && S.day === day) { S.dayEvents = ev.slice().sort((a, b) => a.start - b.start); renderTimeline(); }
  }

  function chipDefs() {
    const c = S.cam; const out = [];
    if (c && (c.protectId || c.upEntity) && c.reolink) {
      out.push({ id: 'src_unifi', t: 'UniFi', on: S.src === 'unifi' });
      out.push({ id: 'src_reolink', t: 'Reolink', on: S.src === 'reolink' });
      out.push({ sep: 1 });
    }
    out.push({ id: 'live', t: '● Live', on: S.live });
    out.push({ id: 'zoom', t: 'Zoom ' + ZOOMS[S.zoom][0] });
    out.push({ id: 'events', t: '▦ Ereignisse' });
    out.push({ sep: 1 });
    out.push({ id: 'prev', t: '◀' });
    out.push({ id: 'day', t: dayLabel(S.day), on: true });
    out.push({ id: 'next', t: '▶', dis: S.day >= startOfDay(Date.now()) });
    return out;
  }
  function renderChips() {
    const box = $('chips'); box.innerHTML = '';
    S._chips = [];
    chipDefs().forEach((d) => {
      if (d.sep) { box.appendChild(el('div', 'sep')); return; }
      const e = el('div', 'chip' + (d.on ? ' on' : '') + (d.dis ? ' dis' : ''), esc(d.t));
      box.appendChild(e);
      if (d.id !== 'day') S._chips.push({ el: e, id: d.id });
    });
    if (S.one.chip >= S._chips.length) S.one.chip = S._chips.length - 1;
    oneFocus();
  }

  // Senkrechter Zeitstrahl: oben neuer, unten älter, Zeiger fest in der Mitte.
  const ST_TOP = 120, ST_BOT = 1020, ST_MID = (120 + 1020) / 2, ST_H = 900;
  function windowRange() {
    const span = ZOOMS[S.zoom][1];
    const c = S.live ? Date.now() : S.cursor;
    return [c - span / 2, c + span / 2];
  }
  const yOf = (t, a, b) => ST_TOP + ((b - t) / (b - a)) * ST_H;

  // Der Zeitstrahl wird für ein großzügiges Fenster (±1,5 Zeitspannen) einmal aufgebaut und dann nur noch
  // per CSS-Verschiebung gleitend bewegt – so läuft Spulen flüssig wie in der Protect-App.
  const TL = { anchor: 0, span: 0, disp: 0, dirty: true, raf: 0, last: 0 };
  const viewTarget = () => (S.peek != null ? S.peek : (S.live ? Date.now() : S.cursor));
  function renderTimeline(light) {
    if (S.view !== 'one') return;
    if (!light) TL.dirty = true;
    if (!TL.raf) { TL.last = performance.now(); TL.raf = requestAnimationFrame(tlFrame); }
  }
  function tlFrame(now) {
    TL.raf = 0;
    if (S.view !== 'one') return;
    const span = ZOOMS[S.zoom][1]; const target = viewTarget();
    const dt = Math.min(100, now - TL.last); TL.last = now;
    if (!TL.disp || TL.span !== span || Math.abs(target - TL.disp) > span * 3) TL.disp = target; // Sprung statt endlosem Gleiten
    else TL.disp += (target - TL.disp) * (1 - Math.exp(-dt / 75));
    if (Math.abs(target - TL.disp) < span / 4000) TL.disp = target;
    if (TL.dirty || TL.span !== span || Math.abs(TL.disp - TL.anchor) > span * 0.9) buildTimeline(span);
    const ty = ((TL.disp - TL.anchor) / span) * ST_H;
    const tf = 'translate3d(0,' + ty.toFixed(1) + 'px,0)';
    $('segs').style.transform = tf; $('lineMarks').style.transform = tf; $('lineLbl').style.transform = tf; $('cardMove').style.transform = tf;
    const cur = S.peek != null ? S.peek : viewTarget(); const tnow = Date.now();
    const bub = $('bubble');
    bub.innerHTML = (startOfDay(cur) === startOfDay(tnow) ? '' : '<small>' + dayLabel(startOfDay(cur)) + '</small>') + (S.live && S.peek == null ? '● ' : '') + (S.peek != null ? hm(cur) : hms(cur));
    bub.className = S.scrubbing ? 'fast' : (S.peek != null ? 'peek' : '');
    const sp = $('stepPill'); sp.textContent = S.stepTxt || ''; sp.style.display = S.scrubbing && S.stepTxt ? 'block' : 'none';
    if (TL.disp !== target) TL.raf = requestAnimationFrame(tlFrame);
  }
  function buildTimeline(span) {
    TL.dirty = false; TL.span = span; TL.anchor = TL.disp;
    const A = TL.anchor; const a = A - span * 1.5, b = A + span * 1.5; const now = Date.now();
    const ry = (t) => ST_H / 2 + ((A - t) / span) * ST_H; // relativ im Streifen
    // Aufnahmen
    const bar = $('segs'); bar.innerHTML = '';
    const seg = (t0, t1) => { const top = ry(t1), bot = ry(t0); if (bot > top) { const i = el('i'); i.style.top = top + 'px'; i.style.height = Math.max(3, bot - top) + 'px'; bar.appendChild(i); } };
    if (S.src === 'unifi' && S.cam.protectId && S.protectOk) seg(Math.max(a, now - DAY * 30), Math.min(b, now));
    else if (S.src === 'reolink') {
      [S.day - DAY, S.day, S.day + DAY].forEach((d) => (S.reolinkFiles[S.cam.key + '|' + d] || { files: [] }).files.forEach((f) => { if (f.end >= a && f.start <= b) seg(f.start, f.end); }));
    }
    // Ereignis-Punkte
    const marks = $('lineMarks'); marks.innerHTML = '';
    const vis = S.dayEvents.filter((e) => e.start >= a && e.start <= b);
    vis.forEach((e) => { const m = el('i'); m.style.top = ry(e.start) + 'px'; m.style.background = TYPES[e.type][1]; marks.appendChild(m); });
    // Uhrzeiten
    const lbl = $('lineLbl'); lbl.innerHTML = '';
    const step = span >= DAY ? 3 * 36e5 : span >= 216e5 ? 36e5 : span >= 36e5 ? 6e5 : 6e4;
    for (let t = Math.ceil(a / step) * step; t <= b; t += step) {
      const s2 = el('span'); s2.style.top = ry(t) + 'px'; s2.textContent = hm(t); lbl.appendChild(s2);
    }
    $('playhead').style.top = ST_MID + 'px'; $('bubble').style.top = ST_MID + 'px'; $('stepPill').style.top = (ST_MID - 58) + 'px';
    renderCards(vis, ry);
    updatePills();
  }

  /** Ereigniskarten (Vorschaubild + Art + Quelle + Uhrzeit) links neben dem Streifen, ohne Überlappung. */
  function renderCards(vis, ry) {
    const box = $('cards'); box.innerHTML = '';
    const svg = $('links'); while (svg.firstChild) svg.removeChild(svg.firstChild);
    const list = vis.slice().sort((x, y) => y.start - x.start); // oben neu
    const H = 66, GAP = 8; const placed = [];
    let lastBottom = -1e9;
    list.forEach((e) => {
      let y = ry(e.start) - H / 2;
      if (y < lastBottom + GAP) y = lastBottom + GAP;
      lastBottom = y + H;
      placed.push({ e, y });
    });
    S._cardEls = new Map();
    const X = 1920 - 44 - 150 - 64 - 300; // links vom Streifen, Platz für die Zeit-Blase
    placed.forEach((p) => {
      const e = p.e;
      const c = el('div', 'card');
      c.style.left = X + 'px'; c.style.top = p.y + 'px';
      const src = e.both ? 'UniFi + Reolink' : e.src === 'reolink' ? 'Reolink' : 'UniFi';
      c.innerHTML = '<div class="th" style="border-color:' + TYPES[e.type][1] + (e.thumb ? ';background-image:url(\'' + e.thumb + '\')' : '') + '"></div><div><div class="t"><span class="dot" style="background:' + TYPES[e.type][1] + '"></span>' + TYPES[e.type][0] + '</div><div class="s">' + src + ' · ' + hm(e.start) + '</div></div>';
      box.appendChild(c); S._cardEls.set(e, c);
      const ln = document.createElementNS('http://www.w3.org/2000/svg', 'line');
      ln.setAttribute('x1', X + 300); ln.setAttribute('y1', p.y + H / 2);
      ln.setAttribute('x2', 1920 - 44 - 22 - 14); ln.setAttribute('y2', ry(e.start));
      ln.setAttribute('stroke', 'rgba(200,206,214,.45)'); ln.setAttribute('stroke-width', '2');
      svg.appendChild(ln);
    });
    oneFocus();
  }
  // Ereignisse in Kartenreihenfolge (oben neu)
  const evOrder = () => S.dayEvents.slice().sort((x, y) => y.start - x.start);

  function oneFocus() {
    document.querySelectorAll('.f').forEach((e) => e.classList.remove('f'));
    const r = S.one.row;
    if (r === 'line') $('strip').classList.add('f');
    else if (r === 'chips') { const c = (S._chips || [])[S.one.chip]; if (c) c.el.classList.add('f'); }
    else if (r === 'cards') { const t = S._cardEls && S._cardEls.get(S.one.ev); if (t) t.classList.add('f'); }
  }

  // Spulen: Vorschau wie ein Bild am Zeiger
  let commitT = null, prefT = null;
  const PV = { busy: false, want: '', shown: '', cache: new Map() };
  function hideScrub() { $('preview').style.display = 'none'; PV.want = ''; }
  function scrubFrameUrl(t) {
    if (S.src === 'unifi' && S.cam.protectId && S.protectOk) {
      const q = S.stepMs && S.stepMs >= 6e4 ? 5000 : 1000; // grob gerastert, damit schon geladene Bilder wiederverwendet werden
      return P + '/p/snap?w=' + (640 * IMG_K) + '&cam=' + S.cam.protectId + '&ts=' + Math.round(t / q) * q;
    }
    const f = ((S.reolinkFiles[S.cam.key + '|' + startOfDay(t)] || { files: [] }).files).reduce((best, x) => (!best || Math.abs(x.start - t) < Math.abs(best.start - t) ? x : best), null);
    return f && f.thumb ? P + '/h/img?path=' + encodeURIComponent(f.thumb) : '';
  }
  function showPreview() {
    const pv = $('preview'); pv.style.top = ST_MID + 'px';
    $('scrubTime').textContent = hms(S.cursor);
    PV.want = scrubFrameUrl(S.cursor);
    pumpPreview();
  }
  // Immer nur ein Bild gleichzeitig laden; danach sofort das jeweils aktuellste – so folgt die Vorschau dem Spulen laufend.
  function pumpPreview() {
    if (!S.scrubbing || !PV.want) return;
    const url = PV.want; const pv = $('preview'); const im = $('scrubImg');
    if (PV.cache.has(url)) { if (PV.shown !== url) { im.src = url; PV.shown = url; } pv.style.display = 'block'; return; }
    if (PV.busy) return;
    PV.busy = true;
    const n = new Image();
    const done = (ok) => {
      PV.busy = false;
      if (ok) { PV.cache.set(url, 1); if (PV.cache.size > 300) PV.cache.delete(PV.cache.keys().next().value); if (S.scrubbing) { im.src = url; PV.shown = url; pv.style.display = 'block'; } }
      if (S.scrubbing && PV.want !== url) pumpPreview();
    };
    n.onload = () => done(true); n.onerror = () => done(false);
    n.src = url;
  }
  /** Spulen wie in der UniFi-App: erst fein, schneller bei schnellem Drücken oder Gedrückthalten. */
  const STEPS = [5e3, 1e4, 3e4, 6e4, 3e5, 9e5, 18e5];
  const stepLabel = (ms) => (ms < 6e4 ? ms / 1000 + ' s' : ms / 6e4 + ' Min');
  function scrub(dir, repeat) {
    const now = Date.now();
    if (!S.scrubbing) { S.scrubbing = true; try { vid.pause(); } catch (e) {} if (S.live) { S.live = false; S.cursor = now; } S.combo = 0; }
    let lvl;
    if (repeat) { S.rep = (S.rep || 0) + 1; lvl = Math.min(STEPS.length - 1, 1 + Math.floor(S.rep / 8)); }
    else {
      S.rep = 0;
      S.combo = (S.lastDir === dir && now - (S.lastPress || 0) < 600) ? (S.combo || 0) + 1 : 0;
      lvl = Math.min(STEPS.length - 1, Math.floor(S.combo / 2));
    }
    S.lastDir = dir; S.lastPress = now;
    const step = STEPS[lvl]; S.stepMs = step;
    S.stepTxt = (dir < 0 ? '▼ ' : '▲ ') + stepLabel(step);
    S.cursor = Math.max(now - 30 * DAY, Math.min(now, S.cursor + dir * step));
    const nd = startOfDay(S.cursor);
    if (nd !== S.day) { S.day = nd; renderChips(); S.dayEvents = []; loadDayEvents(); }
    const want = step <= 1e4 ? 3 : step <= 6e4 ? 2 : step <= 3e5 ? 1 : 0;
    if (!S.userZoom && S.zoom !== want && (want > S.zoom || S.combo === 0)) { S.zoom = Math.max(S.zoom, want); renderChips(); TL.dirty = true; }
    renderTimeline(true); showPreview();
    clearTimeout(commitT); clearTimeout(prefT);
    // kurz Pause beim Spulen: Video für diese Stelle schon vorladen, damit es danach sofort läuft
    prefT = setTimeout(() => { if (S.scrubbing && S.src === 'unifi' && S.cam.protectId && S.protectOk) { const cs = Math.floor(S.cursor / CHUNK) * CHUNK; fetch(videoUrl(cs), { headers: { Range: 'bytes=0-1' } }).catch(() => {}); } }, 350);
    commitT = setTimeout(commitScrub, 900);
  }
  function commitScrub() {
    clearTimeout(commitT);
    if (!S.scrubbing) return;
    S.scrubbing = false; S.stepTxt = '';
    if (PV.shown) hold(PV.shown); // Vorschaubild im Vollbild stehen lassen, bis das Video läuft
    playAt(S.cursor);
  }

  function chipAction(id) {
    if (id === 'live') { S.day = startOfDay(Date.now()); renderChips(); loadDayEvents(); playLive(); }
    else if (id.startsWith('src_')) { S.src = id.slice(4); renderChips(); renderTimeline(); if (S.live) playLive(); else playAt(S.cursor); if (S.src === 'reolink') reolinkFiles(S.cam, S.day).then(() => renderTimeline()); }
    else if (id === 'events') { openEvents(S.cam); }
    else if (id === 'zoom') { S.zoom = (S.zoom + 1) % ZOOMS.length; S.userZoom = true; renderChips(); renderTimeline(); }
    else if (id === 'prev' || id === 'next') {
      const nd = S.day + (id === 'prev' ? -DAY : DAY);
      if (nd > startOfDay(Date.now())) return;
      const sameTime = (S.live ? Date.now() : S.cursor) - startOfDay(S.live ? Date.now() : S.cursor);
      S.day = nd; S.cursor = Math.min(nd + sameTime, Date.now());
      renderChips(); S.dayEvents = []; renderTimeline(); loadDayEvents();
      if (S.src === 'reolink') reolinkFiles(S.cam, S.day).then(() => renderTimeline());
      playAt(S.cursor);
    }
  }

  function oneKey(k, repeat) {
    const r = S.one.row;
    if (r === 'line') {
      if (k === 'up' || k === 'down') { scrub(k === 'up' ? 1 : -1, repeat); return; }
      if (k === 'left') {
        const L = evOrder();
        if (L.length) { const cur = S.live ? Date.now() : S.cursor; S.one.ev = L.find((e) => e.start <= cur) || L[L.length - 1]; S.one.row = 'cards'; S.peek = S.one.ev.start; renderTimeline(true); }
        else S.one.row = 'chips';
      }
      else if (k === 'ok') { if (S.scrubbing) commitScrub(); else if (S.live) { S.cursor = Date.now() - 60000; playAt(S.cursor); } else { if (vid.paused) vid.play().catch(() => {}); else vid.pause(); } return; }
    } else if (r === 'cards') {
      // Auswahl wandert durch alle Ereignisse, der Zeitstrahl gleitet mit
      const L = evOrder(); const i = L.indexOf(S.one.ev);
      const leave = () => { S.peek = null; renderTimeline(true); };
      if (k === 'up') { if (i > 0) S.one.ev = L[i - 1]; else { S.one.row = 'chips'; leave(); } }
      else if (k === 'down' && i < L.length - 1) S.one.ev = L[i + 1];
      else if (k === 'right') { S.one.row = 'line'; leave(); }
      else if (k === 'ok') { const e = S.one.ev; if (e) { if (e.src === 'reolink' && !(S.cam.protectId && S.protectOk) && S.src !== 'reolink') { S.src = 'reolink'; renderChips(); } S.one.row = 'line'; S.peek = null; playAt(e.start - 3000); } }
      if (S.one.row === 'cards' && S.one.ev) { S.peek = S.one.ev.start; renderTimeline(true); }
    } else if (r === 'chips') {
      const n = (S._chips || []).length;
      if (k === 'left' && S.one.chip > 0) S.one.chip--;
      else if (k === 'right' && S.one.chip < n - 1) S.one.chip++;
      else if (k === 'down') S.one.row = 'line';
      else if (k === 'ok') { const c = S._chips[S.one.chip]; if (c) chipAction(c.id); }
    }
    oneFocus();
  }

  // ------------------------------------------------------------------ Ereignis-Liste (alle Aufnahmen mit Vorschaubild)
  const EVF = [['all', 'Alle'], ['person', 'Person'], ['vehicle', 'Fahrzeug'], ['animal', 'Tier'], ['package', 'Paket'], ['ring', 'Klingeln'], ['motion', 'Bewegung']];
  const E = { list: [], days: 0, filter: 'all', cam: null, zone: 'grid', h: 0, i: 0, rows: [], loading: false, scroll: 0 };
  const durTxt = (e) => { const d = Math.max(1, Math.round((e.end - e.start) / 1000)); return Math.floor(d / 60) + ':' + pad(d % 60); };
  function openEvents(cam) {
    stopOvVideos();
    if (S.view === 'one') { stopVideo(); hideScrub(); $('one').hidden = true; }
    $('ov').hidden = true; $('evs').hidden = false; S.view = 'ev';
    E.cam = cam; E.filter = 'all'; E.zone = 'grid'; E.i = 0; E.h = 0; E.scroll = 0; E.list = []; E.days = 0;
    renderEvHead(); renderEvGrid(); loadMoreEvents();
  }
  function closeEvents() { $('evs').hidden = true; S.view = 'ov'; $('ov').hidden = false; renderOverview(); refreshOverviewEvents(); }
  async function loadMoreEvents() {
    if (E.loading || E.days >= 30) return;
    E.loading = true; $('evCount').textContent = 'lädt …';
    const now = Date.now(); const to = E.days ? startOfDay(now) - (E.days - 1) * DAY : now + 10000;
    const add = E.days ? 3 : 2; const from = startOfDay(now) - (E.days + add - 1) * DAY;
    const ev = await loadEvents(from, to, E.cam || undefined).catch(() => []);
    if (S.view !== 'ev') { E.loading = false; return; }
    const seen = new Set(E.list.map((e) => e.cam.key + e.start));
    ev.forEach((e) => { if (!seen.has(e.cam.key + e.start)) E.list.push(e); });
    E.list.sort((a, b) => b.start - a.start);
    E.days += add; E.loading = false;
    renderEvGrid();
  }
  const evShown = () => E.list.filter((e) => E.filter === 'all' || e.type === E.filter);
  function evChipDefs() {
    const d = EVF.map(([id, t]) => ({ id: 'f_' + id, t, dot: id === 'all' ? '' : TYPES[id][1], on: E.filter === id }));
    d.push({ id: 'cam', t: E.cam ? E.cam.name : 'Alle Kameras', on: !!E.cam });
    d.push({ id: 'cols', t: '', label: 'Spalten: ' + S.evCols });
    return d;
  }
  function renderEvHead() {
    const box = $('evChips'); box.innerHTML = '';
    evChipDefs().forEach((d) => { const c = el('div', 'chip' + (d.on ? ' on' : ''), (d.dot ? '<span class="dot" style="background:' + d.dot + '"></span>' : '') + esc(d.label || d.t)); c.dataset.id = d.id; box.appendChild(c); });
  }
  function evThumbUrl(e, w) { return e.src === 'unifi' && e.id ? P + '/p/thumb?w=' + w + '&id=' + encodeURIComponent(e.id) : e.thumb; }
  function renderEvGrid() {
    const body = $('evBody'); body.innerHTML = '';
    const cols = S.evCols; const W = 1792; const gap = cols >= 6 ? 20 : 24;
    const w = Math.floor((W - (cols - 1) * gap) / cols); const h = w; // quadratisch wie in der Protect-App
    body.style.setProperty('--w', w + 'px'); body.style.setProperty('--h', h + 'px'); body.style.setProperty('--gap', gap + 'px');
    body.className = 'c' + cols;
    const list = evShown(); E.shown = list; E.rows = []; E.tiles = [];
    let day = null, grid = null, row = null;
    const today = startOfDay(Date.now());
    list.forEach((e, idx) => {
      const d = startOfDay(e.start);
      if (d !== day) {
        day = d;
        const n = list.filter((x) => startOfDay(x.start) === d).length;
        body.appendChild(el('div', 'evDay', (d === today ? 'Heute' : d === today - DAY ? 'Gestern' : dayLabel(d)) + '<span>' + n + (n === 1 ? ' Ereignis' : ' Ereignisse') + '</span>'));
        grid = el('div', 'evGrid'); body.appendChild(grid); row = null;
      }
      if (!row || row.length === cols) { row = []; E.rows.push(row); }
      row.push(idx);
      const t = TYPES[e.type]; const src = e.both ? 'UniFi + Reolink' : e.src === 'reolink' ? 'Reolink' : 'UniFi';
      const full = evThumbUrl(e, Math.round(w * 1.4 * IMG_K));
      const tile = el('div', 'evt');
      // Protect liefert bei erkannten Personen/Fahrzeugen schon eine Nahaufnahme → dann das Gesamtbild klein in die Ecke.
      // Bei Bewegung/Klingeln (ohnehin Gesamtbild) und bei Reolink kein zusätzliches kleines Bild.
      const miniUrl = e.closeup && e.cam.protectId && S.protectOk ? P + '/p/snap?w=' + Math.round(w * 0.6 * IMG_K) + '&cam=' + e.cam.protectId + '&ts=' + Math.floor(e.start + 1500) : '';
      tile.innerHTML = '<div class="th"><img class="full" loading="lazy" src="' + full + '">' + (miniUrl ? '<div class="mini"><img loading="lazy" src="' + miniUrl + '"></div>' : '') +
        '<div class="badge" style="background:' + t[1] + '">' + t[0] + '</div><div class="srcb">' + src + '</div><div class="dur' + (miniUrl ? ' l' : '') + '">' + durTxt(e) + '</div></div>' +
        '<div class="cap"><span class="dot" style="background:' + t[1] + '"></span>' + t[0] + ' · ' + esc(e.cam.name) + '</div><div class="sub">' + hm(e.start) + ' Uhr · ' + src + '</div>';
      const mi = tile.querySelector('.mini img'); if (mi) mi.onerror = () => mi.parentNode.remove();
      grid.appendChild(tile); E.tiles.push(tile);
    });
    if (!list.length) body.appendChild(el('div', 'evEmpty', E.loading ? 'Ereignisse werden geladen …' : 'Keine Ereignisse in den letzten ' + E.days + ' Tagen.'));
    $('evCount').textContent = list.length + (list.length === 1 ? ' Ereignis' : ' Ereignisse') + (E.days ? ' · letzte ' + E.days + ' Tage' : '');
    if (E.i >= list.length) E.i = Math.max(0, list.length - 1);
    evFocus();
  }
  function evPos(i) { for (let r = 0; r < E.rows.length; r++) { const c = E.rows[r].indexOf(i); if (c >= 0) return [r, c]; } return [0, 0]; }
  function evFocus() {
    document.querySelectorAll('.f').forEach((x) => x.classList.remove('f'));
    if (E.zone === 'head') { const c = $('evChips').children[E.h]; if (c) c.classList.add('f'); E.scroll = 0; }
    else { const t = E.tiles && E.tiles[E.i]; if (t) { t.classList.add('f'); const top = t.offsetTop; const vh = 900; const r = evPos(E.i)[0]; const rowEl = E.tiles[E.rows[r][0]]; const rt = rowEl.offsetTop; if (top + t.offsetHeight - E.scroll > vh - 20) E.scroll = Math.max(0, rt - 30); if (top - E.scroll < 20) E.scroll = r === 0 ? 0 : Math.max(0, rt - 30); } }
    $('evBody').style.transform = 'translate3d(0,' + (-E.scroll) + 'px,0)';
  }
  function evKey(k) {
    if (E.zone === 'head') {
      const n = $('evChips').children.length;
      if (k === 'left' && E.h > 0) E.h--;
      else if (k === 'right' && E.h < n - 1) E.h++;
      else if (k === 'down' && E.shown.length) E.zone = 'grid';
      else if (k === 'ok') {
        const id = $('evChips').children[E.h].dataset.id;
        if (id.startsWith('f_')) E.filter = id.slice(2);
        else if (id === 'cols') { S.evCols = S.evCols === 6 ? 4 : S.evCols + 1; A.saveConfig(JSON.stringify({ camEvCols: S.evCols })); }
        else if (id === 'cam') {
          const i = E.cam ? S.cams.indexOf(E.cam) : -1; E.cam = i + 1 < S.cams.length ? S.cams[i + 1] : null;
          E.list = []; E.days = 0; E.i = 0; renderEvHead(); renderEvGrid(); loadMoreEvents(); return;
        }
        E.i = 0; renderEvHead(); renderEvGrid(); return;
      }
      evFocus(); return;
    }
    const [r, c] = evPos(E.i);
    if (k === 'left' && E.i > 0) E.i--;
    else if (k === 'right' && E.i < E.shown.length - 1) E.i++;
    else if (k === 'up') { if (r > 0) { const p = E.rows[r - 1]; E.i = p[Math.min(c, p.length - 1)]; } else E.zone = 'head'; }
    else if (k === 'down' && r < E.rows.length - 1) { const p = E.rows[r + 1]; E.i = p[Math.min(c, p.length - 1)]; }
    else if (k === 'ok') { const e = E.shown[E.i]; if (e) { S.fromEv = true; $('evs').hidden = true; openOne(e.cam, e.start - 3000, e.src); } return; }
    if (evPos(E.i)[0] >= E.rows.length - 2) loadMoreEvents();
    evFocus();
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
    if (S.view === 'ov') ovKey(k); else if (S.view === 'ev') evKey(k); else oneKey(k, e.repeat);
  });
  document.addEventListener('keyup', (e) => { if (KEYMAP[e.key] === 'left' || KEYMAP[e.key] === 'right') S.rep = 0; });

  window.camBack = function () {
    if (S.view === 'one') {
      if (S.one.row !== 'line') { S.one.row = 'line'; S.peek = null; renderTimeline(true); oneFocus(); return true; }
      if (S.scrubbing) { S.scrubbing = false; hideScrub(); playLive(); return true; }
      closeOne(); return true;
    }
    if (S.view === 'ev') { if (E.zone === 'head') { E.zone = 'grid'; evFocus(); } else closeEvents(); return true; }
    return false;
  };
  window.camPause = function () { stopVideo(); stopOvVideos(); clearInterval(snapTimer); };
  window.camResume = function () { startSnaps(); if (S.view === 'ov') startOvVideos(); if (S.view === 'one') { if (S.live) playLive(); else playAt(S.cursor); } };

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
    setInterval(() => { if (S.view === 'one' && S.live && !S.scrubbing) { S.cursor = Date.now(); renderTimeline(true); } }, 1000);
    // Zugriffsschlüssel der Kamerabilder erneuern sich in Home Assistant regelmäßig
    setInterval(() => { HA.listStates().then((l) => l.forEach((x) => { HA.states[x.entity_id] = x; })).catch(() => {}); }, 120000);
  }

  fit(); window.addEventListener('load', fit); setTimeout(fit, 300); setTimeout(fit, 1500);
  tick(); setInterval(tick, 10000);
  HA.onChange(() => { ovStatus(); if (HA.connected) start(); else if (!started) renderOverview(); });
  HA.configure([cfg.haUrl].concat(cfg.haUrlAlt || []), cfg.haToken, []);
  renderOverview(); ovStatus();
})();
