# altscreen_config_siri.sh - Siri config module (sourced by altscreen_config.sh).
#
# Reads: config.ini [siri] short_press (default true).
# Writes: state/siri.conf
#   short_press  on | off   whether a short press of the wheel voice key opens
#                           Siri while CarPlay is connected (off = stock voice key)
cfg_depends_siri=""

cfg_module_siri() {
  siri_bad=""
  siri_on=$(cfg_bool "$(cfg_ini siri short_press)" 1) || siri_bad=short_press
  if [ "$siri_on" = 1 ]; then siri_value=on; else siri_value=off; fi
  cfg_state_begin siri || return 1
  cfg_state_put short_press "$siri_value"
  cfg_state_commit ok || return 1
  echo "CONFIG_SIRI result=ok short_press=$siri_value bad=$siri_bad"
}

cfg_defaults_siri() {
  cfg_state_begin siri || return 1
  cfg_state_put short_press on
  cfg_state_commit fallback
}
