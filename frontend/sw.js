// Vite supplies the public files for this build. Never cache API requests.
self.addEventListener("install", event => {
  event.waitUntil(caches.open(shell.name).then(cache => cache.addAll(shell.urls)));
});
self.addEventListener("activate", event => {
  event.waitUntil(caches.keys().then(keys => Promise.all(keys
    .filter(key => key.startsWith("taskgrid-") && key !== shell.name)
    .map(key => caches.delete(key)))));
});
self.addEventListener("fetch", event => {
  const url = new URL(event.request.url);
  if (event.request.method !== "GET" || url.origin !== location.origin ||
      url.search || !shell.urls.includes(url.pathname)) return;
  event.respondWith(caches.match(event.request, {cacheName: shell.name})
    .then(hit => hit || fetch(event.request)));
});
