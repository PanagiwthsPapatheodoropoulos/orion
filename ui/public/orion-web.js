/*! ORION web v1: zero-dependency browser telemetry.
   <script src="http://localhost:52305/orion-web.js" data-service="my-frontend"
           data-endpoint="http://localhost:52318/v1/traces"></script>
   Put it FIRST in <head>, without defer/async, so it can wrap fetch before your code runs.
   Options (data-* attributes or window.ORION_WEB = {...}):
   service, endpoint, release, env, propagate ("localhost:8000,api.x.com"),
   peers ('{"/api/ai":"ai-service"}'), sample (0..1), storm (requests per 10 s, default 15).
   Storage audit: set data-storage-audit="false" (or ORION_WEB.storageAudit=false) to disable.
   Privacy: input values are never read, query strings and hashes are never sent. Storage values are inspected in the
   page only; just the key name, the kind of secret and the length are reported, never the value. */
(function () {
  'use strict';
  if (window.orionWeb || typeof window.fetch !== 'function' || !window.performance) return;

  function trim(s) { return s.trim(); }
  var tag = document.currentScript;
  var ds = (tag && tag.dataset) || {};
  var o = window.ORION_WEB || {};
  var cfg = {
    service: o.service || ds.service || ('web-' + location.hostname),
    endpoint: o.endpoint || ds.endpoint || (location.protocol + '//' + location.hostname + ':52318/v1/traces'),
    release: o.release || ds.release || '',
    env: o.env || ds.env || '',
    propagate: String(o.propagate || ds.propagate || '').split(',').map(trim).filter(Boolean),
    sample: Number(o.sample != null ? o.sample : (ds.sample != null ? ds.sample : 1)),
    storm: Number(o.storm || ds.storm || 15),
    peers: {}
  };
  if (isNaN(cfg.sample)) cfg.sample = 1;
  cfg.audit = String(o.storageAudit != null ? o.storageAudit : (ds.storageAudit != null ? ds.storageAudit : 'true')) !== 'false';
  try { var pr = o.peers || ds.peers; cfg.peers = typeof pr === 'string' ? JSON.parse(pr) : (pr || {}); } catch (e) { }

  var origFetch = window.fetch.bind(window);
  var T0 = performance.timeOrigin || (Date.now() - performance.now());
  var QUIET = 300, MAX_OPEN = 15000;

  // encoding
  function rnd(n) { var a = new Uint8Array(n), s = ''; crypto.getRandomValues(a); for (var i = 0; i < n; i++) s += ('0' + a[i].toString(16)).slice(-2); return s; }
  function nano(t) { var abs = T0 + t, ms = Math.floor(abs), sub = Math.min(999999, Math.round((abs - ms) * 1e6)); return String(ms) + ('00000' + sub).slice(-6); }
  function val(v) { return typeof v === 'number' ? (Math.floor(v) === v ? { intValue: String(v) } : { doubleValue: v }) : typeof v === 'boolean' ? { boolValue: v } : { stringValue: String(v).slice(0, 2000) }; }
  function attrs(m) { var out = []; for (var k in m) if (m[k] != null && m[k] !== '') out.push({ key: k, value: val(m[k]) }); return out; }
  function merge(a, b) { for (var k in b) a[k] = b[k]; return a; }

  var sid = (function () { try { var k = 'orion.sid', v = sessionStorage.getItem(k); if (!v) sessionStorage.setItem(k, v = rnd(8)); return v; } catch (e) { return rnd(8); } })();
  var browser = (function () { var m = /(Edg|Firefox|Chrome|Version)\/(\d+)/.exec(navigator.userAgent); return m ? ({ Edg: 'Edge', Version: 'Safari' }[m[1]] || m[1]) + ' ' + m[2] : 'unknown'; })();
  function common() { return { 'orion.session': sid, 'orion.release': cfg.release, 'orion.browser': browser }; }

  var resource = { attributes: attrs({ 'service.name': cfg.service, 'service.version': cfg.release, 'deployment.environment': cfg.env,
    'telemetry.sdk.language': 'webjs', 'telemetry.sdk.name': 'orion-web', 'user_agent.original': navigator.userAgent.slice(0, 200) }) };

  var queue = [], timer = null, warned = false;
  function span(s) {
    var sp = { traceId: s.traceId, spanId: s.spanId || rnd(8), parentSpanId: s.parentId || '', name: String(s.name).slice(0, 200), kind: s.kind || 1,
      startTimeUnixNano: nano(s.start), endTimeUnixNano: nano(s.end), attributes: attrs(s.attrs || {}), status: { code: s.error ? 2 : 0 }, events: [] };
    if (s.exc) sp.events.push({ name: 'exception', timeUnixNano: nano(s.end), attributes: attrs({
      'exception.type': s.exc.type, 'exception.message': s.exc.message, 'exception.stacktrace': s.exc.stack }) });
    if (queue.length > 500) queue.shift();
    queue.push(sp);
    if (queue.length >= 40) flush(); else if (!timer) timer = setTimeout(flush, 2000);
  }
  function flush() {
    clearTimeout(timer); timer = null;
    if (!queue.length) return;
    var body = JSON.stringify({ resourceSpans: [{ resource: resource, scopeSpans: [{ scope: { name: 'orion-web', version: '1' }, spans: queue.splice(0, 200) }] }] });
    try {
      origFetch(cfg.endpoint, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: body, keepalive: body.length < 60000, mode: 'cors', credentials: 'omit' })
        .catch(function () {
          if (!warned) { warned = true; console.warn('[orion-web] cannot reach ' + cfg.endpoint + ' (collector down, or this origin is not in otel-collector-config.yaml cors.allowed_origins)'); }
        });
    } catch (e) { }
    if (queue.length) timer = setTimeout(flush, 200);
  }

  // naming
  function tmpl(p) {
    return p.replace(/\/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(?=\/|$)/gi, '/{id}')
      .replace(/\/\d+(?=\/|$)/g, '/{id}').replace(/\/[0-9a-f]{24,}(?=\/|$)/gi, '/{id}');
  }
  function route() { return tmpl(location.hash.indexOf('#/') === 0 ? location.hash.slice(1).split('?')[0] : location.pathname); }
  function clean(s) { return String(s).replace(/\s+/g, ' ').replace(/[\w.+-]+@[\w-]+(\.[\w-]+)+/g, '<email>').replace(/\d+/g, '#').trim().slice(0, 50); }
  function describe(t) {
    var n = t && t.closest ? t.closest('[data-orion-name],button,a[href],[role=button],[role=link],[role=menuitem],[role=tab],[role=option],summary,label,[onclick]') : null;
    if (!n || n.closest('[data-orion-ignore]')) return null;
    var tag = n.tagName.toLowerCase(), tid = n.getAttribute('data-testid');
    var name = n.getAttribute('data-orion-name') || n.getAttribute('aria-label') || tid || n.innerText || n.textContent || n.id || tag;
    return { name: clean(name), target: tag + (n.id ? '#' + n.id : '') + (tid ? '[data-testid=' + tid + ']' : '') };
  }
  function allowed(u) { return u.origin === location.origin || cfg.propagate.some(function (a) { return a === '*' || u.host === a || u.hostname === a; }); }
  function peerFor(u) { for (var p in cfg.peers) if (u.pathname.indexOf(p) === 0) return cfg.peers[p]; return null; }

  // a user action = one trace
  var cur = null, lastAct = null, tasks = [];

  function quiet(i) { clearTimeout(i.timer); i.timer = setTimeout(function () { if (i.pending <= 0) finish(i); }, QUIET); }

  function start(kind, d) {
    if (cur) finish(cur);
    var now = performance.now();
    var i = cur = { traceId: rnd(16), spanId: rnd(8), start: now, end: now, kind: kind, name: kind + ': "' + d.name + '"', target: d.target,
      pending: 0, children: 0, netEnd: 0, muts: [], paints: [], sampled: Math.random() < cfg.sample, route: route(), error: false, done: false };
    lastAct = { name: i.name, at: now };
    try {
      i.mo = new MutationObserver(function () {
        if (i.muts.length < 300) i.muts.push(performance.now());
        if (!i.raf) { i.raf = true; requestAnimationFrame(function () { requestAnimationFrame(function () { i.raf = false; if (i.paints.length < 300) i.paints.push(performance.now()); }); }); }
      });
      i.mo.observe(document.documentElement, { childList: true, subtree: true, attributes: true, characterData: true });
    } catch (e) { }
    i.cap = setTimeout(function () { finish(i); }, MAX_OPEN);
    quiet(i);
    return i;
  }

  // end of the first run of DOM changes after `from` (changes less than 100 ms apart belong together)
  function burst(muts, from) {
    var end = null;
    for (var k = 0; k < muts.length; k++) {
      var t = muts[k];
      if (t < from) continue;
      if (end === null) { if (t - from > 1000) return null; end = t; } else if (t - end <= 100) end = t; else break;
    }
    return end;
  }

  function finish(i) {
    if (i.done) return;
    i.done = true;
    clearTimeout(i.timer); clearTimeout(i.cap);
    if (cur === i) cur = null;
    if (i.mo) i.mo.disconnect();
    var from = i.netEnd || i.start, bEnd = burst(i.muts, from), rEnd = null;
    if (bEnd !== null) { rEnd = bEnd; for (var k = 0; k < i.paints.length; k++) if (i.paints[k] >= bEnd) { rEnd = i.paints[k]; break; } }
    var end = Math.max(i.end, rEnd || 0, i.start + 1);
    if (!i.sampled) return;
    var hasTask = tasks.some(function (t) { return t.e > i.start && t.s < end; });
    if (!(i.children || rEnd !== null || i.error || hasTask || end - i.start > 100)) return;   // a click that did nothing is not worth a trace
    var base = merge({ 'orion.page.route': i.route }, common());
    span({ traceId: i.traceId, spanId: i.spanId, name: i.name, kind: 1, start: i.start, end: end, error: i.error,
      attrs: merge({ 'orion.span.type': 'interaction', 'orion.ui.event': i.kind, 'orion.ui.target': i.target, 'orion.ui.action': i.name, 'orion.ui.requests': i.children }, base) });
    if (rEnd !== null) span({ traceId: i.traceId, parentId: i.spanId, name: 'ui render', kind: 1, start: from, end: Math.max(rEnd, from + 1), attrs: merge({ 'orion.span.type': 'render' }, base) });
    tasks.filter(function (t) { return t.e > i.start && t.s < end; }).slice(0, 5).forEach(function (t) {
      span({ traceId: i.traceId, parentId: i.spanId, name: 'long task', kind: 1, start: Math.max(t.s, i.start), end: Math.min(t.e, end), attrs: merge({ 'orion.span.type': 'longtask' }, base) });
    });
  }

  document.addEventListener('click', function (e) { var d = describe(e.target); if (d) start('click', d); }, true);
  document.addEventListener('submit', function (e) {
    if (cur && !cur.done && performance.now() - cur.start < 800) return;   // the click on the submit button already started it
    var f = e.target;
    start('submit', { name: clean((f.getAttribute && (f.getAttribute('data-orion-name') || f.getAttribute('aria-label') || f.id || f.getAttribute('name'))) || 'form'), target: 'form' });
  }, true);

  // requests (fetch + XHR)
  var hits = {};
  function storm(sig, status) {
    var now = performance.now(), h = hits[sig];
    if (!h) { if (Object.keys(hits).length > 200) hits = {}; h = hits[sig] = { t: [], codes: {}, quiet: 0 }; }
    h.t.push(now); h.codes[status] = (h.codes[status] || 0) + 1;
    while (h.t.length && now - h.t[0] > 10000) h.t.shift();
    if (h.t.length >= cfg.storm && now > h.quiet) {
      h.quiet = now + 30000;
      var top = '', n = 0; for (var c in h.codes) if (h.codes[c] > n) { n = h.codes[c]; top = c; }
      span({ traceId: rnd(16), name: 'request storm: ' + sig, kind: 1, start: now, end: now + 1,
        attrs: merge({ 'orion.span.type': 'request_storm', 'orion.storm.signature': sig, 'orion.storm.count': h.t.length, 'orion.storm.window_ms': Math.round(now - h.t[0]),
          'orion.storm.status': top, 'orion.page.route': route() }, common()) });
      h.codes = {};
    }
  }

  function begin(url, method) {
    var i = cur && !cur.done ? cur : null;
    var sampled = i ? i.sampled : Math.random() < cfg.sample;
    var traceId = i ? i.traceId : rnd(16), spanId = rnd(8), start = performance.now();
    if (i) { i.pending++; i.children++; clearTimeout(i.timer); }
    var sig = method + ' ' + tmpl(url.pathname);
    return {
      header: allowed(url) ? '00-' + traceId + '-' + spanId + '-' + (sampled ? '01' : '00') : null,
      done: function (status, err) {
        var end = performance.now(), aborted = !!err && err.name === 'AbortError', failed = (!!err && !aborted) || status >= 500;
        if (i) { i.pending--; i.netEnd = Math.max(i.netEnd, end); i.end = Math.max(i.end, end); if (i.pending <= 0 && !i.done) quiet(i); }
        if (aborted) return;
        storm(sig, status);
        if (!sampled) return;
        span({ traceId: traceId, spanId: spanId, parentId: i ? i.spanId : '', name: 'HTTP ' + sig, kind: 3, start: start, end: end, error: failed,
          exc: err ? { type: err.name || 'Error', message: err.message || 'request failed', stack: err.stack || '' } : null,
          attrs: merge({ 'http.request.method': method, 'url.full': url.origin + url.pathname, 'server.address': url.hostname,
            'server.port': url.port ? Number(url.port) : (url.protocol === 'https:' ? 443 : 80), 'http.response.status_code': status || null,
            'peer.service': peerFor(url), 'orion.span.type': 'fetch', 'orion.page.route': route() }, common()) });
      }
    };
  }

  window.fetch = function (input, init) {
    var url, method, req = null;
    try {
      req = typeof input === 'object' && input && typeof input.url === 'string' ? input : null;
      url = new URL(req ? req.url : String(input), location.href);
      method = String((init && init.method) || (req && req.method) || 'GET').toUpperCase();
    } catch (e) { return origFetch(input, init); }
    if (!/^https?:$/.test(url.protocol) || url.href.indexOf(cfg.endpoint) === 0) return origFetch(input, init);
    var t = begin(url, method);
    if (t.header) {
      try {
        var h = new Headers((init && init.headers) || (req && req.headers) || undefined);
        h.set('traceparent', t.header);
        init = Object.assign({}, init, { headers: h });
      } catch (e) { }
    }
    return origFetch(input, init).then(function (res) { t.done(res.status); return res; }, function (err) { t.done(0, err); throw err; });
  };

  var XO = XMLHttpRequest.prototype.open, XS = XMLHttpRequest.prototype.send, XH = XMLHttpRequest.prototype.setRequestHeader;
  XMLHttpRequest.prototype.open = function (m, u) {
    try { this.__o = { method: String(m).toUpperCase(), url: new URL(String(u), location.href) }; } catch (e) { this.__o = null; }
    return XO.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function () {
    var o2 = this.__o, x = this;
    if (o2 && /^https?:$/.test(o2.url.protocol) && o2.url.href.indexOf(cfg.endpoint) !== 0) {
      var t = begin(o2.url, o2.method), aborted = false;
      if (t.header) { try { XH.call(this, 'traceparent', t.header); } catch (e) { } }
      this.addEventListener('abort', function () { aborted = true; });
      this.addEventListener('loadend', function () {
        t.done(x.status, aborted ? { name: 'AbortError' } : (x.status === 0 ? { name: 'NetworkError', message: 'XMLHttpRequest failed' } : null));
      });
    }
    return XS.apply(this, arguments);
  };

  // errors
  var seen = {};
  function toEx(x) {
    return { type: (x && x.name) || 'Error', message: String((x && x.message) || x || 'unknown error').slice(0, 500), stack: String((x && x.stack) || '').slice(0, 4000) };
  }
  function errSpan(type, ex, extra) {
    var key = type + '|' + ex.message + '|' + route(), t0 = Date.now(), e0 = seen[key];
    if (!e0 || t0 - e0.t > 60000) e0 = seen[key] = { n: 0, t: t0 };   // 5 per minute per error, then the window reopens
    if (++e0.n > 5) return;                              // a render loop must not become a flood
    if (Object.keys(seen).length > 300) seen = {};
    var i = cur && !cur.done ? cur : null, now = performance.now();
    if (i) i.error = true;
    var act = i ? i.name : (lastAct && now - lastAct.at < 5000 ? lastAct.name : null);
    span({ traceId: i ? i.traceId : rnd(16), parentId: i ? i.spanId : '', name: (type === 'asset_error' ? 'asset error: ' : 'js error: ') + ex.message.slice(0, 80),
      kind: 1, start: now, end: now + 1, error: true, exc: ex,
      attrs: merge(merge({ 'orion.span.type': type, 'orion.page.route': route(), 'orion.ui.action': act }, common()), extra) });
  }
  window.addEventListener('error', function (e) {
    var t = e.target;
    if (t && t !== window && (t.src || t.href)) {
      var u; try { u = new URL(t.src || t.href, location.href); } catch (x) { return; }
      if (u.href.indexOf(cfg.endpoint) === 0) return;
      errSpan('asset_error', { type: 'ResourceError', message: 'Failed to load ' + t.tagName.toLowerCase() + ' ' + u.pathname, stack: '' },
        { 'url.full': u.origin + u.pathname, 'orion.error.kind': /\.m?js$/.test(u.pathname) ? 'chunk' : 'asset' });
    } else if (e.error || (e.message && e.message !== 'Script error.')) {
      errSpan('js_error', toEx(e.error || { message: e.message }), { 'orion.error.kind': 'js', 'orion.error.handled': false });
    }
  }, true);
  window.addEventListener('unhandledrejection', function (e) {
    var ex = toEx(e.reason);
    var chunk = /ChunkLoadError|Loading chunk|dynamically imported module|Importing a module script failed/i.test(ex.type + ' ' + ex.message);
    errSpan('js_error', ex, { 'orion.error.kind': chunk ? 'chunk' : 'promise', 'orion.error.handled': false });
  });

  // Core Web Vitals + long tasks
  var v = { lcp: 0, lcpEl: '', cls: 0, inp: 0, ttfb: 0, tbt: 0 }, cw = { v: 0, a: -1e9, b: -1e9 }, pageRoute = route();
  function observe(type, fn, extra) {
    try { new PerformanceObserver(function (l) { l.getEntries().forEach(fn); }).observe(Object.assign({ type: type, buffered: true }, extra || {})); } catch (e) { }
  }
  observe('largest-contentful-paint', function (e) { v.lcp = e.startTime; v.lcpEl = e.element ? e.element.tagName.toLowerCase() + (e.element.id ? '#' + e.element.id : '') : ''; });
  observe('layout-shift', function (e) {
    if (e.hadRecentInput) return;
    if (e.startTime - cw.b > 1000 || e.startTime - cw.a > 5000) cw = { v: 0, a: e.startTime, b: e.startTime };
    cw.v += e.value; cw.b = e.startTime; if (cw.v > v.cls) v.cls = cw.v;
  });
  observe('event', function (e) { if (e.interactionId && e.duration > v.inp) v.inp = e.duration; }, { durationThreshold: 40 });
  observe('longtask', function (e) { v.tbt += Math.max(0, e.duration - 50); tasks.push({ s: e.startTime, e: e.startTime + e.duration }); if (tasks.length > 200) tasks.shift(); });
  try { var nav0 = performance.getEntriesByType('navigation')[0]; v.ttfb = nav0 ? nav0.responseStart : 0; } catch (e) { }

  function sendVitals() {
    if (!(v.lcp || v.cls || v.inp)) return;
    var now = performance.now();
    span({ traceId: rnd(16), name: 'web vitals ' + pageRoute, kind: 1, start: now, end: now + 1,
      attrs: merge({ 'orion.span.type': 'vitals', 'orion.page.route': pageRoute, 'web.vitals.lcp': v.lcp, 'web.vitals.lcp.element': v.lcpEl,
        'web.vitals.cls': v.cls, 'web.vitals.inp': v.inp, 'web.vitals.ttfb': v.ttfb, 'web.vitals.tbt': v.tbt }, common()) });
    v.lcp = 0; v.cls = 0; v.inp = 0; v.tbt = 0;          // the next page of a SPA starts clean
  }
  window.addEventListener('load', function () { setTimeout(sendVitals, 8000); });
  document.addEventListener('visibilitychange', function () { if (document.visibilityState === 'hidden') { sendVitals(); flush(); } });
  window.addEventListener('pagehide', function () { sendVitals(); flush(); });

  // SPA navigation
  function nav() {
    var r = route();
    if (r === pageRoute) return;                          // replaceState used for query changes only
    sendVitals();
    pageRoute = r;
    if (!(cur && !cur.done)) start('navigation', { name: r, target: 'router' });
  }
  ['pushState', 'replaceState'].forEach(function (m) {
    var orig = history[m];
    history[m] = function () { var res = orig.apply(this, arguments); setTimeout(nav, 0); return res; };
  });
  window.addEventListener('popstate', nav);
  window.addEventListener('hashchange', nav);

  // public API (error boundaries, custom actions)
  // sensitive data at rest: localStorage, sessionStorage, JS-readable cookies
  var SENS_KEY = /pass(word|wd)?|pwd|secret|token|jwt|auth|session|api[-_]?key|private|credential|bearer|ssn|card|cvv|iban|otp/i;
  var SAFE_KEY = /^(orion\.|__orion|_ga|_gid|_fbp|_gcl|theme|lang|locale|i18n)|csrf|xsrf/i;
  var storageSeen = {}, storageTimer = null;

  function luhn(d) {
    var s = 0, alt = false;
    for (var i = d.length - 1; i >= 0; i--) { var n = d.charCodeAt(i) - 48; if (alt) { n *= 2; if (n > 9) n -= 9; } s += n; alt = !alt; }
    return s % 10 === 0;
  }
  function jwtLifetime(v) {
    try {
      var m = /eyJ[\w-]{10,}\.([\w-]{10,})\.[\w-]{5,}/.exec(v);
      var p = JSON.parse(atob(m[1].replace(/-/g, '+').replace(/_/g, '/')));
      return p.exp && p.iat ? p.exp - p.iat : (p.exp ? p.exp - Math.floor(Date.now() / 1000) : null);
    } catch (e) { return null; }
  }
  /** Kind of secret in this entry, or null. Looks at the value locally; nothing here leaves the page. */
  function classify(key, value) {
    if (!value || SAFE_KEY.test(key)) return null;
    var v = value.length > 20000 ? value.slice(0, 20000) : value;
    if (/-----BEGIN [A-Z ]*PRIVATE KEY-----/.test(v)) return 'private-key';
    if (/AKIA[0-9A-Z]{16}/.test(v)) return 'aws-key';
    if (/eyJ[\w-]{10,}\.[\w-]{10,}\.[\w-]{5,}/.test(v)) return 'jwt';
    if (/\b(?:sk-(?:ant-)?[A-Za-z0-9_-]{20,}|(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}|gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}|AIza[\w-]{30,}|xox[abprs]-[\w-]{10,}|glpat-[\w-]{20,})/.test(v)) return 'api-key';
    if (/\bBearer\s+[\w.~+\/=-]{16,}/i.test(v)) return 'bearer';
    var card = /\b(?:\d[ -]?){13,19}\b/.exec(v);
    if (card && (/card|cc|pan|payment/i.test(key) || /\d{4}[ -]\d{4}[ -]\d{4}/.test(card[0]))) {
      var digits = card[0].replace(/[ -]/g, '');
      if (digits.length >= 13 && digits.length <= 19 && luhn(digits)) return 'credit-card';
    }
    if (/pass(word|wd)?|pwd/i.test(key) && value.length >= 4 && !/^(true|false|null|undefined)$/i.test(value)) return 'password';
    if (SENS_KEY.test(key) && value.length >= 20 && !/\s/.test(value)) return 'token';
    if (v.length < 5000 && /[\w.+-]+@[\w-]+(\.[\w-]+)+/.test(v)) return 'pii-email';
    return null;
  }
  function reportStorage(kind, key, cat, value, stack) {
    var sig = kind + '|' + key + '|' + cat, t = Date.now();
    if (storageSeen[sig] && t - storageSeen[sig] < 600000) return;   // re-sent every 10 min so the finding does not auto-close while the problem exists
    storageSeen[sig] = t;
    var site = stack ? String(stack).split('\n').filter(function (l) { return l.indexOf('orion-web') < 0 && l.indexOf('/__orion/') < 0; }).join('\n') : '';
    var now = performance.now();
    span({ traceId: rnd(16), name: 'storage audit: ' + kind + ' ' + clean(key), kind: 1, start: now, end: now + 1,
      attrs: merge({ 'orion.span.type': 'storage_audit', 'orion.storage.kind': kind, 'orion.storage.key': clean(key), 'orion.storage.category': cat,
        'orion.storage.length': value.length, 'orion.storage.jwt_lifetime_s': cat === 'jwt' ? jwtLifetime(value) : null,
        'code.stacktrace': site, 'orion.page.route': route() }, common()) });
  }
  function scanStorage() {
    storageTimer = null;
    var n = 0;
    ['localStorage', 'sessionStorage'].forEach(function (kind) {
      var st; try { st = window[kind]; } catch (e) { return; }
      if (!st) return;
      try {
        for (var i = 0, len = Math.min(st.length, 300); i < len && n < 30; i++) {
          var k = st.key(i); if (k == null) continue;
          var val = st.getItem(k) || '', cat = classify(k, val);
          if (cat) { n++; reportStorage(kind, k, cat, val); }
        }
      } catch (e) { }
    });
    (document.cookie ? document.cookie.split(';') : []).slice(0, 100).forEach(function (p) {
      var i = p.indexOf('='), k = (i < 0 ? p : p.slice(0, i)).trim(), v = i < 0 ? '' : p.slice(i + 1);
      if (k && !SAFE_KEY.test(k) && /session|sess|sid|token|jwt|auth|login|remember/i.test(k) && v.length >= 16) reportStorage('cookie', k, 'auth-cookie', v);
    });
  }
  function scheduleStorageScan(ms) { if (!storageTimer) storageTimer = setTimeout(scanStorage, ms); }

  if (cfg.audit) {
    try {   // catches the write itself, and with it the line of YOUR code that stored the secret
      var SI = Storage.prototype.setItem;
      Storage.prototype.setItem = function (k, v) {
        var r = SI.apply(this, arguments);
        try {
          var kind = this === window.sessionStorage ? 'sessionStorage' : 'localStorage', sv = String(v);
          var cat = classify(String(k), sv.length > 5000 ? sv.slice(0, 5000) : sv);
          if (cat) reportStorage(kind, String(k), cat, sv, (new Error()).stack);
        } catch (e) { }
        return r;
      };
    } catch (e) { }
    if (document.readyState === 'complete') scheduleStorageScan(3000);
    else window.addEventListener('load', function () { scheduleStorageScan(3000); });
    setInterval(function () { if (document.visibilityState === 'visible') scheduleStorageScan(0); }, 300000);
  }

  window.orionWeb = {
    version: '1',
    captureError: function (err, ctx) {
      errSpan('js_error', toEx(err), { 'orion.error.kind': 'boundary', 'orion.error.handled': true,
        'orion.error.context': ctx && ctx.componentStack ? String(ctx.componentStack).slice(0, 600) : (typeof ctx === 'string' ? ctx : '') });
    },
    action: function (name) { start('action', { name: clean(name), target: 'api' }); },
    flush: flush,
    auditStorage: scanStorage
  };
})();
