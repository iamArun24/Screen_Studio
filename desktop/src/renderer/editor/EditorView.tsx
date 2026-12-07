import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { CursorTrack, EditorSettings, PhoneTransferState, ProjectFile, ZoomRegion } from "@shared/types";
import { studio } from "../api";
import { BACKGROUND_PRESETS, renderFrame } from "./compositor";
import { exportVideo, type ExportOptions, type ExportProgress } from "./exporter";
import { buildAutoZooms, cameraOffsetMs, effectiveTrim, formatTime, newId, normaliseProject, outputAspect } from "./model";
import { MotionModel } from "./motion";
import { Timeline } from "./Timeline";

type Snapshot = { zooms: ZoomRegion[]; settings: EditorSettings };
type Tab = "background" | "frame" | "cursor" | "camera" | "zoom";

export function EditorView({ dir, onBack }: { dir: string; onBack: () => void }) {
  const [project, setProject] = useState<ProjectFile | null>(null);
  const [cursor, setCursor] = useState<CursorTrack | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [timeMs, setTimeMs] = useState(0);
  const [playing, setPlaying] = useState(false);
  const [selectedZoom, setSelectedZoom] = useState<string | null>(null);
  const [tab, setTab] = useState<Tab>("background");
  const [transfer, setTransfer] = useState<PhoneTransferState | null>(null);
  const guideRef = useRef<HTMLDialogElement>(null);
  const [exportOpen, setExportOpen] = useState(false);
  const [bgImage, setBgImage] = useState<HTMLImageElement | null>(null);

  const screenRef = useRef<HTMLVideoElement>(null);
  const camRef = useRef<HTMLVideoElement>(null);
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const stageRef = useRef<HTMLDivElement>(null);
  const undoStack = useRef<Snapshot[]>([]);
  const redoStack = useRef<Snapshot[]>([]);
  const timeRef = useRef(0);
  const latestRef = useRef<{ project: ProjectFile; motion: MotionModel } | null>(null);

  // ---------- load ----------
  useEffect(() => {
    let alive = true;
    (async () => {
      try {
        const p = normaliseProject(await studio.loadProject(dir));
        const c = p.cursor ? await studio.readJson<CursorTrack>(dir, p.cursor) : null;
        if (!alive) return;
        setProject(p);
        setCursor(c);
        timeRef.current = p.settings.trimStartMs;
        setTimeMs(p.settings.trimStartMs);
      } catch (e) {
        setError(`Could not open project: ${(e as Error).message}`);
      }
    })();
    return () => {
      alive = false;
    };
  }, [dir]);

  // Phone HQ original transfer progress + completion.
  useEffect(() => {
    const off1 = studio.onPhoneTransfer((t) => {
      if (project && t.projectId === project.id) setTransfer(t);
    });
    const off2 = studio.onPhoneOriginal(({ dir: d, info }) => {
      if (d !== dir) return;
      setProject((p) => (p && p.camera ? { ...p, camera: { ...p.camera, original: info } } : p));
    });
    return () => {
      off1();
      off2();
    };
  }, [dir, project?.id]);

  // ---------- autosave ----------
  const unsaved = useRef<ProjectFile | null>(null);
  useEffect(() => {
    if (!project) return;
    unsaved.current = project;
    const h = setTimeout(() => {
      unsaved.current = null;
      void studio.saveProject(dir, project);
    }, 600);
    return () => clearTimeout(h);
  }, [project, dir]);
  // Flush pending edits when leaving the editor.
  useEffect(() => () => {
    if (unsaved.current) void studio.saveProject(dir, unsaved.current);
  }, [dir]);

  // ---------- background image ----------
  useEffect(() => {
    const path = project?.settings.background.kind === "image" ? project.settings.background.imagePath : null;
    if (!path) {
      setBgImage(null);
      return;
    }
    const img = new Image();
    img.onload = () => setBgImage(img);
    img.src = studio.fileUrl(path);
  }, [project?.settings.background.kind, project?.settings.background.imagePath]);

  // ---------- motion model (recomputed when inputs change) ----------
  const motion = useMemo(() => {
    if (!project) return null;
    return new MotionModel(cursor, project.zooms, project.settings, project.durationMs);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [cursor, project?.zooms, project?.settings.cursor, project?.settings.zoom, project?.durationMs]);

  const useOriginal = !!(project?.settings.camera.useOriginal && project?.camera?.original);
  const camFile = project?.camera ? (useOriginal ? project.camera.original!.file : project.camera.file) : null;
  const camOffset = project ? cameraOffsetMs(project, useOriginal) : 0;
  const trim = project ? effectiveTrim(project) : { start: 0, end: 0 };

  // ---------- mutations with undo ----------
  const snapshot = (p: ProjectFile): Snapshot => ({ zooms: p.zooms, settings: p.settings });
  const commit = useCallback((fn: (p: ProjectFile) => ProjectFile, record = true) => {
    setProject((p) => {
      if (!p) return p;
      if (record) {
        undoStack.current.push(snapshot(p));
        if (undoStack.current.length > 100) undoStack.current.shift();
        redoStack.current = [];
      }
      return fn(p);
    });
  }, []);
  const setSettings = (fn: (s: EditorSettings) => EditorSettings, record = true) => commit((p) => ({ ...p, settings: fn(p.settings) }), record);
  const undo = () => setProject((p) => {
    const prev = undoStack.current.pop();
    if (!p || !prev) return p;
    redoStack.current.push(snapshot(p));
    return { ...p, ...prev };
  });
  const redo = () => setProject((p) => {
    const next = redoStack.current.pop();
    if (!p || !next) return p;
    undoStack.current.push(snapshot(p));
    return { ...p, ...next };
  });

  // ---------- playback ----------
  const seek = useCallback((ms: number) => {
    timeRef.current = ms;
    setTimeMs(ms);
    const v = screenRef.current;
    if (v) v.currentTime = ms / 1000;
    const c = camRef.current;
    if (c) c.currentTime = Math.max(0, (ms - camOffset) / 1000);
  }, [camOffset]);

  const togglePlay = useCallback(() => {
    const v = screenRef.current;
    if (!v) return;
    if (v.paused) {
      if (timeRef.current < trim.start || timeRef.current >= trim.end - 50) seek(trim.start);
      void v.play();
      void camRef.current?.play().catch(() => undefined);
      setPlaying(true);
    } else {
      v.pause();
      camRef.current?.pause();
      setPlaying(false);
    }
  }, [seek, trim.end, trim.start]);

  // ---------- render loop ----------
  useEffect(() => {
    if (!project || !motion) return;
    let raf = 0;
    const canvas = canvasRef.current!;
    const ctx = canvas.getContext("2d", { alpha: false })!;
    const frame = () => {
      const v = screenRef.current;
      const cv = camRef.current;
      if (v && !v.paused) {
        const t = v.currentTime * 1000;
        if (t >= trim.end) {
          v.pause();
          cv?.pause();
          setPlaying(false);
        }
        timeRef.current = t;
        setTimeMs(t);
        if (cv && cv.readyState >= 2) {
          const camT = (t - camOffset) / 1000;
          if (camT < 0) {
            // Camera started after the screen: hold its first frame until it begins.
            if (!cv.paused) cv.pause();
            if (cv.currentTime !== 0) cv.currentTime = 0;
          } else {
            if (Math.abs(cv.currentTime - camT) > 0.12) cv.currentTime = camT;
            if (cv.paused && camT < cv.duration) void cv.play().catch(() => undefined);
          }
        }
      }
      // Size the canvas to the stage at device resolution, keeping the output aspect.
      const stage = stageRef.current;
      if (stage) {
        const aspect = outputAspect(project);
        const sw = stage.clientWidth;
        const sh = stage.clientHeight;
        let w = sw;
        let h = w / aspect;
        if (h > sh) {
          h = sh;
          w = h * aspect;
        }
        const dpr = Math.min(2, window.devicePixelRatio || 1);
        const pw = Math.max(2, Math.round(w * dpr));
        const ph = Math.max(2, Math.round(h * dpr));
        if (canvas.width !== pw || canvas.height !== ph) {
          canvas.width = pw;
          canvas.height = ph;
          canvas.style.width = `${Math.round(w)}px`;
          canvas.style.height = `${Math.round(h)}px`;
        }
      }
      const t = timeRef.current;
      const showCam = !!(cv && project.camera && cv.readyState >= 2 && cv.videoWidth > 0);
      renderFrame(ctx, {
        settings: project.settings,
        width: canvas.width,
        height: canvas.height,
        screen: v && v.readyState >= 2 ? v : null,
        screenW: v?.videoWidth || project.screen.width,
        screenH: v?.videoHeight || project.screen.height,
        camera: showCam ? cv : null,
        cameraW: cv?.videoWidth ?? 0,
        cameraH: cv?.videoHeight ?? 0,
        cam: motion.camera(t),
        cursor: motion.cursor(t),
        clicks: motion.activeClicks(t),
        backgroundImage: bgImage,
        prevCam: motion.camera(Math.max(0, t - 16)),
      });
      raf = requestAnimationFrame(frame);
    };
    raf = requestAnimationFrame(frame);
    return () => cancelAnimationFrame(raf);
  }, [project, motion, camOffset, trim.end, bgImage]);

  // ---------- keyboard ----------
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (!project || exportOpen || guideRef.current?.open || e.defaultPrevented) return;
      const tag = (e.target as HTMLElement).tagName;
      if (tag === "INPUT" || tag === "SELECT" || tag === "TEXTAREA") return;
      if (e.key === "?" || ((e.ctrlKey || e.metaKey) && e.code === "Slash")) {
        e.preventDefault();
        guideRef.current?.showModal();
      } else if (e.code === "Space" && tag !== "BUTTON") {
        e.preventDefault();
        togglePlay();
      } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "z") {
        e.preventDefault();
        if (e.shiftKey) redo();
        else undo();
      } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "y") {
        e.preventDefault();
        redo();
      } else if ((e.key === "Delete" || e.key === "Backspace") && selectedZoom) {
        commit((p) => ({ ...p, zooms: p.zooms.filter((z) => z.id !== selectedZoom) }));
        setSelectedZoom(null);
      } else if (e.key.toLowerCase() === "z" && !e.ctrlKey && !e.metaKey && !e.altKey) {
        addZoomAt(timeRef.current);
      } else if (e.key === "ArrowLeft") {
        seek(Math.max(0, timeRef.current - (e.shiftKey ? 5000 : 1000 / (project.screen.fps || 30))));
      } else if (e.key === "ArrowRight") {
        seek(Math.min(project?.durationMs ?? 0, timeRef.current + (e.shiftKey ? 5000 : 1000 / (project.screen.fps || 30))));
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  });

  const addZoomAt = (ms: number) => {
    if (!project) return;
    const start = Math.max(0, Math.min(project.durationMs - 250, Math.round(ms)));
    const end = Math.min(project.durationMs, start + 3000);
    const c = motion?.cursor(start);
    const z: ZoomRegion = { id: newId(), startMs: start, endMs: end, scale: project.settings.zoom.defaultScale, mode: "auto", focusX: c?.x ?? 0.5, focusY: c?.y ?? 0.5 };
    commit((p) => ({ ...p, zooms: [...p.zooms, z].sort((a, b) => a.startMs - b.startMs) }));
    setSelectedZoom(z.id);
    setTab("zoom");
  };

  if (error) return <div className="editor-error"><p>{error}</p><button onClick={onBack}>Back</button></div>;
  if (!project || !motion) return <div className="editor-loading">Loading project…</div>;

  latestRef.current = { project, motion };
  const s = project.settings;
  const zoom = project.zooms.find((z) => z.id === selectedZoom) ?? null;
  const updateZoom = (z: ZoomRegion, record = true) => commit((p) => ({ ...p, zooms: p.zooms.map((x) => (x.id === z.id ? z : x)) }), record);

  return (
    <div className="editor">
      <header className="editor-top">
        <button className="ghost" onClick={onBack}>← Library</button>
        <input className="title-input" aria-label="Recording title" value={project.name} onChange={(e) => commit((p) => ({ ...p, name: e.target.value }), false)} />
        <span className="spacer" />
        {transfer && transfer.status !== "done" && (
          <span className={`transfer ${transfer.status}`}>
            {transfer.status === "failed"
              ? `Phone HQ transfer failed: ${transfer.error ?? ""}`
              : transfer.status === "waiting"
                ? `Waiting for phone HQ video…${transfer.error ? ` (${transfer.error})` : ""}`
                : `Importing phone HQ video ${Math.round((transfer.bytes / Math.max(1, transfer.total)) * 100)}%`}
          </span>
        )}
        <button className="ghost" title="Keyboard shortcuts (?)" onClick={() => guideRef.current?.showModal()}>Shortcuts</button>
        <button className="ghost" onClick={undo} title="Undo (Ctrl+Z)">↶</button>
        <button className="ghost" onClick={redo} title="Redo (Ctrl+Shift+Z)">↷</button>
        <button className="ghost" onClick={() => void studio.revealInExplorer(`${dir}\\project.json`)}>Show files</button>
        <button className="primary" onClick={() => setExportOpen(true)}>Export</button>
      </header>

      <div className="editor-main">
        <div className="preview-col">
          <div className="stage" ref={stageRef}>
            <canvas ref={canvasRef} onClick={togglePlay} />
          </div>
          <div className="transport">
            <button className="play" aria-label={playing ? "Pause" : "Play"} onClick={togglePlay}>{playing ? "❚❚" : "▶"}</button>
            <span className="time">{formatTime(timeMs - trim.start, true)} / {formatTime(trim.end - trim.start, true)}</span>
            <span className="spacer" />
            <button className="ghost small" onClick={() => addZoomAt(timeMs)}>+ Zoom at playhead (Z)</button>
          </div>
        </div>

        <aside className="inspector">
          <nav className="inspector-tabs">
            {(["background", "frame", "cursor", "camera", "zoom"] as Tab[]).map((t) => (
              <button key={t} className={tab === t ? "on" : ""} onClick={() => setTab(t)}>{t[0].toUpperCase() + t.slice(1)}</button>
            ))}
          </nav>
          <div className="inspector-body" key={tab}>
            {tab === "background" && (
              <>
                <div className="seg">
                  {(["gradient", "solid", "image"] as const).map((k) => (
                    <button key={k} className={s.background.kind === k ? "on" : ""} onClick={() => setSettings((x) => ({ ...x, background: { ...x.background, kind: k } }))}>{k}</button>
                  ))}
                </div>
                {s.background.kind === "gradient" && (
                  <div className="swatches">
                    {BACKGROUND_PRESETS.map((b) => (
                      <button
                        key={b.id}
                        title={b.name}
                        className={`swatch ${s.background.preset === b.id ? "on" : ""}`}
                        style={{ background: `linear-gradient(${b.angle}deg, ${b.stops.join(",")})` }}
                        onClick={() => setSettings((x) => ({ ...x, background: { ...x.background, preset: b.id } }))}
                      />
                    ))}
                  </div>
                )}
                {s.background.kind === "solid" && (
                  <div className="row"><label>Color</label><input type="color" value={s.background.color} onChange={(e) => setSettings((x) => ({ ...x, background: { ...x.background, color: e.target.value } }), false)} /></div>
                )}
                {s.background.kind === "image" && (
                  <>
                    <button className="ghost" onClick={async () => {
                      const p = await studio.chooseImage();
                      if (p) setSettings((x) => ({ ...x, background: { ...x.background, imagePath: p } }));
                    }}>{s.background.imagePath ? "Change image…" : "Choose image…"}</button>
                    <Slider label="Blur" min={0} max={1} step={0.05} value={s.background.blur} onChange={(v, c) => setSettings((x) => ({ ...x, background: { ...x.background, blur: v } }), c)} />
                  </>
                )}
              </>
            )}

            {tab === "frame" && (
              <>
                <div className="row"><label>Aspect</label>
                  <select value={s.aspect} onChange={(e) => setSettings((x) => ({ ...x, aspect: e.target.value as EditorSettings["aspect"] }))}>
                    <option value="auto">Auto (screen)</option>
                    <option value="16:9">16:9 · YouTube</option>
                    <option value="9:16">9:16 · Reels / Shorts</option>
                    <option value="1:1">1:1 · Square</option>
                    <option value="4:3">4:3</option>
                  </select>
                </div>
                <Slider label="Padding" min={0} max={0.2} step={0.005} value={s.padding} onChange={(v, c) => setSettings((x) => ({ ...x, padding: v }), c)} />
                <Slider label="Roundness" min={0} max={48} step={1} value={s.radius} onChange={(v, c) => setSettings((x) => ({ ...x, radius: v }), c)} />
                <Slider label="Shadow" min={0} max={1} step={0.05} value={s.shadow} onChange={(v, c) => setSettings((x) => ({ ...x, shadow: v }), c)} />
                <Slider label="Motion blur" min={0} max={1} step={0.05} value={s.motionBlur} onChange={(v, c) => setSettings((x) => ({ ...x, motionBlur: v }), c)} />
              </>
            )}

            {tab === "cursor" && (
              <>
                {!cursor && <p className="muted">No cursor data was recorded for this clip.</p>}
                <Toggle label="Show cursor" value={s.cursor.visible} onChange={(v) => setSettings((x) => ({ ...x, cursor: { ...x.cursor, visible: v } }))} />
                <Slider label="Size" min={0.6} max={3} step={0.05} value={s.cursor.size} onChange={(v, c) => setSettings((x) => ({ ...x, cursor: { ...x.cursor, size: v } }), c)} />
                <Slider label="Smoothing" min={0} max={1} step={0.05} value={s.cursor.smoothing} onChange={(v, c) => setSettings((x) => ({ ...x, cursor: { ...x.cursor, smoothing: v } }), c)} />
                <Toggle label="Click effect" value={s.cursor.clickEffect} onChange={(v) => setSettings((x) => ({ ...x, cursor: { ...x.cursor, clickEffect: v } }))} />
                <Toggle label="Hide when idle" value={s.cursor.hideWhenIdle} onChange={(v) => setSettings((x) => ({ ...x, cursor: { ...x.cursor, hideWhenIdle: v } }))} />
              </>
            )}

            {tab === "camera" && (
              <>
                {!project.camera && <p className="muted">This recording has no camera.</p>}
                {project.camera && (
                  <>
                    <Toggle label="Show camera" value={s.camera.visible} onChange={(v) => setSettings((x) => ({ ...x, camera: { ...x.camera, visible: v } }))} />
                    <div className="seg">
                      {(["circle", "rounded", "square"] as const).map((k) => (
                        <button key={k} className={s.camera.shape === k ? "on" : ""} onClick={() => setSettings((x) => ({ ...x, camera: { ...x.camera, shape: k } }))}>{k}</button>
                      ))}
                    </div>
                    <div className="pos-grid">
                      {(["top-left", "top-right", "bottom-left", "bottom-right"] as const).map((k) => (
                        <button key={k} className={s.camera.position === k ? "on" : ""} onClick={() => setSettings((x) => ({ ...x, camera: { ...x.camera, position: k } }))}>{k.replace("-", " ")}</button>
                      ))}
                    </div>
                    <Slider label="Size" min={0.12} max={0.5} step={0.01} value={s.camera.size} onChange={(v, c) => setSettings((x) => ({ ...x, camera: { ...x.camera, size: v } }), c)} />
                    <Slider label="Border" min={0} max={12} step={1} value={s.camera.border} onChange={(v, c) => setSettings((x) => ({ ...x, camera: { ...x.camera, border: v } }), c)} />
                    <Toggle label="Mirror" value={s.camera.mirror} onChange={(v) => setSettings((x) => ({ ...x, camera: { ...x.camera, mirror: v } }))} />
                    <Toggle label="Shadow" value={s.camera.shadow} onChange={(v) => setSettings((x) => ({ ...x, camera: { ...x.camera, shadow: v } }))} />
                    {project.camera.source === "phone" && (
                      <Toggle
                        label={project.camera.original ? `Use phone HQ original (${project.camera.original.width}×${project.camera.original.height})` : "Use phone HQ original (not imported yet)"}
                        value={s.camera.useOriginal && !!project.camera.original}
                        onChange={(v) => setSettings((x) => ({ ...x, camera: { ...x.camera, useOriginal: v } }))}
                      />
                    )}
                    <Slider label="Sync nudge (ms)" min={-1000} max={1000} step={10} value={s.camera.nudgeMs} onChange={(v, c) => setSettings((x) => ({ ...x, camera: { ...x.camera, nudgeMs: v } }), c)} />
                  </>
                )}
              </>
            )}

            {tab === "zoom" && (
              <>
                <Slider label="Default zoom" min={1.2} max={4} step={0.1} value={s.zoom.defaultScale} onChange={(v, c) => setSettings((x) => ({ ...x, zoom: { ...x.zoom, defaultScale: v } }), c)} />
                <Slider label="Animation speed" min={0.4} max={2} step={0.05} value={s.zoom.speed} onChange={(v, c) => setSettings((x) => ({ ...x, zoom: { ...x.zoom, speed: v } }), c)} />
                <div className="btn-row">
                  <button className="ghost" disabled={!cursor} onClick={() => commit((p) => ({ ...p, zooms: cursor ? buildAutoZooms(cursor, p.durationMs, p.settings.zoom.defaultScale) : p.zooms }))}>Auto-zoom from clicks</button>
                  <button className="ghost" onClick={() => commit((p) => ({ ...p, zooms: [] }))}>Remove all</button>
                </div>
                {zoom ? (
                  <div className="zoom-edit">
                    <h4>Selected zoom · {formatTime(zoom.startMs, true)} – {formatTime(zoom.endMs, true)}</h4>
                    <Slider label="Zoom" min={1.1} max={5} step={0.1} value={zoom.scale} onChange={(v, c) => updateZoom({ ...zoom, scale: v }, c)} />
                    <div className="seg">
                      <button className={zoom.mode === "auto" ? "on" : ""} onClick={() => updateZoom({ ...zoom, mode: "auto" })}>Follow cursor</button>
                      <button className={zoom.mode === "fixed" ? "on" : ""} onClick={() => updateZoom({ ...zoom, mode: "fixed" })}>Fixed point</button>
                    </div>
                    {zoom.mode === "fixed" && (
                      <FocusPicker x={zoom.focusX} y={zoom.focusY} onChange={(x, y, c) => updateZoom({ ...zoom, focusX: x, focusY: y }, c)} />
                    )}
                    <button className="danger" onClick={() => { commit((p) => ({ ...p, zooms: p.zooms.filter((z) => z.id !== zoom.id) })); setSelectedZoom(null); }}>Delete zoom</button>
                  </div>
                ) : (
                  <p className="muted">Select a zoom on the timeline, double-click the zoom track or press Z to add one.</p>
                )}
              </>
            )}
          </div>
        </aside>
      </div>

      <Timeline
        durationMs={project.durationMs}
        timeMs={timeMs}
        trimStart={trim.start}
        trimEnd={trim.end}
        zooms={project.zooms}
        clicks={cursor?.clicks ?? []}
        selectedId={selectedZoom}
        onSeek={seek}
        onTrim={(a, b, c) => setSettings((x) => ({ ...x, trimStartMs: Math.round(a), trimEndMs: Math.round(b) >= project.durationMs - 5 ? null : Math.round(b) }), c)}
        onZoomChange={(z, c) => updateZoom(z, c)}
        onSelect={(id) => { setSelectedZoom(id); if (id) setTab("zoom"); }}
        onAddZoom={addZoomAt}
      />

      <video ref={screenRef} src={studio.mediaUrl(dir, project.screen.file)} preload="auto" style={{ display: "none" }} onLoadedData={() => seek(timeRef.current)} onEnded={() => { camRef.current?.pause(); setPlaying(false); }} />
      {camFile && <video ref={camRef} key={camFile} src={studio.mediaUrl(dir, camFile)} preload="auto" muted style={{ display: "none" }} onLoadedData={(e) => { e.currentTarget.currentTime = Math.max(0, (timeRef.current - camOffset) / 1000); }} />}

      {new URLSearchParams(window.location.search).has("smoke") && (
        <SmokeExport
          latest={() => latestRef.current!}
          dir={dir}
          seek={seek}
          addZoom={() => commit((pp) => ({ ...pp, zooms: [{ id: "smoke", startMs: 500, endMs: 3600, scale: 2.2, mode: "fixed", focusX: 0.25, focusY: 0.3 }] }))}
        />
      )}
      <dialog className="shortcut-guide" ref={guideRef} aria-labelledby="shortcut-title">
        <header><h2 id="shortcut-title">Editor shortcuts</h2><form method="dialog"><button aria-label="Close shortcuts">Close</button></form></header>
        <dl>{[
          ["Play or pause", "Space"], ["Step one frame", "← / →"], ["Skip five seconds", "Shift + ← / →"],
          ["Add zoom at playhead", "Z"], ["Remove selected zoom", "Delete"], ["Undo", "Ctrl + Z"],
          ["Redo", "Ctrl + Shift + Z"], ["Show shortcuts", "Ctrl + /"], ["Close guide", "Esc"]
        ].map(([action, keys]) => <div key={action}><dt>{action}</dt><dd><kbd>{keys}</kbd></dd></div>)}</dl>
      </dialog>
      {exportOpen && <ExportDialog project={project} dir={dir} motion={motion} bgImage={bgImage} onClose={() => setExportOpen(false)} />}
    </div>
  );
}

