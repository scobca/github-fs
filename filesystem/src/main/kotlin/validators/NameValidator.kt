package validators

import ru.serce.jnrfuse.ErrorCodes

object NameValidator {
    fun validateFileName(name: String): Int {
        if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\u0000' in name) {
            return -ErrorCodes.EINVAL()
        }
        if (name.toByteArray(Charsets.UTF_8).size > 255) return -ErrorCodes.ENAMETOOLONG()
        return 0
    }
}
