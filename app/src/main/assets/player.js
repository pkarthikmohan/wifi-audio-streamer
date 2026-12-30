
let session = 0;
let reconnectTimer, sleepTimer, screenTimer, gain, bass, treble;
const control = id => document.getElementById(id);
function adjust() {
    const level = Number(control('volume').value) / 100;
    if (!Number.isFinite(level)) return;
    audioEl.volume = level;
    if (gain) {
        gain.gain.value = level;
        bass.gain.value = Number(control('bass').value);
        treble.gain.value = Number(control('treble').value);
    }
}

function showScreen() {
    const img = control('screen');
    clearTimeout(screenTimer);
    img.hidden = !isPlaying || !control('watch').checked;
    if (img.hidden) {
        img.onload = img.onerror = null;
        img.removeAttribute?.('src');
        return;
    }
    img.onload = () => { screenTimer = setTimeout(showScreen, 125); };
    img.onerror = () => { screenTimer = setTimeout(showScreen, 2000); };
    img.src = '/screen.jpg?t=' + Date.now();
}

function scheduleSleep() {
    clearTimeout(sleepTimer);
    const minutes = Number(control('sleep').value);
    if (minutes && isPlaying) sleepTimer = setTimeout(stopAudio, minutes * 60000);
}

let currentMode = 'low';
let isPlaying = false;
let audioCtx = null;
let abortController = null;
let nextStartTime = 0;
const audioEl = document.getElementById('audioEl');

function setMode(mode) {
    if (isPlaying) togglePlay(); // stop before switching
    currentMode = mode;
    if (mode === 'low') control('opus').checked = false;
    document.getElementById('btnLowLatency').className = 'mode-btn' + (mode === 'low' ? ' active' : '');
    document.getElementById('btnStable').className = 'mode-btn' + (mode === 'stable' ? ' active' : '');
    document.getElementById('modeDesc').innerText = mode === 'low'
        ? "Ultra-fast real-time audio (~200ms). Perfect for videos, movies, and sync."
        : "Smooth buffered audio (~2-3s). Ideal for music & weak Wi-Fi without glitches.";
}

async function togglePlay() {
    if (isPlaying) {
        stopAudio();
    } else {
        startAudio();
    }
}

function startAudio(retrying = false) {
    const id = ++session;
    isPlaying = true;
    if (!retrying) scheduleSleep();
    adjust();
    showScreen();
    document.getElementById('btnPlay').innerText = "STOP LISTENING";
    document.getElementById('btnPlay').className = "play-btn stop";
    document.getElementById('statusText').innerText = "Status: Connecting...";

    if (currentMode === 'stable') {
        audioEl.src = (control('opus').checked ? '/opus' : '/stream') + '?t=' + Date.now();
        audioEl.onended = audioEl.onerror = () => disconnected(id);
        audioEl.play().then(() => {
            if (id !== session) return;
            document.getElementById('statusText').innerText = "Status: Playing (Smooth Mode)";
        }).catch(err => {
            disconnected(id);
        });
    } else {
        startLowLatencyStream(id);
    }
}

function stopAudio(retrying = false) {
    clearTimeout(reconnectTimer);
    if (!retrying) clearTimeout(sleepTimer);
    gain = bass = treble = null;
    ++session;
    isPlaying = false;
    showScreen();
    document.getElementById('btnPlay').innerText = "START LISTENING";
    document.getElementById('btnPlay').className = "play-btn";
    document.getElementById('statusText').innerText = "Status: Stopped";

    if (audioEl) {
        audioEl.onended = audioEl.onerror = null;
        audioEl.pause();
        audioEl.removeAttribute('src');
        audioEl.load();
    }
    if (abortController) {
        abortController.abort();
        abortController = null;
    }
    if (audioCtx) {
        audioCtx.close();
        audioCtx = null;
    }
    nextStartTime = 0;
}

