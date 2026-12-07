/* Host-only regression/replay harness. Includes card internals to verify
 * state transitions; graphics calls are recorded without claiming GPU proof. */
#include "rgi_card.c"
#include <assert.h>
#include <errno.h>
#include <sys/stat.h>
typedef struct {
    int w, h;
    unsigned char *data;
} texture_t;
static texture_t textures[32];
static unsigned tex_count;
static FILE *commands;
static char output_dir[1024];
/* Record synthetic GL upload. Parameters: dimensions/optional RGBA. Returns ID. */
unsigned render_rgi_texture(int w, int h, const unsigned char *rgba) {
    assert(tex_count + 1 < 32);
    unsigned id = ++tex_count;
    textures[id].w = w;
    textures[id].h = h;
    textures[id].data = calloc((size_t)w * h, 4);
    assert(textures[id].data);
    if (rgba)
        memcpy(textures[id].data, rgba, (size_t)w * h * 4);
    return id;
}
/* Mark deletion without freeing until replay assets are saved. Parameter: GL
 * ID. Returns nothing; test teardown frees every texture. */
void render_rgi_texture_delete(unsigned id) { (void)id; }
/* Copy texture update. Parameters: ID/rectangle/pixels. Returns nothing. */
void render_rgi_texture_update(unsigned id, int x, int y, int w, int h, const unsigned char *rgba) {
    assert(id && id <= tex_count && x >= 0 && y >= 0 && x + w <= textures[id].w &&
           y + h <= textures[id].h);
    int i;
    for (i = 0; i < h; i++)
        memcpy(textures[id].data + ((y + i) * textures[id].w + x) * 4, rgba + i * w * 4,
               (size_t)w * 4);
}
/* Record source-pixel sprite. Parameters match render.h. Returns nothing. */
void render_rgi_quad(unsigned tex, float x, float y, float w, float h, float u0, float v0, float u1,
                     float v1, float r, float g, float b, float a, int cw, int ch) {
    assert(isfinite(x) && isfinite(y) && isfinite(a) && cw > 0 && ch > 0);
    if (commands)
        fprintf(commands, "{\"quad\":[%u,%g,%g,%g,%g,%g,%g,%g,%g,%g,%g,%g,%g]}\n", tex, x, y, w, h,
                u0, v0, u1, v1, r, g, b, a);
}
/* Record mesh triangles. Parameters: normalized source positions/count/offset/
 * color. Returns nothing; the replay converts 328x181 back to the card size. */
void render_overlay_mesh(const float *xy, int count, float x, float y, float r, float g, float b,
                         float a) {
    int i;
    (void)x;
    (void)y;
    assert(count % 3 == 0);
    if (!commands)
        return;
    fprintf(commands, "{\"mesh\":[%g,%g,%g,%g],\"xy\":[", r, g, b, a);
    for (i = 0; i < count * 2; i++)
        fprintf(commands, "%s%g", i ? "," : "", xy[i]);
    fprintf(commands, "]}\n");
}
/* Provide mock visibility. Parameters: optional rectangles. Returns nothing. */
void render_get_visible_area(cr_rect_t *a, cr_rect_t *b) {
    cr_rect_t v = {0, 0, 328, 181};
    if (a)
        *a = v;
    if (b)
        *b = v;
}
/* Overlay hooks in the graphics recorder. Parameters: clip for begin; none
 * for end/alpha. Returns nothing, or fixed alpha 1. */
void render_begin_overlay(cr_rect_t clip) { (void)clip; }
void render_end_overlay(void) {}
float render_get_global_alpha(void) { return 1; }
/* Save one frame's draw operations. Parameters: name/maneuver/lanes/time.
 * Returns nothing; asserts all drawing is consumed by the custom pack. */
