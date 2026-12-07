# P1002 Wireless CarPlay trial sources

The target firmware is `MHI2Q_CN_AUG22_P1002` (MU1002). The production AltScreen JAR, cluster map renderer and wheel zoom stay in `Toolbox/carplay_alt_screen/`. The LuKa wireless trial installer changes the receiver, Bluetooth integration, SI integration and boot configuration. Its package builder checks that no HMI files enter the wireless overlay.

## LuKa wireless port

The receiver was rebuilt from LuKa commit `af192489df6009d98c67c0799f0ac64384d2f446` with the QNX 6.5 ARMv7 toolchain. The reference release is `MHI2Q-2026-12-06`, with Bluetooth graft, SI adapter and wireless daemon build `10b873f3a6376edc57ddcb06da6e89f1f94eb98a`. Apply `luka/p1002-luka-si-listener.patch` to the matching SI source. It selects the P1002 listener dispatch slot only when the verified controller, registration array, dispatch address and vtable match.

`luka/assemble-p1002-luka.py` builds the SD overlay from the reference release, the matching local QNX receiver build and the firmware-specific inputs. It requires the existing stock-file manifests and configuration candidates from the target unit. `luka/trial-install.sh` is the preflight, install and rollback entry point used by that overlay. The shell installer and package checks are beside the assembler. See [LuKa upstream](https://github.com/luka-dev/mib2q-carplay-rgi/tree/af192489df6009d98c67c0799f0ac64384d2f446) and its [reference release](https://github.com/luka-dev/mib2q-carplay-rgi/releases/tag/MHI2Q-2026-12-06).

## V4.2 receiver rebuild

Build the r3-derived receiver from LuKa commit `d2cfa14159789e84bfa57cfc7b50d9c0aa37dd1a` with QNX 6.5 ARMv7. Apply `luka/p1002-v41-private111.patch`, `luka/p1002-v41-oem-map-bus.patch` and `../connection-bluetooth-policy.patch` in that order and run upstream `scripts/build_hook_wireless.sh`. The build keeps the r3 public export and library dependency sets. Pass `build/wireless/libcarplay_hook.so` to `Tools/build_v42_sd.py --wireless-hook` alongside the wired build and the r1, r2 and r3 manifests and payloads.

The Bluetooth policy defaults to retaining the connection. The hook reads `connection.disconnect_bluetooth` from the menu overrides when creating a new wireless session. When enabled, the stock `disableBluetooth` request still passes through LuKa's bidirectional Wi-Fi iAPChannel check. The r3 vehicle trace shows an early request being deferred with no transmitted or received Wi-Fi iAP frames. Sustained projection and reconnection with the setting enabled still require a vehicle run. [Upstream iAPChannel source](https://github.com/luka-dev/mib2q-carplay-rgi/blob/d2cfa14159789e84bfa57cfc7b50d9c0aa37dd1a/hook/wireless/iap_channel.c)

## Stock210 diagnostics

`stock210/` holds the earlier SI-owned receiver and the DIO compatibility work used for diagnosis. The associated firmware profile generation, source staging, QNX linking and host replay tools are under `Tools/`. `Tools/stage_p1002_qnx_runtime.py` generates the staging manifest from a pinned upstream checkout and local firmware inputs. The `--with-si-transport` variant stages the SI/DIO source used by this snapshot.

The LuKa-derived sources and their corresponding notices are licensed under GPL-3.0-or-later. See [LuKa license](luka/LICENSE.LuKa) and the [stock210 notice](stock210/NOTICE.md). Firmware images, working configurations, certificates, pairing records and trial bundles are local inputs or build products.
