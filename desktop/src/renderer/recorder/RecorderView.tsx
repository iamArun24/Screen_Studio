import { useCallback, useEffect, useState } from "react";
import type { CaptureSource, ProjectSummary } from "@shared/types";
import { studio } from "../api";
import { formatTime } from "../editor/model";
import { PHONE_QUALITIES, PhonePanel, usePhoneState } from "./PhonePanel";
import type { CameraChoice, RecordingOptions } from "./RecordingSession";

const PREFS_KEY = "studio-recorder-prefs";

interface Prefs {
  countdownSeconds: 0 | 3 | 5;
  cameraKind: "none" | "phone" | "webcam";
  webcamId: string;
  micId: string | null;
  systemAudio: boolean;
  fps: 30 | 60;
  hideCursor: boolean;
  phoneHq: boolean;
  phoneQuality: string;
}

const DEFAULT_PREFS: Prefs = {
  countdownSeconds: 3,
  cameraKind: "phone",
  webcamId: "",
  micId: "",
  systemAudio: true,
  fps: 60,
  hideCursor: true,
  phoneHq: true,
  phoneQuality: "1080p30",
};

function loadPrefs(): Prefs {
  try {
    return { ...DEFAULT_PREFS, ...JSON.parse(localStorage.getItem(PREFS_KEY) ?? "{}") };
  } catch {
    return DEFAULT_PREFS;
  }
}

