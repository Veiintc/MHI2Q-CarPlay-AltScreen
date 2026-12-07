/* Rebuildable V4.1 card implementation. Wire format and resource format follow
 * retained REA evidence; animation geometry is reconstructed source. GPL-3.0. */
#include "rgi_card.h"
#include "render.h"
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

typedef struct {
    float r, g, b, a;
} color_t;
typedef struct {
    unsigned style;
    uint32_t code;
    int x, y, w, h;
} cached_glyph_t;
typedef struct {
    char old[256], text[256];
    double changed;
} text_line_t;
static struct {
    rgi_pack_t *pack;
    rgi_live_t live;
    unsigned white, font_tex, atlas_tex, anim_tex;
    int shelf_x, shelf_y, shelf_h, cache_count, atlas_w, atlas_h;
    cached_glyph_t cache[768];
    unsigned char rgba[255 * 255 * 4], packed[(255 * 255 + 1) / 2];
    char anim[64];
    FILE *anim_file;
    int anim_w, anim_h, anim_count, anim_frame;
    double anim_start, last_frame, until, route_start, clear_start, context_start, day_start,
        day_candidate;
    int visible, was_visible, outro, context, day_car, day_target, day_seen, day_pending;
    float look, look_from, alpha, scale, tx, ty, progress, progress_from, progress_target,
        segment_m;
    double progress_start, geometry_start, lane_start;
    float lane_from, lane_height;
    float text_y[4], text_from[4], text_target[4];
    double text_layout_start;
    int text_layout_valid, clip_text;
    float clip_top, clip_bottom;
    int lane_present;
    maneuver_state_t current, previous;
    cr_lane_guidance_t lanes, old_lanes;
    text_line_t lines[6];
} card;

/* Query manifest number. Parameters: section/key/default/min/max. Returns a
 * finite clamped scalar from the active pack. */
static float num(const char *s, const char *k, float d, float lo, float hi) {
    return rgi_num(&card.pack->ini, s, k, d, lo, hi);
}
/* Query manifest flag. Parameters: section/key/default. Returns boolean. */
static int flag(const char *s, const char *k, int d) { return rgi_bool(&card.pack->ini, s, k, d); }
/* Query manifest string. Parameters: section/key/default. Returns borrowed text. */
static const char *val(const char *s, const char *k, const char *d) {
    return rgi_get(&card.pack->ini, s, k, d);
}
/* Clamp a unit interval. Parameter: scalar. Returns value in [0,1]. */
static float unit(float x) { return fminf(1, fmaxf(0, x)); }
/* Apply configured transition easing. Parameters: normalized time, arrival
 * flag. Returns eased unit interval, preserving exact endpoints. */
static float ease(float x, int arrival) {
    const char *e = val("motion", "easing", "soft");
    x = unit(x);
    if (!strcasecmp(e, "linear"))
        return x;
    if (!strcasecmp(e, "sine"))
        return .5f - .5f * cosf(x * 3.14159265f);
    if (!strcasecmp(e, "quad"))
        return x < .5f ? 2 * x * x : 1 - powf(-2 * x + 2, 2) / 2;
    if (!strcasecmp(e, "quart"))
        return x < .5f ? 8 * x * x * x * x : 1 - powf(-2 * x + 2, 4) / 2;
    if (arrival && !strcasecmp(e, "soft"))
        return 1 - powf(1 - x, 5);
    return x * x * (3 - 2 * x);
}
/* Convert elapsed milliseconds to normalized time. Parameters: now/start and
 * duration in milliseconds. Returns 1 immediately for a zero duration. */
static float phase(double now, double start, float ms) {
    return ms <= 0 ? 1 : unit((float)((now - start) * 1000 / ms));
}
/* Parse RRGGBB[AA]. Parameters: string/default. Returns normalized color. */
static color_t parse_color(const char *s, color_t d) {
    unsigned long n;
    char *end;
    size_t len = strlen(s);
    if (*s != '#' || (len != 7 && len != 9))
        return d;
    n = strtoul(s + 1, &end, 16);
    if (*end)
        return d;
    if (len == 7)
        n = (n << 8) | 255;
    color_t c = {(float)((n >> 24) & 255) / 255, (float)((n >> 16) & 255) / 255,
                 (float)((n >> 8) & 255) / 255, (float)(n & 255) / 255};
    return c;
}
/* Blend day/night colors. Parameters: section/key/default RGBA. Returns the
 * current interpolated color; omitted night keys inherit daytime colors. */
static color_t color(const char *sec, const char *key, const char *def) {
    color_t white = {1, 1, 1, 1}, a = parse_color(val(sec, key, def), white), b;
    char nk[80];
    snprintf(nk, sizeof(nk), "%s_night", key);
    b = parse_color(val(sec, nk, val(sec, key, def)), a);
    color_t c = {a.r + (b.r - a.r) * card.look, a.g + (b.g - a.g) * card.look,
                 a.b + (b.b - a.b) * card.look, a.a + (b.a - a.a) * card.look};
    return c;
}
/* Inherit a blended parent color when an optional key is absent. Parameters:
 * section/key/parent/default. Returns current RGBA including night transition. */
static color_t inherited_color(const char *section, const char *key, const char *parent,
                               const char *fallback) {
    char night[80];
    snprintf(night, sizeof(night), "%s_night", key);
    if (!*val(section, key, "") && !*val(section, night, ""))
        return color(section, parent, fallback);
    return color(section, key, val(section, parent, fallback));
}
/* Draw transformed pixel-space RGBA quad. Parameters: texture/destination/UV,
 * tint. No return value. */
static void quad(unsigned tex, float x, float y, float w, float h, float u0, float v0, float u1,
                 float v1, color_t c) {
    if (card.clip_text) {
        float top = fmaxf(y, card.clip_top), bottom = fminf(y + h, card.clip_bottom),
              span = v1 - v0;
        if (bottom <= top || h <= 0)
            return;
        v1 = v0 + span * (bottom - y) / h;
        v0 += span * (top - y) / h;
        y = top;
        h = bottom - top;
    }
    render_rgi_quad(tex, card.tx + x * card.scale, card.ty + y * card.scale, w * card.scale,
                    h * card.scale, u0, v0, u1, v1, c.r, c.g, c.b, c.a * card.alpha,
                    card.pack->width, card.pack->height);
}
/* Draw a solid rectangle. Parameters: bounds/color. No return value. */
static void rect(float x, float y, float w, float h, color_t c) {
    quad(card.white, x, y, w, h, 0, 0, 1, 1, c);
}
/* Draw colored triangles through existing overlay renderer. Parameters:
 * pixel positions/count/color. Returns nothing. */
static void mesh(const float *xy, int n, color_t c) {
    float points[576];
    int i;
    if (n > 288)
        return;
    for (i = 0; i < n; i++) {
        points[i * 2] = (card.tx + xy[i * 2] * card.scale) * 328 / card.pack->width;
        points[i * 2 + 1] = (card.ty + xy[i * 2 + 1] * card.scale) * 181 / card.pack->height;
    }
    render_overlay_mesh(points, n, 0, 0, c.r, c.g, c.b, c.a * card.alpha);
}
/* Draw rounded rectangle with a triangle fan. Parameters: bounds/radius/color.
 * No return; radius is clamped to fit. */
static void round_rect(float x, float y, float w, float h, float r, color_t c) {
    float xy[288], px = 0, py = 0;
    int i, n = 0;
    r = fminf(r, fminf(w, h) / 2);
    if (w <= 0 || h <= 0)
        return;
    for (i = 0; i <= 36; i++) {
        int corner = (i / 9) % 4;
        float a = (-90 + (i % 9) * 10 + corner * 90) * .01745329252f;
        float cx = corner == 0 || corner == 1 ? x + w - r : x + r,
              cy = corner < 2 ? y + r : y + h - r;
        /* Corner order: top right -> bottom right -> bottom left -> top left. */
        if (corner == 1)
            cy = y + h - r;
        else if (corner == 2) {
            cx = x + r;
            cy = y + h - r;
        } else if (corner == 3) {
            cx = x + r;
            cy = y + r;
        }
        float qx = cx + cosf(a) * r, qy = cy + sinf(a) * r;
        if (i) {
            xy[n++] = x + w / 2;
            xy[n++] = y + h / 2;
            xy[n++] = px;
            xy[n++] = py;
            xy[n++] = qx;
            xy[n++] = qy;
        }
        px = qx;
        py = qy;
    }
    mesh(xy, n / 2, c);
}
/* Draw a capped segment. Parameters: endpoints/thickness/color. No return. */
static void line(float x, float y, float xx, float yy, float width, color_t c) {
    float dx = xx - x, dy = yy - y, len = sqrtf(dx * dx + dy * dy);
    if (len < .01f)
        return;
    dx = dx / len * width / 2;
    dy = dy / len * width / 2;
    float xy[] = {x - dy, y + dx, xx - dy, yy + dx, xx + dy, yy - dx,
                  x - dy, y + dx, xx + dy, yy - dx, x + dy,  y - dx};
    mesh(xy, 6, c);
}
/* Draw ring arc. Parameters: center/radius/width/start/end in radians/color.
 * No return. */
