# Jayvis Talk

A zero-touch, hands-free Android voice assistant and Chief of Staff powered by the Google Gemini API free tier, direct microphone recording, and Android TextToSpeech. Google's speech engine is an optional fallback in Settings.

## Highlights
- **Zero-touch reminders + auto-listen:** Reads today's `[jayvis-day]` calendar event (`HH:MM | text [optional URL]`), schedules exact alarms, raises `USAGE_ALARM` volume to max while speaking, restores volume, and immediately listens (~18 s) with no button press.
- **Voice URL playback:** If a reminder includes a URL (such as a YouTube lecture), simply say **"play"** to open it.
- **Hands-free wake phrase:** Continuous foreground listening for **"Jayvis"** (with an easy toggle in Settings).
- **Bilingual Indian voice:** Supports `en-IN`, `hi-IN`, and automatic English/Hindi/Hinglish switching at a calm `0.9x` speaking rate.
- **Calm pastel + vivid sunrise UI:** Creamy off-white canvas (`#FFF9F2`), soft pastel cards, vivid accent pops, and a gently breathing sun orb that shifts color for listening, thinking, and speaking.
- **Private & ₹0 cost:** Bring your own free Gemini API key (`aistudio.google.com/apikey`), stored locally in `EncryptedSharedPreferences`. No personal data or keys are bundled in the app or repo.

## Version 1.2.0
- **On/off:** Use the main-screen switch, **Turn off** in the notification, or say "Jayvis off", "band karo", or "stop listening". While off, the microphone is released. Class announcements are still spoken; other reminders appear as notifications.
- **My voice:** Learn your voice with three sentences. Matching runs on the phone and the profile is never uploaded. Adjust the match setting or disable **Ignore other voices**. While voice matching is on, Jayvis uses its direct recorder instead of the optional Google speech engine.
- **Permission before reminders:** Jayvis first asks "Can I talk to you, ma'am?". A refusal snoozes the reminder for 10 minutes; no answer for 15 seconds shows a notification. Class announcements and lines marked **[class]** or **[direct]** are spoken immediately. Add **[ask]** to force a line to ask first.
- **Bluetooth:** Speech and, when available, microphone input switch to connected Bluetooth audio. A silent Bluetooth microphone falls back to the phone microphone while speech remains on Bluetooth.
- Speaker model attribution and license: `app/src/main/assets/speaker-license.txt`.

## Build
```bash
./gradlew testDebugUnitTest assembleRelease
```
