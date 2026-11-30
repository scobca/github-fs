package validators

import ru.serce.jnrfuse.ErrorCodes

object PathLengthValidator {
    fun validatePathLength(path: String): Int =
        if (path.toByteArray(Charsets.UTF_8).size > 4096) {
            -ErrorCodes.ENAMETOOLONG()
        } else 0
}