import { useEffect, useRef, useState } from "react";
import type { ClickEvent, ZoomRegion } from "@shared/types";
import { formatTime } from "./model";

interface Props {
  durationMs: number;
  timeMs: number;
  trimStart: number;
  trimEnd: number;
  zooms: ZoomRegion[];
  clicks: ClickEvent[];
  selectedId: string | null;
  onSeek(ms: number): void;
  onTrim(start: number, end: number, commit: boolean): void;
  onZoomChange(z: ZoomRegion, commit: boolean): void;
  onSelect(id: string | null): void;
  onAddZoom(atMs: number): void;
}

type Drag =
  | { kind: "playhead" }
  | { kind: "trim-start" | "trim-end" }
  | { kind: "zoom-move" | "zoom-start" | "zoom-end"; id: string; grabMs: number; orig: ZoomRegion };

const MIN_ZOOM_MS = 300;

export function Timeline(p: Props) {
  const ref = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState(800);
  const [drag, setDrag] = useState<Drag | null>(null);
  // The first update of a drag records the undo snapshot (pre-drag state); later ones do not.
  const firstUpdate = useRef(true);
  useEffect(() => {
    firstUpdate.current = true;
  }, [drag]);

  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    const ro = new ResizeObserver(() => setWidth(el.clientWidth));
    ro.observe(el);
    setWidth(el.clientWidth);
    return () => ro.disconnect();
  }, []);

  const pxPerMs = width / Math.max(1, p.durationMs);
  const toMs = (clientX: number) => {
    const r = ref.current!.getBoundingClientRect();
    return Math.max(0, Math.min(p.durationMs, (clientX - r.left) / pxPerMs));
  };

  useEffect(() => {
    if (!drag) return;
    const move = (e: PointerEvent) => apply(e.clientX);
    const up = (e: PointerEvent) => {
      apply(e.clientX);
      setDrag(null);
    };
    const apply = (clientX: number) => {
      const commit = firstUpdate.current;
      firstUpdate.current = false;
      const ms = toMs(clientX);
      if (drag.kind === "playhead") p.onSeek(ms);
      else if (drag.kind === "trim-start") p.onTrim(Math.min(ms, p.trimEnd - 500), p.trimEnd, commit);
      else if (drag.kind === "trim-end") p.onTrim(p.trimStart, Math.max(ms, p.trimStart + 500), commit);
      else if ("orig" in drag) {
        const o = drag.orig;
        if (drag.kind === "zoom-move") {
          const len = o.endMs - o.startMs;
          const start = Math.max(0, Math.min(p.durationMs - len, o.startMs + (ms - drag.grabMs)));
          p.onZoomChange({ ...o, startMs: Math.round(start), endMs: Math.round(start + len) }, commit);
        } else if (drag.kind === "zoom-start") {
          p.onZoomChange({ ...o, startMs: Math.round(Math.min(ms, o.endMs - MIN_ZOOM_MS)) }, commit);
        } else {
          p.onZoomChange({ ...o, endMs: Math.round(Math.max(ms, o.startMs + MIN_ZOOM_MS)) }, commit);
        }
      }
    };
    window.addEventListener("pointermove", move);
    window.addEventListener("pointerup", up);
    return () => {
      window.removeEventListener("pointermove", move);
      window.removeEventListener("pointerup", up);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [drag, p.trimStart, p.trimEnd, p.durationMs, pxPerMs]);

  // Ruler ticks: pick a step that keeps labels ~90px apart.
  const steps = [500, 1000, 2000, 5000, 10000, 15000, 30000, 60000, 120000, 300000];
  const step = steps.find((s) => s * pxPerMs >= 90) ?? 600000;
  const ticks: number[] = [];
  for (let t = 0; t <= p.durationMs; t += step) ticks.push(t);

  return (
    <div className="timeline">
      <div className="timeline-labels">
        <div className="lbl ruler-lbl" />
        <div className="lbl">Clip</div>
        <div className="lbl">Zoom</div>
      </div>
      <div
        className="timeline-body"
        ref={ref}
        onPointerDown={(e) => {
          if ((e.target as HTMLElement).dataset.handle) return;
          p.onSeek(toMs(e.clientX));
          p.onSelect(null);
          setDrag({ kind: "playhead" });
        }}
      >
        <div className="ruler">
          {ticks.map((t) => (
            <div key={t} className="tick" style={{ left: t * pxPerMs }}>
              <span>{formatTime(t, step < 1000)}</span>
            </div>
          ))}
        </div>

        <div className="track clip-track">
          <div className="clip" style={{ left: p.trimStart * pxPerMs, width: (p.trimEnd - p.trimStart) * pxPerMs }}>
            <div className="trim-handle left" data-handle="1" onPointerDown={(e) => { e.stopPropagation(); setDrag({ kind: "trim-start" }); }} />
            <span className="clip-label">{formatTime(p.trimEnd - p.trimStart)}</span>
            <div className="trim-handle right" data-handle="1" onPointerDown={(e) => { e.stopPropagation(); setDrag({ kind: "trim-end" }); }} />
          </div>
          {p.clicks.filter((c) => c.button === "left").map((c, i) => (
            <div key={i} className="click-mark" style={{ left: c.t * pxPerMs }} />
          ))}
        </div>

        <div
          className="track zoom-track"
          onDoubleClick={(e) => {
            if ((e.target as HTMLElement).dataset.handle) return;
            p.onAddZoom(toMs(e.clientX));
          }}
          title="Double-click to add a zoom"
        >
          {p.zooms.map((z) => (
            <div
              key={z.id}
              data-handle="1"
              className={`zoom-region ${p.selectedId === z.id ? "selected" : ""}`}
              style={{ left: z.startMs * pxPerMs, width: Math.max(6, (z.endMs - z.startMs) * pxPerMs) }}
              onPointerDown={(e) => {
                e.stopPropagation();
                p.onSelect(z.id);
                setDrag({ kind: "zoom-move", id: z.id, grabMs: toMs(e.clientX), orig: z });
              }}
            >
              <div className="zoom-handle left" data-handle="1" onPointerDown={(e) => { e.stopPropagation(); p.onSelect(z.id); setDrag({ kind: "zoom-start", id: z.id, grabMs: 0, orig: z }); }} />
              <span data-handle="1">{z.scale.toFixed(1)}× {z.mode === "auto" ? "· follow" : ""}</span>
              <div className="zoom-handle right" data-handle="1" onPointerDown={(e) => { e.stopPropagation(); p.onSelect(z.id); setDrag({ kind: "zoom-end", id: z.id, grabMs: 0, orig: z }); }} />
            </div>
          ))}
        </div>

        <div className="trim-shade" style={{ left: 0, width: p.trimStart * pxPerMs }} />
        <div className="trim-shade" style={{ left: p.trimEnd * pxPerMs, right: 0 }} />
        <div className="playhead" style={{ left: p.timeMs * pxPerMs }} data-handle="1" onPointerDown={(e) => { e.stopPropagation(); setDrag({ kind: "playhead" }); }}>
          <div className="playhead-knob" data-handle="1" />
        </div>
      </div>
    </div>
  );
}
