package dev.urgencia.app

/** One message of the events topic as the consumer hands it over: the run it names, the receipt keys it carries and its body. */
class EventMessage(val runId: String?, val keys: List<String?>, val body: ByteArray?)

/** What became of a message that reached the intake. */
sealed interface Intake {
    /** The message went through the event processor and [reply] is what it answered, as HTTP would. */
    class Processed(val reply: Reply) : Intake

    /** The message could not be applied and never will: it is registered under [code] and set aside. */
    class Isolated(val code: String) : Intake
}

/** Finds the session that owns a run. */
fun interface RunSessions {
    fun sessionOf(runId: String): String?
}

// Signatures only: the behavior arrives with the implementation that follows.
class KafkaEventIntake(
    private val processor: EventProcessor,
    private val store: EventStore,
    private val runs: RunSessions,
    private val maxBody: Long = 16_384,
) {
    fun receive(message: EventMessage): Intake = TODO("not implemented yet")
}
