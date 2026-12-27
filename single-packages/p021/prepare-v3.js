(function () {
    function installTransport() {
        var path = location.pathname + '/stream';
        function streamRequest(method, url) {
            var target = new URL(url, location.href);
            return typeof method === 'string' && method.toUpperCase() === 'POST' &&
                target.origin === location.origin && target.pathname === path && !target.search && !target.hash;
        }
        var fetch = window.fetch;
        if (typeof fetch === 'function' && typeof Request !== 'undefined' && typeof Headers !== 'undefined') window.fetch = function (input, options) {
            var url = input instanceof Request ? input.url : input;
            var method = options && options.method || (input instanceof Request ? input.method : 'GET');
            if (!streamRequest(method, url)) return fetch.apply(this, arguments);
            var request = new Request(input, options);
            return request.text().then(function (body) {
                var headers = new Headers(request.headers);
                headers.set('X-Fm-Prepare-Body', encodeURIComponent(body));
                return fetch.call(window, request.url, {
                    headers: headers,
                    credentials: request.credentials,
                    signal: request.signal
                });
            });
        };
        var open = XMLHttpRequest.prototype.open;
        var send = XMLHttpRequest.prototype.send;
        var capture = new WeakSet();
        XMLHttpRequest.prototype.open = function (method, url) {
            var args = Array.prototype.slice.call(arguments);
            capture.delete(this);
            if (streamRequest(method, url)) {
                args[0] = 'GET';
                capture.add(this);
            }
            return open.apply(this, args);
        };
        XMLHttpRequest.prototype.send = function (body) {
            if (!capture.has(this)) return send.apply(this, arguments);
            if (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams) body = body.toString();
            if (body != null && typeof body !== 'string') throw new TypeError('Unsupported request payload');
            this.setRequestHeader('X-Fm-Prepare-Body', encodeURIComponent(body || ''));
            return send.call(this, null);
        };
    }
    if (!window.__fmPostWrapped) {
        window.__fmPostWrapped = true;
        installTransport();
    }
    if (window.__fmPrepared) return;
    var button = document.querySelector('.jw-display-icon-display .jw-icon, .jw-display-icon-container .jw-icon-display');
    if (!button || !button.getClientRects().length || getComputedStyle(button).visibility !== 'visible') return;
    window.__fmPrepared = true;
    button.click();
})();
