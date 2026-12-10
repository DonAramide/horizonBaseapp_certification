package com.basepos.pos.common.domain.enums

enum class TransactionState {
    NORMAL,
    REQUIRE_AUTO_REVERSAL,
    REVERSED,
    COMPLETED,
    REFUNDED
}