static void frame(const char *name, maneuver_state_t *m, cr_lane_guidance_t *lanes, double now) {
    char path[1200];
    snprintf(path, sizeof(path), "%s/%s.jsonl", output_dir, name);
    commands = fopen(path, "w");
    assert(commands);
    fprintf(commands, "{\"canvas\":[%d,%d]}\n", card.pack->width, card.pack->height);
    assert(rgi_card_draw(m, lanes, now));
    fclose(commands);
    commands = NULL;
}
/* Exercise packet boundaries and ordered text publication. No parameters or
 * return; assertions distinguish staged bytes from committed visible text. */
static void packet_tests(void) {
    rgi_live_t live = {0};
    cr_cmd_t cmd = {0};
    cmd.cmd = CMD_RGI_TEXT;
    cmd.payload[0] = 3;
    cmd.payload[2] = 5;
    cmd.payload[5] = 2;
    memcpy(cmd.payload + 6, "AB", 2);
    assert(!rgi_live_receive(&live, &cmd) && !*live.text[0]);
    cmd.payload[4] = 3;
    cmd.payload[5] = 2;
    assert(!rgi_live_receive(&live, &cmd) && !live.active[0]);
    cmd.payload[4] = 0;
    assert(!rgi_live_receive(&live, &cmd));
    cmd.payload[4] = 2;
    cmd.payload[5] = 3;
    memcpy(cmd.payload + 6, "CDE", 3);
    assert(rgi_live_receive(&live, &cmd) && !strcmp(live.text[0], "ABCDE"));
    cmd.payload[2] = 192;
    cmd.payload[4] = 0;
    assert(!rgi_live_receive(&live, &cmd) && !strcmp(live.text[0], "ABCDE"));
    memset(cmd.payload, 0, 46);
    cmd.payload[0] = 3;
    assert(rgi_live_receive(&live, &cmd) && !*live.text[0]);
    cmd.cmd = CMD_RGI_FIELDS;
    cmd.payload[0] = 0x12;
    cmd.payload[1] = 0x34;
    cmd.payload[2] = 0x56;
    cmd.payload[3] = 0x78;
    cmd.payload[14] = 5;
    cmd.payload[15] = 1;
    cmd.payload[18] = 0xff;
    cmd.payload[19] = 0xa6;
    assert(rgi_live_receive(&live, &cmd) && live.maneuver_m == 0x12345678 && live.context == 5 &&
           live.strip_angle == -90);
}

/* Update a test manifest entry. Parameters: pack, section/key/value. Returns
 * nothing; assertions keep the fixture within production parser capacity. */
static void setting(rgi_pack_t *p, const char *section, const char *key, const char *value) {
    unsigned i;
    for (i = 0; i < p->ini.count; i++)
        if (!strcmp(p->ini.entries[i].section, section) && !strcmp(p->ini.entries[i].key, key))
            break;
    assert(i < RGI_ENTRY_MAX);
    if (i == p->ini.count)
        p->ini.count++;
    snprintf(p->ini.entries[i].section, 64, "%s", section);
    snprintf(p->ini.entries[i].key, 64, "%s", key);
    snprintf(p->ini.entries[i].value, 256, "%s", value);
}

/* Check rejected resources, bounded UTF-8/packet decoding and snap geometry.
 * Parameter: writable fixture root. Returns nothing; ASan/UBSan stay enabled. */
