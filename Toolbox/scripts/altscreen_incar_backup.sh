# shellcheck shell=sh
# altscreen_incar_backup.sh
#
# V4.0 in-car redundant copy of the SD stock backup.
#
# The trusted stock backup (backup/original, firewall-original, universal-hook-
# original, ...) normally lives only on the Toolbox SD card. If that card is
# lost, reformatted or its backup folder is damaged, RESTORE ORIGINAL has no
# trusted source and refuses with "no backup". To make RESTORE survive a lost SD
# backup, INSTALL also mirrors the completed SD backup into a car-internal eMMC
# partition (/mnt/boardbook, a qnx6 partition that is present on MHI2Q), under
# /mnt/boardbook/altscreenbackup. RESTORE, when the SD copy is missing/damaged,
# rehydrates the SD backup from that in-car copy and then proceeds unchanged. On
# a standalone successful RESTORE the in-car copy is removed. During upgrade
# it remains available across old-version removal and failed new installation.
#
# This file is SOURCED by altscreen_install_transaction.sh and
# altscreen_restore_transaction.sh AFTER they define their own log() and resolve
# $INCAR_ROOT via their own p(). No helper changes system/app state. A verified
# mirror is mandatory before upgrade withdraws the previous installation;
# post-commit mirroring remains best-effort. Under ALTSCREEN_CHAIN_TESTING=1 no real mount is attempted
# and $INCAR_ROOT already points under the fake device root.
#
# Names note: the Toolbox SD is FAT; QNX fs-dos stores the 8.3 directory name
# "original" upper-cased ("ORIGINAL") while longer names keep their case. The
# car partition is qnx6 (case-sensitive), so the in-car copy keeps whatever case
# the copy saw. Every lookup of the in-car tree below is therefore
# case-insensitive. The copy itself is verbatim and the controller reads the
# rehydrated SD copy case-insensitively, so only in-car reads need care.

INCAR_MOUNTPOINT=/mnt/boardbook

incar_log(){
  if command -v log >/dev/null 2>&1; then log "$@"; else echo "$@"; fi
}
incar_mkdirs(){
  for incar_md in "$@"; do
    [ -d "$incar_md" ] || mkdir -p "$incar_md" 2>/dev/null || return 1
  done
}
incar_sync(){ sync >/dev/null 2>&1; }

# Lower-case with awk, never tr: the car's tr (/mnt/app/armle/usr/bin/tr)
# intermittently dies with SIGSEGV, which would turn a name into "" and make a
# good backup look missing.
incar_lc(){ printf '%s\n' "$1" | awk '{ printf "%s", tolower($0) }'; }

# Case-insensitive child lookup: echo the actual path of the entry under $1 whose
# basename equals $2 ignoring case, else return 1.
incar_child(){
  incar_cp=$1
  incar_cw=$(incar_lc "$2")
  [ -n "$incar_cw" ] || return 1
  for incar_ce in "$incar_cp"/*; do
    [ -e "$incar_ce" ] || continue
    incar_cb=${incar_ce##*/}
    [ "$(incar_lc "$incar_cb")" = "$incar_cw" ] && { printf '%s\n' "$incar_ce"; return 0; }
  done
  return 1
}

