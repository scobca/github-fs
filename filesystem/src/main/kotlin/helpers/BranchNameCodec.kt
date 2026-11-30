package helpers

// A GitHub branch can contain '/', but a filesystem entry cannot.
fun encodeBranchName(name: String): String =
    name.replace("%", "%25").replace("/", "%2F")

fun decodeBranchName(name: String): String? {
    val decoded = name.replace("%2F", "/").replace("%25", "%")
    return decoded.takeIf { encodeBranchName(it) == name }
}
