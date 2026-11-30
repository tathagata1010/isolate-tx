import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame } from "remotion";
import { alpha, Background } from "../components/Background";
import { LogoMark } from "../components/Logo";
import { Headline } from "../components/Text";
import { durationOf } from "../timeline";
import { colors, ease, enter, fonts, progress, springs, type } from "../theme";

const TOTAL = durationOf("Everywhere");
const CX = 960;
const CY = 640;

type Ring = { names: string[]; rx: number; ry: number; color: string; offset: number; start: number; dir: number };

/** Inner ring: agent frameworks and tools. Outer ring: languages and infrastructure. */
const RINGS: Ring[] = [
  {
    names: ["LangGraph", "CrewAI", "OpenAI Agents SDK", "Vercel AI SDK", "Mastra", "Claude Code", "Cursor"],
    rx: 430,
    ry: 190,
    color: colors.accent,
    offset: -90,
    start: 26,
    dir: 1,
  },
  {
    names: ["Python", "TypeScript", "Java", "Docker", "Kubernetes", "PostgreSQL", "Prometheus"],
    rx: 690,
    ry: 296,
    color: colors.accent2,
    offset: -90 + 360 / 14,
    start: 58,
    dir: 1,
  },
];

const STAGGER = 5;
const POP_LEAD = 6; // a chip starts popping this many frames before its line arrives

/** Outro: chips retract into the hub, then the hub rises to where the CallToAction logo mark lands. */
const COLLAPSE_AT = TOTAL - 46; // 194
const RISE_AT = TOTAL - 30; // 210
const RISE_END = TOTAL - 10; // 230
const CTA_MARK = { x: 832, y: 256, scale: 92 / 130 };

const chipPop = (frame: number, delay: number) => enter(frame, delay - POP_LEAD, springs.bouncy);

type Node = {
  name: string;
  x: number;
  y: number;
  ux: number;
  uy: number;
  color: string;
  delay: number;
  key: string;
  /** 0 = in orbit, 1 = fully retracted into the hub. */
  collapse: number;
};

const layout = (frame: number): Node[] => {
  const nodes: Node[] = [];
  RINGS.forEach((ring, r) => {
    const drift = frame * 0.045 * ring.dir; // ~11 degrees over the scene
    ring.names.forEach((name, i) => {
      const a = ((ring.offset + (i * 360) / ring.names.length + drift) * Math.PI) / 180;
      // outer ring retracts first, then the inner ring, one frame apart
      const order = r === 1 ? i : 7 + i;
      const collapse = progress(frame, COLLAPSE_AT + order * 0.5, COLLAPSE_AT + order * 0.5 + 14, ease.inOut);
      const k = 1 - collapse * 0.82;
      const x0 = CX + Math.cos(a) * ring.rx;
      const y0 = CY + Math.sin(a) * ring.ry;
      const x = CX + (x0 - CX) * k;
      const y = CY + (y0 - CY) * k;
      const len = Math.hypot(x0 - CX, y0 - CY);
      nodes.push({
        name,
        x,
        y,
        ux: (x0 - CX) / len,
        uy: (y0 - CY) / len,
        color: ring.color,
        delay: ring.start + i * STAGGER,
        key: `${r}-${i}`,
        collapse,
      });
    });
  });
  return nodes;
};