// ---------- small controls ----------

function Slider(p: { label: string; min: number; max: number; step: number; value: number; onChange: (v: number, commit: boolean) => void }) {
  const [start, setStart] = useState(true);
  return (
    <div className="slider">
      <div className="slider-head"><label>{p.label}</label><span>{Number.isInteger(p.step) ? p.value : p.value.toFixed(2)}</span></div>
      <input
        type="range"
        min={p.min}
        max={p.max}
        step={p.step}
        value={p.value}
        onPointerDown={() => setStart(true)}
        onChange={(e) => {
          // Record one undo step per drag gesture, not per pixel.
          p.onChange(Number(e.target.value), start);
          setStart(false);
        }}
      />
    </div>
  );
}

function Toggle(p: { label: string; value: boolean; onChange: (v: boolean) => void }) {
  return (
    <label className="toggle-row">
      <input type="checkbox" checked={p.value} onChange={(e) => p.onChange(e.target.checked)} />
      <span>{p.label}</span>
    </label>
  );
}

function FocusPicker(p: { x: number; y: number; onChange: (x: number, y: number, commit: boolean) => void }) {
  const ref = useRef<HTMLDivElement>(null);
  const set = (e: React.PointerEvent, commit: boolean) => {
    const r = ref.current!.getBoundingClientRect();
    p.onChange(Math.min(1, Math.max(0, (e.clientX - r.left) / r.width)), Math.min(1, Math.max(0, (e.clientY - r.top) / r.height)), commit);
  };
  return (
    <div
      className="focus-picker"
      ref={ref}
      onPointerDown={(e) => { (e.target as HTMLElement).setPointerCapture(e.pointerId); set(e, true); }}
      onPointerMove={(e) => { if (e.buttons) set(e, false); }}
    >
      <div className="focus-dot" style={{ left: `${p.x * 100}%`, top: `${p.y * 100}%` }} />
    </div>
  );
}

