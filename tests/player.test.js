const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const player = fs.readFileSync(__dirname + '/../app/src/main/assets/player.js', 'utf8');

for (const split of [1, 23, 43, 44, 45, 47, 48]) {
    test('stereo WAV split at byte ' + split, async () => {
        const bytes = new Uint8Array(52);
        bytes.set([0, 64, 0, 192, 0, 32, 0, 224], 44);
        const chunks = [bytes.slice(0, split), bytes.slice(split)];
        const samples = [[], []];
        class AudioContext {
            currentTime = 0;
            createBuffer(_, n) {
                const channels = [new Float32Array(n), new Float32Array(n)];
                return { duration: n / 44100, channels, getChannelData: i => channels[i] };
            }
            createBufferSource() {
                return { connect() {}, start() {
                    this.buffer.channels.forEach((channel, i) => samples[i].push(...channel));
                }};
            }
            close() {}
        }
        const audio = { pause() {}, removeAttribute() {}, load() {} };
        const status = {};
        const context = vm.createContext({
            document: { getElementById: id => id === 'audioEl' ? audio : status },
            window: { AudioContext, ReadableStream, AbortController, fetch },
            AbortController, clearTimeout, setTimeout,
            fetch: async () => ({ok: true, body: {getReader: () => ({
                read: async () => ({done: !chunks.length, value: chunks.shift()})
            })}})
        });
        await vm.runInContext(player + '\nstartLowLatencyStream(0)', context);
        assert.deepEqual(samples, [[0.5, 0.25], [-0.5, -0.25]]);
        assert.match(status.innerText, /Disconnected/);
    });
}
