import { contextBridge, ipcRenderer, type IpcRendererEvent } from "electron";
import path from "node:path";

function on<T>(channel: string, cb: (v: T) => void) {
  const listener = (_e: IpcRendererEvent, v: T) => cb(v);
  ipcRenderer.on(channel, listener);
  return () => {
    ipcRenderer.removeListener(channel, listener);
  };
}

const api = {
  platform: process.platform,
  listSources: () => ipcRenderer.invoke("sources:list"),
  selectSource: (id: string) => ipcRenderer.invoke("sources:select", id),

  createProject: () => ipcRenderer.invoke("project:create"),
  openWriter: (dir: string, file: string) => ipcRenderer.invoke("writer:open", dir, file),
  openPathWriter: (fullPath: string) => ipcRenderer.invoke("writer:openPath", fullPath),
  write: (handle: number, position: number, data: Uint8Array) => ipcRenderer.invoke("writer:write", handle, position, data),
  closeWriter: (handle: number) => ipcRenderer.invoke("writer:close", handle),
  recordingStarted: (projectId: string, sourceId: string, useCursorOverlay: boolean) =>
    ipcRenderer.invoke("recording:started", projectId, sourceId, useCursorOverlay),
  recordingStopped: () => ipcRenderer.invoke("recording:stopped"),
  saveProject: (dir: string, project: unknown) => ipcRenderer.invoke("project:save", dir, project),
  loadProject: (dir: string) => ipcRenderer.invoke("project:load", dir),
  listProjects: () => ipcRenderer.invoke("project:list"),
  deleteProject: (dir: string) => ipcRenderer.invoke("project:delete", dir),
  revealInExplorer: (p: string) => ipcRenderer.invoke("shell:reveal", p),
  readJson: (dir: string, file: string) => ipcRenderer.invoke("project:readJson", dir, file),
  mediaUrl: (dir: string, file: string) => `studio-media://local/${encodeURIComponent(path.join(dir, file))}`,
  fileUrl: (fullPath: string) => `studio-media://local/${encodeURIComponent(fullPath)}`,
  chooseExportPath: (defaultName: string) => ipcRenderer.invoke("dialog:export", defaultName),
  chooseImage: () => ipcRenderer.invoke("dialog:image"),

  minimizeMain: () => ipcRenderer.invoke("window:minimize"),
  restoreMain: () => ipcRenderer.invoke("window:restore"),
  showHud: () => ipcRenderer.invoke("hud:show"),
  hideHud: () => ipcRenderer.invoke("hud:hide"),
  hudCommand: (cmd: string) => ipcRenderer.send("hud:command", cmd),
  onHudCommand: (cb: (cmd: string) => void) => on("hud:command", cb),
  sendHudState: (state: unknown) => ipcRenderer.send("hud:state", state),
  onHudState: (cb: (s: unknown) => void) => on("hud:state", cb),

  phoneState: () => ipcRenderer.invoke("phone:state"),
  phoneCommand: (cmd: unknown) => ipcRenderer.invoke("phone:command", cmd),
  onPhoneState: (cb: (s: unknown) => void) => on("phone:state", cb),
  onPhoneFrame: (cb: (f: unknown) => void) => on("phone:frame", cb),
  onPhoneTransfer: (cb: (t: unknown) => void) => on("phone:transfer", cb),
  onPhoneOriginal: (cb: (v: unknown) => void) => on("phone:original", cb),
};

contextBridge.exposeInMainWorld("studio", api);

export type PreloadApi = typeof api;
