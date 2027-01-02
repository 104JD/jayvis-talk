# MyJayvis

A hands-free Android voice assistant for English, Hindi and Hinglish. Free-form conversation uses Gemini first. Fixed commands always run locally, and the app continues to work offline when Gemini is unavailable.

## Version 1.4.1
- The app is now named **MyJayvis**. It installs over the previous version and keeps existing settings and voice enrolment.
- With the screen off, MyJayvis listens on the device for "Jayvis", "MyJayvis", "get up Jayvis" and "hey Jayvis". It replies "Yes ma'am?" and waits for a command. A command said in the same breath, such as "MyJayvis play YouTube", runs immediately.
- If voice enrolment is enabled, the wake word uses voice verification.
- MyJayvis tries to restart listening after the phone restarts and after app updates. Android 14 and newer may block background microphone access; in that case, tap the notification to resume.
- Settings → Hands-free setup checklist contains microphone, notification, battery, overlay, full-screen alert and phone-specific autostart settings.
- Always listening keeps the CPU awake and therefore uses more battery than the previous standby mode.
- Speech and microphone audio follow a connected Bluetooth headset or car audio and return to the phone when Bluetooth disconnects.
- The main off button, the notification's **Stop** action, "Jayvis off", "MyJayvis off", "band karo" and "stop listening" stop speech and wake-word listening until MyJayvis is switched back on. Volume down or tapping the notification while it is speaking stops the current utterance.

## Version 1.4.0
- On supported phones, Gemini Nano runs on the device through Android AICore using ML Kit GenAI Prompt API 1.0.0. No API key is needed. If a supported model is missing, the app starts downloading it in the background.
- Optional cloud Gemini is used only after you save your own API key in Settings. You can remove the key there. Cloud and on-device requests time out after 8 seconds. Any failure silently falls back to the offline commands.
- Fixed commands, including alarms, timers, dialing, opening apps, classes and turning MyJayvis off, always use the offline handler.
- The chip on the main screen shows **Gemini on-device**, **Gemini cloud** or **Offline commands**. It indicates which mode will answer free-form conversation.
- Gemini Nano requires Android 8 or later and a [supported device](https://developers.google.com/ml-kit/genai), mainly recent Pixel, Samsung Galaxy S and Z, and selected other models. Android may block on-device Gemini while MyJayvis is in the background.
- Vosk recognizes speech on the phone from the direct AudioRecord stream. Fixed commands use restricted grammars; free-form conversation uses broader on-device recognition when Gemini is available.
- Cloud Gemini receives the text of free-form conversation only when you have saved a key and on-device Gemini is unavailable.
- On-device voice matching, noise suppression and Bluetooth audio routing are retained.
- The off switch, Test mic, calendar reminders and Play lecture button remain available.

## What MyJayvis can do

MyJayvis works offline. No account or API key is needed. Say "MyJayvis", wait for the reply, then say a command. You can also say the wake word and the command together, or tap the sun.

• Today's classes / आज की क्लास
• Tomorrow's classes / कल की क्लास
• What's next / अगला क्या है
• Play / play lecture / लेक्चर चलाओ — opens the current reminder's link.
• Set alarm at five thirty AM / सुबह पाँच बजे अलार्म लगा दो
• Timer ten minutes / दस मिनट का टाइमर
• Remind me at five PM to drink water / मुझे पाँच बजे याद दिलाना पानी पीना
• Remind me in ten minutes to take my medicine
• Open YouTube / open WhatsApp / open Geo7
• Dial one two three / एक दो तीन पर कॉल करो — opens the phone dialer; tap call to place the call.
• Repeat / दोबारा
• Story / कहानी सुनाओ — four Hindi bedtime stories, in turn.
• Stop / बस — ends this conversation.
• MyJayvis off / बंद करो — turns MyJayvis off.

Say AM or PM, or morning or evening, to choose the exact time. Without either, MyJayvis uses the next matching time. Tomorrow's reminders can start with "remind me tomorrow at…".

Before every reminder or class announcement, MyJayvis asks, "Ma'am, can I talk to you?" Say yes, haan, ok or हाँ to hear it. Say no or बाद में to skip it. If you don't answer within 15 seconds, MyJayvis stops silently.

Class information comes from [jayvis-day] calendar events saved on your phone. Spoken replies need an installed offline Android voice. Install English and Hindi voices in your phone's text-to-speech settings.

Offline recognition understands a fixed set of commands. Mixed English and Hindi in one sentence may not be recognized; try the full Hindi or full English version. Custom reminders use common words such as drink water, take medicine, study, and call home.

To let MyJayvis open lectures, apps, alarms and timers while another app is on screen, allow "Open apps and lectures in background" in Settings. Opening YouTube and online lectures still needs internet.

Romanized Hinglish text such as "aaj ki class", "kal ki class", "agla kya hai", "dobara" and "band karo" is also understood by the command parser.

If a time has no AM/PM or morning/evening, MyJayvis chooses the next matching time. Alarms and timers use the phone's Clock app. Voice-created reminders are stored on the phone and restored after restarting.

## Calendar
Calendar events must have a description starting with [jayvis-day]. Each following line is `HH:MM | text [optional URL]`. Times are India Standard Time.

## Setup
1. Install the APK and allow microphone, calendar and notification permissions.
2. Install offline English and Hindi voices through Settings → Offline voice settings.
3. Allow exact alarms and unrestricted battery use for reliable reminders.
4. Optionally allow MyJayvis to open apps and lectures in the background. Otherwise, when Android restricts background launches, MyJayvis shows a notification that you can tap.

If MyJayvis is turned off, it does not listen or speak. A silent notification appears for a scheduled reminder, and its content is shown only after you choose to reveal it.

## Licenses
- Vosk and both speech models: Apache 2.0. See app/src/main/assets/vosk-license.txt.
- XZ for Java, used to unpack the speech models: 0BSD.
- ML Kit GenAI: ML Kit Terms of Service and ML Kit GenAI API Additional Terms of Service.
- Speaker model: see app/src/main/assets/speaker-license.txt.

## Build
```bash
gradle testDebugUnitTest assembleRelease
```
