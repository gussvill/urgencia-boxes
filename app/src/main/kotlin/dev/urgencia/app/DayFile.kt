package dev.urgencia.app

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/**
 * The file of the day that the deployment hands to the service for the case `jornada`. The file is never part of the
 * image or of the repository: without it the case is blocked and says so.
 */
fun interface DayFile {
    /** The bytes of the file, or null when the deployment hands none. */
    fun read(): ByteArray?

    companion object {
        val NONE = DayFile { null }
    }
}

/** The day file named by `urgency.jornada.file`: a regular file of at most the size of an import, read when asked. */
@Component
class ConfiguredDayFile(@Value("\${urgency.jornada.file:}") private val path: String) : DayFile {
    override fun read(): ByteArray? {
        if (path.isBlank()) return null
        return try {
            val file = Path.of(path)
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= MAX_BYTES) Files.readAllBytes(file) else null
        } catch (_: IOException) {
            null
        } catch (_: InvalidPathException) {
            null
        }
    }

    private companion object {
        const val MAX_BYTES = 2L * 1024 * 1024
    }
}
