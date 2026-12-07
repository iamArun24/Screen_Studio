import { useEffect, useRef, useState } from "react";
import type { PhoneState } from "@shared/types";
import { studio } from "../api";
import { getPhoneVideo } from "../phone/PhoneVideo";

export const PHONE_QUALITIES = [
  { id: "4k30", label: "4K · 30 fps", width: 3840, height: 2160, fps: 30 },
  { id: "1080p60", label: "1080p · 60 fps", width: 1920, height: 1080, fps: 60 },
  { id: "1080p30", label: "1080p · 30 fps", width: 1920, height: 1080, fps: 30 },
  { id: "720p30", label: "720p · 30 fps", width: 1280, height: 720, fps: 30 },
];

export function usePhoneState() {
  const [state, setState] = useState<PhoneState | null>(null);
  useEffect(() => {
    void studio.phoneState().then(setState);
    return studio.onPhoneState(setState);
  }, []);
  return state;
}

/** Live preview canvas mirroring the shared phone decoder canvas. */
export function PhonePreview({ className }: { className?: string }) {
  const ref = useRef<HTMLCanvasElement>(null);
  const [live, setLive] = useState(false);
  useEffect(() => {
    const pv = getPhoneVideo();
    let raf = 0;
    const draw = () => {
      const c = ref.current;
      if (c && pv.width > 0) {
        if (c.width !== pv.width || c.height !== pv.height) {
          c.width = pv.width;
          c.height = pv.height;
        }
        c.getContext("2d")!.drawImage(pv.canvas, 0, 0);
      }
      setLive(pv.live);
      raf = requestAnimationFrame(draw);
    };
    raf = requestAnimationFrame(draw);
    return () => cancelAnimationFrame(raf);
  }, []);
  return (
    <div className={`phone-preview ${className ?? ""}`}>
      <canvas ref={ref} />
      {!live && <div className="phone-preview-empty">Waiting for camera…</div>}
    </div>
  );
}

export function PhonePanel(props: { quality: string; onQuality: (id: string) => void; hq: boolean; onHq: (v: boolean) => void }) {
  const st = usePhoneState();
  const [showWifi, setShowWifi] = useState(false);

  if (!st) return null;
  const usbDevices = st.adb.devices;
  const unauthorized = usbDevices.some((d) => d.state === "unauthorized");

  if (!st.connected) {
    return (
      <div className="phone-setup">
        <div className="phone-status offline">
          <span className="dot" /> Phone not connected
        </div>
        <details className="pair-details"><summary>Pair a phone</summary>
        <ol className="steps">
          <li>Install and open <b>Studio Camera</b> on your Android phone.</li>
          <li>Enable <b>USB debugging</b> (Settings → Developer options) and plug the phone in.</li>
          <li>Accept the <b>“Allow USB debugging?”</b> prompt on the phone.</li>
        </ol>
        <div className="adb-line">
          {!st.adb.available && <span className="warn">adb not found – USB mode unavailable, use Wi-Fi.</span>}
          {st.adb.available && usbDevices.length === 0 && <span className="muted">No USB device detected.</span>}
          {unauthorized && <span className="warn">Phone found but not authorised – unlock it and tap “Allow”.</span>}
          {st.adb.reverseOk && <span className="ok">USB tunnel ready – open Studio Camera on the phone.</span>}
          <button className="link" onClick={() => void studio.phoneCommand({ type: "retryAdb" })}>Retry</button>
        </div>
        <button className="link" onClick={() => setShowWifi((v) => !v)}>{showWifi ? "Hide" : "Use"} Wi-Fi instead</button>
        {showWifi && (
          <div className="wifi-pair">
            <img src={st.wifi.qr} alt="Pairing QR" />
            <div>
              <p>In Studio Camera open <b>Connect → Scan QR Code</b>.</p>
              <p className="muted">Or enter manually: <code>{st.wifi.host}</code> port <code>{st.wifi.port}</code> token <code>{st.wifi.token}</code></p>
              <p className="muted">Phone and PC must be on the same network.</p>
            </div>
          </div>
        )}
        </details>
        {st.lastError && <div className="warn small">{st.lastError}</div>}
      </div>
    );
  }

  return (
    <div className="phone-connected">
      <div className="phone-status online">
        <span className="dot" /> {st.device ?? "Phone"} · {st.link === "usb" ? "USB" : "Wi-Fi"}
        <span className="spacer" />
        {st.battery !== null && <span className="chip">{st.charging ? "⚡" : ""}{st.battery}%</span>}
        {st.temperatureC !== null && <span className={`chip ${st.temperatureC > 42 ? "hot" : ""}`}>{st.temperatureC.toFixed(0)}°C</span>}
        {st.storageFreeGb !== null && <span className="chip">{st.storageFreeGb} GB free</span>}
      </div>
      <PhonePreview />
      <div className="row">
        <label>Lens</label>
        <select value={st.activeCameraId ?? ""} onChange={(e) => void studio.phoneCommand({ type: "selectLens", cameraId: e.target.value })}>
          {st.lenses.length === 0 && <option value="">Loading…</option>}
          {st.lenses.map((l) => (
            <option key={l.cameraId} value={l.cameraId}>{l.label}</option>
          ))}
        </select>
      </div>
      <label className="toggle-row">
        <input type="checkbox" checked={props.hq} onChange={(e) => props.onHq(e.target.checked)} />
        <span>Record full quality on phone and transfer after recording</span>
      </label>
      {props.hq && (
        <div className="row">
          <label>Phone quality</label>
          <select value={props.quality} onChange={(e) => props.onQuality(e.target.value)}>
            {PHONE_QUALITIES.map((q) => (
              <option key={q.id} value={q.id}>{q.label}</option>
            ))}
          </select>
        </div>
      )}
      {st.lastError && <div className="warn small">{st.lastError}</div>}
    </div>
  );
}
