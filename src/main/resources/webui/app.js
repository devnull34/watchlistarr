'use strict';

(function () {
  // ---------- helpers ----------
  const $ = (sel, root) => (root || document).querySelector(sel);
  const $$ = (sel, root) => Array.from((root || document).querySelectorAll(sel));

  function el(tag, attrs, children) {
    const node = document.createElement(tag);
    Object.entries(attrs || {}).forEach(([k, v]) => {
      if (v === undefined || v === null || v === false) return;
      if (k === 'class') node.className = v;
      else if (k === 'text') node.textContent = v;
      else if (k.startsWith('on')) node.addEventListener(k.slice(2), v);
      else if (k in node && k !== 'list') node[k] = v;
      else node.setAttribute(k, v === true ? '' : v);
    });
    (children || []).forEach(c => { if (c != null) node.append(c); });
    return node;
  }

  async function api(method, path, body) {
    // X-Requested-With is required on every state-changing /api request (CSRF protection)
    const opts = { method, credentials: 'same-origin', headers: { 'X-Requested-With': 'XMLHttpRequest' } };
    if (body !== undefined) {
      opts.headers['Content-Type'] = 'application/json';
      opts.body = JSON.stringify(body);
    }
    let res;
    try {
      res = await fetch(path, opts);
    } catch (e) {
      return { ok: false, status: 0, data: { error: 'Server unreachable' } };
    }
    let data = null;
    try { data = await res.json(); } catch (e) { data = null; }
    if (res.status === 401 && !path.startsWith('/api/auth/')) {
      stopPolling();
      boot();
    }
    return { ok: res.ok, status: res.status, data: data || {} };
  }

  function banner(node, kind, message) {
    if (!node) return;
    if (!message) { node.classList.add('hidden'); return; }
    node.className = 'banner ' + kind;
    node.textContent = message;
  }

  function show(viewId) {
    $$('.view').forEach(v => v.classList.toggle('hidden', v.id !== viewId));
  }

  function fmtTime(ms) {
    if (!ms) return 'never';
    const d = new Date(ms);
    return d.toLocaleString();
  }

  function fmtDuration(seconds) {
    const d = Math.floor(seconds / 86400), h = Math.floor(seconds % 86400 / 3600), m = Math.floor(seconds % 3600 / 60);
    return (d ? d + 'd ' : '') + (d || h ? h + 'h ' : '') + m + 'm';
  }

  // ---------- auth ----------
  let statusTimer = null;
  let logTimer = null;

  function stopPolling() {
    clearInterval(statusTimer); statusTimer = null;
    clearInterval(logTimer); logTimer = null;
  }

  async function boot() {
    const r = await api('GET', '/api/auth/status');
    if (!r.ok) { show('view-loading'); $('#view-loading .muted').textContent = 'Unable to reach watchlistarr'; return; }
    if (!r.data.initialized) { show('view-setup'); $('#setup-form [name=username]').focus(); return; }
    if (!r.data.authenticated) { show('view-login'); $('#login-form [name=username]').focus(); return; }
    $('#app-user').textContent = r.data.username || '';
    show('view-app');
    selectTab(location.hash.replace('#', '') || 'status');
  }

  $('#setup-form').addEventListener('submit', async e => {
    e.preventDefault();
    const f = e.target, b = $('[data-banner]', f);
    if (f.password.value !== f.confirm.value) return banner(b, 'error', 'Passwords do not match');
    const r = await api('POST', '/api/auth/setup', { setupToken: f.setupToken.value.trim(), username: f.username.value, password: f.password.value });
    if (!r.ok) return banner(b, 'error', r.data.error || 'Setup failed');
    f.reset();
    boot();
  });

  $('#login-form').addEventListener('submit', async e => {
    e.preventDefault();
    const f = e.target, b = $('[data-banner]', f);
    const r = await api('POST', '/api/auth/login', { username: f.username.value, password: f.password.value });
    if (!r.ok) return banner(b, 'error', r.data.error || (r.status === 429 ? 'Too many attempts, try again later' : 'Login failed'));
    f.reset();
    banner(b);
    boot();
  });

  $('#logout').addEventListener('click', async () => {
    stopPolling();
    await api('POST', '/api/auth/logout');
    boot();
  });

  $('#password-form').addEventListener('submit', async e => {
    e.preventDefault();
    const f = e.target, b = $('[data-banner]', f);
    if (f.newPassword.value !== f.confirm.value) return banner(b, 'error', 'New passwords do not match');
    const r = await api('POST', '/api/auth/change-password', { currentPassword: f.currentPassword.value, newPassword: f.newPassword.value });
    if (!r.ok) return banner(b, 'error', r.data.error || 'Unable to change the password');
    f.reset();
    banner(b, 'ok', 'Password changed. Other sessions have been signed out.');
  });

  $('#revoke-all').addEventListener('click', async e => {
    if (!confirm('Sign out every other session?')) return;
    e.target.disabled = true;
    const r = await api('POST', '/api/auth/revoke-all');
    e.target.disabled = false;
    banner($('#revoke-banner'), r.ok ? 'ok' : 'error', r.ok ? 'All other sessions have been signed out.' : (r.data.error || 'Request failed'));
  });

  // ---------- tabs ----------
  let currentTab = null;

  function selectTab(name) {
    if (!$('#tab-' + name)) name = 'status';
    currentTab = name;
    $$('#tabs .tab').forEach(t => t.classList.toggle('active', t.dataset.tab === name));
    $$('.tab-panel').forEach(p => p.classList.toggle('hidden', p.id !== 'tab-' + name));
    if (location.hash !== '#' + name) history.replaceState(null, '', '#' + name);
    stopPolling();
    if (name === 'status') { loadStatus(); statusTimer = setInterval(loadStatus, 5000); }
    if (name === 'settings') loadSettings();
    if (name === 'logs') startLogs();
    if (name === 'config') loadConfig();
  }

  $$('#tabs .tab').forEach(t => t.addEventListener('click', () => selectTab(t.dataset.tab)));

  // ---------- status ----------
  function stat(label, value, cls) {
    return el('div', { class: 'stat' }, [el('div', { class: 'k', text: label }), el('div', { class: 'v ' + (cls || ''), text: String(value) })]);
  }

  async function loadStatus() {
    const r = await api('GET', '/api/status');
    if (!r.ok) return;
    const s = r.data, c = s.counts || {};
    $('#app-version').textContent = 'v' + s.version;
    const grid = $('#status-grid');
    grid.replaceChildren(
      stat('Sync', s.syncRunning ? 'running' : (s.syncReady ? 'active' : 'paused'), s.syncReady ? 'ok' : 'warn'),
      stat('Last full sync', fmtTime(s.lastSyncAt)),
      stat('Last outcome', s.lastSyncOutcome || 'n/a', s.lastSyncOutcome === 'success' ? 'ok' : (s.lastSyncOutcome ? 'err' : '')),
      stat('Plex token', s.plexTokenCount === 0 ? 'not configured' : (s.plexTokenValid ? 'valid' : 'invalid'),
        s.plexTokenCount === 0 ? 'warn' : (s.plexTokenValid ? 'ok' : 'err')),
      stat('Plex RSS feeds', s.rssFeedCount),
      stat('Sonarr instances', c.sonarrCount),
      stat('Radarr instances', c.radarrCount),
      stat('Jellyfin servers', c.jellyfinCount),
      stat('Emby servers', c.embyCount),
      stat('Notifications', c.notificationsEnabled ? 'enabled' : 'disabled', c.notificationsEnabled ? 'ok' : ''),
      stat('Intervals', 'RSS ' + s.refreshIntervalSeconds + 's / full ' + s.fullSyncIntervalMinutes + 'm'),
      stat('Uptime', fmtDuration(s.uptimeSeconds))
    );
    const problems = [];
    if (s.configError) problems.push('Configuration not applied: ' + s.configError);
    if (!s.syncReady) problems.push('Sync is paused: add a Sonarr or Radarr instance in Settings.');
    if (s.lastError) problems.push('Last error: ' + s.lastError);
    banner($('#status-banner'), s.configError || s.lastError ? 'error' : 'warn', problems.join('\n'));
  }

  $('#sync-now').addEventListener('click', async e => {
    e.target.disabled = true;
    const r = await api('POST', '/api/sync/trigger');
    e.target.disabled = false;
    banner($('#status-banner'), r.ok && r.data.syncReady ? 'info' : 'warn', r.data.message || r.data.error || 'Request failed');
    setTimeout(loadStatus, 1000);
  });

  $('#test-notifications').addEventListener('click', async e => {
    e.target.disabled = true;
    const channel = $('#test-channel').value;
    const r = await api('POST', '/api/notifications/test', channel ? { channel } : {});
    e.target.disabled = false;
    const box = $('#notify-results'), list = $('#notify-list');
    box.classList.remove('hidden');
    const results = (r.data && r.data.results) || [];
    if (!r.ok) list.replaceChildren(el('li', { text: r.data.error || 'Request failed' }));
    else if (!results.length) list.replaceChildren(el('li', { class: 'muted', text: 'No notification channel is configured.' }));
    else list.replaceChildren(...results.map(x => el('li', {}, [
      el('span', { class: 'mono', text: x.channel + ': ' }),
      el('span', { class: x.ok ? 'v ok' : 'v err', text: x.ok ? 'sent' : (x.error || 'failed') })
    ])));
  });

  // ---------- settings ----------
  let doc = null;

  // Field builders bind inputs directly to properties of the edited document.
  function text(obj, key, label, opts) {
    opts = opts || {};
    const input = el('input', { type: opts.secret ? 'password' : (opts.type || 'text'), value: obj[key] == null ? '' : obj[key], placeholder: opts.placeholder || '', autocomplete: 'off' });
    if (opts.mono) input.classList.add('mono');
    input.addEventListener('input', () => { obj[key] = opts.type === 'number' ? Number(input.value) : input.value; });
    if (opts.secret) {
      const toggle = el('button', { type: 'button', class: 'btn small', text: 'show' });
      toggle.addEventListener('click', () => {
        input.type = input.type === 'password' ? 'text' : 'password';
        toggle.textContent = input.type === 'password' ? 'show' : 'hide';
      });
      return el('label', {}, [label, el('div', { class: 'secret-row' }, [input, toggle])]);
    }
    return el('label', {}, [label, input]);
  }

  function list(obj, key, label, placeholder) {
    const input = el('input', { type: 'text', value: (obj[key] || []).join(', '), placeholder: placeholder || 'comma separated' });
    input.addEventListener('input', () => { obj[key] = input.value.split(',').map(s => s.trim()).filter(Boolean); });
    return el('label', {}, [label, input]);
  }

  function lines(obj, key, label, placeholder) {
    const area = el('textarea', { rows: 2, placeholder: placeholder || 'one per line', class: 'mono' });
    area.value = (obj[key] || []).join('\n');
    area.addEventListener('input', () => { obj[key] = area.value.split(/[\n,]/).map(s => s.trim()).filter(Boolean); });
    return el('label', {}, [label, area]);
  }

  function check(obj, key, label) {
    const input = el('input', { type: 'checkbox' });
    input.checked = !!obj[key];
    input.addEventListener('change', () => { obj[key] = input.checked; });
    return el('label', { class: 'check' }, [input, label]);
  }

  function select(obj, key, label, options) {
    const s = el('select', {}, options.map(([v, t]) => el('option', { value: v, text: t })));
    s.value = obj[key] || '';
    s.addEventListener('change', () => { obj[key] = s.value; });
    return el('label', {}, [label, s]);
  }

  function card(title, children, action) {
    return el('div', { class: 'card' }, [el('div', { class: 'section-head' }, [el('h2', { text: title }), action || null]), ...children]);
  }

  function row(cls, children) { return el('div', { class: cls }, children); }

  function arrInstance(inst, kind, onRemove) {
    const sonarr = kind === 'sonarr';
    inst.routing = inst.routing || { genres: [], sources: [], users: [], default: true };
    return el('div', { class: 'instance' }, [
      el('div', { class: 'instance-head' }, [
        el('h3', { text: (sonarr ? 'Sonarr' : 'Radarr') + ': ' + (inst.name || '(unnamed)') }),
        el('button', { type: 'button', class: 'btn small danger', text: 'Remove', onclick: onRemove })
      ]),
      row('row3', [
        text(inst, 'name', 'Name'),
        text(inst, 'baseUrl', 'Base URL', { placeholder: sonarr ? 'http://sonarr:8989' : 'http://radarr:7878', mono: true }),
        text(inst, 'apikey', 'API key', { secret: true, mono: true })
      ]),
      row('row3', [
        text(inst, 'qualityProfile', 'Quality profile', { placeholder: 'first profile' }),
        text(inst, 'rootFolder', 'Root folder', { placeholder: 'first accessible folder', mono: true }),
        list(inst, 'tags', 'Tags')
      ]),
      sonarr
        ? row('row3', [
          select(inst, 'seasonMonitoring', 'Season monitoring', [['', 'all (default)'], ['all', 'all'], ['future', 'future'], ['missing', 'missing'],
            ['existing', 'existing'], ['firstSeason', 'firstSeason'], ['lastSeason', 'lastSeason'], ['latestSeason', 'latestSeason'],
            ['pilot', 'pilot'], ['recent', 'recent'], ['monitorSpecials', 'monitorSpecials'], ['unmonitorSpecials', 'unmonitorSpecials'], ['none', 'none']]),
          text(inst, 'animeRootFolder', 'Anime root folder', { placeholder: 'same as root folder', mono: true }),
          text(inst, 'animeQualityProfile', 'Anime quality profile', { placeholder: 'same as quality profile' })
        ])
        : row('row3', [
          select(inst, 'availability', 'Minimum availability', [['', 'Radarr default'], ['announced', 'announced'], ['inCinemas', 'inCinemas'], ['released', 'released']]),
          el('div'), el('div')
        ]),
      el('div', { class: 'checks' }, [
        check(inst, 'bypassIgnored', 'Bypass exclusion list'),
        sonarr ? null : check(inst, 'skipUnreleased', 'Skip unreleased movies')
      ]),
      el('div', { class: 'subhead', text: 'Routing (all non-empty filters must match; empty = no filter)' }),
      row('row3', [
        list(inst.routing, 'genres', 'Genres', 'e.g. Anime, Kids'),
        list(inst.routing, 'sources', 'Sources', 'plex, jellyfin, emby'),
        list(inst.routing, 'users', 'Users', 'requesting users')
      ]),
      el('div', { class: 'checks' }, [check(inst.routing, 'default', 'Default instance (receives items no filtered instance claimed)')])
    ]);
  }

  function mediaInstance(inst, kind, onRemove) {
    return el('div', { class: 'instance' }, [
      el('div', { class: 'instance-head' }, [
        el('h3', { text: kind + ': ' + (inst.name || '(unnamed)') }),
        el('button', { type: 'button', class: 'btn small danger', text: 'Remove', onclick: onRemove })
      ]),
      row('row3', [
        text(inst, 'name', 'Name'),
        text(inst, 'baseUrl', 'Base URL', { placeholder: 'http://' + kind.toLowerCase() + ':8096', mono: true }),
        text(inst, 'apikey', 'API key', { secret: true, mono: true })
      ]),
      row('row2', [list(inst, 'users', 'Users (empty = all users)')]),
      el('div', { class: 'checks' }, [check(inst, 'enabled', 'Enabled')])
    ]);
  }

  function instanceSection(title, key, render, template, hint) {
    const container = el('div');
    const draw = () => container.replaceChildren(
      ...(doc[key].length ? doc[key].map((inst, i) => render(inst, () => { doc[key].splice(i, 1); draw(); }))
        : [el('p', { class: 'hint', text: 'None configured.' })]));
    draw();
    const add = el('button', { type: 'button', class: 'btn small', text: 'Add', onclick: () => { doc[key].push(template()); draw(); } });
    return card(title, [hint ? el('p', { class: 'hint', text: hint }) : null, container], add);
  }

  function arrTemplate(prefix, n) {
    return () => ({ name: prefix + '-' + (n() + 1), baseUrl: '', apikey: '', qualityProfile: '', rootFolder: '', bypassIgnored: false, tags: [],
      seasonMonitoring: '', animeRootFolder: '', animeQualityProfile: '', availability: '', skipUnreleased: false,
      routing: { genres: [], sources: [], users: [], default: true } });
  }

  function mediaTemplate(prefix, n) {
    return () => ({ name: prefix + '-' + (n() + 1), baseUrl: '', apikey: '', users: [], enabled: true });
  }

  function renderSettings() {
    const form = $('#settings-form');
    const p = doc.plex, n = doc.notifications, w = doc.webui;
    n.telegram = n.telegram || { botToken: '', chatId: '', disableNotification: false };
    n.pushover = n.pushover || { appToken: '', userKey: '', priority: '', sound: '', device: '' };
    n.pushbullet = n.pushbullet || { accessToken: '', channelTag: '', deviceIden: '' };
    n.email = n.email || { host: '', port: 0, tls: false, starttls: true, username: '', password: '', from: '', to: [] };
    w.tlsHostnames = w.tlsHostnames || [];
    const em = n.email;
    // SMTP security as one choice, mapped onto the tls / starttls flags
    const security = { mode: em.tls ? 'tls' : (em.starttls ? 'starttls' : 'none') };
    const securitySelect = select(security, 'mode', 'Security', [['starttls', 'STARTTLS (port 587)'], ['tls', 'TLS / SMTPS (port 465)'], ['none', 'None (plain)']]);
    $('select', securitySelect).addEventListener('change', () => { em.tls = security.mode === 'tls'; em.starttls = security.mode === 'starttls'; });
    form.replaceChildren(
      card('Plex', [
        row('row2', [
          lines(p, 'tokens', 'Plex tokens', 'one token per line'),
          row('', [
            text(doc, 'intervalSeconds', 'RSS poll interval (seconds)', { type: 'number' }),
            text(p, 'fullSyncInterval', 'Full sync interval', { placeholder: '19 (minutes) or "1 hour"' })
          ])
        ]),
        row('row2', [list(p, 'friendsInclude', 'Only sync these friends', 'empty = everybody'), list(p, 'friendsExclude', 'Never sync these friends')]),
        el('div', { class: 'checks' }, [check(p, 'skipFriendSync', 'Skip friends\' watchlists'), check(p, 'perUserTags', 'Tag items with the requesting user')])
      ]),
      instanceSection('Sonarr instances', 'sonarrInstances', (i, rm) => arrInstance(i, 'sonarr', rm), arrTemplate('sonarr', () => doc.sonarrInstances.length),
        'At least one Sonarr or Radarr instance is required before sync starts. Profiles, folders and tags are resolved by name when saving.'),
      instanceSection('Radarr instances', 'radarrInstances', (i, rm) => arrInstance(i, 'radarr', rm), arrTemplate('radarr', () => doc.radarrInstances.length)),
      instanceSection('Jellyfin servers', 'jellyfinInstances', (i, rm) => mediaInstance(i, 'Jellyfin', rm), mediaTemplate('jellyfin', () => doc.jellyfinInstances.length),
        'Favorites of the listed users are synced like watchlist items.'),
      instanceSection('Emby servers', 'embyInstances', (i, rm) => mediaInstance(i, 'Emby', rm), mediaTemplate('emby', () => doc.embyInstances.length)),
      card('Notifications', [
        el('div', { class: 'checks' }, [check(n, 'enabled', 'Enable notifications')]),
        row('row3', [
          text(n, 'discordWebhookUrl', 'Discord webhook URL', { secret: true, mono: true }),
          text(n, 'slackWebhookUrl', 'Slack webhook URL', { secret: true, mono: true }),
          text(n, 'webhookUrl', 'Generic JSON webhook URL', { secret: true, mono: true })
        ]),
        el('div', { class: 'subhead', text: 'ntfy (access token, or username + password, for protected servers)' }),
        row('row3', [
          text(n, 'ntfyUrl', 'ntfy server or topic URL', { placeholder: 'https://ntfy.sh', mono: true }),
          text(n, 'ntfyTopic', 'ntfy topic'),
          text(n, 'ntfyToken', 'ntfy access token', { secret: true, mono: true })
        ]),
        row('row3', [text(n, 'ntfyUsername', 'ntfy username'), text(n, 'ntfyPassword', 'ntfy password', { secret: true }), el('div')]),
        el('div', { class: 'subhead', text: 'Gotify' }),
        row('row3', [
          text(n, 'gotifyUrl', 'Gotify URL', { mono: true }),
          text(n, 'gotifyToken', 'Gotify app token', { secret: true, mono: true }),
          el('div')
        ]),
        el('div', { class: 'subhead', text: 'Telegram' }),
        row('row3', [
          text(n.telegram, 'botToken', 'Bot token', { secret: true, mono: true, placeholder: '123456:ABC-DEF...' }),
          text(n.telegram, 'chatId', 'Chat ID', { mono: true, placeholder: '123456789 or @channel' }),
          el('div', { class: 'checks' }, [check(n.telegram, 'disableNotification', 'Send silently')])
        ]),
        el('div', { class: 'subhead', text: 'Pushover' }),
        row('row3', [
          text(n.pushover, 'appToken', 'Application token', { secret: true, mono: true }),
          text(n.pushover, 'userKey', 'User / group key', { secret: true, mono: true }),
          select(n.pushover, 'priority', 'Priority', [['', 'default'], ['-2', '-2 (lowest)'], ['-1', '-1 (low)'], ['0', '0 (normal)'], ['1', '1 (high)'], ['2', '2 (emergency)']])
        ]),
        row('row3', [text(n.pushover, 'sound', 'Sound', { placeholder: 'default' }), text(n.pushover, 'device', 'Device', { placeholder: 'all devices' }), el('div')]),
        el('div', { class: 'subhead', text: 'Pushbullet' }),
        row('row3', [
          text(n.pushbullet, 'accessToken', 'Access token', { secret: true, mono: true }),
          text(n.pushbullet, 'channelTag', 'Channel tag', { placeholder: 'optional' }),
          text(n.pushbullet, 'deviceIden', 'Device iden', { placeholder: 'all devices', mono: true })
        ]),
        el('div', { class: 'subhead', text: 'Email (SMTP)' }),
        row('row3', [
          text(em, 'host', 'SMTP host', { placeholder: 'smtp.example.com', mono: true }),
          text(em, 'port', 'Port (0 = default for security)', { type: 'number' }),
          securitySelect
        ]),
        row('row3', [text(em, 'username', 'Username', { placeholder: 'optional' }), text(em, 'password', 'Password', { secret: true }), el('div')]),
        row('row2', [text(em, 'from', 'From', { placeholder: 'watchlistarr@example.com' }), list(em, 'to', 'To', 'comma separated addresses')]),
        el('div', { class: 'subhead', text: 'Events' }),
        el('div', { class: 'checks' }, [
          check(n, 'onMovieAdded', 'Movie added'), check(n, 'onSeriesAdded', 'Series added'),
          check(n, 'onError', 'Sync errors'), check(n, 'onTokenExpired', 'Token expired')
        ])
      ]),
      card('Web UI, HTTP & HTTPS', [
        el('p', { class: 'hint', text: 'Listener changes take effect after a restart. /metrics and /healthz stay unauthenticated on every listener.' }),
        el('div', { class: 'checks' }, [check(w, 'enabled', 'Web UI enabled'), check(w, 'httpEnabled', 'HTTP enabled'), check(w, 'httpsEnabled', 'HTTPS enabled')]),
        row('row2', [text(w, 'httpPort', 'HTTP port', { type: 'number' }), text(w, 'httpsPort', 'HTTPS port', { type: 'number' })]),
        row('row2', [
          text(w, 'tlsKeystorePath', 'PKCS12 keystore path', { placeholder: 'auto-generated self-signed config/watchlistarr.p12', mono: true }),
          text(w, 'tlsKeystorePassword', 'Keystore password', { secret: true })
        ]),
        row('row2', [list(w, 'tlsHostnames', 'Extra certificate host names / IPs', 'e.g. watchlistarr.home.arpa, 192.168.1.10'), el('div')]),
        el('div', { class: 'subhead', text: 'Logging' }),
        row('row2', [
          select(doc.log, 'level', 'Log level (applied immediately)', [['', 'default (INFO)'], ['DEBUG', 'DEBUG'], ['INFO', 'INFO'], ['WARN', 'WARN'], ['ERROR', 'ERROR']]),
          select(doc.log, 'format', 'Console log format (after restart)', [['', 'plain (default)'], ['plain', 'plain'], ['json', 'json']])
        ])
      ])
    );
  }

  async function loadSettings() {
    banner($('#settings-banner'));
    const r = await api('GET', '/api/config/structured');
    if (!r.ok) { $('#settings-form').replaceChildren(); return banner($('#settings-banner'), 'error', r.data.error || 'Unable to load settings'); }
    doc = r.data;
    renderSettings();
  }

  $('#settings-reload').addEventListener('click', loadSettings);

  $('#settings-save').addEventListener('click', async e => {
    e.target.disabled = true;
    banner($('#settings-banner'), 'info', 'Saving and applying...');
    const r = await api('PUT', '/api/config/structured', doc);
    e.target.disabled = false;
    showSaveResult($('#settings-banner'), r);
    if (r.ok) window.scrollTo(0, 0);
  });

  function showSaveResult(node, r) {
    if (r.ok) {
      let msg = r.data.message || 'Saved and applied';
      if (r.data.restartRequired) msg += '\nWeb UI listener settings changed: restart watchlistarr to apply them.';
      banner(node, r.data.restartRequired || !r.data.syncReady ? 'warn' : 'ok', msg);
    } else {
      const prefix = r.data.saved ? 'Saved to config.yaml but NOT applied (previous configuration is still active):\n' : 'Not saved:\n';
      banner(node, 'error', prefix + (r.data.error || 'Request failed'));
    }
  }

  // ---------- logs ----------
  let lastLogId = 0;
  let logsPaused = false;
  const MaxLogLines = 2000;

  function logLine(e) {
    const ts = new Date(e.timestamp).toLocaleTimeString();
    const logger = e.logger.split('.').pop();
    return el('div', { class: 'logline lvl-' + e.level }, [
      el('span', { class: 'ts', text: ts + ' ' }),
      el('span', { class: 'lvl', text: e.level }),
      el('span', { class: 'lg', text: logger + ' ' }),
      el('span', { text: e.message })
    ]);
  }

  async function pollLogs() {
    if (logsPaused) return;
    const level = $('#log-level').value;
    const r = await api('GET', '/api/logs?sinceId=' + lastLogId + '&level=' + encodeURIComponent(level));
    if (!r.ok) { $('#log-state').textContent = r.data.error || 'Unable to load logs'; return; }
    $('#log-state').textContent = '';
    const out = $('#log-output');
    const entries = r.data.entries || [];
    if (entries.length) {
      const frag = document.createDocumentFragment();
      entries.forEach(e => frag.append(logLine(e)));
      out.append(frag);
      while (out.childElementCount > MaxLogLines) out.firstElementChild.remove();
      if ($('#log-autoscroll').checked) out.scrollTop = out.scrollHeight;
    }
    lastLogId = r.data.lastId || lastLogId;
  }

  function resetLogs() {
    lastLogId = 0;
    $('#log-output').replaceChildren();
  }

  function startLogs() {
    pollLogs();
    logTimer = setInterval(pollLogs, 2000);
  }

  $('#log-level').addEventListener('change', () => { resetLogs(); pollLogs(); });
  $('#log-clear').addEventListener('click', () => $('#log-output').replaceChildren());
  $('#log-pause').addEventListener('click', e => {
    logsPaused = !logsPaused;
    e.target.textContent = logsPaused ? 'Resume' : 'Pause';
    $('#log-state').textContent = logsPaused ? 'paused' : '';
    if (!logsPaused) pollLogs();
  });

  // ---------- config file ----------
  async function loadConfig() {
    const r = await api('GET', '/api/config/raw');
    if (!r.ok) return banner($('#config-banner'), 'error', r.data.error || 'Unable to load config.yaml');
    $('#config-editor').value = r.data.yaml || '';
    $('#config-path').textContent = (r.data.path || 'config.yaml') + (r.data.exists ? '' : ' (not created yet, showing generated defaults)');
    banner($('#config-banner'));
  }

  $('#config-reload').addEventListener('click', loadConfig);

  $('#config-save').addEventListener('click', async e => {
    e.target.disabled = true;
    banner($('#config-banner'), 'info', 'Validating, saving and applying...');
    const r = await api('PUT', '/api/config/raw', { yaml: $('#config-editor').value });
    e.target.disabled = false;
    showSaveResult($('#config-banner'), r);
  });

  $('#config-editor').addEventListener('keydown', e => {
    if (e.key === 'Tab') {
      e.preventDefault();
      const t = e.target, s = t.selectionStart;
      t.setRangeText('  ', s, t.selectionEnd, 'end');
    }
  });

  boot();
})();
