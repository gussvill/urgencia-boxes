package dev.urgencia.app

/**
 * One comparison of a case. [expected] is written in this file as a literal and never read from the run, so the check
 * compares the run with the reference and not with itself.
 */
internal class CaseCheck(val name: String, val expected: String, observation: String) {
    /** An observation is never empty in the document: a list that came out empty says so. */
    val observed: String = observation.ifEmpty { "none" }

    val passed: Boolean get() = expected == observed

    fun document(): Map<String, Any?> =
        linkedMapOf("name" to name, "passed" to passed, "expected" to expected, "observed" to observed)
}

/**
 * The evidence of a case, calculated from the three projections of one revision of its run, as the public routes give
 * them. A blocked case never has checks that pass, and a case whose order has no answer yet has no result.
 */
internal object CaseEvidence {
    const val NO_PACKAGE = "Falta el archivo de jornada."
    const val NOT_MET = "El resultado no cumple lo que exige el caso."

    // SHA-256 of the original file and canonical ordered lists from the separate acceptance examples.
    private const val FILE = "d761bac06bd5575e1243024000c818ae117b76e87e60a0543196bd2ac35a85e7"
    private const val QUEUE = "c2bd7be87d3519f031fdc3a281ec0e48016d6edb5d2168338145bfa4f17e7694"
    private const val REJECTIONS = "960106960c377c89e0f58c5d3ebae862d134bd83011ea81a065a049dae1fa825"
    private const val SATURATIONS = "124a1f34fc3049e057f20a0e810e7d604616092e9de9441666ad88d1407f1c2d"

    /** The orders have an answer that is not a step on the way. */
    private val answered = setOf("reserved", "pending", "no_capacity", "conflict")

    fun blocked(runId: String, revision: Int): Map<String, Any?> = linkedMapOf(
        "runId" to runId, "revision" to revision, "mode" to "replay", "source" to "case", "caseId" to CaseId.JORNADA.wire,
        "status" to "blocked", "reason" to NO_PACKAGE,
    )

    fun processing(case: CaseId, runId: String, revision: Int): Map<String, Any?> = linkedMapOf(
        "runId" to runId, "revision" to revision, "mode" to "live", "source" to "case", "caseId" to case.wire, "status" to "processing",
    )

    /** The evidence of [case], or null while the order of the case has no answer. */
    fun of(case: CaseId, queue: Map<String, Any?>, alerts: Map<String, Any?>, history: Map<String, Any?>): Map<String, Any?>? {
        if (case == CaseId.JORNADA) return null
        val items = rows(queue, "items")
        val boxStatus = items.singleOrNull()?.get("boxStatus")?.toString()
        if ((case == CaseId.CA5 || case == CaseId.CA6) && boxStatus !in answered) return null
        val checks = checks(case, items, queue, alerts, history)
        val passed = checks.all { it.passed } && shape(case, items, alerts, history)
        val document = linkedMapOf<String, Any?>(
            "runId" to queue["runId"], "status" to if (passed) "passed" else "failed", "revision" to queue["revision"],
            "mode" to queue["mode"], "source" to "case", "caseId" to case.wire, "checks" to checks.map(CaseCheck::document),
            "queue" to queue, "alerts" to alerts, "history" to history,
        )
        if (!passed) document["reason"] = NOT_MET
        return document
    }

    /**
     * The evidence of the case `jornada` from the run that replayed the file of the day: [rows] events stored for the
     * [lines] of the file, its two cuts and the views of its last revision. The day passes only with the counts of the
     * official day and with every line of the file in the run.
     */
    fun day(
        rows: Int,
        lines: Int,
        inputSha256: String?,
        snapshots: Map<String, Any?>,
        queue: Map<String, Any?>,
        alerts: Map<String, Any?>,
        history: Map<String, Any?>,
    ): Map<String, Any?> {
        val noon = snapshots["noon"] as? Map<*, *>
        val checks = listOf(
            CaseCheck("rows", "311", "$rows"),
            CaseCheck("noonWaiting", "25", "${(noon?.get("queue") as? List<*>)?.size}"),
            CaseCheck("alerts", "11", "${rows(alerts, "items").count { it["type"] == "saturation" }}"),
        )
        val end = snapshots["final"] as? Map<*, *>
        val positions = (noon?.get("queue") as? List<*>)?.joinToString(",") {
            val item = it as? Map<*, *>
            "${item?.get("patientId")}|${item?.get("category")}|${item?.get("escalated")}"
        }
        val marks = rows(alerts, "items").filter { it["type"] == "saturation" }.map { it["at"] }
        val rejected = (noon?.get("rejectedIds") as? List<*>)?.joinToString(",")
        val failure = when {
            !checks.all { it.passed } || rows != lines || noon == null || end == null -> NOT_MET
            inputSha256 != FILE -> "El archivo difiere del original de la jornada."
            SessionTokens.digest(positions.orEmpty()) != QUEUE -> "La cola de mediodía difiere del ejemplo oficial."
            noon["rows"] != 161 || noon["accepted"] != 152 || noon["duplicates"] != 5 || noon["rejected"] != 4 ||
                SessionTokens.digest(rejected.orEmpty()) != REJECTIONS -> "Las recepciones de mediodía difieren del ejemplo oficial."
            marks != end["saturationAlerts"] || marks.take(4) != noon["saturationAlerts"] ||
                SessionTokens.digest(marks.joinToString(",")) != SATURATIONS -> "Las horas de saturación difieren del ejemplo oficial."
            else -> null
        }
        val passed = failure == null
        val document = linkedMapOf<String, Any?>(
            "runId" to queue["runId"], "status" to if (passed) "passed" else "failed", "revision" to queue["revision"],
            "mode" to "replay", "source" to "case", "caseId" to CaseId.JORNADA.wire, "checks" to checks.map(CaseCheck::document),
            "queue" to queue, "alerts" to alerts, "history" to history,
            "snapshots" to linkedMapOf("noon" to noon, "final" to snapshots["final"]), "inputSha256" to inputSha256,
        )
        if (failure != null) document["reason"] = failure
        return document
    }

