// Hand-written (not generated).
package dev.finatic.client

import java.math.BigDecimal

/**
 * Amounts for order bodies (decimal rule, COV15-04). Order inputs take a [BigDecimal], a decimal string or, for
 * compatibility, a native [Double]/[Float]. A float is converted with its shortest round-trip digits (`0.1` is
 * `0.1`, never `0.1000000000000000055511...`) and sent as an exact JSON number. `NaN` and infinity are rejected
 * with an [IllegalArgumentException].
 */
object Decimals {
    @JvmStatic
    fun of(value: Double): BigDecimal {
        require(value.isFinite()) { "not a finite decimal amount: $value" }
        return normalize(BigDecimal(value.toString()))
    }

    @JvmStatic
    fun of(value: Float): BigDecimal {
        require(value.isFinite()) { "not a finite decimal amount: $value" }
        return normalize(BigDecimal(value.toString()))
    }

    /** A decimal string, exactly (never through a double). */
    @JvmStatic
    fun of(value: String): BigDecimal = BigDecimal(value.trim())

    private fun normalize(v: BigDecimal): BigDecimal = if (v.signum() == 0) BigDecimal.ZERO else v.stripTrailingZeros()
}
