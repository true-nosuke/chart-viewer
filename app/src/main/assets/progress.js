/*
 * 進捗ボタン（ページ内オーバーレイ）
 *
 * sviewer.jp の全フレームに document-start で注入される。
 * - 紙面の問題アイコンを押すと位置をアプリに伝え、アプリがその問題のボタン（ピン）を作る。
 *   位置は「紙面（ページ画像・canvas 等）に対する相対座標」で持つので、ズーム・スクロールに追従する。
 * - ボタンを押すと ⭕🔺❌ のツールチップを出し、選ぶと日付と絵文字をボタンに表示する。
 * - 記録は「教材名|番号|小問」単位。紙面でも問題個別ページでも、同じ番号なら同じ記録を表示する。
 *
 * 重くしないための決まり:
 * - 要素探し（refreshAnchors / scanCodes）は、ページの中身が変わったときだけ行う。毎フレームはしない。
 * - 毎フレームの処理（frame）は、今のページに出ている記録だけを対象にし、位置の読み取り→書き込みの順にまとめる。
 * - 紙面が動いていない間は確認の間隔をあけ、裏のタブでは止める（アプリから {t:'active'} で知らせる）。
 *
 * 失敗しても公式の表示・操作には影響しないよう、すべて try/catch とフォールバックで包む。
 */