static void arc(float x, float y, float r, float width, float start, float end, color_t c) {
    int i, n = (int)ceilf(fabsf(end - start) * 12), used = 0;
    float xy[576];
    if (n < 1 || r <= 0 || width <= 0)
        return;
    if (n > 96)
        n = 96;
    float inner = fmaxf(0, r - width / 2), outer = r + width / 2;
    for (i = 0; i < n; i++) {
        float a = start + (end - start) * i / n, b = start + (end - start) * (i + 1) / n;
        float ax = x + cosf(a) * inner, ay = y + sinf(a) * inner, bx = x + cosf(a) * outer,
              by = y + sinf(a) * outer;
        float cx = x + cosf(b) * inner, cy = y + sinf(b) * inner, dx = x + cosf(b) * outer,
              dy = y + sinf(b) * outer;
        float triangle[] = {ax, ay, bx, by, dx, dy, ax, ay, dx, dy, cx, cy};
        memcpy(xy + used, triangle, sizeof(triangle));
        used += 12;
        if (used == 576 || i == n - 1) {
            mesh(xy, used / 2, c);
            used = 0;
        }
    }
}
/* Decode one UTF-8 scalar and advance. Parameter: cursor. Returns U+FFFD for
 * malformed input, consuming at least one byte and never past the NUL. */
static uint32_t utf8(const char **cursor) {
    uint32_t code;
    unsigned consumed = rgi_utf8(*cursor, &code);
    *cursor += consumed;
    return code;
}
/* Populate a bounded shelf atlas on demand. Parameters: style/glyph. Returns
 * cached UV metadata or NULL if the bitmap cannot be read/uploaded. */
static cached_glyph_t *glyph_cache(unsigned style, const rgi_glyph_t *g) {
    int i;
    unsigned pixels = (unsigned)g->w * g->h;
    for (i = 0; i < card.cache_count; i++)
        if (card.cache[i].style == style && card.cache[i].code == g->code)
            return &card.cache[i];
    if (!pixels)
        return NULL;
    if (card.shelf_x + g->w > 512) {
        card.shelf_x = 0;
        card.shelf_y += card.shelf_h + 1;
        card.shelf_h = 0;
    }
    if (card.shelf_y + g->h > 512 || card.cache_count == 768) {
        card.shelf_x = card.shelf_y = card.shelf_h = card.cache_count = 0;
    }
    if (!rgi_font_rgba(&card.pack->font, g, card.rgba, sizeof(card.rgba)))
        return NULL;
    render_rgi_texture_update(card.font_tex, card.shelf_x, card.shelf_y, g->w, g->h, card.rgba);
    cached_glyph_t *c = &card.cache[card.cache_count++];
    c->style = style;
    c->code = g->code;
    c->x = card.shelf_x;
    c->y = card.shelf_y;
    c->w = g->w;
    c->h = g->h;
    card.shelf_x += g->w + 1;
    if (g->h > card.shelf_h)
        card.shelf_h = g->h;
    return c;
}
/* Measure UTF-8 text. Parameters: style/text/scale. Returns advance in pixels. */
static float text_width(unsigned style, const char *text, float scale) {
    float width = 0;
    uint32_t cp;
    const rgi_glyph_t *g;
    while ((cp = utf8(&text))) {
        g = rgi_font_find(&card.pack->font, style, cp);
        width += (g ? g->advance : card.pack->font.styles[style].size * .5f) * scale;
    }
    return width;
}
/* Draw UTF-8 text with whole-codepoint ellipsis. Parameters: style/text,
 * top-left/scale/max-width/color. Returns the consumed advance. */
static float text_draw(unsigned style, const char *text, float x, float y, float scale, float maxw,
                       color_t c) {
    float start = x;
    uint32_t cp;
    const rgi_glyph_t *g;
    float ell = text_width(style, "…", scale);
    int truncated = text_width(style, text, scale) > maxw;
    while ((cp = utf8(&text))) {
        g = rgi_font_find(&card.pack->font, style, cp);
        float adv = (g ? g->advance : card.pack->font.styles[style].size * .5f) * scale;
        if (x - start + adv + (truncated && *text ? ell : 0) > maxw) {
            if (ell <= maxw - (x - start))
                text_draw(style, "…", x, y, scale, ell + .1f, c);
            break;
        }
        if (g) {
            cached_glyph_t *v = glyph_cache(style, g);
            if (v)
                quad(card.font_tex, x + g->x * scale, y + g->y * scale, g->w * scale, g->h * scale,
                     v->x / 512.f, v->y / 512.f, (v->x + v->w) / 512.f, (v->y + v->h) / 512.f, c);
        }
        x += adv;
    }
    return x - start;
}
/* Replace an animated text line. Parameters: slot/new text/time. Returns 1 if
 * content changed, 0 if unchanged. */
static int text_set(unsigned i, const char *s, double now) {
    text_line_t *l = &card.lines[i];
    if (!strcmp(l->text, s))
        return 0;
    strcpy(l->old, l->text);
    snprintf(l->text, sizeof(l->text), "%s", s);
    l->changed = now;
    return 1;
}
/* Draw a crossfading/sliding line. Parameters: slot/style/position/scale/width,
 * color and time. Returns nothing. */
static void text_animated(unsigned slot, unsigned style, float x, float y, float scale, float w,
                          color_t c, double now) {
    text_line_t *l = &card.lines[slot];
    float ms = flag("motion", "enable", 0) ? num("motion", "fade_ms", 420, 0, 2000) : 0,
          t = ease(phase(now, l->changed, ms), 1),
          height = card.pack->font.styles[style].line_height * scale;
    color_t old = c;
    old.a *= 1 - t;
    c.a *= t;
    if (t < 1 && *l->old)
        text_draw(style, l->old, x, y - height * .2f * t, scale, w, old);
    text_draw(style, l->text, x, y + height * .33f * (1 - t), scale, w, c);
}
/* Draw odometer digits when character count/unit stay stable. Parameters:
 * font style, bounds/scale/color/time. Returns nothing; unit/length changes
 * use the ordinary whole-line crossfade. Clipping stays inside the text row. */
static void distance_number(unsigned style, float x, float y, float scale, float w, color_t c,
                            double now) {
    const text_line_t *line = &card.lines[0];
    size_t i, length = strlen(line->text);
    int roll = flag("motion", "enable", 0) && length && length == strlen(line->old) &&
               !strcmp(card.lines[4].old, card.lines[4].text);
    for (i = 0; i < length && roll; i++)
        if ((line->text[i] < '0' || line->text[i] > '9') && line->text[i] != line->old[i])
            roll = 0;
    if (!roll) {
        text_animated(0, style, x, y, scale, w, c, now);
        return;
    }
    float t = ease(phase(now, line->changed, num("motion", "roll_ms", 320, 0, 2000)), 0);
    float height = card.pack->font.styles[style].line_height * scale, start = x;
    card.clip_text = 1;
    card.clip_top = y;
    card.clip_bottom = y + height;
    for (i = 0; i < length; i++) {
        char current[] = {line->text[i], 0}, old[] = {line->old[i], 0};
        float advance = fmaxf(text_width(style, current, scale), text_width(style, old, scale));
        if (x - start + advance > w)
            break;
        if (current[0] == old[0] || t >= 1)
            text_draw(style, current, x, y, scale, advance + .1f, c);
        else {
            text_draw(style, old, x, y - height * t, scale, advance + .1f, c);
            text_draw(style, current, x, y + height * (1 - t), scale, advance + .1f, c);
        }
        x += advance;
    }
    card.clip_text = 0;
}
/* Format metric/imperial distance. Parameters: meters/imperial flag/output
 * number/capacity/output unit/capacity. No return value. */
static void distance_text(uint32_t m, int imperial, char *number, size_t n, char *units, size_t u) {
    float v = (float)m;
    const char *unit_m = val("distance", "unit_m", "米"),
               *unit_km = val("distance", "unit_km", "公里");
    if (m == 0xffffffffu) {
        snprintf(number, n, "--");
        if (u)
            units[0] = 0;
        return;
    }
    if (imperial) {
        v *= .000621371192f;
        if (v < .1f) {
            snprintf(number, n, "%.0f", m * 3.2808399f);
            snprintf(units, u, "ft");
        } else {
            snprintf(number, n, "%.1f", v);
            snprintf(units, u, "mi");
        }
    } else if (m < 1000) {
        snprintf(number, n, "%lu", (unsigned long)m);
        snprintf(units, u, "%s", unit_m);
    } else {
        uint32_t tenths = m / 100u + (m % 100u + 50u) / 100u;
        if (card.pack->format == 2 && m >= 100000u)
            snprintf(number, n, "%lu", (unsigned long)(m / 1000u + (m % 1000u + 500u) / 1000u));
        else if (card.pack->format == 2 && tenths % 10u == 0)
            snprintf(number, n, "%lu", (unsigned long)(tenths / 10u));
        else
            snprintf(number, n, "%lu.%lu", (unsigned long)(tenths / 10u),
                     (unsigned long)(tenths % 10u));
        snprintf(units, u, "%s", unit_km);
    }
}
/* Set the debounce target. Parameters: car state/time. No return value;
 * unknown values preserve the latest confirmed look. */
static void day_receive(int car, double now) {
    if (car < 1 || car > 2)
        return;
    if (card.day_car == car)
        return;
    card.day_car = car;
    card.day_pending = car == 2;
    card.day_candidate = now;
    if (!card.day_seen) {
        card.day_seen = 1;
        card.look = card.look_from = (float)card.day_pending;
        card.day_target = card.day_pending;
        card.day_start = now - .5;
    }
}
/* Advance day/night hysteresis. Parameter: monotonic time. Returns 1 when a
 * color interpolation is active or changed. */
