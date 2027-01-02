/* FridgeTrack offline app-shell + cached GET fallback for core API reads. */
'use strict';

const CACHE_NAME = 'fridgetrack-shell-v1';
const APP_SHELL = ['/', '/styles.css', '/fonts.css', '/app.js', '/manifest.json'];
const OFFLINE_API_PATHS = ['/api/items', '/api/shopping'];
const OFFLINE_RESPONSE = new Response(
  JSON.stringify({ detail: 'Offline — keine Verbindung zum Server' }),
  { status: 503, headers: { 'Content-Type': 'application/json' } }
);

self.addEventListener('install', (event) => {
  event.waitUntil(
    caches.open(CACHE_NAME)
      .then((cache) => cache.addAll(APP_SHELL).catch(() => { /* partial install is fine */ }))
      .then(() => self.skipWaiting())
  );
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((k) => k !== CACHE_NAME).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

function isOfflineApiGet(request) {
  if (request.method !== 'GET') return false;
  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return false;
  return OFFLINE_API_PATHS.includes(url.pathname);
}

async function networkFirstApi(request) {
  try {
    const response = await fetch(request);
    if (response.ok) {
      const cache = await caches.open(CACHE_NAME);
      cache.put(request, response.clone()).catch(() => { /* ignore quota errors */ });
    }
    return response;
  } catch {
    const cached = await caches.match(request);
    return cached || OFFLINE_RESPONSE.clone();
  }
}

async function networkFirstShell(request) {
  try {
    const response = await fetch(request);
    if (response.ok) {
      const cache = await caches.open(CACHE_NAME);
      cache.put(request, response.clone()).catch(() => { /* ignore quota errors */ });
    }
    return response;
  } catch {
    const cached = await caches.match(request, { ignoreSearch: true });
    return cached || Response.error();
  }
}

self.addEventListener('fetch', (event) => {
  const { request } = event;
  if (request.method !== 'GET') return;
  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return;

  if (isOfflineApiGet(request)) {
    event.respondWith(networkFirstApi(request));
    return;
  }
  if (request.mode === 'navigate' || APP_SHELL.includes(url.pathname)) {
    event.respondWith(networkFirstShell(request));
  }
});
