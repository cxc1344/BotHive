/*
   Portions copyright 2025 Kyant (AndroidLiquidGlass / "Backdrop", https://github.com/Kyant0/AndroidLiquidGlass,
   revision 28df770f7a7b4e5aec58b3a27e4e242c72739625): the rounded-rect SDF, its gradient, the circle-map
   refraction profile and the colour-dispersion idea are adapted from backdrop/internal/Shaders.kt.

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.

   Modifications for BotHive 0.9.1 (2026-12): merged refraction, centre magnification, 3-tap dispersion,
   vibrancy, tint/dim, specular rim and press glow into ONE pass so a glass surface costs a single
   RuntimeShader evaluation; single corner radius; AGSL for Android 13+ only.
 */

package app.opengrok.liquid

/** AGSL sources for the liquid glass lens (Android 13+). */
internal object LiquidShaders {

    private const val SDF = """
float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0) + float2(0.0001));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

float circleMap(float x) {
    return 1.0 - sqrt(max(0.0, 1.0 - x * x));
}
"""

    /**
     * One-pass lens. The input `content` is the (already blurred) backdrop recorded into the glass layer,
     * with the glass rect at [origin]..[origin]+[size] inside it.
     */
    const val LENS = """
uniform shader content;
uniform float2 size;
uniform float2 origin;
uniform float radius;
uniform float refH;
uniform float refAmt;
uniform float zoom;
uniform float disp;
uniform float sat;
uniform float4 tint;
uniform float bright;
uniform float rim;
uniform float rimW;
uniform float2 light;
uniform float glow;
uniform float dark;
$SDF
half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 p = coord - origin - halfSize;
    float r = min(radius, min(halfSize.x, halfSize.y));
    float sd = sdRoundedRect(p, halfSize, r);
    if (sd > 1.5) {
        return content.eval(coord);
    }
    float depth = max(-sd, 0.0);
    float gradR = min(r * 1.5, min(halfSize.x, halfSize.y));
    float2 g = normalize(gradSdRoundedRect(p, halfSize, gradR));

    // centre magnification: strongest in the middle, fading out towards the refraction band
    float inner = clamp(depth / max(refH * 2.0, 1.0), 0.0, 1.0);
    float z = mix(1.0, zoom, inner);
    float2 centre = origin + halfSize;
    float2 base = centre + p / z;

    // edge lensing (circle-map profile): pixels near the rim sample from further inside
    float t = clamp(1.0 - depth / max(refH, 0.001), 0.0, 1.0);
    float d = circleMap(t) * refAmt;
    float2 sc = base - g * d;

    half4 c;
    if (disp > 0.001) {
        float2 o = g * (d * 0.42 + 0.6) * disp;
        half4 cr = content.eval(sc + o);
        half4 cg = content.eval(sc);
        half4 cb = content.eval(sc - o);
        c = half4(cr.r, cg.g, cb.b, cg.a);
    } else {
        c = content.eval(sc);
    }

    // vibrancy, then the material tint (dims bright content under text) and brightness lift
    half l = dot(c.rgb, half3(0.2126, 0.7152, 0.0722));
    c.rgb = clamp(mix(half3(l), c.rgb, half(sat)), half3(0.0), half3(1.0));
    c.rgb = mix(c.rgb, half3(tint.rgb), half(tint.a));
    c.rgb = clamp(c.rgb + half(bright), half3(0.0), half3(1.0));

    // specular rim: bright where the rim faces the light, a fainter bounce on the far side
    float band = 1.0 - smoothstep(0.0, rimW, depth);
    float wide = 1.0 - smoothstep(0.0, rimW * 5.0, depth);
    float facing = dot(g, normalize(light));
    float spec = band * (0.30 + 0.70 * pow(max(facing, 0.0), 1.6)) + band * 0.45 * pow(max(-facing, 0.0), 2.0);
    spec += wide * 0.10 * max(facing, 0.0);
    half3 rimCol = half3(1.0);
    c.rgb += rimCol * half(spec * rim * (dark > 0.5 ? 0.55 : 0.75));

    // dispersion fringe on the rim: warm on the lit side, cool on the shaded side
    if (disp > 0.001) {
        float fr = wide * disp * 0.22;
        c.rgb += half3(1.0, 0.55, 0.15) * half(fr * max(facing, 0.0));
        c.rgb += half3(0.25, 0.55, 1.0) * half(fr * max(-facing, 0.0));
    }
    // press glow
    c.rgb += half3(1.0) * half(glow * 0.08);

    float aa = 1.0 - smoothstep(-0.5, 1.0, sd);
    c.rgb = clamp(c.rgb, half3(0.0), half3(1.0));
    return half4(c.rgb * half(aa), half(aa));
}
"""
}
