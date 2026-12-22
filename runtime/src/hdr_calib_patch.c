/*
 * HDR calibration shader fix (clean-room SPIR-V patch, applied at vkCreateShaderModule).
 *
 * BG3's HDR peak-brightness calibration fragment shader draws the logo at the slider value
 * (nits, PQ-encoded) on a full-screen background at a fixed very high level, and picks between
 * them with step(<0.66>, logoTexture.a) fed into mix(background, logo, mask).
 *
 * OLED panels usually reach far less brightness on a full-screen bright field than on a small
 * highlight (automatic brightness limiting), so a full-screen test may measure the full-field
 * limit instead of the highlight peak the game's tone mapper needs. That this is what makes the
 * logo vanish early on the Odin 3 is a hypothesis, not confirmed by measurement.
 *
 * The patch keeps the bright background only in a box around the logo (|uv - 0.5| <= K in logo
 * texture space, K = BG3_HDR_CALIB_BOX, default 0.6 = 1.2 logo sizes; the logo is 40% of the
 * screen height, so roughly 13% of a 16:9 screen for a square logo) and outputs PQ black elsewhere, so the test becomes a small-window highlight test like the content it calibrates.
 *
 * Identification is structural, not by hash: a small fragment shader that contains the PQ
 * (ST 2084) constants, the 0.66 mask threshold, exactly one GLSL mix() and one explicit-LOD
 * image sample. Anything else is left untouched.
 */
#include "bg3_cpu.h"

#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define OP_EXT_INST_IMPORT 11
#define OP_EXT_INST 12
#define OP_ENTRY_POINT 15
#define OP_TYPE_FLOAT 22
#define OP_TYPE_VECTOR 23
#define OP_CONSTANT 43
#define OP_CONSTANT_COMPOSITE 44
#define OP_FUNCTION 54
#define OP_COMPOSITE_CONSTRUCT 80
#define OP_COMPOSITE_EXTRACT 81
#define OP_IMAGE_SAMPLE_EXPLICIT_LOD 88
#define OP_FSUB 131

#define GLSL_FABS 4
#define GLSL_FMAX 40
#define GLSL_FMIX 46
#define GLSL_STEP 48

#define F_066 0x3F28F5C3u  /* 0.66f  */
#define F_PQ_M2 0x429DB000u /* 78.84375f */
#define F_PQ_M1 0x3E232000u /* 0.1593017578125f */

static uint32_t f2u(float f) {
    uint32_t u;
    memcpy(&u, &f, 4);
    return u;
}

