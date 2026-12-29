# Jayvis Talk

A zero-touch, hands-free Android voice assistant and Chief of Staff powered by the Google Gemini API free tier, direct microphone recording, and Android TextToSpeech. Google's speech engine is an optional fallback in Settings.

## Highlights
- **Zero-touch reminders + auto-listen:** Reads today's `[jayvis-day]` calendar event (`HH:MM | text [optional URL]`), schedules exact alarms, raises `USAGE_ALARM` volume to max while speaking, restores volume, and immediately listens (~18 s) with no button press.
- **Voice URL playback:** If a reminder includes a URL (such as a YouTube lecture), simply say **"play"** to open it.
- **Hands-free wake phrase:** Continuous foreground listening for **"Jayvis"** (with an easy toggle in Settings).
- **Bilingual Indian voice:** Supports `en-IN`, `hi-IN`, and automatic English/Hindi/Hinglish switching at a calm `0.9x` speaking rate.
- **Calm pastel + vivid sunrise UI:** Creamy off-white canvas (`#FFF9F2`), soft pastel cards, vivid accent pops, and a gently breathing sun orb that shifts color for listening, thinking, and speaking.
- **Private & ₹0 cost:** Bring your own free Gemini API key (`aistudio.google.com/apikey`), stored locally in `EncryptedSharedPreferences`. No personal data or keys are bundled in the app or repo.

## Build
```bash
./gradlew testDebugUnitTest assembleRelease
```
