package dev.ide.interp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The operator tables against what compiled Kotlin answers for the same operands. The fast path ([numericOperator])
 * and the general one ([arithmetic]/[compare]) must agree wherever the fast path answers at all, value and type.
 */
class KotlinOperatorsTest {

    private val operands: List<Number> = listOf(7, -3, 2, 7L, -3L, 5_000_000_000L, 2.5, -0.5, 1.5f)
    private val arithmeticCodes = mapOf("plus" to OP_PLUS, "minus" to OP_MINUS, "times" to OP_TIMES, "div" to OP_DIV, "rem" to OP_REM)
    private val comparisonCodes = mapOf("lt" to OP_LT, "le" to OP_LE, "gt" to OP_GT, "ge" to OP_GE)

    @Test
    fun theFastPathAgreesWithTheGeneralOne() {
        for (a in operands) for (b in operands) {
            for ((op, code) in arithmeticCodes) numericOperator(code, a, b)?.let { assertEquals(arithmetic(op, a, b), it, "$a $op $b") }
            for ((op, code) in comparisonCodes) numericOperator(code, a, b)?.let { assertEquals(compare(op, a, b), it, "$a $op $b") }
        }
    }

    @Test
    fun arithmeticPromotesLikeKotlin() {
        assertEquals(7 / -3, arithmetic("div", 7, -3))
        assertEquals(7 % -3, arithmetic("rem", 7, -3))
        assertEquals(7 + 2L, arithmetic("plus", 7, 2L))
        assertEquals(1.5f * 2, arithmetic("times", 1.5f, 2))
        assertEquals(1.5f + 2.5, arithmetic("plus", 1.5f, 2.5))
        assertEquals(Int.MAX_VALUE + 1, arithmetic("plus", Int.MAX_VALUE, 1))
        assertFailsWith<ArithmeticException> { arithmetic("div", 1, 0) }
        assertFailsWith<InterpreterException> { arithmetic("plus", "a", 1) }
    }

    @Test
    fun equalityIsOnlyAnsweredForTwoIntsOrTwoLongs() {
        assertEquals(true, numericOperator(OP_EQ, 3, 3))
        assertEquals(true, numericOperator(OP_NE, 3L, 4L))
        assertNull(numericOperator(OP_EQ, 3, 3L))
        assertNull(numericOperator(OP_EQ, 0.0, -0.0))
    }

    @Test
    fun bitwiseKeepsTheReceiversWidth() {
        assertEquals(-8 ushr 1, bitwiseBinary("ushr", -8, 1))
        assertEquals(-8L shr 1, bitwiseBinary("shr", -8L, 1))
        assertEquals(6L and 3L, bitwiseBinary("and", 6, 3L))
        assertEquals(5.inv(), bitwiseInv(5))
        assertEquals(5L.inv(), bitwiseInv(5L))
    }

    @Test
    fun floorDivAndModFollowTheFloor() {
        assertEquals((-7).floorDiv(2), evalFloorDivMod("floorDiv", -7, 2)?.value)
        assertEquals((-7).mod(2), evalFloorDivMod("mod", -7, 2)?.value)
        assertEquals((-7.5).mod(2.0), evalFloorDivMod("mod", -7.5, 2.0)?.value)
        assertNull(evalFloorDivMod("floorDiv", 1.5, 2))
    }

    @Test
    fun aSumTakesTheWidestType() {
        assertEquals(6, numericSum(listOf(1, 2, 3)))
        assertEquals(6L, numericSum(listOf(1, 2L, 3)))
        assertEquals(6.5, numericSum(listOf(1, 2L, 3.5)))
    }

    @Test
    fun aCharArrayStartsWithNulCharacters() {
        assertEquals(CharArray(1)[0], primitiveArrayZero("CharArray"))
        assertEquals(LongArray(1)[0], primitiveArrayZero("LongArray"))
        assertEquals(IntArray(1)[0], primitiveArrayZero("IntArray"))
    }
}
