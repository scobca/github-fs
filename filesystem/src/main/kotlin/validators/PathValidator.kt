package validators

import ru.serce.jnrfuse.ErrorCodes
import validators.PathLengthValidator.validatePathLength

object PathValidator {
    fun validatePath(path: String): Int {
        if (!path.startsWith('/') || path == "/" || path.endsWith('/')) {
            return -ErrorCodes.EINVAL()
        }

        validatePathLength(path).let { res -> if (res != 0) return res }

        return 0
    }
}