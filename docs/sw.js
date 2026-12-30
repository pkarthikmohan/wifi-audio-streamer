const cacheName = 'wifi-browser-' + self.registration.scope + '-4';
const files = ['./','index.html','app.js','android.js','vendor.js','style.css','192.png','512.png','app.webmanifest'];
self.oninstall = event => event.waitUntil(caches.open(cacheName).then(cache => cache.addAll(files)));
self.onactivate = event => event.waitUntil(caches.keys().then(names => Promise.all(names
    .filter(name => name.startsWith('wifi-browser-' + self.registration.scope + '-') && name !== cacheName)
    .map(name => caches.delete(name)))));
self.onfetch = event => {
    if (event.request.method !== 'GET' || !files.some(file => new URL(file,self.registration.scope).href === event.request.url)) return;
    event.respondWith(caches.open(cacheName).then(async cache => (await cache.match(event.request)) || fetch(event.request)));
};