    private fun checks(
        case: CaseId,
        items: List<Map<String, Any?>>,
        queue: Map<String, Any?>,
        alerts: Map<String, Any?>,
        history: Map<String, Any?>,
    ): List<CaseCheck> = when (case) {
        CaseId.CA1 -> listOf(
            CaseCheck("order", "PAC-103,PAC-104,PAC-101,PAC-102", items.joinToString(",") { "${it["patientId"]}" }),
            CaseCheck("categories", "2,3,3,4", items.joinToString(",") { "${it["category"]}" }),
        )
        CaseId.CA2 -> {
            val risen = items.firstOrNull { it["patientId"] == "PAC-104" }
            listOf(
                CaseCheck("patientId", "PAC-104", "${risen?.get("patientId")}"),
                CaseCheck("category", "3", "${risen?.get("category")}"),
                CaseCheck("originalCategory", "4", "${risen?.get("originalCategory")}"),
                CaseCheck("waitSeconds", "14700", "${risen?.get("waitSeconds")}"),
                CaseCheck("escalations", "1", "${rows(history, "items").count { it["kind"] == "escalation" }}"),
                CaseCheck("reason", "escalada de C4 a C3: espera 245 min > 2 x 120 min", "${risen?.get("reason")}"),
            )
        }
        CaseId.CA3 -> listOf(
            CaseCheck("duplicates", "1", "${rows(history, "items").count { it["kind"] == "duplicate" }}"),
            CaseCheck("visits", "1", "${items.map { it["visitId"] }.toSet().size}"),
            CaseCheck("transitions", "2", "${rows(history, "transitions").size}"),
            CaseCheck("overdueAlerts", "1", "${overdue(alerts)}"),
        )
        CaseId.CA4 -> listOf(
            CaseCheck("rejected", "1", "${rows(history, "items").count { it["kind"] == "rejected" }}"),
            CaseCheck("waitingTriage", "1", "${rows(queue, "waitingTriage").size}"),
            CaseCheck("transitions", "1", "${rows(history, "transitions").size}"),
        )
        CaseId.CA5 -> order(items, history, alerts, "reserved", "1", "0")
        CaseId.CA6 -> order(items, history, alerts, "pending", "0", "1") + listOf(
            CaseCheck("resolution", "uncertain", "${rows(queue, "pendingOperations").firstOrNull()?.get("resolution")}"),
            CaseCheck("visible", "true", "${items.size == 1}"),
        )
        CaseId.R7 -> listOf(
            CaseCheck("alerts", "10:55,11:55", rows(alerts, "items").filter { it["type"] == "saturation" }.joinToString(",") { "${it["at"]}".substring(11, 16) }),
        )
        CaseId.JORNADA -> emptyList()
    }

    /** The checks of a case that orders a box: three attempts under one key, and the end that the case expects. */
    private fun order(
        items: List<Map<String, Any?>>,
        history: Map<String, Any?>,
        alerts: Map<String, Any?>,
        status: String,
        reservations: String,
        pendingAlerts: String,
    ): List<CaseCheck> = listOf(
        CaseCheck("attempts", "3", "${metric(history, "attempts")}"),
        CaseCheck("retries", "2", "${metric(history, "retries")}"),
        CaseCheck("distinctKeys", "1", "${rows(history, "items").filter { it["kind"] == "reservation_attempt" }.map { it["operationId"] }.toSet().size}"),
        CaseCheck("reservations", reservations, "${items.count { it["boxStatus"] == "reserved" }}"),
        CaseCheck("pendingAlerts", pendingAlerts, "${rows(alerts, "items").count { it["type"] == "pending_box" }}"),
        CaseCheck("status", status, "${items.firstOrNull()?.get("boxStatus")}"),
    )

    /** What the schema also demands of the evidence of a case, besides its checks. */
    private fun shape(case: CaseId, items: List<Map<String, Any?>>, alerts: Map<String, Any?>, history: Map<String, Any?>): Boolean {
        val transitions = rows(history, "transitions").size
        val noOrders = metric(history, "attempts") == 0 && metric(history, "retries") == 0
        return when (case) {
            CaseId.CA1, CaseId.CA2 -> items.size == 4 && transitions >= 9 && noOrders && overdue(alerts) == 3
            CaseId.CA3 -> items.size == 1 && transitions >= 2 && noOrders
            CaseId.CA4 -> items.isEmpty() && transitions >= 1 && noOrders
            CaseId.CA5, CaseId.CA6 -> items.size == 1 && transitions >= 4 && metric(history, "attempts") == 3 && metric(history, "retries") == 2
            CaseId.R7 -> items.size == 5 && transitions >= 10 && noOrders
            CaseId.JORNADA -> false
        }
    }

    private fun overdue(alerts: Map<String, Any?>): Int = rows(alerts, "items").count { it["type"] == "overdue" }

    private fun metric(history: Map<String, Any?>, name: String): Any? = (history["metrics"] as? Map<*, *>)?.get(name)

    @Suppress("UNCHECKED_CAST")
    private fun rows(document: Map<String, Any?>, name: String): List<Map<String, Any?>> = document[name] as List<Map<String, Any?>>
}
