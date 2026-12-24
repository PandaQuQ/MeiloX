package com.ljyh.mei.data.network

import java.math.BigInteger
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NeteaseUrsPuzzleTest {
    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).toHex()

    @Test fun sequentialHashcashReturnsBestNonceWhenLoopContinuesPastMinimumTime() = runTest {
        val answer = NeteaseUrsPuzzle.solveChallenge(
            NeteaseUrsPuzzle.Challenge(
                id = "seq-min",
                algorithm = "SEQ_HASHCASH",
                question = "fixture-min",
                minimumMs = 25L,
                maximumMs = 2_000L,
                target = "f".repeat(64),
            ),
        )
        val n = answer.values.getValue("n") as Long
        val runTimes = answer.values.getValue("runTimes") as Long
        val pow = answer.values.getValue("pow") as String
        assertTrue("Expected multiple hashes during minTime", runTimes > 1L)
        assertTrue("Expected winning nonce within runTimes", n in 1L..runTimes)
        assertEquals(sha256("fixture-min$n"), pow)
        assertEquals((1L..runTimes).minOf { sha256("fixture-min$it") }, pow)
    }

    @Test fun sequentialHashcashReturnsBestNonceOnMaximumTimeout() = runTest {
        val answer = NeteaseUrsPuzzle.solveChallenge(
            NeteaseUrsPuzzle.Challenge(
                id = "seq-timeout",
                algorithm = "SEQ_HASHCASH",
                question = "fixture-timeout",
                minimumMs = 0L,
                maximumMs = 20L,
                target = "0".repeat(64),
            ),
        )
        val n = answer.values.getValue("n") as Long
        val runTimes = answer.values.getValue("runTimes") as Long
        val pow = answer.values.getValue("pow") as String
        assertTrue(n in 1L..runTimes)
        assertEquals(sha256("fixture-timeout$n"), pow)
    }

    @Test fun recursiveHashcashAndVdfProduceVerifiableProofs() = runTest {
        val recursive = NeteaseUrsPuzzle.solveChallenge(
            NeteaseUrsPuzzle.Challenge(
                id = "recur",
                algorithm = "RECUR_HASHCASH",
                question = "fixture-recur",
                minimumMs = 10L,
                maximumMs = 2_000L,
                target = "f".repeat(64),
            ),
        )
        val n1 = recursive.values.getValue("n1") as String
        val pow = recursive.values.getValue("pow") as String
        assertEquals(sha256("fixture-recur$n1"), pow)

        val vdf = NeteaseUrsPuzzle.solveChallenge(
            NeteaseUrsPuzzle.Challenge(
                id = "vdf",
                algorithm = "VDF_FUNCTION",
                question = "fixture-vdf",
                minimumMs = 0L,
                maximumMs = 1_000L,
                mod = "11",
                x = "3",
                rounds = 3L,
            ),
        )
        assertEquals(
            BigInteger.valueOf(3).modPow(BigInteger.valueOf(8), BigInteger.valueOf(17)).toString(16),
            vdf.values["x"],
        )
    }
}
