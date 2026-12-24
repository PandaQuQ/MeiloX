package com.ljyh.mei.data.network

import java.math.BigInteger
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** URS's three bounded computation challenges, without its module/cache framework. */
internal object NeteaseUrsPuzzle {
    internal data class Answer(val id: String, val question: String, val values: Map<String, Any>)

    internal data class Challenge(
        val id: String,
        val algorithm: String,
        val question: String,
        val minimumMs: Long = 0L,
        val maximumMs: Long = MAX_PUZZLE_TIME_MS,
        val target: String = "",
        val mod: String = "",
        val x: String = "",
        val rounds: Long = 0L,
    )

    private val supportedAlgorithms = setOf("SEQ_HASHCASH", "RECUR_HASHCASH", "VDF_FUNCTION")
    internal const val MAX_PUZZLE_TIME_MS = 18_000L

    suspend fun solve(data: JSONObject): Answer {
        val questions = data.optJSONArray("compQues") ?: error("URS computation challenge is empty")
        check(questions.length() > 0) { "URS computation challenge is empty" }
        val puzzle = (0 until questions.length())
            .asSequence()
            .mapNotNull { questions.optJSONObject(it) }
            .firstOrNull { it.optString("hashFunc") in supportedAlgorithms }
            ?: error("Unsupported URS computation algorithm")
        val algorithm = puzzle.getString("hashFunc")
        val args = puzzle.getJSONObject("args")
        val minimum = puzzle.optLong("minTime", 0).coerceIn(0, MAX_PUZZLE_TIME_MS)
        val maximum = puzzle.optLong("maxTime", MAX_PUZZLE_TIME_MS).coerceIn(minimum, MAX_PUZZLE_TIME_MS)
        val challenge = when (algorithm) {
            "SEQ_HASHCASH", "RECUR_HASHCASH" -> Challenge(
                id = puzzle.getString("sid"),
                algorithm = algorithm,
                question = args.getString("puzzle"),
                minimumMs = minimum,
                maximumMs = maximum,
                target = args.getString("target"),
            )
            "VDF_FUNCTION" -> Challenge(
                id = puzzle.getString("sid"),
                algorithm = algorithm,
                question = args.getString("puzzle"),
                minimumMs = minimum,
                maximumMs = maximum,
                mod = args.getString("mod"),
                x = args.getString("x"),
                rounds = args.getString("t").toLong(),
            )
            else -> error("Unsupported URS computation algorithm")
        }
        return solveChallenge(challenge)
    }

    internal suspend fun solveChallenge(challenge: Challenge): Answer {
        val question = challenge.question
        val minimum = challenge.minimumMs.coerceIn(0, MAX_PUZZLE_TIME_MS)
        val maximum = challenge.maximumMs.coerceIn(minimum, MAX_PUZZLE_TIME_MS)
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime() - start) / 1_000_000
        var count = 1L
        val values: Map<String, Any>
        when (challenge.algorithm) {
            "SEQ_HASHCASH", "RECUR_HASHCASH" -> {
                val recursive = challenge.algorithm == "RECUR_HASHCASH"
                val target = BigInteger(challenge.target, 16)
                val digest = MessageDigest.getInstance("SHA-256")
                var lowest: String? = null
                var nonce = ""
                var previous = ""
                var bestCount = 1L
                var bestNonce = ""
                var bestPrevious = ""
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val hash = digest.digest((question + if (recursive) nonce else count.toString())
                        .toByteArray(Charsets.UTF_8)).toHex()
                    if (lowest == null || hash < lowest) {
                        lowest = hash; bestCount = count; bestNonce = nonce; bestPrevious = previous
                    }
                    if (elapsed() > maximum || (elapsed() > minimum && BigInteger(lowest, 16) < target)) break
                    count++; previous = nonce; nonce = hash
                }
                values = buildMap {
                    put("pow", checkNotNull(lowest))
                    if (recursive) { put("n1", bestNonce); put("n2", bestPrevious) } else put("n", bestCount)
                    put("runTimes", count); put("spendTime", elapsed())
                }
            }
            "VDF_FUNCTION" -> {
                val modulus = BigInteger(challenge.mod, 16)
                val exponent = BigInteger.valueOf(2L)
                var x = BigInteger(challenge.x, 16)
                val rounds = challenge.rounds
                count = 0
                while (count < rounds || elapsed() < minimum) {
                    currentCoroutineContext().ensureActive()
                    x = x.modPow(exponent, modulus); count++
                    if (elapsed() > maximum) break
                }
                values = mapOf("runTimes" to count, "x" to x.toString(16),
                    "t" to count, "spendTime" to elapsed())
            }
            else -> error("Unsupported URS computation algorithm")
        }
        return Answer(challenge.id, question, values)
    }
}