async function startLowLatencyStream(id) {
    try {
        audioCtx = new (window.AudioContext || window.webkitAudioContext)({ sampleRate: 44100 });
        if (audioCtx.state === 'suspended') await audioCtx.resume();

        if (id !== session) return;
        if (audioCtx.createGain) {
            gain = audioCtx.createGain();
            bass = audioCtx.createBiquadFilter();
            treble = audioCtx.createBiquadFilter();
            bass.type = 'lowshelf';
            bass.frequency.value = 180;
            treble.type = 'highshelf';
            treble.frequency.value = 4000;
            bass.connect(treble).connect(gain).connect(audioCtx.destination);
            adjust();
        }
        let cushion = 0.04;
        let nextReport = 0;
        abortController = new AbortController();
        const response = await fetch('/stream?t=' + Date.now(), { signal: abortController.signal });
        if (id !== session) return;
        if (!response.ok || !response.body) throw new Error('Stream unavailable');
        const reader = response.body.getReader();
        let headerRemaining = 44;
        let residual = new Uint8Array(0);

        document.getElementById('statusText').innerText = "Status: Streaming (Low Latency)";
        nextStartTime = audioCtx.currentTime + 0.05;

        while (id === session) {
            const { done, value } = await reader.read();
            if (id !== session) return;
            if (done) return disconnected(id);

            // The Android sender always writes a 44-byte stereo WAV header.
            const skip = Math.min(headerRemaining, value.length);
            headerRemaining -= skip;
            if (skip === value.length) continue;
            const data = value.subarray(skip);

            // Combine residual from previous chunk
            const combined = new Uint8Array(residual.length + data.length);
            combined.set(residual);
            combined.set(data, residual.length);

            // 16-bit stereo = 4 bytes per frame
            const numFrames = Math.floor(combined.length / 4);
            if (numFrames === 0) {
                residual = combined;
                continue;
            }

            const playableBytes = numFrames * 4;
            const pcmData = combined.subarray(0, playableBytes);
            residual = combined.slice(playableBytes);

            const int16 = new Int16Array(pcmData.buffer, pcmData.byteOffset, numFrames * 2);
            const audioBuffer = audioCtx.createBuffer(2, numFrames, 44100);
            const left = audioBuffer.getChannelData(0);
            const right = audioBuffer.getChannelData(1);

            for (let i = 0; i < numFrames; i++) {
                left[i]  = int16[i * 2]     / 32768.0;
                right[i] = int16[i * 2 + 1] / 32768.0;
            }

            const source = audioCtx.createBufferSource();
            source.buffer = audioBuffer;
            source.connect(bass || audioCtx.destination);

            if (nextStartTime < audioCtx.currentTime) {
                cushion = Math.min(0.14, cushion + 0.012);
                nextStartTime = audioCtx.currentTime + cushion;
            }
            const queued = nextStartTime - audioCtx.currentTime;
            if (queued > 0.3) continue;
            if (audioCtx.currentTime >= nextReport) {
                control('statusText').innerText = 'Live • ' + Math.round(queued * 1000) + ' ms queued';
                nextReport = audioCtx.currentTime + 1;
                cushion = Math.max(0.025, cushion - 0.002);
            }
            source.start(nextStartTime);
            nextStartTime += audioBuffer.duration;
        }
    } catch (err) {
        disconnected(id);
    }
}

function disconnected(id) {
    if (id !== session) return;
    if (control('retry').checked) {
        stopAudio(true);
        isPlaying = true;
        control('btnPlay').innerText = 'CANCEL RETRY';
        control('statusText').innerText = 'Disconnected. Reconnecting in 3 seconds…';
        reconnectTimer = setTimeout(() => startAudio(true), 3000);
        return;
    }
    stopAudio();
    document.getElementById('statusText').innerText =
        'Disconnected. Check the host and Wi-Fi, then tap Start Listening.';
}

if (!(window.AudioContext || window.webkitAudioContext) ||
    !window.ReadableStream || !window.AbortController || !window.fetch) {
    setMode('stable');
    document.getElementById('btnLowLatency').disabled = true;
}

if (window.isSecureContext && 'serviceWorker' in navigator) {
    navigator.serviceWorker.register('/sw.js').then(() => {
        if (!window.matchMedia('(display-mode: standalone)').matches) {
            document.getElementById('install').innerText =
                'Use your browser menu to install or add to Home Screen where supported.';
        }
    }).catch(() => { /* Playback also works without offline support. */ });
}

for (const id of ['volume', 'bass', 'treble']) control(id).oninput = adjust;
control('watch').onchange = showScreen;
control('sleep').onchange = scheduleSleep;
control('opus').onchange = () => setMode('stable');
if (audioEl.canPlayType && !audioEl.canPlayType('audio/ogg; codecs=opus')) control('opus').disabled = true;
