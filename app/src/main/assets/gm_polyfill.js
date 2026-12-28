(function() {
    if (window.__gmPolyfillLoaded) return;
    window.__gmPolyfillLoaded = true;

    const callbacks = {};
    let reqCounter = 0;

    window.__gmResolveXhr = function(reqId, isSuccess, data) {
        const cb = callbacks[reqId];
        if (!cb) return;
        delete callbacks[reqId];
        if (isSuccess && typeof cb.onload === 'function') {
            cb.onload(data);
        } else if (!isSuccess && typeof cb.onerror === 'function') {
            cb.onerror(data);
        }
    };

    window.GM_info = {
        scriptHandler: "AshportPass",
        version: "1.6.0",
        script: {}
    };

    window.GM_setValue = function(key, value) {
        try {
            window.AndroidGMBridge.setValue(String(key), JSON.stringify(value));
        } catch (e) {
            console.error("GM_setValue error:", e);
        }
    };

    window.GM_getValue = function(key, defaultValue) {
        try {
            const raw = window.AndroidGMBridge.getValue(String(key), "__GM_UNDEFINED__");
            if (raw === "__GM_UNDEFINED__" || raw === null) return defaultValue;
            return JSON.parse(raw);
        } catch (e) {
            return defaultValue;
        }
    };

    window.GM_deleteValue = function(key) {
        window.AndroidGMBridge.deleteValue(String(key));
    };

    window.GM_listValues = function() {
        try {
            return JSON.parse(window.AndroidGMBridge.listValues());
        } catch (e) {
            return [];
        }
    };

    window.GM_setClipboard = function(text) {
        try {
            if (window.AndroidGMBridge && window.AndroidGMBridge.setClipboard) {
                window.AndroidGMBridge.setClipboard(String(text == null ? "" : text));
            }
        } catch (e) {
            console.error("GM_setClipboard error:", e);
        }
    };

    window.GM_addStyle = function(css) {
        const inject = () => {
            const style = document.createElement('style');
            style.textContent = css;
            (document.head || document.documentElement).appendChild(style);
        };
        if (document.head || document.documentElement) {
            inject();
        } else {
            document.addEventListener('DOMContentLoaded', inject, { once: true });
        }
    };

    window.GM_xmlhttpRequest = function(details) {
        const reqId = "xhr_" + (++reqCounter) + "_" + Date.now();
        callbacks[reqId] = {
            onload: details.onload,
            onerror: details.onerror
        };
        const method = details.method || "GET";
        const url = details.url;
        const headers = details.headers ? JSON.stringify(details.headers) : "";
        const data = details.data ? String(details.data) : "";
        window.AndroidGMBridge.xmlHttpRequest(reqId, method, url, headers, data);
    };

    window.GM_log = function(...args) {
        window.AndroidGMBridge.log(args.map(a => typeof a === 'object' ? JSON.stringify(a) : String(a)).join(' '));
    };

    window.GM = {
        info: window.GM_info,
        setValue: async (k, v) => window.GM_setValue(k, v),
        getValue: async (k, d) => window.GM_getValue(k, d),
        deleteValue: async (k) => window.GM_deleteValue(k),
        listValues: async () => window.GM_listValues(),
        setClipboard: async (t) => window.GM_setClipboard(t),
        addStyle: (css) => window.GM_addStyle(css),
        xmlHttpRequest: (details) => window.GM_xmlhttpRequest(details)
    };

    window.PDA_httpGet = function(url, headers = {}) {
        return new Promise((resolve, reject) => {
            window.GM_xmlhttpRequest({
                method: "GET",
                url: url,
                headers: headers,
                onload: (res) => resolve(res),
                onerror: (err) => reject(err)
            });
        });
    };

    window.PDA_httpPost = function(url, headers = {}, body = "") {
        return new Promise((resolve, reject) => {
            window.GM_xmlhttpRequest({
                method: "POST",
                url: url,
                headers: headers,
                data: body,
                onload: (res) => resolve(res),
                onerror: (err) => reject(err)
            });
        });
    };

    // --- Native Quick Items Bridge (SPA Route + Passive /api/inventory Observer) ---
    const USABLE_TYPES = { medical: true, booster: true, drug: true };

    function notifyRoute() {
        try {
            if (window.AndroidGMBridge && window.AndroidGMBridge.onRouteChanged) {
                window.AndroidGMBridge.onRouteChanged(window.location.href);
            }
        } catch (_) {}
    }

    const origPushState = history.pushState;
    history.pushState = function() {
        const ret = origPushState.apply(this, arguments);
        notifyRoute();
        return ret;
    };
    const origReplaceState = history.replaceState;
    history.replaceState = function() {
        const ret = origReplaceState.apply(this, arguments);
        notifyRoute();
        return ret;
    };
    window.addEventListener('popstate', notifyRoute);
    window.addEventListener('hashchange', notifyRoute);
    notifyRoute();

    const origFetch = window.fetch;
    if (typeof origFetch === 'function') {
        window.fetch = async function(...args) {
            const res = await origFetch.apply(this, args);
            try {
                const url = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url) || '';
                if (url.indexOf('/api/inventory') !== -1 && res.ok) {
                    const clone = res.clone();
                    const data = await clone.json().catch(() => null);
                    if (data && Array.isArray(data.items) && window.AndroidGMBridge && window.AndroidGMBridge.onInventoryData) {
                        const filtered = [];
                        for (let i = 0; i < data.items.length; i++) {
                            const it = data.items[i];
                            if (it && USABLE_TYPES[it.type]) {
                                filtered.push({
                                    id: it.id,
                                    name: it.name,
                                    type: it.type,
                                    qty: Number(it.qty) || 0
                                });
                            }
                        }
                        window.AndroidGMBridge.onInventoryData(JSON.stringify(filtered));
                    }
                }
            } catch (_) {}
            return res;
        };
    }

    window.__ashportUseQuickItem = async function(itemId, qty, isDrug) {
        try {
            const payload = isDrug ? { itemId: itemId } : { itemId: itemId, qty: qty };
            const res = await origFetch('/api/items/use', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                credentials: 'same-origin',
                body: JSON.stringify(payload)
            });
            const data = await res.json().catch(() => ({}));
            const ok = !!(res.ok && data.ok);
            const msg = ok
                ? (data.message || ('Used ' + itemId))
                : (data.error || data.message || ('Could not use ' + itemId));

            if (window.AndroidGMBridge && window.AndroidGMBridge.onQuickItemResult) {
                window.AndroidGMBridge.onQuickItemResult(itemId, ok, msg);
            }
            if (ok) {
                // Trigger a fresh /api/inventory read so native counters update immediately
                window.fetch('/api/inventory', { credentials: 'same-origin' }).catch(() => {});
            }
        } catch (e) {
            if (window.AndroidGMBridge && window.AndroidGMBridge.onQuickItemResult) {
                window.AndroidGMBridge.onQuickItemResult(itemId, false, 'Network error');
            }
        }
    };
})();