# Verify saved bytes, not only COMPLETE markers; never trust a damaged mirror.
# Parameters: backup root. Returns: zero for a complete checked recovery set.
incar_valid() (
  incar_v=$1
  [ -d "$incar_v" ] || return 1
  incar_vo=$(incar_child "$incar_v" original) && [ -d "$incar_vo" ] || return 1
  incar_child "$incar_vo" COMPLETE >/dev/null || return 1
  incar_child "$incar_vo" manifest.txt >/dev/null || return 1
  incar_train=$(incar_child "$incar_vo" firmware_train.txt) &&
    incar_vehicle=$(incar_child "$incar_vo" vehicle_key.txt) &&
    incar_identity=$(incar_child "$incar_vo" identity.cksum) || return 1
  [ -s "$incar_train" ] || return 1
  incar_actual=$(cat "$incar_train" "$incar_vehicle" | cksum) || return 1
  incar_expected=$(cat "$incar_identity") || return 1
  set -- $incar_actual; [ "$#" -ge 2 ] || return 1; incar_pair="$1 $2"
  set -- $incar_expected; [ "$#" -ge 2 ] && [ "$incar_pair" = "$1 $2" ] || return 1
  incar_vf=$(incar_child "$incar_v" firewall-original) && [ -d "$incar_vf" ] || return 1
  incar_child "$incar_vf" COMPLETE >/dev/null || return 1
  incar_manifest_path=$(incar_child "$incar_vo" manifest.txt) || return 1
  incar_files=$(incar_child "$incar_vo" files) || return 1
  incar_count=0; incar_seen=" "
  while IFS= read -r incar_rel; do
    case "$incar_rel" in
      /eso/bin/apps/dio_manager|/mnt/app/eso/bin/apps/dio_manager) incar_role=dio ;;
      /eso/lib/libairplay.so) incar_role=airplay ;;
      /armle/usr/lib/libNmeBaseClasses.so|/mnt/app/armle/usr/lib/libNmeBaseClasses.so|/eso/lib/libNmeBaseClasses.so) incar_role=nme ;;
      /mnt/system/etc/eso/production/smartphone_integrator.json) incar_role=si_config ;;
      /mnt/system/etc/eso/production/dio_manager.json) incar_role=dio_config ;;
      *) return 1 ;;
    esac
    case "$incar_seen" in *" $incar_role "*) return 1 ;; esac
    incar_seen="$incar_seen$incar_role "
    incar_key=$(printf '%s\n' "$incar_rel" | awk '{gsub("/", "_"); print}') || return 1
    incar_file=$(incar_child "$incar_files" "$incar_key") || return 1
    incar_check=$(incar_child "$incar_files" "$incar_key.cksum") || return 1
    incar_check_file "$incar_file" "$incar_check" || return 1
    incar_count=$((incar_count + 1))
  done < "$incar_manifest_path"
  [ "$incar_count" = 5 ] || return 1
  for incar_pair in 'pf.conf pf.conf.cksum'; do
    set -- $incar_pair
    incar_file=$(incar_child "$incar_vf" "$1") && incar_check=$(incar_child "$incar_vf" "$2") || return 1
    incar_check_file "$incar_file" "$incar_check" || return 1
  done
  incar_boot=$(incar_child "$incar_v" boot-diagnostics) || return 1
  incar_child "$incar_boot" COMPLETE >/dev/null || return 1
  incar_file=$(incar_child "$incar_boot" startup.sh) && incar_check=$(incar_child "$incar_boot" startup.cksum) || return 1
  incar_check_file "$incar_file" "$incar_check" || return 1
  incar_hook=$(incar_child "$incar_v" universal-hook-original) || return 1
  incar_child "$incar_hook" COMPLETE >/dev/null || return 1
  incar_present=$(incar_child "$incar_hook" present) || return 1
  case "$(cat "$incar_present")" in
    0) ;;
    1) incar_file=$(incar_child "$incar_hook" libcarplay_altscreen.so) || return 1
       [ -s "$incar_file" ] || return 1 ;;
    *) return 1 ;;
  esac
  return 0
)

# Compare the two POSIX cksum fields, ignoring QNX padding and STDIN labels.
# Parameters: payload/checksum file. Returns: zero only on successful exact read.
incar_check_file() (
  [ -f "$1" ] && [ ! -L "$1" ] && [ -s "$2" ] || return 1
  incar_actual=$(cksum < "$1") || return 1
  incar_expected=$(cat "$2") || return 1
  set -- $incar_actual
  [ "$#" -ge 2 ] || return 1
  incar_pair="$1 $2"
  set -- $incar_expected
  [ "$#" -ge 2 ] && [ "$incar_pair" = "$1 $2" ]
)

# Enumerate recovery files while accepting only the known QNX FAT parent error.
# Parameters: directory/type/output list. Returns: zero only on complete listing.
incar_list() (
  (cd "$1" && find . -type "$2" -print) > "$3" 2>"$3.err" && {
    rm -f "$3.err"; return 0;
  }
  incar_fsdos_only "$3.err" || { rm -f "$3.err"; return 1; }
  rm -f "$3.err"
)

# Only the fsdos "<dir>/...: Filename too long" parent-entry reports are tolerated
# (the same quirk the transaction scripts handle); anything else is a real error.
incar_fsdos_only(){ [ -s "$1" ] && ! grep -Ev '/\.\.\.?\)?: Filename too long$' "$1" | grep -q .; }

