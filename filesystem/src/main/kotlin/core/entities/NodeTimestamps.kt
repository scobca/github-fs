package core.entities

import java.time.Instant

data class NodeTimestamps(
    val createdAt: Instant,
    val accessedAt: Instant = createdAt,
    val modifiedAt: Instant = createdAt,
    val changedAt: Instant = createdAt,
)
