// Two packages that depend on each other: the cycle rule must reject them.
package dev.urgencia.qa.fixtures.cycle.first

import dev.urgencia.qa.fixtures.cycle.second.Second

class First {
    fun next(): Second = Second()
}
