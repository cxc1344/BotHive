# Third-party notices

## PRoot

This patch packages Android-native PRoot executables built from the Termux PRoot project. PRoot is licensed under GNU General Public License v2 (GPL-2.0); see `licenses/GPL-2.0.txt`.

- Upstream source: https://github.com/termux/proot
- Source revision represented by the pinned Android binary build: `a179d3e8a4e045aaa1fb8cc3284f23509d96d353`
- Source at that revision: https://github.com/termux/proot/tree/a179d3e8a4e045aaa1fb8cc3284f23509d96d353
- Android binary package and build workflow: https://github.com/ahmed-alnassif/proot
- Pinned release: `v26.10.08-a179d3e`

The APK build downloads the four ABI archives from that release and checks the SHA-256 digest before packaging. The binaries are invoked as separate processes; they are not loaded into the app process as JNI libraries. The archive build workflow uses Android NDK r29 and statically links talloc.

SHA-256 pins:

| Android ABI | Release archive | SHA-256 |
|---|---|---|
| arm64-v8a | proot-aarch64.zip | d621d71fb68bf07accbada37ffc4208cf4a963eed70916ee68f848cbd9555cc3 |
| armeabi-v7a | proot-arm.zip | 0c382c0512c3d536dc0685f3f6264b326073c071ebdd961e3346799aae8dd5b3 |
| x86_64 | proot-x86_64.zip | ef06aeb47f5bb9c96bb9019fe8efa320ed199151020428b2335af6035c05f166 |
| x86 | proot-x86.zip | 640da6a26dec3e86d3bdf4f3b9d8f6dd0466ba7be0de36b1ca6e508229610f36 |

The PRoot source is available from the upstream repository at the pinned revision. The release/build repository includes its own GPL-3.0 license for its build scripts; see https://github.com/ahmed-alnassif/proot/blob/main/LICENSE.

## Ubuntu Base, Node.js and public trust roots

The APK ships the original, byte-identical Ubuntu Base 24.04.3 arm64 and amd64
tarballs, not a BotHive-branded build of Ubuntu. Ubuntu is a trademark of Canonical;
this independent application is not affiliated with or endorsed by Canonical.
The only changes (adding Node, the trusted CA bundle, application scripts, user
files and local configuration) are made in the user's private directory on the
device after extraction. No distribution archive is modified or repacked.
Legacy armhf uses the separate, pinned online Ubuntu download.

- Ubuntu release and hashes: https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/
- Trademark and redistribution policy: https://canonical.com/legal/intellectual-property-policy
- All original notices, including /usr/share/doc/*/copyright, /usr/share/common-licenses
  and /var/lib/dpkg/status, remain inside each image. For the installed architecture
  they are also available directly inside the extracted Ubuntu environment.
- See the APK's assets/bix-runtime/ubuntu-sources.json for the exact package names,
  corresponding source versions and upstream source pages (including all binaries
  built from each source). Also see https://archive.ubuntu.com/ubuntu/pool/ and
  https://snapshot.ubuntu.com/. Distributors must provide access to corresponding
  source and build scripts as required by each license; an upstream link is not
  a substitute for the distributor's own obligations.
- Node.js v24.24.0 (with npm and npx): https://nodejs.org/dist/v24.24.0/
  Full licenses are inside the archives, including /opt/node/LICENSE and
  /opt/node/lib/node_modules/npm/LICENSE after extraction. Node and bundled
  libraries retain their individual copyrights and license terms.
  Corresponding source: https://nodejs.org/dist/v24.24.0/node-v24.24.0.tar.gz
- Unmodified public Mozilla trust roots converted by the curl project, 2026-12-03:
  https://curl.se/ca/cacert-2026-12-03.pem and https://curl.se/docs/caextract.html .
  The bundle header identifies the source and converter. Mozilla Public License 2.0:
  https://www.mozilla.org/MPL/2.0/ and /usr/share/common-licenses/MPL-2.0 in the images.

The build and APK lock files (tools/bix-runtime.lock.json, assets/bix-runtime/runtime.json)
list exact HTTPS URLs, byte lengths and SHA-256 digests. The .bhpkg extension only
prevents Android asset processing; the files can be read as their original
tar.gz or PEM formats. TarExtract.kt is an in-repository reader. Proprietary
model CLIs, user accounts, API keys and third-party Claude Cage are not shipped.

## Shizuku

The optional Shizuku channel uses the Shizuku API (`dev.rikka.shizuku:api` and `:provider`), licensed under the Apache License 2.0.

- Project: https://github.com/RikkaApps/Shizuku
- The channel is inert unless the user installs Shizuku separately and grants this app permission inside it.

## Important runtime limitation

PRoot is userspace syscall/path emulation on the Android host kernel. It is not a Linux virtual machine, does not create kernel namespaces or cgroups, and must not be treated as a security boundary between mutually hostile code or Bots.

## Bundled fonts

Four font files under `app/src/main/res/font/` provide the interface typography:

| File | Face | License |
|---|---|---|
| `serif_regular.otf`, `serif_bold.otf` | Noto Serif SC (subset) | SIL Open Font License 1.1 |
| `mono_regular.otf`, `mono_bold.otf` | Latin Modern Mono | GUST Font License |

**Noto Serif SC** — Google/Adobe's CJK serif family. The files here are **subsets**, not the
originals: reduced to GB2312 (6,763 hanzi) plus ASCII, Greek, general punctuation, arrows, math
operators, box drawing and dingbats, which brings each weight from ~11 MB down to ~2.3 MB. Glyph
outlines and metrics are unmodified; only unused glyphs were removed, so the reserved font name
was not changed.

- Upstream: https://github.com/notofonts/noto-cjk
- License: SIL Open Font License 1.1 — https://scripts.sil.org/OFL
- Subsetting performed with fontTools.

**Latin Modern Mono** — from the GUST Latin Modern family (a descendant of Knuth's Computer
Modern), used for code blocks, tool output and tables.

- Upstream: https://www.gust.org.pl/projects/e-foundry/latin-modern
- License: GUST Font License — https://www.gust.org.pl/projects/e-foundry/licenses/gfl.txt
- Fetched unmodified from CTAN (`fonts/lm`).

Coverage note: the serif face carries Chinese, Latin and math symbols in one family, so mixed
copy shares one weight and rhythm. Latin Modern Mono has no CJK glyphs; Chinese inside code
blocks falls back to the platform font, which is acceptable because code is mostly ASCII.


## Kyant Backdrop (AndroidLiquidGlass)

Parts of the liquid glass rendering are adapted from Kyant's AndroidLiquidGlass ("Backdrop" library), licensed under the Apache License 2.0; see `licenses/Apache-2.0-Kyant-Backdrop.txt`.

- Project: https://github.com/Kyant0/AndroidLiquidGlass
- Revision used as reference: `28df770f7a7b4e5aec58b3a27e4e242c72739625`
- Adapted (not copied verbatim): the rounded-rectangle SDF and its gradient, the circle-map edge refraction profile and the colour-dispersion idea (`app/src/main/java/app/opengrok/liquid/LiquidShaders.kt`), and the approach of recording content into a graphics layer that glass above it samples (`liquid/LiquidBackdrop.kt`). Modifications: merged into one AGSL pass with magnification, 3-tap dispersion, vibrancy, tint, rim light and press glow; single corner radius; Android 12 and Android 8–11 fallbacks. No library code or binaries are bundled.
