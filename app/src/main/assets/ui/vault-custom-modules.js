/* Conversion Vault — Shared Custom Modules Library (Single Source of Truth)
 * Stores user-imported sandboxed HTML modules persistently via AndroidBridge.getAppState/setAppState + localStorage.
 */
(function (global) {
  'use strict';

  const STORAGE_KEY = 'cv_custom_modules_v1';

  function safeGet(key, fallback) {
    if (global.AndroidBridge && typeof global.AndroidBridge.getAppState === 'function') {
      try {
        const v = global.AndroidBridge.getAppState(key);
        if (v !== '' && v !== null && v !== undefined) return v;
      } catch (_) {}
    }
    try { return global.localStorage.getItem(key) || fallback; } catch (_) { return fallback; }
  }

  function safeSet(key, val) {
    if (global.AndroidBridge && typeof global.AndroidBridge.setAppState === 'function') {
      try { global.AndroidBridge.setAppState(key, String(val)); } catch (_) {}
    }
    try { global.localStorage.setItem(key, String(val)); } catch (_) {}
  }

  function normalizeModule(m) {
    if (!m || typeof m !== 'object') return null;
    const name = String(m.name || m.title || '').trim();
    const isHtml = m.kind === 'html' || !!m.pluginFile;
    const cmd = String(m.commandTemplate || m.command || m.ffmpegArgs || '').trim();
    if (!name || (!isHtml && !cmd)) return null;
    const now = Date.now();
    const rawInputs = Array.isArray(m.inputs) ? m.inputs : [];
    const inputs = rawInputs
      .filter(inp => inp && typeof inp === 'object' && inp.key)
      .map(inp => ({
        key: String(inp.key).trim().toUpperCase().replace(/[^A-Z0-9_]/g, ''),
        label: String(inp.label || inp.key).trim(),
        type: ['text', 'number', 'select', 'range'].includes(String(inp.type || 'text').toLowerCase())
          ? String(inp.type || 'text').toLowerCase()
          : 'text',
        default: inp.default !== undefined ? String(inp.default) : '',
        min: inp.min !== undefined ? Number(inp.min) : undefined,
        max: inp.max !== undefined ? Number(inp.max) : undefined,
        step: inp.step !== undefined ? Number(inp.step) : undefined,
        options: Array.isArray(inp.options) ? inp.options.map(o => typeof o === 'object' ? { value: String(o.value), label: String(o.label || o.value) } : { value: String(o), label: String(o) }) : []
      }))
      .filter(inp => inp.key);

    return {
      id: String(m.id || ('cm_' + now + '_' + Math.random().toString(36).slice(2, 6))),
      kind: isHtml ? 'html' : 'legacy',
      pluginFile: isHtml ? String(m.pluginFile || '').trim() : '',
      name: name,
      badge: String(m.badge || m.tag || 'Custom').trim().slice(0, 18),
      description: String(m.description || m.desc || (isHtml ? 'Sandboxed offline HTML Custom Module.' : 'Custom FFmpeg JSON Module.')).trim(),
      mediaType: String(m.mediaType || 'any').toLowerCase(),
      framePreview: !!m.framePreview,
      outputExt: String(m.outputExt || 'mp4').replace(/^\./, '').toLowerCase() || 'mp4',
      outputExtInputKey: String(m.outputExtInputKey || '').trim().toUpperCase(),
      outputSubfolder: String(m.outputSubfolder || '').trim().replace(/[\\/:*?"<>|]/g, '_'),
      commandTemplate: cmd,
      inputs: inputs,
      createdAt: Number(m.createdAt) || now
    };
  }

  function list() {
    try {
      const parsed = JSON.parse(safeGet(STORAGE_KEY, '[]') || '[]');
      return Array.isArray(parsed) ? parsed.map(normalizeModule).filter(Boolean) : [];
    } catch (_) {
      return [];
    }
  }

  function writeAll(arr) {
    safeSet(STORAGE_KEY, JSON.stringify(arr || []));
  }

  function getById(id) {
    const sid = String(id || '');
    if (!sid) return null;
    return list().find(m => m.id === sid) || null;
  }

  function importJson(rawText) {
    try {
      let parsed;
      if (global.VaultJsonGuard && typeof global.VaultJsonGuard.validateJson === 'function') {
        const chk = global.VaultJsonGuard.validateJson(rawText, 'custom_module');
        if (!chk.ok) return { ok: false, added: 0, error: '🛡️ Blocked unsafe JSON: ' + chk.reason };
        parsed = chk.data;
      } else {
        parsed = JSON.parse(String(rawText || ''));
      }
      const arr = Array.isArray(parsed) ? parsed : [parsed];
      const valid = arr.map(normalizeModule).filter(Boolean);
      if (!valid.length) {
        return { ok: false, added: 0, error: 'JSON must include "name" and "commandTemplate"' };
      }
      const existing = list();
      const byId = new Map(existing.map(m => [m.id, m]));
      let added = 0;
      valid.forEach(mod => {
        if (byId.has(mod.id)) {
          const idx = existing.findIndex(x => x.id === mod.id);
          if (idx >= 0) existing[idx] = mod;
        } else {
          existing.push(mod);
          byId.set(mod.id, mod);
        }
        added++;
      });
      writeAll(existing);
      return { ok: true, added: added, modules: valid };
    } catch (_) {
      return { ok: false, added: 0, error: 'Invalid JSON file' };
    }
  }

  function scanHtmlClientSafety(html) {
    const s = String(html || '');
    if (!s.trim()) return 'Empty HTML file';
    if (s.length > 2 * 1024 * 1024) return 'HTML file exceeds 2 MB limit';
    if (s.indexOf('\0') !== -1) return 'Null byte detected in HTML file';
    if (/(https?|ftps?|wss?):\/\//i.test(s)) return 'External network URLs are blocked in offline HTML modules';
    if (/\b(fetch|XMLHttpRequest|WebSocket|sendBeacon|EventSource|importScripts)\b/i.test(s)) return 'Network APIs are blocked';
    if (/<\s*(iframe|object|embed|applet|frame|base)\b/i.test(s)) return 'Embedded frames/objects are blocked';
    if (/<\s*script[^>]+\bsrc\s*=/i.test(s)) return 'External script sources are blocked';
    if (/<\s*link[^>]+\bhref\s*=/i.test(s)) return 'External stylesheet/link sources are blocked';
    if (/\bon[a-z]{2,20}\s*=/i.test(s)) return 'Inline event handler attributes (on*=) are blocked';
    if (/(\bjavascript\s*:|\bdata\s*:\s*text\/html)/i.test(s)) return 'Unsafe URI scheme is blocked';
    if (/\b(eval\s*\(|new\s+Function\s*\(|document\.write(ln)?\s*\(|setTimeout\s*\(\s*["']|setInterval\s*\(\s*["'])/i.test(s)) return 'Dynamic code execution is blocked';
    if (/\b(window\.open\s*\(|top\.location|parent\.location|document\.cookie)/i.test(s)) return 'Restricted browser navigation/cookie access is blocked';
    if (/\b(clearHistory|resetSettings|saveSettings|deletePreset|deleteAll|deleteWorkflow|importCustomLutsBackupJson|saveCustomLut|deleteCustomLut|exportVaultBackup)\b/i.test(s)) return 'Restricted system bridge calls are blocked';
    return null;
  }

  function importAny(filename, rawText) {
    const fn = String(filename || '').trim();
    const raw = String(rawText || '');
    const trimmed = raw.trim();
    const isJson = /\.json$/i.test(fn) || (!/\.html?$/i.test(fn) && (trimmed.startsWith('{') || trimmed.startsWith('[')));
    if (isJson) {
      const r = importJson(raw);
      return Object.assign({ kind: 'legacy' }, r);
    }
    const r = importHtml(fn || 'custom_module.html', raw);
    return Object.assign({ kind: 'html' }, r);
  }

  function validateExecutionCommand(cmd) {
    if (global.VaultJsonGuard && typeof global.VaultJsonGuard.validateExecutionCommand === 'function') {
      return global.VaultJsonGuard.validateExecutionCommand(cmd);
    }
    const s = String(cmd || '').trim();
    if (!s) return { ok: false, reason: 'Empty command' };
    if (s.length > 1600) return { ok: false, reason: 'Command too long' };
    if (/\b(https?|ftps?|wss?|rtmps?|rtsp|tcp|udp|srt|smb|sftp):\/\//i.test(s)) return { ok: false, reason: 'Network URLs are blocked' };
    if (/[;`$|\r\n]|&&|\|\||\$\(/.test(s)) return { ok: false, reason: 'Shell chaining characters are blocked' };
    return { ok: true };
  }

  function importHtml(filename, rawHtml) {
    const err = scanHtmlClientSafety(rawHtml);
    if (err) return { ok: false, added: 0, error: '🛡️ Blocked unsafe HTML: ' + err };
    let saved = null;
    if (global.AndroidBridge && typeof global.AndroidBridge.saveHtmlPlugin === 'function') {
      try {
        saved = JSON.parse(global.AndroidBridge.saveHtmlPlugin(String(filename || 'custom_tool.html'), String(rawHtml)) || '{}');
      } catch (_) {
        return { ok: false, added: 0, error: 'Failed to save HTML module' };
      }
      if (!saved || !saved.ok) return { ok: false, added: 0, error: (saved && saved.error) || 'Blocked unsafe HTML module' };
    } else {
      const base = String(filename || 'custom_tool.html').replace(/\.html?$/i, '').replace(/[^a-zA-Z0-9_-]/g, '_');
      saved = { ok: true, id: 'html_' + base, pluginFile: base + '.html', name: base.replace(/_/g, ' '), badge: 'HTML Tool', description: 'Sandboxed offline HTML Custom Module.' };
    }
    const mod = normalizeModule({
      id: saved.id,
      kind: 'html',
      pluginFile: saved.pluginFile,
      name: saved.name,
      badge: saved.badge || 'HTML Tool',
      description: saved.description || 'Sandboxed offline HTML Custom Module.',
      createdAt: Date.now()
    });
    const existing = list();
    const idx = existing.findIndex(x => x.id === mod.id);
    if (idx >= 0) existing[idx] = mod; else existing.push(mod);
    writeAll(existing);
    return { ok: true, added: 1, modules: [mod] };
  }

  function remove(id) {
    const sid = String(id || '');
    if (!sid) return { ok: false };
    const cur = list();
    const target = cur.find(m => m.id === sid);
    if (target && target.pluginFile && global.AndroidBridge && typeof global.AndroidBridge.deleteHtmlPlugin === 'function') {
      try { global.AndroidBridge.deleteHtmlPlugin(target.pluginFile); } catch (_) {}
    }
    const next = cur.filter(m => m.id !== sid);
    writeAll(next);
    return { ok: true };
  }

  function removeMany(ids) {
    const set = new Set((Array.isArray(ids) ? ids : []).map(x => String(x || '')));
    if (!set.size) return { ok: false, removed: 0 };
    const cur = list();
    cur.forEach(m => {
      if (set.has(m.id) && m.pluginFile && global.AndroidBridge && typeof global.AndroidBridge.deleteHtmlPlugin === 'function') {
        try { global.AndroidBridge.deleteHtmlPlugin(m.pluginFile); } catch (_) {}
      }
    });
    const next = cur.filter(m => !set.has(m.id));
    writeAll(next);
    return { ok: true, removed: cur.length - next.length };
  }

  function update(id, patch) {
    const sid = String(id || '');
    if (!sid || !patch || typeof patch !== 'object') return { ok: false, error: 'Invalid update' };
    const cur = list();
    const idx = cur.findIndex(m => m.id === sid);
    if (idx < 0) return { ok: false, error: 'Module not found' };
    const prev = cur[idx];
    const nextName = patch.name !== undefined ? String(patch.name).trim() : prev.name;
    if (!nextName) return { ok: false, error: 'Module name cannot be empty' };
    const nextBadge = patch.badge !== undefined ? String(patch.badge).trim().slice(0, 18) : prev.badge;
    const nextDesc = patch.description !== undefined ? String(patch.description).trim() : prev.description;
    const nextSub = patch.outputSubfolder !== undefined
      ? String(patch.outputSubfolder).trim().replace(/[\\/:*?"<>|]/g, '_')
      : prev.outputSubfolder;
    cur[idx] = Object.assign({}, prev, {
      name: nextName,
      badge: nextBadge || 'Custom',
      description: nextDesc || 'Custom FFmpeg module.',
      outputSubfolder: nextSub
    });
    writeAll(cur);
    return { ok: true, module: cur[idx] };
  }

  function move(id, direction) {
    const sid = String(id || '');
    const delta = Number(direction) < 0 ? -1 : 1;
    const cur = list();
    const idx = cur.findIndex(m => m.id === sid);
    if (idx < 0) return { ok: false };
    const target = idx + delta;
    if (target < 0 || target >= cur.length) return { ok: false };
    const tmp = cur[idx];
    cur[idx] = cur[target];
    cur[target] = tmp;
    writeAll(cur);
    return { ok: true, index: target };
  }

  function duplicate(id) {
    const sid = String(id || '');
    const cur = list();
    const idx = cur.findIndex(m => m.id === sid);
    if (idx < 0) return { ok: false, error: 'Module not found' };
    const src = cur[idx];
    const now = Date.now();
    const copy = Object.assign({}, src, {
      id: 'cm_' + now + '_' + Math.random().toString(36).slice(2, 6),
      name: src.name + ' (Copy)',
      inputs: Array.isArray(src.inputs) ? src.inputs.map(i => Object.assign({}, i, { options: Array.isArray(i.options) ? i.options.slice() : [] })) : [],
      createdAt: now
    });
    cur.splice(idx + 1, 0, copy);
    writeAll(cur);
    return { ok: true, module: copy };
  }

  function exportJson(ids) {
    const all = list();
    if (!ids) return JSON.stringify(all, null, 2);
    const arr = Array.isArray(ids) ? ids.map(String) : [String(ids)];
    const set = new Set(arr);
    const picked = all.filter(m => set.has(m.id));
    if (picked.length === 1 && !Array.isArray(ids)) {
      return JSON.stringify(picked[0], null, 2);
    }
    return JSON.stringify(picked.length === 1 ? picked[0] : picked, null, 2);
  }

  function buildCommand(mod, values) {
    if (!mod) return '';
    let cmd = String(mod.commandTemplate || '');
    const vals = values || {};
    (mod.inputs || []).forEach(inp => {
      const raw = vals[inp.key] !== undefined ? String(vals[inp.key]) : String(inp.default || '');
      // Strip shell-breaking quotes/newlines while keeping timestamps, filters, and numbers clean
      const safe = raw.replace(/[\r\n`"$;|&]/g, '').trim();
      cmd = cmd.split('{' + inp.key + '}').join(safe);
    });
    if (cmd.indexOf('{LUT_FILTER}') !== -1) {
      const lutKey = String(vals.LUT_PROFILE || vals.LUT || 'none').trim();
      let lutExpr = '';
      if (lutKey && lutKey !== 'none' && global.AndroidBridge && typeof global.AndroidBridge.resolveLutPath === 'function') {
        const lp = String(global.AndroidBridge.resolveLutPath(lutKey) || '').trim();
        if (lp) {
          const escLp = lp.replace(/\\/g, '\\\\').replace(/:/g, '\\:').replace(/'/g, "\\'").replace(/\[/g, '\\[').replace(/\]/g, '\\]');
          lutExpr = "lut3d=file='" + escLp + "':interp=tetrahedral,";
        }
      }
      cmd = cmd.split('{LUT_FILTER}').join(lutExpr);
      cmd = cmd.replace(/,,+/g, ',').replace(/-vf\s+"?,/g, '-vf "').replace(/,"(\s|$)/g, '"$1');
    }
    if (cmd.indexOf('{INPUT}') === -1) cmd = '-y -i {INPUT} ' + cmd;
    if (cmd.indexOf('{OUTPUT}') === -1) cmd = cmd + ' {OUTPUT}';
    return cmd;
  }

  global.VaultCustomModules = {
    list,
    getById,
    importAny,
    importJson,
    importHtml,
    validateExecutionCommand,
    remove,
    removeMany,
    update,
    move,
    duplicate,
    exportJson,
    buildCommand
  };
})(window);
