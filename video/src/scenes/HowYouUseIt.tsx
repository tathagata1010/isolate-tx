import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame } from "remotion";
import { Background, alpha } from "../components/Background";
import { CodeWindow, Terminal } from "../components/Code";
import { Headline } from "../components/Text";
import { durationOf } from "../timeline";
import { colors, enter, fonts, gradients, radius, sceneFade, springs } from "../theme";

/**
 * 6. HowYouUseIt: the developer experience in three beats. Python (the full refund step, with the
 * after-commit effect called out), the same step in TypeScript, then the zero-code MCP one-liner.
 * A language rail along the bottom tracks which surface is on screen.
 */

const PY = `from isolate_tx import Isolate

iso = Isolate("http://localhost:7070")

def approve_refund(tx):
    budget = int(tx.read("refunds/account-42"))
    if budget < 7000:
        return "declined"
    tx.write("refunds/account-42", str(budget - 7000))
    tx.after_commit("issue-refund", {"cents": 7000})
    return "approved"

iso.run(approve_refund, agent="support", isolation="serializable")`;

const TS = `import { Isolate } from "isolate-tx";
const iso = new Isolate({ url: "http://localhost:7070" });

await iso.run({ agent: "support", isolation: "serializable" }, async (tx) => {
  const budget = Number(await tx.read("refunds/account-42"));
  if (budget < 7000) return "declined";
  await tx.write("refunds/account-42", String(budget - 7000));
  await tx.afterCommit("issue-refund", { cents: 7000 });
  return "approved";
});`;

const MCP = "claude mcp add --transport http isolate http://localhost:7070/mcp";

// Beat timing (frames from scene start).
const T = {
  headMove: 46,
  pyIn: 60,
  pyType: 68,
  pyHighlight: 166,
  pyNote: 172,
  pyOut: 222,
  tsIn: 228,
  tsType: 236,
  tsHighlight: 308,
  tsOut: 324,
  termIn: 332,
  termType: 340,
  caption: 376,
  rail: 74,
};

const CODE_FONT = 24;
const LINE_H = CODE_FONT * 1.6;
const STAGE_TOP = 262; // below the parked headline
const STAGE_BOTTOM = 876; // above the language rail
const TERM_DROP = 30; // the terminal beat is short; sit it lower so it centers between title and rail

/** Carousel transform for one beat: enters from the right, leaves to the left, smaller and blurred. */
const beat = (frame: number, tin: number | null, tout: number | null) => {
  const i = tin === null ? 1 : enter(frame, tin, springs.soft);
  const o = tout === null ? 0 : enter(frame, tout, springs.soft);
  return {
    opacity: Math.min(i, 1 - o),
    transform: `translateX(${(1 - i) * 380 - o * 460}px) scale(${1 - (1 - i) * 0.05 - o * 0.16})`,
    filter: `blur(${(1 - i) * 8 + o * 10}px)`,
  } as React.CSSProperties;
};

