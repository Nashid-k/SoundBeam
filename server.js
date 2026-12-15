const path = require("path");
const fs = require("fs");
const os = require("os");
const crypto = require("crypto");
const { spawn, execFileSync } = require("child_process");
const express = require("express");
const http = require("http");
const { Server } = require("socket.io");
const QRCode = require("qrcode");

const app = express();
const server = http.createServer(app);
const io = new Server(server, {
  cors: { origin: "*" },
  perMessageDeflate: false,
  httpCompression: false,
});

app.use(express.static(path.join(__dirname, "public")));

function getLanAddresses() {
  const addresses = Object.entries(os.networkInterfaces())
    .flatMap(([name, interfaces]) => (interfaces || [])
      .filter((network) => (network.family === "IPv4" || network.family === 4) && !network.internal)
      .map((network) => ({ name, address: network.address })));
  const rank = ({ name, address }) => /wi-?fi|wlan|wireless/i.test(name) ? 0
    : /^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(address) ? 1 : 2;
  return addresses.sort((a, b) => rank(a) - rank(b));
}

app.get("/api/lan-addresses", (_req, res) => {
  res.set("Cache-Control", "no-store").json({ addresses: getLanAddresses() });
});

app.get("/api/pairing-info", (_req, res) => {
  res.set("Cache-Control", "no-store").json({
    hostName: HOST_NAME,
    platform: process.platform,
    addresses: getLanAddresses(),
  });
});

function resolveApkPath() {
  const sourceApkPath = path.join(__dirname, "android", "app", "build", "outputs", "apk", "debug", "app-debug.apk");
  const freshnessPaths = [
    "android/version.properties",
    "android/app/build.gradle",
    "android/app/src/main/AndroidManifest.xml",
    "android/app/src/main/java/com/audiorelay/mobile/MainActivity.java",
    "android/app/src/main/java/com/audiorelay/mobile/AudioKeepAliveService.java",
    "android/app/src/main/java/com/audiorelay/mobile/OrbScannerActivity.java",
    "android/app/src/main/java/com/audiorelay/mobile/OpticalOrbCodec.java",
    "android/app/src/main/java/com/audiorelay/mobile/UpdateInstallReceiver.java",
    "android/app/src/main/res/values/strings.xml",
    "android/app/src/main/res/values/styles.xml",
  ].map((relative) => path.join(__dirname, relative)).filter((candidate) => fs.existsSync(candidate));
  const sourceApkIsFresh = fs.existsSync(sourceApkPath)
    && freshnessPaths.every((candidate) => fs.statSync(sourceApkPath).mtimeMs >= fs.statSync(candidate).mtimeMs);
  const apkPaths = [
    process.env.SOUNDBEAM_APK_PATH,
    process.resourcesPath ? path.join(process.resourcesPath, "android", "soundbeam.apk") : null,
    path.join(__dirname, "android", "soundbeam.apk"),
    path.join(__dirname, "android", "audio-relay.apk"),
    sourceApkIsFresh ? sourceApkPath : null,
  ].filter(Boolean);
  return apkPaths.find((candidate) => fs.existsSync(candidate)) || null;
}

function readAndroidVersion() {
  const propsPath = path.join(__dirname, "android", "version.properties");
  const source = fs.existsSync(propsPath) ? fs.readFileSync(propsPath, "utf8") : "";
  return {
    versionCode: Number(source.match(/^\s*versionCode\s*=\s*(\d+)/m)?.[1] || 0),
    versionName: source.match(/^\s*versionName\s*=\s*([^\r\n]+)/m)?.[1]?.trim() || "unknown",
  };
}

function resolveDownloadOrigin(req) {
  const forwardedHost = (req.get("x-forwarded-host") || "").split(",")[0].trim();
  const forwardedProto = (req.get("x-forwarded-proto") || "").split(",")[0].trim();
  const requestHost = forwardedHost || req.get("host") || "";
  const protocol = (forwardedProto || req.protocol) === "https" ? "https:" : "http:";
  let parsed;
  try { parsed = new URL(`${protocol}//${requestHost}`); } catch (_) { parsed = null; }
  const loopback = !parsed || ["localhost", "127.0.0.1", "0.0.0.0", "::1", "[::1]"].includes(parsed.hostname);
  if (loopback) {
    const address = getLanAddresses()[0]?.address;
    if (address) {
      const port = server.address()?.port || process.env.PORT || 3000;
      return `${protocol}//${address}:${port}`;
    }
  }
  return parsed ? parsed.origin : `http://localhost:${server.address()?.port || 3000}`;
}

