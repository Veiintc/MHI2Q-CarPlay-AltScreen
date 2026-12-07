#include "rgi_pack.h"
#include <ctype.h>
#include <errno.h>
#include <float.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/stat.h>

/* Trim ASCII whitespace in place. Parameter: writable string. Returns first
 * nonspace byte; trailing whitespace is replaced with NUL. */
static char *trim(char *s) {
    char *e;
    while (*s && isspace((unsigned char)*s))
        ++s;
    e = s + strlen(s);
    while (e > s && isspace((unsigned char)e[-1]))
        --e;
    *e = 0;
    return s;
}
void rgi_ini_free(rgi_ini_t *ini) {
    free(ini->entries);
    memset(ini, 0, sizeof(*ini));
}
int rgi_ini_read(rgi_ini_t *ini, const char *path) {
    FILE *f;
    char line[1024], section[64] = "";
    long size;
    int ok = 1, warnings = 0;
    memset(ini, 0, sizeof(*ini));
    f = fopen(path, "rb");
    if (!f)
        return 0;
    if (fseek(f, 0, SEEK_END) || (size = ftell(f)) < 0 || size > 262144 || fseek(f, 0, SEEK_SET)) {
        fclose(f);
        return 0;
    }
    ini->entries = (rgi_entry_t *)calloc(RGI_ENTRY_MAX, sizeof(rgi_entry_t));
    if (!ini->entries) {
        fclose(f);
        return 0;
    }
    while (fgets(line, sizeof(line), f)) {
        char *s, *eq, *end;
        unsigned i;
        if (!strchr(line, '\n') && !feof(f)) {
            int ch;
            while ((ch = fgetc(f)) != '\n' && ch != EOF) {
            }
            ++warnings;
            continue;
        }
        s = trim(line);
        if (!*s || *s == '#' || *s == ';')
            continue;
        if (*s == '[') {
            end = strchr(s + 1, ']');
            if (!end) {
                section[0] = 0;
                ++warnings;
                continue;
            }
            *end = 0;
            s = trim(s + 1);
            if (strlen(s) >= sizeof(section)) {
                section[0] = 0;
                ++warnings;
                continue;
            }
            strcpy(section, s);
            continue;
        }
        eq = strchr(s, '=');
        if (!eq) {
            ++warnings;
            continue;
        }
        *eq++ = 0;
        s = trim(s);
        eq = trim(eq);
        if (!*s || strlen(s) >= 64 || strlen(eq) >= 256) {
            ++warnings;
            continue;
        }
        for (i = 0; i < ini->count; i++)
            if (!strcasecmp(section, ini->entries[i].section) &&
                !strcasecmp(s, ini->entries[i].key))
                break;
        if (i == RGI_ENTRY_MAX) {
            ok = 0;
            break;
        }
        if (i == ini->count)
            ++ini->count;
        strcpy(ini->entries[i].section, section);
        strcpy(ini->entries[i].key, s);
        strcpy(ini->entries[i].value, eq);
    }
    if (ferror(f))
        ok = 0;
    fclose(f);
    if (warnings)
        fprintf(stderr, "PHASE=RGI_INI_PARSE warning=skipped_lines count=%d path=%s\n", warnings,
                path);
    if (!ok)
        rgi_ini_free(ini);
    return ok;
}
const char *rgi_get(const rgi_ini_t *ini, const char *sec, const char *key, const char *fallback) {
    unsigned i;
    for (i = 0; i < ini->count; i++)
        if (!strcasecmp(sec, ini->entries[i].section) && !strcasecmp(key, ini->entries[i].key))
            return ini->entries[i].value;
    return fallback;
}
float rgi_num(const rgi_ini_t *ini, const char *s, const char *k, float def, float lo, float hi) {
    const char *v = rgi_get(ini, s, k, "");
    char *end;
    double n;
    if (!*v)
        return def;
    errno = 0;
    n = strtod(v, &end);
    if (errno || *end || !isfinite(n))
        return def;
    return (float)fmin(hi, fmax(lo, n));
}
int rgi_bool(const rgi_ini_t *ini, const char *s, const char *k, int def) {
    const char *v = rgi_get(ini, s, k, "");
    if (!strcasecmp(v, "true") || !strcasecmp(v, "yes") || !strcasecmp(v, "on") || !strcmp(v, "1"))
        return 1;
    if (!strcasecmp(v, "false") || !strcasecmp(v, "no") || !strcasecmp(v, "off") || !strcmp(v, "0"))
        return 0;
    return def;
}
int rgi_tuple(const char *s, float *out, int max) {
    int n = 0;
    char *end;
    double v;
    if (!s || !*s)
        return 0;
    for (;;) {
        if (n == max)
            return -1;
        errno = 0;
        v = strtod(s, &end);
        if (s == end || errno || !isfinite(v) || v > FLT_MAX || v < -FLT_MAX)
            return -1;
        out[n++] = (float)v;
        while (isspace((unsigned char)*end))
            ++end;
        if (!*end)
            return n;
        if (*end != ',')
            return -1;
        s = end + 1;
    }
}
int rgi_path(const rgi_pack_t *p, const char *rel, char *out, unsigned cap) {
    const char *s, *e;
    int n;
    if (!rel || !*rel || *rel == '/' || strchr(rel, '\\') || strchr(rel, ':'))
        return 0;
    for (s = rel; *s; s = *e ? e + 1 : e) {
        e = strchr(s, '/');
        if (!e)
            e = s + strlen(s);
        if (e == s || (e - s == 2 && !strncmp(s, "..", 2)))
            return 0;
    }
    n = snprintf(out, cap, "%s/%s", p->dir, rel);
    return n > 0 && (unsigned)n < cap;
}
/* Verify an asset's exact byte size. Parameters: pack/relative/expected.
 * Returns 1 for a regular file of that size, otherwise 0. */
