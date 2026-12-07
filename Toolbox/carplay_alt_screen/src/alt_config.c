#include "alt_config.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

uint32_t alt_config_div(uint32_t numerator, uint32_t denominator) {
    uint32_t result = 0, bit = 1;
    if (!denominator)
        return 0;
    while (denominator <= (numerator >> 1) && !(denominator & 0x80000000u)) {
        denominator <<= 1;
        bit <<= 1;
    }
    while (bit) {
        if (numerator >= denominator) {
            numerator -= denominator;
            result |= bit;
        }
        denominator >>= 1;
        bit >>= 1;
    }
    return result;
}

/* Trim ASCII whitespace in mutable s; returns its first non-space character. */
static char *config_trim(char *s) {
    char *end;
    while (*s && (unsigned char)*s <= 32u)
        ++s;
    end = s + strlen(s);
    while (end > s && (unsigned char)end[-1] <= 32u)
        --end;
    *end = 0;
    return s;
}

/* Load a single EOF-terminated HMI transaction. Parameters and result follow
 * alt_hmi_load in the public header; failed transactions never mutate out. */
int alt_hmi_load(const char *path, struct alt_hmi_snapshot *out) {
    struct alt_hmi_snapshot candidate;
    char data[16385], *line, *next, *eq, *key, *value, *end;
    size_t count;
    int complete = 0, have_view = 0, have_layout = 0, have_dx = 0, have_dy = 0;
    FILE *file;
    if (!out)
        return 0;
    file = fopen(path && *path ? path : "/tmp/mmi-mirror-hmi.state", "rb");
    if (!file)
        return 0;
    count = fread(data, 1, sizeof(data), file);
    if (ferror(file) || count == sizeof(data) || memchr(data, 0, count)) {
        fclose(file);
        return 0;
    }
    fclose(file);
    data[count] = 0;
    memset(&candidate, 0, sizeof(candidate));
    for (line = data; line; line = next) {
        next = strchr(line, '\n');
        if (next)
            *next++ = 0;
        key = config_trim(line);
        if (!*key)
            continue;
        complete = !strcmp(key, "eof=1");
        eq = strchr(key, '=');
        if (!eq)
            continue;
        *eq = 0;
        value = eq + 1;
        if (!strcmp(key, "view")) {
            if (strlen(value) >= sizeof(candidate.view))
                return 0;
            memcpy(candidate.view, value, strlen(value) + 1);
            have_view = !strcmp(value, "FULL") || !strcmp(value, "SMALL");
        } else if (!strcmp(key, "layout_name")) {
            if (!*value || strlen(value) >= sizeof(candidate.layout))
                return 0;
            memcpy(candidate.layout, value, strlen(value) + 1);
            have_layout = 1;
        } else if (!strcmp(key, "small_stage_dx") || !strcmp(key, "small_stage_dy")) {
            long offset = strtol(value, &end, 10);
            if (end == value || *end || offset < -8192 || offset > 8192)
                return 0;
            if (!strcmp(key, "small_stage_dx")) {
                candidate.small_dx = (int)offset;
                have_dx = 1;
            } else {
                candidate.small_dy = (int)offset;
                have_dy = 1;
            }
        }
    }
    if (!complete || !have_view || !have_layout)
        return 0;
    if (strstr(candidate.layout, "LayoutMIB2HighB9Sport")) {
        if (!have_dx)
            candidate.small_dx = -476;
        if (!have_dy)
            candidate.small_dy = 0;
    }
    *out = candidate;
    return 1;
}

/* Resolve targets without IO so both decisions use the same HMI generation.
 * Parameters and return value follow alt_hmi_targets in the public header. */
void alt_hmi_targets(const struct alt_hmi_snapshot *s, int enabled, unsigned position, int *view,
                     int *card) {
    int target = -1, mode = 0;
    if (s && (strstr(s->layout, "LayoutMIB2HighB9") || strstr(s->layout, "LayoutMIB2HighQ7"))) {
        if (!strcmp(s->view, "FULL")) {
            target = 0;
            if (enabled)
                mode = position == 2 ? 2 : position == 1 ? 3 : 1;
        } else if (!strcmp(s->view, "SMALL"))
            target = 1;
    }
    if (view)
        *view = target;
    if (card)
        *card = mode;
}

/* Compare ASCII strings a/b ignoring case; returns one on equality. */
static int config_equal(const char *a, const char *b) {
    unsigned x, y;
    do {
        x = (unsigned char)*a++;
        y = (unsigned char)*b++;
        if (x >= 'A' && x <= 'Z')
            x += 'a' - 'A';
        if (y >= 'A' && y <= 'Z')
            y += 'a' - 'A';
        if (x != y)
            return 0;
    } while (x);
    return 1;
}

/* Parse unsigned decimal text at s, updating end; returns one if bounded and
 * nonempty, placing its value in out. No signs or implicit base conversion. */
static int config_number(const char *s, const char **end, uint32_t *out) {
    uint32_t value = 0;
    const char *begin = s;
    while (*s >= '0' && *s <= '9') {
        uint32_t digit = (uint32_t)(*s++ - '0');
        if (value > 429496729u || (value == 429496729u && digit > 5u))
            return 0;
        value = value * 10u + digit;
    }
    if (s == begin)
        return 0;
    *end = s;
    *out = value;
    return 1;
}

