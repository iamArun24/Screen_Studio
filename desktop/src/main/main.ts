import { app, BrowserWindow, desktopCapturer, dialog, globalShortcut, ipcMain, protocol, screen, session, shell } from "electron";
import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import { Readable } from "node:stream";
import type { CaptureSource, PhoneCommand, ProjectFile, ProjectSummary } from "../shared/types";
import { CursorTracker } from "./cursorTracker";
import { PhoneServer } from "./phoneServer";

const isDev = !app.isPackaged;
const appRoot = path.resolve(__dirname, "..");
const PROJECTS_ROOT = path.join(app.getPath("documents"), "Studio Recorder");

protocol.registerSchemesAsPrivileged([
  { scheme: "studio-media", privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true, corsEnabled: true, bypassCSP: true } },
]);

let mainWindow: BrowserWindow | null = null;
let hudWindow: BrowserWindow | null = null;
let selectedSourceId: string | null = null;
const sourceDisplayIds = new Map<string, string>();
const cursorTracker = new CursorTracker();
let phone: PhoneServer;

function rendererUrl(hash = "") {
  const query = process.env.STUDIO_SMOKE_RECORD && !hash ? "?smoke=1" : "";
  return `file://${path.join(appRoot, "dist", "index.html").replace(/\\/g, "/")}${query}${hash ? `#${hash}` : ""}`;
}

function createMainWindow() {
  mainWindow = new BrowserWindow({
    width: 1360,
    height: 860,
    minWidth: 1080,
    minHeight: 700,
    backgroundColor: "#0e0f13",
    title: "Studio Recorder",
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      backgroundThrottling: false,
      contextIsolation: true,
      sandbox: false,
    },
  });
  void mainWindow.loadURL(rendererUrl());
  if (isDev) {
    mainWindow.webContents.on("console-message", (e) => {
      if (e.level === "warning" || e.level === "error" || e.message.startsWith("[smoke]")) console.log(`[renderer:${e.level}] ${e.message}`);
      const m = /^\[smoke\] capture (.+)$/.exec(e.message);
      if (m && process.env.STUDIO_SMOKE_DIR) {
        void mainWindow!.webContents.capturePage().then((img) => fs.writeFileSync(path.join(process.env.STUDIO_SMOKE_DIR!, `${m[1]}.png`), img.toPNG()));
      }
      if (e.message === "[smoke] quit") setTimeout(() => app.quit(), 800);
    });
    mainWindow.webContents.on("render-process-gone", (_e, d) => console.log(`[renderer gone] ${d.reason}`));
  }
  // Self-check mode used during development: screenshot the UI and exit.
  const smokeOut = process.env.STUDIO_SMOKE_OUT;
  if (smokeOut) {
    mainWindow.webContents.once("did-finish-load", () => {
      setTimeout(async () => {
        const img = await mainWindow!.webContents.capturePage();
        fs.writeFileSync(smokeOut, img.toPNG());
        console.log(`[smoke] screenshot saved ${smokeOut}`);
        app.quit();
      }, Number(process.env.STUDIO_SMOKE_DELAY ?? 5000));
    });
  }
  mainWindow.on("closed", () => {
    mainWindow = null;
    hudWindow?.close();
  });
}

async function createHud() {
  if (hudWindow && !hudWindow.isDestroyed()) return hudWindow;
  const area = screen.getPrimaryDisplay().workArea;
  const width = 300;
  const height = 64;
  hudWindow = new BrowserWindow({
    width,
    height,
    x: Math.round(area.x + (area.width - width) / 2),
    y: area.y + area.height - height - 24,
    show: false,
    frame: false,
    transparent: true,
    resizable: false,
    alwaysOnTop: true,
    skipTaskbar: true,
    focusable: true,
    hasShadow: false,
    webPreferences: { preload: path.join(__dirname, "preload.js"), contextIsolation: true, sandbox: false },
  });
  hudWindow.setAlwaysOnTop(true, "screen-saver");
  // Keep the HUD out of the recording (WDA_EXCLUDEFROMCAPTURE on Windows 10 2004+).
  hudWindow.setContentProtection(true);
  await hudWindow.loadURL(rendererUrl("hud"));
  hudWindow.on("closed", () => {
    hudWindow = null;
  });
  return hudWindow;
}