function SmokeExport(p: { latest: () => { project: ProjectFile; motion: MotionModel }; dir: string; addZoom: () => void; seek: (ms: number) => void }) {
  useEffect(() => {
    (async () => {
      await new Promise((r) => setTimeout(r, 2500));
      console.log("[smoke] capture editor");
      await new Promise((r) => setTimeout(r, 500));
      p.addZoom();
      await new Promise((r) => setTimeout(r, 600));
      p.seek(2200);
      await new Promise((r) => setTimeout(r, 1200));
      console.log("[smoke] capture editor-zoom");
      await new Promise((r) => setTimeout(r, 800));
      const path = await studio.chooseExportPath("smoke.mp4");
      if (!path) return console.log("[smoke] quit");
      const t0 = performance.now();
      try {
        const { project, motion } = p.latest();
        await exportVideo(project, p.dir, motion, null, { path, resolution: 720, fps: 30, quality: "medium" }, () => undefined, { cancelled: false });
        console.log(`[smoke] export-done ${Math.round(performance.now() - t0)}ms`);
      } catch (e) {
        console.log(`[smoke] export-error ${(e as Error).message}`);
      }
      console.log("[smoke] quit");
    })();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  return null;
}

function ExportDialog(p: { project: ProjectFile; dir: string; motion: MotionModel; bgImage: HTMLImageElement | null; onClose: () => void }) {
  const [res, setRes] = useState<ExportOptions["resolution"]>(1080);
  const [fps, setFps] = useState<ExportOptions["fps"]>(p.project.screen.fps >= 60 ? 60 : 30);
  const [quality, setQuality] = useState<ExportOptions["quality"]>("high");
  const [progress, setProgress] = useState<ExportProgress | null>(null);
  const [status, setStatus] = useState<"idle" | "running" | "done" | "error">("idle");
  const [message, setMessage] = useState("");
  const [outPath, setOutPath] = useState<string | null>(null);
  const signal = useRef({ cancelled: false });

  const run = async () => {
    const safe = p.project.name.replace(/[\\/:*?"<>|]+/g, "-").trim() || "Recording";
    const path = await studio.chooseExportPath(`${safe}.mp4`);
    if (!path) return;
    setOutPath(path);
    setStatus("running");
    signal.current = { cancelled: false };
    try {
      await exportVideo(p.project, p.dir, p.motion, p.bgImage, { path, resolution: res, fps, quality }, setProgress, signal.current);
      setStatus("done");
    } catch (e) {
      setStatus("error");
      setMessage((e as Error).message);
    }
  };

  return (
    <div className="modal-back">
      <div className="modal">
        <h3>Export video</h3>
        {status === "idle" && (
          <>
            <div className="row"><label>Resolution</label>
              <select value={res} onChange={(e) => setRes(Number(e.target.value) as ExportOptions["resolution"])}>
                <option value={720}>720p</option><option value={1080}>1080p</option><option value={1440}>1440p</option><option value={2160}>4K</option>
              </select>
            </div>
            <div className="row"><label>Frame rate</label>
              <select value={fps} onChange={(e) => setFps(Number(e.target.value) as ExportOptions["fps"])}>
                <option value={30}>30 fps</option><option value={60}>60 fps</option>
              </select>
            </div>
            <div className="row"><label>Quality</label>
              <select value={quality} onChange={(e) => setQuality(e.target.value as ExportOptions["quality"])}>
                <option value="medium">Smaller file</option><option value="high">High</option><option value="max">Maximum</option>
              </select>
            </div>
            <div className="btn-row end">
              <button className="ghost" onClick={p.onClose}>Cancel</button>
              <button className="primary" onClick={() => void run()}>Export MP4…</button>
            </div>
          </>
        )}
        {status === "running" && (
          <>
            <div className="progress"><div style={{ width: `${((progress?.frame ?? 0) / Math.max(1, progress?.frames ?? 1)) * 100}%` }} /></div>
            <p className="muted">
              {progress ? `Frame ${progress.frame} / ${progress.frames} · ${progress.fps.toFixed(0)} fps · ~${Math.ceil(progress.etaSec)}s left` : "Preparing…"}
            </p>
            <div className="btn-row end"><button className="ghost" onClick={() => { signal.current.cancelled = true; }}>Cancel</button></div>
          </>
        )}
        {status === "done" && (
          <>
            <p>Export finished.</p>
            <div className="btn-row end">
              <button className="ghost" onClick={() => outPath && void studio.revealInExplorer(outPath)}>Show in folder</button>
              <button className="primary" onClick={p.onClose}>Done</button>
            </div>
          </>
        )}
        {status === "error" && (
          <>
            <p className="warn">{message}</p>
            <div className="btn-row end"><button className="ghost" onClick={() => setStatus("idle")}>Back</button><button className="primary" onClick={p.onClose}>Close</button></div>
          </>
        )}
      </div>
    </div>
  );
}
