const path = require("path");
const http = require("http");
const net = require("net");
const { spawn } = require("child_process");
const { app, BrowserWindow, dialog, shell } = require("electron");

let serverProcess = null;
let mainWindow = null;
let shuttingDown = false;

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on("second-instance", () => {
    if (!mainWindow) return;
    if (mainWindow.isMinimized()) mainWindow.restore();
    mainWindow.focus();
  });

  app.whenReady().then(async () => {
    try {
      const port = await startRelayServer();
      openWindow(port);
    } catch (error) {
      dialog.showErrorBox("Audio Relay could not start", error.message);
      app.quit();
    }
  });
}

app.on("before-quit", () => {
  shuttingDown = true;
  if (serverProcess && serverProcess.exitCode === null) {
    serverProcess.kill("SIGTERM");
  }
});

app.on("window-all-closed", () => app.quit());

async function startRelayServer() {
  for (let port = 3000; port < 3020; port += 1) {
    if (!(await isPortAvailable(port))) continue;

    const serverPath = path.join(__dirname, "..", "server.js");
    serverProcess = spawn(process.execPath, [serverPath], {
      env: {
        ...process.env,
        ELECTRON_RUN_AS_NODE: "1",
        PORT: String(port),
        SOUNDBEAM_RESOURCES_DIR: process.resourcesPath || "",
      },
      stdio: ["ignore", "ignore", "pipe"],
      windowsHide: true,
    });

    let spawnError = null;
    serverProcess.on("error", (error) => {
      spawnError = error;
    });
    serverProcess.stderr.on("data", (chunk) => {
      console.error(`Audio Relay server: ${chunk.toString().trim()}`);
    });

    for (let attempt = 0; attempt < 40; attempt += 1) {
      if (spawnError) throw spawnError;
      if (serverProcess.exitCode !== null) {
        throw new Error(`The relay server exited with code ${serverProcess.exitCode}.`);
      }
      if (await isRelayResponding(port)) return port;
      await new Promise((resolve) => setTimeout(resolve, 250));
    }

    serverProcess.kill("SIGTERM");
    serverProcess = null;
    throw new Error(`The relay server did not start on port ${port}.`);
  }

  throw new Error("No available port found between 3000 and 3019.");
}

function isPortAvailable(port) {
  return new Promise((resolve) => {
    const tester = net.createServer();
    tester.once("error", () => resolve(false));
    tester.listen(port, "0.0.0.0", () => {
      tester.close(() => resolve(true));
    });
  });
}

function isRelayResponding(port) {
  return new Promise((resolve) => {
    const request = http.get(`http://127.0.0.1:${port}/api/lan-addresses`, (response) => {
      response.resume();
      resolve(response.statusCode === 200);
    });
    request.setTimeout(500, () => request.destroy());
    request.on("error", () => resolve(false));
  });
}

function openWindow(port) {
  mainWindow = new BrowserWindow({
    width: 1180,
    height: 900,
    minWidth: 760,
    minHeight: 640,
    backgroundColor: "#060913",
    title: "SoundBeam",
    icon: path.join(__dirname, "..", "assets", "icon-256.png"),
    autoHideMenuBar: true,
    webPreferences: {
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  });

  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    if (url.startsWith("http://") || url.startsWith("https://")) {
      shell.openExternal(url);
    }
    return { action: "deny" };
  });

  mainWindow.on("closed", () => {
    mainWindow = null;
  });
  mainWindow.loadURL(`http://127.0.0.1:${port}/studio`);
}

process.on("exit", () => {
  if (!shuttingDown || !serverProcess || serverProcess.exitCode !== null) return;
  serverProcess.kill("SIGTERM");
});