app.get("/api/download-info", (req, res) => {
  res.set("Cache-Control", "no-store");
  const apkPath = resolveApkPath();
  const version = readAndroidVersion();
  const origin = resolveDownloadOrigin(req);
  const setupUrl = new URL("/android", origin).href;
  const qrUrl = `/api/download-qr.svg?v=${encodeURIComponent(version.versionCode || "1")}`;
  if (!apkPath) {
    return res.json({
      available: false,
      ...version,
      setupUrl,
      qrUrl,
    });
  }
  const digest = crypto.createHash("sha256").update(fs.readFileSync(apkPath)).digest("hex");
  return res.json({
    available: true,
    ...version,
    url: new URL("/download/android.apk", origin).href,
    setupUrl,
    qrUrl,
    fileName: "soundbeam.apk",
    sizeBytes: fs.statSync(apkPath).size,
    sha256: digest,
  });
});

app.get("/api/download-qr.svg", async (req, res) => {
  const apkPath = resolveApkPath();
  const origin = resolveDownloadOrigin(req);
  const targetUrl = new URL(apkPath ? "/download/android.apk" : "/android", origin).href;
  try {
    const qr = await QRCode.toString(targetUrl, {
      type: "svg", margin: 2, width: 256, color: { dark: "#06070a", light: "#ffffff" },
    });
    res.set("Cache-Control", "no-store").type("image/svg+xml").send(qr);
  } catch (error) {
    console.error("Could not generate APK download QR:", error);
    res.status(500).type("text").send("Could not generate the download QR.");
  }
});

const GITHUB_REPO_URL = "https://github.com/Nashid-k/SoundBeam";
const GITHUB_RELEASES_URL = `${GITHUB_REPO_URL}/releases/latest`;

function readPackageVersion() {
  try {
    const pkg = JSON.parse(fs.readFileSync(path.join(__dirname, "package.json"), "utf8"));
    return typeof pkg.version === "string" && pkg.version.trim() ? pkg.version.trim() : "0.5.0";
  } catch (_) {
    return "0.5.0";
  }
}

function resolveDesktopRelease(extension) {
  const dirs = [
    process.env.SOUNDBEAM_DIST_DIR,
    path.join(__dirname, "dist"),
  ].filter(Boolean);
  for (const dir of dirs) {
    if (!fs.existsSync(dir)) continue;
    try {
      const matches = fs.readdirSync(dir)
        .filter((name) => name.toLowerCase().endsWith(extension))
        .map((name) => path.join(dir, name))
        .filter((full) => fs.statSync(full).isFile())
        .sort((a, b) => fs.statSync(b).mtimeMs - fs.statSync(a).mtimeMs);
      if (matches.length > 0) return matches[0];
    } catch (_) {}
  }
  return null;
}

app.get("/api/release-info", (req, res) => {
  res.set("Cache-Control", "no-store");
  const version = readPackageVersion();
  const androidVersion = readAndroidVersion();
  const origin = resolveDownloadOrigin(req);
  const winPath = resolveDesktopRelease(".msi");
  const debPath = resolveDesktopRelease(".deb");
  const apkPath = resolveApkPath();

  res.json({
    version,
    githubRepoUrl: GITHUB_REPO_URL,
    githubReleasesUrl: GITHUB_RELEASES_URL,
    platforms: {
      windows: winPath ? {
        available: true,
        fileName: path.basename(winPath),
        sizeBytes: fs.statSync(winPath).size,
        url: new URL("/download/windows.msi", origin).href,
      } : { available: false, fallbackUrl: GITHUB_RELEASES_URL },
      linux: debPath ? {
        available: true,
        fileName: path.basename(debPath),
        sizeBytes: fs.statSync(debPath).size,
        url: new URL("/download/linux.deb", origin).href,
      } : { available: false, fallbackUrl: GITHUB_RELEASES_URL },
      android: apkPath ? {
        available: true,
        versionCode: androidVersion.versionCode,
        versionName: androidVersion.versionName,
        fileName: "soundbeam.apk",
        sizeBytes: fs.statSync(apkPath).size,
        url: new URL("/download/android.apk", origin).href,
        setupUrl: new URL("/android", origin).href,
        qrUrl: `/api/download-qr.svg?v=${encodeURIComponent(androidVersion.versionCode || "1")}`,
      } : {
        available: false,
        versionCode: androidVersion.versionCode,
        versionName: androidVersion.versionName,
        setupUrl: new URL("/android", origin).href,
        qrUrl: `/api/download-qr.svg?v=${encodeURIComponent(androidVersion.versionCode || "1")}`,
        fallbackUrl: GITHUB_RELEASES_URL,
      },
    },
  });
});

app.get("/api/web-version", (_req, res) => {
  const files = ["index.html", "host.html", "listen.html", "orb.js", "orb-scanner.js", "optical-codec.js"];
  const hash = crypto.createHash("sha256");
  for (const name of files) {
    const fullPath = path.join(__dirname, "public", name);
    if (fs.existsSync(fullPath)) hash.update(name).update(fs.readFileSync(fullPath));
  }
  res.set("Cache-Control", "no-store").json({ version: hash.digest("hex").slice(0, 16), generatedAt: Date.now() });
});

app.get("/api/health", (_req, res) => {
  res.set("Cache-Control", "no-store").json({
    ok: true,
    app: "soundbeam",
    platform: process.platform,
    pid: process.pid,
  });
});

