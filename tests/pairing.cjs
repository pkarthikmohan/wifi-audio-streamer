// Run with Node and Playwright. Simulated signaling only, no UDP packets leave the test.
const {chromium} = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

async function endpoint(browser, nativeRole) {
    const page = await browser.newPage({viewport:{width:375,height:780}});
    page.setDefaultTimeout(12000);
    await page.route('https://test.invalid/**', route => {
        const name = path.basename(new URL(route.request().url()).pathname);
        return route.fulfill({path:path.join(__dirname,'../docs',name)});
    });
    await page.addInitScript(role => {
        if (role) {
            const pcm = btoa('\x00\x40\x00\xc0'.repeat(662));
            window.WifiNative = {
                readAudio: () => pcm, end: () => window.ended = true,
                scanCode: () => window.receivePairCode(window.scanValue)
            };
            const start = AudioBufferSourceNode.prototype.start;
            AudioBufferSourceNode.prototype.start = function(...args) {
                window.samples = [this.buffer.sampleRate,this.buffer.getChannelData(0)[0],
                    this.buffer.getChannelData(1)[0]];
                return start.apply(this,args);
            };
        }
        const desc = Object.getOwnPropertyDescriptor(RTCPeerConnection.prototype,'localDescription').get;
        Object.defineProperty(RTCPeerConnection.prototype,'localDescription',{get() {
            const orig = desc.call(this);
            if (!orig) return orig;
            const sdp = orig.sdp.replace(/^a=candidate:.*\r\n/gm,'');
            return {sdp:sdp.replace('a=mid:0','a=candidate:1 1 udp 2122260223 192.0.2.1 45000 typ host\r\na=mid:0')};
        }});
        const remote = RTCPeerConnection.prototype.setRemoteDescription;
        RTCPeerConnection.prototype.setRemoteDescription = function(d) {
            d.sdp = d.sdp.replace(/^a=candidate:.*\r\n/gm,'');
            return remote.call(this,d);
        };
    },nativeRole);
    await page.goto('https://test.invalid/index.html' + (nativeRole ? '#android-'+nativeRole : ''));
    return page;
}

async function exchange(from,to,native,tag) {
    await from.waitForSelector('#out');
    const code = await from.inputValue('#output');
    assert(code.startsWith(tag));
    const qr = await from.evaluate(async () => {
        const c = document.querySelector('#qr');
        const {decode} = await import('./vendor.js');
        return decode(c.getContext('2d').getImageData(0,0,c.width,c.height).data,c.width,c.height)?.data;
    });
    assert.equal(qr,code);
    if (native) {
        await to.evaluate(s => window.scanValue = s,code);
        await to.click('#scan');
        assert.equal(await to.inputValue('#input'),code);
    } else await to.fill('#input',code);
    await to.click('#accept');
}

(async () => {
    const browser = await chromium.launch({
        executablePath:process.env.CHROMIUM || '/usr/bin/chromium',
        args:['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream']
    });
    try {
        for (const sending of [true,false]) {
            const host = await endpoint(browser,sending ? 'host' : null);
            const listener = await endpoint(browser,sending ? null : 'listen');
            if (sending) await listener.click('#listen');
            else await host.check('#mic');
            await host.click('#start');
            await exchange(host,listener,!sending,'WA1.');
            await exchange(listener,host,sending,'WA2.');
            await host.waitForFunction(() => document.querySelector('#instruction').textContent === 'Connecting…');
            if (sending) {
                await host.waitForFunction(() => window.samples);
                assert.deepEqual(await host.evaluate(() => window.samples),[44100,.5,-.5]);
            }
            const native = sending ? host : listener;
            await native.click('#stop');
            assert(await native.evaluate(() => window.ended));
            console.log(sending ? 'Android to PWA signaling and PCM passed' : 'PWA to Android signaling passed');
            await host.close();
            await listener.close();
        }
    } finally { await browser.close(); }
})();