const Connectors: React.FC<{ nodes: Node[]; frame: number }> = ({ nodes, frame }) => {
  const orbitIn = progress(frame, 20, 70);
  return (
    <svg width={1920} height={1080} style={{ position: "absolute", inset: 0 }}>
      <defs>
        {nodes.map((n) => (
          <linearGradient
            key={n.key}
            id={`ev-line-${n.key}`}
            gradientUnits="userSpaceOnUse"
            x1={CX}
            y1={CY}
            x2={n.x}
            y2={n.y}
          >
            <stop offset="0%" stopColor={colors.accent} stopOpacity={0.9} />
            <stop offset="100%" stopColor={n.color === colors.accent ? colors.accent : colors.accent2} stopOpacity={0.55} />
          </linearGradient>
        ))}
      </defs>
      {/* faint orbit guides */}
      {RINGS.map((ring, r) => (
        <ellipse
          key={r}
          cx={CX}
          cy={CY}
          rx={ring.rx * interpolate(orbitIn, [0, 1], [0.85, 1])}
          ry={ring.ry * interpolate(orbitIn, [0, 1], [0.85, 1])}
          fill="none"
          stroke={ring.color}
          strokeOpacity={0.16 * orbitIn * (1 - progress(frame, COLLAPSE_AT, COLLAPSE_AT + 12))}
          strokeWidth={1.5}
          strokeDasharray="2 10"
        />
      ))}
      {nodes.map((n) => {
        // the chip pops first, then its line draws out from the hub to meet it: no line ever ends in empty space
        const p = progress(frame, n.delay - POP_LEAD + 2, n.delay + 8, ease.inOut);
        if (p <= 0 || n.collapse >= 1) return null;
        const fadeOut = 1 - n.collapse;
        const r0 = 118; // start just outside the hub
        const sx = CX + n.ux * r0;
        const sy = CY + n.uy * r0 * 0.8;
        const ex = sx + (n.x - sx) * p;
        const ey = sy + (n.y - sy) * p;
        // a packet travels hub -> chip on a loop once connected
        const cycle = 54;
        const t = ((frame - n.delay + (parseInt(n.key.slice(2), 10) * 17) % cycle) % cycle) / cycle;
        const live = progress(frame, n.delay + 10, n.delay + 26);
        const px = sx + (n.x - sx) * t;
        const py = sy + (n.y - sy) * t;
        const pulseA = Math.sin(t * Math.PI) * live;
        return (
          <g key={n.key} opacity={fadeOut}>
            <line x1={sx} y1={sy} x2={ex} y2={ey} stroke={`url(#ev-line-${n.key})`} strokeWidth={2} strokeLinecap="round" />
            {frame > n.delay + 8 ? <circle cx={px} cy={py} r={4} fill={n.color} opacity={pulseA} style={{ filter: `drop-shadow(0 0 6px ${n.color})` }} /> : null}
          </g>
        );
      })}
    </svg>
  );
};

const OrbitChip: React.FC<{ node: Node; frame: number }> = ({ node, frame }) => {
  const s = chipPop(frame, node.delay);
  const glow = 1 - progress(frame, node.delay, node.delay + 24);
  const c = node.collapse;
  if (c >= 1) return null;
  return (
    <div
      style={{
        position: "absolute",
        left: node.x,
        top: node.y,
        transform: `translate(-50%, -50%) scale(${interpolate(s, [0, 1], [0.5, 1]) * (1 - 0.6 * c)})`,
        opacity: Math.min(1, s * 1.6) * (1 - c),
        display: "flex",
        alignItems: "center",
        gap: 12,
        padding: "11px 22px",
        borderRadius: 999,
        background: `linear-gradient(180deg, rgba(24, 30, 52, 0.96), rgba(14, 18, 32, 0.96))`,
        border: `1.5px solid ${node.color}${alpha(0.55)}`,
        boxShadow: `0 10px 30px rgba(0,0,0,0.45), 0 0 ${18 + glow * 30}px ${node.color}${alpha(0.18 + glow * 0.4)}`,
        fontFamily: fonts.mono,
        fontWeight: 500,
        fontSize: 28,
        color: colors.text,
        whiteSpace: "nowrap",
      }}
    >
      <div style={{ width: 10, height: 10, borderRadius: 5, background: node.color, boxShadow: `0 0 10px ${node.color}` }} />
      {node.name}
    </div>
  );
};

