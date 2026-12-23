# Connect to the ECU and tune live

[繁體中文](live-tuning.md)

> **Read this first**: everything that writes to the ECU (live writes, writing the whole tune to the ECU, restoring from a backup, restoring the stock tune, changing the tuning password, the QB flash) **has not been tested on a real vehicle; use it at your own risk**. Changing tables changes how the engine runs. Tune somewhere safe with the bike stopped; you are responsible for your settings. Before your first use, make sure you know where the backup is and how to restore it.

## Before connecting

1. If you have **the tune file for this bike's ECU** (same model and version), open it in XenoBrex first.
   - If the model or version differs from the ECU, an "ECU read-only" dialog shows the reason; tuning writes are not opened on this connection and the dialog only offers Disconnect. Open the right file instead.
   - You can also connect without a tune file: XenoBrex reads the ECU's identity, IO configuration and whole calibration and makes a new tune file from the template in the XTune package you imported; no network is needed. The new file is kept only after the whole read-back succeeded and the backup was saved; if either fails, the connection is closed and no new file is left. A new file that is kept is not saved to disk yet, so remember to click "Save". The first save of such a file, wherever you save it, only creates a new file and never replaces an existing one: if you pick a name that exists you are asked for another (Save as on the iPad adds a number to the name instead), and the desktop app cannot save it to a disk without hard links (FAT/exFAT sticks, some network drives), so save to the computer's own disk first. If it says there is no template, import your XTune package again (Settings → Definitions and keys; if you use a definitions folder you chose yourself, importing does not change that folder: put the template file there yourself, then choose that folder again or restart the app).
   - Until the definitions are set up you see the setup screen and there is no "Connect ECU" button: finish the setup first (see [Getting started](getting-started.en.md#2-import-the-definitions-and-keys)).
2. Close XTune on your phone (or turn off the phone's Wi-Fi). The ECU accepts only one connection at a time.
3. Turn the key on and connect your computer (on the iPad version, the iPad itself) to the ECU's Wi-Fi, the same network your phone joins for XTune.

## Connect

Click "Connect ECU" in the toolbar:

![Connect ECU](images/xb-connect-en.png)

- **ECU address**: `192.168.88.88` by default; usually you don't need to change it.
- **ECU password**: leave it empty if you never changed it (factory default `888888`).

After you click "Connect", XenoBrex:

1. Reads the whole calibration from the ECU (a minute or two).
2. Saves a **backup of the original values** and checks that it reads back. If the calibration could not be read completely, or the backup was not made (it could not be saved or did not check out), tuning writes are not opened: with a tune file open, an "ECU read-only" dialog shows the reason and only offers Disconnect; when connecting without a file the connection is closed. If the connection drops in the middle of the read-back, the connection fails whether or not a file is open.
3. Compares it with the open file.

### If "The ECU's values differ from the file" appears

The ECU's values are not the same as the file you opened. Both sides must match before you can tune live:

- **Use the ECU's values**: the editor switches to what is on the ECU, and the ECU is not changed. Choose this on your first connection, or whenever you are not sure which side is newer.
- **Write the file to the ECU**: writes the tables that differ from the file to the ECU.

## Live tuning

Once connected, edit a table; about 1.2 seconds after you stop, the edit is written to the ECU and read back to confirm. It goes to the ECU's memory and takes effect at once; the ECU usually keeps it at key-off, but this is not guaranteed.

Tables with a cursor (such as the main fuel table) mark where the engine is right now.

While connected, the toolbar has a few more buttons:

- **Write to ECU**: writes the whole current content to the ECU's flash so it stays after key-off. Don't turn the key off or start the engine while it is writing.
- **Restore…**: accepts only the original backup made by this connection and writes it back row by row, reading each row back. Tables the ECU had already refused are not written back (their backup values are skipped; a learning switch among them is still confirmed to be off first). The restore first switches learning functions such as auto-tune off and switches them back as in the backup at the very end; as soon as one step fails (learning cannot be switched off; a table cannot be read, is refused, cannot be written or reads back differently; or a learning switch is not among the values to be written back) it stops, writes no further table and shows "ECU recovery required". Part of the backup may already have been written by then and learning may be left off; if a learning switch has no backup value to write back but is already off, the other tables may all be written first and the restore stops only at the end because of that switch; if learning cannot be switched off, none of the other tables is written.
- **Factory tune…**: gets the stock tune for this vehicle and version from aRacer's official server (needs a network connection; a file already downloaded and checked is reused), tells you how many tables differ from what is in the editor now and, after you confirm, writes the whole calibration to the ECU's flash and reads it back to verify. The firmware is not touched; tables the ECU refused, tables whose write failed or read back differently, tables locked until they are re-read, tables still marked because an out-of-range edit was not sent, and tables that would be changed to out-of-range values keep the ECU's current values (the count covers only tables that were read when you connected). If this write would newly switch a function on while a function it conflicts with is still on afterwards, and that combination is not what the stock file contains (for example the stock file switches auto-tune on while wideband closed loop is still on in a table that keeps the ECU's value, a table the whole-image write does not carry, or one the stock file does not contain), the write does not start and you are told which two (a combination that was already on together on the ECU is not part of this check); switch the one that is still on off on the ECU first, make sure it was accepted, then try again. If it cannot be switched off, this function cannot be used this time. The backup named in the confirmation holds the ECU's values from when this connection started, not anything changed since; after the write has been verified, the editor shows the values actually written and verified (tables in the stock file that the whole-image write does not carry, because they are not part of the ECU's calibration or are not packed for this version, are not written, and their stock values are not put into the editor).
- **Password…**: changes the tuning password (6 digits). Write the new one down: XenoBrex cannot recover or reset a forgotten password (a QB flash also needs you to be logged in first).
- **QB…** (experimental; switch it on in Settings → Experimental first): erases the ECU and flashes aRacer's official firmware, IO configuration and stock tune. If it is interrupted or fails, the ECU may need to be flashed again before it will boot; a flash can only be started after logging in and reading the ECU's identity, so XenoBrex cannot flash an ECU that can no longer be logged in to.

When you are done, wait until "sending" disappears from the status bar (an edit is sent about 1.2 seconds after you stop and is then read back), and check that the status bar shows no "tables with problems" (a table the ECU refused, read back differently or failed to write is not confirmed as written, and may be only partly written), then click "Disconnect". Changes not yet sent are not sent on disconnect; they stay in the editor only. An empty status bar does not prove every edit was confirmed either; to be sure, connect again: connecting reads the whole calibration back, compares it with the file and tells you if they differ.

## Where the backups are

Every connection that reads the whole calibration back successfully saves and checks a backup of the original values (an incomplete read-back saves none; if the backup cannot be saved or does not check out, tuning writes are not opened on this connection):

| System | Location |
|---|---|
| Windows | `%APPDATA%\XenoBrex\ecu-backups` |
| macOS | `~/Library/Application Support/XenoBrex/ecu-backups` |
| Linux | `~/.config/xenobrex/ecu-backups` |
| iPad | Files app → On My iPad → XenoBrex → `ECU backups` |

On the desktop you can change the folder in Settings → ECU; on the iPad it is always the folder above.

## If "ECU recovery required" appears

Writing the whole tune to the ECU, the factory tune or a backup restore did not finish: the ECU stopped answering, refused a write, a read-back did not verify, or the last check made after taking the connection and before writing did not pass (nothing has been written in that case). XenoBrex stops, disconnects and shows this message, which gives the reason and where the backup is. The same message is shown when the connection is lost during live tuning while some edits were not yet confirmed as written (or when the iPad app went to the background, sent the queued edits and disconnected, and some edits are still unconfirmed). Then:

1. **Don't ride the bike yet.**
2. Keep the backup file named in the message (it is a tune file). After you reconnect, Restore… on the toolbar accepts only the backup made by the new connection, not this one.
3. Connect again (it only reads first). If "The ECU's values differ from the file" appears, don't press either button yet; take a screenshot.
4. Report it in [Discussions](https://github.com/xeno-hf/XenoBrex/discussions) or as an [Issue](https://github.com/xeno-hf/XenoBrex/issues), with the screenshot and the log file:
   - Windows: `%APPDATA%\XenoBrex\logs\xenobrex.log`
   - macOS: `~/Library/Application Support/XenoBrex/logs/xenobrex.log`
   - Linux: `~/.config/xenobrex/logs/xenobrex.log`
5. If needed, you can also write back a tune you saved before with XTune, the usual way.

## See also

- [Getting started](getting-started.en.md)
- [FAQ](faq.en.md)
