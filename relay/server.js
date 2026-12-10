"use strict";

const http = require("http");
const fs = require("fs");
const path = require("path");
const { WebSocketServer, WebSocket } = require("ws");

const PORT = Number(process.env.PORT || 8080);
const RELAY_SECRET = process.env.RELAY_SECRET || "change-me";
const MAX_VIEWER_BUFFERED_BYTES = 512 * 1024;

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

/** @type {Map<string, { publisher: WebSocket|null, viewers: Set<WebSocket>, cachedConfig: Buffer|null, cachedCodecFrame: Buffer|null, cachedStatus: Buffer|null }>} */
const rooms = new Map();

function getOrCreateRoom(roomId) {
  let room = rooms.get(roomId);
  if (!room) {
    room = {
      publisher: null,
      viewers: new Set(),
      cachedConfig: null,
      cachedCodecFrame: null,
      cachedStatus: null,
    };
    rooms.set(roomId, room);
  }
  return room;
}

function containsCodecConfigNalu(annexB) {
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
      if (naluType === 7 || naluType === 8) return true;
      i += scLen + 1;
    } else {
      i++;
    }
  }
  return false;
}

function containsIdrOrConfigNalu(annexB) {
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
      if (naluType === 5 || naluType === 7 || naluType === 8) return true;
      i += scLen + 1;
    } else {
      i++;
    }
  }
  return false;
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

const wss = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024 });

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
  room.cachedStatus = null;
  console.log(`[room=${roomId}] Publisher connected (viewers=${room.viewers.size})`);

  ws.on("message", (data, isBinary) => {
    if (!isBinary) return;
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
      if (containsCodecConfigNalu(annexB)) {
        room.cachedCodecFrame = buf;
      }
      isImportant = containsIdrOrConfigNalu(annexB);
    }

    for (const viewer of room.viewers) {
      if (viewer.readyState !== WebSocket.OPEN) continue;
      if (!isImportant && viewer.bufferedAmount > MAX_VIEWER_BUFFERED_BYTES) continue;
      viewer.send(buf, { binary: true });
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
  room.viewers.add(ws);
  console.log(`[room=${roomId}] Viewer connected (viewers=${room.viewers.size})`);

  if (room.cachedConfig) ws.send(room.cachedConfig, { binary: true });
  if (room.cachedStatus) ws.send(room.cachedStatus, { binary: true });
  if (room.cachedCodecFrame) ws.send(room.cachedCodecFrame, { binary: true });

  ws.on("message", (data, isBinary) => {
    const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
    // Echo RTT ping directly at the relay edge if publisher is idle, or forward touch/viewport
    if (isBinary && buf.length >= 9 && buf[0] === 0x12) {
      ws.send(buf, { binary: true });
      return;
    }
    if (room.publisher && room.publisher.readyState === WebSocket.OPEN) {
      room.publisher.send(data, { binary: isBinary });
    }
  });

  ws.on("close", () => {
    room.viewers.delete(ws);
    console.log(`[room=${roomId}] Viewer disconnected (viewers=${room.viewers.size})`);
  });
}

server.listen(PORT, "0.0.0.0", () => {
  console.log(`RemoteDroid relay listening on :${PORT} (serving ${WEB_ROOT})`);
});
