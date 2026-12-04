package com.melonhu.indexrecord.settings

enum class SemanticAutoIndexMode {
    OFF,
    ON,
    CHARGING_ONLY,
    SCREEN_OFF_ONLY,
    SCREEN_OFF_AND_CHARGING;

    val requiresScreenOff: Boolean
        get() = this == SCREEN_OFF_ONLY || this == SCREEN_OFF_AND_CHARGING

    fun allowsAutoIndexing(isCharging: Boolean, isScreenOff: Boolean = false): Boolean = when (this) {
        OFF -> false
        ON -> true
        CHARGING_ONLY -> isCharging
        SCREEN_OFF_ONLY -> isScreenOff
        SCREEN_OFF_AND_CHARGING -> isScreenOff && isCharging
    }

    companion object {
        fun fromStoredValue(value: Any?): SemanticAutoIndexMode =
            entries.firstOrNull { it.name == value } ?: OFF
    }
}
