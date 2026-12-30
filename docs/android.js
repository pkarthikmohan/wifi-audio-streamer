// Android AudioRecord supplies interleaved, signed little-endian stereo PCM.
// Route to WebRTC only, never back to the host's speakers.
export function androidSource(context, bridge) {
    const output = context.createMediaStreamDestination();
    let next = 0;
    const timer = setInterval(() => {
        if (context.state !== 'running') return;
        const raw = atob(bridge.readAudio());
        if (!raw.length || raw.length % 4 || next > context.currentTime + 0.15) return;
        const data = new DataView(Uint8Array.from(raw, x => x.charCodeAt(0)).buffer);
        const buffer = context.createBuffer(2,raw.length / 4,44100);
        const left = buffer.getChannelData(0), right = buffer.getChannelData(1);
        for (let i = 0; i < buffer.length; i++) {
            left[i] = data.getInt16(i*4,true) / 32768;
            right[i] = data.getInt16(i*4+2,true) / 32768;
        }
        const node = context.createBufferSource();
        node.buffer = buffer;
        node.connect(output);
        if (next < context.currentTime) next = context.currentTime + 0.04;
        node.start(next);
        next += buffer.duration;
    }, 15);
    return {stream:output.stream, close:() => clearInterval(timer)};
}
