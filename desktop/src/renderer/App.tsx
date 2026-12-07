import { useEffect, useRef, useState } from "react";
import { studio, type HudCommand } from "./api";
import { EditorView } from "./editor/EditorView";
import { RecorderView } from "./recorder/RecorderView";
import { type RecordingOptions, RecordingSession } from "./recorder/RecordingSession";

type View = { kind: "home" } | { kind: "editor"; dir: string };

export function App() {
  const [view, setView] = useState<View>({ kind: "home" });
  const [page, setPage] = useState<"capture" | "library">("capture");
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const session = useRef<RecordingSession | null>(null);
  const phase = useRef<"idle" | "preparing" | "countdown" | "recording" | "stopping">("idle");
  const cancelCountdown = useRef(false);

  // HUD commands (and the global Ctrl+Shift+2 shortcut) arrive here.
  useEffect(() => {
    return studio.onHudCommand((cmd: HudCommand) => {
      const s = session.current;
      if (cmd === "cancel" && phase.current === "countdown") {
        cancelCountdown.current = true;
        return;
      }
      if (!s || phase.current !== "recording") return;
      if (cmd === "pause") s.pause();
      else if (cmd === "resume") s.resume();
      else if (cmd === "stop") void stop(false);
      else if (cmd === "cancel") void stop(true);
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Development self-test: record 4 s of the screen, then open the editor.
  useEffect(() => {
    if (!new URLSearchParams(window.location.search).has("smoke")) return;
    (async () => {
      const sources = await studio.listSources();
      const screen = sources.find((s) => s.kind === "screen");
      console.log(`[smoke] sources=${sources.length}`);
      if (!screen) return console.log("[smoke] quit");
      await record({ sourceId: screen.id, sourceName: "Smoke test", fps: 30, hideSystemCursor: true, systemAudio: true, micDeviceId: null, camera: { kind: "none" }, phoneHq: false });
      console.log(`[smoke] recording phase=${phase.current}`);
      await new Promise((r) => setTimeout(r, 4000));
      await stop(false);
      console.log("[smoke] stopped");
    })().catch((e) => {
      console.log(`[smoke] error ${(e as Error).message}`);
      console.log("[smoke] quit");
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Push elapsed time to the HUD while recording.
  useEffect(() => {
    const h = setInterval(() => {
      const s = session.current;
      if (s && phase.current === "recording") studio.sendHudState({ elapsedMs: s.elapsedMs, paused: s.paused, countdown: null });
    }, 250);
    return () => clearInterval(h);
  }, []);

  const record = async (opts: RecordingOptions) => {
    if (phase.current !== "idle") return;
    phase.current = "preparing";
    setError(null);
    const s = new RecordingSession(opts);
    s.onFatalError = (msg) => {
      setError(`Recording problem: ${msg}. Saving what was captured.`);
      void stop(false);
    };
    session.current = s;
    try {
      setBusy("Preparing…");
      const prepared = await s.prepare();
      phase.current = "countdown";
      cancelCountdown.current = false;
      await studio.showHud();
      await studio.minimizeMain();
      for (let n = opts.countdownSeconds ?? 3; n >= 1; n--) {
        studio.sendHudState({ elapsedMs: 0, paused: false, countdown: n });
        await new Promise((r) => setTimeout(r, 1000));
        if (cancelCountdown.current) throw new Error("__cancelled__");
      }
      await s.start(prepared);
      phase.current = "recording";
      setBusy("Recording…");
      studio.sendHudState({ elapsedMs: 0, paused: false, countdown: null });
    } catch (e) {
      s.releaseDevices();
      session.current = null;
      phase.current = "idle";
      setBusy(null);
      await studio.hideHud();
      await studio.restoreMain();
      const msg = (e as Error).message;
      if (msg !== "__cancelled__") setError(`Could not start recording: ${msg}`);
    }
  };

  const stop = async (discard: boolean) => {
    const s = session.current;
    if (!s || phase.current !== "recording") return;
    phase.current = "stopping";
    await studio.hideHud();
    await studio.restoreMain();
    setBusy(discard ? "Discarding…" : "Saving recording…");
    try {
      if (discard) {
        await s.cancel();
        setView({ kind: "home" });
      } else {
        const dir = await s.stop();
        setView({ kind: "editor", dir });
      }
    } catch (e) {
      setError(`Saving failed: ${(e as Error).message}`);
    } finally {
      s.releaseDevices();
      session.current = null;
      phase.current = "idle";
      setBusy(null);
    }
  };

  return (
    <div className="app">
      {view.kind === "home" && (
        <header className="app-header">
          <span className="brand"><span className="brand-dot" />Studio Recorder</span>
          <nav className="workspace-nav" aria-label="Workspace">
            {(["capture", "library"] as const).map((item) => <button key={item} aria-current={item === page ? "page" : undefined} disabled={!!busy} onClick={() => setPage(item)}>{item === "capture" ? "Capture" : "Library"}</button>)}
          </nav>
        </header>
      )}
      {error && (
        <div className="error-banner" onClick={() => setError(null)}>{error} <span className="muted">(click to dismiss)</span></div>
      )}
      <div className="app-body">
        {view.kind === "home" ? (
          <RecorderView page={page} onLibrary={() => setPage("library")} busy={busy} onRecord={(o) => void record(o)} onOpenProject={(dir) => setView({ kind: "editor", dir })} />
        ) : (
          <EditorView key={view.dir} dir={view.dir} onBack={() => { setPage("library"); setView({ kind: "home" }); }} />
        )}
      </div>
      {busy && phase.current === "stopping" && (
        <div className="busy-overlay"><div className="busy-card">{busy}</div></div>
      )}
    </div>
  );
}
