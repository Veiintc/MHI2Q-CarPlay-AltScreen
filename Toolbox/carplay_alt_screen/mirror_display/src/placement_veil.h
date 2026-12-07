/* Sport view transition timing reconstructed from V4.1 Fix2's REA export:
 * begin_placement_veil 0x102f70, present_through_veil 0x103818,
 * veil_redarken 0x102eb8. All times are monotonic microseconds. */
#ifndef ALT_PLACEMENT_VEIL_H
#define ALT_PLACEMENT_VEIL_H
#include <stdint.h>

struct PlacementVeilClock {
    enum Phase { OFF, OUT, HOLD, IN, REDARKEN } phase;
    unsigned long long began, changed, black_at, fade_at, last_press, burst_at;
    unsigned long long ready_at;
    bool apply_destination, pending_destination, frame_after_move, press_mode;
    bool burst_capped;
    float alpha, darken_from;
    unsigned presses;
    int expected_press_view;
};

/* Get bounded elapsed time. Parameters: monotonic now and prior timestamp.
 * Returns: microseconds elapsed, or zero on a backwards clock sample. */
static inline unsigned long long veil_elapsed(unsigned long long now, unsigned long long before) {
    return now >= before ? now - before : 0;
}

/* Begin or retarget a view transition. Parameters: state v and monotonic now.
 * Returns: none; destination changes are deferred until the picture is black. */
static inline void veil_begin(PlacementVeilClock &v, unsigned long long now) {
    if (v.phase == PlacementVeilClock::OFF) {
        v = PlacementVeilClock();
        v.phase = PlacementVeilClock::OUT;
        v.began = v.changed = now;
        v.alpha = 1.0f;
        v.expected_press_view = -1;
    } else {
        v.changed = now;
        v.pending_destination = true;
        v.frame_after_move = false;
        v.ready_at = 0;
        if (v.phase == PlacementVeilClock::IN) {
            v.darken_from = v.alpha;
            v.fade_at = now;
            v.phase = PlacementVeilClock::REDARKEN;
        }
    }
}

/* Record an early Sport view-key press. Parameters: active state v, now and
 * desired view index (FULL=0, SMALL=1, unknown=-1). Returns: none. */
static inline void veil_press(PlacementVeilClock &v, unsigned long long now, int view) {
    if (!v.press_mode)
        v.burst_at = now;
    v.press_mode = true;
    v.last_press = now;
    v.expected_press_view = view;
    v.ready_at = 0;
    ++v.presses;
    if (v.phase == PlacementVeilClock::IN) {
        v.darken_from = v.alpha;
        v.fade_at = now;
        v.phase = PlacementVeilClock::REDARKEN;
    }
}

/* Advance the veil. Parameters: v, now, fresh-frame flag, phone gate and current
 * view. Returns: picture opacity. v.apply_destination requests one move while
 * black; v.burst_capped asks the caller to suppress presses until 1 s quiet. */
static inline float veil_tick(PlacementVeilClock &v, unsigned long long now, bool frame,
                              bool phone_ready, int view) {
    v.apply_destination = false;
    if (v.phase == PlacementVeilClock::OFF)
        return 1.0f;
    if (v.phase == PlacementVeilClock::OUT || v.phase == PlacementVeilClock::REDARKEN) {
        const bool initial = v.phase == PlacementVeilClock::OUT;
        const unsigned long long duration = initial ? 150000ULL : 100000ULL;
        const unsigned long long elapsed = veil_elapsed(now, initial ? v.began : v.fade_at);
        if (elapsed < duration) {
            v.alpha = (initial ? 1.0f : v.darken_from) * (1.0f - (float)elapsed / duration);
            return v.alpha;
        }
        v.phase = PlacementVeilClock::HOLD;
        v.black_at = now;
        v.apply_destination = true;
        v.pending_destination = false;
        v.frame_after_move = false;
        v.ready_at = 0;
    }
    if (v.phase == PlacementVeilClock::HOLD) {
        if (v.pending_destination) {
            v.apply_destination = true;
            v.pending_destination = false;
            v.black_at = now;
            v.ready_at = 0;
            v.frame_after_move = false;
        }
        /* The caller applies the move after this tick. A frame supplied on
         * this tick was acquired before that move and cannot satisfy it. */
        if (frame && !v.apply_destination)
            v.frame_after_move = true;
        if (phone_ready) {
            if (!v.ready_at)
                v.ready_at = now ? now : 1;
        } else
            v.ready_at = 0;
        const bool redrawn = v.ready_at && veil_elapsed(now, v.ready_at) >= 350000ULL;
        bool ready = veil_elapsed(now, v.black_at) >= 450000ULL &&
                     veil_elapsed(now, v.changed) >= 140000ULL && redrawn && v.frame_after_move;
        bool timeout = veil_elapsed(now, v.black_at) >= 1500000ULL;
        if (v.press_mode) {
            ready = ready && veil_elapsed(now, v.last_press) >= 450000ULL &&
                    (v.expected_press_view < 0 || v.expected_press_view == view);
            timeout = veil_elapsed(now, v.last_press) >= 1500000ULL;
            if (veil_elapsed(now, v.burst_at) >= 4000000ULL) {
                timeout = true;
                v.burst_capped = true;
            }
        }
        if (ready || timeout) {
            v.phase = PlacementVeilClock::IN;
            v.fade_at = now;
        }
        v.alpha = 0;
    }
    if (v.phase == PlacementVeilClock::IN) {
        const unsigned long long elapsed = veil_elapsed(now, v.fade_at);
        v.alpha = elapsed >= 200000ULL ? 1.0f : (float)elapsed / 200000.0f;
        if (elapsed >= 200000ULL)
            v.phase = PlacementVeilClock::OFF;
    }
    return v.alpha;
}
#endif
