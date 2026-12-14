// Live updates come from the daemon's event stream (/api/events); polling stays as a slow fallback
// in case the stream is down.
const FALLBACK_POLL_MS = 15000;

let swRegistration = null;

// The admin API is token-gated (threat-model F3). The token arrives in the URL (?token=...), set by
// `goversbx dashboard`; we keep it in localStorage and strip it from the address bar.
const TOKEN = resolveToken();

function resolveToken() {
  let token = '';
  try {
    const fromUrl = new URLSearchParams(location.search).get('token');
    if (fromUrl) {
      token = fromUrl;
      localStorage.setItem('goversbx-admin-token', token);
      history.replaceState(null, '', location.pathname + location.hash);
    } else {
      token = localStorage.getItem('goversbx-admin-token') || '';
    }
  } catch (e) {
    // private mode / blocked storage: fall back to whatever was in the URL
    try { token = new URLSearchParams(location.search).get('token') || ''; } catch (_) { token = ''; }
  }
  return token;
}

function authHeaders(extra) {
  const headers = Object.assign({}, extra || {});
  if (TOKEN) headers['Authorization'] = 'Bearer ' + TOKEN;
  return headers;
}

function showAuthWarning() {
  const el = document.querySelector('#auth-warning');
  if (el) el.hidden = false;
}

async function fetchRequests() {
  const response = await fetch('/api/requests', { headers: authHeaders() });
  if (response.status === 401) {
    showAuthWarning();
    return [];
  }
  if (!response.ok) {
    return [];
  }
  return response.json();
}

async function decide(id, action) {
  await fetch(`/api/requests/${id}/${action}`, {
    method: 'POST',
    headers: authHeaders({ 'Content-Type': 'application/json' }),
    body: JSON.stringify({ decidedBy: 'web-ui' }),
  });
  await refresh();
}

function formatTime(iso) {
  if (!iso) return '-';
  return new Date(iso).toLocaleString();
}

function renderPending(requests, tbody, emptyEl) {
  tbody.innerHTML = '';
  const pending = requests.filter(r => r.status === 'PENDING');
  emptyEl.hidden = pending.length > 0;

  for (const r of pending) {
    const tr = document.createElement('tr');
    tr.id = `request-${r.id}`;
    tr.classList.toggle('highlight', location.hash === `#request-${r.id}`);
    tr.innerHTML = `
      <td>${escapeHtml(r.sandboxName)}</td>
      <td>${escapeHtml(r.host)}</td>
      <td>${escapeHtml(r.reason || '')}</td>
      <td>${formatTime(r.requestedAt)}</td>
      <td>
        <button class="approve" data-id="${r.id}" data-action="approve">Approve</button>
        <button class="deny" data-id="${r.id}" data-action="deny">Deny</button>
      </td>
    `;
    tbody.appendChild(tr);
  }

  tbody.querySelectorAll('button').forEach(btn => {
    btn.addEventListener('click', () => decide(btn.dataset.id, btn.dataset.action));
  });
}

function renderDecided(requests, tbody, emptyEl) {
  tbody.innerHTML = '';
  const decided = requests.filter(r => r.status !== 'PENDING');
  emptyEl.hidden = decided.length > 0;

  for (const r of decided) {
    const tr = document.createElement('tr');
    const sbxResult = r.status === 'APPROVED'
      ? (r.sbxApplied ? 'applied' : `FAILED: ${escapeHtml(r.sbxOutput || '')}`)
      : '-';
    tr.innerHTML = `
      <td>${escapeHtml(r.sandboxName)}</td>
      <td>${escapeHtml(r.host)}</td>
      <td>${escapeHtml(r.reason || '')}</td>
      <td><span class="status status-${r.status}">${r.status}</span></td>
      <td>${formatTime(r.decidedAt)}</td>
      <td>${sbxResult}</td>
    `;
    tbody.appendChild(tr);
  }
}

function escapeHtml(value) {
  const div = document.createElement('div');
  div.textContent = value;
  return div.innerHTML;
}

