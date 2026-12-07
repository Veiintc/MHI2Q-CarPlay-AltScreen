# altscreen_config_screen.sh - second-screen module (sourced by altscreen_config.sh).
#
# Reads: config.ini [screen] resolution, fps, physical_size.  The V4.0 names in
#        [second_screen] (same keys) are still accepted; the new section wins
#        when both are set.
# Writes: state/screen.conf
#   resolution     <w>x<h>   picture resolution requested from the iPhone, as a
#                            multiple of the 1440x455 cluster plane (default
#                            1440x455 = 1x).  The cluster itself never changes:
#                            the hook asks the phone for the display size times
#                            width/1440 and scales the safe areas with it; the
#                            mirror compresses the picture back onto the plane.
#   fps            5..60     present-rate cap of the mirror; 60 = no cap (default 30)
#   physical_size  <w>x<h>   millimetres advertised to the iPhone for map scale
#                            (default 200x75 = V3.8 / LIVI since 2026-11-05;
#                            the real cluster is 292x110)
# Readers: the hook (resolution, physical_size) and the display process (fps;
# resolution only for its log), both through secure/alt_config.c.  No range is
# imposed on resolution here; the hook only reduces a canvas that would not fit
# one decoded-frame slot (logged PHASE=ALT111_CANVAS_SCALE result=capped_frame_slot).  All three stay user-adjustable (user
# decision 2026-11-02).  Values follow the V4.0 native reader: positive
# integers, "x" or "X" between width and height, fps clamped to 5..60, an
# unreadable value keeps the default.
# Aspect lock (user decision 2026-11-02): resolution must keep 1440:455 and
# physical_size 292:110 (the cluster's shape), height within one unit of the
# exact value, because the safe areas are set as positions relative to that
# shape.  Any other shape keeps the default and is logged as bad=resolution /
# bad=physical_size.  The 200x75 default is within that unit (|200*110-75*292| = 100).
cfg_depends_screen=""
SCREEN_RES_DEFAULT_W=1440; SCREEN_RES_DEFAULT_H=455
SCREEN_PHYS_ASPECT_W=292; SCREEN_PHYS_ASPECT_H=110
SCREEN_PHYS_DEFAULT=200x75

# cfg_screen_aspect <WxH> <ref_w> <ref_h>: 0 when W:H equals ref_w:ref_h with H
# at most one unit off the exact value (|W*ref_h - H*ref_w| <= ref_w).
cfg_screen_aspect() {
  awk -v v="$1" -v rw="$2" -v rh="$3" 'BEGIN {
    n = index(v, "x"); if (n == 0) exit 1
    w = substr(v, 1, n - 1) + 0; h = substr(v, n + 1) + 0
    d = w * rh - h * rw; if (d < 0) d = -d
    exit (d <= rw) ? 0 : 1
  }'
}

# cfg_screen_wxh <raw>: prints "<w>x<h>" for two positive integers, else nothing.
cfg_screen_wxh() {
  awk -v v="$1" 'BEGIN {
    n = index(v, "x"); m = index(v, "X")
    if (n == 0 || (m > 0 && m < n)) n = m
    if (n == 0) exit
    w = substr(v, 1, n - 1); h = substr(v, n + 1)
    sub(/^[ \t]+/, "", w); sub(/[ \t]+$/, "", w)
    sub(/^[ \t]+/, "", h); sub(/[ \t]+$/, "", h)
    if (w !~ /^[0-9]+$/ || h !~ /^[0-9]+$/) exit
    if (length(w) > 9 || length(h) > 9) exit
    w = w + 0; h = h + 0
    if (w == 0 || h == 0) exit
    printf "%dx%d\n", w, h
  }'
}

# cfg_screen_fps <raw>: prints the clamped fps for an integer, else nothing.
cfg_screen_fps() {
  case "$1" in ''|*[!0-9]*) return 0 ;; esac
  awk -v v="$1" 'BEGIN {
    if (length(v) > 9) { print 60; exit }
    f = v + 0; if (f < 5) f = 5; if (f > 60) f = 60; print f
  }'
}

cfg_module_screen() {
  scr_bad=""; scr_alias=""
  scr_res_raw=$(cfg_ini_alias screen resolution second_screen resolution)
  [ $? = 3 ] && scr_alias="$scr_alias,resolution"
  scr_fps_raw=$(cfg_ini_alias screen fps second_screen fps)
  [ $? = 3 ] && scr_alias="$scr_alias,fps"
  scr_phys_raw=$(cfg_ini_alias screen physical_size second_screen physical_size)
  [ $? = 3 ] && scr_alias="$scr_alias,physical_size"

  scr_res=$(cfg_screen_wxh "$scr_res_raw")
  if [ -n "$scr_res" ] && ! cfg_screen_aspect "$scr_res" "$SCREEN_RES_DEFAULT_W" "$SCREEN_RES_DEFAULT_H"; then
    scr_res=""
  fi
  if [ -z "$scr_res" ]; then [ -n "$scr_res_raw" ] && scr_bad="$scr_bad,resolution"; scr_res=1440x455; fi
  scr_fps=$(cfg_screen_fps "$scr_fps_raw")
  if [ -z "$scr_fps" ]; then [ -n "$scr_fps_raw" ] && scr_bad="$scr_bad,fps"; scr_fps=30; fi
  scr_phys=$(cfg_screen_wxh "$scr_phys_raw")
  if [ -n "$scr_phys" ] && ! cfg_screen_aspect "$scr_phys" "$SCREEN_PHYS_ASPECT_W" "$SCREEN_PHYS_ASPECT_H"; then
    scr_phys=""
  fi
  if [ -z "$scr_phys" ]; then [ -n "$scr_phys_raw" ] && scr_bad="$scr_bad,physical_size"; scr_phys=$SCREEN_PHYS_DEFAULT; fi

  cfg_state_begin screen || return 1
  cfg_state_put resolution "$scr_res"
  cfg_state_put fps "$scr_fps"
  cfg_state_put physical_size "$scr_phys"
  cfg_state_commit ok || return 1
  echo "CONFIG_SCREEN result=ok resolution=$scr_res fps=$scr_fps physical_size=$scr_phys alias=${scr_alias#,} bad=${scr_bad#,}"
}

cfg_defaults_screen() {
  cfg_state_begin screen || return 1
  cfg_state_put resolution 1440x455
  cfg_state_put fps 30
  cfg_state_put physical_size "$SCREEN_PHYS_DEFAULT"
  cfg_state_commit fallback
}
