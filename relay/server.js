"use strict";

const http = require("http");
const fs = require("fs");
const path = require("path");
const crypto = require("crypto");
const { WebSocketServer, WebSocket } = require("ws");

const PORT = Number(process.env.PORT || 8080);
const RELAY_SECRET = process.env.RELAY_SECRET || "change-me";
const MAX_VIEWER_BUFFERED_BYTES = 384 * 1024;

// Prefer local ./public inside Docker, or ../app/src/main/assets/web when run from repo
const WEB_ROOT = fs.existsSync(path.join(__dirname, "public", "index.html"))
  ? path.join(__dirname, "public")
  : path.resolve(__dirname, "..", "app", "src", "main", "assets", "web");

const MIME_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".json": "application/json; charset=utf-8",
};

/** @type {Map<string, { publisher: WebSocket|null, viewers: Map<string, { ws: WebSocket, viewerId: string, relayVideoEnabled: boolean }>, cachedConfig: Buffer|null, cachedCodecFrame: Buffer|null, cachedStatus: Buffer|null }>} */
const rooms = new Map();

function getOrCreateRoom(roomId) {
  let room = rooms.get(roomId);
  if (!room) {
    room = {
      publisher: null,
      viewers: new Map(),
      cachedConfig: null,
      cachedCodecFrame: null,
      cachedStatus: null,
    };
    rooms.set(roomId, room);
  }
  return room;
}

function sendJson(ws, payload) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(payload), { binary: false });
  }
}

function countActiveWssViewers(room) {
  let count = 0;
  for (const viewer of room.viewers.values()) {
    if (viewer.ws.readyState === WebSocket.OPEN && viewer.relayVideoEnabled) {
      count++;
    }
  }
  return count;
}

function notifyRelayState(room) {
  sendJson(room.publisher, {
    type: "relay-state",
    activeWssViewers: countActiveWssViewers(room),
  });
}

function containsNaluType(annexB, includeConfig, includeIdr) {
  let i = 0;
  while (i + 3 < annexB.length) {
    let scLen = 0;
    if (
      i + 4 < annexB.length &&
      annexB[i] === 0 &&
      annexB[i + 1] === 0 &&
      annexB[i + 2] === 0 &&
      annexB[i + 3] === 1
    ) {
      scLen = 4;
    } else if (annexB[i] === 0 && annexB[i + 1] === 0 && annexB[i + 2] === 1) {
      scLen = 3;
    }
    if (scLen > 0) {
      const naluType = annexB[i + scLen] & 0x1f;
      if ((includeConfig && (naluType === 7 || naluType === 8)) || (includeIdr && naluType === 5)) {
        return true;
      }
      i += scLen + 1;
    } else {
      i++;
    }
  }
  return false;
}

function containsCodecConfigNalu(annexB) {
  return containsNaluType(annexB, true, false);
}

function containsIdrNalu(annexB) {
  return containsNaluType(annexB, false, true);
}

function containsIdrOrConfigNalu(annexB) {
  return containsNaluType(annexB, true, true);
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url || "/", `http://${req.headers.host || "localhost"}`);
  if (url.pathname === "/health") {
    res.writeHead(200, { "Content-Type": "text/plain" });
    res.end("OK");
    return;
  }

  let relPath = url.pathname === "/" ? "index.html" : url.pathname.replace(/^\/+/, "");
  if (relPath.includes("..")) {
    res.writeHead(400);
    res.end("Bad request");
    return;
  }

  const filePath = path.join(WEB_ROOT, relPath);
  if (!filePath.startsWith(WEB_ROOT) || !fs.existsSync(filePath)) {
    res.writeHead(404);
    res.end("Not found");
    return;
  }

  const ext = path.extname(filePath);
  res.writeHead(200, {
    "Content-Type": MIME_TYPES[ext] || "application/octet-stream",
    "Cache-Control": "no-store, no-cache, must-revalidate",
  });
  fs.createReadStream(filePath).pipe(res);
});

const wss = new WebSocketServer({
  noServer: true,
  maxPayload: 16 * 1024 * 1024,
  perMessageDeflate: false,
});

server.on("upgrade", (req, socket, head) => {
  const url = new URL(req.url || "/", `http://${req.headers.host || "localhost"}`);
  const roomId = url.searchParams.get("room") || "default";

  if (url.pathname === "/ingest") {
    const secret = url.searchParams.get("secret") || "";
    if (RELAY_SECRET && secret !== RELAY_SECRET) {
      socket.write("HTTP/1.1 401 Unauthorized\r\n\r\n");
      socket.destroy();
      return;
    }
    wss.handleUpgrade(req, socket, head, (ws) => handlePublisher(ws, roomId));
  } else if (url.pathname === "/ws") {
    wss.handleUpgrade(req, socket, head, (ws) => handleViewer(ws, roomId));
  } else {
    socket.write("HTTP/1.1 404 Not Found\r\n\r\n");
    socket.destroy();
  }
});

