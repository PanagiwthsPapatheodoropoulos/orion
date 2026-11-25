// tabs the user switched telemetry on for; re-injected on every navigation / reload of that tab
async function tabs() { return (await chrome.storage.session.get({ on: [] })).on; }

chrome.tabs.onUpdated.addListener(async (id, info) => {
  if (info.status !== 'loading' || !(await tabs()).includes(id)) return;
  try {
    await chrome.scripting.executeScript({
      target: { tabId: id }, files: ['config.js', 'orion-web.js'], world: 'MAIN', injectImmediately: true,
    });
  } catch (e) { /* tab navigated away from localhost */ }
});

chrome.tabs.onRemoved.addListener(async (id) => {
  await chrome.storage.session.set({ on: (await tabs()).filter((t) => t !== id) });
});

chrome.runtime.onMessage.addListener((msg, _s, reply) => {
  (async () => {
    const on = await tabs();
    const next = msg.enable ? [...new Set([...on, msg.tabId])] : on.filter((t) => t !== msg.tabId);
    await chrome.storage.session.set({ on: next });
    if (msg.enable) {
      await chrome.scripting.executeScript({ target: { tabId: msg.tabId }, files: ['config.js', 'orion-web.js'], world: 'MAIN' });
    }
    reply({ ok: true });
  })();
  return true;
});
