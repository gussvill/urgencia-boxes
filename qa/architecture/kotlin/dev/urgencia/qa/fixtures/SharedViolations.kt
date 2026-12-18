// Synthetic classes shared by the architecture tests of the three services. They sit outside every service package,
// so no service scans them, and each test proves a shared rule against them.
package dev.urgencia.qa.fixtures.foreign

/** Stands for the implementation of another service, which no service may reach. */
class AnotherServiceImplementation {
    fun reserve(patient: String): String = "box-for-$patient"
}