static int day_tick(double now) {
    const char *mode = val("daynight", "mode", "auto");
    int target = card.day_pending;
    if (!strcasecmp(mode, "night"))
        target = 1;
    else if (!strcasecmp(mode, "day"))
        target = 0;
    else if (now - card.day_candidate < 1.5)
        target = card.day_target;
    if (target != card.day_target) {
        card.look_from = card.look;
        card.day_target = target;
        card.day_start = now;
    }
    float old = card.look, t = ease(phase(now, card.day_start, 500), 0);
    card.look = card.look_from + (card.day_target - card.look_from) * t;
    return old != card.look || t < 1;
}
/* Load a raw atlas. Parameters: relative path/dimensions. Returns GL ID or 0. */
static unsigned load_rgba(const char *relative, int w, int h) {
    char path[1024];
    FILE *f;
    unsigned char *data;
    unsigned tex = 0;
    size_t n = (size_t)w * h * 4;
    if (w <= 0 || h <= 0 || w > 2048 || h > 2048 ||
        !rgi_path(card.pack, relative, path, sizeof(path)))
        return 0;
    f = fopen(path, "rb");
    if (!f)
        return 0;
    data = (unsigned char *)malloc(n);
    if (data && fread(data, 1, n, f) == n)
        tex = render_rgi_texture(w, h, data);
    free(data);
    fclose(f);
    return tex;
}
int rgi_card_init(rgi_pack_t *p) {
    unsigned char pixel[] = {255, 255, 255, 255};
    memset(&card, 0, sizeof(card));
    card.pack = p;
    card.context = -1;
    card.anim_frame = -1;
    card.last_frame = -1;
    card.day_start = -1;
    card.alpha = card.scale = 1;
    if (!p->loaded)
        return 1;
    card.white = render_rgi_texture(1, 1, pixel);
    if (!card.white)
        return 0;
    if (p->format == 2) {
        card.font_tex = render_rgi_texture(512, 512, NULL);
        if (!card.font_tex)
            return 0;
    } else if (p->metrics.count) {
        card.atlas_w = (int)rgi_num(&p->metrics, "atlas", "width", 0, 0, 2048);
        card.atlas_h = (int)rgi_num(&p->metrics, "atlas", "height", 0, 0, 2048);
        card.atlas_tex = load_rgba(val("style", "glyph_atlas", ""), card.atlas_w, card.atlas_h);
        if (!card.atlas_tex)
            return 0;
    }
    return 1;
}
void rgi_card_shutdown(void) {
    if (card.anim_file)
        fclose(card.anim_file);
    render_rgi_texture_delete(card.white);
    render_rgi_texture_delete(card.font_tex);
    render_rgi_texture_delete(card.atlas_tex);
    render_rgi_texture_delete(card.anim_tex);
    memset(&card, 0, sizeof(card));
}
int rgi_card_receive(const cr_cmd_t *cmd, double now) {
    if (cmd->cmd == CMD_DAYNIGHT) {
        day_receive(cmd->payload[0], now);
        return 1;
    }
    return rgi_live_receive(&card.live, cmd);
}
void rgi_card_clear(double now, int immediate) {
    if (!card.pack || !card.pack->loaded)
        return;
    card.outro = !immediate && card.visible &&
                 (card.pack->format == 1 ? num(card.anim, "fade_out_ms", 0, 0, 2000) > 0
                                         : flag("motion", "enable", 0));
    card.visible = 0;
    card.clear_start = now;
    if (immediate) {
        memset(&card.live, 0, sizeof(card.live));
        card.was_visible = 0;
        card.until = 0;
    }
}
int rgi_card_outro(void) { return card.outro; }

/* Build a 64-point maneuver centerline in a 25-unit square. Parameters:
 * maneuver and output xy. Returns nothing; arc-length resampling below makes
 * drawing and same-family morphs independent of the source point spacing. */
static void glyph_path(const maneuver_state_t *m, float out[128]) {
    float raw[192], length[96], angle = m->exit_angle * .01745329252f,
                                side = m->direction < 0 ? -1 : 1;
    int n = 64, i;
    if (m->icon == ICON_ROUNDABOUT && !m->bap_geometry) {
        float nearest = 30, exit = m->exit_angle;
        for (i = 0; i < m->junction_angle_count && i < MAX_JUNCTION_ANGLES; i++) {
            float delta = fmodf(m->junction_angles[i] - m->exit_angle + 540, 360) - 180;
            if (fabsf(delta) < nearest) {
                nearest = fabsf(delta);
                exit = m->junction_angles[i];
            }
        }
        angle = exit * .01745329252f;
    }
    if (m->icon == ICON_APPROACH)
        angle = 0;
    if (m->icon == ICON_UTURN)
        angle = (m->driving_side ? 1 : -1) * 3.14159265f;
    for (i = 0; i < n; i++) {
        float t = i / (float)(n - 1), x = 12.5f, y = 23 - 21 * t;
        if (m->icon == ICON_ROUNDABOUT || m->icon == ICON_ROUNDABOUT_EXIT) {
            float rotation = m->driving_side ? 1 : -1;
            float sweep =
                m->icon == ICON_ROUNDABOUT_EXIT ? 2.35619449f : rotation * (angle - 3.14159265f);
            while (sweep <= .00001f)
                sweep += 6.2831853f;
            while (sweep > 6.2831853f)
                sweep -= 6.2831853f;
            sweep = fmaxf(.785398f, fminf(5.235988f, sweep));
            if (t < .18f) {
                x = 12.5f;
                y = 24 - t / .18f * 5.5f;
            } else if (t < .82f) {
                float a = 1.5707963f + rotation * sweep * (t - .18f) / .64f;
                x = 12.5f + cosf(a) * 6;
                y = 12.5f + sinf(a) * 6;
            } else {
                float a = 1.5707963f + rotation * sweep, r = 6 + (t - .82f) / .18f * 5.5f;
                x = 12.5f + cosf(a) * r;
                y = 12.5f + sinf(a) * r;
            }
        } else if (m->icon == ICON_LANE_CHANGE) {
            x = 12.5f + side * 5 * (2 * (t * t * (3 - 2 * t)) - 1);
        } else if (m->icon == ICON_MERGE) {
            float q = 1 - unit(t / .65f);
            x = 12.5f - side * 9 * q * q;
        } else if (m->icon == ICON_EXIT) {
            float q = unit((t - .35f) / .65f);
            x = 12.5f + side * 10 * q * q;
            y = 23 - 19 * t;
        } else if (m->icon == ICON_UTURN) {
            float s = m->driving_side ? 1 : -1;
            if (t < .4f) {
                x = 12.5f - s * 4;
                y = 23 - 17 * t / .4f;
            } else if (t < .75f) {
                float a = 3.14159265f + (t - .4f) / .35f * 3.14159265f;
                x = 12.5f + s * 4 * cosf(a);
                y = 6 + 4 * sinf(a);
            } else {
                x = 12.5f + s * 4;
                y = 6 + 10 * (t - .75f) / .25f;
            }
        } else if (m->icon == ICON_ARRIVED) {
            x = 12.5f;
            y = 23 - 12 * t;
        } else if (fabsf(angle) > .035f) {
            float endx = 12.5f + sinf(angle) * 11, endy = 12.5f - cosf(angle) * 11;
            float q = unit((t - .35f) / .65f), u = 1 - q;
            if (t < .35f)
                y = 23 - t / .35f * 7;
            else {
                x = u * u * 12.5f + 2 * u * q * 12.5f + q * q * endx;
                y = u * u * 16 + 2 * u * q * 12.5f + q * q * endy;
            }
        }
        raw[i * 2] = x;
        raw[i * 2 + 1] = y;
        length[i] = i ? length[i - 1] + hypotf(x - raw[i * 2 - 2], y - raw[i * 2 - 1]) : 0;
    }
    int j = 1;
    for (i = 0; i < 64; i++) {
        float d = length[n - 1] * i / 63;
        while (j < n - 1 && length[j] < d)
            j++;
        float span = length[j] - length[j - 1], t = span > 0 ? (d - length[j - 1]) / span : 0;
        out[i * 2] = raw[(j - 1) * 2] + t * (raw[j * 2] - raw[(j - 1) * 2]);
        out[i * 2 + 1] = raw[(j - 1) * 2 + 1] + t * (raw[j * 2 + 1] - raw[(j - 1) * 2 + 1]);
    }
}
/* Interpolate an arc-length-resampled path. Parameters: xy, normalized index,
 * output point. Returns nothing; inputs are clamped to the 64-point extent. */
static void path_point(const float xy[128], float index, float *x, float *y) {
    index = fminf(63, fmaxf(0, index));
    int i = (int)index, j = i < 63 ? i + 1 : i;
    float t = index - i;
    *x = xy[i * 2] + (xy[j * 2] - xy[i * 2]) * t;
    *y = xy[i * 2 + 1] + (xy[j * 2 + 1] - xy[i * 2 + 1]) * t;
}
/* Compute a shared mitered stroke edge at point i. Parameters: polyline,
 * count/index/half-width and output offset. Returns nothing. */
static void path_edge(const float *xy, int n, int i, float half, float *x, float *y) {
    int before = i ? i - 1 : i, after = i + 1 < n ? i + 1 : i;
    float ax = xy[i * 2] - xy[before * 2], ay = xy[i * 2 + 1] - xy[before * 2 + 1];
    float bx = xy[after * 2] - xy[i * 2], by = xy[after * 2 + 1] - xy[i * 2 + 1];
    float al = hypotf(ax, ay), bl = hypotf(bx, by);
    if (al > .0001f) {
        ax /= al;
        ay /= al;
    } else {
        ax = bx / fmaxf(bl, .0001f);
        ay = by / fmaxf(bl, .0001f);
    }
    if (bl > .0001f) {
        bx /= bl;
        by /= bl;
    } else {
        bx = ax;
        by = ay;
    }
    float nx = -ay - by, ny = ax + bx, len = hypotf(nx, ny);
    if (len < .0001f) {
        nx = -by;
        ny = bx;
        len = 1;
    }
    nx /= len;
    ny /= len;
    float scale = half / fmaxf(.25f, nx * (-by) + ny * bx);
    *x = nx * scale;
    *y = ny * scale;
}
/* Draw a revealed route as a continuous, nonoverlapping stroke plus arrowhead.
 * Parameters: path, position/size/thickness/reveal and tint. Returns nothing. */
