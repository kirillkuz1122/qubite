// Мольберт: функции, которыми модель рисует в тетради (подсказка для неё — crates/qubite-server/src/ink/draw.rs).
// Программа выполняется строка за строкой; feed() отдаёт фигуры, которые она успела нарисовать. Ни сети, ни страницы здесь нет.
'use strict';
(function (g) {
  // Цвета — словами: модель пишет и color: 'blue', и color: blue.
  Object.assign(g, { ink: 'ink', blue: 'blue', orange: 'orange', green: 'green', red: 'red', yellow: 'yellow', gray: 'gray', grey: 'gray', black: 'ink', none: '' });
  var out = [], part = '', STEP = 7;
  var rad = function (a) { return (a * Math.PI) / 180; };
  var ok = function (p) { return Array.isArray(p) && isFinite(p[0]) && isFinite(p[1]); };
  function path(points, o, closed) {
    var p = [];
    points.filter(ok).forEach(function (q) { p.push(Math.round(q[0] * 10) / 10, Math.round(q[1] * 10) / 10); });
    if (p.length < 2 || out.length > 400) return;
    o = o || {};
    out.push({ k: 'path', p: p, z: !!closed, c: String(o.color || 'ink'), w: +o.width || 4, f: o.fill ? String(o.fill === true ? o.color || 'gray' : o.fill) : '', d: !!o.dash });
  }
  function dense(p) {
    // Прямая — тоже несколько точек: перо по ней ведёт, а не прыгает.
    var all = [];
    for (var i = 0; i < p.length - 1; i++) {
      var a = p[i], b = p[i + 1], n = Math.max(1, Math.min(60, Math.round(g.dist(a, b) / 24)));
      for (var k = 0; k < n; k++) all.push(g.along(a, b, k / n));
    }
    all.push(p[p.length - 1]);
    return all;
  }
  var opt = function (o, more) { return Object.assign({}, o || {}, more); };
  g.at = function (p, a, l) { return [p[0] + l * Math.cos(rad(a)), p[1] - l * Math.sin(rad(a))]; };
  g.mid = function (a, b) { return [(a[0] + b[0]) / 2, (a[1] + b[1]) / 2]; };
  g.along = function (a, b, t) { return [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t]; };
  g.dist = function (a, b) { return Math.hypot(a[0] - b[0], a[1] - b[1]); };
  g.dir = function (a, b) { return (Math.atan2(a[1] - b[1], b[0] - a[0]) * 180) / Math.PI; };
  g.size = function (h) { out.push({ k: 'size', h: Math.min(1400, Math.max(120, +h || 600)) }); };
  g.line = function (a, b, o) { path(dense([a, b]), opt(o, { fill: '' })); };
  g.poly = function (p, o) { p = p.filter(ok); var z = !!(o && (o.closed || o.fill)); if (p.length) path(dense(z ? p.concat([p[0]]) : p), o, z); };
  g.curve = function (p, o) {
    p = p.filter(ok); var z = !!(o && (o.closed || o.fill)); if (p.length < 3) return g.poly(p, o);
    var q = z ? [p[p.length - 1]].concat(p, [p[0], p[1]]) : [p[0]].concat(p, [p[p.length - 1]]), all = [];
    for (var i = 1; i < q.length - 2; i++) {
      var a = q[i - 1], b = q[i], c = q[i + 1], d = q[i + 2], n = Math.max(3, Math.min(40, Math.round(g.dist(b, c) / STEP)));
      for (var k = 0; k < n; k++) {
        var t = k / n, t2 = t * t, t3 = t2 * t;
        all.push([0, 1].map(function (j) { return 0.5 * (2 * b[j] + (c[j] - a[j]) * t + (2 * a[j] - 5 * b[j] + 4 * c[j] - d[j]) * t2 + (3 * b[j] - a[j] - 3 * c[j] + d[j]) * t3); }));
      }
    }
    all.push(q[q.length - 2]); path(all, o, z);
  };
  function round(c, rx, ry, from, to, o, closed) {
    var n = Math.max(12, Math.min(120, Math.round(((Math.abs(rad(to - from)) * (rx + ry)) / 2) / STEP))), all = [];
    for (var i = 0; i <= n; i++) { var a = rad(from + ((to - from) * i) / n); all.push([c[0] + rx * Math.cos(a), c[1] - ry * Math.sin(a)]); }
    path(all, o, closed);
  }
  // Круг ведут сверху и против часовой — как рука.
  g.circle = function (c, r, o) { round(c, r, r, 90, 450, o, true); };
  g.ellipse = function (c, rx, ry, o) { round(c, rx, ry, 90, 450, o, true); };
  g.arc = function (c, r, from, to, o) { round(c, r, r, from, to, opt(o, { fill: '' }), false); };
  g.rect = function (p, w, h, o) { g.poly([p, [p[0] + w, p[1]], [p[0] + w, p[1] + h], [p[0], p[1] + h]], opt(o, { closed: true })); };
  g.arrow = function (a, b, o) {
    g.line(a, b, o); var d = g.dir(a, b), h = Math.min(26, g.dist(a, b) * 0.4);
    path(dense([g.at(b, d + 155, h), b, g.at(b, d - 155, h)]), opt(o, { fill: '', dash: false }));
  };
  g.angle = function (v, a, b, t, o) {
    var f = g.dir(v, a), e = g.dir(v, b); while (e - f > 180) e -= 360; while (e - f < -180) e += 360;
    var r = (o && o.r) || Math.min(70, g.dist(v, a) * 0.4, g.dist(v, b) * 0.4);
    g.arc(v, r, f, e, opt({ width: 2.5 }, o)); if (t) g.text(g.at(v, (f + e) / 2, r + 26), t, o);
  };
  function words(p, s, o, anchor, side) { if (ok(p) && s != null && String(s).trim()) out.push({ k: 'text', x: p[0], y: p[1], s: String(s).slice(0, 80), z: Math.max(22, Math.min(70, (o && +o.size) || 34)), a: anchor, v: side || '', c: String((o && o.color) || 'ink') }); }
  g.text = function (p, s, o) { words(p, s, o, 'middle'); };
  g.label = function (p, s, side, o) { words(p, s, o, side === 'left' ? 'end' : side === 'up' || side === 'down' ? 'middle' : 'start', side || 'right'); };
  g.callout = function (p, q, s, o) {
    g.line(p, q, opt({ width: 2.5, color: 'gray' }, { width: o && o.width, color: o && o.color }));
    var dx = q[0] - p[0], dy = q[1] - p[1]; g.label(q, s, Math.abs(dx) >= Math.abs(dy) ? (dx > 0 ? 'right' : 'left') : dy > 0 ? 'down' : 'up', o);
  };
  // Бывает, что точку пишут двумя числами: circle(200, 300, 40) — то же, что circle([200, 300], 40).
  ['circle', 'ellipse', 'rect', 'arc', 'text', 'label', 'at'].forEach(function (name) {
    var own = g[name];
    g[name] = function () { var a = [].slice.call(arguments); return own.apply(null, typeof a[0] === 'number' && typeof a[1] === 'number' ? [[a[0], a[1]]].concat(a.slice(2)) : a); };
  });
  // Программа «посчитай» печатает ответ: print(…) и console.log — одно и то же.
  var said = [];
  function shown(v) { return typeof v === 'string' ? v : v !== null && typeof v === 'object' ? JSON.stringify(v) : String(v); }
  g.print = function () { said.push([].map.call(arguments, shown).join(' ')); };
  g.console = { log: g.print, info: g.print, warn: g.print, error: g.print };
  // Чего у рисунка нет: сеть и таймеры.
  ['fetch', 'XMLHttpRequest', 'WebSocket', 'EventSource', 'Worker', 'setTimeout', 'setInterval', 'open', 'postMessage'].forEach(function (name) { if (name in g) g[name] = undefined; });

  var held = '';
  function exec(src) {
    // Имена должны дожить до следующей строки: const и let внутри eval этого не умеют.
    var code = src.replace(/(^|[;\n]\s*)(?:const|let)(\s+[[{A-Za-z_$])/g, '$1var$2');
    try { (0, eval)(code); return ''; } catch (e) { return String(e).slice(0, 120); }
  }
  /** Следующая строка программы; null — конец. Ответ — JSON: фигуры и, если не вышло, ошибка. */
  g.feed = function (line) {
    var error = '', eof = line === null, consumed = false;
    if (held) {
      if (eof) {
        error = exec(held); held = '';
      } else if (!line.trim()) {
        consumed = true;
      } else if (/^\s*(?:else\b|catch\b|finally\b|while\s*\()/.test(line)) {
        part = held + '\n' + line; held = ''; consumed = true;
      } else {
        error = exec(held); held = '';
      }
    }
    if (!eof && !consumed) part += (part ? '\n' : '') + line;
    if (part.trim()) {
      var whole = true;
      try { new Function(part); } catch { whole = eof; }
      if (whole) {
        // Многострочные if/try/do могут продолжиться else/catch/finally/while на следующей строке: придержим на 1 строку.
        if (!eof && /(?:^|[\s;{}])(?:if|try|do)\b/.test(part)) {
          held = part; part = '';
        } else {
          var err = exec(part); part = '';
          if (err && !error) error = err;
        }
      }
    }
    var made = out; out = []; return JSON.stringify({ made: made, error: error, wait: part.length > 0 || held.length > 0 });
  };

  /** Посчитать: программа целиком. Ответ — напечатанное, а если ничего не печатала — значение последней строки. */
  g.calc = function (code) {
    var error = ''; said = [];
    try { var last = (0, eval)(code); if (!said.length && last !== undefined && typeof last !== 'function') g.print(last); } catch (e) { error = String(e).slice(0, 200); }
    return JSON.stringify({ said: said.join('\n').slice(0, 3500), error: error });
  };
})(this);
