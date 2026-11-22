#version 460

layout (constant_id = 0) const float distanceRange = 1;
layout (constant_id = 1) const float size = 1;
layout (constant_id = 2) const bool BuiltInAA = false;
layout (constant_id = 3) const float fontSizeScale = 1;
// MsdfFontRender.MIN_TEXT_HEIGHT, in screen pixels of line height
layout (constant_id = 4) const float minTextHeight = 6;


layout (set = 0, binding = 1) uniform sampler2D msdf;

layout (location = 0) out vec4 out_color;
layout (location = 0) in vec2 uv;
layout (location = 1) in float outline;
layout (location = 2) in float scale;
layout (location = 3) in vec4 col;

float median(float r, float g, float b) {
    return max(min(r, g), min(max(r, g), b));
}
float screenPxRange(float drawSize) {
    // Below 1 the distance ramp spans more than the glyph, so the background goes half opaque and the fill washes out.
    return max((drawSize / size) * distanceRange, 1.0);
}
// Catmull-Rom from 9 bilinear taps. Bilinear interpolation of the distances turns curved edges into straight segments
// between texels, which shows as sharp lines once a texel covers several screen pixels.
vec3 sampleBicubic(vec2 uv) {
    vec2 texSize = vec2(textureSize(msdf, 0));
    vec2 samplePos = uv * texSize;
    vec2 texPos1 = floor(samplePos - 0.5) + 0.5;
    vec2 f = samplePos - texPos1;

    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);

    // The middle two weights share one bilinear tap placed between their texels.
    vec2 w12 = w1 + w2;
    vec2 p0 = (texPos1 - 1.0) / texSize;
    vec2 p3 = (texPos1 + 2.0) / texSize;
    vec2 p12 = (texPos1 + w2 / w12) / texSize;

    vec3 r = vec3(0.0);
    r += textureLod(msdf, vec2(p0.x,  p0.y),  0.0).rgb * w0.x  * w0.y;
    r += textureLod(msdf, vec2(p12.x, p0.y),  0.0).rgb * w12.x * w0.y;
    r += textureLod(msdf, vec2(p3.x,  p0.y),  0.0).rgb * w3.x  * w0.y;
    r += textureLod(msdf, vec2(p0.x,  p12.y), 0.0).rgb * w0.x  * w12.y;
    r += textureLod(msdf, vec2(p12.x, p12.y), 0.0).rgb * w12.x * w12.y;
    r += textureLod(msdf, vec2(p3.x,  p12.y), 0.0).rgb * w3.x  * w12.y;
    r += textureLod(msdf, vec2(p0.x,  p3.y),  0.0).rgb * w0.x  * w3.y;
    r += textureLod(msdf, vec2(p12.x, p3.y),  0.0).rgb * w12.x * w3.y;
    r += textureLod(msdf, vec2(p3.x,  p3.y),  0.0).rgb * w3.x  * w3.y;
    return r;
}

float sampleMsdf(vec2 uv, float outline, float drawSize) {
    // Bicubic only when magnified, below that bilinear already looks the same and takes one tap instead of nine.
    vec2 texelsPerPixel = fwidth(uv * vec2(textureSize(msdf, 0)));
    bool magnified = max(texelsPerPixel.x, texelsPerPixel.y) < 0.5;
    vec3 msd = magnified ? sampleBicubic(uv) : texture(msdf, uv).rgb;
    float sd = median(msd.r, msd.g, msd.b);
    if (outline > 0) {
        float mid = 0.5;
        if (sd > mid) {
            float off = sd - mid;
            sd = mid - off;
        }
        sd += outline / screenPxRange(drawSize) / 2;
    }
    float screenPxDistance = screenPxRange(drawSize) * (sd - 0.5);
    float dist = screenPxDistance + 0.5;
    float opacity = clamp(dist, 0.0, 1.0);
    return opacity;
}

void main() {
    // scale is the on-screen line height, drawSize the on-screen em size.
    float drawSize = scale * fontSizeScale;
    if (scale <= minTextHeight || (outline > 0 && drawSize <= 20.0)) discard;
    float fade = clamp(scale - minTextHeight, 0.0, 1.0);
    float screenOutline = outline * pow(clamp((drawSize - 20.0) / 30.0, 0.0, 1.0), 0.7);
    float opacity = sampleMsdf(uv, screenOutline, drawSize);
    if (BuiltInAA) {
        if (opacity < 1.0 / 256)discard;
        out_color = vec4(col.rgb, col.a * opacity * fade);
    } else {
        if (opacity < 0.5)discard;
        out_color = vec4(col.rgb, col.a * fade);
    }
}