(function () {
  if (window.__cvProgress) return;
  window.__cvProgress = true;

  var S = { pins: [], rec: {}, subs: {}, today: '' };
  var vnodes = {};         // code -> { el, target }（ページ内リンクから見つけた問題。保存はしない）
  var CODE_RE = /\d{2}MH[A-Za-z]+\d*[A-Za-z]\d{3}/;
  var nodes = {};          // pinId -> { el, pin, anchor, w, h, tf, disp }
  var layer = null, tip = null, tipFor = null;
  var active = true;       // このタブが表示されているか
  var lastState = '';      // 直前に受け取った状態（同じなら作り直さない）
  var lastTapNote = 'まだ押していない';

  var CSS =
    '#cv-layer .cv-pin{position:fixed;left:0;top:0;display:flex;gap:3px;pointer-events:auto;will-change:transform}' +
    // アイコンの下に出す記録は、小問ごとに縦に並べる
    '#cv-layer .cv-pin.cv-col{flex-direction:column;align-items:center}' +
    '#cv-layer .cv-chip{font:600 12px/1.25 -apple-system,"Noto Sans JP",sans-serif;background:rgba(255,255,255,.95);' +
    'color:#0d2a5c;border:1.5px solid #1E4FA3;border-radius:11px;padding:2px 7px;white-space:nowrap;' +
    'box-shadow:0 1px 3px rgba(0,0,0,.25);user-select:none;-webkit-user-select:none}' +
    '#cv-layer .cv-pin{touch-action:none}' +
    '#cv-layer .cv-pin.cv-drag{opacity:.85;filter:drop-shadow(0 4px 8px rgba(0,0,0,.35))}' +
    '#cv-layer .cv-pin.cv-drag .cv-chip{border-color:#ff9800;transform:scale(1.08)}' +
    '#cv-layer .cv-chip .cv-d{font-weight:400;color:#556;margin-left:3px;font-size:11px}' +
    '#cv-layer .cv-tip{position:fixed;left:0;top:0;pointer-events:auto;background:#fff;border-radius:14px;' +
    'box-shadow:0 4px 18px rgba(0,0,0,.32);padding:6px;display:flex;flex-direction:column;gap:4px}' +
    '#cv-layer .cv-row{display:flex;gap:4px;align-items:center}' +
    '#cv-layer .cv-tip button{font-size:26px;line-height:1;border:0;background:#f1f4fa;border-radius:10px;' +
    'padding:8px 10px;color:#223}' +
    '#cv-layer .cv-tip button.cv-s{font-size:16px;padding:10px 10px}' +
    '#cv-layer .cv-hist{font:12px sans-serif;color:#445;padding:0 4px 2px}';

  // ---------------- 通信 ----------------

  function bridge() { return window.cvBridge; }
  function send(o) { try { var b = bridge(); if (b) b.postMessage(JSON.stringify(o)); } catch (e) {} }

  function onMessage(ev) {
    var m;
    try { m = JSON.parse(ev.data); } catch (e) { return; }
    if (m.t === 'state') {
      if (ev.data === lastState) return;
      lastState = ev.data;
      S.pins = m.pins || []; S.rec = m.records || {}; S.subs = m.subs || {}; S.today = m.today || '';
      rebuild();
    } else if (m.t === 'active') {
      active = !!m.on;
      if (active) { markDirty(); wake(); } else closeTip();
    } else if (m.t === 'diag') {
      var d; try { d = diag(); } catch (e) { d = { error: String(e) }; }
      send({ t: 'diag', data: d });
    }
  }

  // ---------------- URL ----------------

  function cleanUrl() {
    try {
      var u = new URL(location.href);
      u.searchParams.delete('code'); u.searchParams.delete('state');
      return u.toString();
    } catch (e) { return location.href; }
  }
  function pageKey() {
    try { var u = new URL(cleanUrl()); return u.pathname + u.search + u.hash; } catch (e) { return ''; }
  }

  // ---------------- アンカー（ピンを紐づける要素） ----------------

  function srcPath(s) {
    if (!s || /^(data|blob):/.test(s)) return '';
    try { return new URL(s, location.href).pathname; } catch (e) { return ''; }
  }
  function bgOf(el, computed) {
    var b = (el.style && el.style.backgroundImage) || '';
    if (!b && computed) { try { b = getComputedStyle(el).backgroundImage || ''; } catch (e) {} }
    var m = b.match(/url\(["']?(.*?)["']?\)/);
    return m ? m[1] : '';
  }
  function mediaSrc(el, computed) {
    return el.currentSrc || el.src || (el.getAttribute && el.getAttribute('href')) || bgOf(el, computed);
  }
  var PAGE_ATTRS = ['data-page', 'data-page-no', 'data-pageno', 'data-page-index', 'data-index', 'aria-label'];

  function describe(el) {
    var d = { tag: el.tagName.toLowerCase() };
    var sp = srcPath(mediaSrc(el, true));
    if (sp) d.src = sp;
    outer:
    for (var p = el; p && p.getAttribute && p !== document.body; p = p.parentElement) {
      for (var i = 0; i < PAGE_ATTRS.length; i++) {
        var v = p.getAttribute(PAGE_ATTRS[i]);
        if (v && /\d/.test(v)) { d.attr = PAGE_ATTRS[i]; d.val = v; break outer; }
      }
    }
    d.idx = Array.prototype.indexOf.call(document.getElementsByTagName(el.tagName), el);
    return d;
  }

  /**
   * その点に重なっている一番大きい画像・canvas（＝紙面）。
   * 紙面の画像は pointer-events:none のことがあり elementsFromPoint に出てこないので、位置の重なりで探す。
   * 小さいアイコン（exclude や 80px 未満）は紙面とみなさない。
   */
  function largestMediaAt(x, y, exclude) {
    var best = null, area = 0;
    var list = document.querySelectorAll('img,canvas,svg,video,[style*="background-image"]');
    for (var i = 0; i < list.length; i++) {
      var e = list[i];
      if (e === exclude || (e.closest && e.closest('#cv-layer'))) continue;
      var r = e.getBoundingClientRect();
      if (r.width < 80 || r.height < 80) continue;
      if (x < r.left || x > r.right || y < r.top || y > r.bottom) continue;
      var a = r.width * r.height;
      if (a > area) { area = a; best = e; }
    }
    return best;
  }

  /**
   * 全部の記録について、紐づく紙面の要素を探し直す。
   * 画像のアドレスの一覧は1回だけ作って使い回す（記録の数だけページ全体を探さない）。
   */
  function refreshAnchors() {
    var key = pageKey(), bySrc = {}, lists = {};
    function listOf(tag) { return lists[tag] || (lists[tag] = document.getElementsByTagName(tag)); }
    function srcMap(tag) {
      if (bySrc[tag]) return bySrc[tag];
      var m = bySrc[tag] = Object.create(null), list = listOf(tag), computed = list.length < 400;
      for (var i = 0; i < list.length; i++) {
        var sp = srcPath(mediaSrc(list[i], computed));
        if (sp && !m[sp]) m[sp] = list[i];
      }
      return m;
    }
    for (var k in nodes) nodes[k].anchor = findAnchor(nodes[k].pin, key, listOf, srcMap);
  }

  function findAnchor(p, key, listOf, srcMap) {
    var d = p.anchor || {}, tag = d.tag || 'div';
    if (d.src) {
      // 画像のアドレスが変わる紙面（解像度違いなど）でも、同じページなら同じ順番の要素を使う
      return srcMap(tag)[d.src] || (p.page === key && listOf(tag)[d.idx]) || null;
    }
    if (d.attr) {
      var c = document.querySelectorAll('[' + d.attr + ']');
      for (var i = 0; i < c.length; i++) {
        if (c[i].getAttribute(d.attr) === d.val) {
          if (c[i].tagName.toLowerCase() === tag) return c[i];
          var inner = c[i].getElementsByTagName(tag);
          if (inner.length) return inner[0];
        }
      }
      return null;
    }
    return p.page === key ? listOf(tag)[d.idx] || null : null;
  }

  // ---------------- 描画 ----------------

  function ensureLayer() {
    if (layer && layer.isConnected) return layer;
    var root = document.body || document.documentElement;
    if (!root) return null;
    layer = document.createElement('div');
    layer.id = 'cv-layer';
    layer.style.cssText = 'position:fixed;left:0;top:0;width:0;height:0;overflow:visible;' +
      'z-index:2147483646;pointer-events:none;';
    var st = document.createElement('style');
    st.textContent = CSS;
    layer.appendChild(st);
    root.appendChild(layer);
    for (var k in nodes) layer.appendChild(nodes[k].el);
    for (var c in vnodes) layer.appendChild(vnodes[c].el);
    return layer;
  }

  // チップ（小問ごとのボタン）の記録ID と表示名はアプリ側が決めて渡す
  function chipsOf(p) { return p.chips && p.chips.length ? p.chips : []; }

  function newNode() {
    var el = document.createElement('div');
    el.className = 'cv-pin cv-col';
    el.style.display = 'none';
    layer.appendChild(el);
    return { el: el, anchor: null, w: 0, h: 0, tf: '', disp: 'none', sig: '' };
  }

  /** ボタンの中身を作る。前と同じ内容なら何もしない */
  function fillChips(n, pinId, chips) {
    var sig = JSON.stringify(chips.map(function (ch) { return [ch.id, ch.label, (S.rec[ch.id] || [])[0]]; }));
    if (sig === n.sig) return;
    n.sig = sig; n.w = 0;
    n.el.textContent = '';
    chips.forEach(function (ch) {
      var e = (S.rec[ch.id] || [])[0];
      var c = document.createElement('span');
      c.className = 'cv-chip';
      c.dataset.act = 'chip'; c.dataset.pin = pinId; c.dataset.rid = ch.id; c.dataset.label = ch.label;
      c.appendChild(document.createTextNode((ch.label ? ch.label + ' ' : '') + (e ? e.m : '＋')));
      if (e) {
        var d = document.createElement('span');
        d.className = 'cv-d'; d.textContent = e.d;
        c.appendChild(d);
      }
      n.el.appendChild(c);
    });
  }

  function rebuild() {
    if (!ensureLayer()) return;
    var keep = {};
    S.pins.forEach(function (p) {
      keep[p.id] = 1;
      var n = nodes[p.id] || (nodes[p.id] = newNode());
      n.pin = p;
      var al = p.anchor && p.anchor.align;
      n.el.classList.toggle('cv-col', al === 'below' || al === 'right');
      fillChips(n, p.id, chipsOf(p));
    });
    Object.keys(nodes).forEach(function (k) {
      if (!keep[k]) { nodes[k].el.remove(); delete nodes[k]; }
    });
    Object.keys(vnodes).forEach(function (c) { fillVirtual(vnodes[c], c); });
    closeTip();
    markDirty();
    wake();
  }

  function setDisp(n, disp) {
    if (n.disp !== disp) { n.disp = disp; n.el.style.display = disp; }
  }

  /** 1コマ分の位置合わせ。動いた記録があれば true */
  function place() {
    var jobs = [], rects = [], els = [], moved = false, k, n, i;
    function rectOf(el) { // 同じ紙面の位置は1回だけ読む
      var j = els.indexOf(el);
      if (j < 0) { j = els.length; els.push(el); rects.push(el.getBoundingClientRect()); }
      return rects[j];
    }
    // --- 読み取り ---
    for (k in nodes) {
      n = nodes[k];
      if (drag && drag.n === n) continue; // 動かしている最中は指に追従させる
      var a = n.anchor, job = null;
      if (a && a.isConnected) {
        var r = rectOf(a);
        if (r.width > 20 && r.height > 20) {
          var x = r.left + n.pin.x * r.width, y = r.top + n.pin.y * r.height;
          if (x > -60 && y > -30 && x < innerWidth + 400 && y < innerHeight + 10) {
            job = { n: n, x: x, y: y, al: n.pin.anchor && n.pin.anchor.align };
          }
        }
      }
      if (job) jobs.push(job); else setDisp(n, 'none');
    }
    for (k in vnodes) {
      n = vnodes[k];
      var tr = n.target.isConnected ? n.target.getBoundingClientRect() : null;
      if (tr && tr.width > 0 && tr.bottom > 0 && tr.top < innerHeight) {
        jobs.push({ n: n, x: tr.left + tr.width / 2, y: tr.bottom, al: 'below' });
      } else setDisp(n, 'none');
    }
    // --- ボタンの大きさは中身が変わったときだけ測る ---
    var measure = jobs.filter(function (j) { return !j.n.w; });
    measure.forEach(function (j) { setDisp(j.n, 'flex'); });
    measure.forEach(function (j) { j.n.w = j.n.el.offsetWidth; j.n.h = j.n.el.offsetHeight; });
    // --- 書き込み（変わったものだけ） ---
    for (i = 0; i < jobs.length; i++) {
      var q = jobs[i], tx, ty;
      n = q.n;
      if (q.al === 'below') {
        // 問題アイコンの真下に、中央をそろえて置く
        tx = q.x - n.w / 2; ty = q.y + 2;
      } else if (q.al === 'right') {
        // 以前の版で覚えたボタン（アイコンの左端・縦中央）も、アイコンの下に出す
        tx = q.x + 12 - n.w / 2; ty = q.y + 14;
      } else {
        tx = q.x; ty = q.y - n.h / 2;
      }
      var tf = 'translate(' + Math.round(tx) + 'px,' + Math.round(ty) + 'px)';
      if (tf !== n.tf) { n.tf = tf; n.el.style.transform = tf; moved = true; }
      setDisp(n, 'flex');
    }
    if (tip) positionTip();
    visible = jobs.length;
    return moved;
  }

  // ---------------- いつ動かすか ----------------

  var dirty = true, dirtyTimer = 0, lastRefresh = 0;
  var frameId = 0, idleTimer = 0, awakeUntil = 0, visible = 0;

  /** ページの中身が変わった。続けて変わってもまとめて1回だけ探し直す */
  function markDirty() {
    dirty = true;
    if (!active || dirtyTimer) return;
    dirtyTimer = setTimeout(function () {
      dirtyTimer = 0;
      if (dirty && active) refresh();
    }, Math.max(0, 150 - (Date.now() - lastRefresh)));
  }

  function refresh() {
    dirty = false; lastRefresh = Date.now();
    try { refreshAnchors(); } catch (e) {}
    wake();
  }

  /** しばらくの間、毎フレーム位置を合わせる（操作中・ページが動いている間） */
  function wake() {
    awakeUntil = Date.now() + 700;
    if (idleTimer) { clearTimeout(idleTimer); idleTimer = 0; }
    if (!frameId && active) frameId = requestAnimationFrame(frame);
  }

  function frame() {
    frameId = 0;
    if (!active) return;
    var moved = false;
    try { moved = place(); } catch (e) {}
    if (moved || drag) awakeUntil = Date.now() + 700;
    if (Date.now() < awakeUntil) frameId = requestAnimationFrame(frame);
    // 止まっている間は 0.1 秒おきに見るだけ。記録が出ていないページでは、次に何か変わるまで止める
    else if (visible) idleTimer = setTimeout(function () { idleTimer = 0; if (!frameId) frameId = requestAnimationFrame(frame); }, 100);
  }

  // ---------------- ツールチップ ----------------

  function button(text, act, val, cls) {
    var b = document.createElement('button');
    b.textContent = text; b.dataset.act = act; b.dataset.val = val || '';
    if (cls) b.className = cls;
    return b;
  }

  function openTip(chip, p, rid, label) {
    closeTip();
    tip = document.createElement('div');
    tip.className = 'cv-tip';
    tipFor = { chip: chip, p: p, rid: rid, label: label };
    var row = document.createElement('div');
    row.className = 'cv-row';
    ['⭕', '🔺', '❌'].forEach(function (m) { row.appendChild(button(m, 'mark', m)); });
    row.appendChild(button('↩', 'undo', '', 'cv-s'));
    row.appendChild(button('問', 'open', '', 'cv-s'));
    if (!p.virtual) row.appendChild(button('⋯', 'edit', '', 'cv-s'));
    tip.appendChild(row);
    var h = S.rec[rid] || [];
    var hd = document.createElement('div');
    hd.className = 'cv-hist';
    hd.textContent = (p.title || '') + ' ' + label +
      (h.length ? '　' + h.slice(0, 5).map(function (e) { return e.m + e.d; }).join(' ') : '');
    tip.appendChild(hd);
    layer.appendChild(tip);
    positionTip();
  }

  function positionTip() {
    if (!tip || !tipFor) return;
    if (!tipFor.chip.isConnected) { closeTip(); return; }
    var r = tipFor.chip.getBoundingClientRect();
    var w = tip.offsetWidth, h = tip.offsetHeight;
    var top = r.top - h - 6;
    if (top < 4) top = r.bottom + 6;
    var left = Math.max(4, Math.min(innerWidth - w - 4, r.left + r.width / 2 - w / 2));
    tip.style.transform = 'translate(' + Math.round(left) + 'px,' + Math.round(top) + 'px)';
  }

  function closeTip() {
    if (tip) tip.remove();
    tip = null; tipFor = null;
  }

  function findPin(id) {
    for (var i = 0; i < S.pins.length; i++) if (S.pins[i].id === id) return S.pins[i];
    return null;
  }

  function onUiClick(target) {
    var el = target.closest && target.closest('[data-act]');
    if (!el) return;
    var act = el.dataset.act;
    if (act === 'chip') {
      var pid0 = el.dataset.pin || '';
      var p = pid0.indexOf('v:') === 0 ? { id: pid0, code: pid0.slice(2), title: '', virtual: true } : findPin(pid0);
      if (p) openTip(el, p, el.dataset.rid, el.dataset.label);
      return;
    }
    if (!tipFor) return;
    var tp = tipFor.p, id = tipFor.rid;
    if (act === 'mark') {
      var mark = el.dataset.val;
      S.rec[id] = [{ d: S.today, m: mark }].concat((S.rec[id] || []).filter(function (e) { return e.d !== S.today; }));
      send({ t: 'mark', id: id, pinId: tp.id, code: tp.code || '', mark: mark });
      rebuild();
    } else if (act === 'open') {
      send({ t: 'openSlide', pinId: tp.id, code: tp.code || '' });
      closeTip();
    } else if (act === 'undo') {
      send({ t: 'undo', id: id });
      closeTip();
    } else if (act === 'edit') {
      send({ t: 'pinEdit', pinId: tp.id });
      closeTip();
    }
  }

  // ---------------- 長押しで記録の位置を動かす ----------------

  function point(ev) {
    if (ev.changedTouches && ev.changedTouches.length) {
      return { x: ev.changedTouches[0].clientX, y: ev.changedTouches[0].clientY };
    }
    if (typeof ev.clientX === 'number') return { x: ev.clientX, y: ev.clientY };
    return null;
  }

  var drag = null, press = null, suppressClickUntil = 0;

  function nodeOfChip(t) {
    var chip = t.closest && t.closest('.cv-chip');
    if (!chip) return null;
    var id = chip.dataset.pin || '';
    return id.indexOf('v:') === 0 ? null : nodes[id] || null; // ページ内リンクから出した記録は動かせない
  }

  function startDrag(n, p) {
    closeTip();
    var r = n.el.getBoundingClientRect();
    drag = { n: n, dx: p.x - r.left, dy: p.y - r.top };
    n.el.classList.add('cv-drag');
  }

  function moveDrag(p) {
    drag.n.el.style.transform = drag.n.tf = 'translate(' + Math.round(p.x - drag.dx) + 'px,' + Math.round(p.y - drag.dy) + 'px)';
  }

  /** 置いた位置を「紙面に対する、記録の上端中央」に直して保存する（以後はアイコンの下と同じ置き方） */
  function endDrag() {
    var n = drag.n;
    drag = null;
    n.el.classList.remove('cv-drag');
    var a = n.anchor;
    if (!a) return;
    var ar = a.getBoundingClientRect(), r = n.el.getBoundingClientRect();
    if (ar.width < 1 || ar.height < 1) return;
    var x = (r.left + r.width / 2 - ar.left) / ar.width, y = (r.top - 2 - ar.top) / ar.height;
    n.pin.x = x; n.pin.y = y;
    n.pin.anchor = n.pin.anchor || {};
    n.pin.anchor.align = 'below';
    n.el.classList.add('cv-col');
    n.w = 0;
    wake();
    send({ t: 'pinMove', pinId: n.pin.id, x: x, y: y });
  }

  window.addEventListener('pointermove', function (ev) {
    try {
      var p = point(ev);
      if (!p) return;
      if (ev.buttons || ev.pointerType === 'touch') wake(); // 指で紙面を動かしている
      if (drag) { moveDrag(p); ev.stopImmediatePropagation(); if (ev.cancelable) ev.preventDefault(); return; }
      if (press && Math.abs(p.x - press.x) + Math.abs(p.y - press.y) > 10) { clearTimeout(press.timer); press = null; }
    } catch (e) {}
  }, { capture: true, passive: false });
  window.addEventListener('touchmove', function (ev) {
    if (drag) { ev.stopImmediatePropagation(); if (ev.cancelable) ev.preventDefault(); }
  }, { capture: true, passive: false });
  window.addEventListener('pointercancel', function () {
    if (press) { clearTimeout(press.timer); press = null; }
    if (drag) endDrag();
  }, true);

  // ページ側より先に受け取るため、document-start で window の capture に登録する
  ['pointerdown', 'pointerup', 'touchstart', 'touchend', 'mousedown', 'mouseup', 'click', 'dblclick', 'contextmenu']
    .forEach(function (type) {
      window.addEventListener(type, function (ev) {
        try {
          var t = ev.target;
          wake();
          if (drag && (type === 'pointerup' || type === 'touchend' || type === 'mouseup')) {
            ev.stopImmediatePropagation();
            if (type === 'pointerup' || !('PointerEvent' in window)) { endDrag(); suppressClickUntil = Date.now() + 600; }
            return;
          }
          if (t && t.closest && t.closest('#cv-layer')) {
            ev.stopImmediatePropagation();
            if (type === 'pointerdown') {
              var n0 = nodeOfChip(t), p0d = point(ev);
              if (n0 && p0d) {
                press = { x: p0d.x, y: p0d.y };
                press.timer = setTimeout(function () { if (press) { startDrag(n0, press); press = null; } }, 450);
              }
            } else if (type === 'pointerup') {
              if (press) { clearTimeout(press.timer); press = null; }
            } else if (type === 'contextmenu') {
              if (ev.cancelable) ev.preventDefault(); // 長押しメニューを出さない
            } else if (type === 'click') {
              ev.preventDefault();
              if (Date.now() < suppressClickUntil) return; // 動かし終えた直後のタップは無視
              onUiClick(t);
            }
            return;
          }
          if (type === 'pointerdown') {
            if (tip) closeTip();
            // 公式は押した瞬間にスライドを開くことがあるので、指を離すのを待たずに位置を送る
            var p0 = point(ev);
            if (p0) reportTapAt(ev, p0.x, p0.y);
          }
        } catch (e) {}
      }, { capture: true, passive: false });
    });

  // ---------------- 問題アイコンの自動検出・学習 ----------------

  function subsFor(code) {
    var n = S.subs[code] || 0, out = [];
    if (n >= 2) { for (var i = 1; i <= n; i++) out.push('(' + i + ')'); } else out.push('');
    return out;
  }

  function fillVirtual(v, code) {
    fillChips(v, 'v:' + code, subsFor(code).map(function (sub) { return { id: code + sub, label: sub }; }));
  }

  /** ページ内のリンク・属性に問題コードがあれば、その要素の下に記録を出す（保存済みのボタンがある問題は除く） */
  function scanCodes() {
    if (!ensureLayer()) return;
    var pinned = {};
    S.pins.forEach(function (p) { if (p.code) pinned[p.code] = 1; });
    var found = {};
    var els = document.querySelectorAll('a[href],[onclick],[data-code],[data-id],[data-page],[data-href],[data-url]');
    for (var i = 0; i < els.length && i < 3000; i++) {
      var e = els[i];
      if (e.closest('#cv-layer')) continue;
      var m = null;
      for (var j = 0; j < e.attributes.length && !m; j++) m = String(e.attributes[j].value).match(CODE_RE);
      if (!m || pinned[m[0]] || found[m[0]]) continue;
      found[m[0]] = 1;
      var v = vnodes[m[0]];
      if (!v) {
        v = vnodes[m[0]] = newNode();
        fillVirtual(v, m[0]);
        wake();
      }
      v.target = e;
    }
    Object.keys(vnodes).forEach(function (c) {
      if (!found[c]) { vnodes[c].el.remove(); delete vnodes[c]; }
    });
  }

  /**
   * ページを押したとき、押した位置をアプリに伝える。直後にスライドが開いたら、その問題のボタンとして覚える。
   * 紙面に対する相対位置で送り、記録はアイコンの真下に出す。
   */
  function reportTapAt(ev, x, y) {
    var t = ev.target;
    var a = largestMediaAt(x, y, null);
    if (!a) { lastTapNote = '押した場所の下に紙面（canvas/画像）が見つからない（' + (t && t.tagName) + '）'; return; }
    var ar = a.getBoundingClientRect();
    if (ar.width < 80 || ar.height < 80) { lastTapNote = '下の紙面が小さすぎる'; return; }
    // 記録はアイコンの真下に出す。押したのが小さな要素ならその中心と下端、分からなければ押した点の約14px下
    var cx = x, bottom = y + 14;
    if (t && t !== a && t.getBoundingClientRect) {
      var r = t.getBoundingClientRect();
      if (r.width > 0 && r.width <= 160 && r.height <= 160) { cx = r.left + r.width / 2; bottom = r.bottom; }
    }
    var d = describe(a);
    d.align = 'below';
    lastTapNote = '送信: ' + a.tagName + ' ' + Math.round(ar.width) + 'x' + Math.round(ar.height) +
      ' の (' + Math.round(x - ar.left) + ',' + Math.round(y - ar.top) + ')';
    send({
      t: 'tap', url: cleanUrl(), page: pageKey(), anchor: d,
      x: (cx - ar.left) / ar.width, y: (bottom - ar.top) / ar.height
    });
  }

  // ---------------- 診断（なぜ表示されないかを調べる） ----------------

  function diag() {
    var media = Array.prototype.slice.call(document.querySelectorAll('img,canvas,svg,video'))
      .map(function (e) { var r = e.getBoundingClientRect(); return { e: e, a: r.width * r.height, r: r }; })
      .filter(function (x) { return x.a > 10000; })
      .sort(function (a, b) { return b.a - a.a; }).slice(0, 4)
      .map(function (x) {
        var s = mediaSrc(x.e, false) || '';
        return x.e.tagName + ' ' + Math.round(x.r.width) + 'x' + Math.round(x.r.height) + ' ' +
          (/^blob:/.test(s) ? 'blob' : /^data:/.test(s) ? 'data' : srcPath(s));
      });
    var shown = 0, found = 0;
    for (var k in nodes) { if (nodes[k].anchor) found++; if (nodes[k].el.style.display !== 'none') shown++; }
    return {
      url: location.pathname + location.hash, frame: window === window.top ? 'top' : 'iframe',
      pins: S.pins.length, anchorFound: found, shown: shown, linkChips: Object.keys(vnodes).length,
      iframes: document.getElementsByTagName('iframe').length, media: media, lastTap: lastTapNote
    };
  }

  // ---------------- 起動 ----------------

  function start() {
    try {
      var b = bridge();
      if (!b) return;
      b.onmessage = onMessage;
      ensureLayer();
      send({ t: 'hello', url: cleanUrl() });
      window.addEventListener('load', function () { send({ t: 'hello', url: cleanUrl() }); });
      ['scroll', 'resize', 'wheel', 'touchmove'].forEach(function (type) {
        window.addEventListener(type, wake, { capture: true, passive: true });
      });
      var scanDirty = true, lastScan = 0;
      // 画像の差し替え・要素の追加削除だけを見る（自分が出した記録の変化は無視）
      new MutationObserver(function (list) {
        for (var i = 0; i < list.length; i++) {
          var t = list[i].target;
          if (layer && (t === layer || layer.contains(t))) continue;
          scanDirty = true; markDirty(); wake();
          return;
        }
      }).observe(document.documentElement, { subtree: true, childList: true, attributes: true, attributeFilter: ['src', 'href'] });
      var lastHref = location.href;
      setInterval(function () {
        if (!active) return;
        if (location.href !== lastHref) { lastHref = location.href; scanDirty = true; markDirty(); }
        if (layer && !layer.isConnected) { layer = null; ensureLayer(); markDirty(); }
        var now = Date.now();
        // 見落としに備え、変化がなくても 5 秒に1回は探し直す
        if (scanDirty || now - lastScan > 5000) { scanDirty = false; lastScan = now; scanCodes(); markDirty(); }
      }, 1000);
      markDirty();
    } catch (e) {}
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start);
  else start();
})();