# Copy a directory tree verbatim ($2 must already exist). Tolerates the fs-dos
# parent-entry quirk by falling back to a file-by-file copy. Returns non-zero on
# any real failure.
incar_copy_tree(){
  incar_cts=$1; incar_ctd=$2
  incar_cte="${incar_ctd%/*}/.incar_cp.err.$$"
  rm -f "$incar_cte" 2>/dev/null || true
  if cp -R "$incar_cts/." "$incar_ctd/" 2>"$incar_cte"; then
    rm -f "$incar_cte" 2>/dev/null || true
    return 0
  fi
  if ! incar_fsdos_only "$incar_cte"; then
    rm -f "$incar_cte" 2>/dev/null || true
    return 1
  fi
  rm -f "$incar_cte" 2>/dev/null || true
  incar_ctdl="${incar_ctd%/*}/.incar_dirs.$$"
  incar_ctfl="${incar_ctd%/*}/.incar_files.$$"
  incar_list "$incar_cts" d "$incar_ctdl" && incar_list "$incar_cts" f "$incar_ctfl" || {
    rm -f "$incar_ctdl" "$incar_ctfl"; return 1;
  }
  incar_ctrc=0
  while IFS= read -r incar_ctd1; do
    [ "$incar_ctd1" = "." ] && continue
    incar_mkdirs "$incar_ctd/$incar_ctd1" || { incar_ctrc=1; break; }
  done < "$incar_ctdl"
  if [ "$incar_ctrc" = 0 ]; then
    while IFS= read -r incar_ctf1; do
      cp "$incar_cts/$incar_ctf1" "$incar_ctd/$incar_ctf1" || { incar_ctrc=1; break; }
    done < "$incar_ctfl"
  fi
  rm -f "$incar_ctdl" "$incar_ctfl" 2>/dev/null || true
  return "$incar_ctrc"
}

# Byte-exact tree compare by (relpath|cksum) manifest. Temp manifests are written
# beside $2 (always on a writable volume for our callers), never under /tmp.
incar_manifest() (
  incar_source=$1; incar_list_file=$2
  [ -d "$incar_source" ] && [ ! -L "$incar_source" ] || return 1
  incar_list "$incar_source" f "$incar_list_file.raw" || return 1
  sort "$incar_list_file.raw" > "$incar_list_file" || return 1
  rm -f "$incar_list_file.raw"
  (
    cd "$incar_source" || exit 1
    while IFS= read -r incar_mr; do
      [ -f "$incar_mr" ] && [ ! -L "$incar_mr" ] || exit 1
      incar_sum=$(cksum < "$incar_mr") || exit 1
      printf '%s|%s\n' "$incar_mr" "$incar_sum" || exit 1
    done < "$incar_list_file"
  )
)
incar_same_tree(){
  incar_sma="${2%/*}/.incar_ma.$$"; incar_smb="${2%/*}/.incar_mb.$$"
  incar_manifest "$1" "$incar_sma.list" > "$incar_sma" 2>/dev/null &&
    incar_manifest "$2" "$incar_smb.list" > "$incar_smb" 2>/dev/null &&
    cmp -s "$incar_sma" "$incar_smb"; incar_smrc=$?
  rm -f "$incar_sma" "$incar_smb" "$incar_sma.list" "$incar_smb.list" "$incar_sma.list.raw" "$incar_smb.list.raw" 2>/dev/null || true
  return "$incar_smrc"
}