static void path_draw(const float xy[128], float x, float y, float size, float width, float reveal,
                      color_t c) {
    float total = 0;
    int i, n = 0, used = 0;
    float points[128], triangles[576];
    for (i = 1; i < 64; i++)
        total += hypotf(xy[i * 2] - xy[i * 2 - 2], xy[i * 2 + 1] - xy[i * 2 - 1]);
    if (total < .001f || reveal <= 0)
        return;
    float tip_index = unit(reveal) * 63, head = fminf(width * 2.2f, total * unit(reveal) * .7f);
    float base_index = fmaxf(0, tip_index - head / total * 63), tipx, tipy, basex, basey;
    path_point(xy, tip_index, &tipx, &tipy);
    path_point(xy, base_index, &basex, &basey);
    float scale = size / 25, dx = tipx - basex, dy = tipy - basey, len = hypotf(dx, dy);
    if (len < .0001f)
        return;
    dx /= len;
    dy /= len;
    for (i = 0; i <= (int)base_index && n < 63; i++) {
        points[n * 2] = x + xy[i * 2] * scale;
        points[n * 2 + 1] = y + xy[i * 2 + 1] * scale;
        n++;
    }
    points[n * 2] = x + basex * scale;
    points[n * 2 + 1] = y + basey * scale;
    n++;
    for (i = 1; i < n; i++) {
        float ax, ay, bx, by;
        path_edge(points, n, i - 1, width * scale / 2, &ax, &ay);
        path_edge(points, n, i, width * scale / 2, &bx, &by);
        float px = points[(i - 1) * 2], py = points[(i - 1) * 2 + 1], qx = points[i * 2],
              qy = points[i * 2 + 1];
        float face[] = {px + ax, py + ay, px - ax, py - ay, qx - bx, qy - by,
                        px + ax, py + ay, qx - bx, qy - by, qx + bx, qy + by};
        memcpy(triangles + used, face, sizeof(face));
        used += 12;
        if (used == 576 || i == n - 1) {
            mesh(triangles, used / 2, c);
            used = 0;
        }
    }
    float half = head * .65f, triangle[] = {x + tipx * scale,
                                            y + tipy * scale,
                                            x + (basex - dy * half) * scale,
                                            y + (basey + dx * half) * scale,
                                            x + (basex + dy * half) * scale,
                                            y + (basey - dx * half) * scale};
    mesh(triangle, 3, c);
}
/* Classify compatible glyphs for morphing. Parameter: icon. Returns a stable
 * family ID; unrelated road geometries crossfade instead of interpolating. */
static int glyph_family(int icon) {
    return icon == ICON_TURN || icon == ICON_APPROACH || icon == ICON_UTURN ? 1 : icon + 10;
}
/* Fit complete glyph geometry to its requested longest dimension. Parameters:
 * maneuver, morphed path, stroke width and in/out drawing box. Returns nothing;
 * roundabouts preserve their ring center, other families center their bounds. */
static void glyph_fit(const maneuver_state_t *m, const float path[128], float stroke, float *x,
                      float *y, float *size) {
    float left = path[0], right = left, top = path[1], bottom = top;
    int i;
    for (i = 0; i < 64; i++) {
        left = fminf(left, path[i * 2] - stroke / 2);
        right = fmaxf(right, path[i * 2] + stroke / 2);
        top = fminf(top, path[i * 2 + 1] - stroke / 2);
        bottom = fmaxf(bottom, path[i * 2 + 1] + stroke / 2);
    }
    float dx = path[126] - path[124], dy = path[127] - path[125], len = hypotf(dx, dy),
          head = stroke * 2.2f;
    if (len > .001f) {
        dx /= len;
        dy /= len;
        for (i = -1; i <= 1; i += 2) {
            float xx = path[126] - dx * head + i * dy * head * .65f,
                  yy = path[127] - dy * head - i * dx * head * .65f;
            left = fminf(left, xx);
            right = fmaxf(right, xx);
            top = fminf(top, yy);
            bottom = fmaxf(bottom, yy);
        }
    }
    if (m->icon == ICON_ARRIVED) {
        left = 11.6f;
        right = 13.4f;
        top = 5;
        bottom = 23.8f;
        float pin = 12.5f + m->direction * 6.25f;
        left = fminf(left, pin - 3.5f);
        right = fmaxf(right, pin + 3.5f);
    } else if (m->icon == ICON_MERGE || m->icon == ICON_EXIT) {
        top = fminf(top, .2f);
        bottom = fmaxf(bottom, 24.8f);
    } else if (m->junction_angle_count && (m->icon == ICON_TURN || m->icon == ICON_APPROACH)) {
        for (i = 0; i < m->junction_angle_count && i < MAX_JUNCTION_ANGLES; i++) {
            float a = m->junction_angles[i] * .01745329252f, xx = 12.5f + sinf(a) * 11,
                  yy = 12.5f - cosf(a) * 11;
            left = fminf(left, xx);
            right = fmaxf(right, xx);
            top = fminf(top, yy);
            bottom = fmaxf(bottom, yy);
        }
    }
    float cx = (left + right) / 2, cy = (top + bottom) / 2,
          extent = fmaxf(right - left, bottom - top);
    if (m->icon == ICON_ROUNDABOUT || m->icon == ICON_ROUNDABOUT_EXIT) {
        cx = cy = 12.5f;
        extent = 2 * fmaxf(fmaxf(cx - left, right - cx), fmaxf(cy - top, bottom - cy));
    }
    float fitted = *size * 25 / fmaxf(1, extent);
    *x += *size / 2 - cx * fitted / 25;
    *y += *size / 2 - cy * fitted / 25;
    *size = fitted;
}
/* Draw one maneuver glyph, including muted road geometry. Parameters:
 * maneuver/bounds/route and dim colors/reveal/morph flag/time. No return. */
static void glyph(const maneuver_state_t *m, float x, float y, float size, float width, color_t c,
                  color_t dim, float reveal, int morph, double now) {
    float path[128], old[128];
    int i;
    glyph_path(m, path);
    float transition =
        ease(phase(now, card.geometry_start, num("motion", "morph_ms", 720, 0, 2000)), 0);
    if (morph && card.previous.icon && glyph_family(m->icon) != glyph_family(card.previous.icon) &&
        transition < 1) {
        color_t old_route = c, old_dim = dim;
        old_route.a *= 1 - transition;
        old_dim.a *= 1 - transition;
        glyph(&card.previous, x, y, size, width, old_route, old_dim, 1, 0, now);
        c.a *= transition;
        dim.a *= transition;
    }
    if (morph && glyph_family(m->icon) == glyph_family(card.previous.icon)) {
        glyph_path(&card.previous, old);
        float t = ease(phase(now, card.geometry_start, num("motion", "morph_ms", 720, 0, 2000)), 0);
        for (i = 0; i < 128; i++)
            path[i] = old[i] + (path[i] - old[i]) * t;
    }
    if (morph)
        glyph_fit(m, path, width, &x, &y, &size);
    dim.a *= unit(reveal / .6f);
    if (m->icon == ICON_ROUNDABOUT || m->icon == ICON_ROUNDABOUT_EXIT)
        arc(x + size / 2, y + size / 2, size * .24f, size * .055f,
            m->icon == ICON_ROUNDABOUT ? 0 : .6f, m->icon == ICON_ROUNDABOUT ? 6.2831853f : 5.5f,
            dim);
    else if (m->icon == ICON_EXIT || m->icon == ICON_MERGE)
        line(x + size / 2, y + size * .96f, x + size / 2, y + size * .04f, size * .065f, dim);
    else if (m->icon == ICON_LANE_CHANGE) {
        for (i = 0; i < 4; i++)
            line(x + size / 2, y + size * (.1f + i * .22f), x + size / 2,
                 y + size * (.2f + i * .22f), size * .035f, dim);
    }
    if (m->icon == ICON_TURN || m->icon == ICON_APPROACH || m->icon == ICON_ROUNDABOUT) {
        for (i = 0; i < m->junction_angle_count && i < MAX_JUNCTION_ANGLES; i++) {
            float a = m->junction_angles[i], d = fabsf(a - m->exit_angle);
            if (d < 15 || fabsf(a) > 165)
                continue;
            a *= .01745329252f;
            line(x + size * (.5f + sinf(a) * .20f), y + size * (.5f - cosf(a) * .20f),
                 x + size * (.5f + sinf(a) * .44f), y + size * (.5f - cosf(a) * .44f), size * .04f,
                 dim);
        }
    }
    if (m->icon == ICON_ARRIVED) {
        line(x + size / 2, y + size * .92f, x + size / 2, y + size * .25f, size * .065f, dim);
        float px = x + size * (.5f + m->direction * .25f),
              py = y + size * .34f - size * .2f * (1 - reveal);
        round_rect(px - size * .14f, py - size * .14f, size * .28f, size * .28f, size * .14f, c);
        float tri[] = {px - size * .12f, py + size * .06f, px + size * .12f, py + size * .06f, px,
                       py + size * .3f};
        mesh(tri, 3, c);
        return;
    }
    path_draw(path, x, y, size, width, reveal, c);
}
/* Draw one lane snapshot with staggered appearance or disappearance.
 * Parameters: lanes, bounds, time, departing flag. Returns nothing. */
