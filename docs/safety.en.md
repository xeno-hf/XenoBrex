# Write protection and limits

[繁體中文](safety.md)

- Connecting reads the whole calibration back first; tuning writes (table edits, whole-table writes, Write to ECU, backup restore, factory tune) open only after a complete read-back has been backed up and the backup checked. Nothing is written if the tune version or model differs from the ECU; tables the ECU refuses are no longer sent to it (edits to them stay in the file only); you can write back the complete backup verified on this connection.
- Changing tables changes how the engine runs. Tune somewhere safe with the vehicle stopped; you are responsible for your settings.
- **Everything that writes to the ECU (live tuning, whole-calibration write, backup restore, stock tune restore, tuning password change, QB flash) has not been tested on a real vehicle; use it at your own risk.** Before first use, confirm your backup and restore flow.
- The QB flash erases the ECU and then writes the official firmware and stock tune; the tuning password is expected to go back to the factory 888888 (the app does not check this). If it is interrupted or fails, the ECU may need to be flashed again before it will boot. A flash can only be started after logging in and reading the ECU's identity, so XenoBrex cannot flash an ECU that can no longer be logged in to.
- During a QB flash, make sure this ECU is the only one on the Wi-Fi: another ECU of the same model taking over the same connection is not detected (a reconnect does stop the flash), and after the firmware stage, when the ECU restarts, its identity is not confirmed again before the IO configuration and calibration are written.
- The iPad version has not been run on a physical iPad and has never been connected to an ECU.
