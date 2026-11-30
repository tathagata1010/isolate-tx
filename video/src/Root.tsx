import React from "react";
import { Composition } from "remotion";
import { Launch } from "./Launch";
import { scenes, SceneId } from "./timeline";
import { FPS, HEIGHT, WIDTH } from "./theme";
import { ColdOpen } from "./scenes/ColdOpen";
import { TheBug } from "./scenes/TheBug";
import { WhyItHappens } from "./scenes/WhyItHappens";
import { LogoReveal } from "./scenes/LogoReveal";
import { TheFix } from "./scenes/TheFix";
import { HowYouUseIt } from "./scenes/HowYouUseIt";
import { Proof } from "./scenes/Proof";
import { Everywhere } from "./scenes/Everywhere";
import { CallToAction } from "./scenes/CallToAction";
import { totalFrames } from "./timeline";

const sceneComponents: Record<SceneId, React.FC> = {
  ColdOpen, TheBug, WhyItHappens, LogoReveal, TheFix, HowYouUseIt, Proof, Everywhere, CallToAction,
};

/** "Launch" is the film. Each scene is also its own composition, for rendering stills while editing. */
export const Root: React.FC = () => (
  <>
    <Composition id="Launch" component={Launch} durationInFrames={totalFrames} fps={FPS} width={WIDTH} height={HEIGHT} />
    {scenes.map((s) => (
      <Composition key={s.id} id={s.id} component={sceneComponents[s.id]} durationInFrames={s.duration} fps={FPS} width={WIDTH} height={HEIGHT} />
    ))}
  </>
);