static void lane_snapshot(const cr_lane_guidance_t *ls, float x, float y, float w, double now,
                          int departing) {
    if (!ls->showing || !ls->complete || !ls->count)
        return;
    float step = fminf(num("lanes", "step", 52, 12, 100), w / ls->count);
    float icon = fminf(num("lanes", "icon", 36, 8, 80), step * .85f);
    float stretch = num("lanes", "stretch", 0, 0, 24), start = x + (w - step * ls->count) / 2;
    unsigned i, j;
    for (i = 0; i < ls->count && i < CR_LANE_CAPACITY; i++) {
        const cr_lane_record_t *lane = &ls->lanes[i];
        if (lane->position == 65535 || lane->status == 255)
            continue;
        color_t c = color("lanes", lane->status == 2 ? "active" : "inactive",
                          lane->status == 2 ? "#FFFFFFFF" : "#FFFFFF55");
        float a =
            flag("motion", "enable", 0)
                ? ease(phase(now,
                             card.lane_start + i * num("motion", "stagger_ms", 70, 0, 300) / 1000,
                             num("motion", "lane_ms", 440, 0, 2000)),
                       1)
                : 1;
        if (departing)
            a = 1 - a;
        if (a <= 0)
            continue;
        c.a *= a;
        for (j = 0; j < lane->angle_count && j < CR_LANE_ANGLE_CAPACITY; j++) {
            int angle = lane->angles[j];
            if (angle <= -1000 || angle >= 1000)
                continue;
            maneuver_state_t m = {0};
            m.icon = fabsf((float)angle) > 160 ? ICON_UTURN : ICON_TURN;
            m.exit_angle = (float)angle;
            m.driving_side = angle > 0;
            float xx = start + i * step + (step - icon) / 2, yy = y + (1 - a) * 6, size = icon;
            /* A U-turn alongside another direction uses a small low hook. */
            if (m.icon == ICON_UTURN && lane->angle_count > 1) {
                size *= .55f;
                xx += angle > 0 ? icon * .45f : 0;
                yy += icon * .45f;
            }
            color_t shadow = color("lanes", "shadow", "#00000028");
            shadow.a *= a;
            glyph(&m, xx + 1, yy + 2, size, 3.3f, shadow, shadow, 1, 0, now);
            glyph(&m, xx, yy, size, 2.8f, c, c, 1, 0, now);
            if (stretch > 0)
                line(xx + size / 2, yy + size * .92f, xx + size / 2,
                     yy + size * (.92f + stretch / 25), size * .112f, c);
        }
    }
}
/* Crossfade independently committed lane snapshots. Parameters: active lanes,
 * row bounds and time. Returns nothing; absent lanes retain their outro. */
static void lanes_draw(const cr_lane_guidance_t *ls, float x, float y, float w, double now) {
    if (flag("motion", "enable", 0))
        lane_snapshot(&card.old_lanes, x, y, w, now, 1);
    lane_snapshot(ls, x, y, w, now, 0);
}

/* Generate formatted live lines once per tick. Parameters: maneuver/time.
 * Returns nonzero when text changed. */
static int update_text(const maneuver_state_t *m, double now) {
    char n[64] = "--", u[64] = "", s[256] = "", remaining[128] = "";
    int changed = 0;
    if (card.live.valid & 1)
        distance_text(card.live.maneuver_m, 0, n, sizeof(n), u, sizeof(u));
    if (m->icon == ICON_ARRIVED && (card.live.valid & 4))
        snprintf(n, sizeof(n), "%02u:%02u", card.live.eta / 60, card.live.eta % 60);
    changed |= text_set(0, n, now);
    changed |= text_set(4, m->icon == ICON_ARRIVED ? "" : u, now);
    changed |= text_set(1, card.live.text[0], now);
    const char *road = card.live.text[1];
    if (*road && strstr(card.live.text[0], road))
        road = "";
    changed |= text_set(2, road, now);
    if ((card.live.valid & 4) && card.live.eta < 1440)
        snprintf(s, sizeof(s), "%02u:%02u %s", card.live.eta / 60, card.live.eta % 60,
                 val("eta", "suffix", "到达"));
    else if ((card.live.valid & 8) && card.live.remaining_s != 0xffffffffu)
        snprintf(s, sizeof(s), "%s %lu %s", val("eta", "remain", "剩余"),
                 (unsigned long)(card.live.remaining_s / 60 + (card.live.remaining_s % 60 != 0)),
                 val("eta", "minutes", "分钟"));
    if (flag("eta", "remaining", 0) && (card.live.valid & 2) && m->icon != ICON_ARRIVED) {
        distance_text(card.live.dest_m, 0, n, sizeof(n), u, sizeof(u));
        snprintf(remaining, sizeof(remaining), "%s%s", n, u);
    }
    changed |= text_set(3, s, now);
    changed |= text_set(5, remaining, now);
    return changed;
}
/* Advance text positions at state-update time, including the first frame after
 * an idle interval. Parameters: maneuver/time. Returns 1 while rows move. */
static int text_layout_tick(const maneuver_state_t *m, double now) {
    if (card.pack->format != 2 || !flag("motion", "enable", 0))
        return 0;
    unsigned ds = (unsigned)num("distance", "style", 0, 0, 7),
             as = (unsigned)num("action", "style", 1, 0, 7);
    unsigned ns = (unsigned)num("next", "style", 1, 0, 7),
             es = (unsigned)num("eta", "style", 1, 0, 7);
    float dh = card.pack->font.styles[ds].line_height * num("distance", "scale", .86f, .1f, 2);
    float ah = card.pack->font.styles[as].line_height * num("action", "scale", .82f, .1f, 2);
    float nh = card.pack->font.styles[ns].line_height * num("next", "scale", .86f, .1f, 2);
    float eh = card.pack->font.styles[es].line_height * num("eta", "scale", .62f, .1f, 2);
    float w = num("layout", "card_width", 264, 16, 720),
          hero = num("hero", "size", 96, 32, fminf(200, w / 2));
    float heights[] = {*card.lines[0].text ? dh : 0, *card.lines[1].text ? ah : 0,
                       flag("next", "show", 1) && *card.lines[2].text ? nh : 0,
                       flag("eta", "show", 1) && (*card.lines[3].text || *card.lines[5].text) &&
                               m->icon != ICON_ARRIVED
                           ? eh
                           : 0};
    float core = fmaxf(hero, dh + ah + (flag("next", "show", 1) ? nh : 0) +
                                 (flag("eta", "show", 1) ? eh : 0));
    float y = num("panel", "padding", 18, 0, 80) * .8f +
              (core - heights[0] - heights[1] - heights[2] - heights[3]) / 2;
    float targets[4],
        t = ease(phase(now, card.text_layout_start, num("motion", "morph_ms", 720, 0, 2000)), 0);
    int i, changed = !card.text_layout_valid;
    for (i = 0; i < 4; i++) {
        card.text_y[i] = card.text_from[i] + (card.text_target[i] - card.text_from[i]) * t;
        targets[i] = y;
        y += heights[i];
        if (fabsf(targets[i] - card.text_target[i]) > .01f)
            changed = 1;
    }
    if (changed) {
        for (i = 0; i < 4; i++) {
            card.text_from[i] = card.text_layout_valid ? card.text_y[i] : targets[i];
            card.text_target[i] = targets[i];
        }
        card.text_layout_start = card.text_layout_valid ? now : now - 2;
        card.text_layout_valid = 1;
    }
    t = ease(phase(now, card.text_layout_start, num("motion", "morph_ms", 720, 0, 2000)), 0);
    for (i = 0; i < 4; i++)
        card.text_y[i] = card.text_from[i] + (card.text_target[i] - card.text_from[i]) * t;
    return changed || t < 1;
}
int rgi_card_tick(const maneuver_state_t *m, const cr_lane_guidance_t *ls, int visible,
                  double now) {
    if (!card.pack || !card.pack->loaded)
        return 0;
    if (!visible && card.outro) {
        if (phase(now, card.clear_start,
                  card.pack->format == 1 ? num(card.anim, "fade_out_ms", 0, 0, 2000)
                                         : num("motion", "card_out_ms", 420, 0, 2000)) >= 1)
            card.outro = 0;
        return 1;
    }
    int changed = 0, motion = flag("motion", "enable", 0),
        shown = visible && rgi_pack_context(card.pack, card.live.context);
    if (shown != card.visible) {
        card.visible = shown;
        if (shown) {
            card.route_start = now;
            card.outro = 0;
            if (card.pack->format == 1)
                card.anim[0] = 0;
        }
        changed = 1;
    }
    if (card.context != card.live.context) {
        card.context = card.live.context;
        card.context_start = now;
        changed = 1;
    }
    if (memcmp(&card.current, m, sizeof(*m))) {
        card.previous = card.current;
        card.current = *m;
        card.geometry_start = now;
        if (card.pack->format == 1)
            card.anim[0] = 0;
        card.segment_m = (float)card.live.maneuver_m;
        card.until = now + num("motion", "morph_ms", 720, 0, 2000) / 1000;
        changed = 1;
    }
    if (memcmp(&card.lanes, ls, sizeof(*ls))) {
        card.old_lanes = card.lanes;
        card.lanes = *ls;
        card.lane_from = card.lane_height;
        card.lane_present = ls->showing && ls->complete && ls->count;
        card.lane_start = now;
        changed = 1;
    }
    card.lane_height =
        card.lane_from +
        ((card.lane_present ? num("lanes", "height", 52, 0, 160) : 0) - card.lane_from) *
            ease(phase(now, card.lane_start, motion ? num("motion", "lane_ms", 440, 0, 2000) : 0),
                 0);
    if (update_text(m, now))
        changed = 1;
    if (text_layout_tick(m, now))
        changed = 1;
    float maxm = fmaxf(num("motion", "progress_min_m", 300, 1, 100000),
                       fminf(num("motion", "progress_max_m", 2000, 1, 100000), card.segment_m));
    float target = m->icon == ICON_ARRIVED
                       ? 1
                       : ((card.live.valid & 1) ? 1 - unit(card.live.maneuver_m / maxm) : 0);
    if (target != card.progress_target) {
        card.progress_from = card.progress;
        card.progress_target = target;
        card.progress_start = now;
        changed = 1;
    }
    card.progress = card.progress_from + (card.progress_target - card.progress_from) *
                                             ease(phase(now, card.progress_start, 500), 0);
    if (day_tick(now))
        changed = 1;
    if (card.outro) {
        if (phase(now, card.clear_start,
                  card.pack->format == 1 ? num(card.anim, "fade_out_ms", 0, 0, 2000)
                                         : num("motion", "card_out_ms", 420, 0, 2000)) >= 1)
            card.outro = 0;
        return 1;
    }
    if (!shown)
        return changed;
    if (card.pack->format == 1) {
        if (phase(now, card.anim_start, num(card.anim, "fade_in_ms", 0, 0, 2000)) < 1)
            changed = 1;
        if (card.anim_count > 1 && num(card.anim, "fps", 0, 0, 60) > 0) {
            double elapsed = now - card.anim_start;
            if (flag(card.anim, "loop", 0) ||
                elapsed < card.anim_count / num(card.anim, "fps", 0, 0, 60))
                changed = 1;
        }
        return changed;
    }
    if (motion) {
        unsigned i;
        float in_ms = num("motion", "card_in_ms", 560, 0, 2000);
        if (phase(now, card.route_start,
                  in_ms * .32f + num("motion", "fade_ms", 420, 0, 2000) +
                      3 * num("motion", "stagger_ms", 70, 0, 300)) < 1 ||
            now < card.until ||
            phase(now, card.lane_start,
                  num("motion", "lane_ms", 440, 0, 2000) +
                      7 * num("motion", "stagger_ms", 70, 0, 300)) < 1 ||
            phase(now, card.geometry_start, num("motion", "draw_ms", 900, 0, 2000)) < 1)
            changed = 1;
        for (i = 0; i < 6; i++)
            if (phase(now, card.lines[i].changed,
                      fmaxf(num("motion", "fade_ms", 420, 0, 2000),
                            i == 0 ? num("motion", "roll_ms", 320, 0, 2000) : 0)) < 1)
                changed = 1;
        if (phase(now, card.text_layout_start, num("motion", "morph_ms", 720, 0, 2000)) < 1)
            changed = 1;
        if (flag("motion", "ambient", 1) && m->icon != ICON_ARRIVED) {
            float period = num("motion", "flow_period_ms", 6500, 0, 60000),
                  flow = num("motion", "flow_ms", 1500, 0, 5000),
                  breath = num("motion", "breath_m", 200, 0, 2000);
            int due = phase(now, card.progress_start, 500) < 1 ||
                      (period > 0 && flow > 0 &&
                       fmod((now - card.route_start) * 1000, fmaxf(period, flow + 500)) < flow) ||
                      ((card.live.valid & 1) && card.live.maneuver_m < breath);
            if (due && now - card.last_frame >= 1 / num("motion", "ambient_fps", 12, 1, 15))
                changed = 1;
        }
    }
    return changed;
}

