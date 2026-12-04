/*
 * Adapted from The MIT License (MIT)
 *
 * Copyright (c) 2020-$today.year DaPorkchop_
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation
 * files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy,
 * modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software
 * is furnished to do so, subject to the following conditions:
 *
 * Any persons and/or organizations using this software must include the above copyright notice and this permission notice,
 * provide sufficient credit to the original authors of the project (IE: DaPorkchop_), as well as provide a link to the original project.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
 * OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS
 * BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 *
 */

#pragma once

#include <"fp2:shaders/common.glsl">
#include <"fp2:shaders/util/texture_uvs_technique.glsl"> //stateAndFaceIndexToTexQuadList(), quadIndexToQuad()

//
//
// INPUTS
//
//

in vec3 vs_out_pos;
in vec2 vs_out_light;

flat in vec3 vs_out_color;
flat in vec3 vs_out_base_pos;
flat in uint vs_out_state;
flat in int vs_out_level;

#define fs_in_pos (vs_out_pos)
#define fs_in_light (vs_out_light)

#define fs_in_color (vs_out_color)
#define fs_in_base_pos (vs_out_base_pos)
#define fs_in_state (uint(vs_out_state))
#define fs_in_level (vs_out_level)

//
//
// OUTPUTS
//
//

out vec4 color;

//
//
// TEXTURES
//
//

uniform sampler2D TEXTURE_ATLAS_SAMPLER_NAME;
uniform sampler2D LIGHTMAP_SAMPLER_NAME;

//
//
// UTILITIES
//
//

vec3 normalVector() {
    vec3 fdx = dFdx(fs_in_pos);
    vec3 fdy = dFdy(fs_in_pos);
    return normalize(cross(fdx, fdy));
}

vec2 texUvFactor(vec3 normal, vec3 pos)  {
    return texUvFactor(normal, pos, fs_in_base_pos);
}

vec4 sampleTerrain(vec3 normal, out vec4 baseQuadCoords, out float baseTint)  {
    vec2 factor = texUvFactor(normal, fs_in_pos);

    uint state = fs_in_state;
    uint faceIndex = normalToFaceIndex(normal);
    TexQuadList list = stateAndFaceIndexToTexQuadList(state, faceIndex);
    if (faceIndex != 1u && faceIndex != 4u && (list.last - list.first > 1u) && abs(normal.y) > 0.01) {
        faceIndex = normal.y > 0.35 ? 1u : 4u;
        list = stateAndFaceIndexToTexQuadList(state, faceIndex);
    }

    PackedBakedQuad quad = quadIndexToQuad(list.first);
    vec4 quadCoords = quad.coords;
    float tint = quad.tint;
    baseQuadCoords = quadCoords;
    baseTint = tint;

    vec2 uv = mix(quadCoords.st, quadCoords.pq, factor);
    vec4 color_out = textureGrad(TEXTURE_ATLAS_SAMPLER_NAME, mix(quadCoords.st, quadCoords.pq, fract(factor)), dFdx(uv), dFdy(uv));

    //apply tint if the quad allows it (branchless implementation)
    color_out.rgb *= max(fs_in_color, vec3(tint));

    //this shouldn't be too bad performance-wise, because in all likelihood it'll have the same number of loops for all neighboring fragments
    // almost all the time
    for (uint i = list.first + 1u; i < list.last; i++) {
        quad = quadIndexToQuad(i);
        quadCoords = quad.coords;
        tint = quad.tint;

        //raw color
        uv = mix(quadCoords.st, quadCoords.pq, factor);
        vec4 frag_color = textureGrad(TEXTURE_ATLAS_SAMPLER_NAME, mix(quadCoords.st, quadCoords.pq, fract(factor)), dFdx(uv), dFdy(uv));

        //possibly apply tint (branchless implementation)
        frag_color.rgb *= max(fs_in_color, vec3(tint));

        //apply texture over previous layers if possible (branchless implementation)
        color_out = color_out * (1. - frag_color.a) + frag_color * frag_color.a;
    }

    return color_out;
}

vec4 sampleTerrain(vec3 normal) {
    vec4 unusedCoords;
    float unusedTint;
    return sampleTerrain(normal, unusedCoords, unusedTint);
}

vec3 sampleSolidHoleFill(vec4 quadCoords, float tint) {
    vec3 sumRgb = vec3(0.0);
    float weight = 0.0;
    for (int iy = 0; iy < 4; iy++) {
        float v = 0.125 + 0.25 * float(iy);
        for (int ix = 0; ix < 4; ix++) {
            float u = 0.125 + 0.25 * float(ix);
            vec4 s = textureLod(TEXTURE_ATLAS_SAMPLER_NAME, mix(quadCoords.st, quadCoords.pq, vec2(u, v)), 0.0);
            if (s.a > 0.1) {
                sumRgb += s.rgb;
                weight += 1.0;
            }
        }
    }
    if (weight > 0.0) {
        vec3 avgRgb = (sumRgb / weight) * max(fs_in_color, vec3(tint));
        return max(avgRgb * 0.65, vec3(0.04));
    }
    return max(fs_in_color * 0.45, vec3(0.04));
}