# Make the in-car partition writable for our folder. Echoes the mode: DIRECT
# (already writable, nothing to undo) or REMOUNTED (we flipped ro->rw; the caller
# must call incar_write_finish to flip it back). Returns 1 if not writable.
# The partition's original mount state is preserved: we only flip back to ro when
# we ourselves flipped it from ro.
incar_probe_write(){
  incar_pwd=$1
  incar_mkdirs "$incar_pwd" || return 1
  incar_pwf="$incar_pwd/.altscreen-incar-probe.$$"
  ( printf '%s\n' probe > "$incar_pwf" ) 2>/dev/null || return 1
  rm -f "$incar_pwf" 2>/dev/null || true
  return 0
}
incar_write_prepare(){
  incar_wpp=${1%/*}
  if incar_probe_write "$incar_wpp"; then printf '%s\n' DIRECT; return 0; fi
  [ "${ALTSCREEN_CHAIN_TESTING:-0}" = 1 ] && return 1
  mount -uw "$INCAR_MOUNTPOINT" 2>/dev/null || return 1
  if incar_probe_write "$incar_wpp"; then printf '%s\n' REMOUNTED; return 0; fi
  mount -ur "$INCAR_MOUNTPOINT" 2>/dev/null || true
  return 1
}
incar_write_finish(){
  [ "${ALTSCREEN_CHAIN_TESTING:-0}" = 1 ] && return 0
  [ "${1:-}" = REMOUNTED ] && mount -ur "$INCAR_MOUNTPOINT" 2>/dev/null
  return 0
}

# INSTALL: mirror the completed SD backup ($1) into the in-car copy ($2).
# Parameters: verified SD backup, in-car destination. Returns: zero only after
# durable publication. Callers decide whether failure must stop the operation.
incar_mirror(){
  incar_msd=$1; incar_mroot=$2
  if ! incar_valid "$incar_msd"; then
    incar_log "INCAR_BACKUP=SKIP reason=sd_backup_incomplete path=$incar_mroot (non-fatal)"
    return 1
  fi
  incar_mmode=$(incar_write_prepare "$incar_mroot") || {
    incar_log "INCAR_BACKUP=SKIP reason=incar_not_writable path=$incar_mroot (non-fatal)"
    return 1
  }
  incar_mtmp="${incar_mroot}.new.$$"
  rm -rf "$incar_mtmp" 2>/dev/null || true
  if incar_mkdirs "$incar_mtmp" &&
     incar_copy_tree "$incar_msd" "$incar_mtmp" &&
     incar_same_tree "$incar_msd" "$incar_mtmp" && incar_valid "$incar_mtmp" && incar_sync; then
    incar_previous="${incar_mroot}.previous"
    if [ ! -e "$incar_mroot" ] && [ -e "$incar_previous" ]; then
      mv "$incar_previous" "$incar_mroot" || { incar_write_finish "$incar_mmode"; return 1; }
    fi
    [ ! -e "$incar_previous" ] || rm -rf "$incar_previous" || { incar_write_finish "$incar_mmode"; return 1; }
    if [ -e "$incar_mroot" ]; then
      mv "$incar_mroot" "$incar_previous" || { incar_write_finish "$incar_mmode"; return 1; }
    fi
    if mv "$incar_mtmp" "$incar_mroot" && incar_sync && incar_valid "$incar_mroot"; then
      incar_log "INCAR_BACKUP=MIRRORED path=$incar_mroot mode=$incar_mmode"
      incar_write_finish "$incar_mmode"
      return 0
    else
      [ -e "$incar_mroot" ] || { [ ! -e "$incar_previous" ] || mv "$incar_previous" "$incar_mroot"; }
      incar_log "INCAR_BACKUP=SKIP reason=publish_failed path=$incar_mroot (non-fatal)"
    fi
  else
    rm -rf "$incar_mtmp" 2>/dev/null || true
    incar_log "INCAR_BACKUP=SKIP reason=copy_or_verify_failed path=$incar_mroot (non-fatal)"
  fi
  incar_write_finish "$incar_mmode"
  return 1
}

# RESTORE: rebuild the SD backup ($2) from the in-car copy ($1) when the SD copy
# is missing/damaged. Writes only to the SD (already writable during RESTORE).
# Returns 0 only when the SD backup is valid afterwards.
incar_rehydrate(){
  incar_rroot=$1; incar_rsd=$2
  incar_valid "$incar_rroot" || return 1
  incar_rtmp="${incar_rsd}.incar.$$"
  rm -rf "$incar_rtmp" 2>/dev/null || true
  incar_mkdirs "$incar_rtmp" || { rm -rf "$incar_rtmp" 2>/dev/null || true; return 1; }
  if incar_copy_tree "$incar_rroot" "$incar_rtmp" &&
     incar_same_tree "$incar_rroot" "$incar_rtmp" && incar_valid "$incar_rtmp" && incar_sync; then
    # Preserve damaged evidence until verified replacement has been published.
    incar_rprevious="${incar_rsd}.before-rehydrate.$$"
    [ ! -e "$incar_rprevious" ] || return 1
    if [ -e "$incar_rsd" ]; then mv "$incar_rsd" "$incar_rprevious" || return 1; fi
    if mv "$incar_rtmp" "$incar_rsd" && incar_sync; then
      incar_valid "$incar_rsd" && return 0
    fi
    [ -e "$incar_rsd" ] || { [ ! -e "$incar_rprevious" ] || mv "$incar_rprevious" "$incar_rsd"; }
  fi
  rm -rf "$incar_rtmp" 2>/dev/null || true
  return 1
}

# RESTORE success: remove the in-car copy so no residue is left on the OEM
# partition. Best-effort; never fatal.
incar_remove(){
  if [ "${ALTS_UPGRADE_RETAIN_BACKUP:-0}" = 1 ]; then
    incar_log "INCAR_BACKUP_CLEANUP=RETAINED reason=UPGRADE_RECOVERY_COPY"
    return 0
  fi
  incar_xroot=$1
  [ -e "$incar_xroot" ] || { incar_log "INCAR_BACKUP_CLEANUP=ABSENT path=$incar_xroot"; return 0; }
  incar_xmode=$(incar_write_prepare "$incar_xroot") || {
    incar_log "INCAR_BACKUP_CLEANUP=SKIP reason=incar_not_writable path=$incar_xroot (non-fatal)"
    return 0
  }
  if rm -rf "$incar_xroot" "${incar_xroot}.previous" 2>/dev/null && [ ! -e "$incar_xroot" ]; then
    incar_sync
    incar_log "INCAR_BACKUP_CLEANUP=REMOVED path=$incar_xroot"
  else
    incar_log "INCAR_BACKUP_CLEANUP=RETAINED reason=remove_failed path=$incar_xroot (non-fatal)"
  fi
  incar_write_finish "$incar_xmode"
  return 0
}
