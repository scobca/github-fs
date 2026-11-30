package core.configs.cache

data class TimedValue<T>(val value: T, val expiresAtNanos: Long)
