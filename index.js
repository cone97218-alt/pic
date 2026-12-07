/**
 * 酒馆匣互联（酒馆匣 <-> TauriTavern）
 * 同时支持「酒馆助手热更新脚本」与「TT 原生扩展」双模式运行。
 * 通过 TT 自带本机 MCP 客户端直连 127.0.0.1:8796-8800，不上云、无需账号。
 */
(function () {
    'use strict';

    const BRIDGE_VERSION = 'v1.17.33';
    const DISPLAY_NAME = '酒馆匣互联';
    const CANDIDATE_PORTS = [8796, 8797, 8798, 8799, 8800];
    // Stay safely within Tauri Android IPC argument size limit (~100-128 KB)
    const CHUNK_BYTES = 60 * 1024;
    const FAST_LIMIT_BYTES = 60 * 1024;
    const BATCH_MAX_ITEMS = 5;
    const BATCH_MAX_BYTES = 84 * 1024;
    const PULL_ORDER = ['theme', 'character', 'worldbook', 'preset', 'background', 'helper'];
    const TOOL_NAMES = [
        'stvault_ping', 'stvault_sync_inventory',
        'stvault_outbox_list', 'stvault_outbox_fetch', 'stvault_outbox_ack',
        'stvault_pull_poll', 'stvault_pull_done',
        'stvault_push_begin', 'stvault_push_chunk', 'stvault_push_end',
        'stvault_push_fast', 'stvault_push_batch', 'stvault_sync_theme_tags'
    ];

    function getMainWin() {
        try { if (window.parent && window.parent !== window && window.parent.document) return window.parent; } catch (_) {}
        try { if (window.top && window.top !== window && window.top.document) return window.top; } catch (_) {}
        return window;
    }

    const mainWin = getMainWin();
    const mainDoc = mainWin.document;

    // Prevent double mounting for the same version; cleanly dispose older instance on hot-reload
    if (mainWin.__STVAULT_BRIDGE_VERSION__ === BRIDGE_VERSION && mainDoc.getElementById('stv_drawer_wrap')) {
        return;
    }
    if (typeof mainWin.__STVAULT_BRIDGE_DISPOSE__ === 'function') {
        try { mainWin.__STVAULT_BRIDGE_DISPOSE__(); } catch (_) {}
    }
    mainWin.__STVAULT_BRIDGE_LOADED__ = true;
    mainWin.__STVAULT_BRIDGE_VERSION__ = BRIDGE_VERSION;

    const enc = new TextEncoder();
    const state = {
        registrationId: null,
        port: 0,
        connected: false,
        busy: false,
        callMode: null,
        pollTimer: null,
        mountTimer: null,
        tagDebounce: null,
        pollFailCount: 0,
        pushedCache: {} // kind -> { ts: number, done: Set<string> }
    };

    // ==================== UTILITIES & LOGGING ====================

    function debugErr(scope, err) {
        try {
            if (mainWin.console && typeof mainWin.console.debug === 'function') {
                mainWin.console.debug('[酒馆匣互联:' + scope + ']', err);
            }
        } catch (_) {}
    }

    function errMsg(err) {
        return (err && err.message) ? err.message : String(err);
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

    function stripExt(n) {
        return String(n || '').replace(/\.(json|png|css|txt|js)$/i, '');
    }

    function sanitizeFileStem(raw, fallback) {
        const cleaned = String(raw || '').trim().replace(/[\\/:*?"<>|]/g, '_').replace(/\s+/g, ' ').trim();
        return cleaned || fallback || 'item';
    }

    function normalizeHelperFolderTag(raw) {
        return String(raw || '').trim().replace(/[\\/／>]+/g, '-').replace(/\s+/g, ' ').trim();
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

    function makeUuid(prefix) {
        const ctx = contextApi();
        if (typeof ctx.uuidv4 === 'function') return ctx.uuidv4();
        if (mainWin.crypto && typeof mainWin.crypto.randomUUID === 'function') return mainWin.crypto.randomUUID();
        return (prefix || 'id') + '-' + Date.now() + '-' + Math.random().toString(16).slice(2);
    }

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

    async function runPool(list, concurrency, worker) {
        let idx = 0;
        const n = Math.min(concurrency, list.length);
        const runners = [];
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

    // ==================== HOST & ST API HELPERS ====================

    function host() {
        const v = mainWin.__TAURITAVERN__;
        if (!v || !v.api || !v.api.mcp) throw new Error('需要 TauriTavern 2.3.0 及以上版本');
        return v;
    }

    async function hostReady() {
        const p = (mainWin.__TAURITAVERN__ && mainWin.__TAURITAVERN__.ready) || mainWin.__TAURITAVERN_MAIN_READY__;
        if (p && typeof p.then === 'function') {
            try { await p; } catch (e) { debugErr('hostReady', e); }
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

    function getHeaders() {
        const ctx = contextApi();
        return typeof ctx.getRequestHeaders === 'function' ? Object.assign({}, ctx.getRequestHeaders()) : {};
    }

    function saveStSettings() {
        const ctx = contextApi();
        if (typeof ctx.saveSettingsDebounced === 'function') ctx.saveSettingsDebounced();
    }

    function mainFetch(url, opts) {
        return mainWin.fetch(url, opts);
    }

    function stPostJson(url, bodyObj) {
        const headers = getHeaders();
        headers['Content-Type'] = 'application/json';
        return mainFetch(url, { method: 'POST', headers, body: JSON.stringify(bodyObj || {}) });
    }

    function stPostForm(url, formData) {
        const headers = getHeaders();
        delete headers['Content-Type'];
        delete headers['content-type'];
        return mainFetch(url, { method: 'POST', headers, body: formData });
    }

    async function fetchStSettings() {
        let data = {};
        try {
            const resp = await stPostJson('/api/settings/get', {});
            if (resp.ok) data = await resp.json();
        } catch (e) { debugErr('fetchStSettings', e); }
        const api = asObject(data) || {};
        const nested = asObject(api.settings) || {};
        const ctx = contextApi();
        const src = Object.assign({}, ctx, api, nested);
        src.themes = betterArray(src.themes, ctx.themes);
        src.world_names = betterArray(src.world_names, ctx.world_names);
        src.openai_settings = betterArray(src.openai_settings, ctx.openai_settings);
        src.openai_setting_names = betterArray(src.openai_setting_names, ctx.openai_setting_names);
        return src;
    }

    async function fetchStCharacters() {
        try {
            const resp = await stPostJson('/api/characters/all', {});
            if (resp.ok) {
                const data = await resp.json();
                if (Array.isArray(data) && data.length > 0) return data;
            }
        } catch (e) { debugErr('fetchStCharacters', e); }
        const ctx = contextApi();
        return Array.isArray(ctx.characters) ? ctx.characters : [];
    }

    async function fetchStBackgrounds() {
        try {
            const r = await stPostJson('/api/backgrounds/all', {});
            if (!r.ok) return [];
            const data = await r.json();
            const raw = Array.isArray(data) ? data : asArray(data && data.images);
            return raw.map(x => (typeof x === 'string' ? x : (x && x.filename) || '')).filter(Boolean);
        } catch (e) {
            debugErr('fetchStBackgrounds', e);
            return [];
        }
    }

    function extractPresets(src) {
        const presetsArr = asArray(src.openai_settings);
        const rawNames = src.openai_setting_names;
        const list = [];
        if (Array.isArray(rawNames)) {
            presetsArr.forEach((raw, idx) => {
                const obj = asObject(raw);
                if (obj) {
                    const name = String(rawNames[idx] || obj.name || ('preset_' + (idx + 1))).trim();
                    if (name) list.push({ name, obj });
                }
            });
        } else if (rawNames && typeof rawNames === 'object') {
            for (const [pName, pIdx] of Object.entries(rawNames)) {
                const obj = asObject(presetsArr[pIdx]);
                if (obj && pName) list.push({ name: String(pName).trim(), obj });
            }
        }
        return list;
    }

    function normalizeHelperScript(obj, fallbackName) {
        const name = String(obj.name || obj.scriptName || fallbackName || '未命名脚本').trim();
        return {
            type: 'script',
            enabled: typeof obj.enabled === 'boolean' ? obj.enabled : (typeof obj.disabled === 'boolean' ? !obj.disabled : true),
            name,
            id: String(obj.id || makeUuid('th')),
            content: String(obj.content != null ? obj.content : (obj.code != null ? obj.code : (obj.script != null ? obj.script : ''))),
            info: String(obj.info != null ? obj.info : (obj.description != null ? obj.description : '')),
            button: (obj.button && typeof obj.button === 'object') ? obj.button : { enabled: true, buttons: [] },
            data: (obj.data && typeof obj.data === 'object' && !Array.isArray(obj.data)) ? obj.data : {},
            export_with: (obj.export_with && typeof obj.export_with === 'object') ? obj.export_with : { data: true, button: true }
        };
    }

    function fetchStHelperScripts() {
        let trees = [];
        try {
            const th = mainWin.TavernHelper;
            if (th && typeof th.getScriptTrees === 'function') {
                trees = asArray(th.getScriptTrees({ type: 'global' }));
            }
        } catch (e) { debugErr('getScriptTrees', e); }
        if (!trees.length) {
            try {
                const ctx = contextApi();
                const extSet = ctx.extensionSettings || ctx.extension_settings || {};
                const thSet = extSet['tavern_helper'] || extSet['JS-Slash-Runner'] || extSet['TavernHelper'] || null;
                if (thSet && typeof thSet === 'object') {
                    trees = betterArray(thSet.script_trees, betterArray(thSet.scriptTrees, thSet.scripts));
                }
            } catch (e) { debugErr('helperExtSettings', e); }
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
                    const fallback = 'helper_' + seq;
                    const payload = normalizeHelperScript(node, fallback);
                    const folder = topFolder || '';
                    let stem = sanitizeFileStem(payload.name, fallback);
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
                    const id = String(node.id || '').trim();
                    out.push({
                        key: id ? ('id:' + id) : ('idx:' + seq + ':' + payload.name),
                        id,
                        name: payload.name,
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

    // ==================== MCP TRANSPORT LAYER ====================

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
            log('调用 ' + name + ' 异常（' + errMsg(err) + '），重试一次...');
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
            for (const s of asArray(listed && listed.servers)) {
                if (s && s.displayName === DISPLAY_NAME) {
                    try { await api.servers.remove(s.id); } catch (_) {}
                }
            }
        } catch (e) { debugErr('forgetOldServers', e); }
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
                const tools = asArray(disc && disc.tools);
                if (!tools.some(t => t && t.nativeName === 'stvault_ping')) throw new Error('not_stvault');

                state.registrationId = created.id;
                state.port = port;
                state.callMode = null;

                for (const tn of TOOL_NAMES) {
                    try { await api.tools.setPermission({ registrationId: created.id, nativeName: tn, permission: 'allow' }); } catch (_) {}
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
                if (!silent) log('端口 ' + port + ' 未连上：' + errMsg(err));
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

    async function ensureConnected() {
        if (state.connected) return true;
        await connect(false);
        return true;
    }

    async function pushBytesToVault(kind, fileName, bytes, tags, opts) {
        const tagArr = Array.isArray(tags) && tags.length > 0 ? tags : undefined;
        const single = Boolean(opts && opts.single);
        if (bytes.length <= FAST_LIMIT_BYTES) {
            try {
                return await callToolWithRetry('stvault_push_fast', { kind, fileName, data: bytesToBase64(bytes), tags: tagArr, single });
            } catch (e) {
                if (errMsg(e).includes('导入解析失败')) throw e;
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
        } catch (e) {
            debugErr('flushBatch', e);
            let ok = 0;
            for (const it of batch) {
                try {
                    await pushBytesToVault(it.kind, it.fileName, base64ToBytes(it.data), it.tags);
                    ok++;
                } catch (e2) { debugErr('flushBatchFallback:' + it.fileName, e2); }
            }
            return ok;
        }
    }

    async function pushItemsBatched(kind, items, label) {
        const doneSet = getCheckpointSet(kind);
        const pending = items.filter((it) => !doneSet.has(it.fileName));
        const skipped = items.length - pending.length;
        if (skipped > 0) log('断点续传：跳过已推 ' + skipped + ' 个，继续推送剩余 ' + pending.length + ' 个' + label);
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
                    log(label + '推送失败（' + fileName + '）：' + errMsg(e));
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
        if (!hadError && doneSet.size >= items.length) clearCheckpoint(kind);
        return sent;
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

    // ==================== COMPANION TAG & BACKGROUND SYNC ====================

    function extractCompanionTagPayload() {
        const tagPaths = [];
        const themeTags = {};
        const backgroundBindings = {};
        const mergeBindings = (map) => {
            if (!map || typeof map !== 'object') return;
            for (const [k, v] of Object.entries(map)) {
                if (k && typeof v === 'string' && v.trim() && !backgroundBindings[k]) {
                    backgroundBindings[k] = v.trim();
                }
            }
        };
        try {
            const tm = mainWin.themeManager;
            if (tm && typeof tm.getTags === 'function') {
                const tags = asArray(tm.getTags());
                const byId = new Map();
                for (const t of tags) if (t && t.id && t.name) byId.set(t.id, t);
                const resolveFullPath = (tag) => {
                    const segs = [];
                    const visited = new Set();
                    let cur = tag;
                    while (cur && !visited.has(cur.id)) {
                        visited.add(cur.id);
                        segs.unshift(String(cur.name).trim());
                        cur = cur.parentId ? byId.get(cur.parentId) : null;
                    }
                    return segs.filter(Boolean).slice(0, 3).join('/');
                };
                for (const t of tags) {
                    if (!t || !t.name) continue;
                    const path = resolveFullPath(t);
                    if (!path) continue;
                    if (!tagPaths.includes(path)) tagPaths.push(path);
                    for (const tn of asArray(t.themes)) {
                        const cleanName = String(tn || '').trim();
                        if (!cleanName) continue;
                        if (!themeTags[cleanName]) themeTags[cleanName] = [];
                        if (!themeTags[cleanName].includes(path)) themeTags[cleanName].push(path);
                    }
                }
            }
            const ctx = contextApi();
            const extSet = ctx.extensionSettings || ctx.extension_settings || {};
            for (const key of ['theme_companion_v3', 'st-theme-companion', 'theme-companion', 'themeManager']) {
                mergeBindings(extSet[key] && extSet[key].backgroundBindings);
            }
            if (tm && typeof tm.getBackgroundBindings === 'function') mergeBindings(tm.getBackgroundBindings());
            try {
                const rawLs = mainWin.localStorage && mainWin.localStorage.getItem('themeManager_backgroundBindings');
                if (rawLs) mergeBindings(JSON.parse(rawLs));
            } catch (_) {}
        } catch (e) { debugErr('extractCompanionTagPayload', e); }
        return { tagPaths, themeTags, backgroundBindings };
    }

    async function fetchStBackgroundFolders() {
        try {
            const r = await stPostJson('/api/backgrounds/folders', {});
            if (!r.ok) return { folders: [], bgFoldersByFile: {}, imageFolderMap: {} };
            const data = await r.json();
            const folders = asArray(data && data.folders);
            const idToName = new Map();
            for (const f of folders) if (f && f.id && f.name) idToName.set(String(f.id), String(f.name).trim());
            const rawMap = asObject(data && data.imageFolderMap) || {};
            const bgFoldersByFile = {};
            for (const [file, fIds] of Object.entries(rawMap)) {
                const names = asArray(fIds).map(id => idToName.get(String(id))).filter(Boolean);
                if (file && names.length > 0) bgFoldersByFile[file] = names;
            }
            return { folders, bgFoldersByFile, imageFolderMap: rawMap };
        } catch (e) {
            debugErr('fetchStBackgroundFolders', e);
            return { folders: [], bgFoldersByFile: {}, imageFolderMap: {} };
        }
    }

    async function applyBackgroundFoldersInSt(vaultBgFoldersObj) {
        if (!vaultBgFoldersObj || typeof vaultBgFoldersObj !== 'object') return 0;
        const entries = Object.entries(vaultBgFoldersObj);
        if (!entries.length) return 0;
        try {
            const existingBgs = new Set((await fetchStBackgrounds()).map(String));
            const stateFolders = await fetchStBackgroundFolders();
            const nameToId = new Map();
            for (const f of stateFolders.folders) {
                if (f && f.id && f.name) nameToId.set(String(f.name).trim(), String(f.id));
            }
            const curMap = stateFolders.imageFolderMap || {};
            const assignByFolderId = new Map();

            for (const [bgFile, rawTags] of entries) {
                if (!bgFile || !existingBgs.has(bgFile)) continue;
                const topTags = Array.from(new Set(asArray(rawTags).map(t => String(t || '').split('/')[0].trim()).filter(Boolean)));
                if (!topTags.length) continue;
                const alreadyIds = new Set(asArray(curMap[bgFile]).map(String));
                for (const tagName of topTags) {
                    let fid = nameToId.get(tagName);
                    if (!fid) {
                        const cr = await stPostJson('/api/image-metadata/folders/create', { name: tagName });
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
                if (!paths.length) continue;
                const ar = await stPostJson('/api/image-metadata/folders/assign', { id: fid, paths });
                if (ar.ok) assignedCount += paths.length;
            }
            return assignedCount;
        } catch (e) {
            debugErr('applyBackgroundFoldersInSt', e);
            return 0;
        }
    }

    async function refreshNativeBackgrounds() {
        try {
            const bgMod = await import(new URL('/scripts/backgrounds.js', mainWin.location.href).href);
            if (bgMod && typeof bgMod.getBackgrounds === 'function') await bgMod.getBackgrounds();
        } catch (e) { debugErr('refreshNativeBackgrounds', e); }
    }

    async function applyBackgroundRenamesInSt(pendingRenames) {
        const list = asArray(pendingRenames);
        if (!list.length) return [];
        const acked = [];
        try {
            const existingBgs = new Set((await fetchStBackgrounds()).map(String));
            let renamedCount = 0;
            for (const item of list) {
                const oldFile = String(item && item.oldFile || '').trim();
                const newFile = String(item && item.newFile || '').trim();
                if (!oldFile || !newFile || oldFile === newFile) continue;
                if (!existingBgs.has(oldFile)) {
                    acked.push({ oldFile, newFile, ok: existingBgs.has(newFile) });
                    continue;
                }
                if (existingBgs.has(newFile)) {
                    acked.push({ oldFile, newFile, ok: false });
                    continue;
                }
                try {
                    const r = await stPostJson('/api/backgrounds/rename', { old_bg: oldFile, new_bg: newFile });
                    if (r.ok) {
                        existingBgs.delete(oldFile);
                        existingBgs.add(newFile);
                        renamedCount++;
                        acked.push({ oldFile, newFile, ok: true });
                    }
                } catch (e) { debugErr('renameBg:' + oldFile, e); }
            }
            if (renamedCount > 0) {
                try {
                    const renamedMap = new Map(acked.filter(x => x.ok).map(x => [x.oldFile, x.newFile]));
                    mainDoc.querySelectorAll('.bg_example[bgfile]').forEach((el) => {
                        const next = renamedMap.get(el.getAttribute('bgfile'));
                        if (!next) return;
                        el.setAttribute('bgfile', next);
                        el.setAttribute('title', next);
                        const titleEl = el.querySelector('.BGSampleTitle');
                        if (titleEl) titleEl.textContent = next.replace(/\.[^.]+$/, '');
                    });
                } catch (_) {}
                await refreshNativeBackgrounds();
            }
        } catch (e) { debugErr('applyBackgroundRenamesInSt', e); }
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

            const pendingRenames = asArray(res.pendingBgRenames);
            let renamedInSt = 0;
            if (pendingRenames.length > 0) {
                const acked = await applyBackgroundRenamesInSt(pendingRenames);
                renamedInSt = acked.filter(x => x.ok).length;
                if (acked.length > 0) {
                    try { await callToolWithRetry('stvault_sync_theme_tags', { ackedBgRenames: acked }); } catch (e) { debugErr('ackBgRenames', e); }
                }
                if (renamedInSt > 0) {
                    try { await syncInventory(); } catch (_) {}
                }
            }

            const rawVaultBgBindings = asObject(res.backgroundBindings) || {};
            const currentStBgBindings = asObject(payload.backgroundBindings) || {};
            const fillOnlyBgBindings = {};
            for (const [tName, bgFile] of Object.entries(rawVaultBgBindings)) {
                if (tName && bgFile && !currentStBgBindings[tName]) fillOnlyBgBindings[tName] = bgFile;
            }

            const assignedFoldersInSt = await applyBackgroundFoldersInSt(asObject(res.vaultBackgroundFolders) || {});
            try {
                mainDoc.dispatchEvent(new CustomEvent('stvault:tagsSynced', {
                    detail: {
                        tagPaths: asArray(res.vaultTagPaths),
                        themeTags: asObject(res.vaultThemeTags) || {},
                        backgroundBindings: fillOnlyBgBindings
                    }
                }));
            } catch (_) {}

            if (!silent) {
                const renameStr = renamedInSt > 0 ? ('，背景改名 ' + renamedInSt) : '';
                log('联动同步完成：美化标签 ' + (res.updatedThemesInApp || 0) + '（新分类 ' + (res.addedCategoryPaths || 0) + '），背景绑定 ' + (res.updatedBgBindings || 0) + '，背景文件夹 ' + ((res.updatedBgFolders || 0) + assignedFoldersInSt) + renameStr);
            }
        } catch (e) {
            if (!silent) log('标签同步失败：' + errMsg(e));
            else debugErr('syncThemeTagsBidirectional', e);
        }
    }

    // ==================== RESOURCE ADAPTER REGISTRY ====================

    function buildThemePushPayload(themeObj, companionMap, fallbackName) {
        const tName = String(themeObj.name || themeObj.theme_name || fallbackName || 'theme');
        const cTags = companionMap[tName] || [];
        const xiaTags = (themeObj._xia && Array.isArray(themeObj._xia.tags)) ? themeObj._xia.tags : [];
        const mergedTags = Array.from(new Set([...cTags, ...xiaTags])).filter(Boolean);
        const copy = Object.assign({}, themeObj);
        if (mergedTags.length > 0) copy._xia = Object.assign({}, copy._xia || {}, { tags: mergedTags });
        return { name: tName, fileName: tName + '.json', bytes: enc.encode(JSON.stringify(copy, null, 2)), tags: mergedTags };
    }

    const ADAPTERS = {
        theme: {
            label: '美化',
            listPicker: async (src) => asArray(src.themes)
                .map(t => { const o = asObject(t); return o && (o.name || o.theme_name); })
                .filter(Boolean)
                .map(n => ({ value: String(n), label: String(n) })),
            pullAll: async (src, stats) => {
                await syncThemeTagsBidirectional(true);
                const companionMap = extractCompanionTagPayload().themeTags;
                const themes = asArray(src.themes).map(asObject).filter(Boolean);
                log('读取到美化 ' + themes.length + ' 个，极速批量推送中...');
                const prepared = themes.map((t, i) => buildThemePushPayload(t, companionMap, 'theme_' + (i + 1)));
                stats.sent += await pushItemsBatched('theme', prepared, '美化');
            },
            afterOnlyPull: async () => {
                const bgBindings = extractCompanionTagPayload().backgroundBindings || {};
                const boundFiles = Array.from(new Set(Object.values(bgBindings).filter(Boolean)));
                if (boundFiles.length > 0) {
                    log('同步推送已绑定背景图 ' + boundFiles.length + ' 张...');
                    await runPool(boundFiles, 3, async (bgName) => {
                        try {
                            const r = await mainFetch('/backgrounds/' + encodeURIComponent(bgName));
                            if (r.ok) await pushBytesToVault('background', bgName, new Uint8Array(await r.arrayBuffer()));
                        } catch (e) { debugErr('pushBoundBg:' + bgName, e); }
                    });
                }
            },
            exportSingle: async (targetName) => {
                const src = await fetchStSettings();
                const themes = asArray(src.themes).map(asObject).filter(Boolean);
                const nameToFind = targetName || (mainDoc.querySelector('#themes')?.value || '');
                const hit = themes.find(t => String(t.name || t.theme_name || '') === nameToFind) || themes[0];
                if (!hit) throw new Error('未找到目标美化');
                const companion = extractCompanionTagPayload();
                const payload = buildThemePushPayload(hit, companion.themeTags, 'theme');
                const boundBg = (companion.backgroundBindings && companion.backgroundBindings[payload.name])
                    || (hit._xia && typeof hit._xia.bg === 'string' ? hit._xia.bg.trim() : '');
                return {
                    ...payload,
                    extra: boundBg ? '（含绑定背景）' : '',
                    afterSinglePush: async () => {
                        if (boundBg) {
                            try {
                                const br = await mainFetch('/backgrounds/' + encodeURIComponent(boundBg));
                                if (br.ok) await pushBytesToVault('background', boundBg, new Uint8Array(await br.arrayBuffer()), undefined, { single: true });
                            } catch (e) { debugErr('pushSingleBoundBg', e); }
                        }
                        await syncThemeTagsBidirectional(true);
                    }
                };
            },
            install: async (item, bytes) => {
                const themeObj = JSON.parse(new TextDecoder('utf-8').decode(bytes));
                themeObj.name = themeObj.name || stripExt(item.name || item.fileName);
                const r = await stPostJson('/api/themes/save', themeObj);
                if (!r.ok) throw new Error('保存美化失败');
                try {
                    const themeSel = mainDoc.getElementById('themes');
                    if (themeSel && themeObj.name && !Array.from(themeSel.options || []).some(o => o.value === themeObj.name || o.textContent === themeObj.name)) {
                        const opt = mainDoc.createElement('option');
                        opt.value = themeObj.name;
                        opt.textContent = themeObj.name;
                        themeSel.appendChild(opt);
                    }
                } catch (_) {}
                try {
                    mainDoc.dispatchEvent(new CustomEvent('stvault:themePushed', {
                        detail: {
                            theme: themeObj,
                            tags: Array.isArray(item.tags) ? item.tags : [],
                            category: typeof item.category === 'string' ? item.category : (typeof item.folder === 'string' ? item.folder : ''),
                            autoApply: Boolean(item.autoApply)
                        }
                    }));
                } catch (_) {}
            }
        },

        character: {
            label: '角色卡',
            listPicker: async () => (await fetchStCharacters())
                .filter(c => c && c.avatar)
                .map(c => { const n = String(c.name || c.avatar); return { value: n, label: n }; }),
            pullAll: async (_src, stats) => {
                const chars = (await fetchStCharacters()).filter(c => c && c.avatar);
                log('读取到角色卡 ' + chars.length + ' 张，3 路并发推送中...');
                let done = 0;
                await runPool(chars, 3, async (c) => {
                    try {
                        const r = await stPostJson('/api/characters/export', { format: 'png', avatar_url: c.avatar });
                        if (!r.ok) { stats.failed++; return; }
                        await pushBytesToVault('character', c.avatar, new Uint8Array(await r.arrayBuffer()));
                        stats.sent++;
                    } catch (e) {
                        stats.failed++;
                        log('角色卡推送失败（' + (c.name || c.avatar) + '）：' + errMsg(e));
                    } finally {
                        setStatus('并发推送角色卡 ' + (++done) + '/' + chars.length, 'stv-ok');
                    }
                });
            },
            exportSingle: async (targetName) => {
                const chars = (await fetchStCharacters()).filter(c => c && c.avatar);
                const ctx = contextApi();
                const curChar = (ctx.characters && ctx.characterId != null) ? ctx.characters[ctx.characterId] : null;
                const hit = targetName
                    ? chars.find(c => c.name === targetName || c.avatar === targetName)
                    : (curChar && curChar.avatar ? curChar : chars[0]);
                if (!hit || !hit.avatar) throw new Error('当前未打开角色卡或未找到目标角色卡');
                const r = await stPostJson('/api/characters/export', { format: 'png', avatar_url: hit.avatar });
                if (!r.ok) throw new Error('导出角色卡失败');
                return { name: hit.name || hit.avatar, fileName: hit.avatar, bytes: new Uint8Array(await r.arrayBuffer()) };
            },
            install: async (item, bytes) => {
                const isJson = /\.json$/i.test(item.fileName);
                const form = new FormData();
                form.append('avatar', new Blob([bytes], { type: isJson ? 'application/json' : 'image/png' }), item.fileName);
                form.append('file_type', isJson ? 'json' : 'png');
                const r = await stPostForm('/api/characters/import', form);
                if (!r.ok) throw new Error('导入角色卡失败');
            },
            refreshUi: async () => {
                const ctx = contextApi();
                if (typeof ctx.getCharacters === 'function') await ctx.getCharacters();
            }
        },

        worldbook: {
            label: '世界书',
            listPicker: async (src) => asArray(src.world_names)
                .map(w => String(w || '').trim())
                .filter(Boolean)
                .map(n => ({ value: n, label: n })),
            pullAll: async (src, stats) => {
                const names = asArray(src.world_names).map(w => String(w || '').trim()).filter(Boolean);
                log('读取到世界书 ' + names.length + ' 本，并发拉取并批量推送中...');
                const prepared = [];
                await runPool(names, 4, async (name) => {
                    try {
                        const r = await stPostJson('/api/worldinfo/get', { name });
                        if (!r.ok) { stats.failed++; log('世界书读取失败（' + name + '）：HTTP ' + r.status); return; }
                        const wb = await r.json();
                        if (!wb || typeof wb !== 'object') { stats.failed++; log('世界书内容为空（' + name + '）'); return; }
                        wb.name = wb.name || name;
                        prepared.push({ fileName: name + '.json', bytes: enc.encode(JSON.stringify(wb, null, 2)) });
                    } catch (e) {
                        stats.failed++;
                        log('世界书读取异常（' + name + '）：' + errMsg(e));
                    }
                });
                stats.sent += await pushItemsBatched('worldbook', prepared, '世界书');
            },
            exportSingle: async (targetName) => {
                const src = await fetchStSettings();
                const names = asArray(src.world_names).map(w => String(w || '').trim()).filter(Boolean);
                const name = targetName || names[0];
                if (!name) throw new Error('未找到目标世界书');
                const r = await stPostJson('/api/worldinfo/get', { name });
                if (!r.ok) throw new Error('读取世界书失败（HTTP ' + r.status + '）');
                const wb = await r.json();
                if (!wb || typeof wb !== 'object') throw new Error('世界书内容为空');
                wb.name = wb.name || name;
                return { name, fileName: name + '.json', bytes: enc.encode(JSON.stringify(wb, null, 2)) };
            },
            install: async (item, bytes) => {
                const fn = /\.json$/i.test(item.fileName) ? item.fileName : (item.fileName + '.json');
                const form = new FormData();
                form.append('avatar', new Blob([bytes], { type: 'application/json' }), fn);
                const r = await stPostForm('/api/worldinfo/import', form);
                if (!r.ok) throw new Error('导入世界书失败');
            },
            refreshUi: async (touchedWorldbooks) => {
                const ctx = contextApi();
                if (typeof ctx.updateWorldInfoList === 'function') await ctx.updateWorldInfoList();
                const selEl = mainDoc.getElementById('world_editor_select');
                const curName = selEl && selEl.selectedOptions && selEl.selectedOptions[0]
                    ? String(selEl.selectedOptions[0].textContent || '').trim()
                    : '';
                if (curName && touchedWorldbooks.has(curName) && typeof ctx.reloadWorldInfoEditor === 'function') {
                    await ctx.reloadWorldInfoEditor(curName, true);
                }
            }
        },

        preset: {
            label: '预设',
            listPicker: async (src) => extractPresets(src).map(p => ({ value: p.name, label: p.name })),
            pullAll: async (src, stats) => {
                const list = extractPresets(src);
                log('读取到预设 ' + list.length + ' 个，极速批量推送中...');
                const prepared = list.map(p => ({ fileName: p.name + '.json', bytes: enc.encode(JSON.stringify(p.obj, null, 2)) }));
                stats.sent += await pushItemsBatched('preset', prepared, '预设');
            },
            exportSingle: async (targetName) => {
                const src = await fetchStSettings();
                const list = extractPresets(src);
                const curPreset = targetName || (mainDoc.querySelector('#settings_preset_openai')?.selectedOptions?.[0]?.textContent?.trim() || '');
                const hit = list.find(p => p.name === curPreset) || list[0];
                if (!hit) throw new Error('未找到目标预设');
                return { name: hit.name, fileName: hit.name + '.json', bytes: enc.encode(JSON.stringify(hit.obj, null, 2)) };
            },
            install: async (item, bytes) => {
                const preset = JSON.parse(new TextDecoder('utf-8').decode(bytes));
                const presetName = stripExt(item.name || item.fileName);
                const ctx = contextApi();
                const pm = typeof ctx.getPresetManager === 'function' ? ctx.getPresetManager('openai') : null;
                if (pm && typeof pm.savePreset === 'function') {
                    await pm.savePreset(presetName, preset);
                    return;
                }
                const r = await stPostJson('/api/presets/save', { name: presetName, apiId: 'openai', preset });
                if (!r.ok) throw new Error('保存预设失败');
            }
        },

        background: {
            label: '背景',
            listPicker: async () => (await fetchStBackgrounds()).map(n => ({ value: String(n), label: String(n) })),
            pullAll: async (_src, stats) => {
                const bgs = await fetchStBackgrounds();
                log('读取到背景图 ' + bgs.length + ' 张，并发推送中...');
                let done = 0;
                await runPool(bgs, 3, async (bgName) => {
                    try {
                        const r = await mainFetch('/backgrounds/' + encodeURIComponent(bgName));
                        if (!r.ok) { stats.failed++; return; }
                        await pushBytesToVault('background', bgName, new Uint8Array(await r.arrayBuffer()));
                        stats.sent++;
                    } catch (e) {
                        stats.failed++;
                        debugErr('pushBg:' + bgName, e);
                    } finally {
                        setStatus('推送背景图 ' + (++done) + '/' + bgs.length, 'stv-ok');
                    }
                });
            },
            exportSingle: async (targetName) => {
                const bgs = await fetchStBackgrounds();
                const bgName = targetName || bgs[0];
                if (!bgName) throw new Error('未找到目标背景图');
                const r = await mainFetch('/backgrounds/' + encodeURIComponent(bgName));
                if (!r.ok) throw new Error('读取背景图失败');
                return {
                    name: bgName,
                    fileName: bgName,
                    bytes: new Uint8Array(await r.arrayBuffer()),
                    afterSinglePush: () => syncThemeTagsBidirectional(true)
                };
            },
            install: async (item, bytes) => {
                const fn = item.fileName || (item.name + '.png');
                const mime = /\.jpe?g$/i.test(fn) ? 'image/jpeg' : (/\.webp$/i.test(fn) ? 'image/webp' : 'image/png');
                const form = new FormData();
                form.append('avatar', new Blob([bytes], { type: mime }), fn);
                const r = await stPostForm('/api/backgrounds/upload', form);
                if (!r.ok) throw new Error('上传背景图失败');
                const savedName = (await r.text().catch(() => '')).trim() || fn;
                const topTags = Array.from(new Set(asArray(item.tags).map(t => String(t || '').split('/')[0].trim()).filter(Boolean)));
                if (topTags.length > 0) await applyBackgroundFoldersInSt({ [savedName]: topTags });
            },
            refreshUi: refreshNativeBackgrounds
        },

        helper: {
            label: '助手脚本',
            listPicker: async () => fetchStHelperScripts().map(h => ({
                value: h.key,
                label: h.folder ? ('[' + h.folder + '] ' + h.name) : h.name
            })),
            pullAll: async (_src, stats) => {
                const helpers = fetchStHelperScripts();
                log('读取到酒馆助手脚本 ' + helpers.length + ' 个，极速批量推送中...');
                const prepared = helpers.map(h => ({
                    fileName: h.fileName,
                    bytes: enc.encode(JSON.stringify(h.payload, null, 2)),
                    tags: h.tags
                }));
                stats.sent += await pushItemsBatched('helper', prepared, '助手脚本');
            },
            exportSingle: async (targetName) => {
                const helpers = fetchStHelperScripts();
                if (!helpers.length) throw new Error('未检测到酒馆助手全局脚本（请确认已启用酒馆助手）');
                const hit = targetName
                    ? (helpers.find(h => h.key === targetName || h.id === targetName || h.name === targetName) || null)
                    : helpers[0];
                if (!hit) throw new Error('未找到目标助手脚本');
                return {
                    name: hit.name,
                    fileName: hit.fileName,
                    bytes: enc.encode(JSON.stringify(hit.payload, null, 2)),
                    tags: hit.tags,
                    extra: hit.folder ? ('（一级标签：' + hit.folder + '）') : ''
                };
            },
            install: async (item, bytes) => {
                const th = mainWin.TavernHelper;
                if (!th || (typeof th.updateScriptTreesWith !== 'function' && (typeof th.getScriptTrees !== 'function' || typeof th.replaceScriptTrees !== 'function'))) {
                    throw new Error('酒馆未安装或未启用酒馆助手（JS-Slash-Runner）');
                }
                const rawText = new TextDecoder('utf-8').decode(bytes);
                const fallbackName = stripExt(item.name || item.fileName) || '未命名脚本';
                const normalizeTreeItem = (entry) => {
                    if (!entry || typeof entry !== 'object') return null;
                    if (entry.type === 'folder' && Array.isArray(entry.scripts)) {
                        return {
                            type: 'folder',
                            enabled: typeof entry.enabled === 'boolean' ? entry.enabled : true,
                            name: String(entry.name || fallbackName),
                            id: String(entry.id || makeUuid('th')),
                            icon: typeof entry.icon === 'string' ? entry.icon : 'fa-solid fa-folder',
                            color: typeof entry.color === 'string' ? entry.color : undefined,
                            scripts: entry.scripts.filter(s => s && typeof s === 'object').map(s => normalizeHelperScript(s, fallbackName))
                        };
                    }
                    return normalizeHelperScript(entry, fallbackName);
                };
                let parsed = null;
                try { parsed = JSON.parse(rawText); } catch (_) {}
                let incoming = [];
                if (Array.isArray(parsed)) {
                    incoming = parsed.map(normalizeTreeItem).filter(Boolean);
                } else if (parsed && typeof parsed === 'object') {
                    incoming = (Array.isArray(parsed.scripts) && parsed.type !== 'folder')
                        ? parsed.scripts.map(normalizeTreeItem).filter(Boolean)
                        : [normalizeTreeItem(parsed)].filter(Boolean);
                } else {
                    incoming = [normalizeHelperScript({ name: fallbackName, content: rawText, enabled: true }, fallbackName)];
                }
                if (!incoming.length) throw new Error('无效的酒馆助手脚本数据');

                const targetFolder = asArray(item.tags)
                    .map(t => normalizeHelperFolderTag(String(t || '').split('/')[0]))
                    .find(Boolean) || '';

                const sameScript = (a, b) => a && b && a.type !== 'folder' && (
                    (a.id && b.id && a.id === b.id) || (a.name && b.name && a.name === b.name)
                );

                const mergeTrees = (existing) => {
                    const next = Array.isArray(existing) ? existing.map(t => (t && t.type === 'folder' && Array.isArray(t.scripts)) ? Object.assign({}, t, { scripts: t.scripts.slice() }) : t) : [];
                    for (const inc of incoming) {
                        if (inc.type === 'folder') {
                            const hitIdx = next.findIndex(t => t && ((t.id && t.id === inc.id) || (t.type === 'folder' && t.name && t.name === inc.name)));
                            if (hitIdx >= 0) next[hitIdx] = Object.assign({}, next[hitIdx], inc, { id: next[hitIdx].id || inc.id });
                            else next.push(inc);
                            continue;
                        }
                        if (targetFolder) {
                            // Remove any root-level duplicate so the script cleanly lives in its target folder
                            const rootDupIdx = next.findIndex(t => sameScript(t, inc));
                            const rootPrev = rootDupIdx >= 0 ? next.splice(rootDupIdx, 1)[0] : null;
                            let folder = next.find(t => t && t.type === 'folder' && normalizeHelperFolderTag(t.name) === targetFolder);
                            if (!folder) {
                                folder = {
                                    type: 'folder',
                                    enabled: true,
                                    name: targetFolder,
                                    id: makeUuid('thf'),
                                    icon: 'fa-solid fa-folder',
                                    scripts: []
                                };
                                next.push(folder);
                            }
                            if (!Array.isArray(folder.scripts)) folder.scripts = [];
                            const inFolderIdx = folder.scripts.findIndex(s => sameScript(s, inc));
                            if (inFolderIdx >= 0) {
                                const prev = folder.scripts[inFolderIdx];
                                folder.scripts[inFolderIdx] = Object.assign({}, prev, inc, { id: prev.id || inc.id });
                            } else {
                                folder.scripts.push(rootPrev ? Object.assign({}, rootPrev, inc, { id: rootPrev.id || inc.id }) : inc);
                            }
                            continue;
                        }
                        // No folder tag: update in-place inside an existing folder if already organized there
                        let updatedInFolder = false;
                        for (const node of next) {
                            if (node && node.type === 'folder' && Array.isArray(node.scripts)) {
                                const sIdx = node.scripts.findIndex(s => sameScript(s, inc));
                                if (sIdx >= 0) {
                                    const prev = node.scripts[sIdx];
                                    node.scripts[sIdx] = Object.assign({}, prev, inc, { id: prev.id || inc.id });
                                    updatedInFolder = true;
                                    break;
                                }
                            }
                        }
                        if (updatedInFolder) continue;
                        const hitIdx = next.findIndex(t => sameScript(t, inc));
                        if (hitIdx >= 0) next[hitIdx] = Object.assign({}, next[hitIdx], inc, { id: next[hitIdx].id || inc.id });
                        else next.push(inc);
                    }
                    return next;
                };
                if (typeof th.updateScriptTreesWith === 'function') {
                    await th.updateScriptTreesWith(mergeTrees, { type: 'global' });
                } else {
                    th.replaceScriptTrees(mergeTrees(th.getScriptTrees({ type: 'global' })), { type: 'global' });
                }
            }
        },

        regex: {
            label: '正则',
            install: async (_item, bytes) => {
                const ctx = contextApi();
                const settings = ctx.extensionSettings || ctx.extension_settings;
                if (!settings) throw new Error('无法访问正则设置');
                const parsed = JSON.parse(new TextDecoder('utf-8').decode(bytes));
                const list = Array.isArray(parsed) ? parsed : [parsed];
                const cur = Array.isArray(settings.regex) ? settings.regex.slice() : [];
                for (const raw of list) {
                    if (!raw || typeof raw !== 'object') continue;
                    const s = Object.assign({}, raw);
                    if (!s.id) s.id = makeUuid('rx');
                    const hitIdx = cur.findIndex(x => x && ((x.id && x.id === s.id) || (s.scriptName && x.scriptName === s.scriptName)));
                    if (hitIdx >= 0) cur[hitIdx] = s;
                    else cur.push(s);
                }
                settings.regex = cur;
                saveStSettings();
            },
            refreshUi: async () => {
                try {
                    const rxEng = await import(new URL('/scripts/extensions/regex/engine.js', mainWin.location.href).href);
                    if (rxEng && rxEng.RegexProvider && rxEng.RegexProvider.instance && typeof rxEng.RegexProvider.instance.clear === 'function') {
                        rxEng.RegexProvider.instance.clear();
                    }
                } catch (_) {}
                const ctx = contextApi();
                if (ctx.eventSource && ctx.eventTypes && ctx.eventTypes.CHAT_CHANGED) {
                    const chatId = typeof ctx.getCurrentChatId === 'function' ? ctx.getCurrentChatId() : ctx.chatId;
                    await ctx.eventSource.emit(ctx.eventTypes.CHAT_CHANGED, chatId);
                }
            }
        },

        qr: {
            label: '快速回复',
            install: async (item, bytes) => {
                const qr = JSON.parse(new TextDecoder('utf-8').decode(bytes));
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
                } catch (e) { debugErr('qrLiveSave', e); }
                if (!qrLiveApplied) {
                    const r = await stPostJson('/api/quick-replies/save', qr);
                    if (!r.ok) throw new Error('保存快速回复失败');
                }
            },
            refreshUi: async () => {
                const api = mainWin.quickReplyApi;
                const mgr = api && api.manager;
                if (mgr) {
                    if (typeof mgr.rerender === 'function') mgr.rerender();
                    if (typeof mgr.prepareGlobalSetList === 'function') mgr.prepareGlobalSetList();
                    if (typeof mgr.prepareChatSetList === 'function') mgr.prepareChatSetList();
                    if (typeof mgr.prepareCharacterSetList === 'function') mgr.prepareCharacterSetList();
                }
                if (api && api.settings && typeof api.settings.onSave === 'function') api.settings.onSave();
            }
        }
    };

    // ==================== GENERIC SYNC ENGINES ====================

    async function syncInventory() {
        if (!state.connected) return;
        try {
            const [src, chars, backgrounds] = await Promise.all([
                fetchStSettings(),
                fetchStCharacters(),
                fetchStBackgrounds()
            ]);
            const themes = asArray(src.themes).map(t => { const o = asObject(t); return o && (o.name || o.theme_name); }).filter(Boolean);
            const worldbooks = asArray(src.world_names).map(w => String(w || '').trim()).filter(Boolean);
            const presets = extractPresets(src).map(p => p.name);
            const characters = chars.map(c => c && (c.name || c.avatar)).filter(Boolean);
            const helpers = fetchStHelperScripts().map(h => h.name).filter(Boolean);

            await callTool('stvault_sync_inventory', { themes, characters, worldbooks, presets, backgrounds, helpers });
            setStatus('已连接 · 美化 ' + themes.length + ' · 卡 ' + characters.length + ' · 书 ' + worldbooks.length + ' · 预设 ' + presets.length + ' · 背景 ' + backgrounds.length + ' · 脚本 ' + helpers.length, 'stv-ok');
            log('同步清单完成：美化 ' + themes.length + ' · 角色卡 ' + characters.length + ' · 世界书 ' + worldbooks.length + ' · 预设 ' + presets.length + ' · 背景 ' + backgrounds.length + ' · 助手脚本 ' + helpers.length);
        } catch (e) {
            log('同步清单失败：' + errMsg(e));
        }
    }

    async function handlePull(kind) {
        log('开始极速同步：' + kind);
        setStatus('正在同步 ' + kind + ' 到酒馆匣...', 'stv-ok');
        const stats = { sent: 0, failed: 0 };
        const src = await fetchStSettings();
        const targets = kind === 'all' ? PULL_ORDER : [kind];

        for (const k of targets) {
            const adapter = ADAPTERS[k];
            if (adapter && typeof adapter.pullAll === 'function') {
                await adapter.pullAll(src, stats);
            }
        }
        if (kind !== 'all' && ADAPTERS[kind] && typeof ADAPTERS[kind].afterOnlyPull === 'function') {
            await ADAPTERS[kind].afterOnlyPull();
        }
        if (kind === 'all' || kind === 'theme' || kind === 'background') {
            await syncThemeTagsBidirectional(true);
        }

        const summary = '同步完成：推送 ' + stats.sent + ' 项' + (stats.failed > 0 ? '（失败 ' + stats.failed + '）' : '');
        try { await callTool('stvault_pull_done', { summary }); } catch (_) {}
        setStatus(summary, 'stv-ok');
        log(summary);
    }

    async function pushSingleItem(kind, targetName) {
        await ensureConnected();
        const adapter = ADAPTERS[kind];
        if (!adapter || typeof adapter.exportSingle !== 'function') throw new Error('不支持的类型：' + kind);
        setStatus('正在推送单个' + adapter.label + '...', 'stv-ok');
        const exported = await adapter.exportSingle(targetName);
        const res = await pushBytesToVault(kind, exported.fileName, exported.bytes, exported.tags, { single: true });
        if (typeof exported.afterSinglePush === 'function') await exported.afterSinglePush();
        const msg = describePushResult(adapter.label, exported.name, res, exported.extra);
        setStatus(msg, 'stv-ok');
        log(msg);
    }

    async function processOutbox() {
        const listed = await callTool('stvault_outbox_list', {});
        const items = asArray(listed && listed.items);
        if (!items.length) return;

        let okCount = 0;
        const touchedKinds = new Set();
        const touchedWorldbooks = new Set();
        for (const item of items) {
            try {
                const adapter = ADAPTERS[item.kind];
                if (!adapter || typeof adapter.install !== 'function') throw new Error('未知类型：' + item.kind);
                const bytes = await fetchOutboxBytes(item.id);
                await adapter.install(item, bytes);
                await callTool('stvault_outbox_ack', { id: item.id });
                okCount++;
                touchedKinds.add(item.kind);
                if (item.kind === 'worldbook') {
                    const wbName = stripExt(item.name || item.fileName).trim();
                    if (wbName) touchedWorldbooks.add(wbName);
                }
                log('已装入：' + item.name);
            } catch (e) {
                log('装入失败（' + item.name + '）：' + errMsg(e));
            }
        }
        if (okCount > 0) {
            for (const k of touchedKinds) {
                const adapter = ADAPTERS[k];
                if (adapter && typeof adapter.refreshUi === 'function') {
                    try { await adapter.refreshUi(touchedWorldbooks); } catch (e) { log('刷新' + adapter.label + '列表失败：' + errMsg(e)); }
                }
            }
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
            if (pullRes && pullRes.pullKind) await handlePull(pullRes.pullKind);
        } catch (e) {
            state.pollFailCount++;
            debugErr('pollOnce', e);
            if (state.pollFailCount >= 2) {
                state.connected = false;
                setStatus('连接已断开，请重新点「连接酒馆匣」', 'stv-err');
                if (state.pollTimer) { clearInterval(state.pollTimer); state.pollTimer = null; }
            }
        } finally {
            state.busy = false;
        }
    }

    function isIntervalPollingEnabled() {
        return localStorage.getItem('stv_bridge_poll_mode') === 'interval';
    }

    function startPolling() {
        if (state.pollTimer) { clearInterval(state.pollTimer); state.pollTimer = null; }
        if (isIntervalPollingEnabled()) state.pollTimer = setInterval(pollOnce, 6000);
    }

    // ==================== UI & LIFECYCLE ====================

    function injectStyles() {
        const old = mainDoc.getElementById('stv_bridge_inline_style');
        if (old) old.remove();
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
        const kindOpts = PULL_ORDER.map(k => `<option value="${k}">${ADAPTERS[k].label}</option>`).join('');
        const pullBtns = PULL_ORDER.map(k => `<div class="stv-btn" data-pull="${k}">全部${ADAPTERS[k].label}</div>`).join('');
        return `
<div class="inline-drawer">
  <div class="inline-drawer-toggle inline-drawer-header">
    <b>酒馆匣互联 <span style="font-weight:normal;opacity:.55;font-size:11px;">${BRIDGE_VERSION}</span></b>
    <div class="inline-drawer-icon fa-solid fa-circle-chevron-down down"></div>
  </div>
  <div class="inline-drawer-content">
    <div class="stv-card">
      <div class="stv-sec">
        <div class="stv-sec-head">
          <span class="stv-sec-title">连接状态</span>
          <div class="stv-btn stv-btn-primary" data-action="connect" style="padding:4px 12px;">连接</div>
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
          <div class="stv-btn" data-cur="theme">当前美化</div>
          <div class="stv-btn" data-cur="character">当前角色</div>
          <div class="stv-btn" data-cur="preset">当前预设</div>
        </div>
        <div class="stv-single-row">
          <select class="stv-select" id="stv_sel_kind" style="flex:0 0 84px;">${kindOpts}</select>
          <select class="stv-select" id="stv_sel_item"><option value="">点击加载...</option></select>
          <div class="stv-btn stv-btn-primary" data-action="push-one" style="flex:0 0 auto;padding:6px 11px;">推送</div>
        </div>
      </div>

      <div class="stv-sec">
        <div class="stv-grid2">
          <div class="stv-btn" data-action="receive">接收待装入</div>
          <div class="stv-btn" data-action="sync">同步清单与标签</div>
        </div>
        <details class="stv-details">
          <summary>全量批量推送</summary>
          <div class="stv-grid2" style="margin-top:8px;">${pullBtns}</div>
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
            const msg = errMsg(e);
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
        const adapter = ADAPTERS[selKind.value];
        selItem.innerHTML = '<option value="">加载中...</option>';
        try {
            const needsSettings = selKind.value === 'theme' || selKind.value === 'worldbook' || selKind.value === 'preset';
            const src = needsSettings ? await fetchStSettings() : null;
            const entries = adapter && typeof adapter.listPicker === 'function' ? await adapter.listPicker(src) : [];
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
        } catch (e) {
            debugErr('populateSinglePicker', e);
            selItem.innerHTML = '<option value="">加载失败</option>';
        }
    }

    function bindPanelEvents(root) {
        const selKind = root.querySelector('#stv_sel_kind');
        const selItem = root.querySelector('#stv_sel_item');
        if (selKind) selKind.addEventListener('change', () => populateSinglePicker(root));
        if (selItem) selItem.addEventListener('focus', () => {
            if (selItem.options.length <= 1 && !selItem.value) populateSinglePicker(root);
        });

        const chkAuto = root.querySelector('#stv_chk_autoconnect');
        if (chkAuto) chkAuto.addEventListener('change', () => {
            localStorage.setItem('stv_bridge_auto_connect', chkAuto.checked ? '1' : '0');
            if (chkAuto.checked && !state.connected) runExclusive(() => connect(false));
        });

        const chkPoll = root.querySelector('#stv_chk_pollmode');
        if (chkPoll) chkPoll.addEventListener('change', () => {
            localStorage.setItem('stv_bridge_poll_mode', chkPoll.checked ? 'interval' : 'visibility');
            if (state.connected) startPolling();
            log(chkPoll.checked ? '已切换为 6 秒定时轮询模式' : '已切换为省电模式（仅切回页面时检查）');
        });

        root.addEventListener('click', (ev) => {
            const btn = ev.target && ev.target.closest ? ev.target.closest('[data-action],[data-cur],[data-pull]') : null;
            if (!btn) return;
            const action = btn.getAttribute('data-action');
            const curKind = btn.getAttribute('data-cur');
            const pullKind = btn.getAttribute('data-pull');

            if (curKind) {
                runExclusive(() => pushSingleItem(curKind, ''));
            } else if (pullKind) {
                runExclusive(async () => { await ensureConnected(); await handlePull(pullKind); });
            } else if (action === 'connect') {
                runExclusive(async () => { setStatus('正在连接酒馆匣...', ''); await connect(false); });
            } else if (action === 'push-one') {
                runExclusive(async () => {
                    const k = selKind ? selKind.value : 'theme';
                    const v = selItem ? selItem.value : '';
                    if (!v) { await populateSinglePicker(root); return; }
                    await pushSingleItem(k, v);
                });
            } else if (action === 'receive') {
                runExclusive(async () => { await ensureConnected(); await processOutbox(); });
            } else if (action === 'sync') {
                runExclusive(async () => {
                    await ensureConnected();
                    await syncInventory();
                    await syncThemeTagsBidirectional(false);
                });
            }
        });
    }

    function mount() {
        injectStyles();
        const container = mainDoc.getElementById('extensions_settings2') || mainDoc.getElementById('extensions_settings');
        if (container && !mainDoc.getElementById('stv_drawer_wrap')) {
            const wrap = mainDoc.createElement('div');
            wrap.id = 'stv_drawer_wrap';
            wrap.innerHTML = buildHtml();
            container.appendChild(wrap);
            bindPanelEvents(wrap);
        }
    }

    function onVisibilityChange() {
        if (mainDoc.visibilityState === 'visible' && state.connected && !state.busy) pollOnce();
    }

    function onTagsChanged() {
        if (!state.connected || state.busy) return;
        if (state.tagDebounce) clearTimeout(state.tagDebounce);
        state.tagDebounce = setTimeout(() => {
            state.tagDebounce = null;
            if (state.connected && !state.busy) syncThemeTagsBidirectional(true);
        }, 1200);
    }

    function dispose() {
        if (state.pollTimer) { clearInterval(state.pollTimer); state.pollTimer = null; }
        if (state.mountTimer) { clearInterval(state.mountTimer); state.mountTimer = null; }
        if (state.tagDebounce) { clearTimeout(state.tagDebounce); state.tagDebounce = null; }
        mainDoc.removeEventListener('visibilitychange', onVisibilityChange);
        mainDoc.removeEventListener('themeManager:tagsChanged', onTagsChanged);
        const wrap = mainDoc.getElementById('stv_drawer_wrap');
        if (wrap) wrap.remove();
    }

    mainWin.__STVAULT_BRIDGE_DISPOSE__ = dispose;

    function init() {
        mount();
        let mountTries = 0;
        state.mountTimer = setInterval(() => {
            mount();
            if (mainDoc.getElementById('stv_drawer_wrap') || ++mountTries >= 40) {
                clearInterval(state.mountTimer);
                state.mountTimer = null;
            }
        }, 800);

        if (localStorage.getItem('stv_bridge_auto_connect') === '1') {
            setTimeout(() => {
                if (!state.connected && !state.busy) runExclusive(() => connect(false));
            }, 1800);
        }

        mainDoc.addEventListener('visibilitychange', onVisibilityChange);
        mainDoc.addEventListener('themeManager:tagsChanged', onTagsChanged);
    }

    if (mainDoc.readyState === 'loading') {
        mainDoc.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
