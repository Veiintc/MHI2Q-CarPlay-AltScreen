P1002 Console Keys Vehicle Trial

1. Extract the archive into a folder named P1002-Console-Keys at the root of
   the SD card. Keep payload/ and both shell scripts together.
2. Connect the SD card to the vehicle and open a QNX shell through SSH. Run the
   INSTALL.sh command listed in the trial instructions.
3. The script refuses an unexpected active JAR,
   verifies the original and trial bytes, remounts /mnt/app read-only, and prints
   INSTALL_FILES_VERIFIED only after readback.
4. Reboot the MMI manually after that message. The console shortcut menu remains
   disabled until enabled in CarPlay Settings.
5. Run RESTORE.sh from the same folder to restore the original JAR and remove
   the added configuration helper. Reboot after RESTORE_FILES_VERIFIED.

The package contains the original active JAR as a rollback reference. It does
not include an automatic boot hook or a diagnostic tracer.

SHA-256 values are in SHA256SUMS.txt. The trial JAR is the host-verified
159-class major-46 build. Vehicle startup, page switching and native dot
rendering still require manual verification.
