package core.entities

class DirectoryNode(
    override val name: String,
    val children: MutableMap<String, Node> = linkedMapOf(),
) : Node {

    fun add(node: Node) {
        require(node.name.isNotEmpty() && '/' !in node.name)
        require(node.name !in children) { "Узел '${node.name}' уже существует" }

        children[node.name] = node
    }
}