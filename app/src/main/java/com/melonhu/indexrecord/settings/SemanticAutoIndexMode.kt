package com.melonhu.indexrecord.settings

enum class SemanticAutoIndexMode {
    OFF,
    ON,
    CHARGING_ONLY;

    fun allowsAutoIndexing(isCharging: Boolean): Boolean = when (this) {
        OFF -> false
        ON -> true
        CHARGING_ONLY -> isCharging
    }

    companion object {
        fun fromStoredValue(value: Any?): SemanticAutoIndexMode =
            entries.firstOrNull { it.name == value } ?: OFF
    }
}