app.get(["/icon.png", "/favicon.ico"], (_req, res) => {
  const iconPath = path.join(__dirname, "assets", "icon-256.png");
  if (!fs.existsSync(iconPath)) return res.status(404).end();
  res.sendFile(iconPath);
});

app.get("/", (_req, res) => {
  res.sendFile(path.join(__dirname, "public", "index.html"));
});

app.get(["/studio", "/host"], (_req, res) => {
  res.sendFile(path.join(__dirname, "public", "host.html"));
});

app.get("/join", (_req, res) => {
  res.sendFile(path.join(__dirname, "public", "listen.html"));
});

app.get("/android", (req, res) => {
  const apkPath = resolveApkPath();
  const version = readAndroidVersion();
  const origin = resolveDownloadOrigin(req);
  const joinUrl = new URL("/join", origin).href;
  const apkUrl = new URL("/download/android.apk", origin).href;
  const sizeLabel = apkPath ? `${(fs.statSync(apkPath).size / 1048576).toFixed(1)} MB` : "";
  res.set("Cache-Control", "no-store").type("html").send(`<!doctype html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0, viewport-fit=cover" />
  <title>SoundBeam for Android</title>
  <link rel="icon" href="/icon.png" />
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body {
      margin: 0; min-height: 100vh; padding: 24px 16px;
      display: grid; place-items: center;
      font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", system-ui, sans-serif;
      background: radial-gradient(48rem 28rem at 50% -10%, rgba(10,132,255,0.12), transparent 65%), #06070a;
      color: #f5f5f7;
    }
    .card {
      width: min(420px, 100%);
      padding: 28px 24px;
      border-radius: 26px;
      background: #12141a;
      border: 1px solid rgba(255,255,255,0.09);
      display: flex; flex-direction: column; gap: 14px; text-align: center;
    }
    .icon { width: 56px; height: 56px; border-radius: 14px; margin: 0 auto; border: 1px solid rgba(255,255,255,0.16); }
    h1 { margin: 0; font-size: 22px; font-weight: 600; letter-spacing: -0.02em; }
    p { margin: 0; font-size: 14px; line-height: 1.5; color: rgba(235,235,245,0.65); }
    .meta { font-size: 12px; color: rgba(235,235,245,0.45); font-variant-numeric: tabular-nums; }
    .btn {
      display: inline-flex; align-items: center; justify-content: center;
      min-height: 46px; padding: 11px 18px; border-radius: 999px;
      text-decoration: none; font-size: 15px; font-weight: 600;
      background: #0a84ff; color: #fff;
    }
    .btn.secondary { background: rgba(255,255,255,0.09); color: #f5f5f7; }
    .note { padding: 12px 14px; border-radius: 14px; background: #0d0f14; border: 1px solid rgba(255,255,255,0.08); font-size: 13px; color: rgba(235,235,245,0.68); }
  </style>
</head>
<body>
  <main class="card">
    <img class="icon" src="/icon.png" alt="SoundBeam" />
    <h1>SoundBeam for Android</h1>
    ${apkPath ? `
      <p>Download and install the native SoundBeam Android app with background screen-off playback and high-speed Camera2 Orb pairing.</p>
      <div class="meta">Version ${version.versionName} · ${sizeLabel}</div>
      <a class="btn" href="${apkUrl}">Download soundbeam.apk</a>
      <a class="btn secondary" href="${joinUrl}">Use Browser Scanner Instead</a>
    ` : `
      <p>The native APK binary is not yet compiled on this host. Connect right away using the mobile camera scanner, or build the APK on your host machine.</p>
      <div class="note">To bundle the APK on host, run <code>./scripts/build-android.sh</code>.</div>
      <a class="btn" href="${joinUrl}">Open Mobile Camera Scanner</a>
    `}
  </main>
</body>
</html>`);
});

app.get("/download/windows.msi", (_req, res) => {
  const winPath = resolveDesktopRelease(".msi");
  if (!winPath) return res.redirect(302, GITHUB_RELEASES_URL);
  res.set({ "Cache-Control": "no-store" }).download(winPath, path.basename(winPath), (error) => {
    if (!error) return;
    console.error("Failed to send Windows MSI:", error);
    if (res.headersSent) res.destroy(error);
    else res.status(500).send("Failed to download Windows installer.");
  });
});

app.get("/download/linux.deb", (_req, res) => {
  const debPath = resolveDesktopRelease(".deb");
  if (!debPath) return res.redirect(302, GITHUB_RELEASES_URL);
  res.set({ "Cache-Control": "no-store", "Content-Type": "application/vnd.debian.binary-package" }).download(debPath, path.basename(debPath), (error) => {
    if (!error) return;
    console.error("Failed to send Linux .deb:", error);
    if (res.headersSent) res.destroy(error);
    else res.status(500).send("Failed to download Linux package.");
  });
});

