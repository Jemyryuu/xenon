(() => {
  'use strict';

  if (window.__cinderDtAgent) return;
  const href = window.location.href || '';
  if (
    href.startsWith('https://cinder.internal/') &&
    !href.startsWith('https://cinder.internal/test')
  ) {
    return;
  }

  const receiver = window.__cinderDevToolsPage || null;
  const nodeMap = new Map();
  const idMap = new WeakMap();
  let nextNodeId = 1;
  let netSeq = 0;
  let pickerActive = false;
  let overlayEl = null;
  let domNotifyTimer = null;
  let liveOverrideStyle = null;
  let lastEvalResult = undefined;

  function emit(type, payload) {
    if (!receiver || typeof receiver.postEvent !== 'function') return;
    try {
      receiver.postEvent(type, JSON.stringify(payload));
    } catch (_) {
      // Ignore serialization failures on exotic host objects.
    }
  }

  function safeFormat(val, depth = 0) {
    if (val === undefined) return 'undefined';
    if (val === null) return 'null';
    if (typeof val === 'string') return depth === 0 ? val : JSON.stringify(val);
    if (typeof val === 'number' || typeof val === 'boolean' || typeof val === 'bigint') {
      return String(val);
    }
    if (typeof val === 'function') return `ƒ ${val.name || 'anonymous'}()`;
    if (val instanceof Error) return `${val.name}: ${val.message}`;
    if (val instanceof Element) {
      const id = val.id ? `#${val.id}` : '';
      const cls = typeof val.className === 'string' && val.className.trim()
        ? '.' + val.className.trim().split(/\s+/).slice(0, 2).join('.')
        : '';
      return `<${val.tagName.toLowerCase()}${id}${cls}>`;
    }
    if (depth >= 2) return Array.isArray(val) ? `[Array(${val.length})]` : '[Object]';
    try {
      if (Array.isArray(val)) {
        const items = val.slice(0, 12).map((item) => safeFormat(item, depth + 1));
        if (val.length > 12) items.push(`…+${val.length - 12}`);
        return `[${items.join(', ')}]`;
      }
      const keys = Object.keys(val).slice(0, 10);
      const pairs = keys.map((k) => `${k}: ${safeFormat(val[k], depth + 1)}`);
      if (Object.keys(val).length > 10) pairs.push('…');
      return `{${pairs.join(', ')}}`;
    } catch {
      return String(val);
    }
  }

  // -- Console Hooks -------------------------------------------------------

  ['log', 'info', 'warn', 'error', 'debug'].forEach((level) => {
    const orig = console[level];
    console[level] = function (...args) {
      emit('console', {
        level,
        text: args.map((a) => safeFormat(a, 0)).join(' '),
        source: 'page',
        timestamp: Date.now(),
      });
      if (typeof orig === 'function') return orig.apply(this, args);
    };
  });

  window.addEventListener('error', (ev) => {
    emit('console', {
      level: 'error',
      text: `${ev.message || 'Uncaught error'} (${ev.filename || 'inline'}:${ev.lineno || 0})`,
      source: 'error',
      timestamp: Date.now(),
    });
  });

  window.addEventListener('unhandledrejection', (ev) => {
    emit('console', {
      level: 'error',
      text: `Unhandled Promise rejection: ${safeFormat(ev.reason, 0)}`,
      source: 'error',
      timestamp: Date.now(),
    });
  });

  // -- Network Hooks (fetch + XHR + GM_xmlhttpRequest) ---------------------

  function headersToObj(headers) {
    const out = {};
    if (!headers) return out;
    if (typeof headers.forEach === 'function') {
      headers.forEach((v, k) => { out[k] = v; });
    } else if (typeof headers === 'object') {
      Object.keys(headers).forEach((k) => { out[k] = String(headers[k]); });
    }
    return out;
  }

  if (typeof window.fetch === 'function') {
    const origFetch = window.fetch;
    window.fetch = function (input, init) {
      const id = `net_${++netSeq}_${Date.now()}`;
      const url = typeof input === 'string' ? input : (input && input.url) || '';
      const method = ((init && init.method) || (input && input.method) || 'GET').toUpperCase();
      const reqHeaders = headersToObj((init && init.headers) || (input && input.headers));
      const reqBody = init && init.body ? String(init.body).slice(0, 8192) : '';
      const started = performance.now();

      emit('network', {
        id,
        method,
        url,
        type: 'fetch',
        status: 0,
        durationMs: 0,
        reqHeaders,
        reqBody,
        resHeaders: {},
        resBody: '',
        timestamp: Date.now(),
      });

      return origFetch.apply(this, arguments).then(
        (response) => {
          const durationMs = Math.round(performance.now() - started);
          const resHeaders = headersToObj(response.headers);
          const clone = response.clone();
          clone.text().then(
            (text) => {
              emit('network', {
                id,
                method,
                url: response.url || url,
                type: 'fetch',
                status: response.status,
                statusText: response.statusText || '',
                durationMs,
                reqHeaders,
                reqBody,
                resHeaders,
                resBody: text.slice(0, 16384),
                timestamp: Date.now(),
              });
            },
            () => {
              emit('network', {
                id,
                method,
                url: response.url || url,
                type: 'fetch',
                status: response.status,
                statusText: response.statusText || '',
                durationMs,
                reqHeaders,
                reqBody,
                resHeaders,
                resBody: '[binary or unreadable body]',
                timestamp: Date.now(),
              });
            },
          );
          return response;
        },
        (err) => {
          emit('network', {
            id,
            method,
            url,
            type: 'fetch',
            status: -1,
            statusText: String(err),
            durationMs: Math.round(performance.now() - started),
            reqHeaders,
            reqBody,
            resHeaders: {},
            resBody: String(err),
            timestamp: Date.now(),
          });
          throw err;
        },
      );
    };
  }

  const OrigXHR = window.XMLHttpRequest;
  if (OrigXHR) {
    const origOpen = OrigXHR.prototype.open;
    const origSend = OrigXHR.prototype.send;
    const origSetHeader = OrigXHR.prototype.setRequestHeader;

    OrigXHR.prototype.open = function (method, url) {
      this.__dtMeta = {
        id: `net_${++netSeq}_${Date.now()}`,
        method: String(method || 'GET').toUpperCase(),
        url: String(url || ''),
        reqHeaders: {},
      };
      return origOpen.apply(this, arguments);
    };

    OrigXHR.prototype.setRequestHeader = function (k, v) {
      if (this.__dtMeta) this.__dtMeta.reqHeaders[k] = v;
      return origSetHeader.apply(this, arguments);
    };

    OrigXHR.prototype.send = function (body) {
      const meta = this.__dtMeta;
      if (meta) {
        const started = performance.now();
        const reqBody = body ? String(body).slice(0, 8192) : '';
        emit('network', {
          id: meta.id,
          method: meta.method,
          url: meta.url,
          type: 'xhr',
          status: 0,
          durationMs: 0,
          reqHeaders: meta.reqHeaders,
          reqBody,
          resHeaders: {},
          resBody: '',
          timestamp: Date.now(),
        });
        this.addEventListener('loadend', () => {
          const resHeaders = {};
          try {
            const raw = this.getAllResponseHeaders() || '';
            raw.split(/\r?\n/).forEach((line) => {
              const idx = line.indexOf(':');
              if (idx > 0) resHeaders[line.slice(0, idx).trim()] = line.slice(idx + 1).trim();
            });
          } catch (_) {}
          emit('network', {
            id: meta.id,
            method: meta.method,
            url: this.responseURL || meta.url,
            type: 'xhr',
            status: this.status || -1,
            statusText: this.statusText || '',
            durationMs: Math.round(performance.now() - started),
            reqHeaders: meta.reqHeaders,
            reqBody,
            resHeaders,
            resBody: typeof this.responseText === 'string' ? this.responseText.slice(0, 16384) : '',
            timestamp: Date.now(),
          });
        });
      }
      return origSend.apply(this, arguments);
    };
  }

  Object.defineProperty(window, '__cinderDevToolsNotify', {
    value: function (type, payload) {
      emit(type, payload);
    },
    configurable: false,
    enumerable: false,
    writable: false,
  });

  // -- DOM Inspection & Live Editing ---------------------------------------

  function nodeIdOf(el) {
    let id = idMap.get(el);
    if (!id) {
      id = nextNodeId++;
      idMap.set(el, id);
      nodeMap.set(id, el);
    }
    return id;
  }

  function isOverlay(el) {
    return el && el.id === '__cinder_dt_overlay';
  }

  function serializeElement(el, depth = 0) {
    if (!el || isOverlay(el)) return null;
    const id = nodeIdOf(el);
    const attrs = [];
    if (el.attributes) {
      for (let i = 0; i < el.attributes.length; i += 1) {
        const a = el.attributes[i];
        attrs.push({ name: a.name, value: a.value });
      }
    }
    const children = [];
    let inlineText = '';
    if (el.childNodes) {
      for (let i = 0; i < el.childNodes.length; i += 1) {
        const child = el.childNodes[i];
        if (child.nodeType === 1) {
          if (depth < 14) {
            const ser = serializeElement(child, depth + 1);
            if (ser) children.push(ser);
          }
        } else if (child.nodeType === 3) {
          const trimmed = child.textContent.trim();
          if (trimmed && !inlineText) inlineText = trimmed.slice(0, 80);
        }
      }
    }
    return {
      nodeId: id,
      tag: el.tagName ? el.tagName.toLowerCase() : '#node',
      attrs,
      text: children.length === 0 ? inlineText : '',
      children,
    };
  }

  function ensureOverlay() {
    if (overlayEl && overlayEl.isConnected) return overlayEl;
    overlayEl = document.createElement('div');
    overlayEl.id = '__cinder_dt_overlay';
    overlayEl.style.cssText = [
      'position:fixed',
      'pointer-events:none',
      'z-index:2147483647',
      'background:rgba(143,209,79,0.22)',
      'border:2px solid #8fd14f',
      'box-sizing:border-box',
      'display:none',
    ].join(';');
    (document.body || document.documentElement).appendChild(overlayEl);
    return overlayEl;
  }

  function highlightElement(el) {
    if (!el || !el.getBoundingClientRect) return;
    const rect = el.getBoundingClientRect();
    const box = ensureOverlay();
    box.style.left = `${rect.left}px`;
    box.style.top = `${rect.top}px`;
    box.style.width = `${rect.width}px`;
    box.style.height = `${rect.height}px`;
    box.style.display = 'block';
  }

  function clearHighlight() {
    if (overlayEl) overlayEl.style.display = 'none';
  }

  function onPickerClick(ev) {
    if (!pickerActive) return;
    ev.preventDefault();
    ev.stopPropagation();
    const target = ev.target;
    if (!target || isOverlay(target)) return;
    pickerActive = false;
    document.removeEventListener('click', onPickerClick, true);
    highlightElement(target);
    const nid = nodeIdOf(target);
    emit('nodePicked', { nodeId: nid });
  }

  function inspectNodeData(nodeId) {
    const el = nodeMap.get(nodeId);
    if (!el || !el.isConnected) return { error: 'Node not found' };
    const inlineStyles = [];
    for (let i = 0; i < el.style.length; i += 1) {
      const prop = el.style[i];
      inlineStyles.push({ prop, value: el.style.getPropertyValue(prop) });
    }
    const cs = window.getComputedStyle(el);
    const rect = el.getBoundingClientRect();
    const computed = {
      display: cs.display,
      position: cs.position,
      color: cs.color,
      backgroundColor: cs.backgroundColor,
      fontSize: cs.fontSize,
      padding: `${cs.paddingTop} ${cs.paddingRight} ${cs.paddingBottom} ${cs.paddingLeft}`,
      margin: `${cs.marginTop} ${cs.marginRight} ${cs.marginBottom} ${cs.marginLeft}`,
      size: `${Math.round(rect.width)} x ${Math.round(rect.height)}`,
    };
    const attrs = [];
    for (let i = 0; i < el.attributes.length; i += 1) {
      attrs.push({ name: el.attributes[i].name, value: el.attributes[i].value });
    }
    let directText = '';
    for (let i = 0; i < el.childNodes.length; i += 1) {
      if (el.childNodes[i].nodeType === 3) directText += el.childNodes[i].textContent;
    }
    return {
      nodeId,
      tag: el.tagName.toLowerCase(),
      inlineStyles,
      computed,
      attrs,
      text: directText.trim(),
    };
  }

  function collectSources() {
    const files = [];
    files.push({
      key: 'doc:html',
      title: 'document.html (live)',
      kind: 'html',
      editable: false,
      content: document.documentElement ? document.documentElement.outerHTML : '',
    });
    const styles = document.querySelectorAll('style');
    styles.forEach((s, idx) => {
      if (s.id === '__cinder_dt_live_css') return;
      files.push({
        key: `style:${idx}`,
        title: `style[${idx}]${s.id ? '#' + s.id : ''}`,
        kind: 'css',
        editable: true,
        content: s.textContent || '',
      });
    });
    files.push({
      key: 'style:override',
      title: 'live-override.css (custom)',
      kind: 'css',
      editable: true,
      content: liveOverrideStyle ? liveOverrideStyle.textContent : '/* Live CSS rules apply immediately */\n',
    });
    const scripts = document.querySelectorAll('script');
    scripts.forEach((sc, idx) => {
      files.push({
        key: `script:${idx}`,
        title: sc.src ? sc.src.split('/').pop() || `script[${idx}]` : `inline-script[${idx}]`,
        kind: 'js',
        editable: !sc.src,
        content: sc.src ? `// External script: ${sc.src}` : (sc.textContent || ''),
      });
    });
    return files;
  }

  // Schedule throttled live DOM updates for Elements panel
  const domObserver = new MutationObserver((mutations) => {
    const meaningful = mutations.some((m) => !isOverlay(m.target));
    if (!meaningful) return;
    if (domNotifyTimer) return;
    domNotifyTimer = setTimeout(() => {
      domNotifyTimer = null;
      emit('domChanged', { timestamp: Date.now() });
    }, 220);
  });

  const attachObserver = () => {
    const target = document.documentElement || document;
    domObserver.observe(target, { childList: true, subtree: true, attributes: true });
  };
  if (document.documentElement) attachObserver();
  else document.addEventListener('DOMContentLoaded', attachObserver, { once: true });

  const handlers = {
    evalExpr({ expr }) {
      emit('console', { level: 'command', text: expr, source: 'repl', timestamp: Date.now() });
      try {
        const result = (0, eval)(expr.replace(/\b\$_\b/g, 'window.__cinderLastDtVal'));
        lastEvalResult = result;
        window.__cinderLastDtVal = result;
        const formatted = safeFormat(result, 0);
        emit('console', { level: 'result', text: formatted, source: 'repl', timestamp: Date.now() });
        return { ok: true, data: { formatted } };
      } catch (err) {
        const msg = err && err.stack ? String(err.stack) : String(err);
        emit('console', { level: 'error', text: msg, source: 'repl', timestamp: Date.now() });
        return { ok: false, error: String(err) };
      }
    },

    getDom() {
      const root = document.documentElement;
      return { ok: true, data: { tree: root ? serializeElement(root, 0) : null } };
    },

    inspectNode({ nodeId }) {
      return { ok: true, data: inspectNodeData(nodeId) };
    },

    highlightNode({ nodeId }) {
      const el = nodeMap.get(nodeId);
      if (el) highlightElement(el);
      return { ok: true, data: {} };
    },

    clearHighlight() {
      clearHighlight();
      return { ok: true, data: {} };
    },

    setPicker({ active }) {
      pickerActive = !!active;
      document.removeEventListener('click', onPickerClick, true);
      if (pickerActive) {
        document.addEventListener('click', onPickerClick, true);
      } else {
        clearHighlight();
      }
      return { ok: true, data: { active: pickerActive } };
    },

    setStyle({ nodeId, prop, value }) {
      const el = nodeMap.get(nodeId);
      if (!el) return { ok: false, error: 'Node not found' };
      if (!value) el.style.removeProperty(prop);
      else el.style.setProperty(prop, value);
      highlightElement(el);
      return { ok: true, data: inspectNodeData(nodeId) };
    },

    setAttr({ nodeId, name, value }) {
      const el = nodeMap.get(nodeId);
      if (!el) return { ok: false, error: 'Node not found' };
      if (value === null || value === '') el.removeAttribute(name);
      else el.setAttribute(name, value);
      return { ok: true, data: inspectNodeData(nodeId) };
    },

    setText({ nodeId, text }) {
      const el = nodeMap.get(nodeId);
      if (!el) return { ok: false, error: 'Node not found' };
      let replaced = false;
      for (let i = 0; i < el.childNodes.length; i += 1) {
        if (el.childNodes[i].nodeType === 3) {
          el.childNodes[i].textContent = text;
          replaced = true;
          break;
        }
      }
      if (!replaced) el.insertBefore(document.createTextNode(text), el.firstChild);
      return { ok: true, data: inspectNodeData(nodeId) };
    },

    deleteNode({ nodeId }) {
      const el = nodeMap.get(nodeId);
      if (!el || el === document.documentElement || el === document.body) {
        return { ok: false, error: 'Cannot delete root element' };
      }
      clearHighlight();
      el.remove();
      return { ok: true, data: {} };
    },

    getSources() {
      return { ok: true, data: { files: collectSources() } };
    },

    applyCss({ key, css }) {
      if (key === 'style:override') {
        if (!liveOverrideStyle || !liveOverrideStyle.isConnected) {
          liveOverrideStyle = document.createElement('style');
          liveOverrideStyle.id = '__cinder_dt_live_css';
          (document.head || document.documentElement).appendChild(liveOverrideStyle);
        }
        liveOverrideStyle.textContent = css;
        return { ok: true, data: {} };
      }
      if (key.startsWith('style:')) {
        const idx = Number(key.slice(6));
        const styles = document.querySelectorAll('style');
        if (styles[idx]) {
          styles[idx].textContent = css;
          return { ok: true, data: {} };
        }
      }
      return { ok: false, error: 'Style sheet not found' };
    },

    runSnippet({ code }) {
      try {
        (0, eval)(code);
        return { ok: true, data: {} };
      } catch (err) {
        return { ok: false, error: String(err) };
      }
    },

    snapshot({ max = 400, maxText = 6000 } = {}) {
      const limit = Math.max(1, Math.min(Number(max) || 400, 1000));
      const textLimit = Math.max(500, Math.min(Number(maxText) || 6000, 12000));
      const nodes = [];
      const seen = new Set();
      const selector = 'a[href], button, input, select, textarea, [role], [contenteditable=""], [contenteditable="true"]';

      function normalizeLabel(raw) {
        return String(raw || '').trim().replace(/\s+/g, ' ').slice(0, 120);
      }

      function isSensitiveField(el) {
        if (!el || !el.tagName) return false;
        const tag = el.tagName.toLowerCase();
        if (tag !== 'input' && tag !== 'textarea') return false;
        const type = (el.getAttribute('type') || '').toLowerCase();
        if (type === 'password') return true;
        const ac = (el.getAttribute('autocomplete') || '').toLowerCase();
        if (/(^|\s)(current-password|new-password|one-time-code|cc-number|cc-csc|cc-exp)/.test(ac)) {
          return true;
        }
        const hint = [
          el.getAttribute('name') || '',
          el.id || '',
          el.getAttribute('aria-label') || '',
          el.getAttribute('placeholder') || '',
        ].join(' ').toLowerCase();
        return /\b(password|passwd|passcode|cvc|cvv|csc|card[-_\s]?number|cc[-_\s]?num|otp|one[-_\s]?time[-_\s]?code|2fa|totp)\b/.test(hint);
      }

      function optionSiblingLabel(el) {
        const tag = (el.tagName || '').toLowerCase();
        const type = tag === 'input' ? (el.type || '').toLowerCase() : '';
        if (tag !== 'input' || (type !== 'radio' && type !== 'checkbox')) return '';

        const parent = el.parentElement;
        const optionBox = (el.closest && el.closest('.r0, .r1, .form-check, [data-region="answer"]')) || null;

        // Prefer dedicated Moodle/Bootstrap label nodes inside a single-input container
        const singleScopes = [];
        if (parent) {
          const parentInputs = parent.querySelectorAll('input[type="radio"], input[type="checkbox"]');
          if (parentInputs.length <= 1) singleScopes.push(parent);
        }
        if (optionBox && optionBox !== parent) {
          const boxInputs = optionBox.querySelectorAll('input[type="radio"], input[type="checkbox"]');
          if (boxInputs.length <= 1) singleScopes.push(optionBox);
        }
        for (let i = 0; i < singleScopes.length; i += 1) {
          const explicit = singleScopes[i].querySelector('[data-region="answer-label"], .form-check-label');
          if (explicit && explicit !== el && !explicit.contains(el)) {
            const txt = normalizeLabel(explicit.innerText || explicit.textContent);
            if (txt) return txt;
          }
        }

        // Check immediate/adjacent sibling label or text div/span inside container/parent
        const siblingParent = parent && parent.matches &&
          parent.matches('.r0, .r1, .form-check, [data-region="answer"], div, p, li, td')
          ? parent
          : optionBox;

        if (siblingParent) {
          let sib = el.nextElementSibling;
          while (sib) {
            if (sib.matches && sib.matches('input, button, select, textarea')) break;
            if (sib.matches && sib.matches('[data-region="answer-label"], .form-check-label, div, span, p, label')) {
              const txt = normalizeLabel(sib.innerText || sib.textContent);
              if (txt) return txt;
            }
            sib = sib.nextElementSibling;
          }
          let prev = el.previousElementSibling;
          while (prev) {
            if (prev.matches && prev.matches('input, button, select, textarea')) break;
            if (prev.matches && prev.matches('[data-region="answer-label"], .form-check-label, div, span, p, label')) {
              const txt = normalizeLabel(prev.innerText || prev.textContent);
              if (txt) return txt;
            }
            prev = prev.previousElementSibling;
          }
          const inputs = siblingParent.querySelectorAll('input[type="radio"], input[type="checkbox"]');
          if (inputs.length <= 1) {
            const txt = normalizeLabel(siblingParent.innerText || siblingParent.textContent);
            if (txt) return txt;
          }
        }
        return '';
      }

      function labelFor(el) {
        const aria = el.getAttribute('aria-label');
        if (aria && aria.trim()) return normalizeLabel(aria);
        const labelledBy = el.getAttribute('aria-labelledby');
        if (labelledBy) {
          const text = labelledBy.split(/\s+/)
            .map((id) => document.getElementById(id)?.textContent?.trim() || '')
            .filter(Boolean)
            .join(' ');
          if (text) return normalizeLabel(text);
        }
        if (el.id) {
          const root = el.getRootNode && el.getRootNode();
          const scope = root && typeof root.querySelector === 'function' ? root : document;
          const lbl = scope.querySelector(`label[for="${CSS.escape(el.id)}"]`);
          if (lbl && lbl.textContent) {
            const txt = normalizeLabel(lbl.textContent);
            if (txt) return txt;
          }
        }
        const parentLabel = el.closest && el.closest('label');
        if (parentLabel && parentLabel.textContent) {
          const txt = normalizeLabel(parentLabel.textContent);
          if (txt) return txt;
        }
        const siblingLabel = optionSiblingLabel(el);
        if (siblingLabel) return siblingLabel;
        return normalizeLabel(
          el.getAttribute('placeholder') ||
          el.getAttribute('title') ||
          el.getAttribute('alt') ||
          el.innerText ||
          el.textContent ||
          '',
        );
      }

      function isVisible(el) {
        if (!el || !el.isConnected || isOverlay(el)) return false;
        const tag = el.tagName.toLowerCase();
        if (tag === 'input' && (el.type || '').toLowerCase() === 'hidden') return false;
        const cs = window.getComputedStyle(el);
        if (!cs || cs.display === 'none' || cs.visibility === 'hidden' || Number(cs.opacity) === 0) {
          return false;
        }
        const rect = el.getBoundingClientRect();
        return rect.width > 0 || rect.height > 0;
      }

      function inferRole(el) {
        const explicit = el.getAttribute('role');
        if (explicit) return explicit.toLowerCase();
        const tag = el.tagName.toLowerCase();
        if (tag === 'a') return 'link';
        if (tag === 'button') return 'button';
        if (tag === 'select') return 'combobox';
        if (tag === 'textarea') return 'textbox';
        if (tag === 'input') {
          const t = (el.type || 'text').toLowerCase();
          if (t === 'submit' || t === 'button' || t === 'reset') return 'button';
          if (t === 'checkbox') return 'checkbox';
          if (t === 'radio') return 'radio';
          return 'textbox';
        }
        return el.isContentEditable ? 'textbox' : tag;
      }

      function findMainScope() {
        const mainSelectors = ['[role="main"]', 'main', '#region-main', 'article'];
        for (let i = 0; i < mainSelectors.length; i += 1) {
          const candidate = document.querySelector(mainSelectors[i]);
          if (candidate) {
            const text = ((candidate.innerText || candidate.textContent || '')
              .replace(/\s+/g, ' ')
              .trim());
            if (text.length > 40) return candidate;
          }
        }
        return document.body || document.documentElement;
      }

      function collectMath(scope) {
        const out = [];
        const seenMath = new Set();
        if (!scope || !scope.querySelectorAll) return out;
        function pushTex(raw) {
          if (out.length >= 30) return;
          const cleaned = String(raw || '').replace(/\s+/g, ' ').trim().slice(0, 500);
          if (cleaned && !seenMath.has(cleaned)) {
            seenMath.add(cleaned);
            out.push(cleaned);
          }
        }
        const texScripts = scope.querySelectorAll('script[type^="math/tex"]');
        for (let i = 0; i < texScripts.length && out.length < 30; i += 1) {
          pushTex(texScripts[i].textContent);
        }
        const dataTex = scope.querySelectorAll('[data-tex]');
        for (let i = 0; i < dataTex.length && out.length < 30; i += 1) {
          pushTex(dataTex[i].getAttribute('data-tex'));
        }
        const mjxNodes = scope.querySelectorAll('.MathJax');
        for (let i = 0; i < mjxNodes.length && out.length < 30; i += 1) {
          const el = mjxNodes[i];
          const next = el.nextElementSibling;
          if (next && next.tagName && next.tagName.toLowerCase() === 'script' &&
              (next.getAttribute('type') || '').toLowerCase().startsWith('math/tex')) {
            continue;
          }
          const tex = el.getAttribute('data-tex') || el.getAttribute('aria-label') || el.textContent;
          pushTex(tex);
        }
        return out;
      }

      function srcBasename(raw) {
        const s = String(raw || '').trim();
        if (!s) return '';
        if (s.startsWith('data:')) {
          const semi = s.indexOf(';');
          const comma = s.indexOf(',');
          const end = semi > 0 && (comma < 0 || semi < comma) ? semi : comma;
          return end > 0 ? s.slice(0, end) : 'data:image';
        }
        try {
          const u = new URL(s, window.location.href);
          const parts = (u.pathname || '').split('/').filter(Boolean);
          return (parts.length ? parts[parts.length - 1] : u.hostname || '').slice(0, 120);
        } catch (_) {
          const clean = s.split(/[?#]/)[0];
          const parts = clean.split('/').filter(Boolean);
          return (parts.length ? parts[parts.length - 1] : clean).slice(0, 120);
        }
      }

      function collectImages(scope) {
        const out = [];
        if (!scope || !scope.querySelectorAll) return out;
        const imgs = scope.querySelectorAll('img');
        for (let i = 0; i < imgs.length && out.length < 30; i += 1) {
          const img = imgs[i];
          if (!isVisible(img)) continue;
          const rect = img.getBoundingClientRect();
          const width = Math.round(rect.width || img.naturalWidth || 0);
          const height = Math.round(rect.height || img.naturalHeight || 0);
          if (width <= 1 && height <= 1) continue;
          const alt = (img.getAttribute('alt') || img.getAttribute('title') || '')
            .trim()
            .replace(/\s+/g, ' ')
            .slice(0, 160);
          const src = srcBasename(img.getAttribute('src') || img.currentSrc || '');
          out.push({ alt, src, width, height });
        }
        return out;
      }

      function walkRoot(root) {
        if (!root || nodes.length >= limit) return;
        const all = root.querySelectorAll ? root.querySelectorAll('*') : [];
        for (let i = 0; i < all.length && nodes.length < limit; i += 1) {
          const el = all[i];
          if (el.matches && el.matches(selector) && !seen.has(el) && isVisible(el)) {
            seen.add(el);
            const sensitive = isSensitiveField(el);
            const tag = el.tagName.toLowerCase();
            const type = tag === 'input' ? (el.type || 'text').toLowerCase() : tag;
            const entry = {
              ref: String(nodeIdOf(el)),
              tag,
              role: inferRole(el),
              name: labelFor(el),
              value: sensitive ? '' : (typeof el.value === 'string' ? el.value.slice(0, 200) : ''),
              checked: (type === 'checkbox' || type === 'radio') ? !!el.checked : null,
              type,
              disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true',
              sensitive,
            };
            if (tag === 'select' && el.options) {
              entry.options = Array.from(el.options).slice(0, 30).map((o) => ({
                value: o.value,
                text: (o.textContent || '').trim().slice(0, 80),
                selected: !!o.selected,
              }));
            }
            nodes.push(entry);
          }
          if (el.shadowRoot && nodes.length < limit) {
            walkRoot(el.shadowRoot);
          }
        }
      }

      walkRoot(document);
      const mainScope = findMainScope();
      const rawText = (mainScope && typeof mainScope.innerText === 'string' && mainScope.innerText.trim())
        ? mainScope.innerText
        : ((document.body && document.body.innerText) || '');
      const bodyText = rawText
        .replace(/\s+/g, ' ')
        .trim()
        .slice(0, textLimit);
      const math = collectMath(mainScope);
      const images = collectImages(mainScope);

      return {
        ok: true,
        data: {
          url: window.location.href,
          title: document.title || '',
          readyState: document.readyState,
          viewport: { width: window.innerWidth, height: window.innerHeight },
          nodes,
          textExcerpt: bodyText,
          math,
          images,
        },
      };
    },

    click({ ref }) {
      const id = Number(ref);
      const el = nodeMap.get(id);
      if (!el || !el.isConnected) return { ok: false, error: 'Node not found' };
      const tag = (el.tagName || '').toLowerCase();
      if (tag === 'input' && (el.type || '').toLowerCase() === 'password') {
        return { ok: false, error: 'Blocked: sensitive field' };
      }
      if (el.disabled || el.getAttribute('aria-disabled') === 'true') {
        return { ok: false, error: 'Element is disabled' };
      }
      if (typeof el.scrollIntoView === 'function') {
        el.scrollIntoView({ block: 'center', inline: 'nearest' });
      }
      el.focus && el.focus();
      el.click();
      return { ok: true, data: { ref: String(id), tag } };
    },

    type({ ref, text = '', submit = false }) {
      const id = Number(ref);
      const el = nodeMap.get(id);
      if (!el || !el.isConnected) return { ok: false, error: 'Node not found' };
      const tag = (el.tagName || '').toLowerCase();
      const type = (el.getAttribute('type') || '').toLowerCase();
      const ac = (el.getAttribute('autocomplete') || '').toLowerCase();
      const hint = [
        el.getAttribute('name') || '',
        el.id || '',
        el.getAttribute('aria-label') || '',
        el.getAttribute('placeholder') || '',
      ].join(' ').toLowerCase();
      const sensitive = type === 'password' ||
        /(^|\s)(current-password|new-password|one-time-code|cc-number|cc-csc|cc-exp)/.test(ac) ||
        /\b(password|passwd|passcode|cvc|cvv|csc|card[-_\s]?number|cc[-_\s]?num|otp|one[-_\s]?time[-_\s]?code|2fa|totp)\b/.test(hint);
      if (sensitive) return { ok: false, error: 'Blocked: sensitive field' };
      if (el.disabled || el.readOnly) return { ok: false, error: 'Element is disabled or readOnly' };

      if (typeof el.scrollIntoView === 'function') {
        el.scrollIntoView({ block: 'center', inline: 'nearest' });
      }
      el.focus();
      const str = String(text);
      if (el instanceof HTMLTextAreaElement || el instanceof HTMLInputElement) {
        const proto = el instanceof HTMLTextAreaElement
          ? HTMLTextAreaElement.prototype
          : HTMLInputElement.prototype;
        const desc = Object.getOwnPropertyDescriptor(proto, 'value');
        if (desc && desc.set) desc.set.call(el, str);
        else el.value = str;
      } else if (el.isContentEditable) {
        el.textContent = str;
      } else {
        return { ok: false, error: `Element <${tag}> is not editable` };
      }
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
      if (submit && el.form) {
        if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
        else el.form.submit();
      }
      return { ok: true, data: { ref: String(id), length: str.length } };
    },

    selectOption({ ref, value }) {
      const id = Number(ref);
      const el = nodeMap.get(id);
      if (!el || !el.isConnected) return { ok: false, error: 'Node not found' };
      if (!(el instanceof HTMLSelectElement)) {
        return { ok: false, error: 'Element is not a <select>' };
      }
      if (el.disabled) return { ok: false, error: 'Element is disabled' };
      const target = String(value ?? '');
      let matched = false;
      for (let i = 0; i < el.options.length; i += 1) {
        const opt = el.options[i];
        if (opt.value === target || (opt.textContent || '').trim() === target) {
          el.selectedIndex = i;
          matched = true;
          break;
        }
      }
      if (!matched) el.value = target;
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
      return { ok: true, data: { ref: String(id), value: el.value } };
    },

    scroll({ ref = null, dy = 0 } = {}) {
      const delta = Number(dy) || 0;
      if (ref !== null && ref !== undefined && String(ref).length > 0) {
        const el = nodeMap.get(Number(ref));
        if (!el || !el.isConnected) return { ok: false, error: 'Node not found' };
        el.scrollBy(0, delta);
        return { ok: true, data: { scrollTop: el.scrollTop } };
      }
      window.scrollBy(0, delta);
      return { ok: true, data: { scrollY: window.scrollY } };
    },

    getText({ ref = null } = {}) {
      if (ref !== null && ref !== undefined && String(ref).length > 0) {
        const el = nodeMap.get(Number(ref));
        if (!el || !el.isConnected) return { ok: false, error: 'Node not found' };
        return { ok: true, data: { text: el.innerText || el.textContent || '' } };
      }
      return { ok: true, data: { text: (document.body && document.body.innerText) || '' } };
    },

    checkCond({ cond = {} } = {}) {
      if (cond.textIncludes) {
        const hay = (document.body && document.body.innerText) || '';
        return { ok: true, data: { matched: hay.includes(String(cond.textIncludes)) } };
      }
      if (cond.selectorExists) {
        const found = !!document.querySelector(String(cond.selectorExists));
        return { ok: true, data: { matched: found } };
      }
      if (cond.urlIncludes) {
        return { ok: true, data: { matched: window.location.href.includes(String(cond.urlIncludes)) } };
      }
      if (cond.valueOf && cond.valueOf.ref !== undefined) {
        const el = nodeMap.get(Number(cond.valueOf.ref));
        const val = el && typeof el.value === 'string' ? el.value : '';
        return { ok: true, data: { matched: val === String(cond.valueOf.equals ?? '') } };
      }
      return { ok: false, error: 'Unsupported waitFor condition' };
    },
  };

  Object.defineProperty(window, '__cinderDtAgent', {
    value: {
      invoke(method, args) {
        const fn = handlers[method];
        if (!fn) return JSON.stringify({ ok: false, error: `Unknown method: ${method}` });
        try {
          return JSON.stringify(fn(args || {}));
        } catch (err) {
          return JSON.stringify({ ok: false, error: String(err) });
        }
      },
    },
    configurable: false,
    enumerable: false,
    writable: false,
  });
})();
