class PcmRingProcessor extends AudioWorkletProcessor {
    constructor() {
        super();
        // 16384 stereo frames (~341ms capacity at 48 kHz)
        this.capacity = 16384;
        this.left = new Float32Array(this.capacity);
        this.right = new Float32Array(this.capacity);
        this.readIdx = 0;
        this.writeIdx = 0;
        this.available = 0;

        // Target ~35ms low-latency buffer (1680 frames @ 48kHz), trim above ~85ms (4080 frames)
        this.targetFrames = 1680;
        this.maxFrames = 4080;
        this.primed = false;
        this.statsCounter = 0;

        this.port.onmessage = (event) => {
            const msg = event.data;
            if (msg === 'reset') {
                this.readIdx = 0;
                this.writeIdx = 0;
                this.available = 0;
                this.primed = false;
                return;
            }
            if (!(msg instanceof ArrayBuffer)) return;

            const pcm16 = new Int16Array(msg);
            const frames = pcm16.length >> 1;
            const inv = 1.0 / 32768.0;

            for (let i = 0; i < frames; i++) {
                this.left[this.writeIdx] = pcm16[i * 2] * inv;
                this.right[this.writeIdx] = pcm16[i * 2 + 1] * inv;
                this.writeIdx = (this.writeIdx + 1) % this.capacity;
            }
            this.available = Math.min(this.capacity, this.available + frames);

            // Prevent latency drift over long sessions by trimming excess queued audio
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

    process(_inputs, outputs) {
        const output = outputs[0];
        if (!output || output.length === 0) return true;
        const outL = output[0];
        const outR = output.length > 1 ? output[1] : output[0];
        const len = outL.length;

        if (!this.primed || this.available < len) {
            outL.fill(0);
            if (outR !== outL) outR.fill(0);
            if (this.available === 0) {
                this.primed = false;
            }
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
