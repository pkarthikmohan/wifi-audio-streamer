import {androidSource} from './android.js';
import {toCanvas,decode,zlibSync,unzlibSync,strToU8,strFromU8} from './vendor.js';

const $ = id => document.getElementById(id);
const audio = document.querySelector('audio');
const dialog = document.querySelector('dialog');
const video = document.querySelector('video');
const status = message => $('status').textContent = message;
const bridge = window.WifiNative;
let capture;
const micOnly = !navigator.mediaDevices?.getDisplayMedia;
if (micOnly) {
    $('tabOption').hidden = true;
    $('mic').checked = true;
    $('intro').textContent = 'This browser supports microphone hosting only.';
}
let hosting = true, peer, stream, ctx, analyser, started, installPrompt, generation = 0;
let link, camera;
function releaseCamera() {
    camera?.getTracks().forEach(t => t.stop());
    camera = video.srcObject = null;
}
dialog.onclose = releaseCamera;
$('close').onclick = () => dialog.close();
function popup(message, scan = false) {
    video.hidden = !scan;
    $('notice').textContent = message;
    dialog.showModal();
}
window.addEventListener('beforeinstallprompt', event => {
    event.preventDefault();
    installPrompt = event;
});
$('install').onclick = async () => {
    if (!installPrompt) return popup('In Chrome or Edge, use Install in the address bar or browser menu. In Safari, use Add to Dock on Mac or Share → Add to Home Screen on iPhone and iPad. If unavailable, keep using this tab.');
    await installPrompt.prompt();
    installPrompt = null;
};
if (matchMedia('(display-mode: standalone)').matches || navigator.standalone) $('install').hidden = true;
window.addEventListener('appinstalled', () => $('install').hidden = true);
if (!bridge && 'serviceWorker' in navigator) navigator.serviceWorker.register('./sw.js').catch(() => status('Offline support unavailable.'));

function reset(host = hosting) {
    generation++;
    capture?.close();
    capture = null;
    hosting = host;
    const old = peer;
    peer = null;
    link?.close();
    link = null;
    old?.close();
    stream?.getTracks().forEach(t => t.stop());
    stream = audio.srcObject = null;
    ctx?.close();
    ctx = analyser = started = null;
    $('host').setAttribute('aria-pressed',String(host));
    $('listen').setAttribute('aria-pressed',String(!host));
    $('host').disabled = $('listen').disabled = $('start').disabled = $('accept').disabled = false;
    $('sources').hidden = !host;
    $('pair').hidden = host;
    $('entry').hidden = false;
    $('out').hidden = $('stop').hidden = $('live').hidden = $('output').hidden = true;
    $('instruction').textContent = 'Join a host';
    $('hint').textContent = 'Scan the invitation on the host or paste its code here.';
    $('input').value = $('output').value = '';
    $('mute').textContent = 'Mute source';
    $('headline').textContent = host ? 'Send audio.' : 'Listen here.';
    $('intro').textContent = host && micOnly ? 'Microphone hosting only in this browser.' : 'Share sound with another device on your Wi-Fi.';
    $('signal').textContent = '●  STANDBY';
    if (bridge) {
        $('intro').textContent = 'Pair with the WiFi Audio web app. Keep this screen open.';
        $('stop').hidden = false;
        $('host').disabled = $('listen').disabled = true;
    }
    status('');
}
$('host').onclick = () => reset(true);
$('listen').onclick = () => reset(false);
$('stop').onclick = () => { reset(); bridge?.end(); };
window.addEventListener('pagehide', () => reset());