/* Parse positive WxH text s into w/h; returns one only on full consumption. */
static int config_size(const char *s, uint32_t *w, uint32_t *h) {
    const char *end;
    if (!config_number(s, &end, w) || *end != 'x')
        return 0;
    if (!config_number(end + 1, &end, h) || *end)
        return 0;
    return *w && *h && *w <= 8192u && *h <= 8192u;
}

/* Parse one bounded state file dir/name into cfg. screen selects the module.
 * Returns one and commits only if the last nonblank record is eof=1. */
static int config_load_state(const char *dir, const char *name,
                             struct alt_second_screen_config *cfg, int screen) {
    char path[512], *data, *line, *next, *key, *value, *eq;
    long length;
    size_t count;
    int complete = 0;
    uint32_t w, h;
    const char *end;
    FILE *f;
    struct alt_second_screen_config candidate = *cfg;
    if (strlen(dir) + strlen(name) + 2u > sizeof(path))
        return 0;
    snprintf(path, sizeof(path), "%s/%s", dir, name);
    f = fopen(path, "rb");
    if (!f)
        return 0;
    if (fseek(f, 0, SEEK_END) || (length = ftell(f)) <= 0 || length > 65536L ||
        fseek(f, 0, SEEK_SET)) {
        fclose(f);
        return 0;
    }
    data = (char *)malloc((size_t)length + 1u);
    if (!data) {
        fclose(f);
        return 0;
    }
    count = fread(data, 1, (size_t)length, f);
    fclose(f);
    if (count != (size_t)length || memchr(data, 0, count)) {
        free(data);
        return 0;
    }
    data[count] = 0;
    for (line = data; line; line = next) {
        next = strchr(line, '\n');
        if (next)
            *next++ = 0;
        key = config_trim(line);
        if (!*key)
            continue;
        complete = 0;
        eq = strchr(key, '=');
        if (!eq)
            continue;
        *eq = 0;
        key = config_trim(key);
        value = config_trim(eq + 1);
        if (config_equal(key, "eof")) {
            complete = config_equal(value, "1");
            continue;
        }
        if (!screen) {
            if (config_equal(key, "enable")) {
                if (config_equal(value, "true") || config_equal(value, "on") ||
                    config_equal(value, "yes") || config_equal(value, "1"))
                    candidate.card_enabled = 1;
                else if (config_equal(value, "false") || config_equal(value, "off") ||
                         config_equal(value, "no") || config_equal(value, "0"))
                    candidate.card_enabled = 0;
            } else if (config_equal(key, "position")) {
                candidate.card_position = config_equal(value, "right") ? 1u
                                          : config_equal(value, "top") ? 2u
                                                                       : 0u;
            }
        } else if (config_equal(key, "resolution") && config_size(value, &w, &h)) {
            candidate.width = w;
            candidate.height = h;
        } else if (config_equal(key, "physical_size") && config_size(value, &w, &h)) {
            candidate.physical_width = w;
            candidate.physical_height = h;
        } else if (config_equal(key, "fps") && config_number(value, &end, &w) && !*end) {
            candidate.fps = w < 5u ? 5u : w > 60u ? 60u : w;
        }
    }
    free(data);
    if (complete)
        *cfg = candidate;
    return complete;
}

unsigned alt_second_screen_load(const char *dir, struct alt_second_screen_config *cfg) {
    unsigned present = 0;
    if (!cfg)
        return 0;
    cfg->card_enabled = 1;
    cfg->card_position = 0;
    cfg->width = 1440;
    cfg->height = 455;
    cfg->fps = 30;
    cfg->physical_width = 200;
    cfg->physical_height = 75;
    if (!dir || !*dir)
        dir = getenv("ALT111_STATE_DIR");
    if (!dir || !*dir)
        dir = "/mnt/app/root/carplay-altscreen/state";
    if (config_load_state(dir, "card.conf", cfg, 0))
        present |= 1u;
    if (config_load_state(dir, "screen.conf", cfg, 1))
        present |= 2u;
    return present;
}

int alt_config_canvas(const struct alt_second_screen_config *cfg, uint32_t w, uint32_t h,
                      uint32_t *out_w, uint32_t *out_h) {
    uint32_t request = cfg ? cfg->width : 1440u, scale, cw, ch;
    int result = 1;
    if (out_w)
        *out_w = w;
    if (out_h)
        *out_h = h;
    if (!w || !h || w > 8192u || h > 8192u || !request || request == 1440u)
        return 0;
    scale = request > 8192u ? 8192u : request;
    for (;;) {
        cw = alt_config_div(w * scale + 1440u, 2880u) * 2u;
        ch = alt_config_div(h * scale + 1440u, 2880u) * 2u;
        if (scale <= 1440u ||
            (cw <= 4096u && ch <= 4096u && cw * (ch + ((ch + 1u) >> 1)) <= 0x200000u))
            break;
        scale = scale > 1448u ? scale - 8u : 1440u;
        result = 2;
    }
    if (scale == 1440u)
        return 2;
    if (cw < 320u || ch < 2u)
        return 3;
    if (out_w)
        *out_w = cw;
    if (out_h)
        *out_h = ch;
    return result;
}
