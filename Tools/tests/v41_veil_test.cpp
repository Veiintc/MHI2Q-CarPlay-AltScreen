#include "placement_veil.h"
#include <assert.h>
#include <stdio.h>

/* Exercise deferred moves, post-move frames, redarkening and burst limits.
 * No parameters. Returns zero after every state/timing assertion passes. */
int main() {
    PlacementVeilClock v = PlacementVeilClock();
    const unsigned long long start = 1000000;
    veil_begin(v, start);
    assert(veil_tick(v, start + 149999, true, true, 0) > 0 && !v.apply_destination);
    assert(veil_tick(v, start + 150000, true, true, 0) == 0 && v.apply_destination);
    assert(!v.frame_after_move);
    veil_tick(v, start + 600000, false, true, 0);
    assert(v.phase == PlacementVeilClock::HOLD);
    veil_tick(v, start + 620000, true, true, 0);
    assert(v.phase == PlacementVeilClock::IN);
    assert(veil_tick(v, start + 720000, true, true, 0) > .49f);
    veil_begin(v, start + 720000);
    assert(v.phase == PlacementVeilClock::REDARKEN);
    assert(veil_tick(v, start + 819999, true, false, 1) > 0 && !v.apply_destination);
    assert(veil_tick(v, start + 820000, true, false, 1) == 0 && v.apply_destination);
    veil_tick(v, start + 2320000, false, false, 1);
    assert(v.phase == PlacementVeilClock::IN);
    assert(veil_tick(v, start + 2520000, false, false, 1) == 1 &&
           v.phase == PlacementVeilClock::OFF);
    veil_begin(v, 5000000);
    veil_press(v, 5000000, 1);
    veil_tick(v, 5150000, true, true, 0);
    veil_tick(v, 5700000, true, true, 0);
    assert(v.phase == PlacementVeilClock::HOLD); /* wrong view stays hidden */
    veil_press(v, 6200000, 0);
    veil_tick(v, 6200000, true, true, 0);
    veil_tick(v, 6650000, true, true, 0);
    assert(v.phase == PlacementVeilClock::IN);
    v = PlacementVeilClock();
    veil_begin(v, 10000000);
    veil_press(v, 10000000, 1);
    veil_tick(v, 10150000, false, false, 0);
    for (unsigned i = 1; i <= 8; ++i) {
        veil_press(v, 10000000 + i * 500000, 1);
        veil_tick(v, 10000000 + i * 500000, false, false, 0);
    }
    assert(v.burst_capped && v.phase == PlacementVeilClock::IN);
    puts("V41_SPORT_VEIL=PASS");
    return 0;
}
