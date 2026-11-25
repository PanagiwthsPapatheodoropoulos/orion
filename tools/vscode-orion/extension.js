const vscode = require('vscode');
const path = require('path');

let cookie = '';
let rows = [];
const resolved = new Map();
const diagnostics = vscode.languages.createDiagnosticCollection('orion');
const changed = new vscode.EventEmitter();
const SEVERITY = { CRITICAL: 0, HIGH: 0, MEDIUM: 1, LOW: 2 };
let failures = 0;
let seen = null;

/** One toast per poll when something new and urgent shows up (the very first poll stays silent). */
function notifyNew(next) {
  const fresh = seen ? next.filter((r) => !seen.has(r.id) && (r.severity === 'CRITICAL' || r.severity === 'HIGH')) : [];
  seen = new Set(next.map((r) => r.id));
  if (!fresh.length) return;
  const r = fresh[0];
  vscode.window.showWarningMessage(`ORION: ${fresh.length} new ${r.severity} finding(s): ${r.title}`, 'Go to code')
    .then((c) => c && vscode.commands.executeCommand('vscode.open', r.uri, { selection: new vscode.Range(r.line, 0, r.line, 0) }));
}

class Hovers {
  provideHover(doc, pos) {
    const hits = rows.filter((r) => r.line === pos.line && r.uri.toString() === doc.uri.toString());
    if (!hits.length) return undefined;
    return new vscode.Hover(new vscode.MarkdownString(hits.map((r) =>
      `**ORION ${r.severity}**: ${r.title}\n\n${r.occurrences}x, worst ${r.maxImpactMs} ms, service \`${r.service}\``).join('\n\n---\n\n')));
  }
}

const previews = new Map();
const previewProvider = { provideTextDocumentContent: (uri) => previews.get(uri.toString()) ?? '' };

async function previewPatch(ctx, row) {
  const pick = await vscode.window.showQuickPick(
    [{ label: 'Deterministic patch', detail: 'Nothing leaves your machine (for example a database index).', mode: 'auto' },
     { label: 'Generate with AI', detail: 'Sends the located code snippet and the evidence to the AI provider.', mode: 'ai' }],
    { placeHolder: 'How should ORION build the patch?' });
  if (!pick) return;
  if (pick.mode === 'ai' && (await vscode.window.showWarningMessage(
    'Send the code snippet and the finding evidence to the AI provider?', { modal: true }, 'Send')) !== 'Send') return;
  const p = await vscode.window.withProgress({ location: vscode.ProgressLocation.Notification, title: 'ORION: building patch' },
    () => call(ctx, 'POST', `/api/findings/${row.id}/patch`, { mode: pick.mode }));
  if (!p.edits.length) { vscode.window.showWarningMessage('ORION: no safe edit. ' + (p.rationale || '')); return; }

  const files = new Map();   // relative path -> { uri, doc, text }: several edits to one file are chained
  const created = [];
  for (const e of p.edits) {
    if (!e.oldText) { created.push(e); continue; }
    let f = files.get(e.path);
    if (!f) {
      const hits = await vscode.workspace.findFiles('**/' + e.path, '**/{node_modules,target,dist,build,.git}/**', 2);
      if (hits.length !== 1) throw new Error(`Cannot map ${e.path} to exactly one file in this workspace`);
      const doc = await vscode.workspace.openTextDocument(hits[0]);
      f = { uri: hits[0], doc, text: doc.getText().replace(/\r\n/g, '\n') };
      files.set(e.path, f);
    }
    const old = e.oldText.replace(/\r\n/g, '\n');
    const i = f.text.indexOf(old);
    if (i < 0 || f.text.indexOf(old, i + 1) >= 0) throw new Error(`The text to replace is missing or ambiguous in ${e.path}`);
    f.text = f.text.slice(0, i) + e.newText.replace(/\r\n/g, '\n') + f.text.slice(i + old.length);
  }

  const edit = new vscode.WorkspaceEdit();
  let shown = false;
  for (const [path, f] of files) {
    const out = f.doc.eol === vscode.EndOfLine.CRLF ? f.text.replace(/\n/g, '\r\n') : f.text;
    edit.replace(f.uri, f.doc.validateRange(new vscode.Range(0, 0, f.doc.lineCount, 0)), out);
    const right = vscode.Uri.from({ scheme: 'orion-preview', path: '/' + path, query: String(Date.now()) });
    previews.set(right.toString(), out);
    if (!shown) { shown = true; await vscode.commands.executeCommand('vscode.diff', f.uri, right, `ORION: ${p.title} (${path})`); }
  }
  const root = vscode.workspace.workspaceFolders?.[0]?.uri;
  for (const e of created) {   // new migration file
    if (!root) throw new Error('Open the project folder first');
    const uri = vscode.Uri.joinPath(root, e.path);
    edit.createFile(uri, { ignoreIfExists: false });
    edit.insert(uri, new vscode.Position(0, 0), e.newText);
  }
  const choice = await vscode.window.showInformationMessage(
    `${p.title} (${files.size + created.length} file(s)). ${(p.rationale || '').slice(0, 200)}`, 'Apply', 'Discard');
  if (choice === 'Apply') await vscode.workspace.applyEdit(edit);   // undoable with Ctrl+Z
}
const cfg = () => vscode.workspace.getConfiguration('orion');

