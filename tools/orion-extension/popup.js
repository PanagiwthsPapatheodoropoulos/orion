const $ = (id) => document.getElementById(id);
const DEFAULT = 'http://localhost:52305';
const base = async () => ((await chrome.storage.local.get({ url: DEFAULT })).url || DEFAULT).replace(/\/+$/, '');

async function api(path) {
  const r = await fetch((await base()) + '/api' + path, { credentials: 'include' });
  if (!r.ok) throw new Error('HTTP ' + r.status + ' (log in to ORION in this browser first)');
  return r.json();
}

(async () => {
  $('url').value = await base();
  $('url').onchange = () => chrome.storage.local.set({ url: $('url').value.trim() });
  try {
    const rows = await api('/findings?limit=8');
    $('list').innerHTML = rows.length ? '' : 'No open findings.';
    rows.forEach((f) => {
      const d = document.createElement('div');
      d.className = 'f';
      d.innerHTML = '<span class="sev"></span> <span class="t"></span>';
      d.querySelector('.sev').textContent = '[' + f.severity + ']';
      d.querySelector('.t').textContent = f.service + ': ' + f.title;   // textContent: never inject server text as HTML
      $('list').appendChild(d);
    });
  } catch (e) { $('list').textContent = e.message; }
})();

$('copy').onclick = async () => {
  try {
    const r = await api('/findings/report/full');
    await navigator.clipboard.writeText(r.markdown);
    $('msg').textContent = 'Copied ' + r.findings + ' finding(s), ' + Math.round(r.markdown.length / 1000) + ' KB.';
  } catch (e) { $('msg').textContent = e.message; }
};

let enabled = false;
$('inst').onclick = async () => {
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  if (!tab || !/^http:\/\/(localhost|127\.0\.0\.1)/.test(tab.url || '')) { $('msg').textContent = 'Only localhost tabs can be instrumented.'; return; }
  enabled = !enabled;
  await chrome.runtime.sendMessage({ tabId: tab.id, enable: enabled });
  $('inst').textContent = enabled ? 'Stop instrumenting this tab' : 'Instrument this tab';
  $('msg').textContent = enabled ? 'Active. Reload the tab to also capture page load.' : 'Removed on the next reload.';
};
