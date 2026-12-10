package core.configs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

data class MountMetadata(val owner: String) {
    fun toJson(): String = buildJsonObject { put("owner", owner) }.toString()

    companion object {
        const val FILE_NAME = ".ghfs.json"
        const val PATH = "/$FILE_NAME"

        fun fromJson(content: String): MountMetadata {
            val owner = (Json.parseToJsonElement(content).jsonObject["owner"] as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
            require(!owner.isNullOrBlank()) { "GitHubFS metadata must contain a non-blank owner string" }
            return MountMetadata(owner)
        }
    }
}