static void malformed_tests(const char *root) {
    const char *names[] = {"bad-magic.font", "truncated.font", "bad-offset.font",
                           "header-index.font", "header-glyph.font"};
    char path[1200];
    unsigned i, j;
    uint32_t scalar, seed = 12345;
    for (i = 0; i < sizeof(names) / sizeof(names[0]); i++) {
        rgi_font_t font = {0};
        snprintf(path, sizeof(path), "%s/%s", root, names[i]);
        assert(!rgi_font_open(&font, path) && !font.file && !font.count);
    }
    assert(rgi_utf8("\xe4\xb8\xad", &scalar) == 3 && scalar == 0x4e2d);
    assert(rgi_utf8("\xf0\x80\x80\x80", &scalar) == 1 && scalar == 0xfffd);
    assert(rgi_utf8("\xed\xa0\x80", &scalar) == 1 && scalar == 0xfffd);
    assert(rgi_utf8("\xe4", &scalar) == 1 && scalar == 0xfffd);
    float tuple[4];
    assert(rgi_tuple("nan,1", tuple, 4) == -1);
    assert(rgi_tuple("1e100,1", tuple, 4) == -1);
    assert(rgi_tuple("1,2,", tuple, 4) == -1);
    snprintf(path, sizeof(path), "%s/tolerant.ini", root);
    FILE *ini_file = fopen(path, "w");
    assert(ini_file);
    fputs("[pack]\nid=valid\n[broken\nignored\n[pack]\n", ini_file);
    for (i = 0; i < 1100; ++i)
        fputc('x', ini_file);
    fputs("\nformat=2\n", ini_file);
    fclose(ini_file);
    rgi_ini_t ini = {0};
    assert(rgi_ini_read(&ini, path));
    assert(!strcmp(rgi_get(&ini, "pack", "id", ""), "valid"));
    assert(!strcmp(rgi_get(&ini, "pack", "format", ""), "2"));
    rgi_ini_free(&ini);
    snprintf(path, sizeof(path), "%s/overflow-pack", root);
    assert(!mkdir(path, 0700) || errno == EEXIST);
    snprintf(path, sizeof(path), "%s/overflow-pack/frames.rgba", root);
    ini_file = fopen(path, "w");
    assert(ini_file);
    fclose(ini_file);
    snprintf(path, sizeof(path), "%s/overflow-pack/manifest.ini", root);
    ini_file = fopen(path, "w");
    assert(ini_file);
    fputs("[pack]\nid=overflow\nformat=1\nfallback=hidden\n[icons]\ndefault=demo\n"
          "[anim:demo]\nframes=frames.rgba\nframe_w=2048\nframe_h=2048\nframe_count=256\n",
          ini_file);
    fclose(ini_file);
    snprintf(path, sizeof(path), "%s/overflow-pack", root);
    rgi_pack_t bad_pack = {0};
    assert(!rgi_pack_load(&bad_pack, path) && bad_pack.hidden);
    assert(rgi_card_init(&bad_pack));
    maneuver_state_t no_maneuver = {0};
    cr_lane_guidance_t no_lanes = {0};
    assert(rgi_card_draw(&no_maneuver, &no_lanes, 0));
    rgi_card_shutdown();
    rgi_pack_free(&bad_pack);
    rgi_live_t live = {0};
    cr_cmd_t command = {0};
    command.cmd = CMD_RGI_TEXT;
    for (i = 0; i < 10000; i++) {
        for (j = 0; j < 46; j++) {
            seed = seed * 1664525u + 1013904223u;
            command.payload[j] = (uint8_t)(seed >> 24);
        }
        rgi_live_receive(&live, &command);
    }
    maneuver_state_t m = {0};
    float a[128], b[128];
    m.icon = ICON_ROUNDABOUT;
    m.exit_angle = 100;
    m.junction_angle_count = 1;
    m.junction_angles[0] = 90;
    glyph_path(&m, a);
    m.exit_angle = 90;
    glyph_path(&m, b);
    for (i = 0; i < 128; i++)
        assert(fabsf(a[i] - b[i]) < .0001f);
    m.exit_angle = 100;
    m.bap_geometry = 1;
    glyph_path(&m, b);
    assert(memcmp(a, b, sizeof(a)));
    rgi_pack_t rejected = {0};
    uint8_t layout[46];
    snprintf(path, sizeof(path), "%s/selected.conf", root);
    FILE *file = fopen(path, "w");
    assert(file);
    fprintf(file, "mode=pack_glass\npack=%s/missing\neof=1\n", root);
    fclose(file);
    setenv("ALT111_RGI_STATE", path, 1);
    assert(!rgi_pack_selected(&rejected));
    rgi_pack_layout(&rejected, layout);
    assert(layout[25] == 3 && layout[0] == 0);
    rgi_pack_free(&rejected);
    file = fopen(path, "a");
    assert(file);
    fputs("mode=off\n", file);
    fclose(file);
    assert(!rgi_pack_selected(&rejected) && !rejected.rejected);
    unsetenv("ALT111_RGI_STATE");
}