const readCookies = (res) =>
  (typeof res.headers.getSetCookie === 'function' ? res.headers.getSetCookie() : [res.headers.get('set-cookie') || ''])
    .map((c) => c.split(';')[0]).filter(Boolean).join('; ');

async function login(ctx) {
  // local dev stack: /me answers with the admin straight away (no password, no expiry)
  const me = await fetch(cfg().get('url') + '/api/auth/me').catch(() => null);
  if (me && me.ok && (await me.json()).bypass) { cookie = readCookies(me); return; }

  const password = await ctx.secrets.get('orion.password');
  if (!password) throw new Error('Run "ORION: Set password" first');
  const res = await fetch(cfg().get('url') + '/api/auth/login', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: cfg().get('username'), password }),
  });
  if (!res.ok) throw new Error('ORION login failed: HTTP ' + res.status);
  cookie = readCookies(res);
}

async function call(ctx, method, url, body, retry = true) {
  if (!cookie) await login(ctx);
  const csrf = decodeURIComponent((/XSRF-TOKEN=([^;]+)/.exec(cookie) || [])[1] || '');
  const res = await fetch(cfg().get('url') + url, {
    method,
    headers: { Cookie: cookie, 'Content-Type': 'application/json', ...(method === 'GET' ? {} : { 'X-XSRF-TOKEN': csrf }) },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (res.status === 401 && retry) { cookie = ''; return call(ctx, method, url, body, false); }
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return res.status === 204 ? null : res.json();
}

function parse(loc) {
  const m = /^(.+?):(\d+)(?:\s+\((.*)\))?\s*$/.exec(loc);
  return m ? { file: m[1].replace(/\\/g, '/'), line: Number(m[2]), fn: m[3] || '' } : null;
}

async function resolve(file, fn) {
  const key = file + '|' + fn;
  const hit = resolved.get(key);
  if (hit && (hit.uri || Date.now() - hit.at < 120_000)) return hit.uri;   // a miss is retried after 2 min
  const base = path.posix.basename(file);
  const hits = await vscode.workspace.findFiles('**/' + base, '**/{node_modules,target,dist,build,.git}/**', 20);
  let best = null;
  if (hits.length) {
    const want = file.split('/').filter(Boolean);
    const pkg = fn.replace(/\.[^.]*$/, '').replace(/\./g, '/');
    let bestScore = -1;
    for (const h of hits) {
      const parts = h.path.split('/');
      let score = 0;
      for (let i = 1; i <= Math.min(parts.length, want.length) && parts[parts.length - i] === want[want.length - i]; i++) score++;
      if (pkg && h.path.includes(pkg)) score += 100;
      if (score > bestScore) { best = h; bestScore = score; }
    }
  }
  resolved.set(key, { uri: best, at: Date.now() });
  return best;
}

async function refresh(ctx, status) {
  try {
    const data = await call(ctx, 'GET', '/api/findings/locations?limit=300');
    const byFile = new Map();
    const next = [];
    for (const r of data) {
      const p = parse(r.codeLocation);
      const uri = p && (await resolve(p.file, p.fn));
      if (!uri) continue;
      const line = Math.max(0, p.line - 1);
      const row = { ...r, uri, line };
      next.push(row);
      const d = new vscode.Diagnostic(new vscode.Range(line, 0, line, 1000),
        `[${r.type}] ${r.title} (${r.occurrences}x, worst ${r.maxImpactMs} ms, service ${r.service})`, SEVERITY[r.severity] ?? 1);
      d.source = 'ORION'; d.code = '#' + r.id;
      const k = uri.toString();
      if (!byFile.has(k)) byFile.set(k, { uri, list: [] });
      byFile.get(k).list.push(d);
    }
    notifyNew(next);
    rows = next;
    failures = 0;
    diagnostics.clear();
    for (const { uri, list } of byFile.values()) diagnostics.set(uri, list);
    status.text = `$(pulse) ORION ${rows.length}`;
    status.tooltip = 'Open ORION findings with a code location';
    changed.fire();
  } catch (e) {
    failures++;
    status.text = '$(warning) ORION offline';
    status.tooltip = String((e && e.message) || e);
  }
}

const rowOf = (a) => (a && a.row ? a.row : a);

async function brief(ctx, row) {
  const f = await call(ctx, 'GET', `/api/findings/${row.id}`);
  const fence = '```';
  const out = [`# ${f.title}`, '', `- Service: ${f.service}`, `- ${f.type} (${f.severity}), seen ${f.occurrences}x`, '',
    f.summary, '', '## Evidence', fence + 'json', JSON.stringify(f.evidence, null, 2), fence, ''];
  for (const s of f.suggestions || []) {
    out.push(`## ${s.title}`, s.rationale, ...s.steps.map((x, i) => `${i + 1}. ${x}`));
    if (s.code) out.push('', fence + (s.codeLanguage || ''), s.code, fence);
    out.push('');
  }
  out.push('## Task', 'Apply the smallest safe fix at the code location above, add a regression test and explain the risk.');
  return out.join('\n');
}

class Tree {
  constructor() { this.onDidChangeTreeData = changed.event; }
  getTreeItem(r) {
    const t = new vscode.TreeItem(`[${r.severity}] ${r.title}`);
    t.description = `${r.service} - ${r.occurrences}x`;
    t.tooltip = `${r.type} - ${r.codeLocation}`;
    t.contextValue = 'finding';
    t.command = { command: 'vscode.open', title: 'Open', arguments: [r.uri, { selection: new vscode.Range(r.line, 0, r.line, 0) }] };
    t.row = r;
    return t;
  }
  getChildren() { return rows; }
}

class Lenses {
  constructor() { this.onDidChangeCodeLenses = changed.event; }
  provideCodeLenses(doc) {
    const out = [];
    for (const r of rows.filter((x) => x.uri.toString() === doc.uri.toString())) {
      const range = new vscode.Range(r.line, 0, r.line, 0);
      out.push(new vscode.CodeLens(range, { title: `ORION ${r.severity}: copy fix brief`, command: 'orion.copyBrief', arguments: [r] }),
        new vscode.CodeLens(range, { title: 'preview fix', command: 'orion.previewPatch', arguments: [r] }),
        new vscode.CodeLens(range, { title: 'acknowledge', command: 'orion.ack', arguments: [r] }),
        new vscode.CodeLens(range, { title: 'mute service 1h', command: 'orion.mute', arguments: [r] }));
    }
    return out;
  }
}

async function connectWorkspace(ctx) {
  const folder = vscode.workspace.workspaceFolders?.[0]?.uri.fsPath;
  if (!folder) throw new Error('Open a project folder first');
  const scan = await call(ctx, 'POST', '/api/connect/scan', { path: folder });
  let compose = scan.composeFiles[0];
  if (scan.composeFiles.length > 1) {
    const pick = await vscode.window.showQuickPick(scan.composeFiles.map((c) => c.file), { placeHolder: 'Which compose file?' });
    if (!pick) return;
    compose = scan.composeFiles.find((c) => c.file === pick);
  }
  const services = (compose ? compose.services : scan.bareServices)
    .filter((s) => s.instrumentable && !s.protectedService).map((s) => s.name);
  if (!services.length) throw new Error('ORION found no service to connect in this folder');
  const res = await call(ctx, 'POST', '/api/connect/apply', {
    path: folder, composeFile: compose ? compose.file : '', services, installJavaAgent: true,
    networkMode: process.platform === 'linux' ? 'orion-network' : 'host-gateway',
  });
  const merged = res.overlayFile && !res.upBash.includes(' -f ');
  const action = merged ? 'Run docker compose up -d' : undefined;
  const msg = `ORION connected ${services.join(', ')}. ` + (merged
    ? 'Start the app the way you always do (run it once now so the containers are recreated).'
    : 'Start the app as usual.');
  const choice = await (action ? vscode.window.showInformationMessage(msg, action) : vscode.window.showInformationMessage(msg));
  if (choice === action) {
    const t = vscode.window.createTerminal({ name: 'ORION connect', cwd: compose ? require('path').dirname(require('path').join(folder, compose.file)) : folder });
    t.show(); t.sendText('docker compose up -d');
  }
}

function activate(ctx) {
  const status = vscode.window.createStatusBarItem(vscode.StatusBarAlignment.Left);
  status.command = 'orion.refresh';
  status.show();
  const tick = () => refresh(ctx, status);
  const act = (fn) => async (a) => {
    try { await fn(rowOf(a)); await tick(); } catch (e) { vscode.window.showErrorMessage('ORION: ' + e.message); }
  };
  ctx.subscriptions.push(
    diagnostics, status, changed,
    vscode.window.registerTreeDataProvider('orion.findings', new Tree()),
    vscode.languages.registerCodeLensProvider({ scheme: 'file' }, new Lenses()),
    vscode.commands.registerCommand('orion.refresh', tick),
    vscode.commands.registerCommand('orion.setPassword', async () => {
      const p = await vscode.window.showInputBox({ prompt: 'ORION password', password: true });
      if (p) { await ctx.secrets.store('orion.password', p); cookie = ''; tick(); }
    }),
    vscode.commands.registerCommand('orion.copyBrief', act(async (r) => {
      await vscode.env.clipboard.writeText(await brief(ctx, r));
      vscode.window.showInformationMessage('Fix brief copied: paste it into your AI assistant.');
    })),
    vscode.commands.registerCommand('orion.ack', act((r) => call(ctx, 'POST', `/api/findings/${r.id}/status`, { status: 'ACKNOWLEDGED' }))),
    vscode.commands.registerCommand('orion.resolve', act((r) => call(ctx, 'POST', `/api/findings/${r.id}/status`, { status: 'RESOLVED' }))),
    vscode.commands.registerCommand('orion.mute', act((r) => call(ctx, 'POST', '/api/mutes', { service: r.service, minutes: 60, reason: 'muted from VS Code' }))),
    vscode.commands.registerCommand('orion.connectWorkspace', act(() => connectWorkspace(ctx))),
    vscode.commands.registerCommand('orion.openUi', () => vscode.env.openExternal(vscode.Uri.parse(cfg().get('url')))),
    vscode.workspace.registerTextDocumentContentProvider('orion-preview', previewProvider),
    vscode.languages.registerHoverProvider({ scheme: 'file' }, new Hovers()),
    vscode.commands.registerCommand('orion.previewPatch', act((r) => previewPatch(ctx, r))),
    vscode.commands.registerCommand('orion.stopStack', () => {
      const cwd = cfg().get('stackPath');
      if (!cwd) return vscode.window.showWarningMessage('Set "orion.stackPath" to your ORION folder first.');
      const t = vscode.window.createTerminal({ name: 'ORION', cwd });
      t.show(); t.sendText('docker compose stop');   // frees the RAM when you are not debugging
    }),
    vscode.commands.registerCommand('orion.startStack', () => {
      const cwd = cfg().get('stackPath');
      if (!cwd) return vscode.window.showWarningMessage('Set "orion.stackPath" to your ORION folder first.');
      const t = vscode.window.createTerminal({ name: 'ORION', cwd });
      t.show(); t.sendText('docker compose up -d');
    }),
    vscode.workspace.onDidChangeWorkspaceFolders(() => resolved.clear()),
    vscode.window.onDidChangeWindowState((s) => { if (s.focused) tick(); }));
  let timer;
  const loop = async () => {
    if (vscode.window.state.focused) await tick();
    const base = Math.max(10, cfg().get('pollSeconds')) * 1000;
    timer = setTimeout(loop, Math.min(300_000, base * 2 ** Math.min(failures, 4)));   // offline: back off, never hammer
  };
  loop();
  ctx.subscriptions.push({ dispose: () => clearTimeout(timer) });
}

module.exports = { activate };