// ---------------- media protocol with HTTP range support ----------------

function registerMediaProtocol() {
  protocol.handle("studio-media", async (request) => {
    const url = new URL(request.url);
    const filePath = decodeURIComponent(url.pathname.replace(/^\//, ""));
    if (!isReadable(filePath)) return new Response("Forbidden", { status: 403 });
    let stat: fs.Stats;
    try {
      stat = await fsp.stat(filePath);
    } catch {
      return new Response("Not found", { status: 404 });
    }
    const type = filePath.endsWith(".mp4") ? "video/mp4" : filePath.endsWith(".json") ? "application/json" : filePath.endsWith(".png") ? "image/png" : filePath.endsWith(".jpg") || filePath.endsWith(".jpeg") ? "image/jpeg" : "application/octet-stream";
    const range = request.headers.get("range");
    const headers: Record<string, string> = { "Content-Type": type, "Accept-Ranges": "bytes", "Cache-Control": "no-cache" };
    const m = range ? /^bytes=(\d*)-(\d*)$/.exec(range.trim()) : null;
    if (m && (m[1] || m[2])) {
      let start = m[1] ? Number(m[1]) : 0;
      let end = m[2] ? Number(m[2]) : stat.size - 1;
      if (!m[1] && m[2]) {
        start = Math.max(0, stat.size - Number(m[2]));
        end = stat.size - 1;
      }
      end = Math.min(end, stat.size - 1);
      if (start > end || start >= stat.size) {
        return new Response(null, { status: 416, headers: { "Content-Range": `bytes */${stat.size}` } });
      }
      const stream = fs.createReadStream(filePath, { start, end });
      headers["Content-Range"] = `bytes ${start}-${end}/${stat.size}`;
      headers["Content-Length"] = String(end - start + 1);
      return new Response(Readable.toWeb(stream) as unknown as ReadableStream, { status: 206, headers });
    }
    headers["Content-Length"] = String(stat.size);
    return new Response(Readable.toWeb(fs.createReadStream(filePath)) as unknown as ReadableStream, { status: 200, headers });
  });
}

// Background images picked by the user may be *read* through studio-media://, never written/deleted.
const readOnlyGrants = new Set<string>();

function canonical(p: string) {
  // Resolve junctions/symlinks for existing paths (or their parent for new files).
  const resolved = path.resolve(p);
  try {
    return fs.realpathSync.native(resolved);
  } catch {
    try {
      return path.join(fs.realpathSync.native(path.dirname(resolved)), path.basename(resolved));
    } catch {
      return resolved;
    }
  }
}

function projectsRootCanonical() {
  fs.mkdirSync(PROJECTS_ROOT, { recursive: true });
  return fs.realpathSync.native(PROJECTS_ROOT);
}

/** True when `p` is strictly inside the projects folder (the root itself is not allowed). */
function isInsideProjects(p: string) {
  const rel = path.relative(projectsRootCanonical(), canonical(p));
  return rel !== "" && !rel.startsWith("..") && !path.isAbsolute(rel);
}

function isReadable(p: string) {
  return readOnlyGrants.has(canonical(p)) || isInsideProjects(p);
}

/** A project directory is a direct child of the projects root. */
function assertProjectDir(dir: string) {
  const rel = path.relative(projectsRootCanonical(), canonical(dir));
  if (!rel || rel.startsWith("..") || path.isAbsolute(rel) || rel.includes(path.sep)) throw new Error("Not a project folder");
}

// ---------------- file writers (recording + export) ----------------

const writers = new Map<number, number>();
let nextWriter = 1;

function openWriter(fullPath: string) {
  fs.mkdirSync(path.dirname(fullPath), { recursive: true });
  const fd = fs.openSync(fullPath, "w");
  const handle = nextWriter++;
  writers.set(handle, fd);
  return handle;
}

// ---------------- projects ----------------

function stamp(d = new Date()) {
  const p = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}.${p(d.getMinutes())}.${p(d.getSeconds())}`;
}

async function listProjects(): Promise<ProjectSummary[]> {
  await fsp.mkdir(PROJECTS_ROOT, { recursive: true });
  const entries = await fsp.readdir(PROJECTS_ROOT, { withFileTypes: true });
  const out: ProjectSummary[] = [];
  for (const e of entries) {
    if (!e.isDirectory()) continue;
    const dir = path.join(PROJECTS_ROOT, e.name);
    try {
      const proj = JSON.parse(await fsp.readFile(path.join(dir, "project.json"), "utf8")) as ProjectFile;
      const thumbPath = path.join(dir, "thumbnail.jpg");
      out.push({
        id: proj.id,
        name: proj.name,
        dir,
        createdAt: proj.createdAt,
        durationMs: proj.durationMs,
        thumbnail: fs.existsSync(thumbPath) ? mediaUrl(thumbPath) : null,
      });
    } catch {
      // not a project folder (or recording crashed before project.json was written)
    }
  }
  return out.sort((a, b) => b.createdAt - a.createdAt);
}

function mediaUrl(fullPath: string) {
  return `studio-media://local/${encodeURIComponent(fullPath)}`;
}

// ---------------- IPC ----------------

function sendToMain(channel: string, payload: unknown) {
  if (mainWindow && !mainWindow.isDestroyed()) mainWindow.webContents.send(channel, payload);
}

function registerIpc() {
  ipcMain.handle("sources:list", async (): Promise<CaptureSource[]> => {
    const sources = await desktopCapturer.getSources({
      types: ["screen", "window"],
      thumbnailSize: { width: 480, height: 270 },
      fetchWindowIcons: true,
    });
    const ownTitles = new Set(["Studio Recorder", ""]);
    return sources
      .filter((s) => !(s.id.startsWith("window:") && ownTitles.has(s.name)))
      .map((s) => {
        if (s.display_id) sourceDisplayIds.set(s.id, s.display_id);
        return {
          id: s.id,
          name: s.name,
          kind: s.id.startsWith("screen:") ? "screen" : "window",
          thumbnail: s.thumbnail.toDataURL(),
          appIcon: s.appIcon && !s.appIcon.isEmpty() ? s.appIcon.toDataURL() : null,
          displayId: s.display_id || undefined,
        } satisfies CaptureSource;
      });
  });

  ipcMain.handle("sources:select", (_e, id: string) => {
    selectedSourceId = id;
  });

  ipcMain.handle("project:create", async () => {
    const id = `rec-${Date.now().toString(36)}`;
    const dir = path.join(PROJECTS_ROOT, `Recording ${stamp()}`);
    await fsp.mkdir(dir, { recursive: true });
    return { projectId: id, dir };
  });

  ipcMain.handle("writer:open", (_e, dir: string, file: string) => {
    assertProjectDir(dir);
    if (!/^[\w.\- ]+$/.test(file)) throw new Error("Invalid file name");
    const full = path.join(dir, file);
    return openWriter(full);
  });
  ipcMain.handle("writer:openPath", (_e, fullPath: string) => {
    if (!exportTargets.has(path.resolve(fullPath))) throw new Error("Export path was not chosen by the user");
    return openWriter(fullPath);
  });
  ipcMain.handle("writer:write", async (_e, handle: number, position: number, data: Uint8Array) => {
    const fd = writers.get(handle);
    if (fd === undefined) throw new Error("Unknown writer");
    let done = 0;
    while (done < data.byteLength) {
      const n = await new Promise<number>((resolve, reject) =>
        fs.write(fd, data, done, data.byteLength - done, position + done, (err, written) => (err ? reject(err) : resolve(written))),
      );
      if (n <= 0) throw new Error("Disk write made no progress (disk full?)");
      done += n;
    }
  });
  ipcMain.handle("writer:close", (_e, handle: number) => {
    const fd = writers.get(handle);
    if (fd !== undefined) fs.closeSync(fd);
    writers.delete(handle);
  });

  ipcMain.handle("recording:started", (_e, projectId: string, sourceId: string, useCursorOverlay: boolean) => {
    phone.setScreenStart(projectId);
    void useCursorOverlay; // cursor data also drives auto-zoom, so it is always tracked
    cursorTracker.start(sourceId, sourceDisplayIds.get(sourceId));
    globalShortcut.register("CommandOrControl+Shift+2", () => sendToMain("hud:command", "stop"));
  });
  ipcMain.handle("recording:stopped", () => {
    globalShortcut.unregister("CommandOrControl+Shift+2");
    return cursorTracker.stop();
  });

  ipcMain.handle("project:save", async (_e, dir: string, project: ProjectFile) => {
    assertProjectDir(dir);
    // A phone HQ original may have finished importing before the renderer's first save.
    const orig = completedOriginals.get(canonical(dir));
    if (orig && project.camera && !project.camera.original) project.camera.original = orig;
    const tmp = path.join(dir, "project.json.tmp");
    await fsp.writeFile(tmp, JSON.stringify(project, null, 2));
    await fsp.rename(tmp, path.join(dir, "project.json"));
  });
  ipcMain.handle("project:load", async (_e, dir: string) => assertProjectDir(dir) ?? JSON.parse(await fsp.readFile(path.join(dir, "project.json"), "utf8")));
  ipcMain.handle("project:list", () => listProjects());
  ipcMain.handle("project:delete", async (_e, dir: string) => {
    assertProjectDir(dir);
    await shell.trashItem(dir);
  });
  ipcMain.handle("project:readJson", async (_e, dir: string, file: string) => {
    assertProjectDir(dir);
    if (!/^[\w.\- ]+\.json$/.test(file)) throw new Error("Invalid file name");
    try {
      return JSON.parse(await fsp.readFile(path.join(dir, file), "utf8"));
    } catch {
      return null;
    }
  });
  ipcMain.handle("shell:reveal", (_e, p: string) => shell.showItemInFolder(p));

  ipcMain.handle("dialog:export", async (_e, defaultName: string) => {
    if (process.env.STUDIO_SMOKE_EXPORT) {
      exportTargets.add(path.resolve(process.env.STUDIO_SMOKE_EXPORT));
      return process.env.STUDIO_SMOKE_EXPORT;
    }
    const res = await dialog.showSaveDialog(mainWindow!, {
      title: "Export video",
      defaultPath: path.join(app.getPath("videos"), defaultName),
      filters: [{ name: "MP4 video", extensions: ["mp4"] }],
    });
    if (res.canceled || !res.filePath) return null;
    exportTargets.add(path.resolve(res.filePath));
    return res.filePath;
  });
  ipcMain.handle("dialog:image", async () => {
    const res = await dialog.showOpenDialog(mainWindow!, {
      title: "Choose background image",
      properties: ["openFile"],
      filters: [{ name: "Images", extensions: ["png", "jpg", "jpeg", "webp"] }],
    });
    if (res.canceled || !res.filePaths[0]) return null;
    readOnlyGrants.add(canonical(res.filePaths[0]));
    return res.filePaths[0];
  });

  // HUD
  ipcMain.handle("hud:show", async () => {
    (await createHud()).showInactive();
  });
  ipcMain.handle("hud:hide", () => {
    hudWindow?.close();
  });
  ipcMain.on("hud:command", (_e, cmd: string) => {
    if (cmd === "pause") cursorTracker.pause();
    if (cmd === "resume") cursorTracker.resume();
    sendToMain("hud:command", cmd);
  });
  ipcMain.on("hud:state", (_e, state: unknown) => {
    if (hudWindow && !hudWindow.isDestroyed()) hudWindow.webContents.send("hud:state", state);
  });
  ipcMain.handle("window:minimize", () => mainWindow?.minimize());
  ipcMain.handle("window:restore", () => {
    if (!mainWindow) return;
    if (mainWindow.isMinimized()) mainWindow.restore();
    mainWindow.show();
    mainWindow.focus();
  });

  // Phone
  ipcMain.handle("phone:state", () => phone.getState());
  ipcMain.handle("phone:command", async (_e, cmd: PhoneCommand) => {
    switch (cmd.type) {
      case "selectLens": phone.selectLens(cmd.cameraId); break;
      case "setRecordQuality": phone.setRecordQuality(cmd.width, cmd.height, cmd.fps); break;
      case "startPreview": phone.startPreview(); break;
      case "stopPreview": phone.stopPreview(); break;
      case "startRecording": phone.startRecording(cmd.projectId); break;
      case "stopRecording": assertProjectDir(cmd.dir); phone.stopRecording(cmd.projectId, cmd.dir); break;
      case "retryAdb": phone.retryAdb(); break;
      case "regenerateToken": await phone.regenerateToken(); break;
    }
  });
  ipcMain.handle("media:url", (_e, dir: string, file: string) => mediaUrl(path.join(dir, file)));
}

const exportTargets = new Set<string>();
const completedOriginals = new Map<string, { file: string; width: number; height: number; offsetMs: number }>();

// ---------------- app lifecycle ----------------

app.whenReady().then(async () => {
  registerMediaProtocol();

  // getDisplayMedia() in the renderer resolves to the source picked in our own UI.
  session.defaultSession.setDisplayMediaRequestHandler(
    async (request, callback) => {
      let source: Electron.DesktopCapturerSource | undefined;
      try {
        const sources = await desktopCapturer.getSources({ types: ["screen", "window"] });
        // Exact match only: never silently record a different screen than the one picked.
        source = sources.find((s) => s.id === selectedSourceId);
      } catch {
        source = undefined;
      }
      if (!request.videoRequested || !source) {
        callback({});
        return;
      }
      callback({ video: source, ...(request.audioRequested && process.platform === "win32" ? { audio: "loopback" as const } : {}) });
    },
    { useSystemPicker: false },
  );
  session.defaultSession.setPermissionRequestHandler((_wc, permission, cb) => {
    cb(["media", "display-capture", "fullscreen", "clipboard-sanitized-write"].includes(permission));
  });

  phone = new PhoneServer(
    {
      onState: (s) => sendToMain("phone:state", s),
      onFrame: (f) => sendToMain("phone:frame", f),
      onTransfer: (t) => sendToMain("phone:transfer", t),
      onOriginalSaved: async (dir, info) => {
        completedOriginals.set(canonical(dir), info);
        try {
          const file = path.join(dir, "project.json");
          const proj = JSON.parse(await fsp.readFile(file, "utf8")) as ProjectFile;
          if (proj.camera) {
            proj.camera.original = info;
            await fsp.writeFile(file, JSON.stringify(proj, null, 2));
          }
        } catch {
          // project.json not written yet; the renderer merges the original when it saves.
        }
        sendToMain("phone:original", { dir, info });
      },
    },
    app.isPackaged ? process.resourcesPath : undefined,
    appRoot,
    path.join(PROJECTS_ROOT, "Phone Imports"),
  );
  await phone.start();

  registerIpc();
  createMainWindow();
  if (isDev) mainWindow?.webContents.on("before-input-event", (_e, input) => {
    if (input.key === "F12" && input.type === "keyDown") mainWindow?.webContents.toggleDevTools();
  });
});

app.on("window-all-closed", () => {
  phone?.stop();
  app.quit();
});
