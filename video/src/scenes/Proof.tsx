import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame } from "remotion";
import { alpha, Background } from "../components/Background";
import { Headline, Kicker } from "../components/Text";
import { Counter, Panel } from "../components/UI";
import { durationOf } from "../timeline";
import { colors, ease, enter, fonts, progress, sceneFade, springs } from "../theme";

const TOTAL = durationOf("Proof");
const TILE_W = 796;
const GAP = 40;

/** One proof tile: accent rail, big gradient number, label, mono footnote. */
const ProofTile: React.FC<{
  delay: number;
  accent: string;
  value: React.ReactNode;
  label: string;
  sub?: string;
  /** Frame at which this tile gets its brief highlight sweep. */
  sweepAt: number;
  /** The value paints its own gradient (needed when it contains transformed children). */
  selfPainted?: boolean;
}> = ({ delay, accent, value, label, sub, sweepAt, selfPainted }) => {
  const frame = useCurrentFrame();
  const rail = enter(frame, delay + 6, springs.soft);
  const lab = enter(frame, delay + 10, springs.soft);
  const sweep = progress(frame, sweepAt, sweepAt + 34, ease.inOut);
  const sweepVisible = frame >= sweepAt && frame <= sweepAt + 34;
  return (
    <Panel delay={delay} style={{ width: TILE_W, height: 268, padding: "36px 44px", display: "flex", flexDirection: "column", justifyContent: "center", position: "relative", overflow: "hidden", boxSizing: "border-box" }}>
      {/* accent rail */}
      <div
        style={{
          position: "absolute",
          left: 0,
          top: 0,
          height: 4,
          width: `${rail * 100}%`,
          background: `linear-gradient(90deg, ${accent}, ${accent}${alpha(0)})`,
        }}
      />
      {/* soft corner glow */}
      <div
        style={{
          position: "absolute",
          right: -120,
          top: -120,
          width: 320,
          height: 320,
          borderRadius: "50%",
          background: `radial-gradient(circle, ${accent}${alpha(0.18 * rail)} 0%, transparent 70%)`,
        }}
      />
      {/* highlight sweep */}
      {sweepVisible ? (
        <div
          style={{
            position: "absolute",
            top: 0,
            bottom: 0,
            width: 220,
            left: interpolate(sweep, [0, 1], [-260, TILE_W + 40]),
            background: `linear-gradient(100deg, transparent, rgba(255,255,255,0.07), transparent)`,
            transform: "skewX(-18deg)",
          }}
        />
      ) : null}
      <div style={{ display: "flex", alignItems: "baseline", gap: 28 }}>
        <div
          style={{
            fontFamily: fonts.display,
            fontWeight: 800,
            fontSize: 112,
            letterSpacing: "-0.045em",
            lineHeight: 1,
            ...(selfPainted
              ? {}
              : { backgroundImage: `linear-gradient(100deg, ${colors.text} 0%, ${accent} 120%)`, WebkitBackgroundClip: "text", color: "transparent" }),
            fontVariantNumeric: "tabular-nums",
            whiteSpace: "nowrap",
          }}
        >
          {value}
        </div>
      </div>
      <div
        style={{
          opacity: lab,
          transform: `translateY(${interpolate(lab, [0, 1], [14, 0])}px)`,
          marginTop: 20,
        }}
      >
        <div style={{ fontFamily: fonts.display, fontWeight: 600, fontSize: 36, color: colors.text, letterSpacing: "-0.01em" }}>{label}</div>
        {sub ? <div style={{ fontFamily: fonts.mono, fontSize: 26, color: colors.textDim, marginTop: 10 }}>{sub}</div> : null}
      </div>
    </Panel>
  );
};

const FOOTER = ["Snapshot & serializable isolation", "write-ahead log", "crash recovery", "epoch fencing"];

