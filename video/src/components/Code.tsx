import React from "react";
import { useCurrentFrame } from "remotion";
import { colors, fonts, radius } from "../theme";
import { Panel } from "./UI";

const KEYWORDS = new Set([
  "from", "import", "def", "return", "if", "else", "for", "in", "with", "as", "await", "async", "const",
  "let", "new", "function", "export", "true", "false", "None", "null", "print", "boolean", "long",
]);

/** Minimal tokenizer: strings, comments, keywords, numbers, calls. Good enough for on-screen snippets. */
const highlight = (line: string): React.ReactNode[] => {
  const out: React.ReactNode[] = [];
  const re = /(#.*$|\/\/.*$)|("[^"]*"|'[^']*'|`[^`]*`)|(\b\d[\d_]*\b)|(\b[A-Za-z_][A-Za-z0-9_]*\b)(?=\()|(\b[A-Za-z_][A-Za-z0-9_]*\b)|(\s+)|([^\sA-Za-z0-9_"'`#]+)/g;
  let m: RegExpExecArray | null;
  let i = 0;
  while ((m = re.exec(line)) !== null) {
    const [tok, comment, str, num, call, word] = m;
    let color: string = colors.text;
    if (comment) color = colors.textFaint;
    else if (str) color = colors.accent2;
    else if (num) color = colors.money;
    else if (call) color = colors.agentA;
    else if (word && KEYWORDS.has(word)) color = colors.accent;
    out.push(
      <span key={i++} style={{ color, fontStyle: comment ? "italic" : undefined }}>
        {tok}
      </span>,
    );
  }
  return out;
};

/**
 * Editor window with traffic lights, a title, and code that types itself in. `highlightLines` gets a
 * soft glow bar (1-based line numbers) to point at the line that matters.
 */
export const CodeWindow: React.FC<{
  title: string;
  code: string;
  delay?: number;
  cps?: number;
  fontSize?: number;
  width?: number;
  highlightLines?: number[];
  highlightFrom?: number;
  style?: React.CSSProperties;
}> = ({ title, code, delay = 0, cps = 60, fontSize = 26, width = 1100, highlightLines = [], highlightFrom = 0, style }) => {
  const frame = useCurrentFrame();
  const visible = Math.max(0, Math.floor(((frame - delay) / 30) * cps));
  const lines = code.split("\n");
  let budget = visible;
  return (
    <Panel delay={delay - 6} style={{ width, overflow: "hidden", ...style }}>
      <div
        style={{
          display: "flex",
          alignItems: "center",
          gap: 10,
          padding: "18px 24px",
          borderBottom: `1px solid ${colors.panelBorder}`,
          background: "rgba(255,255,255,0.02)",
          borderTopLeftRadius: radius.lg,
          borderTopRightRadius: radius.lg,
        }}
      >
        {["#FF5F57", "#FEBC2E", "#28C840"].map((c) => (
          <div key={c} style={{ width: 14, height: 14, borderRadius: 7, background: c, opacity: 0.85 }} />
        ))}
        <div style={{ marginLeft: 14, fontFamily: fonts.mono, fontSize: 20, color: colors.textDim }}>{title}</div>
      </div>
      <div style={{ padding: "26px 0", fontFamily: fonts.mono, fontSize, lineHeight: 1.6 }}>
        {lines.map((line, idx) => {
          const take = Math.max(0, Math.min(line.length, budget));
          budget -= line.length + 1;
          const lit = highlightLines.includes(idx + 1) && frame >= highlightFrom;
          return (
            <div
              key={idx}
              style={{
                display: "flex",
                padding: "0 28px",
                background: lit ? `linear-gradient(90deg, ${colors.accent}33, transparent 80%)` : undefined,
                borderLeft: `3px solid ${lit ? colors.accent : "transparent"}`,
                minHeight: fontSize * 1.6,
                whiteSpace: "pre",
              }}
            >
              <span style={{ width: 44, color: colors.textFaint, userSelect: "none" }}>{idx + 1}</span>
              <span>{highlight(line.slice(0, take))}</span>
            </div>
          );
        })}
      </div>
    </Panel>
  );
};

/** One-line terminal command with a prompt, typed in. */
export const Terminal: React.FC<{ command: string; delay?: number; cps?: number; width?: number; fontSize?: number; output?: string; outputDelay?: number }> = ({
  command,
  delay = 0,
  cps = 40,
  width = 1200,
  fontSize = 30,
  output,
  outputDelay,
}) => {
  const frame = useCurrentFrame();
  const n = Math.max(0, Math.floor(((frame - delay) / 30) * cps));
  const done = n >= command.length;
  const blink = Math.floor(frame / 15) % 2 === 0;
  return (
    <Panel delay={delay - 6} style={{ width, padding: "26px 32px", fontFamily: fonts.mono, fontSize }}>
      <div style={{ whiteSpace: "pre", color: colors.text }}>
        <span style={{ color: colors.accent2 }}>$ </span>
        {command.slice(0, n)}
        {!done || blink ? <span style={{ color: colors.accent2 }}>▍</span> : null}
      </div>
      {output && frame >= (outputDelay ?? delay + (command.length / cps) * 30 + 8) ? (
        <div style={{ whiteSpace: "pre", color: colors.textDim, marginTop: 12, fontSize: fontSize * 0.8 }}>{output}</div>
      ) : null}
    </Panel>
  );
};
