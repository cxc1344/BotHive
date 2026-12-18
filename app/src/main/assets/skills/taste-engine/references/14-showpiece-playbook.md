# 14 · Showpiece playbook (what "审美在线" means in practice)

1. **One idea, executed to the pixel.** Decide the world and its single set piece before writing CSS. A glass orb, a halftone overprint, an enso that draws itself, a spotlight that reveals outlined type.
2. **Scale contrast.** The headline is 10–20× the body size; the rest is small, quiet, precisely aligned. Mid-sized everything = template.
3. **Restraint in colour.** 1 ink + 1 paper + 1 accent (riso is the exception: its three inks ARE the system). Colour only where it means something.
4. **Material, not decoration.** Paper grain, ink multiply, phosphor scanlines, satin gradients — render the material the world is made of; never a generic gradient blob.
5. **Motion has a personality.** Brutal: stepped. Washi: ≥900ms. Maison: 1.2s expo-out. Film: inertial lerp. Pick one; apply to everything.
6. **Detail layer.** Focus rings in-world, selection colour, hover states that continue the material, a real footer, real copy in a real domain.
7. **Verify like a skeptic.** Screenshot at 390 and 1440, scroll the whole page, tab through, toggle reduced-motion.
Study: `assets/styles/*.html` — compare how each style uses a single set piece.
