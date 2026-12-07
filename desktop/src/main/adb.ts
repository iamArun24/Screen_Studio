import { execFile } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

export interface AdbStatus {
  available: boolean;
  devices: { serial: string; state: string }[];
  reverseOk: boolean;
}

function candidatePaths(resourcesPath: string | undefined, appRoot: string): string[] {
  const list: string[] = [];
  if (resourcesPath) list.push(path.join(resourcesPath, "adb", "adb.exe"));
  list.push(path.join(appRoot, "resources", "adb", "adb.exe"));
  const local = process.env.LOCALAPPDATA ?? path.join(os.homedir(), "AppData", "Local");
  list.push(path.join(local, "Android", "Sdk", "platform-tools", "adb.exe"));
  if (process.env.ANDROID_HOME) list.push(path.join(process.env.ANDROID_HOME, "platform-tools", "adb.exe"));
  if (process.env.ANDROID_SDK_ROOT) list.push(path.join(process.env.ANDROID_SDK_ROOT, "platform-tools", "adb.exe"));
  return list;
}

function run(adb: string, args: string[], timeoutMs = 8000): Promise<{ ok: boolean; out: string }> {
  return new Promise((resolve) => {
    execFile(adb, args, { timeout: timeoutMs, windowsHide: true }, (err, stdout, stderr) => {
      resolve({ ok: !err, out: `${stdout ?? ""}${stderr ?? ""}` });
    });
  });
}

/**
 * Keeps `adb reverse tcp:PORT tcp:PORT` applied to every authorised USB device so the phone app
 * can reach the desktop server at 127.0.0.1:PORT without any network setup.
 */
export class AdbBridge {
  private adbPath: string | null = null;
  private timer: NodeJS.Timeout | null = null;
  private reversed = new Set<string>();
  private busy = false;
  status: AdbStatus = { available: false, devices: [], reverseOk: false };

  constructor(
    private readonly port: number,
    private readonly resourcesPath: string | undefined,
    private readonly appRoot: string,
    private readonly onChange: (s: AdbStatus) => void,
  ) {}

  start() {
    this.adbPath = candidatePaths(this.resourcesPath, this.appRoot).find((p) => fs.existsSync(p)) ?? "adb";
    void this.tick();
    this.timer = setInterval(() => void this.tick(), 2500);
  }

  stop() {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
  }

  async forceRetry() {
    this.reversed.clear();
    await this.tick();
  }

  private async tick() {
    if (this.busy || !this.adbPath) return;
    this.busy = true;
    try {
      const res = await run(this.adbPath, ["devices"]);
      if (!res.ok) {
        this.update({ available: false, devices: [], reverseOk: false });
        return;
      }
      const devices = res.out
        .split(/\r?\n/)
        .slice(1)
        .map((l) => l.trim())
        .filter((l) => l && !l.startsWith("*"))
        .map((l) => {
          const [serial, state] = l.split(/\s+/);
          return { serial, state: state ?? "unknown" };
        });

      const ready = devices.filter((d) => d.state === "device");
      for (const serial of [...this.reversed]) {
        if (!ready.some((d) => d.serial === serial)) this.reversed.delete(serial);
      }
      for (const d of ready) {
        if (this.reversed.has(d.serial)) {
          // Verify the mapping still exists (e.g. after `adb kill-server` or a phone reboot).
          const list = await run(this.adbPath, ["-s", d.serial, "reverse", "--list"]);
          if (list.ok && list.out.includes(`tcp:${this.port}`)) continue;
          this.reversed.delete(d.serial);
        }
        const r = await run(this.adbPath, ["-s", d.serial, "reverse", `tcp:${this.port}`, `tcp:${this.port}`]);
        if (r.ok) this.reversed.add(d.serial);
      }
      this.update({
        available: true,
        devices,
        reverseOk: ready.length > 0 && ready.every((d) => this.reversed.has(d.serial)),
      });
    } finally {
      this.busy = false;
    }
  }

  private update(s: AdbStatus) {
    const changed = JSON.stringify(s) !== JSON.stringify(this.status);
    this.status = s;
    if (changed) this.onChange(s);
  }
}
