/* Host regressions for transactional configuration and consistent HMI targets. */
#include "alt_config.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* Write a fixture. Parameters: directory, filename, contents. Returns nothing;
 * test setup IO failures abort through assertions. */
static void fixture(const char *dir, const char *name, const char *data) {
    char path[1024];
    FILE *file;
    assert(snprintf(path, sizeof(path), "%s/%s", dir, name) < (int)sizeof(path));
    file = fopen(path, "wb");
    assert(file && fwrite(data, 1, strlen(data), file) == strlen(data));
    assert(!fclose(file));
}

/* Exercise absent/incomplete state, target consistency, scaling and integer
 * division. Parameters: writable fixture directory. Returns zero on success. */
int main(int argc, char **argv) {
    struct alt_second_screen_config cfg;
    struct alt_hmi_snapshot snapshot, saved;
    char path[1024];
    uint32_t w, h, seed = 0x12345678u;
    unsigned i;
    int view, card;
    assert(argc == 2);
    assert(!alt_second_screen_load(argv[1], &cfg));
    assert(cfg.width == 1440 && cfg.height == 455 && cfg.fps == 30 && cfg.card_enabled);
    fixture(argv[1], "card.conf", "enable=off\nposition=right\n");
    fixture(argv[1], "screen.conf", "resolution=2880x910\nfps=60\neof=1\nextra=bad\n");
    assert(!alt_second_screen_load(argv[1], &cfg));
    assert(cfg.width == 1440 && cfg.fps == 30 && cfg.card_enabled);
    fixture(argv[1], "card.conf", "enable=off\nposition=right\neof=1\n\n");
    fixture(argv[1], "screen.conf", "resolution=2880x910\nfps=99\nphysical_size=292x110\neof=1\n");
    assert(alt_second_screen_load(argv[1], &cfg) == 3);
    assert(cfg.width == 2880 && cfg.fps == 60 && !cfg.card_enabled && cfg.card_position == 1);
    assert(cfg.physical_width == 292 && cfg.physical_height == 110);
    assert(alt_config_canvas(&cfg, 1440, 542, &w, &h) == 2);
    assert(!(w & 1) && !(h & 1) && w > 1440 && w * (h + (h + 1) / 2) <= 0x200000u);
    cfg.width = 720;
    assert(alt_config_canvas(&cfg, 1440, 542, &w, &h) == 1 && w == 720 && h == 272);
    cfg.width = 1;
    assert(alt_config_canvas(&cfg, 1440, 542, &w, &h) == 3 && w == 1440 && h == 542);
    for (i = 0; i < 100000; ++i) {
        uint32_t numerator, denominator;
        seed = seed * 1664525u + 1013904223u;
        numerator = seed;
        seed = seed * 1664525u + 1013904223u;
        denominator = seed;
        assert(alt_config_div(numerator, denominator) == numerator / denominator);
    }
    assert(alt_config_div(1, 0) == 0 && alt_config_div(0xffffffffu, 1) == 0xffffffffu);
    snprintf(path, sizeof(path), "%s/hmi.state", argv[1]);
    memset(&snapshot, 0x55, sizeof(snapshot));
    saved = snapshot;
    fixture(argv[1], "hmi.state", "view=FULL\nlayout_name=LayoutMIB2HighB9Sport\n");
    assert(!alt_hmi_load(path, &snapshot) && !memcmp(&snapshot, &saved, sizeof(saved)));
    fixture(argv[1], "hmi.state", "view=FULL\nlayout_name=LayoutMIB2HighB9Sport\neof=1\n");
    assert(alt_hmi_load(path, &snapshot) && snapshot.small_dx == -476);
    alt_hmi_targets(&snapshot, 1, 1, &view, &card);
    assert(view == 0 && card == 3);
    /* Replacing the file cannot change decisions from an already read snapshot. */
    fixture(argv[1], "hmi.state",
            "view=SMALL\nlayout_name=LayoutMIB2HighB9Sport\nsmall_stage_dx=-400\neof=1\n");
    alt_hmi_targets(&snapshot, 1, 2, &view, &card);
    assert(view == 0 && card == 2);
    assert(alt_hmi_load(path, &snapshot) && snapshot.small_dx == -400);
    alt_hmi_targets(&snapshot, 1, 0, &view, &card);
    assert(view == 1 && card == 0);
    fixture(argv[1], "hmi.state", "view=FULL\nlayout_name=Foreign\neof=1\n");
    assert(alt_hmi_load(path, &snapshot));
    alt_hmi_targets(&snapshot, 1, 0, &view, &card);
    assert(view == -1 && card == 0);
    fixture(argv[1], "hmi.state", "view=FULL\nlayout_name=LayoutMIB2HighQ7\neof=1\nview=SMALL\n");
    saved = snapshot;
    assert(!alt_hmi_load(path, &snapshot) && !memcmp(&snapshot, &saved, sizeof(saved)));
    fixture(argv[1], "hmi.state",
            "view=FULL\nlayout_name=LayoutMIB2HighQ7\nsmall_stage_dx=12junk\neof=1\n");
    assert(!alt_hmi_load(path, &snapshot));
    for (i = 0; i < 100000; ++i) {
        uint32_t numerator, denominator;
        seed = seed * 1664525u + 1013904223u;
        numerator = seed;
        seed = seed * 1664525u + 1013904223u;
        denominator = seed;
        assert(alt_config_div(numerator, denominator) == numerator / denominator);
    }
    assert(alt_config_div(0xffffffffu, 1) == 0xffffffffu);
    assert(!alt_config_div(1, 0));
    cfg.width = 1440;
    assert(!alt_config_canvas(&cfg, 1440, 542, &w, &h) && w == 1440 && h == 542);
    cfg.width = 720;
    assert(alt_config_canvas(&cfg, 1440, 542, &w, &h) == 1 && w == 720 && h == 272);
    cfg.width = 10;
    assert(alt_config_canvas(&cfg, 1440, 542, &w, &h) == 3 && w == 1440 && h == 542);
    for (i = 1448; i <= 8192; i += 8) {
        cfg.width = i;
        assert(alt_config_canvas(&cfg, 1440, 542, &w, &h) == (i < 1928 ? 1 : 2));
        assert(!(w & 1u) && !(h & 1u) && w >= 1440 && h >= 542);
        assert(w * (h + ((h + 1) >> 1)) <= 0x200000u);
    }
    puts("V41_CONFIG_HMI_AND_CANVAS=PASS");
    return 0;
}