function monitor(media) {
    if (!ctx) return;
    analyser = ctx.createAnalyser();
    analyser.fftSize = 256;
    ctx.createMediaStreamSource(media).connect(analyser);
}
function prepare() {
    $('host').disabled = $('listen').disabled = true;
    $('stop').hidden = false;
    $('signal').textContent = '●  PAIRING';
    const Audio = window.AudioContext || window.webkitAudioContext;
    if (Audio) {
        ctx = new Audio();
        ctx.resume().catch(() => {});
    }
    const pc = peer = new RTCPeerConnection({iceServers:[]});
    function watch(channel) {
        link = channel;
        channel.onclose = () => {
            if (peer === pc) { reset(); bridge?.end(); status('The other device ended the session.'); }
        };
    }
    if (hosting) watch(pc.createDataChannel('session'));
    else pc.ondatachannel = event => { if (peer === pc) watch(event.channel); };
    pc.ontrack = event => {
        if (pc !== peer || hosting || event.track.kind !== 'audio') return;
        stream = new MediaStream([event.track]);
        monitor(stream);
        audio.srcObject = stream;
        audio.play().catch(() => { if (peer === pc) status('Press play to hear the stream.'); });
    };
    pc.onconnectionstatechange = () => {
        if (peer !== pc) return;
        if (pc.connectionState === 'connected') {
            $('live').hidden = false;
            $('pair').hidden = true;
            $('signal').textContent = '●  LIVE';
            $('headline').textContent = hosting ? 'On air.' : 'Listening.';
            $('intro').textContent = 'Direct, encrypted audio over WebRTC.';
            $('liveTitle').textContent = hosting ? 'Listener connected' : 'Audio from host';
            $('mute').hidden = !hosting;
            audio.hidden = hosting;
            started ||= Date.now();
            status(!hosting && audio.paused ? 'Press play to hear the stream.' : '');
        } else if (pc.connectionState === 'failed') {
            reset();
            status('Connection failed. Check that both devices can reach each other on this Wi-Fi and pair again.');
        } else if (pc.connectionState === 'disconnected') status('Connection interrupted…');
    };
    return pc;
}
async function encode(pc) {
    await pc.setLocalDescription(hosting ? await pc.createOffer() : await pc.createAnswer());
    if (pc.iceGatheringState !== 'complete') await new Promise(resolve => {
        const timeout = setTimeout(resolve,5000);
        pc.onicegatheringstatechange = () => {
            if (pc.iceGatheringState === 'complete') { clearTimeout(timeout); resolve(); }
        };
    });
    if (pc !== peer) return;
    const sdp = pc.localDescription.sdp;
    if (!sdp.includes('a=candidate:')) throw new Error('No local network candidates. Check local network permissions.');
    const code = (hosting ? 'WA1.' : 'WA2.') + btoa(String.fromCharCode(...zlibSync(strToU8(sdp))));
    $('output').value = code;
    $("pair").hidden = false;
    $('sources').hidden = true;
    $('out').hidden = false;
    $('entry').hidden = !hosting;
    $('input').value = '';
    $('instruction').textContent = hosting ? 'Pair a listener' : 'Send your reply';
    $('hint').textContent = hosting ? 'Have the listener scan this invitation. Then scan or paste their reply below.' : 'Scan this reply on the host or copy it back. Keep this window open.';
    $('qr').hidden = false;
    try { await toCanvas($('qr'),code,{errorCorrectionLevel:'L',width:720,margin:4}); }
    catch { $('qr').hidden = true; $('output').hidden = false; }
    if (pc === peer) status('');
}
$('start').onclick = async () => {
    const epoch = generation;
    $('start').disabled = true;
    try {
        const pc = prepare();
        if (bridge) {
            await ctx.resume();
            if (epoch !== generation) return;
            capture = androidSource(ctx,bridge);
        }
        const source = bridge ? capture.stream : $('mic').checked
            ? await navigator.mediaDevices.getUserMedia({audio:true})
            : await navigator.mediaDevices.getDisplayMedia({audio:true,video:true,systemAudio:'include'});
        if (epoch !== generation) { source.getTracks().forEach(t => t.stop()); return; }
        stream = source;
        const track = source.getAudioTracks()[0];
        if (!track) throw new Error('No audio selected. Share a browser tab with audio enabled, or choose microphone.');
        track.onended = () => { if (pc === peer) reset(); };
        pc.addTrack(track,new MediaStream([track]));
        monitor(stream);
        status('Preparing your invitation…');
        await encode(pc);
    } catch (error) {
        if (epoch === generation) { reset(); status(error.message); }
    }
};
$('accept').onclick = async () => {
    const epoch = generation;
    const value = $('input').value.trim();
    if (!value.startsWith(hosting ? 'WA2.' : 'WA1.') || value.length > 16000)
        return status(hosting ? 'Paste the listener’s reply code.' : 'Paste the host’s invitation code.');
    $('accept').disabled = true;
    try {
        const compressed = Uint8Array.from(atob(value.slice(4)), c => c.charCodeAt(0));
        const sdp = strFromU8(unzlibSync(compressed,{out:new Uint8Array(65536)}));
        if (!sdp.startsWith('v=0') || !sdp.includes('m=audio ') || sdp.includes('m=video ')) throw Error();
        const pc = hosting ? peer : prepare();
        await pc.setRemoteDescription({type:hosting ? 'answer' : 'offer',sdp});
        if (peer !== pc) return;
        if (!hosting) await encode(pc);
        else { $('entry').hidden = $('out').hidden = true; $('instruction').textContent = 'Connecting…'; $('hint').textContent = 'Keep both devices on the same Wi-Fi.'; }
    } catch (error) {
        if (epoch !== generation) return;
        if (!hosting) reset();
        $('accept').disabled = false;
        status('Pairing failed. Use a fresh code from the other device.');
    }
};
$('mute').onclick = () => {
    const t = stream.getAudioTracks()[0];
    t.enabled = !t.enabled;
    $('mute').textContent = t.enabled ? 'Mute source' : 'Unmute source';
};
$('copy').onclick = async () => {
    try { await navigator.clipboard.writeText($('output').value); status('Copied. Share privately with your other device.'); }
    catch { $('output').hidden = false; $('output').select(); status('Copy the selected text.'); }
};
$('scan').onclick = async () => {
    if (bridge) return bridge.scanCode();
    popup('Point the camera at the other device’s code.',true);
    try {
        const media = await navigator.mediaDevices.getUserMedia({video:{facingMode:{ideal:'environment'},width:{ideal:1280}}});
        if (!dialog.open) { media.getTracks().forEach(t => t.stop()); return; }
        camera = video.srcObject = media;
        await video.play();
        const canvas = document.createElement('canvas');
        const draw = canvas.getContext('2d',{willReadFrequently:true});
        canvas.width = video.videoWidth;
        canvas.height = video.videoHeight;
        function read() {
            if (!dialog.open || media !== camera) return;
            draw.drawImage(video,0,0);
            const frame = draw.getImageData(0,0,canvas.width,canvas.height);
            const result = decode(frame.data,frame.width,frame.height,{inversionAttempts:'dontInvert'});
            if (!result) return setTimeout(read,200);
            $('input').value = result.data;
            dialog.close();
            status('Code scanned. Tap Continue to pair.');
        }
        read();
    } catch { dialog.close(); status('Camera unavailable. Paste a pairing code instead.'); }
};
if (bridge) {
    $('install').hidden = true;
    document.querySelector('nav').hidden = true;
    document.querySelectorAll('#sources label').forEach(label => label.hidden = true);
    document.querySelector('#sources h2').textContent = 'Android audio';
    window.receivePairCode = code => {
        $('input').value = code;
        status('Code scanned. Tap Continue to pair.');
    };
    reset(location.hash === '#android-host');
}
const canvas = $('wave'), pen = canvas.getContext('2d');
const bins = new Uint8Array(128);
function draw() {
    pen.clearRect(0,0,880,420);
    analyser?.getByteFrequencyData(bins);
    for (let i=0;i<73;i++) {
        const x = (i-36)/36;
        const energy = analyser ? bins[Math.abs(i-36)]/255 : (0.35+0.65*Math.sin(i*.47)**2)*Math.exp(-3*x*x);
        const h = 7 + 320*energy;
        pen.fillStyle = i<37 ? '#6ae8c1' : '#b5a6ff';
        pen.beginPath();
        pen.roundRect(i*12,210-h/2,7,h,4);
        pen.fill();
    }
    const seconds = started ? Math.floor((Date.now()-started)/1000) : 0;
    document.querySelector('time').textContent = [Math.floor(seconds/60),seconds%60].map(n=>String(n).padStart(2,'0')).join(':');
}
draw();
setInterval(()=>{if (!document.hidden) draw();},50);
