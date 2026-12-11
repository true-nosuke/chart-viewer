/*
 * 進捗ボタン（ページ内オーバーレイ）
 *
 * sviewer.jp の全フレームに document-start で注入される。
 * - アプリ側で「進捗ボタンを置く」モードにして紙面をタップすると、その位置にボタン（ピン）を作る。
 *   位置は「タップした要素（ページ画像・canvas 等）に対する相対座標」で持つので、ズーム・スクロールに追従する。
 * - ボタンを押すと ⭕🔺❌ のツールチップを出し、選ぶと日付と絵文字をボタンに表示する。
 * - 記録は「教材名|番号|小問」単位。紙面でも問題個別ページでも、同じ番号なら同じ記録を表示する。
 * 失敗しても公式の表示・操作には影響しないよう、すべて try/catch とフォールバックで包む。
 */
(function () {
  if (window.__cvProgress) return;
  window.__cvProgress = true;

  var S = { pins: [], rec: {}, pinMode: false, today: '' };
  var nodes = {};          // pinId -> { el, pin, anchor, at }
  var layer = null, tip = null, tipFor = null;
  var down = null, lastPlace = 0;

  var CSS =
    '#cv-layer .cv-pin{position:fixed;left:0;top:0;display:flex;gap:3px;pointer-events:auto;will-change:transform}' +
    '#cv-layer .cv-chip{font:600 12px/1.25 -apple-system,"Noto Sans JP",sans-serif;background:rgba(255,255,255,.95);' +
    'color:#0d2a5c;border:1.5px solid #1E4FA3;border-radius:11px;padding:2px 7px;white-space:nowrap;' +
    'box-shadow:0 1px 3px rgba(0,0,0,.25);user-select:none;-webkit-user-select:none}' +
    '#cv-layer .cv-chip .cv-d{font-weight:400;color:#556;margin-left:3px;font-size:11px}' +
    '#cv-layer .cv-tip{position:fixed;left:0;top:0;pointer-events:auto;background:#fff;border-radius:14px;' +
    'box-shadow:0 4px 18px rgba(0,0,0,.32);padding:6px;display:flex;flex-direction:column;gap:4px}' +
    '#cv-layer .cv-row{display:flex;gap:4px;align-items:center}' +
    '#cv-layer .cv-tip button{font-size:26px;line-height:1;border:0;background:#f1f4fa;border-radius:10px;' +
    'padding:8px 10px;color:#223}' +
    '#cv-layer .cv-tip button.cv-s{font-size:16px;padding:10px 10px}' +
    '#cv-layer .cv-hist{font:12px sans-serif;color:#445;padding:0 4px 2px}' +
    '#cv-layer .cv-flash{position:fixed;width:28px;height:28px;margin:-14px 0 0 -14px;border-radius:50%;' +
    'border:3px solid #1E4FA3;pointer-events:none}';

  // ---------------- 通信 ----------------

  function bridge() { return window.cvBridge; }
  function send(o) { try { var b = bridge(); if (b) b.postMessage(JSON.stringify(o)); } catch (e) {} }

  function onMessage(ev) {
    var m;
    try { m = JSON.parse(ev.data); } catch (e) { return; }
    if (m.t === 'state') {
      S.pins = m.pins || []; S.rec = m.records || {}; S.pinMode = !!m.pinMode; S.today = m.today || '';
      rebuild();
    } else if (m.t === 'mode') {
      S.pinMode = !!m.pinMode;
    } else if (m.t === 'dump') {
      var d; try { d = dump(); } catch (e) { d = { error: String(e) }; }
      send({ t: 'dump', data: d });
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

  function anchorAt(x, y) {
    var els = document.elementsFromPoint(x, y) || [];
    var i, e;
    for (i = 0; i < els.length; i++) {
      e = els[i];
      if (e.closest && e.closest('#cv-layer')) continue;
      var t = e.tagName;
      if (t === 'IMG' || t === 'CANVAS' || t === 'svg' || t === 'SVG' || t === 'VIDEO' || bgOf(e, true)) return e;
    }
    for (i = 0; i < els.length; i++) {
      e = els[i];
      if (e === document.documentElement || e === document.body) continue;
      if (e.closest && e.closest('#cv-layer')) continue;
      return e;
    }
    return document.documentElement;
  }

  function findAnchor(p) {
    var d = p.anchor || {};
    var list = document.getElementsByTagName(d.tag || 'div');
    var i, e;
    if (d.src) {
      var computed = list.length < 400;
      for (i = 0; i < list.length; i++) {
        e = list[i];
        if (srcPath(mediaSrc(e, computed)) === d.src) return e;
      }
      return null;
    }
    if (d.attr) {
      var c = document.querySelectorAll('[' + d.attr + ']');
      for (i = 0; i < c.length; i++) {
        if (c[i].getAttribute(d.attr) === d.val) {
          if (c[i].tagName.toLowerCase() === d.tag) return c[i];
          var inner = c[i].getElementsByTagName(d.tag);
          if (inner.length) return inner[0];
        }
      }
      return null;
    }
    if (p.page !== pageKey()) return null;
    return list[d.idx] || null;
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
    return layer;
  }

  function pid(p, sub) { return p.material + '|' + p.number + '|' + sub; }

  function chipLabel(p, sub, i) {
    if (!sub) return p.number;
    return i === 0 ? p.number + sub : sub;
  }

  function rebuild() {
    if (!ensureLayer()) return;
    var keep = {};
    S.pins.forEach(function (p) {
      keep[p.id] = 1;
      var n = nodes[p.id];
      if (!n) {
        n = nodes[p.id] = { el: document.createElement('div'), anchor: null, at: 0 };
        n.el.className = 'cv-pin';
        n.el.style.display = 'none';
        layer.appendChild(n.el);
      }
      n.pin = p; n.at = 0;
      n.el.textContent = '';
      (p.subs && p.subs.length ? p.subs : ['']).forEach(function (sub, i) {
        var e = (S.rec[pid(p, sub)] || [])[0];
        var c = document.createElement('span');
        c.className = 'cv-chip';
        c.dataset.act = 'chip'; c.dataset.pin = p.id; c.dataset.sub = sub;
        c.appendChild(document.createTextNode(chipLabel(p, sub, i) + ' ' + (e ? e.m : '＋')));
        if (e) {
          var d = document.createElement('span');
          d.className = 'cv-d'; d.textContent = e.d;
          c.appendChild(d);
        }
        n.el.appendChild(c);
      });
    });
    Object.keys(nodes).forEach(function (k) {
      if (!keep[k]) { nodes[k].el.remove(); delete nodes[k]; }
    });
    closeTip();
  }

  function tick() {
    try {
      var now = Date.now();
      for (var k in nodes) {
        var n = nodes[k];
        if (!n.anchor || !n.anchor.isConnected || now - n.at > 1000) {
          n.anchor = findAnchor(n.pin); n.at = now;
        }
        var show = false, a = n.anchor;
        if (a) {
          var r = a.getBoundingClientRect();
          if (r.width > 20 && r.height > 20) {
            var x = r.left + n.pin.x * r.width, y = r.top + n.pin.y * r.height;
            if (x > -60 && y > -30 && x < innerWidth + 10 && y < innerHeight + 10) {
              n.el.style.transform = 'translate(' + Math.round(x) + 'px,' + Math.round(y - 11) + 'px)';
              show = true;
            }
          }
        }
        var disp = show ? 'flex' : 'none';
        if (n.el.style.display !== disp) n.el.style.display = disp;
      }
      if (tip) positionTip();
    } catch (e) {}
    requestAnimationFrame(tick);
  }

  // ---------------- ツールチップ ----------------

  function button(text, act, val, cls) {
    var b = document.createElement('button');
    b.textContent = text; b.dataset.act = act; b.dataset.val = val || '';
    if (cls) b.className = cls;
    return b;
  }

  function openTip(chip, p, sub) {
    closeTip();
    tip = document.createElement('div');
    tip.className = 'cv-tip';
    tipFor = { chip: chip, p: p, sub: sub };
    var row = document.createElement('div');
    row.className = 'cv-row';
    ['⭕', '🔺', '❌'].forEach(function (m) { row.appendChild(button(m, 'mark', m)); });
    row.appendChild(button('↩', 'undo', '', 'cv-s'));
    row.appendChild(button('⋯', 'edit', '', 'cv-s'));
    tip.appendChild(row);
    var h = S.rec[pid(p, sub)] || [];
    var hd = document.createElement('div');
    hd.className = 'cv-hist';
    hd.textContent = (p.material ? p.material + ' ' : '') + chipLabel(p, sub, 0) +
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
      var p = findPin(el.dataset.pin);
      if (p) openTip(el, p, el.dataset.sub || '');
      return;
    }
    if (!tipFor) return;
    var tp = tipFor.p, sub = tipFor.sub, id = pid(tp, sub);
    if (act === 'mark') {
      var mark = el.dataset.val;
      S.rec[id] = [{ d: S.today, m: mark }].concat((S.rec[id] || []).filter(function (e) { return e.d !== S.today; }));
      send({ t: 'mark', id: id, material: tp.material, number: tp.number, sub: sub, mark: mark });
      rebuild();
    } else if (act === 'undo') {
      send({ t: 'undo', id: id });
      closeTip();
    } else if (act === 'edit') {
      send({ t: 'pinEdit', pinId: tp.id });
      closeTip();
    }
  }

  // ---------------- 設置モード ----------------

  function point(ev) {
    if (ev.changedTouches && ev.changedTouches.length) {
      return { x: ev.changedTouches[0].clientX, y: ev.changedTouches[0].clientY };
    }
    if (typeof ev.clientX === 'number') return { x: ev.clientX, y: ev.clientY };
    return null;
  }

  function flash(x, y) {
    if (!ensureLayer()) return;
    var f = document.createElement('div');
    f.className = 'cv-flash';
    f.style.left = x + 'px'; f.style.top = y + 'px';
    layer.appendChild(f);
    setTimeout(function () { f.remove(); }, 600);
  }

  function placePin(x, y) {
    lastPlace = Date.now();
    var el = anchorAt(x, y);
    var r = el.getBoundingClientRect();
    flash(x, y);
    send({
      t: 'pinAt', url: cleanUrl(), page: pageKey(), anchor: describe(el),
      x: (x - r.left) / Math.max(1, r.width), y: (y - r.top) / Math.max(1, r.height)
    });
  }

  function block(ev) {
    ev.stopImmediatePropagation();
    if (ev.cancelable) ev.preventDefault();
  }

  function handlePinMode(ev, type) {
    if (type === 'pointerdown') {
      var p0 = point(ev);
      if (p0) down = { x: p0.x, y: p0.y, t: Date.now() };
      return;
    }
    if (type === 'pointerup') {
      var p1 = point(ev);
      if (down && p1 && Math.abs(p1.x - down.x) + Math.abs(p1.y - down.y) < 12 && Date.now() - down.t < 700) {
        block(ev);
        placePin(p1.x, p1.y);
      }
      down = null;
      return;
    }
    // 設置タップに続く touchend / mouse / click はページへ渡さない（ページ送り等の誤作動防止）
    if (Date.now() - lastPlace < 800) block(ev);
  }

  // ページ側より先に受け取るため、document-start で window の capture に登録する
  ['pointerdown', 'pointerup', 'touchstart', 'touchend', 'mousedown', 'mouseup', 'click', 'dblclick', 'contextmenu']
    .forEach(function (type) {
      window.addEventListener(type, function (ev) {
        try {
          var t = ev.target;
          if (t && t.closest && t.closest('#cv-layer')) {
            ev.stopImmediatePropagation();
            if (type === 'click') { ev.preventDefault(); onUiClick(t); }
            return;
          }
          if (S.pinMode) { handlePinMode(ev, type); return; }
          if (type === 'pointerdown' && tip) closeTip();
        } catch (e) {}
      }, { capture: true, passive: false });
    });

  // ---------------- 構造調査（開発用） ----------------

  function sel(e) {
    var s = e.tagName.toLowerCase();
    if (e.id) s += '#' + e.id;
    if (typeof e.className === 'string' && e.className.trim()) {
      s += '.' + e.className.trim().split(/\s+/).slice(0, 3).join('.');
    }
    var da = [];
    for (var i = 0; i < e.attributes.length; i++) {
      var a = e.attributes[i];
      if (/^data-|^aria-label$|^role$/.test(a.name)) da.push(a.name + '=' + String(a.value).slice(0, 30));
    }
    if (da.length) s += '[' + da.slice(0, 4).join(',') + ']';
    return s;
  }
  function chain(e) {
    var out = [];
    for (var p = e; p && p !== document.documentElement && out.length < 6; p = p.parentElement) out.push(sel(p));
    return out.join(' < ');
  }
  function dump() {
    var o = {
      url: location.origin + location.pathname + location.hash,
      frame: window === window.top ? 'top' : 'child',
      viewport: innerWidth + 'x' + innerHeight
    };
    o.counts = {};
    ['img', 'canvas', 'svg', 'iframe', 'video', 'object'].forEach(function (t) {
      o.counts[t] = document.getElementsByTagName(t).length;
    });
    o.iframes = Array.prototype.slice.call(document.getElementsByTagName('iframe'), 0, 10).map(function (f) {
      try { var u = new URL(f.src, location.href); return u.origin + u.pathname; } catch (e) { return '?'; }
    });
    o.media = Array.prototype.slice.call(document.querySelectorAll('img,canvas,svg,object'))
      .filter(function (e) { var r = e.getBoundingClientRect(); return r.width > 80 && r.height > 80; })
      .slice(0, 15).map(function (e) {
        var r = e.getBoundingClientRect(), s = mediaSrc(e, false) || '';
        return {
          el: chain(e),
          rect: Math.round(r.left) + ',' + Math.round(r.top) + ' ' + Math.round(r.width) + 'x' + Math.round(r.height),
          src: /^blob:/.test(s) ? 'blob' : (/^data:/.test(s) ? 'data' : srcPath(s))
        };
      });
    var re = /(例題|練習|問題|EXERCISES|演習|TRAINING|CHECK|発展|^\(\d+\)$|^（\d+）$|^\d{1,3}$)/;
    var root = document.body || document.documentElement;
    var w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    var tx = [], n, total = 0;
    while ((n = w.nextNode())) {
      var v = (n.nodeValue || '').trim();
      if (!v) continue;
      total++;
      if (tx.length < 40 && v.length <= 30 && re.test(v) && n.parentElement && !n.parentElement.closest('#cv-layer')) {
        var pr = n.parentElement.getBoundingClientRect();
        tx.push({ text: v, el: chain(n.parentElement), rect: Math.round(pr.left) + ',' + Math.round(pr.top) });
      }
    }
    o.textNodes = total;
    o.problemTexts = tx;
    return o;
  }

  // ---------------- 起動 ----------------

  function start() {
    try {
      var b = bridge();
      if (!b) return;
      b.onmessage = onMessage;
      ensureLayer();
      send({ t: 'hello', url: cleanUrl() });
      requestAnimationFrame(tick);
      window.addEventListener('load', function () { send({ t: 'hello', url: cleanUrl() }); });
      var lastHref = location.href;
      setInterval(function () {
        if (location.href !== lastHref) { lastHref = location.href; send({ t: 'hello', url: cleanUrl() }); }
        if (layer && !layer.isConnected) { layer = null; ensureLayer(); }
      }, 1000);
    } catch (e) {}
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start);
  else start();
})();
