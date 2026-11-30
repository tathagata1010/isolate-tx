import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame } from "remotion";
import { Background, alpha } from "../components/Background";
import { Logo, LogoMark } from "../components/Logo";
import { Headline } from "../components/Text";
import { Chip, Panel } from "../components/UI";
import { durationOf } from "../timeline";
import { colors, ease, enter, fonts, gradients, progress, radius, sceneFade, springs, type } from "../theme";

const TOTAL = durationOf("CallToAction"); // 300
const CPS = 46;

/** Final beat: the CTA clears, the mark and the line take the stage. */
const CLEAR_AT = 182;
const MARK_AT = 190;
const LINE_AT = 198;
/** Fade to black; content is fully gone 8 frames before the cut. */
const BLACK_FROM = 276;
const BLACK_AT = TOTAL - 8;

const COMMANDS = [
  { cmd: "docker run -p 7070:7070 ghcr.io/tathagata1010/isolate", label: "Server", delay: 26 },
  { cmd: "pip install isolate-tx", label: "Python", delay: 70 },
  { cmd: "npm i isolate-tx", label: "TypeScript", delay: 96 },
];

const typedFrames = (cmd: string) => Math.ceil((cmd.length / CPS) * 30);

const URL_AT = 120;
const CHIPS_AT = 140;

/** One typed command row inside the install window. */
const CommandRow: React.FC<{ cmd: string; label: string; delay: number; last: boolean }> = ({ cmd, label, delay, last }) => {
  const frame = useCurrentFrame();
  const s = enter(frame, delay - 4, springs.snappy);
  const n = Math.max(0, Math.min(cmd.length, Math.floor(((frame - delay) / 30) * CPS)));
  const doneAt = delay + typedFrames(cmd);
  const done = frame >= doneAt;
  const blink = Math.floor(frame / 15) % 2 === 0;
  // The caret lives on the row being typed; it lingers (blinking) only on the last row once finished.
  const showCaret = frame >= delay && (!done || (last && blink));
  const check = enter(frame, doneAt + 2, springs.bouncy);
  return (
    <div
      style={{
        display: "flex",
        alignItems: "center",
        height: 64,
        padding: "0 36px",
        opacity: s,
        transform: `translateX(${interpolate(s, [0, 1], [-18, 0])}px)`,
      }}
    >
      <div style={{ flex: 1, whiteSpace: "pre", fontFamily: fonts.mono, fontSize: 32, color: colors.text }}>
        <span style={{ color: colors.accent2 }}>$ </span>
        {cmd.slice(0, n)}
        {showCaret ? <span style={{ color: colors.accent2 }}>▍</span> : null}
      </div>
      <div
        style={{
          display: "flex",
          alignItems: "center",
          gap: 14,
          fontFamily: fonts.mono,
          fontSize: type.small,
          color: colors.textDim,
          opacity: Math.min(1, check * 1.4),
          transform: `translateX(${interpolate(check, [0, 1], [12, 0])}px)`,
        }}
      >
        {label}
        <div
          style={{
            width: 30,
            height: 30,
            borderRadius: 15,
            background: `${colors.success}${alpha(0.16)}`,
            border: `1px solid ${colors.success}${alpha(0.6)}`,
            color: colors.success,
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            fontSize: 18,
            fontWeight: 700,
            transform: `scale(${interpolate(check, [0, 1], [0.4, 1])})`,
          }}
        >
          ✓
        </div>
      </div>
    </div>
  );
};

/** Frosted terminal window holding the three ways in. */
const InstallWindow: React.FC = () => (
  <Panel delay={16} style={{ width: 1360, overflow: "hidden" }}>
    <div
      style={{
        display: "flex",
        alignItems: "center",
        gap: 10,
        padding: "18px 26px",
        borderBottom: `1px solid ${colors.panelBorder}`,
        background: "rgba(255,255,255,0.02)",
        borderTopLeftRadius: radius.lg,
        borderTopRightRadius: radius.lg,
      }}
    >
      {["#FF5F57", "#FEBC2E", "#28C840"].map((c) => (
        <div key={c} style={{ width: 14, height: 14, borderRadius: 7, background: c, opacity: 0.85 }} />
      ))}
      <div style={{ marginLeft: 14, fontFamily: fonts.mono, fontSize: 20, color: colors.textDim }}>get started</div>
    </div>
    <div style={{ padding: "22px 0" }}>
      {COMMANDS.map((c, i) => (
        <CommandRow key={c.cmd} cmd={c.cmd} label={c.label} delay={c.delay} last={i === COMMANDS.length - 1} />
      ))}
    </div>
  </Panel>
);

