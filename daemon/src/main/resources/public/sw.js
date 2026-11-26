// Service worker for the admin UI: owns the request notifications (network and credential
// requests), so their Approve/Deny buttons work even when the tab is in the background.
// Notifications are tagged with the request id; the page closes them again when a request is
// decided elsewhere. A credential approved from a notification gets what was requested with the
// daemon's default expiry, which never extends what the sandbox already holds; when no such
// default exists the daemon answers 409 "decide-in-dashboard" and the notification says so.

self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', event => event.waitUntil(self.clients.claim()));

self.addEventListener('notificationclick', event => {
  const data = event.notification.data || {};
  const id = data.id;
  event.notification.close();
  if (!id) return;

  if (event.action === 'approve' || event.action === 'deny') {
    event.waitUntil(decide(id, data.kind, event.action, data.token));
  } else {
    event.waitUntil(showRequest(id));
  }
});

async function decide(id, kind, action, token) {
  const base = kind === 'credential' ? '/api/credential-requests' : '/api/requests';
  try {
    const headers = { 'Content-Type': 'application/json' };
    if (token) headers['Authorization'] = 'Bearer ' + token;
    const response = await fetch(`${base}/${id}/${action}`, {
      method: 'POST',
      headers,
      body: JSON.stringify({ decidedBy: 'notification' }),
    });
    if (response.ok) return;
    if (response.status === 409) {
      const body = await json(response);
      // Otherwise 409 means someone decided it first - nothing to report.
      if (body && body.code === 'decide-in-dashboard') await failed(id, action, body.error || 'decide in the dashboard');
      return;
    }
    await failed(id, action, await reason(response));
  } catch (e) {
    await failed(id, action, 'daemon not reachable');
  }
}

async function json(response) {
  try {
    return await response.json();
  } catch (_) {
    return null; // not JSON
  }
}

async function reason(response) {
  const body = await json(response);
  if (body && body.error) return body.error;
  return `HTTP ${response.status}`;
}

function failed(id, action, why) {
  return self.registration.showNotification(`goversbx: could not ${action} the request`, {
    body: `${why} - open the admin UI to decide.`,
    tag: `${id}-error`,
    data: { id },
  });
}

async function showRequest(id) {
  const windows = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
  for (const client of windows) {
    if (new URL(client.url).origin === self.location.origin) {
      client.postMessage({ type: 'show-request', id });
      return client.focus();
    }
  }
  return self.clients.openWindow(`/#request-${id}`);
}
