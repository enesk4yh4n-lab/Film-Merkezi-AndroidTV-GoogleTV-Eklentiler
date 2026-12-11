(function () {
    if (document.readyState === 'loading' || window.__fmPrepared) return;
    var query = new URL(location.href).searchParams;
    var video = query.get('video');
    var embedder = query.get('embedder');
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
