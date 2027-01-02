package com.jayvis.talk.core

object OfflineContent {
    data class Story(val title: String, val text: String)

    val stories = listOf(
        Story(
            "प्यासा कौआ",
            """एक गाँव में एक कौआ रहता था। एक दिन बहुत गर्मी थी और उसे बहुत प्यास लगी। वह पानी की तलाश में बहुत दूर तक उड़ा। अचानक उसे एक बगीचे में एक घड़ा दिखाई दिया। घड़े के अंदर बहुत कम पानी था और कौए की चोंच पानी तक नहीं पहुँच रही थी। कौए ने हार नहीं मानी। उसने पास पड़े छोटे-छोटे कंकड़ उठाए और एक-एक करके घड़े में डाल दिए। धीरे-धीरे पानी ऊपर आ गया। कौए ने खूब पानी पिया और पेड़ पर आराम करने चला गया। कोशिश करते रहो और समझदारी से काम लो। शुभ रात्रि, अब आराम से सो जाओ।"""
        ),
        Story(
            "खरगोश और कछुआ",
            """एक जंगल में एक खरगोश और एक कछुआ रहते थे। खरगोश को अपनी तेज़ दौड़ पर बहुत गर्व था। एक दिन कछुए ने उससे दौड़ लगाने को कहा। दोनों एक साथ दौड़ने लगे। खरगोश बहुत आगे निकल गया। उसने सोचा, कछुआ तो बहुत धीमा है, थोड़ी देर आराम कर लूँ। वह एक पेड़ के नीचे सो गया। कछुआ धीरे-धीरे चलता रहा और कभी नहीं रुका। जब खरगोश जागा, तब तक कछुआ दौड़ पूरी कर चुका था। लगातार मेहनत करने वाला व्यक्ति अपने लक्ष्य तक पहुँच जाता है। शुभ रात्रि, अब आराम से सो जाओ।"""
        ),
        Story(
            "नन्हा तारा",
            """आसमान में एक नन्हा तारा रहता था। उसे लगता था कि उसकी रोशनी बहुत छोटी है। एक रात चाँद ने उससे पूछा, तुम उदास क्यों हो? नन्हे तारे ने कहा, मेरी रोशनी चाँद जैसी बड़ी नहीं है। चाँद मुस्कुराया और बोला, नीचे देखो, एक छोटी बच्ची तुम्हें देखकर खुश हो रही है। तारे ने देखा कि बच्ची खिड़की से उसे देखकर हाथ हिला रही थी। तारे ने भी खुशी से अपनी आँखें झपकाईं। हर किसी की अपनी रोशनी खास होती है। सारे तारे मिलकर चमकते रहे और पूरी धरती शांति से सो गई। शुभ रात्रि, अब आराम से सो जाओ।"""
        ),
        Story(
            "चींटी और कबूतर",
            """एक चींटी नदी के किनारे पानी पी रही थी। अचानक वह फिसलकर पानी में गिर गई। पास के पेड़ पर बैठे कबूतर ने यह देखा। उसने एक पत्ता तोड़कर पानी में गिरा दिया। चींटी पत्ते पर चढ़ गई और किनारे पहुँच गई। कुछ दिनों बाद एक शिकारी उसी कबूतर को पकड़ने आया। चींटी ने शिकारी के पैर पर काट लिया। शिकारी चौंक गया और कबूतर उड़कर सुरक्षित निकल गया। छोटा या बड़ा, कोई भी मदद कर सकता है, और मदद का बदला देना चाहिए। शुभ रात्रि, अब आराम से सो जाओ।"""
        )
    )

    const val HELP = """MyJayvis works without an account or API key. For free-form conversation it uses Gemini on supported phones, then optional cloud Gemini if you saved a key in Settings. Otherwise it uses offline commands. The chip on the main screen shows the current mode. Say "MyJayvis", wait for the reply, then say a command. You can also say the wake word and the command together, or tap the sun.

• Today's classes / आज की क्लास
• Tomorrow's classes / कल की क्लास
• What's next / अगला क्या है
• Play / play lecture / लेक्चर चलाओ — opens the current reminder's link.
• Set alarm at five thirty AM / सुबह पाँच बजे अलार्म लगा दो
• Timer ten minutes / दस मिनट का टाइमर
• Remind me at five PM to drink water / मुझे पाँच बजे याद दिलाना पानी पीना
• Remind me in ten minutes to take my medicine
• Open YouTube / open WhatsApp / open Geo7
• Dial one two three / एक दो तीन पर कॉल करो — opens the dialer.
• Repeat / दोबारा
• Story / कहानी सुनाओ — four Hindi bedtime stories, in turn.
• Stop / बस — ends this conversation.
• MyJayvis off / बंद करो — turns MyJayvis off.

Say AM or PM, or morning or evening, to choose the exact time. Without either, MyJayvis uses the next matching time. Tomorrow's reminders can start with "remind me tomorrow at…".

Before every reminder or class announcement, MyJayvis asks, "Ma'am, can I talk to you?" Say yes, haan, ok or हाँ to hear it. Say no or बाद में to skip it. If you don't answer within 15 seconds, MyJayvis stops silently.

Class information comes from [jayvis-day] calendar events saved on your phone. Spoken replies need an installed offline Android voice. Install English and Hindi voices in your phone's text-to-speech settings.

Offline recognition understands a fixed set of commands. Mixed English and Hindi in one sentence may not be recognized; try the full Hindi or full English version. Custom reminders use common words such as drink water, take medicine, study, and call home.

To let MyJayvis open lectures, apps, alarms and timers while another app is on screen, allow "Open apps and lectures in background" in Settings. Opening YouTube and online lectures still needs internet."""
}
