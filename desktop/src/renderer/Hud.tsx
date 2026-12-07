import { useEffect, useState } from "react";
import { studio, type HudState } from "./api";
import { formatTime } from "./editor/model";

/** Floating recording bar (separate always-on-top window, excluded from capture). */
export function Hud() {
  const [state, setState] = useState<HudState | null>(null);
  useEffect(() => studio.onHudState(setState), []);

  if (!state) return <div className="hud" aria-label="Preparing recording" />;
  if (state.countdown !== null) {
    return (
      <div className="hud">
        <div key={state.countdown} className="hud-countdown">{state.countdown}</div>
        <button className="hud-btn" title="Cancel" onClick={() => studio.hudCommand("cancel")}>✕</button>
      </div>
    );
  }

  return (
    <div className="hud">
      <span className={`hud-rec ${state.paused ? "paused" : ""}`} />
      <span className="hud-time">{formatTime(state.elapsedMs)}</span>
      <button className="hud-btn" title={state.paused ? "Resume" : "Pause"} onClick={() => studio.hudCommand(state.paused ? "resume" : "pause")}>
        {state.paused ? "▶" : "❚❚"}
      </button>
      <button className="hud-btn" title="Discard" onClick={() => studio.hudCommand("cancel")}>✕</button>
      <button className="hud-stop" title="Stop (Ctrl+Shift+2)" onClick={() => studio.hudCommand("stop")}>
        <span />
      </button>
    </div>
  );
}