// escapeHtml leaves quotes alone, so anything placed inside an attribute goes through this.
function escapeAttr(value) {
  return escapeHtml(value).replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

// A re-render while the operator is typing a date would take the field away from under them.
function editingCredentialExpiry(pending) {
  const active = document.activeElement;
  if (!active || !active.classList || !active.classList.contains('credential-expiry')) return false;
  const shown = [...document.querySelectorAll('#credential-pending-table tbody tr')].map(tr => tr.id);
  return shown.length === pending.length && pending.every(r => shown.includes(`request-${r.id}`));
}

async function refresh() {
  const [requests, credentialRequests, credentials, problems] = await Promise.all([
    fetchRequests(),
    fetchJson('/api/credential-requests'),
    fetchJson('/api/credentials'),
    fetchJson('/api/sandboxes/problems'),
  ]);
  renderSandboxProblems(problems || []);
  renderPending(requests, document.querySelector('#pending-table tbody'), document.querySelector('#pending-empty'));
  renderDecided(requests, document.querySelector('#decided-table tbody'), document.querySelector('#decided-empty'));
  renderCredentialPending(credentialRequests || []);
  renderCredentialDecided(credentialRequests || []);
  renderCredentials(credentials || []);
}

// Sandboxes goversbx refuses to serve until the human fixes something on the host: a registration
// attached to a foreign sandbox, or a sandbox in dynamic MCP mode.
function renderSandboxProblems(problems) {
  const section = document.querySelector('#sandbox-problems');
  section.hidden = problems.length === 0;
  document.querySelector('#sandbox-problems-list').innerHTML = problems.map(p => `
    <li>
      <strong>${escapeHtml(p.sandbox)}</strong>${p.holder ? ` &larr; held by <strong>${escapeHtml(p.holder)}</strong>` : ''}:
      ${escapeHtml(p.message)}
      ${p.fix ? `<br>On the host: <code>${escapeHtml(p.fix)}</code>` : ''}
    </li>`).join('');
}

async function fetchJson(path) {
  try {
    const response = await fetch(path, { headers: authHeaders() });
    if (response.status === 401) {
      showAuthWarning();
      return null;
    }
    return response.ok ? response.json() : null;
  } catch (e) {
    return null;
  }
}

async function errorMessage(response) {
  try {
    const body = await response.json();
    if (body && body.error) return body.error;
    if (body && body.problem) return body.problem;
  } catch (_) {
    // not JSON
  }
  return `HTTP ${response.status}`;
}

// --- Credential requests --------------------------------------------------------------------

const MINUTE_MS = 60 * 1000;
const HOUR_MS = 60 * MINUTE_MS;
// The daemon accepts an expiry between now + 1 minute and now + 7 days; the field stays a little
// inside that range because a datetime-local value has minute precision.
const MIN_EXPIRY_MS = 2 * MINUTE_MS;
const MAX_EXPIRY_MS = 7 * 24 * HOUR_MS - MINUTE_MS;

// What the operator changed in a pending row (unticked permissions, another expiry, the last
// error), kept across re-renders so a live update or the fallback poll doesn't reset the form.
const credentialDrafts = new Map();

function draftFor(id) {
  if (!credentialDrafts.has(id)) credentialDrafts.set(id, { unchecked: new Set(), expires: null, error: null });
  return credentialDrafts.get(id);
}

function safeUrl(value) {
  try {
    const url = new URL(value);
    return url.protocol === 'https:' || url.protocol === 'http:' ? url.href : null;
  } catch (_) {
    return null;
  }
}

// The resource as the provider described it; the link only for an http(s) URL, everything escaped.
function resourceLink(resource) {
  if (!resource) return '-';
  const url = safeUrl(resource.webUrl);
  const path = escapeHtml(resource.path);
  const link = url
    ? `<a href="${escapeAttr(url)}" target="_blank" rel="noopener noreferrer">${path}</a>`
    : path;
  return `<span class="kind">${escapeHtml(resource.kind)}</span> ${link}`;
}

function sameResource(a, b) {
  return !!a && !!b && a.kind === b.kind && a.id === b.id;
}

// What the sandbox holds now: active and not yet past its expiry (the daemon's tick may lag).
function heldCredential(r) {
  const c = r.current;
  return c && c.state === 'active' && new Date(c.expiresAt).getTime() > Date.now() ? c : null;
}

function toLocalInput(ms) {
  const d = new Date(ms);
  const pad = n => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

// Like the daemon's default, never extending what the sandbox holds: with a held credential its
// current expiry, else the requested hours from the request's creation; inside the field's range.
// A later expiry is the human's explicit choice, marked as extending.
function defaultExpiry(r) {
  const now = Date.now();
  const held = heldCredential(r);
  let end = held
    ? new Date(held.expiresAt).getTime()
    : new Date(r.createdAt).getTime() + r.requestedExpiresInHours * HOUR_MS;
  // decided so late that the requested lifetime is over: the requested hours from now
  if (!held && end < now + MIN_EXPIRY_MS) end = now + r.requestedExpiresInHours * HOUR_MS;
  return Math.min(Math.max(end, now + MIN_EXPIRY_MS), now + MAX_EXPIRY_MS);
}

function chosenExpiry(r) {
  const draft = draftFor(r.id);
  return draft.expires || toLocalInput(defaultExpiry(r));
}

// Approving moves the whole token to the new expiry, so a later one also extends what it holds.
function extendsHeld(r, localValue) {
  const held = heldCredential(r);
  if (!held || !held.scope || held.scope.length === 0) return false;
  return new Date(localValue).getTime() > new Date(held.expiresAt).getTime();
}

function scopeLines(scope) {
  return (scope || [])
    .map(e => `<div class="scope-entry">${resourceLink(e.resource)}: ${e.permissions.map(escapeHtml).join(', ')}</div>`)
    .join('');
}

// The token the sandbox ends up with: what it holds now, plus each requested addition as a
// checkbox marked "new" with the provider's description.
function resultingToken(r) {
  const draft = draftFor(r.id);
  const held = heldCredential(r);
  const scope = held ? held.scope : [];
  const target = scope.find(e => sameResource(e.resource, r.resource));
  const heldOnTarget = new Set(target ? target.permissions : []);
  const requestedNames = new Set((r.requested || []).map(p => p.name));

  const others = scopeLines(scope.filter(e => !sameResource(e.resource, r.resource)));
  const items = [];
  for (const name of heldOnTarget) {
    if (!requestedNames.has(name)) items.push(`<li class="held">${escapeHtml(name)} <span class="tag">held</span></li>`);
  }
  for (const p of r.requested || []) {
    const description = p.description ? `<div class="description">${escapeHtml(p.description)}</div>` : '';
    if (heldOnTarget.has(p.name)) {
      items.push(`<li class="held">${escapeHtml(p.name)} <span class="tag">held</span>${description}</li>`);
    } else {
      const checked = draft.unchecked.has(p.name) ? '' : 'checked';
      items.push(`<li class="new"><label><input type="checkbox" class="credential-permission"
        data-id="${escapeAttr(r.id)}" data-name="${escapeAttr(p.name)}" ${checked}>
        ${escapeHtml(p.name)} <span class="tag tag-new">new</span></label>${description}</li>`);
    }
  }
  return `${others}<div class="scope-entry">${resourceLink(r.resource)}<ul class="permissions">${items.join('')}</ul></div>`;
}

function newPermissions(r) {
  const held = heldCredential(r);
  const target = held ? held.scope.find(e => sameResource(e.resource, r.resource)) : null;
  const heldOnTarget = new Set(target ? target.permissions : []);
  return (r.requested || []).map(p => p.name).filter(name => !heldOnTarget.has(name));
}

function approveDisabled(r) {
  const additions = newPermissions(r);
  const draft = draftFor(r.id);
  return additions.length > 0 && additions.every(name => draft.unchecked.has(name));
}

function renderCredentialPending(requests) {
  const tbody = document.querySelector('#credential-pending-table tbody');
  const pending = requests.filter(r => r.status === 'PENDING');
  document.querySelector('#credential-pending-empty').hidden = pending.length > 0;
  for (const id of credentialDrafts.keys()) {
    if (!pending.some(r => r.id === id)) credentialDrafts.delete(id);
  }
  if (editingCredentialExpiry(pending)) return;

  tbody.innerHTML = '';
  for (const r of pending) {
    const draft = draftFor(r.id);
    const expiry = chosenExpiry(r);
    const held = heldCredential(r);
    const error = draft.error || r.failure;
    const tr = document.createElement('tr');
    tr.id = `request-${r.id}`;
    tr.classList.toggle('highlight', location.hash === `#request-${r.id}`);
    tr.innerHTML = `
      <td>${escapeHtml(r.sandbox)}</td>
      <td>${escapeHtml(r.provider)}<br>${resourceLink(r.resource)}</td>
      <td>${escapeHtml(r.reason || '')}<div class="hint">${formatTime(r.createdAt)}</div></td>
      <td>${resultingToken(r)}</td>
      <td>
        <input type="datetime-local" class="credential-expiry" data-id="${escapeAttr(r.id)}"
          value="${escapeAttr(expiry)}" min="${toLocalInput(Date.now() + MIN_EXPIRY_MS)}"
          max="${toLocalInput(Date.now() + MAX_EXPIRY_MS)}">
        <div class="hint">asked for ${escapeHtml(String(r.requestedExpiresInHours))} h</div>
        <div class="extends" ${extendsHeld(r, expiry) ? '' : 'hidden'}>
          also extends what it already holds (now until ${held ? formatTime(held.expiresAt) : '-'})</div>
      </td>
      <td>
        <button class="approve" data-id="${escapeAttr(r.id)}" data-action="approve" ${approveDisabled(r) ? 'disabled' : ''}>Approve</button>
        <button class="deny" data-id="${escapeAttr(r.id)}" data-action="deny">Deny</button>
        <div class="error" ${error ? '' : 'hidden'}>${escapeHtml(error || '')}</div>
      </td>
    `;
    tbody.appendChild(tr);

    tr.querySelectorAll('.credential-permission').forEach(box => {
      box.addEventListener('change', () => {
        if (box.checked) draft.unchecked.delete(box.dataset.name);
        else draft.unchecked.add(box.dataset.name);
        tr.querySelector('button.approve').disabled = approveDisabled(r);
      });
    });
    const expiryInput = tr.querySelector('.credential-expiry');
    expiryInput.addEventListener('change', () => {
      draft.expires = expiryInput.value || null;
      tr.querySelector('.extends').hidden = !extendsHeld(r, chosenExpiry(r));
    });
    tr.querySelector('button.approve').addEventListener('click', () => {
      const permissions = (r.requested || []).map(p => p.name).filter(name => !draft.unchecked.has(name));
      decideCredential(r.id, 'approve', {
        permissions,
        expiresAt: new Date(chosenExpiry(r)).toISOString(),
      });
    });
    tr.querySelector('button.deny').addEventListener('click', () => decideCredential(r.id, 'deny', {}));
  }
}

async function decideCredential(id, action, body) {
  const draft = draftFor(id);
  draft.error = null;
  try {
    const response = await fetch(`/api/credential-requests/${encodeURIComponent(id)}/${action}`, {
      method: 'POST',
      headers: authHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify(Object.assign({ decidedBy: 'web-ui' }, body)),
    });
    // 409: decided elsewhere first - the refresh shows the outcome.
    if (!response.ok && response.status !== 409) {
      draft.error = `Could not ${action}: ${await errorMessage(response)}`;
    }
  } catch (e) {
    draft.error = `Could not ${action}: daemon not reachable`;
  }
  await refresh();
}

function renderCredentialDecided(requests) {
  const tbody = document.querySelector('#credential-decided-table tbody');
  const decided = requests.filter(r => r.status !== 'PENDING');
  document.querySelector('#credential-decided-empty').hidden = decided.length > 0;

  tbody.innerHTML = '';
  for (const r of decided) {
    const approved = r.status === 'APPROVED';
    const granted = r.granted || [];
    const leftOut = (r.requested || []).map(p => p.name).filter(name => !granted.includes(name));
    const grantedCell = approved
      ? escapeHtml(granted.join(', ') || '-') + (leftOut.length ? `<div class="hint">left out: ${escapeHtml(leftOut.join(', '))}</div>` : '')
      : '-';
    const token = approved
      ? (r.current ? `#${escapeHtml(String(r.current.tokenId))} (generation ${escapeHtml(String(r.current.generation))})<br>` : '')
        + `until ${formatTime(r.grantedExpiresAt)}`
      : '-';
    const tr = document.createElement('tr');
    tr.innerHTML = `
      <td>${escapeHtml(r.sandbox)}</td>
      <td>${escapeHtml(r.provider)}<br>${resourceLink(r.resource)}</td>
      <td>${escapeHtml(r.reason || '')}</td>
      <td><span class="status status-${escapeAttr(r.status)}">${escapeHtml(r.status)}</span></td>
      <td>${grantedCell}</td>
      <td>${formatTime(r.decidedAt)}${r.decidedBy ? `<div class="hint">by ${escapeHtml(r.decidedBy)}</div>` : ''}</td>
      <td>${token}</td>
    `;
    tbody.appendChild(tr);
  }
}

function renderCredentials(credentials) {
  const tbody = document.querySelector('#credentials-table tbody');
  const active = credentials.filter(c => c.state === 'active');
  document.querySelector('#credentials-empty').hidden = active.length > 0;

  tbody.innerHTML = '';
  for (const c of active) {
    const tr = document.createElement('tr');
    tr.innerHTML = `
      <td>${escapeHtml(c.sandbox)}</td>
      <td>${escapeHtml(c.provider)}${c.instanceHost ? ` (${escapeHtml(c.instanceHost)})` : ''}</td>
      <td>${scopeLines(c.scope)}</td>
      <td>${formatTime(c.expiresAt)}</td>
      <td>${escapeHtml(String(c.tokenId))}</td>
      <td>${escapeHtml(String(c.generation))}</td>
    `;
    tbody.appendChild(tr);
  }
}

// --- GitLab setup (shown only while no usable token source exists) ---------------------------

async function loadProviderSetup() {
  const status = await fetchJson('/api/providers/gitlab');
  if (status) showProviderSetup(status);
}

function showProviderSetup(status) {
  const box = document.querySelector('#gitlab-setup');
  box.hidden = !!status.usable;
  if (status.usable) return;
  document.querySelector('#gitlab-setup-problem').textContent = status.problem || 'no usable GitLab token';
  const url = document.querySelector('#gitlab-setup-url');
  if (status.url && !url.dataset.touched) url.value = status.url;
}

async function submitProviderSetup(event) {
  event.preventDefault();
  const result = document.querySelector('#gitlab-setup-result');
  result.className = '';
  result.textContent = 'Checking...';
  try {
    const response = await fetch('/api/providers/gitlab', {
      method: 'POST',
      headers: authHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify({
        url: document.querySelector('#gitlab-setup-url').value.trim(),
        tokenCommand: document.querySelector('#gitlab-setup-command').value.trim(),
      }),
    });
    if (response.ok) {
      const status = await response.json();
      result.className = 'ok';
      result.textContent = `Works${status.user ? ' as ' + status.user : ''} - saved.`;
      setTimeout(() => showProviderSetup(status), 3000);
    } else {
      result.className = 'error';
      result.textContent = await errorMessage(response);
    }
  } catch (e) {
    result.className = 'error';
    result.textContent = 'daemon not reachable';
  }
}

// --- Notifications --------------------------------------------------------------------------

function notificationsGranted() {
  return 'Notification' in window && Notification.permission === 'granted';
}

function updateNotificationControls() {
  const button = document.querySelector('#notify-button');
  const state = document.querySelector('#notify-state');
  if (!('Notification' in window)) {
    button.hidden = true;
    state.textContent = 'This browser does not support notifications.';
  } else if (Notification.permission === 'granted') {
    button.hidden = true;
    state.textContent = 'Notifications are on - you can approve or deny right from a notification.';
  } else if (Notification.permission === 'denied') {
    button.hidden = true;
    state.textContent = 'Notifications are blocked for this page - allow them in the browser\'s site settings.';
  } else {
    button.hidden = false;
    state.textContent = 'Get a notification for every new request.';
  }
}

async function enableNotifications() {
  // Firefox only grants this from a user gesture, hence the button.
  await Notification.requestPermission();
  updateNotificationControls();
}

function notifyCreated(r) {
  return notify(`${r.sandboxName} wants ${r.host}`, r.reason || 'No reason given.', r.id, 'network');
}

function notifyCredentialCreated(r) {
  const resource = r.resource ? `${r.resource.kind} ${r.resource.path}` : '';
  const permissions = (r.requested || []).map(p => p.name).join(', ');
  return notify(`${r.sandbox} wants ${r.provider} ${resource}`,
    `${permissions}${r.reason ? ' - ' + r.reason : ''}`, r.id, 'credential');
}

// `kind` tells the service worker which routes the Approve/Deny buttons call.
async function notify(title, body, id, kind) {
  if (!notificationsGranted()) return;
  const options = {
    body,
    tag: id,
    requireInteraction: true,
    data: { id, kind, token: TOKEN },
  };
  try {
    if (swRegistration) {
      await swRegistration.showNotification(title, {
        ...options,
        actions: [
          { action: 'approve', title: 'Approve' },
          { action: 'deny', title: 'Deny' },
        ],
      });
    } else {
      // No service worker: a plain notification without buttons that opens the request.
      const notification = new Notification(title, options);
      notification.onclick = () => {
        window.focus();
        showRequest(id);
      };
    }
  } catch (e) {
    // E.g. the OS doesn't let the browser show notifications (macOS: System Settings > Notifications).
    console.warn('goversbx: could not show a notification', e);
    document.querySelector('#notify-state').textContent =
      'Could not show a notification - check that your OS allows this browser to send notifications.';
  }
}

async function closeNotification(id) {
  if (!swRegistration) return;
  const open = await swRegistration.getNotifications({ tag: id });
  open.forEach(n => n.close());
}

function showRequest(id) {
  location.hash = `request-${id}`;
  refresh().then(() => {
    const row = document.getElementById(`request-${id}`);
    if (row) row.scrollIntoView({ block: 'center' });
  });
}

async function registerServiceWorker() {
  if (!('serviceWorker' in navigator)) return;
  try {
    await navigator.serviceWorker.register('/sw.js');
    swRegistration = await navigator.serviceWorker.ready;
    navigator.serviceWorker.addEventListener('message', event => {
      if (event.data && event.data.type === 'show-request') showRequest(event.data.id);
    });
  } catch (e) {
    console.warn('goversbx: service worker unavailable, notifications without buttons', e);
  }
}

// --- Live updates ---------------------------------------------------------------------------

function connectEvents() {
  const live = document.querySelector('#live-state');
  // EventSource can't set headers, so the token (if any) goes in the query string.
  const events = new EventSource('/api/events' + (TOKEN ? '?token=' + encodeURIComponent(TOKEN) : ''));
  events.addEventListener('ready', () => {
    live.textContent = 'live';
    live.className = 'live live-on';
    refresh();
  });
  events.addEventListener('created', event => {
    const request = JSON.parse(event.data);
    notifyCreated(request);
    refresh();
  });
  events.addEventListener('decided', event => {
    const request = JSON.parse(event.data);
    closeNotification(request.id);
    refresh();
  });
  events.addEventListener('credential-created', event => {
    const request = JSON.parse(event.data);
    notifyCredentialCreated(request);
    refresh();
  });
  events.addEventListener('credential-decided', event => {
    const request = JSON.parse(event.data);
    closeNotification(request.id);
    refresh();
  });
  events.addEventListener('credential-changed', () => refresh());
  // EventSource reconnects by itself.
  events.onerror = () => {
    live.textContent = 'reconnecting...';
    live.className = 'live live-off';
  };
}

document.querySelector('#notify-button').addEventListener('click', enableNotifications);
document.querySelector('#gitlab-setup-form').addEventListener('submit', submitProviderSetup);
document.querySelector('#gitlab-setup-url').addEventListener('input', event => {
  event.target.dataset.touched = 'true';
});
window.addEventListener('hashchange', refresh);
updateNotificationControls();
registerServiceWorker();
connectEvents();
loadProviderSetup();
refresh();
setInterval(refresh, FALLBACK_POLL_MS);
