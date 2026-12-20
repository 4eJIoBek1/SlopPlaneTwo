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

#include <"fp2:shaders/frag/common.frag">
#include <"fp2:shaders/frag/fog.frag">
#include <"fp2:shaders/util/debug_color_mode.glsl"> // FP2_DEBUG_COLOR_MODE_*
#include <"fp2:shaders/util/draw_state_uniforms.glsl"> // u_alphaRefCutout

#if FP2_VANILLA_COARSE_CLIP
#include <"fp2:shaders/util/camera_state_uniforms.glsl">
#include <"fp2:shaders/util/vanilla_renderability.glsl">
#endif

vec4 computeBlockColor(vec3 normal) {
    //initial block texture sample
    vec4 baseQuadCoords;
    float baseTint;
    vec4 frag_color = sampleTerrain(normal, baseQuadCoords, baseTint);

#ifdef FP2_CUTOUT
    //this is the cutout pass, emulate legacy opengl alpha testing
    if (frag_color.a <= u_alphaRefCutout) {
        discard;
    }
#else
    //for solid pass (including leaves in LOD), fill cutout holes (<= u_alphaRefCutout) with darkened foliage color
    //instead of sky void; using u_alphaRefCutout (0.1) matches vanilla CUTOUT_MIPPED on OptiFine mipmaps
    //and leaves translucent water (alpha ~0.8) untouched
    if (frag_color.a <= u_alphaRefCutout) {
        frag_color.rgb = sampleSolidHoleFill(baseQuadCoords, baseTint);
        frag_color.a = 1.0;
    }
#endif

    //block/sky light
    frag_color *= texture(LIGHTMAP_SAMPLER_NAME, fs_in_light);

    //shading
    frag_color.rgb *= diffuseLight(normal);

#ifndef FP2_CUTOUT
    //At L6+ (voxel size >= 64 > seaLevel), water and seabed cross zero on the same y=[0,1] edge so no opaque seabed
    //quad exists underneath translucent water. At L5, the outer rim of translucent water overhangs its deeper seabed
    //over L6 (which has no seabed) while L5's stencil blocks L6 water underneath, letting the sky bleed through as a
    //strip along the L5<->L6 border. Since L5 seabeds already have skyLight=0, compositing L5+ water over a dark
    //underwater seabed color and making it opaque hides both gaps seamlessly.
    if (fs_in_level >= 5 && frag_color.a < 0.99) {
        vec3 seabedColor = texture(LIGHTMAP_SAMPLER_NAME, vec2(0.03125, 0.03125)).rgb * 0.35;
        frag_color.rgb = frag_color.rgb * frag_color.a + seabedColor * (1.0 - frag_color.a);
        frag_color.a = 1.0;
    }
#endif

    return frag_color;
}

vec4 computeBaseFragColor(vec3 normal) {
#if FP2_DEBUG_COLOR_MODE == FP2_DEBUG_COLOR_MODE_DISABLED
    return computeBlockColor(normal);
#elif FP2_DEBUG_COLOR_MODE == FP2_DEBUG_COLOR_MODE_LEVEL || FP2_DEBUG_COLOR_MODE == FP2_DEBUG_COLOR_MODE_POSITION
    //these both use the color indicated by the vertex shader, we just need to apply diffuse shading to that
    return vec4(fs_in_color * diffuseLight(normal), 1.);
#elif FP2_DEBUG_COLOR_MODE == FP2_DEBUG_COLOR_MODE_NORMAL
    return vec4(normal * normal, 1.);
#else
#   error "FP2_DEBUG_COLOR_MODE is set to an unsupported value!"
#endif
}

void main() {
    vec3 normal = normalVector();

    vec4 frag_color = computeBaseFragColor(normal);

#if FP2_VANILLA_COARSE_CLIP
    //discard after normalVector()/sampleTerrain() so all 4 lanes of each 2x2 quad remain active
    //during dFdx/dFdy (discarding earlier corrupts textureGrad mipmap selection into a 1px bright border)
    if (fs_in_level > 0) {
        ivec3 fragChunkPos = (u_positionFloor + ivec3(floor(fs_in_pos + u_positionFrac))) >> T_SHIFT;
        if (isVanillaRenderableLevel0(fragChunkPos)) {
            discard;
        }
    }
#endif

    //fog
    frag_color = addFog(frag_color);

    color = frag_color;
}
