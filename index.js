/**
 * 酒馆匣互联（酒馆匣 <-> TauriTavern）
 * 同时支持「酒馆助手热更新脚本」与「TT 原生扩展」双模式运行。
 * 通过 TT 自带本机 MCP 客户端直连 127.0.0.1:8796-8800，不上云、无需账号。
 */
(function () {
    'use strict';

    function getMainWin() {
        try { if (window.parent && window.parent !== window && window.parent.document) return window.parent; } catch (_) {}
        try { if (window.top && window.top !== window && window.top.document) return window.top; } catch (_) {}
        return window;
    }

    const mainWin = getMainWin();
    const mainDoc = mainWin.document;

    // Prevent double mounting when hot-reloaded or when both extension & helper are active
    if (mainWin.__STVAULT_BRIDGE_LOADED__ && mainDoc.getElementById('stv_drawer_wrap')) {
        return;
    }
    mainWin.__STVAULT_BRIDGE_LOADED__ = true;

    const DISPLAY_NAME = '酒馆匣互联';
    const CANDIDATE_PORTS = [8796, 8797, 8798, 8799, 8800];
    // Stay safely within Tauri Android IPC argument size limit (~100-128 KB)
    const CHUNK_BYTES = 60 * 1024;
    const FAST_LIMIT_BYTES = 60 * 1024;
    const BATCH_MAX_ITEMS = 5;
    const BATCH_MAX_BYTES = 84 * 1024;
    const TOOL_NAMES = [
        'stvault_ping', 'stvault_sync_inventory',
        'stvault_outbox_list', 'stvault_outbox_fetch', 'stvault_outbox_ack',
        'stvault_pull_poll', 'stvault_pull_done',
        'stvault_push_begin', 'stvault_push_chunk', 'stvault_push_end',
        'stvault_push_fast', 'stvault_push_batch', 'stvault_sync_theme_tags'
    ];

    const state = {
        registrationId: null,
        port: 0,
        connected: false,
        busy: false,
        callMode: null,
        pollTimer: null,
        pollFailCount: 0,
        pushedCache: {} // kind -> { ts: number, done: Set<string> }
    };

    function getCheckpointSet(kind) {
        const now = Date.now();
        let entry = state.pushedCache[kind];
        if (!entry || now - entry.ts > 30 * 60 * 1000) {
            entry = { ts: now, done: new Set() };
            state.pushedCache[kind] = entry;
        }
        entry.ts = now;
        return entry.done;
    }

    function clearCheckpoint(kind) {
        delete state.pushedCache[kind];
    }

    function host() {
        const v = mainWin.__TAURITAVERN__;
        if (!v || !v.api || !v.api.mcp) {
            throw new Error('需要 TauriTavern 2.3.0 及以上版本');
        }
        return v;
    }

    async function hostReady() {
        const p = (mainWin.__TAURITAVERN__ && mainWin.__TAURITAVERN__.ready) || mainWin.__TAURITAVERN_MAIN_READY__;
        if (p && typeof p.then === 'function') {
            try { await p; } catch (_) {}
        }
        return host();
    }

    function contextApi() {
        try {
            if (mainWin.SillyTavern && typeof mainWin.SillyTavern.getContext === 'function') {
                return mainWin.SillyTavern.getContext() || {};
            }
        } catch (_) {}
        return {};
    }

    async function getHeaders() {
        const ctx = contextApi();
        if (typeof ctx.getRequestHeaders === 'function') {
            return Object.assign({}, ctx.getRequestHeaders());
        }
        return {};
    }

    async function saveStSettings() {
        const ctx = contextApi();
        if (typeof ctx.saveSettingsDebounced === 'function') {
            ctx.saveSettingsDebounced();
        }
    }

    function mainFetch(url, opts) {
        return mainWin.fetch(url, opts);
    }

    function setStatus(text, cls) {
        mainDoc.querySelectorAll('.stv-bridge-status').forEach((el) => {
            el.textContent = text;
            el.classList.remove('stv-ok', 'stv-err');
            if (cls) el.classList.add(cls);
        });
    }

    function log(msg) {
        const line = '[' + new Date().toLocaleTimeString() + '] ' + msg + '\n';
        mainDoc.querySelectorAll('.stv-bridge-log').forEach((box) => {
            box.textContent = (line + box.textContent).slice(0, 6000);
        });
    }

    function bytesToBase64(bytes) {
        let bin = '';
        for (let i = 0; i < bytes.length; i += 8192) {
            bin += String.fromCharCode.apply(null, bytes.subarray(i, i + 8192));
        }
        return btoa(bin);
    }

    function base64ToBytes(b64) {
        const bin = atob(b64);
        const out = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
        return out;
    }

    function asObject(v) {
        if (typeof v === 'string') {
            try {
                const p = JSON.parse(v);
                return (p && typeof p === 'object' && !Array.isArray(p)) ? p : null;
            } catch (_) { return null; }
        }
        return (v && typeof v === 'object' && !Array.isArray(v)) ? v : null;
    }

    function asArray(v) {
        if (Array.isArray(v)) return v;
        if (typeof v === 'string') {
            try {
                const p = JSON.parse(v);
                return Array.isArray(p) ? p : [];
            } catch (_) { return []; }
        }
        return [];
    }

    function betterArray(a, b) {
        const pa = asArray(a);
        return pa.length > 0 ? pa : asArray(b);
    }

    function unwrapToolResult(res) {
        if (!res || res.outcome !== 'known_response') throw new Error('通道暂时不可用');
        const r = res.response;
        if (!r || r.kind !== 'tool_result') throw new Error('酒馆匣拒绝了请求');
        const txt = r.structuredJson || (Array.isArray(r.textBlocks) ? r.textBlocks.map(b => b.text).join('') : '');
        const val = txt ? JSON.parse(txt) : null;
        if (r.isError) throw new Error((val && val.error) || '操作失败');
        return val;
    }

    async function callTool(name, args) {
        if (!state.registrationId) throw new Error('尚未连接酒馆匣');
        const argumentsJson = JSON.stringify(args || {});
        const h = host();
        if (state.callMode !== 'legacy') {
            try {
                const out = await h.api.mcp.tools.testCall({
                    registrationId: state.registrationId,
                    nativeName: name,
                    argumentsJson
                });
                state.callMode = 'test';
                return unwrapToolResult(out);
            } catch (e) {
                if (state.callMode === 'test') throw e;
                state.callMode = 'legacy';
            }
        }
        const executionCallId = mainWin.crypto.randomUUID();
        await h.invoke.safeInvoke('start_legacy_mcp_tool_call', { dto: { executionCallId } });
        const out = await h.invoke.safeInvoke('call_legacy_mcp_tool', {
            dto: { executionCallId, toolId: 'mcp/' + state.registrationId + ':' + name, argumentsJson }
        });
        return unwrapToolResult(out);
    }

    async function callToolWithRetry(name, args) {
        try {
            return await callTool(name, args);
        } catch (err) {
            const msg = err && err.message ? err.message : String(err);
            log('调用 ' + name + ' 异常（' + msg + '），重试一次...');
            await new Promise((r) => setTimeout(r, 400));
            try {
                return await callTool(name, args);
            } catch (_) {
                await connect(true);
                return await callTool(name, args);
            }
        }
    }

    async function forgetOldServers() {
        try {
            const api = host().api.mcp;
            const listed = await api.servers.list();
            const servers = (listed && Array.isArray(listed.servers)) ? listed.servers : [];
            for (const s of servers) {
                if (s && s.displayName === DISPLAY_NAME) {
                    try { await api.servers.remove(s.id); } catch (_) {}
                }
            }
        } catch (_) {}
    }

    async function connect(silent) {
        if (!silent) log('正在初始化本机 MCP 通道...');
        const api = (await hostReady()).api.mcp;
        await forgetOldServers();

        for (const port of CANDIDATE_PORTS) {
            let created = null;
            try {
                if (!silent) {
                    setStatus('正在探测端口 ' + port + '...', '');
                    log('探测端口 ' + port + '...');
                }
                created = await api.servers.create({
                    displayName: DISPLAY_NAME,
                    endpoint: 'http://127.0.0.1:' + port + '/mcp',
                    headers: {},
                    protocolVersion: 'auto'
                });
                await api.servers.setState({ registrationId: created.id, state: 'active' });
                const disc = await api.servers.discover(created.id);
                const tools = (disc && Array.isArray(disc.tools)) ? disc.tools : [];
                if (!tools.some(t => t && t.nativeName === 'stvault_ping')) {
                    throw new Error('not_stvault');
                }
                state.registrationId = created.id;
                state.port = port;
                state.callMode = null;

                for (const tn of TOOL_NAMES) {
                    try {
                        await api.tools.setPermission({ registrationId: created.id, nativeName: tn, permission: 'allow' });
                    } catch (_) {}
                }

                const ping = await callTool('stvault_ping', {});
                if (!ping || ping.app !== 'stvault') throw new Error('not_stvault');

                state.connected = true;
                if (!silent) {
                    setStatus('已连接酒馆匣 · 端口 ' + port, 'stv-ok');
                    log('连接成功（端口 ' + port + '）');
                    await syncInventory();
                    await syncThemeTagsBidirectional(true);
                    startPolling();
                }
                return true;
            } catch (err) {
                if (!silent) log('端口 ' + port + ' 未连上：' + (err && err.message ? err.message : String(err)));
                state.registrationId = null;
                state.connected = false;
                if (created) {
                    try { await api.servers.remove(created.id); } catch (_) {}
                }
            }
        }
        setStatus('未检测到酒馆匣，请先在酒馆匣内点「开启连接」', 'stv-err');
        throw new Error('未找到酒馆匣本机通道');
    }

    function mergedSettings(raw) {
        const api = asObject(raw) || {};
        const nested = asObject(api.settings) || {};
        const ctx = contextApi();
        const src = Object.assign({}, ctx, api, nested);
        src.themes = betterArray(src.themes, ctx.themes);
        src.world_names = betterArray(src.world_names, ctx.world_names);
        src.openai_settings = betterArray(src.openai_settings, ctx.openai_settings);
        src.openai_setting_names = betterArray(src.openai_setting_names, ctx.openai_setting_names);
        return src;
    }

    async function fetchStSettings() {
        let data = {};
        try {
            const headers = await getHeaders();
            headers['Content-Type'] = 'application/json';
            const resp = await mainFetch('/api/settings/get', { method: 'POST', headers, body: '{}' });
            if (resp.ok) data = await resp.json();
        } catch (_) {}
        return mergedSettings(data);
    }

    async function fetchStCharacters() {
        try {
            const headers = await getHeaders();
            headers['Content-Type'] = 'application/json';
            const resp = await mainFetch('/api/characters/all', { method: 'POST', headers, body: '{}' });
            if (resp.ok) {
                const data = await resp.json();
                if (Array.isArray(data) && data.length > 0) return data;
            }
        } catch (_) {}
        const ctx = contextApi();
        return Array.isArray(ctx.characters) ? ctx.characters : [];
    }

    function extractPresetNames(src) {
        const names = [];
        const rawNames = src.openai_setting_names;
        if (Array.isArray(rawNames)) {
            for (const n of rawNames) if (n) names.push(String(n));
        } else if (rawNames && typeof rawNames === 'object') {
            names.push(...Object.keys(rawNames));
        }
        return names;
    }

    function extractCompanionTagPayload() {
        const tagPaths = [];
        const themeTags = {};
        const backgroundBindings = {};
        try {
            const tm = mainWin.themeManager;
            if (tm && typeof tm.getTags === 'function') {
                const tags = asArray(tm.getTags());
                const byId = new Map();
                for (const t of tags) {
                    if (t && t.id && t.name) byId.set(t.id, t);
                }
                function resolveFullPath(tag) {
                    const segs = [];
                    const visited = new Set();
                    let cur = tag;
                    while (cur && !visited.has(cur.id)) {
                        visited.add(cur.id);
                        segs.unshift(String(cur.name).trim());
                        cur = cur.parentId ? byId.get(cur.parentId) : null;
                    }
                    return segs.filter(Boolean).slice(0, 3).join('/');
                }
                for (const t of tags) {
                    if (!t || !t.name) continue;
                    const path = resolveFullPath(t);
                    if (!path) continue;
                    if (!tagPaths.includes(path)) tagPaths.push(path);
                    const themes = asArray(t.themes);
                    for (const tn of themes) {
                        const cleanName = String(tn || '').trim();
                        if (!cleanName) continue;
                        if (!themeTags[cleanName]) themeTags[cleanName] = [];
                        if (!themeTags[cleanName].includes(path)) {
                            themeTags[cleanName].push(path);
                        }
                    }
                }
            }
            // Extract theme <-> background bindings from st-theme-companion (v3 uses 'theme_companion_v3')
            const ctx = contextApi();
            const extSet = (ctx.extensionSettings || ctx.extension_settings || {});
            const candidates = [
                extSet['theme_companion_v3'],
                extSet['st-theme-companion'],
                extSet['theme-companion'],
                extSet['themeManager']
            ];
            for (const compSet of candidates) {
                const bgMap = compSet && compSet.backgroundBindings;
                if (bgMap && typeof bgMap === 'object') {
                    for (const [k, v] of Object.entries(bgMap)) {
                        if (k && typeof v === 'string' && v.trim() && !backgroundBindings[k]) {
                            backgroundBindings[k] = v.trim();
                        }
                    }
                }
            }
            if (tm && typeof tm.getBackgroundBindings === 'function') {
                const tmBg = tm.getBackgroundBindings();
                if (tmBg && typeof tmBg === 'object') {
                    for (const [k, v] of Object.entries(tmBg)) {
                        if (k && typeof v === 'string' && v.trim() && !backgroundBindings[k]) {
                            backgroundBindings[k] = v.trim();
                        }
                    }
                }
            }
            try {
                const rawLs = mainWin.localStorage && mainWin.localStorage.getItem('themeManager_backgroundBindings');
                if (rawLs) {
                    const parsedLs = JSON.parse(rawLs);
                    if (parsedLs && typeof parsedLs === 'object') {
                        for (const [k, v] of Object.entries(parsedLs)) {
                            if (k && typeof v === 'string' && v.trim() && !backgroundBindings[k]) {
                                backgroundBindings[k] = v.trim();
                            }
                        }
                    }
                }
            } catch (_) {}
        } catch (_) {}
        return { tagPaths, themeTags, backgroundBindings };
    }

    async function fetchStBackgroundFolders() {
        try {
            const headers = await getHeaders();
            headers['Content-Type'] = 'application/json';
            const r = await mainFetch('/api/backgrounds/folders', { method: 'POST', headers, body: '{}' });
            if (!r.ok) return { folders: [], bgFoldersByFile: {} };
            const data = await r.json();
            const folders = asArray(data && data.folders);
            const idToName = new Map();
            for (const f of folders) {
                if (f && f.id && f.name) idToName.set(String(f.id), String(f.name).trim());
            }
            const rawMap = asObject(data && data.imageFolderMap) || {};
            const bgFoldersByFile = {};
            for (const [file, fIds] of Object.entries(rawMap)) {
                const names = asArray(fIds).map(id => idToName.get(String(id))).filter(Boolean);
                if (file && names.length > 0) bgFoldersByFile[file] = names;
            }
            return { folders, bgFoldersByFile, imageFolderMap: rawMap };
        } catch (_) {
            return { folders: [], bgFoldersByFile: {}, imageFolderMap: {} };
        }
    }

    async function applyBackgroundFoldersInSt(vaultBgFoldersObj) {
        if (!vaultBgFoldersObj || typeof vaultBgFoldersObj !== 'object') return 0;
        const entries = Object.entries(vaultBgFoldersObj);
        if (entries.length === 0) return 0;
        try {
            const headers = await getHeaders();
            headers['Content-Type'] = 'application/json';
            const existingBgs = new Set((await fetchStBackgrounds()).map(x => String(x)));
            const stateFolders = await fetchStBackgroundFolders();
            const nameToId = new Map();
            for (const f of stateFolders.folders) {
                if (f && f.id && f.name) nameToId.set(String(f.name).trim(), String(f.id));
            }
            const curMap = stateFolders.imageFolderMap || {};
            const assignByFolderId = new Map();

            for (const [bgFile, rawTags] of entries) {
                if (!bgFile || !existingBgs.has(bgFile)) continue;
                // Take the 1st-level segment for any tag path (e.g. "A/B/C" -> "A")
                const topTags = Array.from(new Set(
                    asArray(rawTags)
                        .map(t => String(t || '').split('/')[0].trim())
                        .filter(Boolean)
                ));
                if (topTags.length === 0) continue;
                const alreadyIds = new Set(asArray(curMap[bgFile]).map(String));
                for (const tagName of topTags) {
                    let fid = nameToId.get(tagName);
                    if (!fid) {
                        const cr = await mainFetch('/api/image-metadata/folders/create', {
                            method: 'POST',
                            headers,
                            body: JSON.stringify({ name: tagName })
                        });
                        if (cr.ok) {
                            const created = await cr.json().catch(() => null);
                            if (created && created.id) {
                                fid = String(created.id);
                                nameToId.set(tagName, fid);
                            }
                        }
                    }
                    if (fid && !alreadyIds.has(fid)) {
                        if (!assignByFolderId.has(fid)) assignByFolderId.set(fid, []);
                        assignByFolderId.get(fid).push('backgrounds/' + bgFile);
                        alreadyIds.add(fid);
                    }
                }
            }

            let assignedCount = 0;
            for (const [fid, paths] of assignByFolderId.entries()) {
                if (paths.length === 0) continue;
                const ar = await mainFetch('/api/image-metadata/folders/assign', {
                    method: 'POST',
                    headers,
                    body: JSON.stringify({ id: fid, paths })
                });
                if (ar.ok) assignedCount += paths.length;
            }
            return assignedCount;
        } catch (_) {
            return 0;
        }
    }

    async function applyBackgroundRenamesInSt(pendingRenames) {
        const list = asArray(pendingRenames);
        if (list.length === 0) return [];
        const acked = [];
        try {
            const headers = await getHeaders();
            headers['Content-Type'] = 'application/json';
            const existingBgs = new Set((await fetchStBackgrounds()).map(x => String(x)));
            let renamedCount = 0;

            for (const item of list) {
                const oldFile = String(item && item.oldFile || '').trim();
                const newFile = String(item && item.newFile || '').trim();
                if (!oldFile || !newFile || oldFile === newFile) continue;

                // If old file doesn't exist in ST, ack to clear queue (either already renamed or never pushed)
                if (!existingBgs.has(oldFile)) {
                    acked.push({ oldFile, newFile, ok: existingBgs.has(newFile) });
                    continue;
                }
                if (existingBgs.has(newFile)) {
                    acked.push({ oldFile, newFile, ok: false });
                    continue;
                }
                try {
                    const r = await mainFetch('/api/backgrounds/rename', {
                        method: 'POST',
                        headers,
                        body: JSON.stringify({ old_bg: oldFile, new_bg: newFile })
                    });
                    if (r.ok) {
                        existingBgs.delete(oldFile);
                        existingBgs.add(newFile);
                        renamedCount++;
                        acked.push({ oldFile, newFile, ok: true });
                    }
                } catch (_) {
                }
            }

            if (renamedCount > 0) {
                // 1. Update already-rendered background DOM nodes immediately (works even inside sandboxed iframes)
                try {
                    const renamedMap = new Map(acked.filter(x => x.ok).map(x => [x.oldFile, x.newFile]));
                    const cards = mainDoc.querySelectorAll('.bg_example[bgfile]');
                    cards.forEach(el => {
                        const cur = el.getAttribute('bgfile');
                        const next = cur && renamedMap.get(cur);
                        if (!next) return;
                        el.setAttribute('bgfile', next);
                        el.setAttribute('title', next);
                        const titleEl = el.querySelector('.BGSampleTitle');
                        if (titleEl) titleEl.textContent = next.replace(/\.[^.]+$/, '');
                    });
                } catch (_) {}

                // 2. Also ask SillyTavern's native backgrounds module to refresh its cache & list
                try {
                    const bgModUrl = new URL('/scripts/backgrounds.js', mainWin.location.href).href;
                    const bgMod = await import(bgModUrl);
                    if (bgMod && typeof bgMod.getBackgrounds === 'function') {
                        await bgMod.getBackgrounds();
                    }
                } catch (_) {}
            }
        } catch (_) {
        }
        return acked;
    }

    async function syncThemeTagsBidirectional(silent) {
        if (!state.connected) return;
        try {
            const payload = extractCompanionTagPayload();
            const bgFolderState = await fetchStBackgroundFolders();
            payload.backgroundFolders = bgFolderState.bgFoldersByFile || {};
            const res = await callToolWithRetry('stvault_sync_theme_tags', payload);
            if (!res || !res.ok) return;

            // Apply APP-side background renames -> SillyTavern native /api/backgrounds/rename first!
            const pendingRenames = asArray(res.pendingBgRenames);
            let renamedInSt = 0;
            if (pendingRenames.length > 0) {
                const acked = await applyBackgroundRenamesInSt(pendingRenames);
                renamedInSt = acked.filter(x => x.ok).length;
                if (acked.length > 0) {
                    try {
                        await callToolWithRetry('stvault_sync_theme_tags', { ackedBgRenames: acked });
                    } catch (_) {}
                }
                if (renamedInSt > 0) {
                    try { await syncInventory(); } catch (_) {}
                }
            }

            const vaultPaths = asArray(res.vaultTagPaths);
            const vaultThemeTags = asObject(res.vaultThemeTags) || {};
            const rawVaultBgBindings = asObject(res.backgroundBindings) || {};
            const vaultBgFolders = asObject(res.vaultBackgroundFolders) || {};

            // Double-guard: only pass App background bindings for themes that have NO binding in Tavern yet
            const currentStBgBindings = asObject(payload && payload.backgroundBindings) || {};
            const fillOnlyBgBindings = {};
            for (const [tName, bgFile] of Object.entries(rawVaultBgBindings)) {
                if (tName && bgFile && !currentStBgBindings[tName]) {
                    fillOnlyBgBindings[tName] = bgFile;
                }
            }

            // Apply APP top-level background tags -> SillyTavern native background folders
            const assignedFoldersInSt = await applyBackgroundFoldersInSt(vaultBgFolders);

            // Broadcast vault tags & fill-only background bindings to st-theme-companion
            try {
                mainDoc.dispatchEvent(new CustomEvent('stvault:tagsSynced', {
                    detail: {
                        tagPaths: vaultPaths,
                        themeTags: vaultThemeTags,
                        backgroundBindings: fillOnlyBgBindings
                    }
                }));
            } catch (_) {}

            if (!silent) {
                const uApp = res.updatedThemesInApp || 0;
                const aCat = res.addedCategoryPaths || 0;
                const uBg = res.updatedBgBindings || 0;
                const uFld = res.updatedBgFolders || 0;
                const renameStr = renamedInSt > 0 ? ('，背景改名 ' + renamedInSt) : '';
                log('联动同步完成：美化标签 ' + uApp + '（新分类 ' + aCat + '），背景绑定 ' + uBg + '，背景文件夹 ' + (uFld + assignedFoldersInSt) + renameStr);
            }
        } catch (e) {
            if (!silent) log('标签同步失败：' + (e && e.message ? e.message : String(e)));
        }
    }

    function sanitizeFileStem(raw, fallback) {
        const cleaned = String(raw || '').trim().replace(/[\\/:*?"<>|]/g, '_').replace(/\s+/g, ' ').trim();
        return cleaned || fallback || 'item';
    }

    function normalizeHelperFolderTag(raw) {
        return String(raw || '').trim().replace(/[\\/／>]+/g, '-').replace(/\s+/g, ' ').trim();
    }

    function fetchStHelperScripts() {
        let trees = [];
        try {
            const th = mainWin.TavernHelper;
            if (th && typeof th.getScriptTrees === 'function') {
                trees = asArray(th.getScriptTrees({ type: 'global' }));
            }
        } catch (_) {}
        if (!trees.length) {
            try {
                const ctx = contextApi();
                const extSet = ctx.extensionSettings || ctx.extension_settings || {};
                const thSet = extSet['tavern_helper'] || extSet['JS-Slash-Runner'] || extSet['TavernHelper'] || null;
                if (thSet && typeof thSet === 'object') {
                    trees = betterArray(thSet.script_trees, betterArray(thSet.scriptTrees, thSet.scripts));
                }
            } catch (_) {}
        }

        const out = [];
        const usedFileNames = new Set();
        let seq = 0;

        function walk(nodes, topFolder) {
            for (const rawNode of asArray(nodes)) {
                const node = asObject(rawNode);
                if (!node) continue;
                if (node.type === 'folder' && Array.isArray(node.scripts)) {
                    const folderName = topFolder || normalizeHelperFolderTag(node.name || '');
                    walk(node.scripts, folderName);
                    continue;
                }
                if (node.type === 'script' || node.content != null || node.code != null || node.script != null) {
                    seq++;
                    const name = String(node.name || node.scriptName || ('helper_' + seq)).trim();
                    const id = String(node.id || '').trim();
                    const folder = topFolder || '';
                    const payload = {
                        type: 'script',
                        enabled: typeof node.enabled === 'boolean' ? node.enabled : (typeof node.disabled === 'boolean' ? !node.disabled : true),
                        name,
                        id: id || ('th-' + seq),
                        content: String(node.content != null ? node.content : (node.code != null ? node.code : (node.script != null ? node.script : ''))),
                        info: String(node.info != null ? node.info : (node.description != null ? node.description : '')),
                        button: (node.button && typeof node.button === 'object') ? node.button : { enabled: true, buttons: [] },
                        data: (node.data && typeof node.data === 'object' && !Array.isArray(node.data)) ? node.data : {},
                        export_with: (node.export_with && typeof node.export_with === 'object') ? node.export_with : { data: true, button: true }
                    };
                    let stem = sanitizeFileStem(name, 'helper_' + seq);
                    let fileName = stem + '.json';
                    if (usedFileNames.has(fileName.toLowerCase())) {
                        const suffix = folder ? ('_' + sanitizeFileStem(folder, 'dir')) : ('_' + seq);
                        fileName = stem + suffix + '.json';
                        let dupIdx = 2;
                        while (usedFileNames.has(fileName.toLowerCase())) {
                            fileName = stem + suffix + '_' + (dupIdx++) + '.json';
                        }
                    }
                    usedFileNames.add(fileName.toLowerCase());
                    const key = id ? ('id:' + id) : ('idx:' + seq + ':' + name);
                    out.push({
                        key,
                        id,
                        name,
                        folder,
                        tags: folder ? [folder] : [],
                        fileName,
                        payload
                    });
                }
            }
        }

        walk(trees, '');
        return out;
    }

    async function syncInventory() {
        if (!state.connected) return;
        try {
            const [src, chars] = await Promise.all([fetchStSettings(), fetchStCharacters()]);
            const themes = asArray(src.themes).map(t => {
                const obj = asObject(t);
                return obj && (obj.name || obj.theme_name);
            }).filter(Boolean);
            const worldbooks = asArray(src.world_names).map(w => String(w || '').trim()).filter(Boolean);
            const presets = extractPresetNames(src);
            const characters = chars.map(c => c && (c.name || c.avatar)).filter(Boolean);
            const backgrounds = await fetchStBackgrounds().catch(() => []);
            const helpers = fetchStHelperScripts().map(h => h.name).filter(Boolean);

            await callTool('stvault_sync_inventory', { themes, characters, worldbooks, presets, backgrounds, helpers });
            setStatus('已连接 · 美化 ' + themes.length + ' · 卡 ' + characters.length + ' · 书 ' + worldbooks.length + ' · 预设 ' + presets.length + ' · 背景 ' + backgrounds.length + ' · 脚本 ' + helpers.length, 'stv-ok');
            log('同步清单完成：美化 ' + themes.length + ' · 角色卡 ' + characters.length + ' · 世界书 ' + worldbooks.length + ' · 预设 ' + presets.length + ' · 背景 ' + backgrounds.length + ' · 助手脚本 ' + helpers.length);
        } catch (e) {
            log('同步清单失败：' + (e && e.message ? e.message : String(e)));
        }
    }

    async function pushBytesToVault(kind, fileName, bytes, tags, opts) {
        const tagArr = Array.isArray(tags) && tags.length > 0 ? tags : undefined;
        const single = Boolean(opts && opts.single);
        if (bytes.length <= FAST_LIMIT_BYTES) {
            try {
                return await callToolWithRetry('stvault_push_fast', { kind, fileName, data: bytesToBase64(bytes), tags: tagArr, single });
            } catch (e) {
                const msg = e && e.message ? e.message : '';
                if (msg.includes('导入解析失败')) throw e;
            }
        }
        const begin = await callToolWithRetry('stvault_push_begin', { kind, fileName, bytes: bytes.length, tags: tagArr, single });
        if (!begin || !begin.opId) throw new Error('上传会话创建失败');
        const opId = begin.opId;
        let idx = 0;
        for (let off = 0; off < bytes.length; off += CHUNK_BYTES) {
            const slice = bytes.subarray(off, Math.min(bytes.length, off + CHUNK_BYTES));
            await callToolWithRetry('stvault_push_chunk', { opId, index: idx++, data: bytesToBase64(slice) });
        }
        return callToolWithRetry('stvault_push_end', { opId });
    }

    function describePushResult(label, name, res, extra) {
        const st = res && res.status ? String(res.status) : 'imported';
        const suffix = extra || '';
        if (st === 'imported') return '已推送并入库' + label + '：' + name + suffix;
        if (st === 'overwritten') return '已推送并覆盖更新' + label + '：' + name + suffix;
        if (st === 'unchanged') return '内容一致（无需更新）' + label + '：' + name + suffix;
        if (st === 'conflict') return '已推送' + label + '（近似名，请到酒馆匣「待确认」处理）：' + name;
        if (st === 'skipped_embedded') return '已跳过' + label + '（同名角色卡已内嵌）：' + name;
        return '已推送' + label + '：' + name + suffix;
    }

    async function flushBatch(batch) {
        if (!batch.length) return 0;
        try {
            const res = await callToolWithRetry('stvault_push_batch', { items: batch });
            return (res && typeof res.count === 'number') ? res.count : batch.length;
        } catch (_) {
            let ok = 0;
            for (const it of batch) {
                try {
                    await pushBytesToVault(it.kind, it.fileName, base64ToBytes(it.data), it.tags);
                    ok++;
                } catch (_2) {}
            }
            return ok;
        }
    }

    async function pushItemsBatched(kind, items, label) {
        const doneSet = getCheckpointSet(kind);
        const pending = items.filter((it) => !doneSet.has(it.fileName));
        const skipped = items.length - pending.length;
        if (skipped > 0) {
            log('断点续传：跳过已推 ' + skipped + ' 个，继续推送剩余 ' + pending.length + ' 个' + label);
        }
        if (pending.length === 0) {
            clearCheckpoint(kind);
            return 0;
        }

        let sent = 0;
        let batch = [];
        let batchNames = [];
        let batchBytes = 0;
        let hadError = false;

        async function commitBatch() {
            if (!batch.length) return;
            const n = await flushBatch(batch);
            if (n > 0) {
                sent += n;
                for (const fn of batchNames) doneSet.add(fn);
            } else {
                hadError = true;
            }
            batch = [];
            batchNames = [];
            batchBytes = 0;
        }

        for (let i = 0; i < pending.length; i++) {
            const { fileName, bytes, tags } = pending[i];
            const prog = skipped + i + 1;
            if (bytes.length > FAST_LIMIT_BYTES) {
                await commitBatch();
                setStatus('正在推送' + label + ' ' + prog + '/' + items.length, 'stv-ok');
                try {
                    await pushBytesToVault(kind, fileName, bytes, tags);
                    doneSet.add(fileName);
                    sent++;
                } catch (e) {
                    hadError = true;
                    log(label + '推送失败（' + fileName + '）：' + (e && e.message ? e.message : String(e)));
                }
                continue;
            }
            const b64 = bytesToBase64(bytes);
            if (batch.length >= BATCH_MAX_ITEMS || (batch.length > 0 && batchBytes + b64.length > BATCH_MAX_BYTES)) {
                setStatus('极速批量推送' + label + ' ' + (skipped + i) + '/' + items.length + '...', 'stv-ok');
                await commitBatch();
            }
            const entry = { kind, fileName, data: b64 };
            if (Array.isArray(tags) && tags.length > 0) entry.tags = tags;
            batch.push(entry);
            batchNames.push(fileName);
            batchBytes += b64.length;
        }
        if (batch.length) {
            setStatus('极速批量推送' + label + ' ' + items.length + '/' + items.length + '...', 'stv-ok');
            await commitBatch();
        }
        if (!hadError && doneSet.size >= items.length) {
            clearCheckpoint(kind);
        }
        return sent;
    }

    async function runPool(list, concurrency, worker) {
        let idx = 0;
        const runners = [];
        const n = Math.min(concurrency, list.length);
        for (let w = 0; w < n; w++) {
            runners.push((async () => {
                while (idx < list.length) {
                    const cur = idx++;
                    await worker(list[cur], cur);
                }
            })());
        }
        await Promise.all(runners);
    }

    async function handlePull(kind) {
        log('开始极速同步：' + kind);
        setStatus('正在同步 ' + kind + ' 到酒馆匣...', 'stv-ok');
        const enc = new TextEncoder();
        let totalSent = 0;
        let failCount = 0;
        const src = await fetchStSettings();

        if (kind === 'all' || kind === 'theme') {
            await syncThemeTagsBidirectional(true);
            const companionMap = extractCompanionTagPayload().themeTags;
            const themes = asArray(src.themes).map(asObject).filter(Boolean);
            log('读取到美化 ' + themes.length + ' 个，极速批量推送中...');
            const prepared = themes.map((t, i) => {
                const tName = String(t.name || t.theme_name || ('theme_' + (i + 1)));
                const cTags = companionMap[tName] || [];
                const xiaTags = (t._xia && Array.isArray(t._xia.tags)) ? t._xia.tags : [];
                const mergedTags = Array.from(new Set([...cTags, ...xiaTags])).filter(Boolean);
                const copy = Object.assign({}, t);
                if (mergedTags.length > 0) {
                    copy._xia = Object.assign({}, copy._xia || {}, { tags: mergedTags });
                }
                return {
                    fileName: tName + '.json',
                    bytes: enc.encode(JSON.stringify(copy, null, 2)),
                    tags: mergedTags
                };
            });
            totalSent += await pushItemsBatched('theme', prepared, '美化');
        }
        if (kind === 'all' || kind === 'character') {
            const chars = (await fetchStCharacters()).filter(c => c && c.avatar);
            log('读取到角色卡 ' + chars.length + ' 张，3 路并发推送中...');
            const headers = await getHeaders();
            headers['Content-Type'] = 'application/json';
            let doneChars = 0;
            await runPool(chars, 3, async (c) => {
                try {
                    const r = await mainFetch('/api/characters/export', {
                        method: 'POST', headers,
                        body: JSON.stringify({ format: 'png', avatar_url: c.avatar })
                    });
                    if (!r.ok) { failCount++; return; }
                    const buf = new Uint8Array(await r.arrayBuffer());
                    await pushBytesToVault('character', c.avatar, buf);
                    totalSent++;
                } catch (e) {
                    failCount++;
                    log('角色卡推送失败（' + (c.name || c.avatar) + '）：' + (e && e.message ? e.message : String(e)));
                } finally {
                    doneChars++;
                    setStatus('并发推送角色卡 ' + doneChars + '/' + chars.length, 'stv-ok');
                }
            });
        }
        if (kind === 'all' || kind === 'worldbook') {
            const names = asArray(src.world_names).map(w => String(w || '').trim()).filter(Boolean);
            log('读取到世界书 ' + names.length + ' 本，并发拉取并批量推送中...');
            const headers = await getHeaders();
            headers['Content-Type'] = 'application/json';
            const prepared = [];
            await runPool(names, 4, async (name) => {
                try {
                    const r = await mainFetch('/api/worldinfo/get', { method: 'POST', headers, body: JSON.stringify({ name }) });
                    if (!r.ok) {
                        failCount++;
                        log('世界书读取失败（' + name + '）：HTTP ' + r.status);
                        return;
                    }
                    const wb = await r.json();
                    if (!wb || typeof wb !== 'object') {
                        failCount++;
                        log('世界书内容为空（' + name + '）');
                        return;
                    }
                    wb.name = wb.name || name;
                    prepared.push({ fileName: name + '.json', bytes: enc.encode(JSON.stringify(wb, null, 2)) });
                } catch (e) {
                    failCount++;
                    log('世界书读取异常（' + name + '）：' + (e && e.message ? e.message : String(e)));
                }
            });
            totalSent += await pushItemsBatched('worldbook', prepared, '世界书');
        }
        if (kind === 'all' || kind === 'preset') {
            const presetsArr = asArray(src.openai_settings);
            const rawNames = src.openai_setting_names;
            const prepared = [];
            if (Array.isArray(rawNames)) {
                presetsArr.forEach((raw, idx) => {
                    const obj = asObject(raw);
                    if (obj) {
                        const pName = String(rawNames[idx] || obj.name || ('preset_' + (idx + 1)));
                        prepared.push({ fileName: pName + '.json', bytes: enc.encode(JSON.stringify(obj, null, 2)) });
                    }
                });
            } else if (rawNames && typeof rawNames === 'object') {
                for (const [pName, pIdx] of Object.entries(rawNames)) {
                    const obj = asObject(presetsArr[pIdx]);
                    if (obj) prepared.push({ fileName: pName + '.json', bytes: enc.encode(JSON.stringify(obj, null, 2)) });
                }
            }
            log('读取到预设 ' + prepared.length + ' 个，极速批量推送中...');
            totalSent += await pushItemsBatched('preset', prepared, '预设');
        }
        if (kind === 'all' || kind === 'background') {
            const bgs = await fetchStBackgrounds();
            log('读取到背景图 ' + bgs.length + ' 张，并发推送中...');
            let doneBgs = 0;
            await runPool(bgs, 3, async (bgName) => {
                try {
                    const r = await mainFetch('/backgrounds/' + encodeURIComponent(bgName));
                    if (!r.ok) { failCount++; return; }
                    const buf = new Uint8Array(await r.arrayBuffer());
                    await pushBytesToVault('background', bgName, buf);
                    totalSent++;
                } catch (_) {
                    failCount++;
                } finally {
                    doneBgs++;
                    setStatus('推送背景图 ' + doneBgs + '/' + bgs.length, 'stv-ok');
                }
            });
        }
        if (kind === 'all' || kind === 'helper') {
            const helpers = fetchStHelperScripts();
            log('读取到酒馆助手脚本 ' + helpers.length + ' 个，极速批量推送中...');
            const prepared = helpers.map((h) => ({
                fileName: h.fileName,
                bytes: enc.encode(JSON.stringify(h.payload, null, 2)),
                tags: h.tags
            }));
            totalSent += await pushItemsBatched('helper', prepared, '助手脚本');
        }
        if (kind === 'theme') {
            // Also push any backgrounds bound to themes so bindings immediately resolve in the App
            const bgBindings = extractCompanionTagPayload().backgroundBindings || {};
            const boundFiles = Array.from(new Set(Object.values(bgBindings).filter(Boolean)));
            if (boundFiles.length > 0) {
                log('同步推送已绑定背景图 ' + boundFiles.length + ' 张...');
                await runPool(boundFiles, 3, async (bgName) => {
                    try {
                        const r = await mainFetch('/backgrounds/' + encodeURIComponent(bgName));
                        if (!r.ok) return;
                        await pushBytesToVault('background', bgName, new Uint8Array(await r.arrayBuffer()));
                    } catch (_) {}
                });
            }
        }
        if (kind === 'all' || kind === 'theme' || kind === 'background') {
            await syncThemeTagsBidirectional(true);
        }

        const summary = '同步完成：推送 ' + totalSent + ' 项' + (failCount > 0 ? '（失败 ' + failCount + '）' : '');
        try { await callTool('stvault_pull_done', { summary }); } catch (_) {}
        setStatus(summary, 'stv-ok');
        log(summary);
    }

    async function fetchOutboxBytes(id) {
        const chunks = [];
        let offset = 0;
        let total = 0;
        while (true) {
            const res = await callTool('stvault_outbox_fetch', { id, offset, length: CHUNK_BYTES });
            const part = base64ToBytes(res.data || '');
            chunks.push(part);
            offset += part.length;
            total += part.length;
            if (res.eof || part.length === 0) break;
        }
        const out = new Uint8Array(total);
        let pos = 0;
        for (const c of chunks) { out.set(c, pos); pos += c.length; }
        return out;
    }

    async function installIntoTavern(item, bytes) {
        const headers = await getHeaders();
        const text = () => new TextDecoder('utf-8').decode(bytes);
        const stripExt = (n) => String(n || '').replace(/\.(json|png|css|txt|js)$/i, '');

        if (item.kind === 'theme') {
            headers['Content-Type'] = 'application/json';
            const themeObj = JSON.parse(text());
            themeObj.name = themeObj.name || stripExt(item.name || item.fileName);
            const r = await mainFetch('/api/themes/save', { method: 'POST', headers, body: JSON.stringify(themeObj) });
            if (!r.ok) throw new Error('保存美化失败');
            try {
                // Keep native ST #themes dropdown in sync even without st-theme-companion
                const themeSel = mainDoc.getElementById('themes');
                if (themeSel && themeObj.name) {
                    const exists = Array.from(themeSel.options || []).some(o => o.value === themeObj.name || o.textContent === themeObj.name);
                    if (!exists) {
                        const opt = mainDoc.createElement('option');
                        opt.value = themeObj.name;
                        opt.textContent = themeObj.name;
                        themeSel.appendChild(opt);
                    }
                }
            } catch (_) {}
            try {
                const tags = Array.isArray(item.tags) ? item.tags : [];
                const category = typeof item.category === 'string' ? item.category : (typeof item.folder === 'string' ? item.folder : '');
                mainDoc.dispatchEvent(new CustomEvent('stvault:themePushed', {
                    detail: { theme: themeObj, tags, category, autoApply: Boolean(item.autoApply) }
                }));
            } catch (_) {}
            return;
        }
        if (item.kind === 'character') {
            delete headers['Content-Type'];
            delete headers['content-type'];
            const isJson = /\.json$/i.test(item.fileName);
            const form = new FormData();
            form.append('avatar', new Blob([bytes], { type: isJson ? 'application/json' : 'image/png' }), item.fileName);
            form.append('file_type', isJson ? 'json' : 'png');
            const r = await mainFetch('/api/characters/import', { method: 'POST', headers, body: form });
            if (!r.ok) throw new Error('导入角色卡失败');
            return;
        }
        if (item.kind === 'worldbook') {
            delete headers['Content-Type'];
            delete headers['content-type'];
            const fn = /\.json$/i.test(item.fileName) ? item.fileName : (item.fileName + '.json');
            const form = new FormData();
            form.append('avatar', new Blob([bytes], { type: 'application/json' }), fn);
            const r = await mainFetch('/api/worldinfo/import', { method: 'POST', headers, body: form });
            if (!r.ok) throw new Error('导入世界书失败');
            return;
        }
        if (item.kind === 'preset') {
            const preset = JSON.parse(text());
            const presetName = stripExt(item.name || item.fileName);
            const ctx = contextApi();
            const pm = typeof ctx.getPresetManager === 'function' ? ctx.getPresetManager('openai') : null;
            if (pm && typeof pm.savePreset === 'function') {
                await pm.savePreset(presetName, preset);
                return;
            }
            headers['Content-Type'] = 'application/json';
            const r = await mainFetch('/api/presets/save', {
                method: 'POST', headers,
                body: JSON.stringify({ name: presetName, apiId: 'openai', preset })
            });
            if (!r.ok) throw new Error('保存预设失败');
            return;
        }
        if (item.kind === 'regex') {
            const ctx = contextApi();
            const settings = ctx.extensionSettings || ctx.extension_settings;
            if (!settings) throw new Error('无法访问正则设置');
            const parsed = JSON.parse(text());
            const list = Array.isArray(parsed) ? parsed : [parsed];
            const cur = Array.isArray(settings.regex) ? settings.regex.slice() : [];
            const makeUuid = () => {
                if (typeof ctx.uuidv4 === 'function') return ctx.uuidv4();
                if (mainWin.crypto && typeof mainWin.crypto.randomUUID === 'function') return mainWin.crypto.randomUUID();
                return 'rx-' + Date.now() + '-' + Math.random().toString(16).slice(2);
            };
            for (const raw of list) {
                if (!raw || typeof raw !== 'object') continue;
                const s = Object.assign({}, raw);
                if (!s.id) s.id = makeUuid();
                const hitIdx = cur.findIndex(x => x && ((x.id && x.id === s.id) || (s.scriptName && x.scriptName === s.scriptName)));
                if (hitIdx >= 0) cur[hitIdx] = s;
                else cur.push(s);
            }
            settings.regex = cur;
            await saveStSettings();
            return;
        }
        if (item.kind === 'qr') {
            const qr = JSON.parse(text());
            if (!qr || typeof qr !== 'object') throw new Error('无效的快速回复数据');
            if (!qr.name) qr.name = stripExt(item.name || item.fileName);
            if (!Array.isArray(qr.qrList)) qr.qrList = [];
            let qrLiveApplied = false;
            try {
                const api = mainWin.quickReplyApi;
                if (api && api.manager) {
                    const qrsMod = await import(new URL('/scripts/extensions/quick-reply/src/QuickReplySet.js', mainWin.location.href).href);
                    const qrMod = await import(new URL('/scripts/extensions/quick-reply/src/QuickReply.js', mainWin.location.href).href);
                    const QuickReplySet = qrsMod && qrsMod.QuickReplySet;
                    const QuickReply = qrMod && qrMod.QuickReply;
                    if (QuickReplySet && QuickReply) {
                        const props = JSON.parse(JSON.stringify(qr));
                        const qrs = QuickReplySet.from(props);
                        qrs.qrList = asArray(props.qrList).map(it => QuickReply.from(it));
                        if (typeof qrs.init === 'function') qrs.init();
                        const oldQrs = typeof QuickReplySet.get === 'function' ? QuickReplySet.get(qrs.name) : null;
                        if (oldQrs && Array.isArray(QuickReplySet.list)) {
                            const idx = QuickReplySet.list.indexOf(oldQrs);
                            if (idx > -1) QuickReplySet.list.splice(idx, 1, qrs);
                            else QuickReplySet.list.push(qrs);
                        } else if (Array.isArray(QuickReplySet.list)) {
                            const idx = QuickReplySet.list.findIndex(it =>
                                String(it && it.name || '').toLowerCase().localeCompare(String(qrs.name || '').toLowerCase()) > 0
                            );
                            if (idx > -1) QuickReplySet.list.splice(idx, 0, qrs);
                            else QuickReplySet.list.push(qrs);
                        }
                        await qrs.save();
                        qrLiveApplied = true;
                    }
                }
            } catch (_) {}
            if (!qrLiveApplied) {
                headers['Content-Type'] = 'application/json';
                const r = await mainFetch('/api/quick-replies/save', { method: 'POST', headers, body: JSON.stringify(qr) });
                if (!r.ok) throw new Error('保存快速回复失败');
            }
            return;
        }
        if (item.kind === 'helper') {
            const th = mainWin.TavernHelper;
            if (!th || (typeof th.updateScriptTreesWith !== 'function' && (typeof th.getScriptTrees !== 'function' || typeof th.replaceScriptTrees !== 'function'))) {
                throw new Error('酒馆未安装或未启用酒馆助手（JS-Slash-Runner）');
            }
            const ctx = contextApi();
            const makeUuid = () => {
                if (typeof ctx.uuidv4 === 'function') return ctx.uuidv4();
                if (mainWin.crypto && typeof mainWin.crypto.randomUUID === 'function') return mainWin.crypto.randomUUID();
                return 'th-' + Date.now() + '-' + Math.random().toString(16).slice(2);
            };
            const rawText = text();
            const fallbackName = stripExt(item.name || item.fileName) || '未命名脚本';
            const normalizeScript = (obj) => ({
                type: 'script',
                enabled: typeof obj.enabled === 'boolean' ? obj.enabled : (typeof obj.disabled === 'boolean' ? !obj.disabled : true),
                name: String(obj.name || obj.scriptName || fallbackName),
                id: String(obj.id || makeUuid()),
                content: String(obj.content != null ? obj.content : (obj.code != null ? obj.code : '')),
                info: String(obj.info != null ? obj.info : (obj.description != null ? obj.description : '')),
                button: (obj.button && typeof obj.button === 'object') ? obj.button : { enabled: true, buttons: [] },
                data: (obj.data && typeof obj.data === 'object' && !Array.isArray(obj.data)) ? obj.data : {},
                export_with: (obj.export_with && typeof obj.export_with === 'object') ? obj.export_with : { data: true, button: true }
            });
            const normalizeTreeItem = (entry) => {
                if (!entry || typeof entry !== 'object') return null;
                if (entry.type === 'folder' && Array.isArray(entry.scripts)) {
                    return {
                        type: 'folder',
                        enabled: typeof entry.enabled === 'boolean' ? entry.enabled : true,
                        name: String(entry.name || fallbackName),
                        id: String(entry.id || makeUuid()),
                        icon: typeof entry.icon === 'string' ? entry.icon : 'fa-solid fa-folder',
                        color: typeof entry.color === 'string' ? entry.color : undefined,
                        scripts: entry.scripts.filter(s => s && typeof s === 'object').map(normalizeScript)
                    };
                }
                return normalizeScript(entry);
            };
            let incoming = [];
            let parsed = null;
            try { parsed = JSON.parse(rawText); } catch (_) { parsed = null; }
            if (Array.isArray(parsed)) {
                incoming = parsed.map(normalizeTreeItem).filter(Boolean);
            } else if (parsed && typeof parsed === 'object') {
                if (Array.isArray(parsed.scripts) && parsed.type !== 'folder') {
                    incoming = parsed.scripts.map(normalizeTreeItem).filter(Boolean);
                } else {
                    const one = normalizeTreeItem(parsed);
                    if (one) incoming = [one];
                }
            } else {
                incoming = [normalizeScript({ name: fallbackName, content: rawText, enabled: true })];
            }
            if (incoming.length === 0) throw new Error('无效的酒馆助手脚本数据');

            const mergeTrees = (existing) => {
                const next = Array.isArray(existing) ? existing.slice() : [];
                for (const inc of incoming) {
                    const hitIdx = next.findIndex(t => t && (
                        (t.id && t.id === inc.id) ||
                        (t.type === inc.type && t.name && t.name === inc.name)
                    ));
                    if (hitIdx >= 0) {
                        const prev = next[hitIdx];
                        next[hitIdx] = Object.assign({}, prev, inc, { id: prev.id || inc.id });
                    } else {
                        next.push(inc);
                    }
                }
                return next;
            };
            if (typeof th.updateScriptTreesWith === 'function') {
                await th.updateScriptTreesWith(mergeTrees, { type: 'global' });
            } else {
                const curTrees = th.getScriptTrees({ type: 'global' });
                th.replaceScriptTrees(mergeTrees(curTrees), { type: 'global' });
            }
            return;
        }
        if (item.kind === 'background') {
            delete headers['Content-Type'];
            delete headers['content-type'];
            const fn = item.fileName || (item.name + '.png');
            const mime = /\.jpe?g$/i.test(fn) ? 'image/jpeg' : (/\.webp$/i.test(fn) ? 'image/webp' : 'image/png');
            const form = new FormData();
            form.append('avatar', new Blob([bytes], { type: mime }), fn);
            const r = await mainFetch('/api/backgrounds/upload', { method: 'POST', headers, body: form });
            if (!r.ok) throw new Error('上传背景图失败');
            const savedName = (await r.text().catch(() => '')).trim() || fn;
            const topTags = Array.from(new Set(
                asArray(item.tags).map(t => String(t || '').split('/')[0].trim()).filter(Boolean)
            ));
            if (topTags.length > 0) {
                await applyBackgroundFoldersInSt({ [savedName]: topTags });
            }
        }
    }

    async function refreshTavernUi(touchedKinds, touchedWorldbooks) {
        const ctx = contextApi();
        if (touchedKinds.has('character')) {
            try {
                if (typeof ctx.getCharacters === 'function') {
                    await ctx.getCharacters();
                }
            } catch (e) {
                log('刷新角色卡列表失败：' + (e && e.message ? e.message : String(e)));
            }
        }
        if (touchedKinds.has('worldbook')) {
            try {
                if (typeof ctx.updateWorldInfoList === 'function') {
                    await ctx.updateWorldInfoList();
                }
                const selEl = mainDoc.getElementById('world_editor_select');
                const curName = selEl && selEl.selectedOptions && selEl.selectedOptions[0]
                    ? String(selEl.selectedOptions[0].textContent || '').trim()
                    : '';
                if (curName && touchedWorldbooks.has(curName) && typeof ctx.reloadWorldInfoEditor === 'function') {
                    await ctx.reloadWorldInfoEditor(curName, true);
                }
            } catch (e) {
                log('刷新世界书列表失败：' + (e && e.message ? e.message : String(e)));
            }
        }
        if (touchedKinds.has('background')) {
            try {
                const bgModUrl = new URL('/scripts/backgrounds.js', mainWin.location.href).href;
                const bgMod = await import(bgModUrl);
                if (bgMod && typeof bgMod.getBackgrounds === 'function') {
                    await bgMod.getBackgrounds();
                }
            } catch (_) {}
        }
        if (touchedKinds.has('regex')) {
            try {
                const rxEngUrl = new URL('/scripts/extensions/regex/engine.js', mainWin.location.href).href;
                const rxEng = await import(rxEngUrl);
                if (rxEng && rxEng.RegexProvider && rxEng.RegexProvider.instance && typeof rxEng.RegexProvider.instance.clear === 'function') {
                    rxEng.RegexProvider.instance.clear();
                }
            } catch (_) {}
            try {
                if (ctx.eventSource && ctx.eventTypes && ctx.eventTypes.CHAT_CHANGED) {
                    const chatId = typeof ctx.getCurrentChatId === 'function' ? ctx.getCurrentChatId() : ctx.chatId;
                    await ctx.eventSource.emit(ctx.eventTypes.CHAT_CHANGED, chatId);
                }
            } catch (e) {
                log('刷新正则列表失败：' + (e && e.message ? e.message : String(e)));
            }
        }
        if (touchedKinds.has('qr')) {
            try {
                const api = mainWin.quickReplyApi;
                const mgr = api && api.manager;
                if (mgr) {
                    if (typeof mgr.rerender === 'function') mgr.rerender();
                    if (typeof mgr.prepareGlobalSetList === 'function') mgr.prepareGlobalSetList();
                    if (typeof mgr.prepareChatSetList === 'function') mgr.prepareChatSetList();
                    if (typeof mgr.prepareCharacterSetList === 'function') mgr.prepareCharacterSetList();
                }
                if (api && api.settings && typeof api.settings.onSave === 'function') {
                    api.settings.onSave();
                }
            } catch (e) {
                log('刷新快速回复列表失败：' + (e && e.message ? e.message : String(e)));
            }
        }
    }

    async function processOutbox() {
        const listed = await callTool('stvault_outbox_list', {});
        const items = (listed && Array.isArray(listed.items)) ? listed.items : [];
        if (items.length === 0) return;

        let okCount = 0;
        const touchedKinds = new Set();
        const touchedWorldbooks = new Set();
        for (const item of items) {
            try {
                const bytes = await fetchOutboxBytes(item.id);
                await installIntoTavern(item, bytes);
                await callTool('stvault_outbox_ack', { id: item.id });
                okCount++;
                if (item.kind) touchedKinds.add(item.kind);
                if (item.kind === 'worldbook') {
                    const wbName = String(item.name || item.fileName || '').replace(/\.json$/i, '').trim();
                    if (wbName) touchedWorldbooks.add(wbName);
                }
                log('已装入：' + item.name);
            } catch (e) {
                log('装入失败（' + item.name + '）：' + e.message);
            }
        }
        if (okCount > 0) {
            await refreshTavernUi(touchedKinds, touchedWorldbooks);
            await syncInventory();
        }
    }

    async function pollOnce() {
        if (!state.connected || state.busy || mainDoc.visibilityState !== 'visible') return;
        state.busy = true;
        try {
            await processOutbox();
            const pullRes = await callTool('stvault_pull_poll', {});
            state.pollFailCount = 0;
            if (pullRes && pullRes.pullKind) {
                await handlePull(pullRes.pullKind);
            }
        } catch (e) {
            state.pollFailCount++;
            if (state.pollFailCount >= 2) {
                state.connected = false;
                setStatus('连接已断开，请重新点「连接酒馆匣」', 'stv-err');
                if (state.pollTimer) { clearInterval(state.pollTimer); state.pollTimer = null; }
            }
        } finally {
            state.busy = false;
        }
    }

    async function fetchStBackgrounds() {
        try {
            const headers = await getHeaders();
            headers['Content-Type'] = 'application/json';
            const r = await mainFetch('/api/backgrounds/all', { method: 'POST', headers, body: '{}' });
            if (!r.ok) return [];
            const data = await r.json();
            const raw = Array.isArray(data) ? data : asArray(data && data.images);
            return raw.map(x => (typeof x === 'string' ? x : (x && x.filename) || '')).filter(Boolean);
        } catch (_) {
            return [];
        }
    }

    async function pushSingleItem(kind, targetName) {
        if (!state.connected) {
            try { await connect(); } catch (e) { log(e.message); return; }
        }
        const enc = new TextEncoder();
        const headers = await getHeaders();
        headers['Content-Type'] = 'application/json';
        setStatus('正在推送单个' + kind + '...', 'stv-ok');

        if (kind === 'theme') {
            const src = await fetchStSettings();
            const themes = asArray(src.themes).map(asObject).filter(Boolean);
            const nameToFind = targetName || (mainDoc.querySelector('#themes')?.value || '');
            const hit = themes.find(t => String(t.name || t.theme_name || '') === nameToFind) || themes[0];
            if (!hit) { log('未找到目标美化'); return; }
            const tName = String(hit.name || hit.theme_name || 'theme');
            const companionPayload = extractCompanionTagPayload();
            const companionMap = companionPayload.themeTags;
            const mergedTags = Array.from(new Set([...(companionMap[tName] || []), ...((hit._xia && Array.isArray(hit._xia.tags)) ? hit._xia.tags : [])])).filter(Boolean);
            const copy = Object.assign({}, hit);
            if (mergedTags.length > 0) copy._xia = Object.assign({}, copy._xia || {}, { tags: mergedTags });
            const res = await pushBytesToVault('theme', tName + '.json', enc.encode(JSON.stringify(copy, null, 2)), mergedTags, { single: true });
            const boundBg = (companionPayload.backgroundBindings && companionPayload.backgroundBindings[tName])
                || (hit._xia && typeof hit._xia.bg === 'string' ? hit._xia.bg.trim() : '');
            if (boundBg) {
                try {
                    const br = await mainFetch('/backgrounds/' + encodeURIComponent(boundBg));
                    if (br.ok) {
                        await pushBytesToVault('background', boundBg, new Uint8Array(await br.arrayBuffer()), undefined, { single: true });
                    }
                } catch (_) {}
            }
            await syncThemeTagsBidirectional(true);
            const msg = describePushResult('美化', tName, res, boundBg ? '（含绑定背景）' : '');
            setStatus(msg, 'stv-ok');
            log(msg);
            return;
        }
        if (kind === 'character') {
            const chars = (await fetchStCharacters()).filter(c => c && c.avatar);
            const ctx = contextApi();
            const curChar = (ctx.characters && ctx.characterId != null) ? ctx.characters[ctx.characterId] : null;
            const hit = targetName
                ? chars.find(c => c.name === targetName || c.avatar === targetName)
                : (curChar && curChar.avatar ? curChar : chars[0]);
            if (!hit || !hit.avatar) { log('当前未打开角色卡或未找到目标角色卡'); return; }
            const r = await mainFetch('/api/characters/export', {
                method: 'POST', headers, body: JSON.stringify({ format: 'png', avatar_url: hit.avatar })
            });
            if (!r.ok) throw new Error('导出角色卡失败');
            const res = await pushBytesToVault('character', hit.avatar, new Uint8Array(await r.arrayBuffer()), undefined, { single: true });
            const msg = describePushResult('角色卡', hit.name || hit.avatar, res);
            setStatus(msg, 'stv-ok');
            log(msg);
            return;
        }
        if (kind === 'worldbook') {
            const src = await fetchStSettings();
            const names = asArray(src.world_names).map(w => String(w || '').trim()).filter(Boolean);
            const name = targetName || names[0];
            if (!name) { log('未找到目标世界书'); return; }
            const r = await mainFetch('/api/worldinfo/get', { method: 'POST', headers, body: JSON.stringify({ name }) });
            if (!r.ok) throw new Error('读取世界书失败（HTTP ' + r.status + '）');
            const wb = await r.json();
            if (!wb || typeof wb !== 'object') throw new Error('世界书内容为空');
            wb.name = wb.name || name;
            const res = await pushBytesToVault('worldbook', name + '.json', enc.encode(JSON.stringify(wb, null, 2)), undefined, { single: true });
            const msg = describePushResult('世界书', name, res);
            setStatus(msg, 'stv-ok');
            log(msg);
            return;
        }
        if (kind === 'preset') {
            const src = await fetchStSettings();
            const presetsArr = asArray(src.openai_settings);
            const rawNames = src.openai_setting_names;
            const curPreset = targetName || (mainDoc.querySelector('#settings_preset_openai')?.selectedOptions?.[0]?.textContent?.trim() || '');
            let foundObj = null;
            let foundName = curPreset;
            if (Array.isArray(rawNames)) {
                const idx = rawNames.findIndex(n => String(n || '').trim() === curPreset);
                const pickIdx = idx >= 0 ? idx : 0;
                foundObj = asObject(presetsArr[pickIdx]);
                foundName = String(rawNames[pickIdx] || foundName || 'preset');
            } else if (rawNames && typeof rawNames === 'object') {
                const entry = Object.entries(rawNames).find(([k]) => k === curPreset) || Object.entries(rawNames)[0];
                if (entry) {
                    foundName = entry[0];
                    foundObj = asObject(presetsArr[entry[1]]);
                }
            }
            if (!foundObj) { log('未找到目标预设'); return; }
            const res = await pushBytesToVault('preset', foundName + '.json', enc.encode(JSON.stringify(foundObj, null, 2)), undefined, { single: true });
            const msg = describePushResult('预设', foundName, res);
            setStatus(msg, 'stv-ok');
            log(msg);
            return;
        }
        if (kind === 'background') {
            const bgs = await fetchStBackgrounds();
            const bgName = targetName || bgs[0];
            if (!bgName) { log('未找到目标背景图'); return; }
            const r = await mainFetch('/backgrounds/' + encodeURIComponent(bgName));
            if (!r.ok) throw new Error('读取背景图失败');
            const res = await pushBytesToVault('background', bgName, new Uint8Array(await r.arrayBuffer()), undefined, { single: true });
            await syncThemeTagsBidirectional(true);
            const msg = describePushResult('背景', bgName, res);
            setStatus(msg, 'stv-ok');
            log(msg);
            return;
        }
        if (kind === 'helper') {
            const helpers = fetchStHelperScripts();
            if (!helpers.length) {
                setStatus('未检测到酒馆助手全局脚本', 'stv-err');
                log('未检测到酒馆助手全局脚本（请确认已启用酒馆助手）');
                return;
            }
            const hit = targetName
                ? (helpers.find(h => h.key === targetName || h.id === targetName || h.name === targetName) || null)
                : helpers[0];
            if (!hit) { log('未找到目标助手脚本'); return; }
            const res = await pushBytesToVault(
                'helper',
                hit.fileName,
                enc.encode(JSON.stringify(hit.payload, null, 2)),
                hit.tags,
                { single: true }
            );
            const tagSuffix = hit.folder ? ('（一级标签：' + hit.folder + '）') : '';
            const msg = describePushResult('助手脚本', hit.name, res, tagSuffix);
            setStatus(msg, 'stv-ok');
            log(msg);
        }
    }

    function isIntervalPollingEnabled() {
        return localStorage.getItem('stv_bridge_poll_mode') === 'interval';
    }

    function startPolling() {
        if (state.pollTimer) { clearInterval(state.pollTimer); state.pollTimer = null; }
        if (isIntervalPollingEnabled()) {
            state.pollTimer = setInterval(pollOnce, 6000);
        }
    }

    function injectStyles() {
        if (mainDoc.getElementById('stv_bridge_inline_style')) return;
        const st = mainDoc.createElement('style');
        st.id = 'stv_bridge_inline_style';
        st.textContent = `
.stv-card{display:flex;flex-direction:column;gap:10px;padding:8px 2px}
.stv-sec{display:flex;flex-direction:column;gap:8px;padding:10px 12px;border-radius:10px;background:rgba(128,128,128,.08);border:1px solid rgba(128,128,128,.16)}
.stv-sec-head{display:flex;align-items:center;justify-content:space-between;gap:8px}
.stv-sec-title{font-size:12px;font-weight:600;opacity:.75;letter-spacing:.02em}
.stv-bridge-status{font-size:12px;padding:6px 10px;border-radius:8px;background:rgba(128,128,128,.1);opacity:.92;line-height:1.4}
.stv-bridge-status.stv-ok{background:rgba(22,163,74,.14);color:#22c55e}
.stv-bridge-status.stv-err{background:rgba(220,38,38,.14);color:#f87171}
.stv-grid2{display:grid;grid-template-columns:1fr 1fr;gap:6px}
.stv-grid3{display:grid;grid-template-columns:1fr 1fr 1fr;gap:6px}
.stv-btn{display:flex;align-items:center;justify-content:center;padding:7px 10px;border-radius:8px;font-size:12px;font-weight:500;cursor:pointer;background:rgba(128,128,128,.14);border:1px solid rgba(128,128,128,.18);transition:opacity .15s;user-select:none;text-align:center}
.stv-btn:hover{opacity:.85}
.stv-btn-primary{background:var(--SmartThemeQuoteColor, #3b82f6);color:#fff;border-color:transparent;font-weight:600}
.stv-toggle-row{display:flex;align-items:center;justify-content:space-between;font-size:12px;opacity:.88;padding-top:2px}
.stv-single-row{display:flex;gap:6px;align-items:center}
.stv-select{flex:1;min-width:0;padding:6px 8px;border-radius:8px;font-size:12px;background:rgba(0,0,0,.18);border:1px solid rgba(128,128,128,.22);color:inherit}
.stv-details summary{font-size:12px;opacity:.72;cursor:pointer;padding:2px 0;user-select:none}
.stv-bridge-log{font-size:11px;line-height:1.45;max-height:110px;overflow-y:auto;white-space:pre-wrap;word-break:break-all;padding:8px;border-radius:8px;background:rgba(0,0,0,.16);opacity:.8}
`;
        (mainDoc.head || mainDoc.documentElement).appendChild(st);
    }

    function buildHtml() {
        const autoOn = localStorage.getItem('stv_bridge_auto_connect') === '1';
        const intervalOn = isIntervalPollingEnabled();
        return `
<div class="inline-drawer">
  <div class="inline-drawer-toggle inline-drawer-header">
    <b>酒馆匣互联 <span style="font-weight:normal;opacity:.55;font-size:11px;">v1.17.32</span></b>
    <div class="inline-drawer-icon fa-solid fa-circle-chevron-down down"></div>
  </div>
  <div class="inline-drawer-content">
    <div class="stv-card">
      <div class="stv-sec">
        <div class="stv-sec-head">
          <span class="stv-sec-title">连接状态</span>
          <div class="stv-btn stv-btn-primary" id="stv_btn_connect" style="padding:4px 12px;">连接</div>
        </div>
        <div class="stv-bridge-status" id="stv_bridge_status">未连接 · 请先在酒馆匣开启互联</div>
        <label class="stv-toggle-row">
          <span>打开酒馆自动连接</span>
          <input type="checkbox" id="stv_chk_autoconnect" ${autoOn ? 'checked' : ''} />
        </label>
        <label class="stv-toggle-row">
          <span>定时轮询（关则仅切回时检查）</span>
          <input type="checkbox" id="stv_chk_pollmode" ${intervalOn ? 'checked' : ''} />
        </label>
      </div>

      <div class="stv-sec">
        <div class="stv-sec-head">
          <span class="stv-sec-title">单项推送到酒馆匣</span>
        </div>
        <div class="stv-grid3">
          <div class="stv-btn" id="stv_btn_cur_theme">当前美化</div>
          <div class="stv-btn" id="stv_btn_cur_char">当前角色</div>
          <div class="stv-btn" id="stv_btn_cur_preset">当前预设</div>
        </div>
        <div class="stv-single-row">
          <select class="stv-select" id="stv_sel_kind" style="flex:0 0 84px;">
            <option value="theme">美化</option>
            <option value="character">角色卡</option>
            <option value="worldbook">世界书</option>
            <option value="preset">预设</option>
            <option value="background">背景</option>
            <option value="helper">助手脚本</option>
          </select>
          <select class="stv-select" id="stv_sel_item"><option value="">点击加载...</option></select>
          <div class="stv-btn stv-btn-primary" id="stv_btn_push_one" style="flex:0 0 auto;padding:6px 11px;">推送</div>
        </div>
      </div>

      <div class="stv-sec">
        <div class="stv-grid2">
          <div class="stv-btn" id="stv_btn_receive">接收待装入</div>
          <div class="stv-btn" id="stv_btn_sync">同步清单与标签</div>
        </div>
        <details class="stv-details">
          <summary>全量批量推送</summary>
          <div class="stv-grid2" style="margin-top:8px;">
            <div class="stv-btn" id="stv_btn_push_themes">全部美化</div>
            <div class="stv-btn" id="stv_btn_push_chars">全部角色卡</div>
            <div class="stv-btn" id="stv_btn_push_wbs">全部世界书</div>
            <div class="stv-btn" id="stv_btn_push_presets">全部预设</div>
            <div class="stv-btn" id="stv_btn_push_bgs">全部背景</div>
            <div class="stv-btn" id="stv_btn_push_helpers">全部助手脚本</div>
          </div>
        </details>
      </div>

      <div class="stv-bridge-log" id="stv_bridge_log"></div>
    </div>
  </div>
</div>`;
    }

    async function runExclusive(task) {
        if (state.busy) {
            log('当前有同步任务正在进行，请稍候...');
            return;
        }
        state.busy = true;
        try {
            await task();
        } catch (e) {
            const msg = e && e.message ? e.message : String(e);
            setStatus('操作失败：' + msg, 'stv-err');
            log('操作失败：' + msg);
        } finally {
            state.busy = false;
        }
    }

    async function populateSinglePicker(root) {
        const selKind = root.querySelector('#stv_sel_kind');
        const selItem = root.querySelector('#stv_sel_item');
        if (!selKind || !selItem) return;
        const kind = selKind.value;
        selItem.innerHTML = '<option value="">加载中...</option>';
        try {
            let entries = [];
            if (kind === 'character') {
                const chars = await fetchStCharacters();
                entries = chars.filter(c => c && c.avatar).map(c => {
                    const n = String(c.name || c.avatar);
                    return { value: n, label: n };
                });
            } else if (kind === 'background') {
                const bgs = await fetchStBackgrounds();
                entries = bgs.map(n => ({ value: String(n), label: String(n) }));
            } else if (kind === 'helper') {
                const helpers = fetchStHelperScripts();
                entries = helpers.map(h => ({
                    value: h.key,
                    label: h.folder ? ('[' + h.folder + '] ' + h.name) : h.name
                }));
            } else {
                const src = await fetchStSettings();
                let names = [];
                if (kind === 'theme') {
                    names = asArray(src.themes).map(t => { const o = asObject(t); return o && (o.name || o.theme_name); }).filter(Boolean);
                } else if (kind === 'worldbook') {
                    names = asArray(src.world_names).map(w => String(w || '').trim()).filter(Boolean);
                } else if (kind === 'preset') {
                    names = extractPresetNames(src);
                }
                entries = names.map(n => ({ value: String(n), label: String(n) }));
            }
            selItem.innerHTML = '';
            if (!entries.length) {
                const emptyOpt = mainDoc.createElement('option');
                emptyOpt.value = '';
                emptyOpt.textContent = '（空）';
                selItem.appendChild(emptyOpt);
                return;
            }
            const frag = mainDoc.createDocumentFragment();
            for (const it of entries) {
                const opt = mainDoc.createElement('option');
                opt.value = it.value;
                opt.textContent = it.label;
                frag.appendChild(opt);
            }
            selItem.appendChild(frag);
        } catch (_) {
            selItem.innerHTML = '<option value="">加载失败</option>';
        }
    }

    function bindPanelButtons(root) {
        const byId = (id) => root.querySelector('#' + id);
        const btnConn = byId('stv_btn_connect');
        if (btnConn) btnConn.addEventListener('click', () => runExclusive(async () => {
            setStatus('正在连接酒馆匣...', '');
            try { await connect(); } catch (e) { log(e.message); }
        }));
        const chkAuto = byId('stv_chk_autoconnect');
        if (chkAuto) chkAuto.addEventListener('change', () => {
            localStorage.setItem('stv_bridge_auto_connect', chkAuto.checked ? '1' : '0');
            if (chkAuto.checked && !state.connected) {
                runExclusive(async () => { try { await connect(); } catch (_) {} });
            }
        });
        const chkPoll = byId('stv_chk_pollmode');
        if (chkPoll) chkPoll.addEventListener('change', () => {
            localStorage.setItem('stv_bridge_poll_mode', chkPoll.checked ? 'interval' : 'focus');
            startPolling();
            log(chkPoll.checked ? '已切换为：定时轮询（6秒）' : '已切换为：仅切回酒馆时自动检查');
        });
        const selKind = byId('stv_sel_kind');
        const selItem = byId('stv_sel_item');
        if (selKind) selKind.addEventListener('change', () => populateSinglePicker(root));
        if (selItem) selItem.addEventListener('focus', () => {
            if (selItem.options.length <= 1 && (!selItem.value)) populateSinglePicker(root);
        });
        const btnPushOne = byId('stv_btn_push_one');
        if (btnPushOne) btnPushOne.addEventListener('click', () => runExclusive(async () => {
            const k = selKind ? selKind.value : 'theme';
            const v = selItem ? selItem.value : '';
            if (!v) { await populateSinglePicker(root); return; }
            await pushSingleItem(k, v);
        }));
        const btnCurTheme = byId('stv_btn_cur_theme');
        if (btnCurTheme) btnCurTheme.addEventListener('click', () => runExclusive(() => pushSingleItem('theme', '')));
        const btnCurChar = byId('stv_btn_cur_char');
        if (btnCurChar) btnCurChar.addEventListener('click', () => runExclusive(() => pushSingleItem('character', '')));
        const btnCurPreset = byId('stv_btn_cur_preset');
        if (btnCurPreset) btnCurPreset.addEventListener('click', () => runExclusive(() => pushSingleItem('preset', '')));

        const btnSync = byId('stv_btn_sync');
        if (btnSync) btnSync.addEventListener('click', () => runExclusive(async () => {
            if (!state.connected) { try { await connect(); } catch (e) { log(e.message); return; } }
            await syncInventory();
            await syncThemeTagsBidirectional(false);
        }));
        const btnThemes = byId('stv_btn_push_themes');
        if (btnThemes) btnThemes.addEventListener('click', () => runExclusive(async () => {
            if (!state.connected) { try { await connect(); } catch (e) { log(e.message); return; } }
            await handlePull('theme');
        }));
        const btnChars = byId('stv_btn_push_chars');
        if (btnChars) btnChars.addEventListener('click', () => runExclusive(async () => {
            if (!state.connected) { try { await connect(); } catch (e) { log(e.message); return; } }
            await handlePull('character');
        }));
        const btnWbs = byId('stv_btn_push_wbs');
        if (btnWbs) btnWbs.addEventListener('click', () => runExclusive(async () => {
            if (!state.connected) { try { await connect(); } catch (e) { log(e.message); return; } }
            await handlePull('worldbook');
        }));
        const btnPresets = byId('stv_btn_push_presets');
        if (btnPresets) btnPresets.addEventListener('click', () => runExclusive(async () => {
            if (!state.connected) { try { await connect(); } catch (e) { log(e.message); return; } }
            await handlePull('preset');
        }));
        const btnBgs = byId('stv_btn_push_bgs');
        if (btnBgs) btnBgs.addEventListener('click', () => runExclusive(async () => {
            if (!state.connected) { try { await connect(); } catch (e) { log(e.message); return; } }
            await handlePull('background');
        }));
        const btnHelpers = byId('stv_btn_push_helpers');
        if (btnHelpers) btnHelpers.addEventListener('click', () => runExclusive(async () => {
            if (!state.connected) { try { await connect(); } catch (e) { log(e.message); return; } }
            await handlePull('helper');
        }));
        const btnRecv = byId('stv_btn_receive');
        if (btnRecv) btnRecv.addEventListener('click', () => runExclusive(async () => {
            if (!state.connected) { try { await connect(); } catch (e) { log(e.message); return; } }
            await processOutbox();
        }));
    }

    function mount() {
        injectStyles();
        const container = mainDoc.getElementById('extensions_settings2') || mainDoc.getElementById('extensions_settings');
        if (container && !mainDoc.getElementById('stv_drawer_wrap')) {
            const wrap = mainDoc.createElement('div');
            wrap.id = 'stv_drawer_wrap';
            wrap.innerHTML = buildHtml();
            container.appendChild(wrap);
            bindPanelButtons(wrap);
        }
    }

    function init() {
        mount();
        const timer = setInterval(() => {
            mount();
            if (mainDoc.getElementById('stv_drawer_wrap')) {
                clearInterval(timer);
            }
        }, 800);

        if (localStorage.getItem('stv_bridge_auto_connect') === '1') {
            setTimeout(() => {
                if (!state.connected && !state.busy) {
                    runExclusive(async () => { try { await connect(); } catch (_) {} });
                }
            }, 1800);
        }

        mainDoc.addEventListener('visibilitychange', () => {
            if (mainDoc.visibilityState === 'visible' && state.connected && !state.busy) {
                pollOnce();
            }
        });

        let tagDebounce = null;
        mainDoc.addEventListener('themeManager:tagsChanged', () => {
            if (!state.connected || state.busy) return;
            if (tagDebounce) clearTimeout(tagDebounce);
            tagDebounce = setTimeout(() => {
                tagDebounce = null;
                if (state.connected && !state.busy) {
                    syncThemeTagsBidirectional(true);
                }
            }, 1200);
        });
    }

    if (mainDoc.readyState === 'loading') {
        mainDoc.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
