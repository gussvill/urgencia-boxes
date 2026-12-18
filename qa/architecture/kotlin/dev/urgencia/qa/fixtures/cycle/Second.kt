// The other half of the cycle of First.
package dev.urgencia.qa.fixtures.cycle.second

import dev.urgencia.qa.fixtures.cycle.first.First

class Second {
    fun back(): First = First()
}