static int asset_size(const rgi_pack_t *p, const char *rel, unsigned long bytes) {
    char path[1024];
    struct stat st;
    return rgi_path(p, rel, path, sizeof(path)) && !stat(path, &st) && S_ISREG(st.st_mode) &&
           st.st_size >= 0 && (unsigned long)st.st_size == bytes;
}
/* Reject a pack and release resources. Parameters: pack, diagnostic reason.
 * Returns 0 for direct use in validation branches. */
static int reject(rgi_pack_t *p, const char *why) {
    int hidden = p->hidden;
    fprintf(stderr, "PHASE=RGI_PACK_LOAD result=REJECT id=%s reason=%s\n", p->id, why);
    rgi_pack_free(p);
    p->hidden = hidden;
    return 0;
}
void rgi_pack_free(rgi_pack_t *p) {
    rgi_ini_free(&p->ini);
    rgi_ini_free(&p->metrics);
    rgi_font_close(&p->font);
    memset(p, 0, sizeof(*p));
}
int rgi_pack_load(rgi_pack_t *p, const char *dir) {
    char path[1024];
    float v[4];
    unsigned i;
    const char *s;
    const char *names[] = {"classic_big", "classic_small", "sport_big", "sport_small"};
    memset(p, 0, sizeof(*p));
    if (strlen(dir) >= sizeof(p->dir))
        return 0;
    strcpy(p->dir, dir);
    snprintf(path, sizeof(path), "%s/manifest.ini", dir);
    if (!rgi_ini_read(&p->ini, path))
        return reject(p, "manifest");
    snprintf(p->id, sizeof(p->id), "%s", rgi_get(&p->ini, "pack", "id", ""));
    if (!*p->id)
        return reject(p, "id");
    if (!rgi_bool(&p->ini, "pack", "enabled", 1))
        return reject(p, "disabled");
    p->format = (int)rgi_num(&p->ini, "pack", "format", 0, 0, 100);
    p->hidden = !strcasecmp(rgi_get(&p->ini, "pack", "fallback", "builtin"), "hidden");
    p->width = 328;
    p->height = 181;
    if (p->format == 2) {
        if (rgi_tuple(rgi_get(&p->ini, "layout", "size", ""), v, 2) != 2 || v[0] < 64 ||
            v[0] > 720 || v[1] < 48 || v[1] > 480)
            return reject(p, "layout_size");
        p->width = (int)v[0];
        p->height = (int)v[1];
        if (2 * rgi_num(&p->ini, "layout", "inset", 8, 0, 100) +
                rgi_num(&p->ini, "layout", "card_width", 264, 16, 720) >
            p->width)
            return reject(p, "layout_card_width");
        for (i = 0; i < 4; i++) {
            s = rgi_get(&p->ini, "layout", names[i], "");
            p->places[i].scale = 1;
            if (!strcasecmp(s, "hidden")) {
                p->places[i].flags = 3;
                continue;
            }
            int n = rgi_tuple(s, v, 3);
            if (n == 2 || n == 3) {
                p->places[i].flags = 1;
                p->places[i].x = (int)fminf(32767, fmaxf(-32768, v[0]));
                p->places[i].y = (int)fminf(32767, fmaxf(-32768, v[1]));
                if (n == 3)
                    p->places[i].scale = fminf(2, fmaxf(.2f, v[2]));
            }
        }
        if (!rgi_path(p, rgi_get(&p->ini, "font", "file", ""), path, sizeof(path)) ||
            !rgi_font_open(&p->font, path))
            return reject(p, "font_rejected");
        const char *styles[] = {"distance", "action", "next", "eta"};
        for (i = 0; i < 4; i++)
            if (rgi_num(&p->ini, styles[i], "style", i == 0 ? 0 : 1, 0, 255) >= p->font.count)
                return reject(p, "font_style_missing");
        if (rgi_num(&p->ini, "distance", "unit_style", 0, 0, 255) >= p->font.count)
            return reject(p, "font_style_missing");
    } else if (p->format == 1) {
        int need_glyph = 0;
        unsigned anims = 0;
        if (rgi_num(&p->ini, "canvas", "width", 328, 0, 9999) != 328 ||
            rgi_num(&p->ini, "canvas", "height", 180, 0, 9999) != 180)
            return reject(p, "canvas");
        for (i = 0; i < p->ini.count; i++) {
            const rgi_entry_t *e = &p->ini.entries[i];
            if (!strcasecmp(e->section, "icons")) {
                char sec[64];
                unsigned w, h, n;
                snprintf(sec, sizeof(sec), "anim:%.58s", e->value);
                w = (unsigned)rgi_num(&p->ini, sec, "frame_w", 0, 0, 2048);
                h = (unsigned)rgi_num(&p->ini, sec, "frame_h", 0, 0, 2048);
                n = (unsigned)rgi_num(&p->ini, sec, "frame_count", 0, 0, 600);
                uint64_t bytes = (uint64_t)w * h * 4 * n;
                if (!w || !h || !n || bytes > 32UL * 1024 * 1024 ||
                    !asset_size(p, rgi_get(&p->ini, sec, "frames", ""), (unsigned long)bytes))
                    return reject(p, "animation");
                ++anims;
            }
            if (!strncasecmp(e->section, "field:", 6) && !strcasecmp(e->key, "draw") &&
                !strcasecmp(e->value, "pack") && rgi_bool(&p->ini, e->section, "show", 1))
                need_glyph = 1;
        }
        if (!anims)
            return reject(p, "icons");
        if (need_glyph) {
            if (!rgi_path(p, rgi_get(&p->ini, "style", "glyph_metrics", ""), path, sizeof(path)) ||
                !rgi_ini_read(&p->metrics, path))
                return reject(p, "glyph_metrics");
            unsigned w = (unsigned)rgi_num(&p->metrics, "atlas", "width", 0, 0, 2048),
                     h = (unsigned)rgi_num(&p->metrics, "atlas", "height", 0, 0, 2048);
            if (!w || !h ||
                !asset_size(p, rgi_get(&p->ini, "style", "glyph_atlas", ""),
                            (unsigned long)w * h * 4))
                return reject(p, "glyph_atlas");
        }
    } else
        return reject(p, "format");
    p->loaded = 1;
    fprintf(stderr, "PHASE=RGI_PACK_LOAD result=OK id=%s format=%d window=%dx%d\n", p->id,
            p->format, p->width, p->height);
    return 1;
}
void rgi_pack_layout(const rgi_pack_t *p, uint8_t out[46]) {
    int i, w = p->loaded ? p->width : 328, h = p->loaded ? p->height : 181;
    memset(out, 0, 46);
    out[0] = p->loaded && p->format == 2 ? 2 : 0;
    out[1] = (uint8_t)(w >> 8);
    out[2] = (uint8_t)w;
    out[3] = (uint8_t)(h >> 8);
    out[4] = (uint8_t)h;
    for (i = 0; i < 4; i++) {
        int k = 5 + i * 5;
        out[k] = (uint8_t)p->places[i].flags;
        out[k + 1] = (uint8_t)(p->places[i].x >> 8);
        out[k + 2] = (uint8_t)p->places[i].x;
        out[k + 3] = (uint8_t)(p->places[i].y >> 8);
        out[k + 4] = (uint8_t)p->places[i].y;
    }
    /* 0 legacy, 1 no pack, 2 loaded, 3 rejected with builtin fallback. */
    out[25] = p->loaded ? 2 : p->rejected ? 3 : 1;
}
/* Match a context list. Parameters: CSV and active context bits. Returns 1 on
 * any exact token match. Unknown tokens are ignored. */
static int context_list(const char *s, unsigned bits) {
    const char *names[] = {"bigmap",    "smallmap",    "classic_big", "classic_small",
                           "sport_big", "sport_small", "phonecall",   "startup"};
    char copy[256], *v, *next;
    unsigned i;
    snprintf(copy, sizeof(copy), "%s", s);
    v = copy;
    while (v) {
        next = strchr(v, ',');
        if (next)
            *next++ = 0;
        v = trim(v);
        for (i = 0; i < 8; i++)
            if ((bits & (1u << i)) && !strcasecmp(v, names[i]))
                return 1;
        v = next;
    }
    return 0;
}
int rgi_pack_context(const rgi_pack_t *p, unsigned c) {
    /* IDs match RgiCardFields: generic big/small=1/2, four layouts=3..6. */
    unsigned bits = 0;
    const char *allow = rgi_get(&p->ini, "contexts", "allow", "");
    if (c == 1 || c == 2)
        bits = 1u << (c - 1);
    else if (c >= 3 && c <= 6)
        bits = (1u << (c - 1)) | (1u << ((c == 3 || c == 5) ? 0 : 1));
    else if (c == 7)
        bits = 1u << 6;
    else if (c == 8)
        bits = 1u << 7;
    if (context_list(rgi_get(&p->ini, "contexts", "deny", ""), bits))
        return 0;
    if (*allow && !context_list(allow, bits))
        return 0;
    return p->format != 2 || (c >= 3 && c <= 6 && p->places[c - 3].flags == 1);
}
int rgi_pack_selected(rgi_pack_t *p) {
    rgi_ini_t state = {0};
    char path[1024], line[1024], last[1024] = "";
    FILE *f;
    int complete = 0, result = 0;
    const char *override = getenv("ALT111_RGI_STATE"), *dir = getenv("ALT111_STATE_DIR");
    if (override)
        snprintf(path, sizeof(path), "%s", override);
    else
        snprintf(path, sizeof(path), "%s/rgi.conf",
                 dir ? dir : "/mnt/app/root/carplay-altscreen/state");
    f = fopen(path, "r");
    if (!f)
        return 0;
    while (fgets(line, sizeof(line), f)) {
        char *s = trim(line);
        if (*s)
            snprintf(last, sizeof(last), "%s", s);
    }
    complete = !ferror(f) && !strcmp(last, "eof=1");
    fclose(f);
    if (!complete || !rgi_ini_read(&state, path))
        return 0;
    const char *mode = rgi_get(&state, "", "mode", "");
    if (!strcmp(mode, "pack_glass") || !strcmp(mode, "pack_kdk")) {
        result = rgi_pack_load(p, rgi_get(&state, "", "pack", ""));
        if (!result)
            p->rejected = 1;
    }
    rgi_ini_free(&state);
    return result;
}
/* Read network integers. Parameters: byte pointer. Returns unsigned value. */
static uint32_t be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}
static unsigned be16(const uint8_t *p) { return ((unsigned)p[0] << 8) | p[1]; }
int rgi_live_receive(rgi_live_t *s, const cr_cmd_t *cmd) {
    const uint8_t *p = cmd->payload;
    if (cmd->cmd == CMD_RGI_FIELDS) {
        s->maneuver_m = be32(p);
        s->dest_m = be32(p + 4);
        s->eta = (uint16_t)be16(p + 8);
        s->remaining_s = be32(p + 10);
        s->context = p[14];
        s->valid = p[15];
        s->strip_icon = p[16];
        s->strip_direction = (int8_t)p[17];
        s->strip_angle = (int16_t)be16(p + 18);
        return 1;
    }
    if (cmd->cmd == CMD_RGI_TEXT) {
        unsigned id = p[0], total = be16(p + 1), offset = be16(p + 3), n = p[5], i;
        if (id < 3 || id > 4)
            return 0;
        i = id - 3;
        if (total > RGI_TEXT_MAX || n > 40 || offset > total || n > total - offset) {
            s->active[i] = 0;
            return 0;
        }
        if (!offset) {
            s->total[i] = total;
            s->received[i] = 0;
            s->active[i] = 1;
        }
        if (!s->active[i] || s->total[i] != total || s->received[i] != offset) {
            s->active[i] = 0;
            return 0;
        }
        memcpy(s->pending[i] + offset, p + 6, n);
        s->received[i] += n;
        if (s->received[i] == total) {
            s->pending[i][total] = 0;
            memcpy(s->text[i], s->pending[i], total + 1);
            s->active[i] = 0;
            return 1;
        }
    }
    return 0;
}