export const Proof: React.FC = () => {
  const frame = useCurrentFrame();

  // Slow camera push across the scene, plus a gentle lift on the way out.
  const push = interpolate(frame, [0, TOTAL], [1, 1.015]);
  const lift = interpolate(progress(frame, TOTAL - 18, TOTAL, ease.in), [0, 1], [0, -24]);

  const tileDelays = [30, 40, 50, 60];
  const countStart = (i: number) => tileDelays[i] + 8;

  const footerStart = 112;

  return (
    <Background tint={colors.accent}>
      <AbsoluteFill
        style={{
          opacity: sceneFade(frame, TOTAL, 10, 12),
          transform: `translateY(${lift}px) scale(${push})`,
          alignItems: "center",
          justifyContent: "center",
          padding: 120,
        }}
      >
        <div style={{ display: "flex", flexDirection: "column", alignItems: "center" }}>
          <Kicker delay={2}>Under the hood</Kicker>
          <div style={{ height: 22 }} />
          <Headline text="Built like a *database.*" delay={6} size={96} stagger={4} />

          <div
            style={{
              marginTop: 56,
              display: "grid",
              gridTemplateColumns: `${TILE_W}px ${TILE_W}px`,
              gap: GAP,
            }}
          >
            <ProofTile
              delay={tileDelays[0]}
              accent={colors.success}
              sweepAt={150}
              value={
                <Counter from={89} to={0} start={countStart(0) + 14} duration={34} format={(n) => `${Math.round(n)}%`} />
              }
              label="tokens wasted, pessimistic policy"
              sub="down from 89% with textbook wound-wait"
            />
            <ProofTile
              delay={tileDelays[1]}
              accent={colors.accent2}
              sweepAt={158}
              value={<Counter from={0} to={5926} start={countStart(1)} duration={48} />}
              label="durable commits per second"
              sub="fsync + group commit"
            />
            <ProofTile
              delay={tileDelays[2]}
              accent={colors.accent}
              sweepAt={166}
              value={
                <>
                  <Counter from={0} to={1.8} start={countStart(2)} duration={44} format={(n) => n.toFixed(1)} />
                  <span style={{ fontSize: 64, letterSpacing: "-0.02em", marginLeft: 12 }}>ms</span>
                </>
              }
              label="p99 commit latency"
            />
            <ProofTile
              delay={tileDelays[3]}
              accent={colors.money}
              sweepAt={174}
              selfPainted
              value={<ZeroPop start={countStart(3) + 4} />}
              label="runtime dependencies"
            />
          </div>

          {/* footer facts */}
          <div
            style={{
              marginTop: 52,
              display: "flex",
              alignItems: "center",
              gap: 18,
              fontFamily: fonts.mono,
              fontSize: 26,
              color: colors.textDim,
              whiteSpace: "nowrap",
            }}
          >
            {FOOTER.map((t, i) => (
              <FooterItem key={t} start={footerStart + i * 5} dot={i > 0}>
                {t}
              </FooterItem>
            ))}
            <FooterItem start={footerStart + FOOTER.length * 5} dot>
              <span style={{ color: colors.accent2, fontWeight: 700 }}>
                <Counter from={0} to={209} start={footerStart + FOOTER.length * 5} duration={30} />
              </span>{" "}
              tests
            </FooterItem>
          </div>
        </div>
      </AbsoluteFill>
    </Background>
  );
};

const ZeroPop: React.FC<{ start: number }> = ({ start }) => {
  const frame = useCurrentFrame();
  const s = enter(frame, start, springs.bouncy);
  return (
    <span
      style={{
        display: "inline-block",
        transform: `scale(${interpolate(s, [0, 1], [0.4, 1])})`,
        transformOrigin: "left bottom",
        opacity: Math.min(1, s * 1.4),
        backgroundImage: `linear-gradient(100deg, ${colors.text} 0%, ${colors.money} 120%)`,
        WebkitBackgroundClip: "text",
        color: "transparent",
        paddingRight: 6,
      }}
    >
      0
    </span>
  );
};

const FooterItem: React.FC<{ start: number; dot?: boolean; children: React.ReactNode }> = ({ start, dot, children }) => {
  const frame = useCurrentFrame();
  const s = enter(frame, start, springs.soft);
  return (
    <span
      style={{
        display: "inline-flex",
        alignItems: "center",
        gap: 18,
        opacity: s,
        transform: `translateY(${interpolate(s, [0, 1], [12, 0])}px)`,
        filter: `blur(${interpolate(s, [0, 1], [6, 0])}px)`,
      }}
    >
      {dot ? <span style={{ color: colors.textFaint }}>·</span> : null}
      <span>{children}</span>
    </span>
  );
};

