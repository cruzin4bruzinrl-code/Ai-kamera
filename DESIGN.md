# Design — AI Kamera

Platform: Android (Galaxy S24, One UI). Mode: Operate. Single screen: the viewfinder.

## World
The photo is the ground. Controls float on glass that is rendered by the image pipeline itself
(Shaders.DISPLAY): the panel area is the live frame, blurred from a 1/16-res copy, refracted 10 % at the rim,
saturation lifted 1.3, frosted (×0.66 + 0.05), and capped at luminance 0.34 so white ink stays legible over
bright scenes. Top-lit 1.4 px rim highlight; soft shadow offset 6 px below each panel.
Outside the frame: the frame's own blurred light at 30 %.

## Colour
- Ink `#F4F6F8` (text, icons, shutter ring)
- Record red `#FF453A` (video shutter, rec dot)
- AI mint `#7FD3C8` (AI live dot, update dot)
- Dark ink on active zoom chip `#101418`
No other colours; everything else is the photograph.

## Type
Google Sans Flex (res/font gsf_medium, gsf_regular), sp units.
Labels 13 sp medium; mode switch tracked +0.1em uppercase; inactive zoom chips 12 sp.
Numbers in Swedish format (0,6 · 2,4×).

## Layout (dp)
- Bottom deck: inset 12 from sides and above nav bar, 168 tall, radius 34. Mode switch row 32 from top
  (labels ±50 from centre, selection pill 88×32). Shutter centre 66 above deck bottom.
- Shutter: ring 36 r / 3 stroke; disc 29 r, morphs to 22 rounded square while recording.
- Thumbnail 48, radius 14, hairline ink 35 %. Flip button 48 circle, white 13 %.
- Zoom capsule: 48 tall, 52 per chip, 16 above deck. Active chip: 36 ink disc with live value.
- Status pill: 36 tall, 10 below status bar, width follows label. Update button 40 at top right.
- Touch targets ≥ 48.

## Motion
Emphasized decelerate (0.05, 0.7, 0.1, 1) for state changes, 300–420 ms; standard (0.2, 0, 0, 1) for zoom
glides. AI on/off and compare crossfade in the shader (no cut). Mode/camera switch: frame veils into its own
blur, reconfigures, clears. Icons rotate with the device. Capture: shutter press + 55 % white flash.