/** Callout attached to a code line: a connector that draws itself, then a frosted note. */
const SideNote: React.FC<{ delay: number; label: string; text: string }> = ({ delay, label, text }) => {
  const frame = useCurrentFrame();
  const line = enter(frame, delay, springs.snappy);
  const card = enter(frame, delay + 6, springs.snappy);
  const pulse = 0.5 + 0.5 * Math.sin((frame - delay) / 9);
  return (
    <div style={{ display: "flex", alignItems: "center" }}>
      <div style={{ position: "relative", width: 56, height: 2 }}>
        <div
          style={{
            position: "absolute",
            inset: 0,
            background: `linear-gradient(90deg, ${colors.accent}, ${colors.accent2})`,
            transform: `scaleX(${line})`,
            transformOrigin: "left center",
            borderRadius: 2,
          }}
        />
        <div
          style={{
            position: "absolute",
            left: -6,
            top: -5,
            width: 12,
            height: 12,
            borderRadius: 6,
            background: colors.accent,
            opacity: line,
            boxShadow: `0 0 ${10 + pulse * 14}px ${colors.accent}`,
          }}
        />
      </div>
      <div
        style={{
          padding: "22px 28px",
          borderRadius: radius.md,
          background: colors.panel,
          border: `1px solid ${colors.accent2}${alpha(0.45)}`,
          boxShadow: `0 0 0 1px ${colors.accent2}${alpha(0.12)}, 0 24px 60px -20px ${colors.accent2}${alpha(0.45)}`,
          backdropFilter: "blur(14px)",
          opacity: card,
          transform: `translateX(${interpolate(card, [0, 1], [-24, 0])}px) scale(${interpolate(card, [0, 1], [0.94, 1])})`,
        }}
      >
        <div style={{ fontFamily: fonts.mono, fontSize: 26, color: colors.accent2, marginBottom: 8 }}>{label}</div>
        <div
          style={{
            fontFamily: fonts.display,
            fontSize: 36,
            fontWeight: 700,
            letterSpacing: "-0.02em",
            lineHeight: 1.15,
            whiteSpace: "pre-line",
            color: colors.text,
          }}
        >
          {text}
        </div>
      </div>
    </div>
  );
};

/** One pill in the language rail; lights up with the brand gradient while its beat is on screen. */
const LangPill: React.FC<{ name: string; delay: number; active: number }> = ({ name, delay, active }) => {
  const frame = useCurrentFrame();
  const s = enter(frame, delay, springs.bouncy);
  return (
    <div
      style={{
        position: "relative",
        padding: "10px 26px",
        borderRadius: 999,
        border: `1px solid ${active > 0.5 ? colors.accent2 + alpha(0.6) : colors.panelBorder}`,
        background: colors.panel,
        fontFamily: fonts.mono,
        fontSize: 26,
        fontWeight: 500,
        color: interpolateColor(active),
        opacity: Math.min(1, s * 1.5),
        transform: `scale(${interpolate(s, [0, 1], [0.6, 1]) * (1 + active * 0.06)})`,
        boxShadow: `0 0 ${active * 36}px ${colors.accent}${alpha(active * 0.45)}`,
        overflow: "hidden",
        whiteSpace: "nowrap",
      }}
    >
      <div style={{ position: "absolute", inset: 0, backgroundImage: gradients.brand, opacity: active * 0.28 }} />
      <span style={{ position: "relative" }}>{name}</span>
    </div>
  );
};

// textDim -> text as the pill activates.
const interpolateColor = (a: number) => (a > 0.5 ? colors.text : colors.textDim);

