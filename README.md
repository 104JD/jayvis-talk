# Jayvis Talk

A hands-free, fully offline Android voice assistant with fixed voice commands in English and Hindi. It needs no account or API key.

## Version 1.3.0
- Gemini and all cloud AI features have been removed. The app does not request internet permission.
- Vosk recognizes speech from the existing direct AudioRecord stream using restricted command grammars. Both small models, Indian English (vosk-model-small-en-in-0.4) and Hindi (vosk-model-small-hi-0.22), are included and unpacked on first use.
- On-device voice matching, noise suppression and Bluetooth audio routing are retained.
- The off switch, Test mic, calendar reminders and Play lecture button remain available.

## What Jayvis can do

Jayvis works offline. No account or API key is needed. Say "Jayvis", wait for the reply, then say a command. You can also say the wake word and the command together, or tap the sun.

• Today's classes / आज की क्लास
• Tomorrow's classes / कल की क्लास
• What's next / अगला क्या है
• Play / play lecture / लेक्चर चलाओ — opens the current reminder's link.
• Set alarm at five thirty AM / सुबह पाँच बजे अलार्म लगा दो
• Timer ten minutes / दस मिनट का टाइमर
• Remind me at five PM to drink water / मुझे पाँच बजे याद दिलाना पानी पीना
• Remind me in ten minutes to take my medicine
• Open YouTube / open WhatsApp / open Geo7
• Repeat / दोबारा
• Story / कहानी सुनाओ — four Hindi bedtime stories, in turn.
• Stop / बस — ends this conversation.
• Jayvis off / बंद करो — turns Jayvis off.

Say AM or PM, or morning or evening, to choose the exact time. Without either, Jayvis uses the next matching time. Tomorrow's reminders can start with "remind me tomorrow at…".

Before every reminder or class announcement, Jayvis asks, "Ma'am, can I talk to you?" Say yes, haan, ok or हाँ to hear it. Say no or बाद में to skip it. If you don't answer within 15 seconds, Jayvis stops silently.

Class information comes from [jayvis-day] calendar events saved on your phone. Spoken replies need an installed offline Android voice. Install English and Hindi voices in your phone's text-to-speech settings.

Offline recognition understands a fixed set of commands. Mixed English and Hindi in one sentence may not be recognized; try the full Hindi or full English version. Custom reminders use common words such as drink water, take medicine, study, and call home.

To let Jayvis open lectures, apps, alarms and timers while another app is on screen, allow "Open apps and lectures in background" in Settings. Opening YouTube and online lectures still needs internet.

Romanized Hinglish text such as "aaj ki class", "kal ki class", "agla kya hai", "dobara" and "band karo" is also understood by the command parser.

If a time has no AM/PM or morning/evening, Jayvis chooses the next matching time. Alarms and timers use the phone's Clock app. Voice-created reminders are stored on the phone and restored after restarting.

## Calendar
Calendar events must have a description starting with [jayvis-day]. Each following line is `HH:MM | text [optional URL]`. Times are India Standard Time.

## Setup
1. Install the APK and allow microphone, calendar and notification permissions.
2. Install offline English and Hindi voices through Settings → Offline voice settings.
3. Allow exact alarms and unrestricted battery use for reliable reminders.
4. Optionally allow Jayvis to open apps and lectures in the background. Otherwise, when Android restricts background launches, Jayvis shows a notification that you can tap.

If Jayvis is turned off, it does not listen or speak. A silent notification appears for a scheduled reminder, and its content is shown only after you choose to reveal it.

## Licenses
- Vosk and both speech models: Apache 2.0. See app/src/main/assets/vosk-license.txt.
- XZ for Java, used to unpack the speech models: 0BSD.
- Speaker model: see app/src/main/assets/speaker-license.txt.

## Build
```bash
gradle testDebugUnitTest assembleRelease
```
