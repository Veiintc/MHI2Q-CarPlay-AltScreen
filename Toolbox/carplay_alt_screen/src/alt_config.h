/* Reconstructed from V4.1 Fix2's alt_second_screen_load/alt_load_state.
 * REA/Ghidra evidence: outputs/v41-analysis/hook-rea-original/.
 * Configuration is user data; it does not depend on binary attestation. */
#ifndef ALT_CONFIG_H
#define ALT_CONFIG_H
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

struct alt_second_screen_config {
    uint32_t card_enabled, card_position; /* left=0, right=1, top=2 */
    uint32_t width, height, fps, physical_width, physical_height;
};

struct alt_hmi_snapshot {
    char view[16], layout[128];
    int small_dx, small_dy;
};

/* Read one bounded HMI snapshot from path (NULL selects the runtime file).
 * out is committed only after a final eof=1 record; returns 1 on success,
 * 0 for incomplete, oversized or invalid data, leaving out untouched. */
int alt_hmi_load(const char *path, struct alt_hmi_snapshot *out);

/* Resolve view and card from one snapshot. Parameters: snapshot (may be NULL),
 * enabled flag, configured position (left=0/right=1/top=2), optional outputs.
 * Returns nothing; unknown layouts produce view=-1/card=0. */
void alt_hmi_targets(const struct alt_hmi_snapshot *snapshot, int enabled, unsigned position,
                     int *view, int *card);

/* Load card.conf and screen.conf from dir (NULL selects ALT111_STATE_DIR or
 * the installed state directory). cfg receives defaults plus complete files.
 * Returns a presence mask: card=1, screen=2; incomplete files commit nothing. */
unsigned alt_second_screen_load(const char *dir, struct alt_second_screen_config *cfg);

/* Scale physical display w/h by requested width / 1440 into out_w/out_h.
 * cfg supplies the requested canvas; NULL uses defaults. Outputs may be NULL.
 * Returns 0 unchanged, 1 scaled, 2 capped to the 2 MiB NV12 slot, 3 too small. */
int alt_config_canvas(const struct alt_second_screen_config *cfg, uint32_t w, uint32_t h,
                      uint32_t *out_w, uint32_t *out_h);

/* Divide numerator by denominator without ARM runtime helpers. Parameters are
 * unsigned integers; returns the quotient, or zero for denominator zero. */
uint32_t alt_config_div(uint32_t numerator, uint32_t denominator);
#ifdef __cplusplus
}
#endif
#endif
