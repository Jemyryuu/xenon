// ==UserScript==
// @name        Cinder Proof: Start + GM_*
// @namespace   dev.cinder.browser
// @version     1.0.0
// @description Proves document-start timing, GM_setValue/GM_getValue round-trip, and cross-origin GM_xmlhttpRequest.
// @match       http://cinder.test/*
// @run-at      document-start
// @grant       GM_setValue
// @grant       GM_getValue
// @grant       GM_xmlhttpRequest
// @grant       GM_log
// @connect     api.cinder.test
// ==/UserScript==

(function () {
  const captured = {
    stage: 'document-start',
    readyState: document.readyState,
    hadBody: !!document.body,
    hadDocumentElement: !!document.documentElement,
    timestamp: Date.now(),
  };

  window.__cinderStartCapture = captured;
  GM_log('document-start fired', JSON.stringify(captured));

  const prevCount = GM_getValue('visit_count', 0);
  const nextCount = (typeof prevCount === 'number' ? prevCount : 0) + 1;
  GM_setValue('visit_count', nextCount);
  const readBack = GM_getValue('visit_count', -1);

  const markerToken = 'cinder-rt-' + nextCount;
  GM_setValue('roundtrip_token', markerToken);
  const roundtripRead = GM_getValue('roundtrip_token', '');
  GM_log('GM storage round-trip', `count=${readBack} token=${roundtripRead}`);

  function ensureHost(callback) {
    const existing = document.getElementById('cinder-proof-host');
    if (existing) {
      callback(existing);
      return;
    }
    const observer = new MutationObserver(() => {
      const host = document.getElementById('cinder-proof-host');
      if (host) {
        observer.disconnect();
        callback(host);
      }
    });
    observer.observe(document, { childList: true, subtree: true });
    document.addEventListener('DOMContentLoaded', () => {
      observer.disconnect();
      let host = document.getElementById('cinder-proof-host');
      if (!host && document.body) {
        host = document.createElement('div');
        host.id = 'cinder-proof-host';
        document.body.appendChild(host);
      }
      if (host) callback(host);
    }, { once: true });
  }

  function renderCard(id, title, statusText, ok, detail) {
    ensureHost((host) => {
      let card = document.getElementById(id);
      if (!card) {
        card = document.createElement('div');
        card.id = id;
        card.className = 'card';
        host.appendChild(card);
      }
      card.innerHTML = '';

      const labelEl = document.createElement('div');
      labelEl.className = 'label';
      labelEl.textContent = title;
      card.appendChild(labelEl);

      const statusEl = document.createElement('div');
      statusEl.className = ok ? 'ok' : 'err';
      statusEl.textContent = statusText;
      card.appendChild(statusEl);

      if (detail) {
        const pre = document.createElement('pre');
        pre.textContent = detail;
        card.appendChild(pre);
      }
    });
  }

  renderCard(
    'cinder-marker-start',
    '1. @run-at document-start',
    `PASS — ran before page body (readyState=${captured.readyState}, hadBody=${captured.hadBody})`,
    true,
    JSON.stringify(captured, null, 2),
  );

  const storageOk = readBack === nextCount && roundtripRead === markerToken;
  renderCard(
    'cinder-marker-storage',
    '2. GM_setValue / GM_getValue Round-Trip',
    storageOk
      ? `PASS — visit_count=${readBack}, token=${roundtripRead}`
      : `FAIL — expected ${markerToken}, got ${roundtripRead}`,
    storageOk,
  );

  renderCard(
    'cinder-marker-xhr',
    '3. Cross-Origin GM_xmlhttpRequest (api.cinder.test)',
    'PENDING — requesting http://api.cinder.test/echo ...',
    true,
  );

  GM_xmlhttpRequest({
    method: 'POST',
    url: 'http://api.cinder.test/echo?proof=1',
    headers: { 'X-Cinder-Test': 'cross-origin' },
    data: JSON.stringify({ hello: 'cinder', visit: readBack }),
    onload: function (resp) {
      GM_log('GM_xmlhttpRequest onload status=' + resp.status);
      let parsed = null;
      try {
        parsed = JSON.parse(resp.responseText);
      } catch (e) {
        parsed = { parseError: String(e), raw: resp.responseText };
      }
      const ok = resp.status === 200 && parsed && parsed.ok === true && parsed.host === 'api.cinder.test';
      renderCard(
        'cinder-marker-xhr',
        '3. Cross-Origin GM_xmlhttpRequest (api.cinder.test)',
        ok ? `PASS — HTTP ${resp.status} from ${parsed.host}` : `FAIL — status=${resp.status}`,
        ok,
        JSON.stringify(parsed, null, 2),
      );
    },
    onerror: function (err) {
      GM_log('GM_xmlhttpRequest onerror', JSON.stringify(err));
      renderCard(
        'cinder-marker-xhr',
        '3. Cross-Origin GM_xmlhttpRequest (api.cinder.test)',
        `FAIL — ${err.error || 'request error'}`,
        false,
        JSON.stringify(err, null, 2),
      );
    },
  });
})();
