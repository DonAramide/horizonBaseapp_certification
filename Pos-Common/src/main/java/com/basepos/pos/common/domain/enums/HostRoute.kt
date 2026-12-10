package com.basepos.pos.common.domain.enums

enum class HostRoute {
    XPP,
    NIBSS,
    NIBSS_TEST;

    /** NIBSS production and NIBSS test share ISO packing / geo-tag rules. */
    fun isNibssFamily(): Boolean = this == NIBSS || this == NIBSS_TEST

    companion object {
        fun fromName(value: String?): HostRoute {
            return entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: NIBSS
        }
    }
}
