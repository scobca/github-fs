package core.entities

data class NodeInfo(
    val name: String,
    val type: Type,
    val size: Long = 0,
) {
    enum class Type { FILE, DIRECTORY }
}