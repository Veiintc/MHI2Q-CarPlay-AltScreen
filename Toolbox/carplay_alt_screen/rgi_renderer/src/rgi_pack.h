/* Reconstructed from the V4.1 Fix2 pack specification and REA exports.
 * Pack data is user content; this module never executes it. GPL-3.0. */
#ifndef CR_RGI_PACK_H
#define CR_RGI_PACK_H
#include "protocol.h"
#include <stdint.h>
#include <stdio.h>
#define RGI_ENTRY_MAX 512
#define RGI_TEXT_MAX 191
typedef struct {
    char section[64], key[64], value[256];
} rgi_entry_t;
typedef struct {
    unsigned count;
    rgi_entry_t *entries;
} rgi_ini_t;
typedef struct {
    uint32_t code, offset;
    uint8_t w, h;
    int8_t x, y;
    uint8_t advance;
} rgi_glyph_t;
typedef struct {
    unsigned size, line_height, flags, count;
    int baseline;
    rgi_glyph_t *glyphs;
} rgi_font_style_t;
typedef struct {
    FILE *file;
    long length;
    unsigned count;
    rgi_font_style_t styles[8];
} rgi_font_t;
typedef struct {
    int flags, x, y;
    float scale;
} rgi_place_t;
typedef struct {
    rgi_ini_t ini, metrics;
    rgi_font_t font;
    char dir[512], id[256];
    int format, width, height, hidden, loaded, rejected;
    rgi_place_t places[4];
} rgi_pack_t;
typedef struct {
    uint32_t maneuver_m, dest_m, remaining_s;
    uint16_t eta;
    uint8_t context, valid, strip_icon;
    int8_t strip_direction;
    int16_t strip_angle;
    char text[2][RGI_TEXT_MAX + 1], pending[2][RGI_TEXT_MAX + 1];
    unsigned total[2], received[2];
    int active[2];
} rgi_live_t;
/* Read bounded INI data. Parameters: destination and filename. Returns 1 on
 * success (bad lines skipped with warning), 0 on IO/capacity failure. */
int rgi_ini_read(rgi_ini_t *ini, const char *path);
/* Free parsed entries. Parameter: initialized ini. Returns nothing. */
void rgi_ini_free(rgi_ini_t *ini);
/* Lookup case-insensitive section/key. Parameters include fallback. Returns a
 * borrowed value, valid until ini is freed. */
const char *rgi_get(const rgi_ini_t *ini, const char *section, const char *key,
                    const char *fallback);
/* Parse a finite bounded decimal number. Parameters: ini/section/key/default,
 * minimum and maximum. Returns clamped value, or default on invalid input. */
float rgi_num(const rgi_ini_t *ini, const char *section, const char *key, float def, float low,
              float high);
/* Parse a boolean. Parameters: ini/section/key/default. Returns 0 or 1. */
int rgi_bool(const rgi_ini_t *ini, const char *section, const char *key, int def);
/* Parse a comma separated finite numeric tuple. Parameters: input, output,
 * maximum elements. Returns element count, or -1 for malformed/trailing data. */
int rgi_tuple(const char *text, float *out, int max);
/* Resolve a pack-relative resource, excluding absolute paths and traversal.
 * Parameters: pack, relative path, output buffer and capacity. Returns 1/0. */
int rgi_path(const rgi_pack_t *pack, const char *relative, char *out, unsigned capacity);
/* Load/validate a pack directory. Parameters: zeroed pack and directory.
 * Returns 1 if valid; failure leaves no allocated resources. */
int rgi_pack_load(rgi_pack_t *pack, const char *dir);
/* Load the selected state/rgi.conf pack (ALT111_RGI_STATE override).
 * Parameter: zeroed destination. Returns 1 for a loaded pack, 0 for builtin. */
int rgi_pack_selected(rgi_pack_t *pack);
/* Release font and manifest resources. Parameter: initialized pack. No return. */
void rgi_pack_free(rgi_pack_t *pack);
/* Encode EVT_RGI_LAYOUT payload. Parameters: pack and 46-byte destination.
 * No return; valid also for unloaded packs. */
void rgi_pack_layout(const rgi_pack_t *pack, uint8_t payload[46]);
/* Test allow/deny and glass placement. Parameters: pack and context ID.
 * Returns 1 if drawing is permitted. */
int rgi_pack_context(const rgi_pack_t *pack, unsigned context);
/* Decode fields or ordered text chunks atomically. Parameters: live state,
 * command. Returns 1 on committed change, otherwise 0. */
int rgi_live_receive(rgi_live_t *live, const cr_cmd_t *cmd);
/* Open and validate indexed RGIFONT1. Parameters: zeroed font and filename.
 * Returns 1 if valid, 0 on failure without retaining resources. */
int rgi_font_open(rgi_font_t *font, const char *path);
/* Close/free font. Parameter: initialized font. No return value. */
void rgi_font_close(rgi_font_t *font);
/* Find indexed glyph, falling back to U+FFFD then '?'. Parameters: font, style,
 * codepoint. Returns a borrowed glyph or NULL. */
const rgi_glyph_t *rgi_font_find(const rgi_font_t *font, unsigned style, uint32_t code);
/* Expand packed 4-bit coverage to white RGBA. Parameters: font, glyph, output
 * and capacity in bytes. Returns 1 on success, 0 on short IO/buffer. */
int rgi_font_rgba(rgi_font_t *font, const rgi_glyph_t *glyph, uint8_t *out, unsigned capacity);
/* Decode one UTF-8 scalar. Parameters: NUL-terminated pointer, output scalar.
 * Returns consumed bytes (0 at NUL); invalid bytes yield U+FFFD and consume 1. */
unsigned rgi_utf8(const char *text, uint32_t *code);
#endif
