// runs in the page before orion-web.js; the collector accepts localhost origins only (see otel-collector-config.yaml)
window.ORION_WEB = {
  service: 'web-' + location.host.replace(/[^a-z0-9_-]/gi, '-'),
  endpoint: 'http://localhost:52318/v1/traces',
};
