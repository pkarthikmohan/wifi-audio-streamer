const cacheName = 'wifi-browser-' + self.registration.scope + '-6';
const files = ['./','index.html','guide.html','app.js','android.js','vendor.js','style.css','192.png','512.png','app.webmanifest'];
// Refresh versioned assets without changing URLs used by the offline player and Android.
self.oninstall = event => event.waitUntil((async () => {
    const cache = await caches.open(cacheName);
    await Promise.all(files.map(async file => {
        const url = new URL(file, self.registration.scope);
        url.searchParams.set('build', '6');
        const response = await fetch(url, {cache: 'reload'});
        if (!response.ok) throw new Error('Cannot cache ' + file);
        await cache.put(file, response);
    }));
    await self.skipWaiting();
})());
self.onactivate = event => event.waitUntil(caches.keys().then(names => Promise.all(names
    .filter(name => name.startsWith('wifi-browser-' + self.registration.scope + '-') && name !== cacheName)
    .map(name => caches.delete(name)))));
self.onfetch = event => {
    if (event.request.method !== 'GET' || !files.some(file => new URL(file,self.registration.scope).href === event.request.url)) return;
    event.respondWith(caches.open(cacheName).then(async cache => (await cache.match(event.request)) || fetch(event.request)));
};

