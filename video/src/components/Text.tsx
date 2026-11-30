import React from "react";
import { interpolate, useCurrentFrame } from "remotion";
import { colors, enter, fonts, gradients, springs, type } from "../theme";

/**
 * Kinetic headline: words rise and un-blur one after another. Wrap a word in `*stars*` to paint it with
 * the brand gradient, or `!bangs!` for the danger gradient.
 */
export const Headline: React.FC<{
  text: string;
  delay?: number;
  size?: number;
  stagger?: number;
  align?: "center" | "left";
  weight?: number;
  color?: string;
  maxWidth?: number;
  style?: React.CSSProperties;
}> = ({ text, delay = 0, size = type.h1, stagger = 3, align = "center", weight = 800, color = colors.text, maxWidth = 1600, style }) => {
  const frame = useCurrentFrame();
  const words = text.split(" ");
  return (
    <div
      style={{
        fontFamily: fonts.display,
        fontSize: size,
        fontWeight: weight,
        lineHeight: 1.08,
        letterSpacing: "-0.035em",
        color,
        textAlign: align,
        maxWidth,
        display: "flex",
        flexWrap: "wrap",
        justifyContent: align === "center" ? "center" : "flex-start",
        columnGap: size * 0.26,
        ...style,
      }}
    >
      {words.map((raw, i) => {
        const s = enter(frame, delay + i * stagger, springs.snappy);
        const marked = raw.match(/^([*!])(.+)\1([.,!?:]?)$/); // *word* or !word!, optional punctuation
        const brand = marked?.[1] === "*";
        const danger = marked?.[1] === "!";
        const word = marked ? marked[2] + marked[3] : raw;
        const paint: React.CSSProperties =
          brand || danger
            ? { backgroundImage: brand ? gradients.brand : gradients.danger, WebkitBackgroundClip: "text", color: "transparent" }
            : {};
        return (
          <span
            key={i}
            style={{
              display: "inline-block",
              opacity: s,
              transform: `translateY(${interpolate(s, [0, 1], [size * 0.45, 0])}px)`,
              filter: `blur(${interpolate(s, [0, 1], [10, 0])}px)`,
              ...paint,
            }}
          >
            {word}
          </span>
        );
      })}
    </div>
  );
};

/** Small uppercase label above a headline. */
export const Kicker: React.FC<{ children: React.ReactNode; delay?: number; color?: string }> = ({
  children,
  delay = 0,
  color = colors.accent2,
}) => {
  const frame = useCurrentFrame();
  const s = enter(frame, delay);
  return (
    <div
      style={{
        fontFamily: fonts.mono,
        fontSize: type.small,
        fontWeight: 500,
        letterSpacing: "0.22em",
        textTransform: "uppercase",
        color,
        opacity: s,
        transform: `translateY(${interpolate(s, [0, 1], [16, 0])}px)`,
      }}
    >
      {children}
    </div>
  );
};

/** Body copy that fades up. */
export const Sub: React.FC<{ children: React.ReactNode; delay?: number; size?: number; color?: string; style?: React.CSSProperties }> = ({
  children,
  delay = 0,
  size = type.body,
  color = colors.textDim,
  style,
}) => {
  const frame = useCurrentFrame();
  const s = enter(frame, delay, springs.soft);
  return (
    <div
      style={{
        fontFamily: fonts.display,
        fontSize: size,
        fontWeight: 500,
        lineHeight: 1.4,
        color,
        opacity: s,
        transform: `translateY(${interpolate(s, [0, 1], [20, 0])}px)`,
        ...style,
      }}
    >
      {children}
    </div>
  );
};

/** Text typed character by character, with a blinking caret while typing. */
export const Typewriter: React.FC<{
  text: string;
  delay?: number;
  cps?: number;
  style?: React.CSSProperties;
  caret?: boolean;
}> = ({ text, delay = 0, cps = 28, style, caret = true }) => {
  const frame = useCurrentFrame();
  const chars = Math.max(0, Math.floor(((frame - delay) / 30) * cps));
  const shown = text.slice(0, chars);
  const typing = chars < text.length && frame >= delay;
  const blink = Math.floor(frame / 15) % 2 === 0;
  return (
    <span style={style}>
      {shown}
      {caret && (typing || blink) && frame >= delay ? (
        <span style={{ opacity: 0.9, color: colors.accent2 }}>▍</span>
      ) : null}
    </span>
  );
};