app.get("/download/android.apk", (_req, res) => {
  const apkPath = resolveApkPath();
  if (!apkPath) {
    return res.status(404).send("The Android app APK is not included in this installation.");
  }

  res.set({ "Cache-Control": "no-store", "Content-Type": "application/vnd.android.package-archive" }).download(apkPath, "soundbeam.apk", (error) => {
    if (!error) return;
    console.error("Failed to send the Android APK:", error);
    if (res.headersSent) res.destroy(error);
    else res.status(500).send("Failed to download the Android APK.");
  });
});

const ROOM = "audio-room";
const LISTENERS_ROOM = "audio-listeners";
const HOSTS_ROOM = "audio-hosts";
const HOST_NAME = os.hostname() || "Laptop Host";
let captureProcess = null;
let captureHostId = null;

const PAIRING_TTL_MS = 2 * 60 * 1000;
const pairingSessions = new Map();
const pairingAttemptsByAddress = new Map();

function allowPairingAttempt(address) {
  const now = Date.now();
  const key = formatAddress(address);
  const current = pairingAttemptsByAddress.get(key);
  if (!current || now - current.startedAt >= 60_000) {
    pairingAttemptsByAddress.set(key, { startedAt: now, count: 1 });
    return true;
  }
  if (current.count >= 8) return false;
  current.count += 1;
  return true;
}

function createPairingSession(serverUrl, hostId) {
  const parsed = new URL(serverUrl);
  if (!/^https?:$/.test(parsed.protocol) || parsed.username || parsed.password) throw new Error("Invalid host address.");
  const now = Date.now();
  for (const [id, session] of pairingSessions) {
    if (session.expiresAt <= now) pairingSessions.delete(id);
    else if (session.hostId === hostId && session.state === "displayed") {
      session.state = "cancelled";
    }
  }
  let token;
  do { token = crypto.randomBytes(3).toString("hex"); }
  while ([...pairingSessions.values()].some((item) => item.token === token));
  const session = {
    id: crypto.randomUUID(), token, serverUrl: parsed.origin,
    createdAt: now, expiresAt: now + PAIRING_TTL_MS, state: "displayed", deviceId: null, hostId,
  };
  pairingSessions.set(session.id, session);
  return session;
}

function findPairingByToken(candidate) {
  if (typeof candidate !== "string") return false;
  const clean = candidate.trim().toLowerCase();
  const now = Date.now();
  return [...pairingSessions.values()].find((session) => session.token === clean
    && session.expiresAt > now && session.state === "displayed"
    && io.sockets.sockets.get(session.hostId)?.data.role === "host") || null;
}

const reconnectSessions = new Map();
const RECONNECT_TTL_MS = 24 * 60 * 60 * 1000;

function reconnectTokenDigest(token) {
  if (typeof token !== "string" || !/^[0-9a-f]{64}$/i.test(token)) return null;
  return crypto.createHash("sha256").update(token.toLowerCase()).digest("hex");
}

function findReconnectSession(token) {
  const digest = reconnectTokenDigest(token);
  if (!digest) return null;
  const session = reconnectSessions.get(digest);
  if (!session) return null;
  if (session.expiresAt <= Date.now()) {
    reconnectSessions.delete(digest);
    return null;
  }
  return session;
}

function syncReconnectSession(socket) {
  const digest = socket.data.reconnectTokenDigest;
  if (!digest) return;
  const session = reconnectSessions.get(digest);
  if (!session) return;
  session.deviceName = socket.data.deviceName;
  session.clientType = socket.data.clientType;
  session.audioEnabled = Boolean(socket.data.audioEnabled);
  session.volume = clampVolume(socket.data.volume, 100);
  session.muted = Boolean(socket.data.muted);
  session.hostMuted = Boolean(socket.data.hostMuted);
  session.soundPreset = socket.data.soundPreset || "Balanced";
  session.expiresAt = Date.now() + RECONNECT_TTL_MS;
}

function sanitizeLabel(value, fallback, maxLen) {
  if (typeof value !== "string") return fallback;
  const cleaned = value.replace(/[\r\n\t]+/g, " ").trim().slice(0, maxLen);
  return cleaned || fallback;
}

function formatAddress(address) {
  if (typeof address !== "string") return "Unknown";
  return address.startsWith("::ffff:") ? address.slice(7) : address;
}

function clampVolume(value, fallback = 100) {
  const num = Number(value);
  if (!Number.isFinite(num)) return fallback;
  return Math.max(0, Math.min(100, Math.round(num)));
}

function isHostPresent() {
  return Array.from(io.sockets.sockets.values())
    .some((socket) => socket.data.role === "host");
}

function getListenersList() {
  return Array.from(io.sockets.sockets.values())
    .filter((socket) => socket.data.role === "listener")
    .map((socket) => ({
      id: socket.id,
      deviceName: socket.data.deviceName || "Listener Device",
      clientType: socket.data.clientType || "Browser",
      audioEnabled: Boolean(socket.data.audioEnabled),
      volume: clampVolume(socket.data.volume, 100),
      muted: Boolean(socket.data.muted),
      hostMuted: Boolean(socket.data.hostMuted),
      soundPreset: socket.data.soundPreset || "Balanced",
      oobVerified: Boolean(socket.data.oobVerified),
      pairingMethod: socket.data.pairingMethod || "Direct LAN",
      joinedAt: socket.data.joinedAt || Date.now(),
      ip: socket.data.ip || "Unknown",
    }));
}