/* Draw glass panel decoration. Parameters: width/height/time. No return. */
static void panel(float w, float h, double now) {
    float radius = num("panel", "radius", 18, 0, 100);
    int i;
    (void)now;
    color_t shadow = color("panel", "shadow", "#00000050");
    for (i = 4; i > 0; i--) {
        color_t c = shadow;
        c.a *= .07f;
        round_rect(-i, 2 - i, w + i * 2, h + i * 2, radius + i, c);
    }
    round_rect(0, 0, w, h, radius, color("panel", "border", "#FFFFFF34"));
    round_rect(1, 1, w - 2, h - 2, fmaxf(0, radius - 1), color("panel", "color", "#10363CD8"));
    float hh = fminf(h - 2, num("panel", "highlight_h", 36, 0, 480));
    if (hh > 0)
        round_rect(1, 1, w - 2, hh, fminf(radius, hh / 2),
                   color("panel", "highlight", "#FFFFFF18"));
}
/* Draw distance and unit on a shared baseline. Parameters: top-left/number
 * scale/maximum width/time. Returns nothing. */
static void distance_draw(float x, float y, float scale, float w, double now) {
    unsigned style = (unsigned)num("distance", "style", 0, 0, 7),
             unit_style = (unsigned)num("distance", "unit_style", 0, 0, 7);
    float us = scale * num("distance", "unit_scale", .62f, .1f, 2),
          uw = text_width(unit_style, card.lines[4].text, us);
    float nw = text_width(style, card.lines[0].text, scale), gap = *card.lines[4].text ? 5 : 0;
    if (nw + uw + gap > w) {
        float factor = w / (nw + uw + gap);
        scale *= factor;
        us *= factor;
        nw *= factor;
        uw *= factor;
        gap *= factor;
    }
    distance_number(style, x, y, scale, w - uw - gap, color("distance", "color", "#FFFFFFFF"), now);
    float baseline = card.pack->font.styles[style].baseline * scale -
                     card.pack->font.styles[unit_style].baseline * us;
    text_animated(4, unit_style, x + nw + gap, y + baseline, us, uw + .1f,
                  inherited_color("distance", "unit_color", "color", "#FFFFFFFF"), now);
}
/* Draw glass format 2, including split motion layout. Parameters: maneuver,
 * lane snapshot and monotonic time. No return value. */
