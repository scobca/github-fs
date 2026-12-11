package core.configs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

data class MountMetadata(val owner: String, val repository: String? = null, val branch: String? = null) {
    fun toJson(): String = buildJsonObject {
        put("owner", owner)
        repository?.let { put("repository", it) }
        branch?.let { put("branch", it) }
    }.toString()

    companion object {
        const val FILE_NAME = ".ghfs.json"
        const val PATH = "/$FILE_NAME"

        fun fromJson(content: String): MountMetadata {
            val obj = Json.parseToJsonElement(content).jsonObject
            fun field(key: String): String? {
                val value = obj[key] ?: return null
                require(value is JsonPrimitive && value.isString && value.content.isNotBlank()) { "Invalid $key" }
                return value.content
            }
            val owner = requireNotNull(field("owner")) { "Missing owner" }
            val config = GitHubFsConfig(owner, field("repository"), field("branch"))
            return MountMetadata(config.owner, config.repository, config.branch)
        }
    }
}
