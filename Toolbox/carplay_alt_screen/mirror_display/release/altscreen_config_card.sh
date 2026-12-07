# altscreen_config_card.sh - phone card module (sourced by altscreen_config.sh).
#
# Reads: config.ini [card] enable, position.  The V4.0 names [second_screen]
#        card / card_position are still accepted; the new key wins when both
#        are set.
# Writes: state/card.conf
#   enable    on | off              iPhone draws its own maneuver card in the
#                                   second-screen map (default on)
#   position  left | right | top    (default left; an unknown value means left)
# Reader: the hook (secure/alt_config.c), once per dio_manager.  Only the FULL
# view of a B9/Q7 layout has room for the card, and the hook widens that view's
# safe area when the card is on (300..1140 instead of 370..1070).
#
# The card is the user's choice alone: it is never switched by the RGI mode,
# whatever RGI draws (user decision 2026-11-02).
cfg_depends_card=""

cfg_module_card() {
  card_bad=""; card_alias=""
  card_raw=$(cfg_ini_alias card enable second_screen card)
  [ $? = 3 ] && card_alias="$card_alias,enable"
  card_on=$(cfg_bool "$card_raw" 1) || card_bad="$card_bad,enable"
  card_pos_raw=$(cfg_ini_alias card position second_screen card_position)
  [ $? = 3 ] && card_alias="$card_alias,position"
  case "$(cfg_lower "$card_pos_raw")" in
    ''|left) card_pos=left ;;
    right) card_pos=right ;;
    top) card_pos=top ;;
    *) card_pos=left; card_bad="$card_bad,position" ;;
  esac
  if [ "$card_on" = 1 ]; then card_en=on; else card_en=off; fi

  cfg_state_begin card || return 1
  cfg_state_put enable "$card_en"
  cfg_state_put position "$card_pos"
  cfg_state_commit ok || return 1
  echo "CONFIG_CARD result=ok enable=$card_en position=$card_pos alias=${card_alias#,} bad=${card_bad#,}"
}

cfg_defaults_card() {
  cfg_state_begin card || return 1
  cfg_state_put enable on
  cfg_state_put position left
  cfg_state_commit fallback
}
