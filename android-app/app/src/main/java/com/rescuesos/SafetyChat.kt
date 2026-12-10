package com.rescuesos

/**
 * On-device "Here to listen" assistant.  Same role as the website chatbot:
 * listen, share general India safety/POSH info, never pretend to be police,
 * a lawyer, or an emergency service.  Stays on the phone.
 */
object SafetyChat {

    const val WELCOME =
        "I'm here to listen. This chat stays on your phone.\n\n" +
            "I can help with SOS, trusted contacts, and general India safety info " +
            "(including the POSH Act). I am not the police, a lawyer, or a counsellor.\n\n" +
            "If you are in danger now, hold the red SOS button for 2 seconds, " +
            "or shake the phone three times with protection on."

    fun reply(raw: String): String {
        val text = raw.trim()
        if (text.isBlank()) return "I'm here. Tell me what's going on, or pick a topic below."
        val q = text.lowercase()

        if (isUrgent(text)) {
            return "If you are in danger right now:\n\n" +
                "• Hold the red SOS button for 2 seconds, or shake three times with protection on.\n" +
                "• India emergency: 112. Women helpline: 1091. Domestic abuse: 181.\n\n" +
                "SOS alerts the command center and can SMS your close contacts if you turned that on in Settings. " +
                "I cannot call the police from this chat."
        }
        if (matches(q, "sos", "hold", "button", "shake", "how do i", "how to", "protection")) {
            return "Protection listens for three separate shakes in a few seconds. " +
                "You can also hold SOS for 2 seconds.\n\n" +
                "Turn protection on from the card at the bottom first. " +
                "Instabox / emulators usually have no shake sensor — use hold SOS there."
        }
        if (matches(q, "contact", "sms", "notify", "family", "friend", "message")) {
            return "In Settings → Close contacts, add a name and phone, then turn on " +
                "“Notify close contacts”. When SOS fires, they get an SMS with your map pin.\n\n" +
                "“Notify police station” asks the command center to alert local police. " +
                "It does not dial 100 or 112 from your phone."
        }
        if (matches(q, "police", "112", "100", "1091", "181", "helpline", "number")) {
            return "Emergency numbers in India:\n" +
                "• 112 — national emergency\n" +
                "• 1091 — women helpline\n" +
                "• 181 — domestic violence / women in distress\n" +
                "• 1098 — child helpline\n\n" +
                "This app does not place those calls. Use the phone dialer, or send SOS " +
                "so the command center can dispatch a drone and (if you enabled it) notify police."
        }
        if (matches(q, "posh", "harass", "workplace", "office", "boss", "committee", "ic ")) {
            return "The Sexual Harassment of Women at Workplace (Prevention, Prohibition and Redressal) Act, 2013 " +
                "(POSH Act) covers workplaces in India, including many private offices and educational institutions.\n\n" +
                "In brief: you can tell Internal Committee (IC) members, a senior, or a trusted person. " +
                "A written complaint to the IC is usually filed within 3 months (the IC can extend this). " +
                "This is general information, not legal advice — check India Code or a lawyer for your case.\n\n" +
                "If you do not feel safe at work right now, use SOS or 112."
        }
        if (matches(q, "privacy", "location", "gps", "data", "chat", "delete")) {
            return "Privacy controls are in Settings:\n" +
                "• Share live location — GPS goes to the dashboard only while protection is on.\n" +
                "• Keep chat on this phone — this conversation is not sent to the server.\n" +
                "• Clear chat — wipes this screen.\n\n" +
                "SOS still sends the coordinates needed to dispatch a drone. " +
                "We do not claim the chat is encrypted end-to-end."
        }
        if (matches(q, "drone", "dashboard", "command", "dispatch")) {
            return "When SOS is sent, the nearest patrol drone on the dashboard is dispatched to your pin. " +
                "Mangalore / SJEC is the default city; Instabox and Patiala are in the city switcher.\n\n" +
                "Hold SOS for 2 seconds after protection is on."
        }
        if (matches(q, "hello", "hi ", "hey", "thank")) {
            return "Hi. I'm here. You can ask about SOS, contacts, privacy, emergency numbers, or the POSH Act."
        }
        return "I hear you. I can help with:\n" +
            "• How SOS and three-shake work\n" +
            "• Close contacts and who gets notified\n" +
            "• Emergency numbers in India\n" +
            "• General POSH Act information\n" +
            "• Privacy of this chat and your location\n\n" +
            "If this is an emergency, hold SOS for 2 seconds or call 112. " +
            "I am not a counsellor, lawyer, or police officer."
    }

    fun isUrgent(raw: String): Boolean {
        val q = raw.lowercase()
        return matches(
            q,
            "help me", "i'm scared", "im scared", "in danger", "following me",
            "he's here", "hes here", "attack", "hurt me"
        )
    }

    private fun matches(q: String, vararg keys: String) = keys.any { q.contains(it) }
}
