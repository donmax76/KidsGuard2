/**
 * KidsGuard Auto-Updating Permanent Loader for Lampa TV
 * (Universal: Android TV, Samsung Tizen, LG WebOS, Web)
 *
 * Add ONCE in Lampa -> Settings -> Extensions (Plugins):
 *   Option 1 (jsDelivr CDN - works immediately):
 *     https://cdn.jsdelivr.net/gh/donmax76/KidsGuard2@main/lampa.js
 *
 *   Option 2 (GitHub Pages - short permanent URL):
 *     https://donmax76.github.io/KidsGuard2/lampa.js
 *
 * Strict ES5. Automatically resolves the latest commit on main and loads the
 * fresh kidsguard_lampa.js bypassing the 7-day jsDelivr @main browser cache.
 */
(function (root) {
    'use strict';

    if (root.__KG_LAMPA_LOADER_STARTED__) {
        return;
    }
    root.__KG_LAMPA_LOADER_STARTED__ = true;

    var LOADER_VERSION = '1.0.1';
    var REPO = 'donmax76/KidsGuard2';
    var BRANCH = 'main';
    var PLUGIN_FILE = 'kidsguard_lampa.js';
    var MANIFEST_FILE = 'lampa_version.json';
    var PAGES_BASE = 'https://donmax76.github.io/KidsGuard2';
    var CDN_BASE = 'https://cdn.jsdelivr.net/gh/donmax76/KidsGuard2';
    var GH_API_COMMIT = 'https://api.github.com/repos/' + REPO + '/commits/' + BRANCH;

    var KEY_LAST_SHA = 'kidsguard_loader_last_sha';
    var KEY_LAST_VER = 'kidsguard_loader_last_ver';

    var loadedMeta = {
        loaderVersion: LOADER_VERSION,
        sha: '',
        version: '',
        source: '',
        scriptUrl: '',
        loadedAtMs: 0
    };

    function nowMs() {
        return new Date().getTime();
    }

    function trimStr(v) {
        if (v === null || v === undefined) return '';
        return String(v).replace(/^\s+|\s+$/g, '');
    }

    function isValidSha(s) {
        return /^[0-9a-f]{7,40}$/i.test(trimStr(s));
    }

    function shortSha(s) {
        var clean = trimStr(s);
        return clean.length >= 7 ? clean.slice(0, 7) : clean;
    }

    function getStore(key, fallback) {
        try {
            if (root.Lampa && root.Lampa.Storage && typeof root.Lampa.Storage.get === 'function') {
                var v = root.Lampa.Storage.get(key, '');
                if (v !== '' && v !== null && v !== undefined) return String(v);
            }
        } catch (e) {}
        try {
            if (root.localStorage) {
                var lv = root.localStorage.getItem(key);
                if (lv !== null && lv !== undefined) return String(lv);
            }
        } catch (e2) {}
        return fallback || '';
    }

    function setStore(key, val) {
        var s = String(val === null || val === undefined ? '' : val);
        try {
            if (root.Lampa && root.Lampa.Storage && typeof root.Lampa.Storage.set === 'function') {
                root.Lampa.Storage.set(key, s);
            }
        } catch (e) {}
        try {
            if (root.localStorage) {
                root.localStorage.setItem(key, s);
            }
        } catch (e2) {}
    }

    function showToast(msg) {
        var text = trimStr(msg);
        if (!text) return;
        function emit() {
            try {
                if (root.Lampa && root.Lampa.Noty && typeof root.Lampa.Noty.show === 'function') {
                    root.Lampa.Noty.show(text);
                }
            } catch (e) {}
        }
        if (root.Lampa && root.Lampa.Noty) {
            emit();
        } else {
            setTimeout(emit, 1800);
        }
    }

    function safeJsonParse(raw) {
        try {
            return JSON.parse(raw);
        } catch (e) {
            return null;
        }
    }

    function xhrGetJson(url, timeoutMs, cb) {
        var done = false;
        function finish(err, data) {
            if (done) return;
            done = true;
            cb(err, data);
        }
        try {
            var xhr = new XMLHttpRequest();
            xhr.open('GET', url, true);
            xhr.timeout = timeoutMs || 4000;
            xhr.onreadystatechange = function () {
                if (xhr.readyState !== 4) return;
                if (xhr.status >= 200 && xhr.status < 300 && xhr.responseText) {
                    var parsed = safeJsonParse(xhr.responseText);
                    if (parsed) {
                        finish(null, parsed);
                        return;
                    }
                }
                finish(new Error('HTTP ' + xhr.status), null);
            };
            xhr.ontimeout = function () {
                finish(new Error('timeout'), null);
            };
            xhr.onerror = function () {
                finish(new Error('network'), null);
            };
            xhr.send();
        } catch (e) {
            finish(e, null);
        }
    }

    function detectLocalBaseUrl() {
        try {
            var cs = document.currentScript;
            var src = cs && cs.src ? String(cs.src) : '';
            if (src && (src.indexOf('http://127.0.0.1') === 0 || src.indexOf('http://localhost') === 0)) {
                return src.replace(/\/[^\/?#]+(\?.*)?$/, '');
            }
        } catch (e) {}
        return '';
    }

    function resolveLatestMeta(cb) {
        var ts = nowMs();
        var cachedSha = trimStr(getStore(KEY_LAST_SHA, ''));
        var cachedVer = trimStr(getStore(KEY_LAST_VER, ''));

        // 1) Try GitHub Pages manifest first (zero rate limit, fast, carries version + sha)
        xhrGetJson(PAGES_BASE + '/' + MANIFEST_FILE + '?t=' + ts, 3200, function (errPages, manifest) {
            if (!errPages && manifest && typeof manifest === 'object') {
                var pSha = trimStr(manifest.sha || '');
                var pVer = trimStr(manifest.version || '');
                if (isValidSha(pSha)) {
                    cb({
                        ok: true,
                        sha: pSha,
                        version: pVer,
                        updatedAt: trimStr(manifest.updatedAt || ''),
                        source: 'github_pages'
                    });
                    return;
                }
            }

            // 2) Fallback: GitHub REST API commits/main (works immediately without Pages)
            xhrGetJson(GH_API_COMMIT + '?t=' + ts, 4500, function (errApi, commitObj) {
                if (!errApi && commitObj && isValidSha(commitObj.sha)) {
                    var cDate = '';
                    if (commitObj.commit && commitObj.commit.committer && commitObj.commit.committer.date) {
                        cDate = trimStr(commitObj.commit.committer.date);
                    }
                    cb({
                        ok: true,
                        sha: trimStr(commitObj.sha),
                        version: '',
                        updatedAt: cDate,
                        source: 'github_api'
                    });
                    return;
                }

                // 3) Offline / rate-limited fallback: last cached SHA or @main
                cb({
                    ok: false,
                    sha: isValidSha(cachedSha) ? cachedSha : '',
                    version: cachedVer,
                    updatedAt: '',
                    source: isValidSha(cachedSha) ? 'cached_sha' : 'fallback_main'
                });
            });
        });
    }

    function buildCandidateUrls(meta, localBase) {
        var list = [];
        var seen = {};
        function add(u) {
            if (!u || seen[u]) return;
            seen[u] = true;
            list.push(u);
        }

        var ts = nowMs();
        var cachedSha = trimStr(getStore(KEY_LAST_SHA, ''));

        if (localBase) {
            add(localBase + '/' + PLUGIN_FILE + '?t=' + ts);
        }
        if (meta && isValidSha(meta.sha)) {
            add(CDN_BASE + '@' + meta.sha + '/' + PLUGIN_FILE);
        }
        add(PAGES_BASE + '/' + PLUGIN_FILE + '?v=' + (meta && isValidSha(meta.sha) ? shortSha(meta.sha) : ts));
        if (isValidSha(cachedSha)) {
            add(CDN_BASE + '@' + cachedSha + '/' + PLUGIN_FILE);
        }
        add(CDN_BASE + '@' + BRANCH + '/' + PLUGIN_FILE);

        return list;
    }

    function injectScript(url, timeoutMs, cb) {
        var settled = false;
        var timer = null;
        var script = null;

        function finish(ok) {
            if (settled) return;
            settled = true;
            if (timer) {
                clearTimeout(timer);
                timer = null;
            }
            if (!ok && script && script.parentNode) {
                try { script.parentNode.removeChild(script); } catch (e) {}
            }
            cb(ok);
        }

        try {
            script = document.createElement('script');
            script.type = 'text/javascript';
            script.charset = 'utf-8';
            script.async = false;
            var prevToken = root.__KG_LAMPA_BOOT_SEQ__ || 0;
            script.src = url;
            script.onload = function () {
                var ready = !!((root.__KG_LAMPA_BOOT_SEQ__ && root.__KG_LAMPA_BOOT_SEQ__ !== prevToken) || root.KidsGuardLampa || root.kidsguard_lampa_parent);
                finish(ready);
            };
            script.onerror = function () {
                finish(false);
            };
            timer = setTimeout(function () {
                finish(false);
            }, timeoutMs || 9000);
            var target = document.head || document.body || document.documentElement;
            target.appendChild(script);
        } catch (e) {
            finish(false);
        }
    }

    function loadCandidatesSequentially(urls, idx, meta, doneCb) {
        if (idx >= urls.length) {
            showToast('KidsGuard: не удалось загрузить плагин (проверьте интернет)');
            if (typeof doneCb === 'function') doneCb(false, loadedMeta);
            return;
        }

        var url = urls[idx];
        injectScript(url, 9000, function (ok) {
            if (!ok) {
                loadCandidatesSequentially(urls, idx + 1, meta, doneCb);
                return;
            }

            var prevSha = trimStr(getStore(KEY_LAST_SHA, ''));
            var prevVer = trimStr(getStore(KEY_LAST_VER, ''));
            var activeVer = (root.KidsGuardLampa && root.KidsGuardLampa.VERSION) ? String(root.KidsGuardLampa.VERSION) : trimStr(meta.version || '');
            var activeSha = isValidSha(meta.sha) ? trimStr(meta.sha) : '';

            loadedMeta.sha = activeSha;
            loadedMeta.version = activeVer;
            loadedMeta.source = meta.source || '';
            loadedMeta.scriptUrl = url;
            loadedMeta.loadedAtMs = nowMs();

            if (activeSha) setStore(KEY_LAST_SHA, activeSha);
            if (activeVer) setStore(KEY_LAST_VER, activeVer);

            var versionChanged = !!(prevVer && activeVer && prevVer !== activeVer);
            var shaChanged = !!(prevSha && activeSha && prevSha !== activeSha);
            if (versionChanged) {
                showToast('KidsGuard обновлён до версии v' + activeVer);
            } else if (shaChanged && activeVer) {
                showToast('KidsGuard обновлён (v' + activeVer + ' #' + shortSha(activeSha) + ')');
            }

            if (typeof doneCb === 'function') doneCb(true, loadedMeta);
        });
    }

    function compareVersions(a, b) {
        var pa = trimStr(a).split('.');
        var pb = trimStr(b).split('.');
        var len = Math.max(pa.length, pb.length);
        var i, na, nb;
        for (i = 0; i < len; i++) {
            na = parseInt(pa[i] || '0', 10) || 0;
            nb = parseInt(pb[i] || '0', 10) || 0;
            if (na > nb) return 1;
            if (na < nb) return -1;
        }
        return 0;
    }

    function checkForUpdate(cb) {
        resolveLatestMeta(function (remote) {
            var curVer = (root.KidsGuardLampa && root.KidsGuardLampa.VERSION) ? String(root.KidsGuardLampa.VERSION) : loadedMeta.version;
            var curSha = loadedMeta.sha || trimStr(getStore(KEY_LAST_SHA, ''));
            var latestSha = isValidSha(remote.sha) ? remote.sha : '';
            var latestVer = trimStr(remote.version || '');
            var hasUpdate = false;

            if (remote.ok) {
                if (latestVer && curVer && compareVersions(latestVer, curVer) > 0) {
                    hasUpdate = true;
                } else if (latestSha && curSha && latestSha.toLowerCase() !== curSha.toLowerCase()) {
                    hasUpdate = true;
                } else if (latestSha && !curSha) {
                    hasUpdate = true;
                }
            }

            if (typeof cb === 'function') {
                cb({
                    ok: !!remote.ok,
                    hasUpdate: hasUpdate,
                    currentVersion: curVer,
                    currentSha: curSha,
                    latestVersion: latestVer,
                    latestSha: latestSha,
                    updatedAt: remote.updatedAt || '',
                    source: remote.source || ''
                });
            }
        });
    }

    function applyUpdateAndReload(latestSha) {
        if (isValidSha(latestSha)) {
            setStore(KEY_LAST_SHA, trimStr(latestSha));
        }
        showToast('KidsGuard: перезапуск Lampa для применения обновления…');
        setTimeout(function () {
            try {
                if (root.location && typeof root.location.reload === 'function') {
                    root.location.reload(true);
                }
            } catch (e) {
                try {
                    if (root.location) root.location.reload();
                } catch (e2) {}
            }
        }, 400);
    }

    var localBase = detectLocalBaseUrl();

    var loaderApi = {
        LOADER_VERSION: LOADER_VERSION,
        REPO: REPO,
        PAGES_BASE: PAGES_BASE,
        CDN_BASE: CDN_BASE,
        PERMANENT_CDN_URL: CDN_BASE + '@' + BRANCH + '/lampa.js',
        PERMANENT_PAGES_URL: PAGES_BASE + '/lampa.js',
        isValidSha: isValidSha,
        shortSha: shortSha,
        compareVersions: compareVersions,
        buildCandidateUrls: buildCandidateUrls,
        resolveLatestMeta: resolveLatestMeta,
        checkForUpdate: checkForUpdate,
        applyUpdateAndReload: applyUpdateAndReload,
        getLoadedMeta: function () {
            return loadedMeta;
        }
    };

    root.KidsGuardLampaLoader = loaderApi;

    // Always resolve latest release/SHA and load (even if an older cached plugin ran earlier,
    // v1.1.1+ will cleanly take over and replace the older button/styles/overlay).
    resolveLatestMeta(function (meta) {
        var existingVer = (root.KidsGuardLampa && root.KidsGuardLampa.VERSION) ? String(root.KidsGuardLampa.VERSION) : '';
        var existingSha = trimStr(getStore(KEY_LAST_SHA, ''));
        var remoteVer = trimStr((meta && meta.version) || '');
        var remoteSha = (meta && isValidSha(meta.sha)) ? trimStr(meta.sha) : '';

        // Skip only if the exact same (or newer) build is already active
        if (existingVer && remoteVer && compareVersions(existingVer, remoteVer) >= 0 && (!remoteSha || existingSha.toLowerCase() === remoteSha.toLowerCase()) && root.__KG_LAMPA_BOOT_SEQ__) {
            loadedMeta.version = existingVer;
            loadedMeta.sha = existingSha;
            loadedMeta.source = 'already_latest';
            loadedMeta.loadedAtMs = nowMs();
            return;
        }

        var urls = buildCandidateUrls(meta, localBase);
        loadCandidatesSequentially(urls, 0, meta);
    });
})(typeof window !== 'undefined' ? window : global);
