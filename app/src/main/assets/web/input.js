(function () {
    /**
     * Captures Touch and Pointer/Mouse events on the video <canvas>,
     * accounts for object-fit: contain letterboxing, normalizes coordinates
     * to [0..65535], and emits compact binary frames over WebSocket.
     *
     * Frame layout (type 0x10):
     *   byte 0: 0x10
     *   byte 1: action (0=DOWN, 1=UP, 2=MOVE, 3=CANCEL, 5=POINTER_DOWN, 6=POINTER_UP)
     *   byte 2: actionIndex
     *   byte 3: pointerCount (N)
     *   N * 5 bytes: [uint8 pointerId, uint16 BE xNorm, uint16 BE yNorm]
     */
    class RemoteDroidInput {
        constructor(canvas, sendFn) {
            this.canvas = canvas;
            this.sendFn = sendFn;
            this.targetWidth = 1280;
            this.targetHeight = 720;
            this.renderMode = "fill";
            this.activePointers = new Map();
            this._bind();
        }

        setTargetResolution(width, height) {
            this.targetWidth = width;
            this.targetHeight = height;
        }

        setRenderMode(mode) {
            if (mode === "contain" || mode === "cover" || mode === "fill") {
                this.renderMode = mode;
            }
        }

        _getAspectBox(rect, isCover) {
            const videoAspect = this.targetWidth / this.targetHeight;
            const elemAspect = rect.width / rect.height;
            if (!isFinite(videoAspect) || !isFinite(elemAspect) || elemAspect <= 0) {
                return { x: rect.left, y: rect.top, width: rect.width, height: rect.height };
            }

            const fitByHeight = isCover ? (elemAspect < videoAspect) : (elemAspect > videoAspect);
            let renderWidth, renderHeight, offsetX, offsetY;
            if (fitByHeight) {
                renderHeight = rect.height;
                renderWidth = renderHeight * videoAspect;
                offsetX = rect.left + (rect.width - renderWidth) / 2;
                offsetY = rect.top;
            } else {
                renderWidth = rect.width;
                renderHeight = renderWidth / videoAspect;
                offsetX = rect.left;
                offsetY = rect.top + (rect.height - renderHeight) / 2;
            }
            return { x: offsetX, y: offsetY, width: renderWidth, height: renderHeight };
        }

        _getTargetBox() {
            const rect = this.canvas.getBoundingClientRect();
            if (this.renderMode === "fill") {
                return { x: rect.left, y: rect.top, width: rect.width, height: rect.height };
            }
            return this._getAspectBox(rect, this.renderMode === "cover");
        }

        _normalize(clientX, clientY) {
            const box = this._getTargetBox();
            const nx = Math.min(1, Math.max(0, (clientX - box.x) / box.width));
            const ny = Math.min(1, Math.max(0, (clientY - box.y) / box.height));
            return {
                x: Math.round(nx * 65535),
                y: Math.round(ny * 65535)
            };
        }

        _send(action, actionIndex, pointersArray) {
            const count = pointersArray.length;
            if (count === 0) return;

            const buf = new ArrayBuffer(4 + count * 5);
            const view = new DataView(buf);
            view.setUint8(0, 0x10);
            view.setUint8(1, action);
            view.setUint8(2, actionIndex);
            view.setUint8(3, count);

            for (let i = 0; i < count; i++) {
                const p = pointersArray[i];
                const off = 4 + i * 5;
                view.setUint8(off, p.id & 0xFF);
                view.setUint16(off + 1, p.x, false);
                view.setUint16(off + 3, p.y, false);
            }
            this.sendFn(buf);
        }

        _bind() {
            const self = this;

            // Assign compact 0..9 IDs for browser pointerIds (which can be large integers)
            const idMap = new Map();
            let nextSlot = 0;
            function slotFor(pointerId) {
                if (idMap.has(pointerId)) return idMap.get(pointerId);
                const slot = nextSlot % 10;
                nextSlot++;
                idMap.set(pointerId, slot);
                return slot;
            }

            this.canvas.addEventListener("pointerdown", function (e) {
                e.preventDefault();
                try { self.canvas.setPointerCapture(e.pointerId); } catch (_) {}
                const slot = slotFor(e.pointerId);
                const coords = self._normalize(e.clientX, e.clientY);
                const isPrimary = self.activePointers.size === 0;
                self.activePointers.set(slot, { id: slot, x: coords.x, y: coords.y });

                const list = Array.from(self.activePointers.values());
                const idx = list.findIndex(function (p) { return p.id === slot; });
                self._send(isPrimary ? 0 : 5, Math.max(0, idx), list);
            }, { passive: false });

            this.canvas.addEventListener("pointermove", function (e) {
                const slot = idMap.get(e.pointerId);
                if (slot === undefined || !self.activePointers.has(slot)) return;
                e.preventDefault();
                const coords = self._normalize(e.clientX, e.clientY);
                self.activePointers.set(slot, { id: slot, x: coords.x, y: coords.y });

                const list = Array.from(self.activePointers.values());
                self._send(2, 0, list);
            }, { passive: false });

            function finishPointer(e, isCancel) {
                const slot = idMap.get(e.pointerId);
                if (slot === undefined || !self.activePointers.has(slot)) return;
                e.preventDefault();
                const coords = self._normalize(e.clientX, e.clientY);
                self.activePointers.set(slot, { id: slot, x: coords.x, y: coords.y });

                const list = Array.from(self.activePointers.values());
                const idx = list.findIndex(function (p) { return p.id === slot; });
                const action = isCancel ? 3 : (list.length === 1 ? 1 : 6);
                self._send(action, Math.max(0, idx), list);

                self.activePointers.delete(slot);
                idMap.delete(e.pointerId);
                if (self.activePointers.size === 0) {
                    nextSlot = 0;
                }
            }

            this.canvas.addEventListener("pointerup", function (e) { finishPointer(e, false); }, { passive: false });
            this.canvas.addEventListener("pointercancel", function (e) { finishPointer(e, true); }, { passive: false });
        }
    }

    window.RemoteDroidInput = RemoteDroidInput;
})();