export function RecorderView(props: { page: "capture" | "library"; onLibrary: () => void; onRecord: (o: RecordingOptions) => void; onOpenProject: (dir: string) => void; busy: string | null }) {
  const [sources, setSources] = useState<CaptureSource[]>([]);
  const [tab, setTab] = useState<"screen" | "window">("screen");
  const [selected, setSelected] = useState<string | null>(null);
  const [prefs, setPrefs] = useState<Prefs>(loadPrefs);
  const [mics, setMics] = useState<MediaDeviceInfo[]>([]);
  const [cams, setCams] = useState<MediaDeviceInfo[]>([]);
  const [projects, setProjects] = useState<ProjectSummary[]>([]);
  const [query, setQuery] = useState("");
  const [sort, setSort] = useState("newest");
  const [sourceError, setSourceError] = useState("");
  const [projectError, setProjectError] = useState("");
  const [refreshing, setRefreshing] = useState(true);
  const phone = usePhoneState();

  const update = (p: Partial<Prefs>) =>
    setPrefs((cur) => {
      const next = { ...cur, ...p };
      try {
        localStorage.setItem(PREFS_KEY, JSON.stringify(next));
      } catch {
        /* storage unavailable */
      }
      return next;
    });

  const refreshSources = useCallback(async () => {
    setRefreshing(true);
    try {
      setSources(await studio.listSources());
      setSourceError("");
    } catch {
      setSources([]);
      setSourceError("Could not load capture sources. Refresh to try again.");
    } finally {
      setRefreshing(false);
    }
  }, []);

  useEffect(() => {
    void refreshSources();
    void studio.listProjects().then(setProjects).catch(() => setProjectError("Could not load recordings."));
    const loadDevices = async () => {
      try {
        // Labels are only exposed after a permission grant.
        const s = await navigator.mediaDevices.getUserMedia({ audio: true });
        s.getTracks().forEach((t) => t.stop());
      } catch {
        /* mic permission denied */
      }
      const devs = await navigator.mediaDevices.enumerateDevices();
      setMics(devs.filter((d) => d.kind === "audioinput"));
      setCams(devs.filter((d) => d.kind === "videoinput"));
    };
    const refreshDevices = () => { void loadDevices().catch(() => undefined); };
    refreshDevices();
    navigator.mediaDevices.addEventListener("devicechange", refreshDevices);
    return () => navigator.mediaDevices.removeEventListener("devicechange", refreshDevices);
  }, [refreshSources]);

  // Push the chosen phone recording quality to the phone whenever it changes / reconnects.
  useEffect(() => {
    if (prefs.cameraKind !== "phone" || !prefs.phoneHq || !phone?.connected) return;
    const q = PHONE_QUALITIES.find((x) => x.id === prefs.phoneQuality) ?? PHONE_QUALITIES[2];
    void studio.phoneCommand({ type: "setRecordQuality", width: q.width, height: q.height, fps: q.fps });
  }, [prefs.cameraKind, prefs.phoneHq, prefs.phoneQuality, phone?.connected]);

  const visible = sources.filter((s) => s.kind === tab);
  const source = visible.find((s) => s.id === selected) ?? visible[0] ?? null;
  const library = props.page === "library";
  const matches = projects.filter((p) => p.name.toLowerCase().includes(query.trim().toLowerCase()));
  matches.sort((a, b) => sort === "name" ? a.name.localeCompare(b.name) : sort === "duration" ? b.durationMs - a.durationMs : b.createdAt - a.createdAt);
  const displayed = library ? matches : projects.slice(0, 3);
  const camera: CameraChoice =
    prefs.cameraKind === "phone" ? { kind: "phone" } : prefs.cameraKind === "webcam" && (prefs.webcamId || cams[0]) ? { kind: "webcam", deviceId: prefs.webcamId || cams[0].deviceId } : { kind: "none" };
  const phoneMissing = prefs.cameraKind === "phone" && !phone?.connected;

  const start = () => {
    if (!source) return;
    props.onRecord({
      countdownSeconds: prefs.countdownSeconds,
      sourceId: source.id,
      sourceName: source.name,
      fps: prefs.fps,
      hideSystemCursor: prefs.hideCursor,
      systemAudio: prefs.systemAudio,
      micDeviceId: prefs.micId,
      camera: phoneMissing ? { kind: "none" } : camera,
      phoneHq: prefs.phoneHq,
    });
  };

  return (
    <div className="recorder">
      <section className="sources" key={props.page}>
        <h1>{library ? "Recording library" : "Capture studio"}</h1>
        {!library && <>
          <div className="preview-deck">
            <div className="preview-bar"><h2>Source preview</h2><span className="spec">{prefs.fps} FPS</span></div>
            <div className="capture-stage">
              {source?.thumbnail ? <img key={source.id} src={source.thumbnail} alt={source.name + " capture preview"} /> :
                <span role="status">{refreshing ? "Loading preview…" : "Preview unavailable"}</span>}
            </div>
            <div className="preview-caption"><span>{source?.name ?? "Select a capture source"}</span><span>{tab === "screen" ? "Entire display" : "Application window"}</span></div>
          </div>
          <header className="section-head"><h2>Capture source</h2>
            <div className="tabs">
              {(["screen", "window"] as const).map((kind) => <button key={kind} aria-pressed={tab === kind} className={tab === kind ? "on" : ""} onClick={() => setTab(kind)}>{kind === "screen" ? "Displays" : "Windows"}</button>)}
            </div>
            <button className="ghost" disabled={refreshing} onClick={() => void refreshSources()}>{refreshing ? "Refreshing…" : "Refresh"}</button>
          </header>
          <div className="source-strip">
            {visible.map((item) => <button key={item.id} className="source-option" aria-pressed={source?.id === item.id} onClick={() => setSelected(item.id)}>
              {item.thumbnail && <img src={item.thumbnail} alt="" />}<span>{item.name}</span>
            </button>)}
            {!visible.length && !refreshing && <span className="muted">{sourceError || "No capture sources in this category."}</span>}
          </div>
        </>}
        <header className="section-head library-head">
          {library ? <>
            <input type="search" aria-label="Search recordings" placeholder="Search recordings" value={query} onChange={(e) => setQuery(e.target.value)} />
            <select aria-label="Sort recordings" value={sort} onChange={(e) => setSort(e.target.value)}>
              <option value="newest">Newest first</option><option value="name">Name A–Z</option><option value="duration">Longest first</option>
            </select>
          </> : <><h2>Recent recordings</h2><button className="link" disabled={!!props.busy} onClick={props.onLibrary}>View library →</button></>}
        </header>
        <div className="project-grid">
          {displayed.map((p) => (
            <button key={p.dir} className="project" disabled={!!props.busy} onClick={() => props.onOpenProject(p.dir)}>
              {p.thumbnail ? <img src={p.thumbnail} alt="" /> : <div className="thumb-empty" />}
              <div className="project-meta">
                <span>{p.name}</span>
                <span className="muted">{new Date(p.createdAt).toLocaleString()} · {formatTime(p.durationMs)}</span>
              </div>
            </button>
          ))}
          {!displayed.length && <div className="muted pad">{projectError || (library && query.trim() ? "No recordings match your search." : "Your saved recordings will appear here.")}</div>}
        </div>
      </section>

      {!library && <aside className="options">
        <header className="options-title"><h2>Recording setup</h2></header>
        <div className="options-scroll">
        <div className="card">
          <h3>Camera</h3>
          <div className="seg">
            <button className={prefs.cameraKind === "phone" ? "on" : ""} onClick={() => update({ cameraKind: "phone" })}>Phone</button>
            <button className={prefs.cameraKind === "webcam" ? "on" : ""} onClick={() => update({ cameraKind: "webcam" })}>Webcam</button>
            <button className={prefs.cameraKind === "none" ? "on" : ""} onClick={() => update({ cameraKind: "none" })}>None</button>
          </div>
          {prefs.cameraKind === "phone" && (
            <PhonePanel quality={prefs.phoneQuality} onQuality={(q) => update({ phoneQuality: q })} hq={prefs.phoneHq} onHq={(v) => update({ phoneHq: v })} />
          )}
          {prefs.cameraKind === "webcam" && (
            <div className="row">
              <label>Device</label>
              <select value={prefs.webcamId || cams[0]?.deviceId || ""} onChange={(e) => update({ webcamId: e.target.value })}>
                {cams.map((c) => (
                  <option key={c.deviceId} value={c.deviceId}>{c.label || "Camera"}</option>
                ))}
              </select>
            </div>
          )}
        </div>

        <div className="card">
          <h3>Audio</h3>
          <div className="row">
            <label>Microphone</label>
            <select value={prefs.micId === null ? "__none" : prefs.micId} onChange={(e) => update({ micId: e.target.value === "__none" ? null : e.target.value })}>
              <option value="__none">No microphone</option>
              <option value="">Default microphone</option>
              {mics.filter((m) => m.deviceId !== "default" && m.deviceId !== "communications").map((m) => (
                <option key={m.deviceId} value={m.deviceId}>{m.label || "Microphone"}</option>
              ))}
            </select>
          </div>
          <label className="toggle-row">
            <input type="checkbox" checked={prefs.systemAudio} onChange={(e) => update({ systemAudio: e.target.checked })} />
            <span>Record system audio</span>
          </label>
        </div>

        <div className="card">
          <h3>Capture settings</h3>
          <div className="row"><label htmlFor="countdown">Countdown</label>
            <select id="countdown" value={prefs.countdownSeconds} onChange={(e) => update({ countdownSeconds: Number(e.target.value) as Prefs["countdownSeconds"] })}>
              <option value={0}>Off</option><option value={3}>3 seconds</option><option value={5}>5 seconds</option>
            </select>
          </div>
          <div className="row">
            <label>Frame rate</label>
            <div className="seg small">
              <button className={prefs.fps === 30 ? "on" : ""} onClick={() => update({ fps: 30 })}>30</button>
              <button className={prefs.fps === 60 ? "on" : ""} onClick={() => update({ fps: 60 })}>60</button>
            </div>
          </div>
          <label className="toggle-row">
            <input type="checkbox" checked={prefs.hideCursor} onChange={(e) => update({ hideCursor: e.target.checked })} />
            <span>Smooth cursor</span>
          </label>
        </div>

        </div>
        <div className="record-dock">
        <button className="record-btn" disabled={!source || !!props.busy} onClick={start}>
          <span className="rec-dot" /> {props.busy ?? "Start recording"}
        </button>
        {phoneMissing && <div className="muted small center">Phone not connected – recording without camera.</div>}
        <div className="muted small center">Stop recording <kbd>Ctrl</kbd> <kbd>Shift</kbd> <kbd>2</kbd></div>
        </div>
      </aside>}
    </div>
  );
}
