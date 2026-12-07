/* Host-only tests of the production native monitor's layout/ACK state.
 * Link-time garbage collection excludes unused QNX/decoder entry points. */
#include "../../Toolbox/carplay_alt_screen/src/p1404_cockpit_native.c"
#include <assert.h>

static struct p111_frame_progress_snapshot test_progress;
static uint32_t test_sequence;

/* Suppress vehicle logging. Parameter: format and optional args. Returns nothing. */
void altscreen_log(const char *fmt, ...) { (void)fmt; }

/* Isolate the native-session bus. Parameters: receiver, generation, flag, reason.
 * Returns nothing; tests inspect the slot instead of publishing vehicle state. */
void alt_state_mark_native(void *receiver, uint32_t generation, int flag,
                           const char *reason) {
    (void)receiver; (void)generation; (void)flag; (void)reason;
}

/* Supply simulated decoder progress. Parameters: stream and output snapshot.
 * Returns 1; advancing the counter represents a frame after the current ACK. */
int p111_frame_tap_get_progress(void *stream, struct p111_frame_progress_snapshot *out) {
    (void)stream;
    *out = test_progress;
    return 1;
}

/* Exercise real ACK and post-ACK frame checks. Parameters: slot and expected
 * outgoing index. Returns nothing; asserts old frames cannot settle the layout. */
static void complete_request(struct native_slot *slot, int index) {
    uint32_t seq = ++test_sequence;
    slot->view_area_event_state = 1;
    slot->view_area_inflight_seq = seq;
    assert(native_view_area_next_index_locked(slot) == index);
    p1404_cockpit_native_view_area_result(slot->receiver, slot->stream,
        slot->generation, seq - 1, index, 0, 1);
    assert(slot->view_area_event_state == 1);
    p1404_cockpit_native_view_area_result(slot->receiver, slot->stream,
        slot->generation, seq, index, 0, 1);
    assert(slot->view_area_event_state == 2 && slot->view_area_frame_pending);
    native_check_view_area_fresh_frame(slot->receiver, slot->stream, slot->generation);
    assert(slot->view_area_frame_pending);
    ++test_progress.frame_count;
    native_check_view_area_fresh_frame(slot->receiver, slot->stream, slot->generation);
    assert(!slot->view_area_frame_pending && slot->view_area_applied == index);
}

/* Exercise a same-index refresh. Parameter: slot. Returns nothing; verifies a
 * finite target/other/target exchange and a fresh frame for every accepted ACK. */
static void complete_kick(struct native_slot *slot) {
    int target = slot->view_area_target;
    assert(slot->view_area_kick_state == 0);
    complete_request(slot, target);
    complete_request(slot, 1 - target);
    assert(slot->view_area_kick_state == 2);
    complete_request(slot, target);
}

/* Replay cold start, skin changes, showUI resets and late callbacks.
 * Parameters: none. Returns zero after all production-state assertions pass. */
int main(void) {
    struct native_slot *slot = &g_native[0];
    struct alt_hmi_snapshot classic = {"SMALL", "LayoutMIB2HighB9", -476, 0};
    struct alt_hmi_snapshot sport = {"SMALL", "LayoutMIB2HighB9Sport", -476, 0};
    slot->receiver = (void *)(uintptr_t)1;
    slot->stream = (void *)(uintptr_t)2;
    slot->generation = 7;
    slot->view_area_target = slot->view_area_applied = -1;
    slot->phone_card_mode_applied = -1;
    test_progress.active = 1;
    test_progress.generation = 9;
    test_progress.frame_count = 20;
    assert(native_hmi_layout_retarget_locked(slot, &classic, 1));
    native_phone_card_accept_locked(slot, 0);
    complete_kick(slot);
    assert(!native_hmi_layout_retarget_locked(slot, &classic, 1));
    assert(slot->view_area_kick_state == 2 && slot->view_area_event_state == 2);

    /* Same SMALL and same card mode, but a different skin must refresh. */
    assert(native_hmi_layout_retarget_locked(slot, &sport, 1));
    assert(!slot->view_area_acked_seq && !slot->view_area_frame_pending);
    complete_kick(slot);
    sport.small_dx = -400;
    assert(native_hmi_layout_retarget_locked(slot, &sport, 1));
    complete_kick(slot);

    /* A navigation offer can recreate the same /map UI after it was settled. */
    slot->ui_event_state = 1;
    slot->ui_inflight_seq = 42;
    p1404_cockpit_native_event_result(slot->receiver, slot->stream, slot->generation,
        ALT111_EVENT_SHOW_UI, 41, 0, 0, 1);
    assert(slot->view_area_applied == 1 && slot->view_area_kick_state == 2);
    p1404_cockpit_native_event_result(slot->receiver, slot->stream, slot->generation,
        ALT111_EVENT_SHOW_UI, 42, 0, 0, 1);
    assert(slot->view_area_applied == -1 && slot->view_area_kick_state == 0);
    complete_kick(slot);

    /* Reset during an inflight request fences its delayed callback. */
    slot->view_area_event_state = 1;
    slot->view_area_inflight_seq = ++test_sequence;
    slot->view_area_sent_index = 1;
    assert(native_hmi_layout_retarget_locked(slot, &classic, 1));
    p1404_cockpit_native_view_area_result(slot->receiver, slot->stream,
        slot->generation, test_sequence, 1, 0, 1);
    assert(slot->view_area_event_state == 0 && slot->view_area_applied == -1);
    complete_kick(slot);

    /* A real target change needs one request; a new skin also clears failure. */
    assert(native_hmi_layout_retarget_locked(slot, &classic, 0));
    assert(slot->view_area_kick_state == 2);
    complete_request(slot, 0);
    slot->view_area_event_state = 3;
    assert(native_hmi_layout_retarget_locked(slot, &sport, 0));
    assert(slot->view_area_event_state == 0);
    complete_kick(slot);
    /* An ACK without another decoded frame fails closed after its deadline. */
    slot->view_area_frame_pending = 1;
    slot->view_area_frame_generation = test_progress.generation;
    slot->view_area_frame_count = test_progress.frame_count;
    slot->view_area_ack_at = p1404_monotonic_seconds() - NATIVE_EVENT_TIMEOUT_SECONDS - 1;
    native_check_view_area_fresh_frame(slot->receiver, slot->stream, slot->generation);
    assert(slot->view_area_event_state == 3 && !slot->view_area_frame_pending);
    native_phone_card_accept_locked(slot, 0);
    complete_kick(slot);
    assert(!native_hmi_layout_retarget_locked(slot, NULL, -1));
    assert(!native_hmi_layout_retarget_locked(slot, &sport, -1));
    assert(slot->view_area_target == 0 && slot->view_area_applied == 0);
    puts("V41_LAYOUT_REFRESH_ACK_AND_FRESH_FRAME=PASS");
    return 0;
}
