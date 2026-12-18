package dev.urgencia.app

import tools.jackson.databind.json.JsonMapper

/** The bodies of the events as the topic and the HTTP route carry them: synthetic patients on the day of the run. */
object KafkaEvents {
    private val json = JsonMapper()

    fun body(id: String, patient: String, kind: String, time: String, extra: Map<String, Any?> = emptyMap()): String =
        json.writeValueAsString(
            linkedMapOf<String, Any?>("event_id" to id, "paciente_id" to patient, "tipo" to kind, "fecha_hora" to "2026-12-16T$time:00-03:00") + extra,
        )

    fun arrival(id: String, patient: String, time: String) = body(id, patient, "llegada", time)

    fun triage(id: String, patient: String, time: String, category: Int = 3) = body(id, patient, "triage", time, mapOf("categoria" to category))

    fun careStart(id: String, patient: String, time: String, box: String) = body(id, patient, "inicio_atencion", time, mapOf("box" to box))

    fun discharge(id: String, patient: String, time: String) = body(id, patient, "alta", time)
}
