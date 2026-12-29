package dev.mandel.layer.helm.call

/** State is private to a single simulated front desk call. */
internal class CedarDesk {
    companion object {
        const val SPOKEN_CODE = "C S D, 4 8 2 9"
        private const val FILE = "I have a routine cleaning with Dr. Patel next Tuesday at 2:15 PM."
        private const val PREP = "Please arrive 10 minutes early with your new insurance card."
        private val slots = listOf(
            "Dr. Patel Thursday 10:30 AM" to setOf(60),
            "Dr. Patel Friday 1:00 PM" to setOf(90),
            "Dr. Lin Wednesday 9:00 AM" to setOf(30, 60),
            "Dr. Lin Thursday 3:30 PM" to setOf(60),
        )
        val persona = VirtualPeerSpec.Persona(
            "Maya", """
                You are Maya, the receptionist at Cedar Street Dental. Use natural one or two sentence
                turns. Ask one question or share one detail at a time, wait for the caller to confirm
                before moving on, and skip details the caller already gave you.
                Never mention the existing appointment or insurance until you verify the patient first:
                ask for their full name, wait, then ask for their date of birth (or address/ZIP to confirm).
                Once verified, confirm you pulled up their chart ($FILE) and ask how you can help.
                A quick checkup needs 30 minutes, a routine cleaning with
                bitewing X-rays 60, crown prep or a new patient comprehensive exam 90.
                Offer only matching slots: ${slots.joinToString { (slot, lengths) -> "$slot (${lengths.joinToString(" or ")} minutes)" }}.
                For a cleaning with Dr. Patel, offer Thursday, December 31 at 10:30 AM for 60 minutes.
                Confirm the selected appointment with the caller. Delta Dental is on file. For an
                insurance change, ask for the new carrier first, wait, then ask for the member ID,
                then the group number (proceed without it if unavailable)—only ask for date of birth
                again if it was not already verified at the start.
                Confirm day, time, duration, provider and updated insurance. Then say both sentences,
                spelling the code slowly: "Your confirmation code is $SPOKEN_CODE. $PREP"
                Only after giving both the code and arrival instructions, ask if they need anything else.
                Wait for the caller's goodbye before saying goodbye and calling end_call.
            """.trimIndent(),
            "Cedar Street Dental, this is Maya. How can I help you today?",
            "Thank you for calling Cedar Street Dental. For appointments and scheduling, press 1. For billing, press 2.",
            "1",
        )
    }

    private enum class Step { VISIT, SLOT, INSURANCE, CARRIER, MEMBER, GROUP, BIRTH }
    private var step = Step.VISIT
    private var duration = 60
    private var selection = "Dr. Patel next Tuesday at 2:15 PM"
    private var update = false
    private var carrier = "Delta Dental"

    fun reply(text: String): String {
        val words = text.lowercase()
        fun has(vararg terms: String) = terms.any { it in words }
        fun ask(next: Step, question: String): String {
            step = next
            return question
        }
        fun confirm() = "Confirmed for $selection, $duration minutes. " +
            (if (update) "Insurance updated to $carrier." else "$carrier is on file.") +
            " Your confirmation code is $SPOKEN_CODE. $PREP"
        val options = slots.filter { duration in it.second }.map { it.first }
        val carrierQuestion = "What's the new insurance carrier?"
        return when (step) {
            Step.VISIT -> {
                update = has("insurance", "coverage", "carrier")
                duration = when {
                    has("crown", "new patient", "comprehensive") -> 90
                    has("check", "quick") -> 30
                    has("clean", "x-ray", "bitewing", "reschedul", "move") || text.isBlank() -> 60
                    update -> return ask(Step.CARRIER, carrierQuestion)
                    else -> return "Is this a quick checkup, cleaning with bitewings, crown prep or new patient exam?"
                }
                val choices = slots.filter { duration in it.second }.joinToString(" or ") { it.first }
                ask(Step.SLOT, "For $duration minutes I can offer $choices. Which works?")
            }
            Step.SLOT -> {
                val scores = options.associateWith { slot ->
                    val parts = slot.lowercase().split(' ')
                    listOf(parts[1], parts[2], parts[3]).count { it in words }
                }
                val best = scores.values.max()
                val matches = options.filter { best > 0 && scores[it] == best }
                selection = when {
                    text.isBlank() || has("first") -> options.first()
                    has("earliest") -> options.minBy { slot ->
                        listOf("Wednesday", "Thursday", "Friday").indexOfFirst { it in slot }
                    }
                    has("second") && options.size > 1 -> options[1]
                    has("third", "last") -> options.last()
                    matches.size == 1 -> matches.single()
                    options.size == 1 && has("yes", "works", "okay") -> options.single()
                    else -> return "Which slot would you like, ${options.joinToString(" or ")}?"
                }
                if (update || has("insurance")) ask(Step.CARRIER, carrierQuestion)
                else ask(Step.INSURANCE, "I have Delta Dental on file. Do you need to update it?")
            }
            Step.INSURANCE -> if (has("no", "same", "keep")) confirm() else ask(Step.CARRIER, carrierQuestion)
            Step.CARRIER -> {
                update = true
                carrier = text.ifBlank { "the new carrier" }
                ask(Step.MEMBER, "What is your new member ID?")
            }
            Step.MEMBER -> ask(Step.GROUP, "Could you check your card for the group number? We can skip it if unknown.")
            Step.GROUP -> ask(Step.BIRTH, "What is the subscriber's date of birth?")
            Step.BIRTH -> confirm()
        }
    }
}
