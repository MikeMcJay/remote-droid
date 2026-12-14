(function () {
    /**
     * WebCodecs H.264 Annex-B decoder for RemoteDroid.
     * Extracts SPS/PPS NAL units, configures VideoDecoder with the exact avc1 profile/level,
     * and renders decoded VideoFrames onto the target <canvas> with low-latency backpressure.
     */
    class RemoteDroidDecoder {
        constructor(canvas, callbacks) {
            this.canvas = canvas;
            this.ctx = canvas.getContext("2d", { alpha: false, desynchronized: true });
            this.callbacks = callbacks || {};

            this.decoder = null;
            this.configured = false;
            this.waitingForKeyframe = true;
            this.hasRenderedFirstFrame = false;

            this.streamWidth = 1280;
            this.streamHeight = 720;
            this.cropX = 0;
            this.cropY = 0;
            this.activeWidth = 1280;
            this.activeHeight = 720;
            this.sps = null;
            this.pps = null;
            this.codecString = null;

            this.frameCount = 0;
            this.lastStatsTime = performance.now();
        }

        setStreamConfig(width, height, cropX, cropY, activeWidth, activeHeight) {
            this.streamWidth = width;
            this.streamHeight = height;
            this.cropX = cropX || 0;
            this.cropY = cropY || 0;
            this.activeWidth = activeWidth || width;
            this.activeHeight = activeHeight || height;
            if (this.canvas.width !== this.activeWidth || this.canvas.height !== this.activeHeight) {
                this.canvas.width = this.activeWidth;
                this.canvas.height = this.activeHeight;
            }
        }

        reset() {
            if (this.decoder && this.decoder.state !== "closed") {
                try { this.decoder.close(); } catch (_) {}
            }
            this.decoder = null;
            this.configured = false;
            this.waitingForKeyframe = true;
            this.hasRenderedFirstFrame = false;
            this.sps = null;
            this.pps = null;
            this.codecString = null;
            this.frameCount = 0;
            this.lastStatsTime = performance.now();
        }

        _initDecoder(codec) {
            if (this.decoder && this.decoder.state !== "closed") {
                try { this.decoder.close(); } catch (_) {}
            }
            const self = this;
            this.decoder = new VideoDecoder({
                output: function (frame) {
                    const sx = Math.min(Math.max(0, self.cropX), Math.max(0, frame.displayWidth - 1));
                    const sy = Math.min(Math.max(0, self.cropY), Math.max(0, frame.displayHeight - 1));
                    const targetW = self.activeWidth || frame.displayWidth;
                    const targetH = self.activeHeight || frame.displayHeight;
                    const sw = Math.max(1, Math.min(targetW, frame.displayWidth - sx));
                    const sh = Math.max(1, Math.min(targetH, frame.displayHeight - sy));

                    if (self.canvas.width !== sw || self.canvas.height !== sh) {
                        self.canvas.width = sw;
                        self.canvas.height = sh;
                    }
                    self.ctx.drawImage(frame, sx, sy, sw, sh, 0, 0, sw, sh);
                    frame.close();

                    if (!self.hasRenderedFirstFrame) {
                        self.hasRenderedFirstFrame = true;
                        if (self.callbacks.onReady) {
                            self.callbacks.onReady(self.canvas.width, self.canvas.height);
                        }
                    }

                    self.frameCount++;
                    const now = performance.now();
                    if (now - self.lastStatsTime >= 1000) {
                        const fps = Math.round((self.frameCount * 1000) / (now - self.lastStatsTime));
                        self.frameCount = 0;
                        self.lastStatsTime = now;
                        if (self.callbacks.onStats) {
                            self.callbacks.onStats(fps, self.decoder ? self.decoder.decodeQueueSize : 0);
                        }
                    }
                },
                error: function (err) {
                    console.error("VideoDecoder error:", err);
                    self.configured = false;
                    self.waitingForKeyframe = true;
                    if (self.callbacks.onError) {
                        self.callbacks.onError(err.message || "H.264 decode error");
                    }
                }
            });

            this.decoder.configure({
                codec: codec,
                optimizeForLatency: true,
                hardwareAcceleration: "prefer-hardware"
            });
            this.codecString = codec;
            this.configured = true;
            this.waitingForKeyframe = true;
        }

        _splitAnnexBNalus(data) {
            const nalus = [];
            let i = 0;
            const len = data.length;
            let start = -1;

            while (i < len) {
                let scLen = 0;
                if (i + 3 < len && data[i] === 0 && data[i + 1] === 0 && data[i + 2] === 0 && data[i + 3] === 1) {
                    scLen = 4;
                } else if (i + 2 < len && data[i] === 0 && data[i + 1] === 0 && data[i + 2] === 1) {
                    scLen = 3;
                }

                if (scLen > 0) {
                    if (start >= 0 && i > start) {
                        nalus.push(data.subarray(start, i));
                    }
                    start = i + scLen;
                    i += scLen;
                } else {
                    i++;
                }
            }

            if (start >= 0 && start < len) {
                nalus.push(data.subarray(start, len));
            }
            return nalus;
        }

        _buildCodecStringFromSps(spsNalu) {
            if (spsNalu.length >= 4) {
                const hex = function (b) { return b.toString(16).padStart(2, "0").toUpperCase(); };
                return "avc1." + hex(spsNalu[1]) + hex(spsNalu[2]) + hex(spsNalu[3]);
            }
            return "avc1.42E01F";
        }

        _concatWithStartCodes(naluList) {
            let total = 0;
            for (let i = 0; i < naluList.length; i++) {
                total += 4 + naluList[i].length;
            }
            const out = new Uint8Array(total);
            let offset = 0;
            for (let i = 0; i < naluList.length; i++) {
                out[offset] = 0;
                out[offset + 1] = 0;
                out[offset + 2] = 0;
                out[offset + 3] = 1;
                offset += 4;
                out.set(naluList[i], offset);
                offset += naluList[i].length;
            }
            return out;
        }

        feedAnnexB(buffer, timestampUs) {
            const nalus = this._splitAnnexBNalus(buffer);
            if (nalus.length === 0) return;

            let hasIdr = false;
            const frameNalus = [];

            for (let i = 0; i < nalus.length; i++) {
                const nalu = nalus[i];
                if (nalu.length === 0) continue;
                const naluType = nalu[0] & 0x1F;

                if (naluType === 7) {
                    this.sps = nalu.slice();
                } else if (naluType === 8) {
                    this.pps = nalu.slice();
                } else if (naluType === 5) {
                    hasIdr = true;
                    frameNalus.push(nalu);
                } else if (naluType === 1 || naluType === 6) {
                    frameNalus.push(nalu);
                }
            }

            if (this.sps && this.pps) {
                const nextCodec = this._buildCodecStringFromSps(this.sps);
                if (!this.configured || this.codecString !== nextCodec || !this.decoder || this.decoder.state === "closed") {
                    this._initDecoder(nextCodec);
                }
            }

            if (!this.configured || frameNalus.length === 0) {
                return;
            }

            if (this.waitingForKeyframe && !hasIdr) {
                return;
            }

            // Backpressure guard for real-time display: drop cleanly until the next keyframe
            if (!hasIdr && this.decoder.decodeQueueSize > 4) {
                this.waitingForKeyframe = true;
                return;
            }

            let payload;
            if (hasIdr && this.sps && this.pps) {
                payload = this._concatWithStartCodes([this.sps, this.pps].concat(frameNalus));
                this.waitingForKeyframe = false;
            } else {
                payload = this._concatWithStartCodes(frameNalus);
            }

            try {
                this.decoder.decode(new EncodedVideoChunk({
                    type: hasIdr ? "key" : "delta",
                    timestamp: timestampUs,
                    data: payload
                }));
            } catch (err) {
                console.warn("Decode failed, waiting for keyframe:", err);
                this.waitingForKeyframe = true;
            }
        }
    }

    window.RemoteDroidDecoder = RemoteDroidDecoder;
})();
