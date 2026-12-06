(() => {
  'use strict';

  if (window.__cinderDispatched) return;
  window.__cinderDispatched = true;

  const href = window.location.href || '';
  if (href.startsWith('https://cinder.internal/')) return;

  const SCRIPTS = /*__CINDER_SCRIPTS__*/[];
  const bridge = window.__cinderBridge || null;
  const isTopFrame = window === window.top;

  const pendingXhr = new Map();
  let xhrSeq = 0;

  Object.defineProperty(window, '__cinderXhrCallback', {
    value: function (requestId, eventType, response) {
      const cb = pendingXhr.get(requestId);
      if (!cb) return;
      pendingXhr.delete(requestId);
      if (typeof window.__cinderDevToolsNotify === 'function' && cb.dtMeta) {
        window.__cinderDevToolsNotify('network', {
          id: requestId,
          method: cb.dtMeta.method,
          url: cb.dtMeta.url,
          type: 'gm-xhr',
          status: eventType === 'error' ? -1 : Number(response.status || 0),
          statusText: response.statusText || '',
          durationMs: Math.round(performance.now() - cb.dtMeta.started),
          reqHeaders: cb.dtMeta.headers,
          reqBody: cb.dtMeta.data || '',
          resHeaders: { raw: response.responseHeaders || '' },
          resBody: (response.responseText || response.error || '').slice(0, 16384),
          timestamp: Date.now(),
        });
      }
      try {
        if (typeof cb.onreadystatechange === 'function') cb.onreadystatechange(response);
        if (eventType === 'load' && typeof cb.onload === 'function') {
          cb.onload(response);
        } else if (eventType === 'timeout' && typeof cb.ontimeout === 'function') {
          cb.ontimeout(response);
        } else if (eventType === 'error' && typeof cb.onerror === 'function') {
          cb.onerror(response);
        }
      } catch (err) {
        console.error('[Cinder] GM_xmlhttpRequest callback error:', err);
      }
    },
    configurable: false,
    enumerable: false,
    writable: false,
  });

  function testAny(patterns, url) {
    if (!patterns || patterns.length === 0) return false;
    for (let i = 0; i < patterns.length; i += 1) {
      const p = patterns[i];
      if (new RegExp(p.source, p.flags).test(url)) return true;
    }
    return false;
  }

  function matchesUrl(script, url) {
    if (!url) return false;
    if (testAny(script.excludeMatches, url)) return false;
    if (testAny(script.excludes, url)) return false;
    if (script.catchAll) return true;
    if (script.matches.length + script.includes.length === 0) return false;
    return testAny(script.matches, url) || testAny(script.includes, url);
  }

  function makeGmApi(script) {
    const uuid = script.uuid;
    const grants = new Set((script.grants || []).map((g) => String(g).toLowerCase()));

    const GM_info = Object.freeze({
      scriptHandler: 'Cinder',
      version: '0.1.0',
      script: Object.freeze({
        name: script.name,
        namespace: script.namespace,
        version: script.version,
        description: script.description,
        runAt: script.runAt,
        grants: Object.freeze([...(script.grants || [])]),
        connects: Object.freeze([...(script.connects || [])]),
      }),
    });

    const GM_log = function (...args) {
      const msg = args.map((a) => (typeof a === 'string' ? a : JSON.stringify(a))).join(' ');
      if (bridge && typeof bridge.gmLog === 'function') {
        bridge.gmLog(uuid, 'info', msg);
      }
      console.log(`[Cinder:${script.displayName}]`, ...args);
    };

    const GM_addStyle = function (css) {
      const style = document.createElement('style');
      style.textContent = String(css);
      (document.head || document.documentElement || document).appendChild(style);
      return style;
    };

    const GM_getValue = grants.has('gm_getvalue')
      ? function (key, defaultValue) {
          if (!bridge) return defaultValue;
          const raw = bridge.gmGetValue(uuid, String(key));
          if (raw === null || raw === undefined) return defaultValue;
          try {
            return JSON.parse(raw);
          } catch {
            return raw;
          }
        }
      : undefined;

    const GM_setValue = grants.has('gm_setvalue')
      ? function (key, value) {
          if (!bridge) return;
          const serialized = value === undefined ? 'null' : JSON.stringify(value);
          bridge.gmSetValue(uuid, String(key), serialized);
        }
      : undefined;

    const GM_deleteValue = grants.has('gm_deletevalue')
      ? function (key) {
          if (!bridge) return;
          bridge.gmDeleteValue(uuid, String(key));
        }
      : undefined;

    const GM_listValues = grants.has('gm_listvalues')
      ? function () {
          if (!bridge) return [];
          try {
            return JSON.parse(bridge.gmListValues(uuid));
          } catch {
            return [];
          }
        }
      : undefined;

    const GM_xmlhttpRequest = grants.has('gm_xmlhttprequest')
      ? function (details) {
          if (!details || !details.url) {
            throw new Error('GM_xmlhttpRequest requires details.url');
          }
          const requestId = `req_${++xhrSeq}_${Date.now()}`;
          const method = details.method || 'GET';
          const targetUrl = String(details.url);
          const reqHeaders = details.headers || {};
          const reqData = details.data !== undefined && details.data !== null ? String(details.data) : null;
          const dtMeta = {
            method,
            url: targetUrl,
            headers: reqHeaders,
            data: reqData,
            started: performance.now(),
          };
          pendingXhr.set(requestId, {
            onload: details.onload,
            onerror: details.onerror,
            ontimeout: details.ontimeout,
            onreadystatechange: details.onreadystatechange,
            dtMeta,
          });
          if (typeof window.__cinderDevToolsNotify === 'function') {
            window.__cinderDevToolsNotify('network', {
              id: requestId,
              method,
              url: targetUrl,
              type: 'gm-xhr',
              status: 0,
              durationMs: 0,
              reqHeaders,
              reqBody: reqData || '',
              resHeaders: {},
              resBody: '',
              timestamp: Date.now(),
            });
          }
          const payload = JSON.stringify({
            method,
            url: targetUrl,
            headers: reqHeaders,
            data: reqData,
            timeout: typeof details.timeout === 'number' ? details.timeout : 30000,
          });
          if (bridge) {
            bridge.gmXmlHttpRequest(uuid, requestId, window.location.href, payload);
          } else {
            window.__cinderXhrCallback(requestId, 'error', {
              readyState: 4,
              status: 0,
              statusText: '',
              responseHeaders: '',
              responseText: '',
              error: 'Cinder bridge unavailable',
            });
          }
          return {
            abort: () => {
              pendingXhr.delete(requestId);
            },
          };
        }
      : undefined;

    return {
      unsafeWindow: window,
      GM_info,
      GM_log,
      GM_addStyle,
      GM_getValue,
      GM_setValue,
      GM_deleteValue,
      GM_listValues,
      GM_xmlhttpRequest,
    };
  }

  function runScript(script) {
    try {
      const requires = script.requireBodies && script.requireBodies.length > 0
        ? `${script.requireBodies.join('\n;\n')}\n;\n`
        : '';
      const body = `${requires}${script.code}`;

      if (script.grantNone) {
        const fn = new Function(
          'unsafeWindow',
          'GM_info',
          'GM_log',
          'GM_addStyle',
          'GM_getValue',
          'GM_setValue',
          'GM_deleteValue',
          'GM_listValues',
          'GM_xmlhttpRequest',
          body,
        );
        fn(window, undefined, undefined, undefined, undefined, undefined, undefined, undefined, undefined);
      } else {
        const gm = makeGmApi(script);
        const fn = new Function(
          'unsafeWindow',
          'GM_info',
          'GM_log',
          'GM_addStyle',
          'GM_getValue',
          'GM_setValue',
          'GM_deleteValue',
          'GM_listValues',
          'GM_xmlhttpRequest',
          body,
        );
        fn(
          gm.unsafeWindow,
          gm.GM_info,
          gm.GM_log,
          gm.GM_addStyle,
          gm.GM_getValue,
          gm.GM_setValue,
          gm.GM_deleteValue,
          gm.GM_listValues,
          gm.GM_xmlhttpRequest,
        );
      }
    } catch (err) {
      console.error(`[Cinder] Error in ${script.displayName}:`, err);
    }
  }

  Object.defineProperty(window, '__cinderRunScript', {
    value: runScript,
    configurable: false,
    enumerable: false,
    writable: false,
  });

  const byStage = {
    'document-start': [],
    'document-body': [],
    'document-end': [],
    'document-idle': [],
  };

  for (let i = 0; i < SCRIPTS.length; i += 1) {
    const script = SCRIPTS[i];
    if (!script.enabled || script.contextMenu) continue;
    if (script.noframes && !isTopFrame) continue;
    if (!matchesUrl(script, href)) continue;
    const list = byStage[script.runAt] || byStage['document-idle'];
    list.push(script);
  }

  function runList(list) {
    for (let i = 0; i < list.length; i += 1) {
      runScript(list[i]);
    }
  }

  // 1. document-start (immediate)
  if (byStage['document-start'].length > 0) {
    runList(byStage['document-start']);
  }

  // 2. document-body (synthetic MutationObserver)
  if (byStage['document-body'].length > 0) {
    let bodyRan = false;
    const triggerBody = () => {
      if (bodyRan) return;
      bodyRan = true;
      runList(byStage['document-body']);
    };
    if (document.body) {
      triggerBody();
    } else {
      const target = document.documentElement || document;
      const observer = new MutationObserver(() => {
        if (document.body) {
          observer.disconnect();
          triggerBody();
        }
      });
      observer.observe(target, { childList: true, subtree: true });
      document.addEventListener('DOMContentLoaded', () => {
        observer.disconnect();
        triggerBody();
      }, { once: true });
    }
  }

  // 3. document-end (DOMContentLoaded)
  if (byStage['document-end'].length > 0) {
    if (document.readyState === 'interactive' || document.readyState === 'complete') {
      runList(byStage['document-end']);
    } else {
      document.addEventListener('DOMContentLoaded', () => {
        runList(byStage['document-end']);
      }, { once: true });
    }
  }

  // 4. document-idle (after load)
  if (byStage['document-idle'].length > 0) {
    const scheduleIdle = () => setTimeout(() => runList(byStage['document-idle']), 0);
    if (document.readyState === 'complete') {
      scheduleIdle();
    } else {
      window.addEventListener('load', scheduleIdle, { once: true });
    }
  }
})();
