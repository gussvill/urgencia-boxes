package dev.urgencia.assignments

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag

@Tag("assignment")
class AssignmentsTest : AssignmentScenariosTest() {
    private val stored = MemoryAssignmentStore()

    override fun connect(): AssignmentStore = stored

    @BeforeEach
    fun begin() = start()
}

@Tag("assignment")
class AssignmentsAfterAStopTest : RecoveryScenariosTest() {
    private val stored = MemoryAssignmentStore()

    override fun connect(): AssignmentStore = stored

    @BeforeEach
    fun begin() = start()
}