/** Repo URL: rises in and a light sweep wipes it on in the brand gradient. */
const RepoUrl: React.FC = () => {
  const frame = useCurrentFrame();
  const s = enter(frame, URL_AT, springs.soft);
  const wipe = progress(frame, URL_AT, URL_AT + 26, ease.out);
  return (
    <div
      style={{
        fontFamily: fonts.display,
        fontWeight: 700,
        fontSize: 50,
        letterSpacing: "-0.02em",
        backgroundImage: gradients.brand,
        WebkitBackgroundClip: "text",
        color: "transparent",
        whiteSpace: "nowrap",
        opacity: s,
        transform: `translateY(${interpolate(s, [0, 1], [24, 0])}px)`,
        filter: `blur(${interpolate(s, [0, 1], [8, 0])}px)`,
        clipPath: `inset(-20% ${(1 - wipe) * 100}% -20% 0)`,
        paddingBottom: 6,
      }}
    >
      github.com/tathagata1010/isolate-tx
    </div>
  );
};

export const CallToAction: React.FC = () => {
  const frame = useCurrentFrame();

  // CTA block clears upward and softens before the final line arrives.
  const clear = progress(frame, CLEAR_AT, CLEAR_AT + 18, ease.inOut);
  const logoIn = enter(frame, 0, springs.soft);

  // Final beat.
  const mark = enter(frame, MARK_AT, springs.soft);
  const glow = progress(frame, MARK_AT, MARK_AT + 40, ease.out);
  const finalDrift = interpolate(frame, [MARK_AT, TOTAL], [1, 1.035], { extrapolateLeft: "clamp", extrapolateRight: "clamp" });
  const black = progress(frame, BLACK_FROM, BLACK_AT, ease.inOut);

  return (
    <AbsoluteFill style={{ backgroundColor: "#000" }}>
      <AbsoluteFill style={{ opacity: 1 - black }}>
        <Background intensity={interpolate(clear, [0, 1], [1, 1.25])}>
          <AbsoluteFill style={{ opacity: sceneFade(frame, BLACK_AT, 10, BLACK_AT - BLACK_FROM) }}>
            {/* CTA block */}
            {frame < CLEAR_AT + 20 ? (
              <AbsoluteFill
                style={{
                  flexDirection: "column",
                  alignItems: "center",
                  justifyContent: "center",
                  gap: 52,
                  paddingTop: 10,
                  opacity: 1 - clear,
                  transform: `translateY(${-40 * clear}px) scale(${1 - 0.03 * clear})`,
                  filter: `blur(${10 * clear}px)`,
                }}
              >
                <div
                  style={{
                    opacity: logoIn,
                    transform: `translateY(${interpolate(logoIn, [0, 1], [-24, 0])}px)`,
                    marginBottom: 6,
                  }}
                >
                  <Logo size={92} animateFrom={2} wordDelay={8} />
                </div>
                <InstallWindow />
                <div style={{ display: "flex", flexDirection: "column", alignItems: "center", gap: 30 }}>
                  <RepoUrl />
                  <div style={{ display: "flex", gap: 20 }}>
                    <Chip delay={CHIPS_AT} size={30} color={colors.accent2}>
                      Open source
                    </Chip>
                    <Chip delay={CHIPS_AT + 6} size={30} color={colors.accent}>
                      MIT
                    </Chip>
                  </div>
                </div>
              </AbsoluteFill>
            ) : null}

            {/* Final beat: mark + line, centered */}
            {frame >= MARK_AT - 2 ? (
              <AbsoluteFill
                style={{
                  flexDirection: "column",
                  alignItems: "center",
                  justifyContent: "center",
                  gap: 64,
                  transform: `scale(${finalDrift})`,
                }}
              >
                <div
                  style={{
                    position: "absolute",
                    width: 900,
                    height: 900,
                    borderRadius: 450,
                    background: `radial-gradient(circle, ${colors.accent}${alpha(0.22 * glow)} 0%, ${colors.accent2}${alpha(0.08 * glow)} 35%, transparent 65%)`,
                  }}
                />
                <div
                  style={{
                    opacity: mark,
                    transform: `translateY(${interpolate(mark, [0, 1], [30, 0])}px) scale(${interpolate(mark, [0, 1], [0.85, 1])})`,
                  }}
                >
                  <LogoMark size={190} animateFrom={MARK_AT + 4} />
                </div>
                <Headline text="Let your agents share *safely.*" delay={LINE_AT} size={type.h1} stagger={3} />
              </AbsoluteFill>
            ) : null}
          </AbsoluteFill>
        </Background>
      </AbsoluteFill>
    </AbsoluteFill>
  );
};
