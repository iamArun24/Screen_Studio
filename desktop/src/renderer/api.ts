import type {
  CaptureSource,
  CursorTrack,
  PhoneCommand,
  PhoneMediaFrame,
  PhoneState,
  PhoneTransferState,
  ProjectFile,
  ProjectSummary,
  RecordingStartInfo,
} from "@shared/types";

export type HudState = { elapsedMs: number; paused: boolean; countdown: number | null };
export type HudCommand = "stop" | "pause" | "resume" | "cancel";

export interface StudioApi {
  platform: string;
  listSources(): Promise<CaptureSource[]>;
  selectSource(id: string): Promise<void>;
  createProject(): Promise<RecordingStartInfo>;
  openWriter(dir: string, file: string): Promise<number>;
  openPathWriter(fullPath: string): Promise<number>;
  write(handle: number, position: number, data: Uint8Array): Promise<void>;
  closeWriter(handle: number): Promise<void>;
  recordingStarted(projectId: string, sourceId: string, useCursorOverlay: boolean): Promise<void>;
  recordingStopped(): Promise<CursorTrack | null>;
  saveProject(dir: string, project: ProjectFile): Promise<void>;
  loadProject(dir: string): Promise<ProjectFile>;
  listProjects(): Promise<ProjectSummary[]>;
  deleteProject(dir: string): Promise<void>;
  revealInExplorer(path: string): Promise<void>;
  readJson<T>(dir: string, file: string): Promise<T | null>;
  mediaUrl(dir: string, file: string): string;
  fileUrl(fullPath: string): string;
  chooseExportPath(defaultName: string): Promise<string | null>;
  chooseImage(): Promise<string | null>;
  minimizeMain(): Promise<void>;
  restoreMain(): Promise<void>;
  showHud(): Promise<void>;
  hideHud(): Promise<void>;
  hudCommand(cmd: HudCommand): void;
  onHudCommand(cb: (cmd: HudCommand) => void): () => void;
  sendHudState(state: HudState): void;
  onHudState(cb: (s: HudState) => void): () => void;
  phoneState(): Promise<PhoneState>;
  phoneCommand(cmd: PhoneCommand): Promise<void>;
  onPhoneState(cb: (s: PhoneState) => void): () => void;
  onPhoneFrame(cb: (f: PhoneMediaFrame) => void): () => void;
  onPhoneTransfer(cb: (t: PhoneTransferState) => void): () => void;
  onPhoneOriginal(cb: (v: { dir: string; info: { file: string; width: number; height: number; offsetMs: number } }) => void): () => void;
}

declare global {
  interface Window {
    studio: StudioApi;
  }
}

export const studio: StudioApi = window.studio;
