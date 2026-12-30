const version = 'wifi-audio-2.1.0';
const shell = ['/', '/index.html', '/player.js', '/manifest.webmanifest', '/192.png', '/512.png'];
self.addEventListener('install', event => {
    event.waitUntil(caches.open(version).then(cache => cache.addAll(shell)));
});
self.addEventListener('activate', event => {
    event.waitUntil(caches.keys().then(keys => Promise.all(keys
        .filter(key => key.startsWith('wifi-audio-') && key !== version)
        .map(key => caches.delete(key)))));
});
self.addEventListener('fetch', event => {
    const url = new URL(event.request.url);
    if (event.request.method !== 'GET' || url.origin !== self.location.origin ||
        !shell.includes(url.pathname)) return;
    event.respondWith(caches.open(version).then(async cache =>
        (await cache.match(url.pathname)) || fetch(event.request)));
});