static void glass_draw(const maneuver_state_t *m, const cr_lane_guidance_t *ls, double now) {
    int motion = flag("motion", "enable", 0), i;
    float inset = num("layout", "inset", 8, 0, 100), w = num("layout", "card_width", 264, 16, 720),
          pad = num("panel", "padding", 18, 0, 80);
    float placement = card.live.context >= 3 && card.live.context <= 6
                          ? card.pack->places[card.live.context - 3].scale
                          : 1;
    float intro =
        motion ? ease(phase(now, card.route_start, num("motion", "card_in_ms", 560, 0, 2000)), 1)
               : 1;
    float out =
        card.outro
            ? ease(phase(now, card.clear_start, num("motion", "card_out_ms", 420, 0, 2000)), 1)
            : 0;
    card.alpha = intro * (1 - out);
    card.scale = placement * (.97f + .03f * intro) * (1 - .03f * out);
    card.tx = inset;
    card.ty = inset + (1 - intro) * 10 + out * 6;
    unsigned ds = (unsigned)num("distance", "style", 0, 0, 7),
             as = (unsigned)num("action", "style", 1, 0, 7),
             ns = (unsigned)num("next", "style", 1, 0, 7),
             es = (unsigned)num("eta", "style", 1, 0, 7);
    float dscale = motion ? num("distance", "scale", .86f, .1f, 2) : 1,
          ascale = motion ? num("action", "scale", .82f, .1f, 2) : 1,
          nscale = num("next", "scale", .86f, .1f, 2), escale = num("eta", "scale", .62f, .1f, 2);
    float dh = motion ? card.pack->font.styles[ds].line_height * dscale
                      : num("distance", "height", 50, 0, 200),
          ah = motion ? card.pack->font.styles[as].line_height * ascale
                      : num("action", "height", 40, 0, 200);
    float nh = motion ? card.pack->font.styles[ns].line_height * nscale
                      : num("next", "height", 36, 0, 200),
          eh = card.pack->font.styles[es].line_height * escale;
    float laneh = flag("lanes", "show", 1) ? card.lane_height : 0;
    if (motion) {
        float hero = num("hero", "size", 96, 32, fminf(200, w / 2)),
              gap = num("hero", "gap", 14, 0, 60), textx = pad + hero + gap,
              textw = w - pad - textx;
        float heights[] = {*card.lines[0].text ? dh : 0, *card.lines[1].text ? ah : 0,
                           flag("next", "show", 1) && *card.lines[2].text ? nh : 0,
                           flag("eta", "show", 1) && (*card.lines[3].text || *card.lines[5].text) &&
                                   m->icon != ICON_ARRIVED
                               ? eh
                               : 0};
        float core = fmaxf(hero, dh + ah + (flag("next", "show", 1) ? nh : 0) +
                                     (flag("eta", "show", 1) ? eh : 0)),
              h = core + pad * 1.6f + laneh;
        h = fminf(h, (card.pack->height - inset * 2) / fmaxf(.2f, placement));
        panel(w, h, now);
        float cx = pad + hero / 2, cy = pad * .8f + core / 2,
              ringw = num("hero", "ring_width", 3, 0, 10);
        round_rect(cx - hero / 2, cy - hero / 2, hero, hero, hero / 2,
                   color("hero", "plate", "#FFFFFF18"));
        if (ringw > 0) {
            arc(cx, cy, hero / 2 - ringw, ringw, -1.5707963f, 4.712389f,
                color("hero", "ring_track", "#FFFFFF28"));
            if (flag("motion", "progress", 1))
                arc(cx, cy, hero / 2 - ringw, ringw, -1.5707963f,
                    -1.5707963f + 6.2831853f * card.progress, color("hero", "ring", "#3C8CFFFF"));
            float breath = num("motion", "breath_m", 200, 0, 2000);
            if (flag("motion", "ambient", 1) && (card.live.valid & 1) &&
                card.live.maneuver_m < breath && m->icon != ICON_ARRIVED) {
                color_t glow = color("hero", "glow", "#3C8CFF60");
                float period = num("motion", "breath_ms", 1800, 400, 6000) *
                               (.65f + .35f * unit(card.live.maneuver_m / fmaxf(1, breath)));
                glow.a *= .5f + .5f * sinf((now - card.route_start) * 6283.1853f / period);
                arc(cx, cy, hero / 2 + 1, ringw + 2, 0, 6.2831853f, glow);
            }
        }
        float size = hero * num("hero", "arrow", .64f, .3f, .9f),
              draw =
                  ease(phase(now, card.geometry_start, num("motion", "draw_ms", 900, 0, 2000)), 1);
        color_t route = color("hero", "color", "#3C8CFFFF"),
                dim = color("hero", "dim", val("hero", "color", "#3C8CFF66"));
        if (!*val("hero", "dim", "") && !*val("hero", "dim_night", "")) {
            dim = route;
            dim.a *= .4f;
        }
        glyph(m, cx - size / 2 + 1, cy - size / 2 + 2, size, num("hero", "width", 3.6f, 1.5f, 6),
              color("hero", "shadow", "#00000030"), dim, draw, 1, now);
        glyph(m, cx - size / 2, cy - size / 2, size, num("hero", "width", 3.6f, 1.5f, 6), route,
              dim, draw, 1, now);
        float flow = num("motion", "flow_ms", 1500, 0, 5000),
              period = num("motion", "flow_period_ms", 6500, 0, 60000);
        if (flag("motion", "ambient", 1) && period > 0 && flow > 0 && m->icon != ICON_ARRIVED &&
            draw == 1) {
            float t =
                (float)fmod((now - card.route_start) * 1000, fmaxf(period, flow + 500)) / flow;
            if (t < 1) {
                color_t sweep = color("hero", "sweep", "#FFFFFF80");
                sweep.a *= sinf(t * 3.14159265f);
                glyph(m, cx - size / 2, cy - size / 2, size,
                      num("hero", "width", 3.6f, 1.5f, 6) * .6f, sweep, (color_t){0, 0, 0, 0}, t, 1,
                      now);
            }
        }
        for (i = 0; i < 4; i++) {
            if (heights[i] <= 0)
                continue;
            float oldalpha = card.alpha, stagger = num("motion", "stagger_ms", 70, 0, 300) * i;
            card.alpha *= ease(phase(now,
                                     card.route_start +
                                         .32 * num("motion", "card_in_ms", 560, 0, 2000) / 1000 +
                                         stagger / 1000,
                                     num("motion", "fade_ms", 420, 0, 2000)),
                               1);
            if (card.outro)
                card.alpha *=
                    1 - ease(phase(now,
                                   card.clear_start +
                                       (3 - i) * num("motion", "stagger_ms", 70, 0, 300) / 1000,
                                   num("motion", "card_out_ms", 420, 0, 2000)),
                             1);
            if (i == 0)
                distance_draw(textx, card.text_y[i], dscale, textw, now);
            else if (i == 3 && *card.lines[5].text) {
                float left = text_width(es, card.lines[5].text, escale),
                      right = text_width(es, card.lines[3].text, escale);
                float fit = fminf(1, textw / fmaxf(1, left + right + 8));
                text_animated(5, es, textx, card.text_y[i], escale * fit, left * fit,
                              color("eta", "color", "#FFFFFFFF"), now);
                text_animated(3, es, textx + textw - right * fit, card.text_y[i], escale * fit,
                              right * fit + .1f, color("eta", "color", "#FFFFFFFF"), now);
            } else
                text_animated(i,
                              i == 1   ? as
                              : i == 2 ? ns
                                       : es,
                              textx, card.text_y[i],
                              i == 1   ? ascale
                              : i == 2 ? nscale
                                       : escale,
                              textw,
                              color(i == 1   ? "action"
                                    : i == 2 ? "next"
                                             : "eta",
                                    "color", "#FFFFFFFF"),
                              now);
            card.alpha = oldalpha;
        }
        if (laneh > 1) {
            rect(pad, h - laneh - 1, w - pad * 2, 1, color("panel", "border", "#FFFFFF34"));
            lanes_draw(ls, pad, h - laneh + 6, w - pad * 2, now);
        }
    } else {
        float next = flag("next", "show", 1) && *card.lines[2].text ? nh : 0,
              h = pad * 2 + laneh + dh + ah + next;
        h = fminf(h, (card.pack->height - inset * 2) / fmaxf(.2f, placement));
        panel(w, h, now);
        float y = pad;
        if (laneh > 1) {
            lanes_draw(ls, pad, y, w - pad * 2, now);
            y += laneh;
        }
        float icon = flag("icon", "show", 0) ? num("icon", "size", 60, 24, 120) : 0;
        distance_draw(pad, y, 1, w - pad * 2 - icon, now);
        y += dh;
        text_animated(1, as, pad, y, 1, w - pad * 2 - icon, color("action", "color", "#FFFFFFFF"),
                      now);
        y += ah;
        if (icon > 0) {
            color_t c = color("icon", "color", val("next", "color", "#FFFFFFFF")),
                    dim = color("icon", "dim", val("icon", "color", "#FFFFFF66"));
            if (!*val("icon", "dim", "") && !*val("icon", "dim_night", "")) {
                dim = c;
                dim.a *= .4f;
            }
            glyph(m, w - pad - icon, pad + laneh, icon, 2.8f, c, dim, 1, 0, now);
        }
        if (next > 0) {
            round_rect(1, h - next - pad * .5f, w - 2, next + pad * .5f,
                       num("panel", "radius", 18, 0, 100), color("panel", "strip", "#7E9CA6B8"));
            float icon = num("next", "icon", 22, 8, 80);
            maneuver_state_t strip = *m;
            if (card.live.valid & 16) {
                strip.icon = card.live.strip_icon;
                strip.direction = card.live.strip_direction;
                strip.exit_angle = card.live.strip_angle;
                strip.junction_angle_count = 0;
            }
            color_t c = color("next", "color", "#FFFFFFFF"), dim = c;
            dim.a *= .4f;
            glyph(&strip, pad, y, icon, 2.8f, c, dim, 1, 0, now);
            text_animated(2, ns, pad + icon + 8, y, nscale, w - pad * 2 - icon - 8, c, now);
        }
    }
}

/* Resolve format 1 maneuver artwork. Parameter: maneuver. Returns borrowed
 * animation section name in static storage, or empty for builtin fallback. */
static const char *animation_for(const maneuver_state_t *m) {
    static const char *tokens[] = {
        "",     "approach",   "turn",    "uturn",       "merge",
        "exit", "roundabout", "arrived", "lane_change", "roundabout_exit"};
    static char section[64];
    char key[64];
    const char *name = "", *token = m->icon >= 1 && m->icon <= 9 ? tokens[m->icon] : "";
    int direction = m->direction;
    if (!direction && m->icon == ICON_TURN)
        direction = m->exit_angle < 0 ? -1 : m->exit_angle > 0 ? 1 : 0;
    if (m->icon == 2 || m->icon == 4 || m->icon == 5 || m->icon == 8) {
        snprintf(key, sizeof(key), "%s.%s", token,
                 direction < 0   ? "left"
                 : direction > 0 ? "right"
                                 : "straight");
        name = val("icons", key, "");
    }
    if (!*name)
        name = val("icons", token, "");
    if (!*name)
        name = val("icons", "default", "");
    if (*name)
        snprintf(section, sizeof(section), "anim:%.58s", name);
    else
        section[0] = 0;
    return section;
}
/* Stream the current animation frame. Parameters: section and time. Returns 1
 * on success, 0 on failed IO/allocation; retains only one frame in GPU memory. */
static int animation_frame(const char *section, double now) {
    if (strcmp(card.anim, section)) {
        char path[1024];
        if (card.anim_file)
            fclose(card.anim_file);
        card.anim_file = NULL;
        render_rgi_texture_delete(card.anim_tex);
        card.anim_tex = 0;
        snprintf(card.anim, sizeof(card.anim), "%s", section);
        card.anim_start = now;
        card.anim_frame = -1;
        card.anim_w = (int)num(section, "frame_w", 0, 0, 2048);
        card.anim_h = (int)num(section, "frame_h", 0, 0, 2048);
        card.anim_count = (int)num(section, "frame_count", 0, 0, 600);
        if (!rgi_path(card.pack, val(section, "frames", ""), path, sizeof(path)) ||
            !(card.anim_file = fopen(path, "rb")))
            return 0;
    }
    if (!card.anim_file || card.anim_count < 1)
        return 0;
    float fps = num(section, "fps", 0, 0, 60);
    unsigned frame = fps > 0 ? (unsigned)fmax(0, (now - card.anim_start) * fps) : 0;
    if (flag(section, "loop", 0))
        frame %= card.anim_count;
    else if (frame >= (unsigned)card.anim_count)
        frame = card.anim_count - 1;
    if ((int)frame != card.anim_frame) {
        size_t bytes = (size_t)card.anim_w * card.anim_h * 4;
        unsigned char *data = (unsigned char *)malloc(bytes);
        int ok = 0;
        if (data && !fseek(card.anim_file, (long)(bytes * frame), SEEK_SET) &&
            fread(data, 1, bytes, card.anim_file) == bytes) {
            if (card.anim_tex) {
                render_rgi_texture_update(card.anim_tex, 0, 0, card.anim_w, card.anim_h, data);
                ok = 1;
            } else
                ok = (card.anim_tex = render_rgi_texture(card.anim_w, card.anim_h, data)) != 0;
        }
        free(data);
        if (!ok)
            return 0;
        card.anim_frame = (int)frame;
    }
    return 1;
}
/* Resolve one atlas glyph. Parameters: scalar and five-value output tuple.
 * Returns 1 for drawable coordinates; missing glyphs keep a default advance. */
