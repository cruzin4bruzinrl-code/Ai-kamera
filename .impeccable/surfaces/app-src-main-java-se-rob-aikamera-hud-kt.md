---
version: 1
slug: "app-src-main-java-se-rob-aikamera-hud-kt"
primary_target: "app/src/main/java/se/rob/aikamera/Hud.kt"
related_targets: ["app/src/main/java/se/rob/aikamera/Shaders.kt"]
---

# Viewfinder

Scope: the single camera screen (Hud.kt + display pass in Shaders.kt). Mode: Operate.
Task: frame, zoom, capture photo/video, toggle and compare the AI engine. Very high frequency, one hand, any light.

## Direction contract
THESIS: The live image is the canvas and the glass is cut from it: every control panel is a lens of the viewfinder itself, blurred and refracted on the GPU, never an opaque bar. Refuses the black chrome bar camera layout.
OWN-WORLD: Ground is the photo; outside the frame, the frame's own blurred light, dimmed. Glass: GPU-frosted, slight saturation lift, refractive edge, top-lit hairline rim, soft offset shadow. Ink: near-white #F4F6F8; one signal colour, record red #FF453A; AI live dot mint #7FD3C8. Google Sans Flex.
STORY: User sees the enhanced scene instantly, knows AI is on from the top pill, zooms with chips or pinch, holds to see Original, captures.
FIRST VIEWPORT: Full-bleed frame; top-centre glass pill "AI · Färg · Skärpa"; zoom capsule centred above a bottom glass deck holding FOTO/VIDEO switch, 76dp shutter centred, thumbnail left, flip right.
FORM: One UI camera topology, glass rendered in the image pipeline. seed: none (pinned) "frosted/liquid glass, One UI/Pixel-like polish, smooth non-abrupt animations"
FINISH: unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance
