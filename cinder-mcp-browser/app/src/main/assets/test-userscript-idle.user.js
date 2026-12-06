// ==UserScript==
// @name        Cinder Proof: Idle Stage
// @namespace   dev.cinder.browser
// @version     1.0.0
// @description Proves the dispatcher's document-idle stage scheduler fires after document-start.
// @match       http://cinder.test/*
// @run-at      document-idle
// @grant       GM_log
// ==/UserScript==

(function () {
  const startSeen = !!window.__cinderStartCapture;
  const info = {
    stage: 'document-idle',
    readyState: document.readyState,
    hasBody: !!document.body,
    startMarkerAlreadyPresent: !!document.getElementById('cinder-marker-start'),
    sawStartCapture: startSeen,
    timestamp: Date.now(),
  };

  GM_log('document-idle fired', JSON.stringify(info));

  const host = document.getElementById('cinder-proof-host') || document.body;
  if (!host) return;

  const card = document.createElement('div');
  card.id = 'cinder-marker-idle';
  card.className = 'card';

  const labelEl = document.createElement('div');
  labelEl.className = 'label';
  labelEl.textContent = '4. @run-at document-idle';
  card.appendChild(labelEl);

  const statusEl = document.createElement('div');
  const ok = info.readyState === 'complete' && info.sawStartCapture;
  statusEl.className = ok ? 'ok' : 'warn';
  statusEl.textContent = ok
    ? `PASS — fired at readyState=${info.readyState} after document-start`
    : `WARN — readyState=${info.readyState}, sawStart=${info.sawStartCapture}`;
  card.appendChild(statusEl);

  const pre = document.createElement('pre');
  pre.textContent = JSON.stringify(info, null, 2);
  card.appendChild(pre);

  host.appendChild(card);
})();