static int atlas_glyph(uint32_t cp, float v[5]) {
    char key[8];
    const char *g;
    unsigned i, n;
    uint32_t code = cp;
    if (cp == 32)
        strcpy(key, "space");
    else if (cp < 128) {
        key[0] = (char)cp;
        key[1] = 0;
    } else {
        n = cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
        key[n] = 0;
        for (i = n - 1; i > 0; i--) {
            key[i] = (char)(0x80 | (code & 63));
            code >>= 6;
        }
        key[0] = (char)((n == 2 ? 0xc0 : n == 3 ? 0xe0 : 0xf0) | code);
    }
    g = rgi_get(&card.pack->metrics, "glyphs", key,
                rgi_get(&card.pack->metrics, "glyphs", ".notdef", ""));
    if (rgi_tuple(g, v, 5) != 5) {
        memset(v, 0, 5 * sizeof(*v));
        v[4] = rgi_num(&card.pack->metrics, "atlas", "cell_h", 28, 1, 255) * .5f;
        return 0;
    }
    if (v[0] < 0 || v[1] < 0 || v[2] < 0 || v[3] < 0 || v[4] < 0 || v[4] > 4096 ||
        v[0] + v[2] > card.atlas_w || v[1] + v[3] > card.atlas_h) {
        v[4] = 0;
        return 0;
    }
    return 1;
}
/* Measure format-1 text. Parameters: UTF-8 and scale. Returns advance pixels. */
static float atlas_width(const char *s, float scale) {
    float w = 0, v[5];
    uint32_t cp;
    while ((cp = utf8(&s))) {
        atlas_glyph(cp, v);
        w += v[4] * scale;
    }
    return w;
}
/* Draw bounded atlas text. Parameters: UTF-8, bounds/scale, ellipsis flag,
 * primary/unit colors and unit byte offset. Returns nothing. */
static void atlas_text(const char *text, float x, float y, float scale, float w, int ellipsis,
                       color_t c, color_t unit, const char *unit_start) {
    const char *s = text, *begin;
    float start = x, v[5], ellipsis_w = atlas_width("…", scale);
    uint32_t cp;
    int truncated = ellipsis && atlas_width(text, scale) > w;
    while (*s) {
        begin = s;
        cp = utf8(&s);
        int drawable = atlas_glyph(cp, v);
        float advance = v[4] * scale;
        if (x - start + advance + (truncated && *s ? ellipsis_w : 0) > w) {
            if (truncated && ellipsis_w > 0 && ellipsis_w <= w - (x - start))
                atlas_text("…", x, y, scale, ellipsis_w + .1f, 0, c, c, NULL);
            break;
        }
        if (drawable && card.atlas_tex)
            quad(card.atlas_tex, x, y, v[2] * scale, v[3] * scale, v[0] / card.atlas_w,
                 v[1] / card.atlas_h, (v[0] + v[2]) / card.atlas_w, (v[1] + v[3]) / card.atlas_h,
                 unit_start && begin >= unit_start ? unit : c);
        x += advance;
    }
}
/* Draw a numeric/road/lane field from the committed state. Parameters:
 * card-local width, lanes and time. Returns nothing; invalid values use --. */
static void fields_draw(float width, const cr_lane_guidance_t *ls, double now) {
    const char *fields[] = {"distance", "road_name", "remaining", "eta", "lane"};
    const char *sources[] = {"dist_maneuver", "maneuver_road", "dist_dest", "eta_clock",
                             "lane_guidance"};
    int i;
    for (i = 0; i < 5; i++) {
        char section[64], text[256] = "--", number[64], units[64];
        const char *unit_start = NULL;
        snprintf(section, sizeof(section), "field:%s", fields[i]);
        if (!flag(section, "show", 1) || strcasecmp(val(section, "draw", "bap"), "pack"))
            continue;
        float x = num(section, "x", 0, -328, 328), y = num(section, "y", 0, -180, 180),
              w = num(section, "w", width, 1, 328), scale = num(section, "size", 1, .1f, 8);
        color_t c = color(section, "color", val("style", "text_color", "#FFFFFFFF"));
        color_t unit = color(section, "unit_color",
                             val("style", "unit_color", val("style", "text_color", "#FFFFFFFF")));
        const char *source = val(section, "source", sources[i]),
                   *format = val(section, "format", i == 3 ? "clock_hm" : "metric_distance");
        const char *align = val(section, "align", "left");
        if (!strcasecmp(source, "lane_guidance")) {
            if (ls->count && ls->complete && ls->showing) {
                float step = w / ls->count, size = fminf(step * .8f, num(section, "h", 28, 1, 180));
                unsigned lane;
                for (lane = 0; lane < ls->count && lane < CR_LANE_CAPACITY; lane++) {
                    const cr_lane_record_t *record = &ls->lanes[lane];
                    if (record->position == 65535 || record->status == 255)
                        continue;
                    maneuver_state_t m = {0};
                    m.icon = ICON_TURN;
                    m.exit_angle =
                        record->primary > -1000 && record->primary < 1000 ? record->primary : 0;
                    color_t tint =
                        record->status == 2 ? c : color(section, "dim_color", "#FFFFFF55");
                    glyph(&m, x + lane * step + (step - size) / 2, y, size, 2.8f, tint, tint, 1, 0,
                          now);
                }
            }
            continue;
        }
        int valid = 0;
        uint32_t value = 0;
        if (!strcasecmp(source, "dist_maneuver")) {
            valid = card.live.valid & 1;
            value = card.live.maneuver_m;
        } else if (!strcasecmp(source, "dist_dest")) {
            valid = card.live.valid & 2;
            value = card.live.dest_m;
        } else if (!strcasecmp(source, "eta_clock")) {
            valid = card.live.valid & 4;
            value = card.live.eta;
        } else if (!strcasecmp(source, "time_remaining")) {
            valid = card.live.valid & 8;
            value = card.live.remaining_s;
        } else if (!strcasecmp(source, "maneuver_road") || !strcasecmp(source, "current_road"))
            snprintf(text, sizeof(text), "%s", card.live.text[1]);
        if (valid && value != 0xffffffffu) {
            if (!strcasecmp(format, "clock_hm")) {
                if (value < 1440)
                    snprintf(text, sizeof(text), "%02lu:%02lu", (unsigned long)value / 60,
                             (unsigned long)value % 60);
            } else if (!strcasecmp(format, "duration_hm")) {
                if (value >= 3600)
                    snprintf(text, sizeof(text), "%luh %lumin", (unsigned long)value / 3600,
                             (unsigned long)value % 3600 / 60);
                else
                    snprintf(text, sizeof(text), "%lumin", (unsigned long)value / 60);
            } else if (!strcasecmp(format, "raw"))
                snprintf(text, sizeof(text), "%lu", (unsigned long)value);
            else {
                int imperial = !strcasecmp(format, "imperial_distance") ||
                               !strcasecmp(val("style", "units", "metric"), "imperial");
                distance_text(value, imperial, number, sizeof(number), units, sizeof(units));
                const char *label = val(section, value < 1000 ? "unit_near" : "unit_far",
                                        imperial       ? units
                                        : value < 1000 ? "m"
                                                       : "km");
                snprintf(text, sizeof(text), "%s %s", number, label);
                unit_start = text + strlen(number) + 1;
            }
        }
        float actual = fminf(w, atlas_width(text, scale));
        if (!strcasecmp(align, "right"))
            x -= actual;
        else if (!strcasecmp(align, "center"))
            x -= actual / 2;
        card.clip_text = 1;
        card.clip_top = y;
        card.clip_bottom = y + num(section, "h", 180 - y, 1, 180);
        atlas_text(text, x, y, scale, w, !strcasecmp(val(section, "overflow", "clip"), "ellipsis"),
                   c, unit, unit_start);
        card.clip_text = 0;
    }
}
int rgi_card_draw(const maneuver_state_t *m, const cr_lane_guidance_t *ls, double now) {
    rgi_pack_t *p = card.pack;
    if (!p || !p->loaded)
        return p && p->hidden;
    if (!card.visible && !card.outro)
        return 1;
    cr_rect_t clip = {0, 0, 328, 181};
    if (p->format == 1)
        render_get_visible_area(&clip, NULL);
    render_begin_overlay(clip);
    card.alpha = card.scale = 1;
    card.tx = card.ty = 0;
    card.last_frame = now;
    if (p->format == 2) {
        glass_draw(card.outro ? &card.current : m, card.outro ? &card.lanes : ls, now);
        render_end_overlay();
        return 1;
    }
    const char *section = animation_for(card.outro ? &card.current : m);
    if (!*section || !animation_frame(section, now)) {
        render_end_overlay();
        return p->hidden;
    }
    char anchor[64];
    float box[4] = {59, 0, 210, 180};
    const char *position = val("card", "position", "top");
    if (!strcasecmp(position, "custom"))
        strcpy(anchor, "custom");
    else
        snprintf(anchor, sizeof(anchor), "anchor_%.50s", position);
    float parsed[4];
    if (rgi_tuple(val("card", anchor, ""), parsed, 4) == 4) {
        int i;
        for (i = 0; i < 4; i++)
            box[i] = parsed[i];
    }
    card.tx = fminf(328, fmaxf(0, box[0]));
    card.ty = fminf(180, fmaxf(0, box[1]));
    card.scale = num("card", "scale", 1, .1f, 8);
    card.alpha = num("card", "opacity", 1, 0, 1) * (card.outro ? 1 : render_get_global_alpha());
    card.alpha *= phase(now, card.anim_start, num(section, "fade_in_ms", 0, 0, 2000));
    if (card.outro)
        card.alpha *= 1 - phase(now, card.clear_start, num(section, "fade_out_ms", 0, 0, 2000));
    float x = num(section, "x", 0, -328, 328), y = num(section, "y", 0, -180, 180),
          w = num(section, "w", card.anim_w, 1, 328), h = num(section, "h", card.anim_h, 1, 180);
    quad(card.anim_tex, x, y, w, h, 0, 0, 1, 1, (color_t){1, 1, 1, 1});
    fields_draw(box[2], ls, now);
    render_end_overlay();
    return 1;
}