/* Replay format-1 raw animation, field atlas, EOF selection and clear fade.
 * Parameter: fixture root. Returns nothing after checking frame/alpha states. */
static void format1_tests(const char *root) {
    rgi_pack_t p = {0};
    char path[1200];
    snprintf(path, sizeof(path), "%s/format1", root);
    assert(rgi_pack_load(&p, path) && p.format == 1);
    assert(rgi_card_init(&p));
    maneuver_state_t m = {0};
    m.icon = ICON_TURN;
    m.direction = 1;
    m.exit_angle = 90;
    cr_lane_guidance_t lanes = {0};
    lanes.showing = lanes.complete = 1;
    lanes.count = 2;
    lanes.lanes[0].status = 1;
    lanes.lanes[1].status = 2;
    lanes.lanes[1].primary = 90;
    card.live.context = 3;
    card.live.valid = 5;
    card.live.maneuver_m = 1250;
    card.live.eta = 9 * 60 + 30;
    rgi_card_tick(&m, &lanes, 1, 60);
    frame("format1-first", &m, &lanes, 60);
    assert(card.anim_frame == 0);
    rgi_card_tick(&m, &lanes, 1, 61.2);
    frame("format1-last", &m, &lanes, 61.2);
    assert(card.anim_frame == 1);
    rgi_card_clear(62, 0);
    assert(rgi_card_outro());
    rgi_card_tick(&m, &lanes, 0, 62.1);
    frame("format1-outro", &m, &lanes, 62.1);
    assert(card.alpha > .49f && card.alpha < .51f);
    rgi_card_tick(&m, &lanes, 0, 62.3);
    assert(!rgi_card_outro());
    rgi_card_shutdown();
    rgi_pack_free(&p);
}
/* Run parser/font/state/graphics regressions. Parameters: fixture pack and
 * writable output directory. Returns 0 when every assertion passes. */
