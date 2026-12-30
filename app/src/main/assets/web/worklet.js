class PcmRingProcessor extends AudioWorkletProcessor {
    constructor() {
        super();
        // 32768 stereo frames (~682ms capacity at 48 kHz) to support up to 150ms jitter buffers cleanly
        this.capacity = 32768;
        this.left = new Float32Array(this.capacity);
        this.right = new Float32Array(this.capacity);
        this.readIdx = 0;
        this.writeIdx = 0;
        this.available = 0;

        this.targetMs = 35;
        this.updateThresholds();
        this.primed = false;
        this.statsCounter = 0;

        this.port.onmessage = (event) => {
            const msg = event.data;
            if (!msg) return;
            if (msg === 'reset' || msg.type === 'reset') {
                this.readIdx = 0;
                this.writeIdx = 0;
                this.available = 0;
                this.primed = false;
                return;
            }
            if (msg.type === 'config') {
                if (typeof msg.bufferMs === 'number') {
                    this.targetMs = Math.max(15, Math.min(250, msg.bufferMs));
                    this.updateThresholds();
                }
                return;
            }
            if (!msg.buffer) return;

            const fmt = msg.fmt || 0; // 0 = PCM16, 1 = Float32 interleaved, 2 = Float32 planar [L...R...]
            const ch = msg.ch || 2;
            const inSr = msg.sr || sampleRate;
            const ratio = Math.max(1, Math.round(sampleRate / inSr)); // 1 for 48k, 2 for 24k -> 48k

            if (fmt === 0) {
                const pcm16 = new Int16Array(msg.buffer);
                const inv = 1.0 / 32768.0;
                const frames = ch === 1 ? pcm16.length : (pcm16.length >> 1);
                for (let i = 0; i < frames; i++) {
                    const l = ch === 1 ? pcm16[i] * inv : pcm16[i * 2] * inv;
                    const r = ch === 1 ? l : pcm16[i * 2 + 1] * inv;
                    for (let k = 0; k < ratio; k++) {
                        this.left[this.writeIdx] = l;
                        this.right[this.writeIdx] = r;
                        this.writeIdx = (this.writeIdx + 1) % this.capacity;
                    }
                }
                this.available = Math.min(this.capacity, this.available + frames * ratio);
            } else if (fmt === 1) {
                const f32 = new Float32Array(msg.buffer);
                const frames = ch === 1 ? f32.length : (f32.length >> 1);
                for (let i = 0; i < frames; i++) {
                    const l = ch === 1 ? f32[i] : f32[i * 2];
                    const r = ch === 1 ? l : f32[i * 2 + 1];
                    for (let k = 0; k < ratio; k++) {
                        this.left[this.writeIdx] = l;
                        this.right[this.writeIdx] = r;
                        this.writeIdx = (this.writeIdx + 1) % this.capacity;
                    }
                }
                this.available = Math.min(this.capacity, this.available + frames * ratio);
            } else if (fmt === 2) {
                const f32 = new Float32Array(msg.buffer);
                const frames = ch === 1 ? f32.length : (f32.length >> 1);
                for (let i = 0; i < frames; i++) {
                    const l = f32[i];
                    const r = ch === 1 ? l : f32[frames + i];
                    this.left[this.writeIdx] = l;
                    this.right[this.writeIdx] = r;
                    this.writeIdx = (this.writeIdx + 1) % this.capacity;
                }
                this.available = Math.min(this.capacity, this.available + frames);
            }

            if (this.available > this.maxFrames) {
                const drop = this.available - this.targetFrames;
                this.readIdx = (this.readIdx + drop) % this.capacity;
                this.available -= drop;
            }

            if (!this.primed && this.available >= this.targetFrames) {
                this.primed = true;
            }
        };
    }

    updateThresholds() {
        this.targetFrames = Math.round((sampleRate * this.targetMs) / 1000);
        this.maxFrames = Math.min(this.capacity - 512, Math.max(this.targetFrames * 2 + 1024, 4096));
    }

    process(_inputs, outputs) {
        const output = outputs[0];
        if (!output || output.length === 0) return true;
        const outL = output[0];
        const outR = output.length > 1 ? output[1] : output[0];
        const len = outL.length;

        if (!this.primed || this.available < len) {
            outL.fill(0);
            if (outR !== outL) outR.fill(0);
            if (this.available === 0) this.primed = false;
        } else {
            for (let i = 0; i < len; i++) {
                outL[i] = this.left[this.readIdx];
                outR[i] = this.right[this.readIdx];
                this.readIdx = (this.readIdx + 1) % this.capacity;
            }
            this.available -= len;
        }

        this.statsCounter++;
        if (this.statsCounter >= 40) {
            this.statsCounter = 0;
            const bufferMs = Math.round((this.available / sampleRate) * 1000);
            this.port.postMessage({ bufferMs });
        }
        return true;
    }
}

registerProcessor('pcm-ring-processor', PcmRingProcessor);