export const HowYouUseIt: React.FC = () => {
  const frame = useCurrentFrame();
  const total = durationOf("HowYouUseIt");

  // Headline: big and centered, then parks at the top as a title for the code beats.
  const park = enter(frame, T.headMove, springs.soft);
  const headY = interpolate(park, [0, 1], [0, -362]);
  const headScale = interpolate(park, [0, 1], [1, 0.5]);

  // Python geometry: where line 10 (after_commit) sits, so the note lines up with it.
  const pyHeight = 63 + 52 + 13 * LINE_H;
  const pyTop = STAGE_TOP + Math.max(0, (STAGE_BOTTOM - STAGE_TOP - pyHeight) / 2);
  const noteY = pyTop + 63 + 26 + 9 * LINE_H + LINE_H / 2;

  // The window starts centered on its own, then slides left to make room for the note as it draws in,
  // so the frame never sits off-balance while the code types.
  const PY_W = 1100;
  const NOTE_W = 360; // connector + frosted card, measured
  const pyCenterX = (1920 - PY_W) / 2;
  const pyPairX = (1920 - PY_W - NOTE_W) / 2;
  const slide = enter(frame, T.pyHighlight - 6, springs.soft);
  const pyX = interpolate(slide, [0, 1], [pyCenterX, pyPairX]);

  const tsHeight = 63 + 52 + 10 * LINE_H;
  const tsTop = STAGE_TOP + (STAGE_BOTTOM - STAGE_TOP - tsHeight) / 2;

  // Which language pill is lit.
  const lit = (from: number, to: number) => enter(frame, from, springs.snappy) * (1 - enter(frame, to, springs.snappy));
  const actives = [lit(T.pyIn + 10, T.pyOut), lit(T.tsIn + 6, T.tsOut), 0, 0, lit(T.termIn + 6, total + 100)];
  const langs = ["Python", "TypeScript", "Java", "HTTP", "MCP"];

  return (
    <Background tint={colors.accent}>
      <AbsoluteFill style={{ opacity: sceneFade(frame, total, 10, 12) }}>
        {/* Headline */}
        <AbsoluteFill style={{ justifyContent: "center", alignItems: "center" }}>
          <div style={{ transform: `translateY(${headY}px) scale(${headScale})` }}>
            <Headline text="Wrap the step that *reads,* *decides* and *writes.*" delay={6} stagger={3} size={96} maxWidth={1240} />
          </div>
        </AbsoluteFill>

        {/* Beat 1: Python + after_commit callout */}
        <div style={{ position: "absolute", left: pyX, top: pyTop, ...beat(frame, null, T.pyOut) }}>
          <CodeWindow
            title="approve_refund.py"
            code={PY}
            delay={T.pyType}
            cps={120}
            fontSize={CODE_FONT}
            width={PY_W}
            highlightLines={[10]}
            highlightFrom={T.pyHighlight}
          />
        </div>
        <div
          style={{
            position: "absolute",
            left: pyPairX + PY_W,
            top: noteY,
            transform: "translateY(-50%)",
            ...(frame >= T.pyNote ? {} : { opacity: 0 }),
          }}
        >
          <div style={beat(frame, null, T.pyOut)}>
            <SideNote delay={T.pyNote} label="tx.after_commit" text={"sent only if\nit commits"} />
          </div>
        </div>

        {/* Beat 2: TypeScript */}
        <div style={{ position: "absolute", left: (1920 - 1260) / 2, top: tsTop, ...beat(frame, T.tsIn, T.tsOut) }}>
          <CodeWindow
            title="approve-refund.ts"
            code={TS}
            delay={T.tsType}
            cps={180}
            fontSize={CODE_FONT}
            width={1260}
            highlightLines={[8]}
            highlightFrom={T.tsHighlight}
          />
        </div>

        {/* Beat 3: MCP, no code */}
        <AbsoluteFill style={{ top: STAGE_TOP + TERM_DROP, height: STAGE_BOTTOM - STAGE_TOP, bottom: "auto", justifyContent: "center", alignItems: "center", ...beat(frame, T.termIn, null) }}>
          <Terminal command={MCP} delay={T.termType} cps={60} width={1520} fontSize={35} />
          <Caption delay={T.caption} />
        </AbsoluteFill>

        {/* Language rail */}
        <div
          style={{
            position: "absolute",
            left: 0,
            right: 0,
            top: 900,
            display: "flex",
            justifyContent: "center",
            gap: 20,
          }}
        >
          {langs.map((l, i) => (
            <LangPill key={l} name={l} delay={T.rail + i * 4} active={actives[i]} />
          ))}
        </div>
      </AbsoluteFill>
    </Background>
  );
};

const Caption: React.FC<{ delay: number }> = ({ delay }) => {
  const frame = useCurrentFrame();
  const s = enter(frame, delay, springs.soft);
  return (
    <div
      style={{
        marginTop: 56,
        fontFamily: fonts.display,
        fontSize: 48,
        fontWeight: 600,
        letterSpacing: "-0.02em",
        color: colors.textDim,
        opacity: s,
        transform: `translateY(${interpolate(s, [0, 1], [24, 0])}px)`,
        filter: `blur(${interpolate(s, [0, 1], [8, 0])}px)`,
      }}
    >
      or give{" "}
      <span style={{ backgroundImage: gradients.brand, WebkitBackgroundClip: "text", color: "transparent", fontWeight: 800 }}>
        any MCP agent
      </span>{" "}
      the tools — no code
    </div>
  );
};