int main(int argc, char **argv) {
    assert(argc == 3);
    snprintf(output_dir, sizeof(output_dir), "%s", argv[2]);
    packet_tests();
    malformed_tests(argv[2]);
    rgi_pack_t pack = {0};
    assert(rgi_pack_load(&pack, argv[1]));
    assert(pack.format == 2 && pack.font.count == 2);
    uint8_t layout[46];
    rgi_pack_layout(&pack, layout);
    assert(layout[0] == 2 && layout[25] == 2 && layout[5] == 1 && layout[20] == 3);
    assert(rgi_pack_context(&pack, 3) && rgi_pack_context(&pack, 5) && !rgi_pack_context(&pack, 6));
    const rgi_glyph_t *g = rgi_font_find(&pack.font, 0, '8');
    assert(g && g->w && g->advance);
    char path[1024];
    assert(!rgi_path(&pack, "../outside", path, sizeof(path)));
    assert(!rgi_path(&pack, "/absolute", path, sizeof(path)));
    assert(rgi_path(&pack, "font.rgifont", path, sizeof(path)));
    assert(rgi_card_init(&pack));
    maneuver_state_t man = {0};
    man.icon = ICON_TURN;
    man.exit_angle = 90;
    man.direction = 1;
    cr_lane_guidance_t lanes = {0};
    card.live.context = 3;
    card.live.valid = 15;
    card.live.maneuver_m = 350;
    card.live.dest_m = 12300;
    card.live.eta = 19 * 60 + 41;
    card.live.remaining_s = 720;
    strcpy(card.live.text[0], "右转进入天府大道");
    strcpy(card.live.text[1], "天府大道");
    assert(rgi_card_tick(&man, &lanes, 1, 10));
    rgi_card_tick(&man, &lanes, 1, 12);
    frame("motion-day", &man, &lanes, 12);
    assert(!*card.lines[2].text);
    assert(!rgi_card_tick(&man, &lanes, 1, 12.1));
    char number[64], units[64];
    distance_text(1000, 0, number, sizeof(number), units, sizeof(units));
    assert(!strcmp(number, "1"));
    distance_text(1050, 0, number, sizeof(number), units, sizeof(units));
    assert(!strcmp(number, "1.1"));
    card.live.maneuver_m = 349;
    rgi_card_tick(&man, &lanes, 1, 12.2);
    frame("distance-roll", &man, &lanes, 12.36);
    assert(!card.clip_text);
    setting(&pack, "eta", "remaining", "true");
    rgi_card_tick(&man, &lanes, 1, 12.5);
    assert(!strcmp(card.lines[5].text, "12.3公里"));
    day_receive(1, 13);
    day_tick(13);
    assert(card.look == 0);
    day_receive(2, 14);
    day_tick(15.49);
    assert(card.day_target == 0);
    day_tick(15.5);
    assert(card.day_target == 1);
    day_tick(16.1);
    assert(card.look == 1);
    frame("motion-night", &man, &lanes, 16.1);
    man.icon = ICON_ROUNDABOUT;
    man.exit_angle = 105;
    man.junction_angle_count = 3;
    man.junction_angles[0] = -80;
    man.junction_angles[1] = 0;
    man.junction_angles[2] = 105;
    lanes.showing = lanes.complete = 1;
    lanes.count = 3;
    for (int i = 0; i < 3; i++) {
        lanes.lanes[i].position = i;
        lanes.lanes[i].status = i == 1 ? 2 : 1;
        lanes.lanes[i].angle_count = 1;
        lanes.lanes[i].angles[0] = i == 0 ? -90 : 0;
    }
    strcpy(card.live.text[0], "进入环岛");
    assert(rgi_card_tick(&man, &lanes, 1, 17));
    rgi_card_tick(&man, &lanes, 1, 19);
    frame("roundabout-lanes", &man, &lanes, 19);
    rgi_card_clear(20, 0);
    maneuver_state_t blank = {0};
    assert(rgi_card_tick(&blank, &lanes, 0, 20.2));
    assert(card.current.icon == ICON_ROUNDABOUT && rgi_card_outro());
    frame("clear-half", &blank, &lanes, 20.2);
    assert(rgi_card_tick(&blank, &lanes, 0, 20.5) && !rgi_card_outro());
    frame("cleared", &blank, &lanes, 20.5);
    card.live.context = 6;
    assert(!rgi_pack_context(&pack, 6));
    rgi_card_tick(&man, &lanes, 1, 22);
    frame("hidden", &man, &lanes, 22);
    card.live.context = 3;
    for (int icon = 1; icon <= 9; icon++) {
        char name[64];
        snprintf(name, sizeof(name), "glyph-%d", icon);
        man.icon = icon;
        rgi_card_tick(&man, &lanes, 1, 25 + icon * 3);
        rgi_card_tick(&man, &lanes, 1, 27 + icon * 3);
        frame(name, &man, &lanes, 27 + icon * 3);
    }
    rgi_card_shutdown();
    rgi_pack_free(&pack);
    format1_tests(argv[2]);
    for (unsigned i = 1; i <= tex_count; i++) {
        char filename[1200];
        snprintf(filename, sizeof(filename), "%s/texture-%u-%dx%d.rgba", output_dir, i,
                 textures[i].w, textures[i].h);
        FILE *f = fopen(filename, "wb");
        assert(f);
        fwrite(textures[i].data, 4, (size_t)textures[i].w * textures[i].h, f);
        fclose(f);
    }
    for (unsigned i = 1; i <= tex_count; i++)
        free(textures[i].data);
    puts("RGI_HOST_STATE_AND_REPLAY=PASS");
    return 0;
}
