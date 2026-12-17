package dev.urgencia.app

/**
 * Marks a read that takes a run by its id and answers whatever the run holds, whoever it belongs to. Calling it needs
 * `@OptIn`, which is the caller saying that the run is the one of the session of the request: either it is the active
 * run of that session or `Sessions.ownedRun` has just checked it.
 */
@RequiresOptIn("Reads a run by its id without checking whose it is", RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
annotation class RequiresOwnedRun