uint32_t *bg3_hdr_calib_patch(const uint32_t *w, size_t nwords, size_t *out_nwords, float box) {
    if (!w || nwords < 5 || nwords > 4096 || w[0] != 0x07230203u || !out_nwords) return NULL;
    if (!(box > 0.f)) box = 0.6f;

    uint32_t glsl = 0, t_float = 0, t_vec2 = 0;
    int is_frag = 0, has_066 = 0, has_m1 = 0, has_m2 = 0;
    uint32_t n_mix = 0, n_sample = 0, n_step = 0;
    size_t mix_pos = 0, func_pos = 0;
    uint32_t coord = 0;

    for (size_t pos = 5; pos < nwords;) {
        uint32_t wc = w[pos] >> 16, op = w[pos] & 0xffffu;
        if (wc == 0 || pos + wc > nwords) return NULL;
        switch (op) {
        case OP_EXT_INST_IMPORT:
            if (wc >= 3 && memcmp(&w[pos + 2], "GLSL.std.450", 12) == 0) glsl = w[pos + 1];
            break;
        case OP_ENTRY_POINT:
            if (wc >= 3 && w[pos + 1] == 4) is_frag = 1; /* ExecutionModel Fragment */
            break;
        case OP_TYPE_FLOAT:
            if (wc == 3 && w[pos + 2] == 32) t_float = w[pos + 1];
            break;
        case OP_TYPE_VECTOR:
            if (wc == 4 && t_float && w[pos + 2] == t_float && w[pos + 3] == 2) t_vec2 = w[pos + 1];
            break;
        case OP_CONSTANT:
            if (wc == 4 && w[pos + 1] == t_float) {
                if (w[pos + 3] == F_066) has_066 = 1;
                if (w[pos + 3] == F_PQ_M2) has_m2 = 1;
                if (w[pos + 3] == F_PQ_M1) has_m1 = 1;
            }
            break;
        case OP_FUNCTION:
            if (!func_pos) func_pos = pos;
            break;
        case OP_IMAGE_SAMPLE_EXPLICIT_LOD:
            if (wc >= 5) { n_sample++; coord = w[pos + 4]; }
            break;
        case OP_EXT_INST:
            if (wc >= 5 && glsl && w[pos + 3] == glsl) {
                if (w[pos + 4] == GLSL_FMIX && wc == 8) { n_mix++; mix_pos = pos; }
                if (w[pos + 4] == GLSL_STEP) n_step++;
            }
            break;
        default:
            break;
        }
        pos += wc;
    }
    if (!is_frag || !glsl || !t_float || !t_vec2 || !has_066 || !has_m1 || !has_m2 ||
        n_mix != 1 || n_sample != 1 || n_step != 1 || !func_pos || mix_pos <= func_pos || !coord)
        return NULL;

    uint32_t t_vec3 = w[mix_pos + 1];
    uint32_t bg = w[mix_pos + 5];
    uint32_t id = w[3];
    uint32_t c_half = id++, c_box = id++, c_zero = id++, c_half2 = id++, c_zero3 = id++;
    uint32_t t1 = id++, t2 = id++, t3 = id++, t4 = id++, t5 = id++, t6 = id++, t7 = id++, t8 = id++;

    const size_t extra = 4 * 3 + 5 + 6 /* constants */ + 5 + 6 + 5 + 5 + 7 + 7 + 6 + 8 /* body */;
    uint32_t *o = (uint32_t *)malloc((nwords + extra) * sizeof(uint32_t));
    if (!o) return NULL;
    size_t n = 0;
    memcpy(o, w, func_pos * sizeof(uint32_t));
    n = func_pos;
    o[3] = id; /* new bound */
#define EMIT(...)                                                    \
    do {                                                             \
        const uint32_t ins_[] = {__VA_ARGS__};                       \
        memcpy(o + n, ins_, sizeof(ins_));                           \
        n += sizeof(ins_) / sizeof(ins_[0]);                         \
    } while (0)
    EMIT((4u << 16) | OP_CONSTANT, t_float, c_half, f2u(0.5f));
    EMIT((4u << 16) | OP_CONSTANT, t_float, c_box, f2u(box));
    EMIT((4u << 16) | OP_CONSTANT, t_float, c_zero, f2u(0.0f));
    EMIT((5u << 16) | OP_CONSTANT_COMPOSITE, t_vec2, c_half2, c_half, c_half);
    EMIT((6u << 16) | OP_CONSTANT_COMPOSITE, t_vec3, c_zero3, c_zero, c_zero, c_zero);

    memcpy(o + n, w + func_pos, (mix_pos - func_pos) * sizeof(uint32_t));
    n += mix_pos - func_pos;
    /* inside = step(max(|uv-0.5|.x, |uv-0.5|.y), K); bg' = mix(PQ black, bg, inside) */
    EMIT((5u << 16) | OP_FSUB, t_vec2, t1, coord, c_half2);
    EMIT((6u << 16) | OP_EXT_INST, t_vec2, t2, glsl, GLSL_FABS, t1);
    EMIT((5u << 16) | OP_COMPOSITE_EXTRACT, t_float, t3, t2, 0);
    EMIT((5u << 16) | OP_COMPOSITE_EXTRACT, t_float, t4, t2, 1);
    EMIT((7u << 16) | OP_EXT_INST, t_float, t5, glsl, GLSL_FMAX, t3, t4);
    EMIT((7u << 16) | OP_EXT_INST, t_float, t6, glsl, GLSL_STEP, t5, c_box);
    EMIT((6u << 16) | OP_COMPOSITE_CONSTRUCT, t_vec3, t7, t6, t6, t6);
    EMIT((8u << 16) | OP_EXT_INST, t_vec3, t8, glsl, GLSL_FMIX, c_zero3, bg, t7);
#undef EMIT
    memcpy(o + n, w + mix_pos, (nwords - mix_pos) * sizeof(uint32_t));
    o[n + 5] = t8; /* original mix(): background operand -> boxed background */
    n += nwords - mix_pos;
    *out_nwords = n;
    return o;
}
