# FAQ

[繁體中文](faq.md)

### Is XenoBrex free? Is it related to aRacer?

It is free and open source under GPL-3.0. It is an unofficial third-party tool, not affiliated with or authorised by aRacer.

### Why do I have to supply the definitions and keys myself?

They belong to aRacer, so we don't distribute them. Import them from your own XTune installer; see [Getting started](getting-started.en.md#2-import-the-definitions-and-keys).

### Can it unlock functions aRacer has not enabled for my model?

No. XenoBrex has no function for unlocking paid features or changing activation codes. Changing the tuning password and the QB flash (experimental) are separate functions; QB flashes aRacer's official firmware and stock tune for your vehicle.

"Show advanced tables" only lists tables the definition already has for your model that XTune doesn't show.

### Will aRacer detect it and lock my ECU?

We can't promise what aRacer will do in the future, but here is what we know:

- XenoBrex talks to the ECU the same way XTune does: same login, same table reads and writes.
- We have not found anything in the ECU that records which app wrote a value.
- Editing a tune file on the computer doesn't touch the ECU at all.

What we can't rule out is a future XTune or firmware update changing things, so keep the backup saved when you connect. If you want to be extra careful, edit files first and only write to the ECU when you are comfortable.

### I can't find "Connect ECU"

Until the definitions are set up you see the setup screen, which has no such button: finish the setup first; see [Getting started](getting-started.en.md#2-import-the-definitions-and-keys). After that, open your tune file if you have one; if not, you can connect directly and XenoBrex makes a new one from the XTune template (if it says there is no template, import your XTune package again; with a definitions folder you chose yourself, put the template file there yourself and choose that folder again). See [Connect to the ECU](live-tuning.en.md#before-connecting).

### It can't connect to the ECU

- Is your computer on the ECU's Wi-Fi, and is the key on?
- Is XTune closed on your phone? The ECU accepts only one connection at a time.
- If you changed the password, enter that password.

### Is there a phone version?

Yes, [ReX](https://github.com/xeno-hf/ReX) (Android / iOS): live dashboard, recording and live tuning. Pairing and syncing ReX with XenoBrex is available on Android only for now.

### I have an idea or found a problem

- Questions, ideas, sharing: [Discussions](https://github.com/xeno-hf/XenoBrex/discussions)
- A confirmed bug: an [Issue](https://github.com/xeno-hf/XenoBrex/issues), with a screenshot and the log file (see [where the log is](live-tuning.en.md#if-ecu-recovery-required-appears)).
