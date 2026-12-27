(function () {
    if (document.readyState === 'loading' || window.__fmPrepared) return;
    var query = new URL(location.href).search.substring(1).split('&');
    function parameter(name) {
        var values = [];
        for (var i = 0; i < query.length; i++) {
            var at = query[i].indexOf('=');
            if (at < 0 || query[i].substring(0, at) !== name) continue;
            try { values.push(decodeURIComponent(query[i].substring(at + 1).replace(/\+/g, ' '))); }
            catch (error) { return null; }
        }
        return values.length === 1 ? values[0] : null;
    }
    var video = parameter('video');
    var embedder = parameter('embedder');
    if (!video || !/^[A-Za-z0-9_-]{6,80}$/.test(video) || !embedder ||
        !/^https:\/\/www\.izle7\.com\/kanal7\/izle-[0-9]+-[a-z0-9-]+\.html$/.test(embedder)) return;
    window.__fmPrepared = true;
    var metadata = 'https://www.dailymotion.com/player/metadata/video/' + video +
        '?embedder=' + encodeURIComponent(embedder) + '&locale=tr-TR&client_info=dm-web-v1';
    fetch(metadata, {credentials: 'include', headers: {'Accept': 'application/json'}})
        .then(function (response) { if (response.ok) return response.json(); })
        .then(function (data) {
            if (!data || data.access_id !== video || !data.qualities ||
                !Array.isArray(data.qualities.auto)) return;
            var rows = data.qualities.auto;
            for (var i = 0; i < rows.length; i++) {
                if (!rows[i] || typeof rows[i].url !== 'string') continue;
                var address = new URL(rows[i].url);
                if (address.protocol !== 'https:' || !/(^|\.)dailymotion\.com$/.test(address.hostname) ||
                    !/^\/cdn\/manifest\/video\/[A-Za-z0-9_-]+\.m3u8$/.test(address.pathname)) continue;
                return fetch(address.toString(), {credentials: 'include'});
            }
        }).catch(function () {});
})();