const Hub: React.FC<{ frame: number }> = ({ frame }) => {
  const s = enter(frame, 10, springs.soft);
  const breathe = 1 + Math.sin(frame / 22) * 0.04;
  // absorb the retracting chips with a small swell, then rise to the CTA logo position
  const absorb = progress(frame, COLLAPSE_AT + 6, COLLAPSE_AT + 18) * (1 - progress(frame, COLLAPSE_AT + 18, RISE_AT + 10));
  const rise = progress(frame, RISE_AT, RISE_END, ease.inOut);
  const shell = 1 - progress(frame, RISE_AT, RISE_AT + 12);
  const x = interpolate(rise, [0, 1], [CX, CTA_MARK.x]);
  const y = interpolate(rise, [0, 1], [CY, CTA_MARK.y]);
  const scale = interpolate(s, [0, 1], [0.6, 1]) * (1 + absorb * 0.08) * interpolate(rise, [0, 1], [1, CTA_MARK.scale]);
  const fade = Math.min(s, 1 - progress(frame, TOTAL - 8, TOTAL, ease.inOut));
  return (
    <div
      style={{
        position: "absolute",
        left: x,
        top: y,
        width: 210,
        height: 210,
        transform: `translate(-50%, -50%) scale(${scale})`,
        opacity: fade,
      }}
    >
      <div
        style={{
          position: "absolute",
          left: -65,
          top: -65,
          width: 340,
          height: 340,
          borderRadius: "50%",
          background: `radial-gradient(circle, ${colors.accent}${alpha(0.35)} 0%, ${colors.accent2}${alpha(0.08)} 45%, transparent 70%)`,
          transform: `scale(${breathe * (1 + absorb * 0.25)})`,
          opacity: 0.35 + 0.65 * shell + absorb * 0.4,
        }}
      />
      <div
        style={{
          position: "relative",
          width: 210,
          height: 210,
          borderRadius: "50%",
          display: "flex",
          justifyContent: "center",
          alignItems: "center",
        }}
      >
        <div
          style={{
            position: "absolute",
            inset: 0,
            borderRadius: "50%",
            background: colors.panel,
            border: `1.5px solid ${colors.panelBorder}`,
            boxShadow: `0 20px 60px rgba(0,0,0,0.5), inset 0 1px 0 rgba(255,255,255,0.06)`,
            backdropFilter: "blur(14px)",
            opacity: shell,
          }}
        />
        <LogoMark size={130} animateFrom={12} />
      </div>
    </div>
  );
};

const RingLegend: React.FC<{ frame: number }> = ({ frame }) => {
  const item = (label: string, color: string, delay: number) => {
    const s = enter(frame, delay, springs.soft);
    return (
      <div
        style={{
          display: "flex",
          alignItems: "center",
          gap: 12,
          opacity: s,
          transform: `translateY(${interpolate(s, [0, 1], [14, 0])}px)`,
          fontFamily: fonts.mono,
          fontSize: 26,
          letterSpacing: "0.12em",
          textTransform: "uppercase",
          color: colors.textDim,
        }}
      >
        <div style={{ width: 12, height: 12, borderRadius: 6, background: color, boxShadow: `0 0 10px ${color}` }} />
        {label}
      </div>
    );
  };
  return (
    <div style={{ position: "absolute", top: 248, left: 0, right: 0, display: "flex", justifyContent: "center", gap: 64 }}>
      {item("Agent frameworks", colors.accent, 34)}
      {item("Languages & infra", colors.accent2, 66)}
    </div>
  );
};

export const Everywhere: React.FC = () => {
  const frame = useCurrentFrame();
  const nodes = layout(frame);
  // headline and legend lift away as the chips retract
  const titleOut = progress(frame, COLLAPSE_AT, COLLAPSE_AT + 16, ease.inOut);
  const fadeIn = progress(frame, 0, 10, ease.inOut);
  return (
    <Background tint={colors.accent}>
      <AbsoluteFill style={{ opacity: fadeIn }}>
        <div
          style={{
            position: "absolute",
            inset: 0,
            opacity: 1 - titleOut,
            transform: `translateY(${-28 * titleOut}px)`,
            filter: `blur(${titleOut * 6}px)`,
          }}
        >
          <div style={{ position: "absolute", top: 130, left: 0, right: 0, display: "flex", justifyContent: "center" }}>
            <Headline text="Fits the *stack* you already have." size={type.h2} stagger={3} />
          </div>
          <RingLegend frame={frame} />
        </div>
        <Connectors nodes={nodes} frame={frame} />
        {nodes.map((n) => (
          <OrbitChip key={n.key} node={n} frame={frame} />
        ))}
        <Hub frame={frame} />
      </AbsoluteFill>
    </Background>
  );
};
