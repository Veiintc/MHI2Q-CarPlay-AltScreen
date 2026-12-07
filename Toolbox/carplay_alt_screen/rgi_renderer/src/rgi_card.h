#ifndef CR_RGI_CARD_H
#define CR_RGI_CARD_H
#include "lane_guidance.h"
#include "maneuver.h"
#include "rgi_pack.h"
/* Initialize card graphics after GL creation. Parameter: validated pack.
 * Returns 1 if resources are ready, 0 on allocation/asset failure. */
int rgi_card_init(rgi_pack_t *pack);
/* Free card GL and stream resources before render_shutdown. No parameters or
 * return value; the caller separately owns/frees the pack. */
void rgi_card_shutdown(void);
/* Process fields/text/daynight. Parameters: fixed packet, monotonic seconds.
 * Returns 1 on committed state change. */
int rgi_card_receive(const cr_cmd_t *cmd, double now);
/* Start card outro, or reset immediately after disconnect. Parameters:
 * monotonic seconds and immediate flag. No return value. */
void rgi_card_clear(double now, int immediate);
/* Advance card state from current maneuver/lanes/route visibility. Parameters:
 * states and monotonic seconds. Returns 1 when a frame is due. */
int rgi_card_tick(const maneuver_state_t *man, const cr_lane_guidance_t *lanes, int visible,
                  double now);
/* Draw custom content. Parameters: maneuver/lanes/time. Returns 1 if the custom
 * pack consumed drawing (including an intentionally hidden frame), else 0 to
 * allow the builtin renderer. */
int rgi_card_draw(const maneuver_state_t *man, const cr_lane_guidance_t *lanes, double now);
/* Test card-owned CLEAR outro. No parameters. Returns 1 while pixels remain. */
int rgi_card_outro(void);
#endif
