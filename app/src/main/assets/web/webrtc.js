(function () {
    "use strict";

    /**
     * Hybrid WebRTC peer manager for the RemoteDroid browser client.
     *
     * Connects opportunistically over P2P (Phone <-> Browser via Hotspot/LAN)
     * while letting the main WebSocket connection keep WebCodecs active until
     * WebRTC frames actually arrive, and falling back cleanly on ICE failure.
     */
    class RemoteDroidWebRtc {
        /**
         * @param {HTMLVideoElement} videoEl Hidden video element receiving the WebRTC track.
         * @param {{
         *   sendSignaling: (msg: object) => void,
         *   onTransportChange: (mode: "webrtc" | "wss", detail?: string) => void,
         *   onBinaryMessage: (buf: ArrayBuffer) => void,
         *   onStats?: (stats: { fps: number, candidateType: string, label: string }) => void
         * }} callbacks
         */
        constructor(videoEl, callbacks) {
            this.videoEl = videoEl;
            this.cb = callbacks || {};

            this.viewerId = null;
            this.pc = null;
            this.dc = null;
            this.pendingIce = [];
            this.remoteDescSet = false;
            this.firstFrameSeen = false;
            this.activeMode = "wss";
            this.candidateLabel = "";

            this.connectTimeout = null;
            this.disconnectTimeout = null;
            this.statsTimer = null;
            this.frameLoopId = null;
            this.lastVideoFrames = 0;
            this.lastStatsTime = 0;
            this.currentFps = 0;
        }

        handleSignaling(msg) {
            if (!msg || typeof msg !== "object") return;
            if (msg.type === "welcome") {
                this.viewerId = msg.viewerId || null;
                return;
            }
            if (msg.type === "rtc-offer" && msg.sdp) {
                this._acceptOffer(msg.sdp);
                return;
            }
            if (msg.type === "rtc-ice" && msg.candidate) {
                this._addIceCandidate(msg.candidate);
            }
        }

        isDataChannelOpen() {
            return Boolean(this.dc && this.dc.readyState === "open");
        }

        send(data) {
            if (!this.isDataChannelOpen()) return false;
            try {
                this.dc.send(data);
                return true;
            } catch (_) {
                return false;
            }
        }

        getStatsSummary() {
            return {
                fps: this.currentFps,
                label: this.candidateLabel || "WebRTC P2P"
            };
        }

        close(notifyWss) {
            clearTimeout(this.connectTimeout);
            this.connectTimeout = null;
            clearTimeout(this.disconnectTimeout);
            this.disconnectTimeout = null;
            clearInterval(this.statsTimer);
            this.statsTimer = null;

            if (this.frameLoopId !== null) {
                cancelAnimationFrame(this.frameLoopId);
                this.frameLoopId = null;
            }

            if (this.dc) {
                try { this.dc.close(); } catch (_) {}
                this.dc = null;
            }
            if (this.pc) {
                try { this.pc.close(); } catch (_) {}
                this.pc = null;
            }
            if (this.videoEl) {
                try {
                    this.videoEl.pause();
                    this.videoEl.srcObject = null;
                } catch (_) {}
            }

            this.pendingIce = [];
            this.remoteDescSet = false;
            this.firstFrameSeen = false;
            this.currentFps = 0;
            this.lastVideoFrames = 0;
            this.lastStatsTime = 0;

            if (notifyWss && this.activeMode !== "wss") {
                this._switchTransport("wss", "Closed");
            } else {
                this.activeMode = "wss";
            }
        }

        _switchTransport(mode, detail) {
            if (this.activeMode === mode && mode === "wss") return;
            this.activeMode = mode;
            if (this.cb.onTransportChange) {
                this.cb.onTransportChange(mode, detail);
            }
        }

        _acceptOffer(sdp) {
            if (typeof RTCPeerConnection === "undefined") {
                return;
            }

            // Close any previous attempt without emitting an extra fallback if already on WSS.
            const wasWebRtc = this.activeMode === "webrtc";
            this.close(false);
            if (wasWebRtc) {
                this._switchTransport("wss", "Renegotiating");
            }

            const pc = new RTCPeerConnection({
                iceServers: [
                    { urls: "stun:stun.l.google.com:19302" },
                    { urls: "stun:stun1.l.google.com:19302" }
                ]
            });
            this.pc = pc;

            pc.onicecandidate = (event) => {
                if (!event.candidate || !this.cb.sendSignaling) return;
                this.cb.sendSignaling({
                    type: "rtc-ice",
                    viewerId: this.viewerId,
                    candidate: {
                        sdpMid: event.candidate.sdpMid,
                        sdpMLineIndex: event.candidate.sdpMLineIndex,
                        candidate: event.candidate.candidate
                    }
                });
            };

            pc.oniceconnectionstatechange = () => {
                if (this.pc !== pc) return;
                const state = pc.iceConnectionState;
                if (state === "connected" || state === "completed") {
                    clearTimeout(this.disconnectTimeout);
                    this.disconnectTimeout = null;
                    this._refreshCandidateType();
                } else if (state === "disconnected") {
                    clearTimeout(this.disconnectTimeout);
                    this.disconnectTimeout = setTimeout(() => {
                        if (this.pc === pc && pc.iceConnectionState === "disconnected") {
                            this._fallback("ICE disconnected");
                        }
                    }, 3000);
                } else if (state === "failed" || state === "closed") {
                    this._fallback("ICE " + state);
                }
            };

            pc.ondatachannel = (event) => {
                const dc = event.channel;
                if (!dc) return;
                dc.binaryType = "arraybuffer";
                this.dc = dc;
                dc.onmessage = (msgEvent) => {
                    if (msgEvent.data instanceof ArrayBuffer && this.cb.onBinaryMessage) {
                        this.cb.onBinaryMessage(msgEvent.data);
                    }
                };
                dc.onclose = () => {
                    if (this.dc === dc) {
                        this.dc = null;
                    }
                };
            };

            pc.ontrack = (event) => {
                if (this.pc !== pc) return;
                const stream = (event.streams && event.streams[0]) || new MediaStream([event.track]);
                this.videoEl.srcObject = stream;
                this.videoEl.play().catch(() => {});
                this._watchFirstFrame(pc);
            };

            // Fallback to WSS cleanly if P2P cannot produce frames within 6 seconds.
            this.connectTimeout = setTimeout(() => {
                if (this.pc === pc && !this.firstFrameSeen) {
                    this._fallback("P2P connect timeout");
                }
            }, 6000);

            pc.setRemoteDescription({ type: "offer", sdp: sdp })
                .then(() => {
                    if (this.pc !== pc) return null;
                    this.remoteDescSet = true;
                    this._flushPendingIce();
                    this._preferH264Codec(pc);
                    return pc.createAnswer();
                })
                .then((answer) => {
                    if (!answer || this.pc !== pc) return null;
                    return pc.setLocalDescription(answer).then(() => answer);
                })
                .then((answer) => {
                    if (!answer || this.pc !== pc || !this.cb.sendSignaling) return;
                    this.cb.sendSignaling({
                        type: "rtc-answer",
                        viewerId: this.viewerId,
                        sdp: answer.sdp
                    });
                })
                .catch(() => {
                    if (this.pc === pc) {
                        this._fallback("SDP negotiation failed");
                    }
                });
        }

        _preferH264Codec(pc) {
            try {
                if (typeof RTCRtpReceiver === "undefined" || !RTCRtpReceiver.getCapabilities) return;
                const caps = RTCRtpReceiver.getCapabilities("video");
                if (!caps || !caps.codecs || !pc.getTransceivers) return;
                const h264 = [];
                const rest = [];
                for (const codec of caps.codecs) {
                    if (codec.mimeType && codec.mimeType.toLowerCase() === "video/h264") {
                        h264.push(codec);
                    } else {
                        rest.push(codec);
                    }
                }
                if (h264.length === 0) return;
                const preferred = h264.concat(rest);
                for (const t of pc.getTransceivers()) {
                    if (t.receiver && t.receiver.track && t.receiver.track.kind === "video" &&
                        typeof t.setCodecPreferences === "function") {
                        t.setCodecPreferences(preferred);
                    }
                }
            } catch (_) {
                // Ignore browsers that forbid codec filtering on receive transceivers.
            }
        }

        _addIceCandidate(candidate) {
            if (!this.pc) return;
            if (!this.remoteDescSet) {
                this.pendingIce.push(candidate);
                return;
            }
            this.pc.addIceCandidate(candidate).catch(() => {});
        }

        _flushPendingIce() {
            if (!this.pc) return;
            while (this.pendingIce.length > 0) {
                const cand = this.pendingIce.shift();
                this.pc.addIceCandidate(cand).catch(() => {});
            }
        }

        _watchFirstFrame(pc) {
            const onReadyFrame = () => {
                if (this.pc !== pc) return;
                if (!this.firstFrameSeen && this.videoEl.videoWidth > 0 && this.videoEl.videoHeight > 0) {
                    this.firstFrameSeen = true;
                    clearTimeout(this.connectTimeout);
                    this.connectTimeout = null;
                    this._refreshCandidateType();
                    this._startStatsLoop(pc);
                    this._switchTransport("webrtc", this.candidateLabel || "WebRTC P2P");
                    return;
                }
                if (!this.firstFrameSeen) {
                    this.frameLoopId = requestAnimationFrame(onReadyFrame);
                }
            };
            this.frameLoopId = requestAnimationFrame(onReadyFrame);
        }

        _startStatsLoop(pc) {
            clearInterval(this.statsTimer);
            this.lastStatsTime = performance.now();
            this.lastVideoFrames = 0;
            this.statsTimer = setInterval(() => {
                if (this.pc !== pc) return;
                this._refreshCandidateType();
                pc.getStats().then((report) => {
                    if (this.pc !== pc) return;
                    let totalFrames = null;
                    report.forEach((stat) => {
                        if (stat.type === "inbound-rtp" && stat.kind === "video") {
                            if (typeof stat.framesDecoded === "number") {
                                totalFrames = stat.framesDecoded;
                            }
                        }
                    });
                    const now = performance.now();
                    if (totalFrames !== null && this.lastStatsTime > 0) {
                        const dt = (now - this.lastStatsTime) / 1000;
                        if (dt > 0.25) {
                            this.currentFps = Math.max(0, Math.round((totalFrames - this.lastVideoFrames) / dt));
                            this.lastVideoFrames = totalFrames;
                            this.lastStatsTime = now;
                        }
                    }
                    if (this.cb.onStats) {
                        this.cb.onStats(this.getStatsSummary());
                    }
                }).catch(() => {});
            }, 1000);
        }

        _refreshCandidateType() {
            const pc = this.pc;
            if (!pc || !pc.getStats) return;
            pc.getStats().then((report) => {
                if (this.pc !== pc) return;
                let selectedPair = null;
                report.forEach((stat) => {
                    if (stat.type === "transport" && stat.selectedCandidatePairId) {
                        selectedPair = report.get(stat.selectedCandidatePairId);
                    }
                    if (!selectedPair && stat.type === "candidate-pair" && stat.nominated && stat.state === "succeeded") {
                        selectedPair = stat;
                    }
                });
                if (!selectedPair) return;
                const local = report.get(selectedPair.localCandidateId);
                const remote = report.get(selectedPair.remoteCandidateId);
                const localType = (local && local.candidateType) || "unknown";
                const proto = (local && local.protocol ? local.protocol.toUpperCase() : "UDP");
                if (localType === "host" && (!remote || remote.candidateType === "host")) {
                    this.candidateLabel = "P2P Hotspot " + proto;
                } else if (localType === "srflx" || localType === "prflx") {
                    this.candidateLabel = "P2P STUN " + proto;
                } else {
                    this.candidateLabel = "P2P " + localType + " " + proto;
                }
            }).catch(() => {});
        }

        _fallback(reason) {
            this.close(false);
            this._switchTransport("wss", reason);
        }
    }

    window.RemoteDroidWebRtc = RemoteDroidWebRtc;
})();
