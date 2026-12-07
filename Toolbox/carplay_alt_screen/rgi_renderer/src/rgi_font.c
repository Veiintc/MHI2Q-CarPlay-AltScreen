/* RGIFONT1 indexed bitmap reader. All offsets checked before allocation/IO.
 * Reconstruction evidence: renderer rgi_font_open/find/read_alpha. GPL-3.0. */
#include "rgi_pack.h"
#include <stdlib.h>
#include <string.h>
/* Decode LE integer. Parameter: 2/4 bytes. Returns the unsigned value. */
static unsigned le16(const uint8_t *p) { return (unsigned)p[0] | ((unsigned)p[1] << 8); }
static uint32_t le32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}
void rgi_font_close(rgi_font_t *f) {
    unsigned i;
    if (f->file)
        fclose(f->file);
    for (i = 0; i < 8; i++)
        free(f->styles[i].glyphs);
    memset(f, 0, sizeof(*f));
}
int rgi_font_open(rgi_font_t *f, const char *path) {
    uint8_t head[12], style[16], g[16];
    unsigned i, j;
    uint32_t offsets[8], data_start;
    memset(f, 0, sizeof(*f));
    f->file = fopen(path, "rb");
    if (!f->file)
        return 0;
    if (fseek(f->file, 0, SEEK_END) || (f->length = ftell(f->file)) < 12 ||
        f->length > 64L * 1024 * 1024 || fseek(f->file, 0, SEEK_SET))
        goto bad;
    if (fread(head, 1, 12, f->file) != 12 || memcmp(head, "RGIFONT1", 8))
        goto bad;
    f->count = le16(head + 8);
    if (!f->count || f->count > 8)
        goto bad;
    data_start = 12 + 16 * f->count;
    for (i = 0; i < f->count; i++) {
        rgi_font_style_t *s = &f->styles[i];
        if (fread(style, 1, 16, f->file) != 16)
            goto bad;
        s->size = le16(style);
        s->baseline = (int16_t)le16(style + 2);
        s->line_height = le16(style + 4);
        s->flags = le16(style + 6);
        s->count = le32(style + 8);
        offsets[i] = le32(style + 12);
        if (!s->size || s->size > 255 || !s->line_height || s->count > 65536 ||
            offsets[i] < 12 + 16 * f->count || offsets[i] > (unsigned long)f->length ||
            (unsigned long)s->count * 16 > (unsigned long)f->length - offsets[i])
            goto bad;
        if (offsets[i] + s->count * 16 > data_start)
            data_start = offsets[i] + s->count * 16;
        if (s->count) {
            s->glyphs = (rgi_glyph_t *)calloc(s->count, sizeof(*s->glyphs));
            if (!s->glyphs)
                goto bad;
        }
    }
    for (i = 0; i < f->count; i++) {
        rgi_font_style_t *s = &f->styles[i];
        if (fseek(f->file, (long)offsets[i], SEEK_SET))
            goto bad;
        for (j = 0; j < s->count; j++) {
            rgi_glyph_t *v = &s->glyphs[j];
            if (fread(g, 1, 16, f->file) != 16)
                goto bad;
            v->code = le32(g);
            v->offset = le32(g + 4);
            v->w = g[8];
            v->h = g[9];
            v->x = (int8_t)g[10];
            v->y = (int8_t)g[11];
            v->advance = g[12];
            if (v->code > 0x10ffff || (v->code >= 0xd800 && v->code <= 0xdfff) ||
                (j && v->code <= s->glyphs[j - 1].code) || v->offset < data_start ||
                v->offset > (unsigned long)f->length ||
                ((unsigned)v->w * v->h + 1) / 2 > (unsigned long)f->length - v->offset)
                goto bad;
        }
    }
    return 1;
bad:
    rgi_font_close(f);
    return 0;
}
/* Binary lookup without fallback. Parameters: style/codepoint. Returns glyph
 * pointer or NULL. The caller owns the style for the pointer lifetime. */
static const rgi_glyph_t *find(const rgi_font_style_t *s, uint32_t cp) {
    unsigned lo = 0, hi = s->count;
    while (lo < hi) {
        unsigned m = lo + (hi - lo) / 2;
        if (s->glyphs[m].code < cp)
            lo = m + 1;
        else
            hi = m;
    }
    return lo < s->count && s->glyphs[lo].code == cp ? &s->glyphs[lo] : NULL;
}
const rgi_glyph_t *rgi_font_find(const rgi_font_t *f, unsigned style, uint32_t cp) {
    const rgi_glyph_t *g;
    if (style >= f->count)
        return NULL;
    g = find(&f->styles[style], cp);
    if (!g)
        g = find(&f->styles[style], 0xfffd);
    if (!g)
        g = find(&f->styles[style], '?');
    return g;
}

/* Expand one indexed 4-bit glyph to straight-alpha white RGBA. Parameters:
 * open font, validated glyph, output and byte capacity. Returns 1 on success,
 * 0 on invalid bounds or truncated IO without reading outside the resource. */
int rgi_font_rgba(rgi_font_t *f, const rgi_glyph_t *g, uint8_t *out, unsigned capacity) {
    uint8_t packed[(255 * 255 + 1) / 2];
    unsigned i, pixels, bytes;
    if (!f || !f->file || !g || !out)
        return 0;
    pixels = (unsigned)g->w * g->h;
    bytes = (pixels + 1) / 2;
    if (capacity < pixels * 4 || g->offset > (unsigned long)f->length ||
        bytes > (unsigned long)f->length - g->offset)
        return 0;
    if (fseek(f->file, (long)g->offset, SEEK_SET) || fread(packed, 1, bytes, f->file) != bytes)
        return 0;
    for (i = 0; i < pixels; i++) {
        out[i * 4] = out[i * 4 + 1] = out[i * 4 + 2] = 255;
        out[i * 4 + 3] = (uint8_t)(((packed[i / 2] >> (i % 2 ? 0 : 4)) & 15) * 17);
    }
    return 1;
}

/* Decode one NUL-terminated UTF-8 scalar. Parameters: source and output code.
 * Returns bytes consumed; invalid/overlong/surrogate input consumes one byte
 * and yields U+FFFD, so caller loops always make progress. */
unsigned rgi_utf8(const char *text, uint32_t *code) {
    const unsigned char *s = (const unsigned char *)text;
    unsigned i, n;
    uint32_t value;
    if (!s || !*s) {
        if (code)
            *code = 0;
        return 0;
    }
    if (*s < 128) {
        if (code)
            *code = *s;
        return 1;
    }
    n = *s >= 0xc2 && *s <= 0xdf   ? 2
        : *s >= 0xe0 && *s <= 0xef ? 3
        : *s >= 0xf0 && *s <= 0xf4 ? 4
                                   : 0;
    value = n ? *s & ((1u << (7 - n)) - 1) : 0;
    for (i = 1; i < n; i++) {
        if (!s[i] || (s[i] & 0xc0) != 0x80) {
            n = 0;
            break;
        }
        value = (value << 6) | (s[i] & 63);
    }
    if (!n ||
        value < (n == 2   ? 128
                 : n == 3 ? 2048
                          : 65536) ||
        value > 0x10ffff || (value >= 0xd800 && value <= 0xdfff)) {
        if (code)
            *code = 0xfffd;
        return 1;
    }
    if (code)
        *code = value;
    return n;
}