function handlePublisher(ws, roomId) {
  const room = getOrCreateRoom(roomId);
  if (room.publisher && room.publisher !== ws) {
    try {
      room.publisher.close(4000, "Replaced by new publisher");
    } catch (_) {}
  }
  room.publisher = ws;
  room.cachedConfig = null;
  room.cachedCodecFrame = null;
  room.cachedKeyframeFrame = null;
  room.cachedStatus = null;
  console.log(`[room=${roomId}] Publisher connected (viewers=${room.viewers.size})`);

  // Notify newly connected publisher of any viewers already waiting in the room
  for (const viewer of room.viewers.values()) {
    if (viewer.ws.readyState === WebSocket.OPEN) {
      sendJson(ws, { type: "viewer-joined", viewerId: viewer.viewerId });
    }
  }
  notifyRelayState(room);

  ws.on("message", (data, isBinary) => {
    if (!isBinary) {
      const text = typeof data === "string" ? data : Buffer.from(data).toString("utf8");
      try {
        const msg = JSON.parse(text);
        if (msg && msg.viewerId) {
          const target = room.viewers.get(msg.viewerId);
          if (target && target.ws.readyState === WebSocket.OPEN) {
            target.ws.send(text, { binary: false });
          }
          return;
        }
      } catch (_) {}

      for (const viewer of room.viewers.values()) {
        if (viewer.ws.readyState === WebSocket.OPEN) {
          viewer.ws.send(text, { binary: false });
        }
      }
      return;
    }

    const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
    if (buf.length < 1) return;

    const msgType = buf[0];
    let isImportant = true;
    if (msgType === 0x01) {
      room.cachedConfig = buf;
    } else if (msgType === 0x04) {
      room.cachedStatus = buf;
    } else if (msgType === 0x02 && buf.length > 9) {
      const annexB = buf.subarray(9);
      const hasConfig = containsCodecConfigNalu(annexB);
      const hasIdr = containsIdrNalu(annexB);
      if (hasConfig) {
        room.cachedCodecFrame = buf;
        if (!hasIdr) {
          room.cachedKeyframeFrame = null;
        }
      }
      if (hasIdr) {
        room.cachedKeyframeFrame = buf;
      }
      isImportant = hasConfig || hasIdr;
    }

    for (const viewer of room.viewers.values()) {
      if (viewer.ws.readyState !== WebSocket.OPEN) continue;
      if (msgType === 0x02 && !viewer.relayVideoEnabled) continue;
      if (msgType === 0x02) {
        if (isImportant) {
          viewer.dropUntilKeyframe = false;
        } else if (viewer.dropUntilKeyframe || viewer.ws.bufferedAmount > MAX_VIEWER_BUFFERED_BYTES) {
          viewer.dropUntilKeyframe = true;
          continue;
        }
      }
      viewer.ws.send(buf, { binary: true });
    }
  });

  ws.on("close", () => {
    if (room.publisher === ws) {
      room.publisher = null;
      console.log(`[room=${roomId}] Publisher disconnected`);
    }
  });
}

function handleViewer(ws, roomId) {
  const room = getOrCreateRoom(roomId);
  const viewerId = crypto.randomUUID();
  const entry = { ws, viewerId, relayVideoEnabled: true, dropUntilKeyframe: false };
  room.viewers.set(viewerId, entry);
  console.log(`[room=${roomId}] Viewer ${viewerId} connected (viewers=${room.viewers.size})`);

  sendJson(ws, { type: "welcome", viewerId });
  if (room.cachedConfig) ws.send(room.cachedConfig, { binary: true });
  if (room.cachedStatus) ws.send(room.cachedStatus, { binary: true });
  if (room.cachedCodecFrame) ws.send(room.cachedCodecFrame, { binary: true });
  if (room.cachedKeyframeFrame && room.cachedKeyframeFrame !== room.cachedCodecFrame) {
    ws.send(room.cachedKeyframeFrame, { binary: true });
  }

  sendJson(room.publisher, { type: "viewer-joined", viewerId });
  notifyRelayState(room);

  ws.on("message", (data, isBinary) => {
    if (!isBinary) {
      const text = typeof data === "string" ? data : Buffer.from(data).toString("utf8");
      try {
        const msg = JSON.parse(text);
        if (msg && typeof msg === "object") {
          msg.viewerId = viewerId;
          if (msg.type === "transport-state") {
            entry.relayVideoEnabled = msg.mode !== "webrtc";
            notifyRelayState(room);
          }
          if (room.publisher && room.publisher.readyState === WebSocket.OPEN) {
            room.publisher.send(JSON.stringify(msg), { binary: false });
          }
          return;
        }
      } catch (_) {}
      if (room.publisher && room.publisher.readyState === WebSocket.OPEN) {
        room.publisher.send(text, { binary: false });
      }
      return;
    }

    const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
    // Echo RTT ping directly at the relay edge if publisher is idle, or forward touch
    if (buf.length >= 9 && buf[0] === 0x12) {
      ws.send(buf, { binary: true });
      return;
    }
    if (room.publisher && room.publisher.readyState === WebSocket.OPEN) {
      room.publisher.send(buf, { binary: true });
    }
  });

  ws.on("close", () => {
    room.viewers.delete(viewerId);
    console.log(`[room=${roomId}] Viewer ${viewerId} disconnected (viewers=${room.viewers.size})`);
    sendJson(room.publisher, { type: "viewer-left", viewerId });
    notifyRelayState(room);
  });
}

server.listen(PORT, "0.0.0.0", () => {
  console.log(`RemoteDroid relay listening on :${PORT} (serving ${WEB_ROOT})`);
});