function listenerCount() {
  return getListenersList().length;
}

function broadcastListenerCount() {
  const listeners = getListenersList();
  io.to(ROOM).emit("listener-count", listeners.length);
  io.to(ROOM).emit("listeners-updated", {
    count: listeners.length,
    listeners,
  });
}

function broadcastHostStatus() {
  io.to(LISTENERS_ROOM).emit("host-status", {
    hostPresent: isHostPresent(),
    hostName: HOST_NAME,
    sharing: Boolean(captureProcess),
    listenerCount: listenerCount(),
  });
}

function resolveMonitorSource() {
  const defaultSink = execFileSync("pactl", ["get-default-sink"], {
    encoding: "utf8",
    timeout: 3000,
  }).trim();
  if (!defaultSink) {
    throw new Error("No default audio output sink is configured.");
  }

  let monitorSource = `${defaultSink}.monitor`;
  try {
    const sinksOutput = execFileSync("pactl", ["list", "sinks"], {
      encoding: "utf8",
      timeout: 3000,
    });
    const sinkBlocks = sinksOutput.split(/\n(?=Sink #)/);
    for (const block of sinkBlocks) {
      const nameMatch = block.match(/^\s*Name:\s*(.+)$/m);
      if (nameMatch && nameMatch[1].trim() === defaultSink) {
        const monitorMatch = block.match(/^\s*Monitor Source:\s*(.+)$/m);
        if (monitorMatch && monitorMatch[1].trim()) {
          monitorSource = monitorMatch[1].trim();
        }
        break;
      }
    }
  } catch {
    // Fall back to <defaultSink>.monitor when detailed sink listing fails.
  }

  const sourcesOutput = execFileSync("pactl", ["list", "short", "sources"], {
    encoding: "utf8",
    timeout: 3000,
  });
  const availableSources = sourcesOutput
    .split("\n")
    .map((line) => line.split("\t")[1]?.trim())
    .filter(Boolean);
  if (!availableSources.includes(monitorSource)) {
    throw new Error(`Monitor source "${monitorSource}" is not available.`);
  }

  return monitorSource;
}

function computeStereoLevels(pcmBuffer) {
  let maxL = 0;
  let maxR = 0;
  // Sample every 16th frame for lightweight VU metering.
  const step = 64;
  for (let i = 0; i + 3 < pcmBuffer.length; i += step) {
    const l = Math.abs(pcmBuffer.readInt16LE(i));
    const r = Math.abs(pcmBuffer.readInt16LE(i + 2));
    if (l > maxL) maxL = l;
    if (r > maxR) maxR = r;
  }
  return {
    left: Math.min(1, Number((maxL / 32768).toFixed(3))),
    right: Math.min(1, Number((maxR / 32768).toFixed(3))),
  };
}

function emitAudioChunk(chunk) {
  const listeners = io.sockets.adapter.rooms.get(LISTENERS_ROOM);
  if (!listeners || listeners.size === 0) return;

  for (const socketId of listeners) {
    const listenerSocket = io.sockets.sockets.get(socketId);
    if (!listenerSocket || listenerSocket.data.hostMuted) continue;
    // Drop frames only when a listener's send queue backs up beyond ~0.4s.
    const writeBuffer = listenerSocket.conn?.writeBuffer;
    if (Array.isArray(writeBuffer) && writeBuffer.length > 40) continue;
    listenerSocket.emit("audio-chunk", chunk);
  }
}

function stopCapture() {
  const processToStop = captureProcess;
  const hostId = captureHostId;
  captureProcess = null;
  captureHostId = null;

  if (processToStop) processToStop.kill();
  io.to(ROOM).emit("audio-level", { left: 0, right: 0 });
  io.to(LISTENERS_ROOM).emit("share-stopped");
  if (hostId) io.to(hostId).emit("share-stopped");
}

function resolveWindowsCaptureBinary() {
  const candidates = [
    process.env.SOUNDBEAM_WIN_CAPTURE_BIN,
    process.env.SOUNDBEAM_RESOURCES_DIR
      ? path.join(process.env.SOUNDBEAM_RESOURCES_DIR, "win", "WasapiLoopback.exe")
      : null,
    path.join(__dirname, "desktop", "win", "WasapiLoopback.exe"),
  ].filter(Boolean);

  for (const candidate of candidates) {
    if (fs.existsSync(candidate)) return candidate;
  }

  const csSource = path.join(__dirname, "desktop", "win", "WasapiLoopback.cs");
  if (!fs.existsSync(csSource)) {
    throw new Error("Windows WASAPI capture helper source is missing.");
  }

  const cscCandidates = [
    path.join(process.env.SystemRoot || "C:\\Windows", "Microsoft.NET", "Framework64", "v4.0.30319", "csc.exe"),
    path.join(process.env.SystemRoot || "C:\\Windows", "Microsoft.NET", "Framework", "v4.0.30319", "csc.exe"),
  ];
  const cscExe = cscCandidates.find((p) => fs.existsSync(p));
  if (!cscExe) {
    throw new Error("Could not locate .NET Framework csc.exe or prebuilt WasapiLoopback.exe.");
  }

  const compiledOut = path.join(os.tmpdir(), "SoundBeam-WasapiLoopback.exe");
  execFileSync(cscExe, ["/nologo", "/optimize+", `/out:${compiledOut}`, csSource], {
    timeout: 15000,
  });
  return compiledOut;
}

function startCapture(socket) {
  if (socket.data.role !== "host") {
    socket.emit("share-error", { message: "Only the host can start audio sharing." });
    return;
  }

  if (captureProcess) {
    if (captureHostId === socket.id) socket.emit("share-started");
    else socket.emit("share-error", { message: "Another host is already sharing audio." });
    return;
  }

  let child;
  try {
    if (process.platform === "linux") {
      const monitorSource = resolveMonitorSource();
      child = spawn("parec", [
        "--record",
        "--raw",
        `--device=${monitorSource}`,
        "--format=s16le",
        "--rate=48000",
        "--channels=2",
        "--latency-msec=15",
      ]);
    } else if (process.platform === "win32") {
      const captureBin = resolveWindowsCaptureBinary();
      child = spawn(captureBin, [], { windowsHide: true });
    } else {
      socket.emit("share-error", {
        message: "Native system-audio capture currently supports Windows (WASAPI) and Linux (PulseAudio/PipeWire).",
      });
      return;
    }
  } catch (error) {
    socket.emit("share-error", {
      message: `Could not start system audio capture: ${error.message}`,
    });
    return;
  }

  captureProcess = child;
  captureHostId = socket.id;
  let pendingBytes = Buffer.alloc(0);
  let lastLevelAt = 0;

  child.stdout.on("data", (chunk) => {
    if (captureProcess !== child) return;
    const data = pendingBytes.length ? Buffer.concat([pendingBytes, chunk]) : chunk;
    const completeLength = data.length - (data.length % 4);
    if (completeLength > 0) {
      const pcm = Buffer.from(data.subarray(0, completeLength));
      emitAudioChunk(pcm);
      const now = Date.now();
      if (now - lastLevelAt >= 75) {
        lastLevelAt = now;
        io.to(ROOM).volatile.emit("audio-level", computeStereoLevels(pcm));
      }
    }
    pendingBytes = data.subarray(completeLength);
  });

  child.stderr.on("data", (chunk) => {
    console.error(`System audio capture: ${chunk.toString().trim()}`);
  });

  child.once("error", (error) => {
    if (captureProcess !== child) return;
    stopCapture();
    socket.emit("share-error", {
      message: `Could not start parec: ${error.message}`,
    });
  });

  child.once("close", (code, signal) => {
    if (captureProcess !== child) return;
    stopCapture();
    if (code !== 0) {
      socket.emit("share-error", {
        message: `System audio capture stopped unexpectedly (exit ${code ?? signal}).`,
      });
    }
  });

  socket.emit("share-started");
  io.to(LISTENERS_ROOM).emit("share-started");
}

io.on("connection", (socket) => {
  socket.on("join", (payload = {}) => {
    const role = payload.role === "host" ? "host" : "listener";
    let pairingSession = null;
    let reconnectSession = null;
    let isReconnection = false;
    let previousListenerSocket = null;
    if (role === "listener" && payload.reconnectToken) {
      reconnectSession = findReconnectSession(payload.reconnectToken);
      if (!reconnectSession) {
        socket.emit("reconnect.failed", { reason: "expired-or-revoked", at: Date.now() });
        socket.disconnect(true);
        return;
      }
      isReconnection = true;
    } else if (role === "listener" && payload.oobToken) {
      if (!allowPairingAttempt(socket.handshake.address)) {
        socket.emit("pairing.failed", { reason: "rate-limited", at: Date.now() });
        socket.disconnect(true);
        return;
      }
      pairingSession = findPairingByToken(payload.oobToken);
      if (!pairingSession) {
        socket.emit("pairing.failed", { reason: "expired-or-invalid", at: Date.now() });
        socket.disconnect(true);
        return;
      }
    }
    socket.data.role = role;
    if (role === "listener") {
      socket.data.deviceName = sanitizeLabel(payload.deviceName, "Listener Device", 48);
      socket.data.clientType = sanitizeLabel(payload.clientType, "Browser", 32);
      socket.data.audioEnabled = typeof payload.audioEnabled === "boolean" ? payload.audioEnabled : Boolean(reconnectSession?.audioEnabled);
      socket.data.volume = clampVolume(payload.volume, reconnectSession?.volume ?? 100);
      socket.data.muted = typeof payload.muted === "boolean" ? payload.muted : Boolean(reconnectSession?.muted);
      socket.data.hostMuted = Boolean(reconnectSession?.hostMuted);
      socket.data.soundPreset = sanitizeLabel(payload.soundPreset, reconnectSession?.soundPreset || "Balanced", 24);
      const oobMatched = Boolean(pairingSession || reconnectSession?.oobVerified);
      socket.data.pairingSessionId = pairingSession?.id || reconnectSession?.pairingSessionId || null;
      socket.data.oobVerified = oobMatched;
      socket.data.pairingMethod = pairingSession
        ? "Orb Optical"
        : sanitizeLabel(reconnectSession?.pairingMethod || payload.pairingMethod, "Direct LAN", 24);
      socket.data.joinedAt = reconnectSession?.joinedAt || Date.now();
      socket.data.ip = formatAddress(socket.handshake.address);

      const reconnectToken = isReconnection ? payload.reconnectToken : crypto.randomBytes(32).toString("hex");
      const digest = reconnectTokenDigest(reconnectToken);
      socket.data.reconnectTokenDigest = digest;
      if (reconnectSession?.socketId && reconnectSession.socketId !== socket.id) {
        previousListenerSocket = io.sockets.sockets.get(reconnectSession.socketId) || null;
      }
      reconnectSessions.set(digest, {
        ...(reconnectSession || {}),
        tokenDigest: digest,
        socketId: socket.id,
        deviceName: socket.data.deviceName,
        clientType: socket.data.clientType,
        audioEnabled: socket.data.audioEnabled,
        volume: socket.data.volume,
        muted: socket.data.muted,
        hostMuted: socket.data.hostMuted,
        soundPreset: socket.data.soundPreset,
        oobVerified: socket.data.oobVerified,
        pairingMethod: socket.data.pairingMethod,
        pairingSessionId: socket.data.pairingSessionId,
        joinedAt: socket.data.joinedAt,
        expiresAt: Date.now() + RECONNECT_TTL_MS,
      });
      socket.data.reconnectToken = reconnectToken;
    }
    socket.join(ROOM);
    socket.leave(LISTENERS_ROOM);
    socket.leave(HOSTS_ROOM);
    if (role === "listener") socket.join(LISTENERS_ROOM);
    if (role === "host") socket.join(HOSTS_ROOM);
    if (previousListenerSocket) previousListenerSocket.disconnect(true);

    const listeners = getListenersList();
    socket.emit("joined", {
      role,
      hostPresent: isHostPresent(),
      hostName: HOST_NAME,
      platform: process.platform,
      oobVerified: role === "listener" ? Boolean(socket.data.oobVerified) : undefined,
      sharing: Boolean(captureProcess),
      listenerCount: listeners.length,
      listeners,
      hostMuted: Boolean(socket.data.hostMuted),
      pairingSessionId: role === "listener" ? socket.data.pairingSessionId || null : null,
      reconnected: isReconnection,
      reconnectToken: role === "listener" ? socket.data.reconnectToken : undefined,
    });
    if (pairingSession) {
      pairingSession.state = "authenticating";
      pairingSession.sequence = (pairingSession.sequence || 0) + 1;
      io.to(pairingSession.hostId).emit("pairing.authenticating", {
        eventId: crypto.randomUUID(), sessionId: pairingSession.id,
        sequence: pairingSession.sequence, deviceId: socket.id, at: Date.now(),
      });
      pairingSession.state = "completed";
      pairingSession.deviceId = socket.id;
      pairingSession.completedAt = Date.now();
      io.to(pairingSession.hostId).emit("pairing.completed", {
        eventId: crypto.randomUUID(),
        sessionId: pairingSession.id,
        sequence: ++pairingSession.sequence,
        deviceId: socket.id,
        deviceName: socket.data.deviceName,
        clientType: socket.data.clientType,
        at: pairingSession.completedAt,
      });
    }
    broadcastListenerCount();
    if (role === "host") {
      broadcastHostStatus();
    } else {
      io.to(HOSTS_ROOM).emit("device-handshake", {
        id: socket.id,
        deviceName: socket.data.deviceName,
        clientType: socket.data.clientType,
        soundPreset: socket.data.soundPreset,
        oobVerified: Boolean(socket.data.oobVerified),
        pairingMethod: socket.data.pairingMethod,
        pairingSessionId: socket.data.pairingSessionId || null,
        reconnected: isReconnection,
        at: Date.now(),
      });
    }
  });

  socket.on("pairing.create", (payload = {}) => {
    if (socket.data.role !== "host") return;
    const now = Date.now();
    if (now - (socket.data.lastPairingCreatedAt || 0) < 1200) {
      socket.emit("pairing.failed", { reason: "rate-limited", message: "Wait a moment before creating another pairing Orb." });
      return;
    }
    socket.data.lastPairingCreatedAt = now;
    try {
      const session = createPairingSession(payload.serverUrl, socket.id);
      socket.emit("pairing.created", {
        sessionId: session.id,
        token: session.token,
        serverUrl: session.serverUrl,
        expiresAt: session.expiresAt,
        createdAt: session.createdAt,
        state: session.state,
      });
    } catch (error) {
      socket.emit("pairing.failed", { reason: "invalid-host-address", message: error.message });
    }
  });

  socket.on("pairing.cancel", ({ sessionId } = {}) => {
    if (socket.data.role !== "host" || typeof sessionId !== "string") return;
    const session = pairingSessions.get(sessionId);
    if (!session || session.hostId !== socket.id || session.state !== "displayed") return;
    session.state = "cancelled";
    session.cancelledAt = Date.now();
    socket.emit("pairing.cancelled", { sessionId, at: session.cancelledAt });
  });

  socket.on("listener-state", (payload = {}) => {
    if (socket.data.role !== "listener") return;
    if (typeof payload.audioEnabled === "boolean") {
      socket.data.audioEnabled = payload.audioEnabled;
    }
    if (payload.volume !== undefined) {
      socket.data.volume = clampVolume(payload.volume, socket.data.volume ?? 100);
    }
    if (typeof payload.muted === "boolean") {
      socket.data.muted = payload.muted;
    }
    const previousPreset = socket.data.soundPreset;
    if (typeof payload.soundPreset === "string" && payload.soundPreset.trim()) {
      socket.data.soundPreset = sanitizeLabel(payload.soundPreset, "Balanced", 24);
      if (socket.data.soundPreset !== previousPreset) {
        io.to(HOSTS_ROOM).emit("listener-tuning-changed", {
          id: socket.id,
          deviceName: socket.data.deviceName || "Listener Device",
          soundPreset: socket.data.soundPreset,
        });
      }
    }
    if (typeof payload.deviceName === "string" && payload.deviceName.trim()) {
      socket.data.deviceName = sanitizeLabel(payload.deviceName, socket.data.deviceName || "Listener Device", 48);
    }
    syncReconnectSession(socket);
    broadcastListenerCount();
  });

  socket.on("listener-ping", (payload = {}) => {
    if (socket.data.role !== "listener") return;
    const kind = payload.kind === "request-share" ? "request-share" : "ping";
    io.to(HOSTS_ROOM).emit("listener-activity", {
      id: socket.id,
      deviceName: socket.data.deviceName || "Listener Device",
      kind,
      at: Date.now(),
    });
  });

  socket.on("ping-listener", (payload = {}) => {
    if (socket.data.role !== "host" || typeof payload.listenerId !== "string") return;
    const target = io.sockets.sockets.get(payload.listenerId);
    if (!target || target.data.role !== "listener") return;
    target.emit("host-ping", { hostName: HOST_NAME, at: Date.now() });
  });

  socket.on("ping-all-listeners", () => {
    if (socket.data.role !== "host") return;
    io.to(LISTENERS_ROOM).emit("host-ping", { hostName: HOST_NAME, at: Date.now() });
  });

  socket.on("host-mute-listener", (payload = {}) => {
    if (socket.data.role !== "host" || typeof payload.listenerId !== "string") return;
    const target = io.sockets.sockets.get(payload.listenerId);
    if (!target || target.data.role !== "listener") return;
    target.data.hostMuted = Boolean(payload.muted);
    syncReconnectSession(target);
    target.emit("host-mute", { muted: target.data.hostMuted });
    broadcastListenerCount();
  });

  socket.on("disconnect-listener", (payload = {}) => {
    if (socket.data.role !== "host" || typeof payload.listenerId !== "string") return;
    const target = io.sockets.sockets.get(payload.listenerId);
    if (!target || target.data.role !== "listener") return;
    if (target.data.reconnectTokenDigest) reconnectSessions.delete(target.data.reconnectTokenDigest);
    target.emit("host-disconnect", { at: Date.now() });
    target.disconnect(true);
  });

  socket.on("start-sharing", () => startCapture(socket));

  socket.on("stop-sharing", () => {
    if (socket.id === captureHostId) stopCapture();
  });

  socket.on("disconnect", () => {
    const wasHost = socket.data.role === "host";
    if (wasHost) {
      for (const session of pairingSessions.values()) {
        if (session.hostId === socket.id && session.state === "displayed") session.state = "cancelled";
      }
    }
    if (socket.id === captureHostId) stopCapture();
    broadcastListenerCount();
    if (wasHost) broadcastHostStatus();
  });
});

const PORT = process.env.PORT || 3000;
server.listen(PORT, "0.0.0.0", () => {
  console.log(`SoundBeam running on http://0.0.0.0:${PORT}`);
  console.log(`Landing:  http://localhost:${PORT}/`);
  console.log(`Studio:   http://localhost:${PORT}/studio`);
  console.log(`Listener: http://localhost:${PORT}/join`);
});

let shuttingDown = false;
function shutdown() {
  if (shuttingDown) return;
  shuttingDown = true;
  stopCapture();
  const timeout = setTimeout(() => process.exit(1), 5000);
  timeout.unref();
  io.close(() => process.exit(0));
}

process.on("SIGINT", shutdown);
process.on("SIGTERM", shutdown);
