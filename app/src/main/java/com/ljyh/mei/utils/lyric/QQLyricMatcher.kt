package com.ljyh.mei.utils.lyric

import com.ljyh.mei.data.model.MediaMetadata
import com.ljyh.mei.data.model.qq.u.SearchResult.Request.Data.Body.ItemSong
import com.ljyh.mei.data.model.room.QQSong
import com.ljyh.mei.source.api.Track
import kotlin.math.abs

internal data class QQRecordingMatches(
    val ranked: List<ItemSong>?,
    val needsTimeline: List<ItemSong> = emptyList(),
    val timelineWordAlternatives: List<ItemSong> = emptyList(),
    val probeCandidates: List<ItemSong> = emptyList(),
    val catalogScores: Map<Long, Double> = emptyMap(),
)

internal object QQLyricMatcher {
    private const val QQ_PROVIDER = "qqmusic"
    private const val MAX_DURATION_DELTA_MS = 5_000L
    private const val AMBIGUOUS_SCORE_DELTA = 2
    private const val TIGHT_DURATION_DELTA_MS = 2_000L
    private const val MAX_TIMELINE_WORD_ALTERNATIVES = 3
    private const val MAX_PROBE_CANDIDATES = 8
    private const val MAX_COPIES_PER_GROUP = 2

    private val titleNotes = Regex("""\((?:[^()]|\([^()]*\))*\)|\[[^\[\]]*\]|<[^<>]*>|【[^【】]*】|「[^「」]*」""")
    private val titleSeparator = Regex("""\s+[-–—]\s+""")
    private val separatedSuffix = Regex("""\s+[-–—]\s+([^\n]+)$""")
    private val compactVersionDashSuffix = Regex("""[-–—]\s*([^-\n–—]{1,30}?\s*ver(?:sion)?\.?)\s*[-–—]?$""", RegexOption.IGNORE_CASE)
    private val subtitleSplitRegex = Regex("""\s*[～〜~：:]\s*|\s+/\s+""")
    private val bilingualSplitRegex = Regex("""(?<=[\p{IsHan}\p{IsHiragana}\p{IsKatakana}])\s+(?=[A-Za-z])|(?<=[A-Za-z])\s+(?=[\p{IsHan}\p{IsHiragana}\p{IsKatakana}])""")
    private val whitespace = Regex("""\s+""")
    private val storedArtistSeparator = Regex("""[,，]+""")
    private val collaborationPattern = """(?:feat(?:uring)?|ft)(?:\.\s*|\s+)"""
    private val guestCreditLabel = Regex("""^(?:$collaborationPattern|with\s+)(\S.*)$""", RegexOption.IGNORE_CASE)
    private val trailingGuestCredit = Regex("""\s+($collaborationPattern\S.*)$""", RegexOption.IGNORE_CASE)
    private val trailingVersionLabel = Regex("""(?:\s+|(?<![a-z0-9]))ver(?:sion)?\.?$""", RegexOption.IGNORE_CASE)
    private val performerSeparator = Regex("""\s*[,、;&]\s*|\s+[+/×]\s+""")
    private val numericEdition = Regex("""^\d{1,3}$|\b(?:take|mix|edit|version|ver|cut|part)\s+\d+\b|\b\d{4}\s+(?:mix|remaster|edit|version|ver)\b""")
    private val numericToken = Regex("""\p{N}+""")
    private val bareEditionSuffix = Regex(
        """\s+((?:live|acoustic|album|single|demo|japanese|korean|chinese|cantonese|english)\s+(?:ver(?:sion)?\.?|edition)|radio edit|tv (?:size|edit))$""",
        RegexOption.IGNORE_CASE,
    )
    private val liveEditionDetail = Regex("""\blive\s+(?:at|in|from)\s+(.+)""")
    private val originalEditionLabels = setOf("", "original", "original version", "原版", "原曲")
    private val remixCredit = Regex("""^(?:remixer|remix(?:ed)? by)\s+(.+)$""")
    private val nonTitleNote = Regex(
        """^(?:原曲|原唱|作词|作曲|编曲|出自|出处|composer|original|with|feat|featuring|ft)(?:\s|$)|""" +
            """主题曲|主题歌|片尾曲|片头曲|\b(?:opening|ending|theme|soundtrack)\s+(?:theme|song|from)\b""",
    )
    private val nonArtistNote = Regex("""^(?:ex|former|from|of|with|feat|featuring|ft)(?:\s|$)""")
    private val unknownArtists = setOf("unknown", "unknown artist", "未知", "未知歌手", "未知艺术家")
    private val unknownReleases = setOf("", "unknown", "unknown album", "未知", "未知专辑")
    private val editionMarkers = mapOf(
        "live" to Regex("""\blive\b|现场|らいぶ"""),
        "remix" to Regex("""\b(?:remix(?:er|ed)?|rmx|dj mix|dance mix)\b|混音"""),
        "cover" to Regex("""\bcover\b|翻唱|かばー"""),
        "instrumental" to Regex("""\b(?:instrumental|inst|karaoke|off vocal)\b|伴奏|纯音乐|いんすと|からおけ"""),
        "acoustic" to Regex("""\bacoustic\b|不插电"""),
        "remaster" to Regex("""\bremaster(?:ed)?\b|重制"""),
        "re-recording" to Regex("""\bre\s?record(?:ed|ing)?\b|重新录制|再录"""),
        "album version" to Regex("""\balbum\s+(?:ver(?:sion)?|edit|mix)\b|专辑版"""),
        "single version" to Regex("""\bsingle\s+(?:ver(?:sion)?|edit|mix)\b|单曲版"""),
        "demo" to Regex("""\bdemo(?:\s+ver(?:sion)?)?\b|小样"""),
        "preview" to Regex("""^preview(?:\s+ver(?:sion)?)?$|试听版|试唱版"""),
        "sped up" to Regex("""\bsped(?: up)?\b|加速版"""),
        "slowed" to Regex("""\bslowed\b|慢速版"""),
        "short edit" to Regex("""\b(?:radio edit|short ver(?:sion)?|tv (?:size|edit))\b|短版"""),
        "extended edit" to Regex("""\bextended(?: mix| ver(?:sion)?)?\b|加长版"""),
        "japanese" to languageEdition("japanese|jp|jpn", "日本语|日语|日文"),
        "korean" to languageEdition("korean|kr|kor", "韩国语|韩语|韩文"),
        "chinese" to languageEdition("chinese|mandarin", "中文|国语|普通话"),
        "cantonese" to languageEdition("cantonese", "粤语"),
        "english" to languageEdition("english|en", "英文|英语"),
    )

    private data class CatalogPerformer(val name: String, val aliases: List<String> = emptyList()) {
        val keys = normalizedArtistNames(name) + aliases.flatMap(::normalizedArtistNames)
    }

    /**
     * Generates a prioritized list of complementary search queries for QQ Music / NetEase lookup.
     * Always preserves both an artist-qualified composition query and an artist-free title query
     * within the top 4 slots so circle/translated-artist/cross-vocalist recordings are discovered.
     */
    fun searchKeywords(metadata: MediaMetadata): List<String> {
        val title = LyricTextNormalizer.stripHtml(metadata.title).trim()
        if (title.isBlank()) return emptyList()
        val artists = metadata.catalogPerformers().filter { it.name.isNotBlank() }
        val parsed = parseTitle(title, artists)
        val catalogKeys = artists.flatMap(CatalogPerformer::keys).toSet()
        val cleaned = parsed.compositionWhen { it.isCreditedBy(catalogKeys) }.ifBlank { title }
        val baseComposition = parsed.base.trim().takeIf {
            it.isNotBlank() && normalize(it) != normalize(cleaned) && isMeaningfulComposition(normalize(it))
        }
        val coreTitle = (baseComposition ?: extractCoreTitle(cleaned)).takeIf {
            it.isNotBlank() && normalize(it) != normalize(cleaned) && isMeaningfulComposition(normalize(it))
        }
        val preferredVocalist = parsed.credits.firstOrNull { it.role == CreditRole.VOCALIST && it.isCreditedBy(catalogKeys) }
        val vocalist = preferredVocalist?.let { version ->
            artists.firstOrNull { artist -> artist.keys.any { it in version.artistKeys } }?.name
        }
        val allArtists = artists.joinToString(" ") { it.name.trim() }
        val primaryArtist = artists.firstOrNull()
        val alternate = primaryArtist?.aliases?.firstOrNull { alias ->
            alias.isNotBlank() && normalize(alias) != normalize(primaryArtist.name)
        }
        val translatedTitle = metadata.tns?.trim()?.takeIf { it.isNotEmpty() && normalize(it) != normalize(cleaned) }
        val focusedArtist = (vocalist ?: primaryArtist?.name)?.trim()?.takeIf(String::isNotEmpty)
        val fullTitleQuery = allArtists.takeIf(String::isNotEmpty)?.let { "$title $it" }

        val compositionQueries = listOfNotNull(
            allArtists.takeIf(String::isNotEmpty)?.let { "$cleaned $it" },
            alternate?.trim()?.let { "$cleaned $it" },
            translatedTitle?.let { if (focusedArtist == null) it else "$it $focusedArtist" },
            cleaned,
        ).distinct()

        // Preserve an artist-free composition search within the 4-query budget.
        val primaryQueries = if (compositionQueries.size == 4) {
            compositionQueries
        } else {
            val base = buildList {
                // When the track lists 3+ artists, primaryArtist is far more likely to match QQ than allArtists.
                if (artists.size >= 3 && focusedArtist != null) {
                    add("$cleaned $focusedArtist")
                    add(cleaned)
                    coreTitle?.let(::add)
                    addAll(compositionQueries)
                    fullTitleQuery?.let(::add)
                } else {
                    fullTitleQuery?.let(::add)
                    addAll(compositionQueries)
                    coreTitle?.let(::add)
                    if (focusedArtist != null && allArtists != focusedArtist) add("$cleaned $focusedArtist")
                }
            }.distinct()
            // Guarantee artist-free `cleaned` stays inside the first 4 queries.
            if (cleaned !in base.take(4) && cleaned in base) {
                (base.take(3) + cleaned + base.drop(3)).distinct()
            } else base
        }
        return (primaryQueries + listOfNotNull(
            focusedArtist?.let { "$cleaned $it" },
            coreTitle?.let { if (focusedArtist != null) "$it $focusedArtist" else it },
            coreTitle,
            fullTitleQuery,
            title,
        )).distinct()
    }

    internal fun recordingScore(
        origin: Track,
        candidate: Track,
        originTitleAlias: String? = null,
        originArtistAliases: List<List<String>> = emptyList(),
        candidateTitleAliases: List<String> = emptyList(),
        candidateArtistAliases: List<List<String>> = emptyList(),
        verifiedIsrc: Boolean = false,
    ): Int? = matchScore(
        origin.matchIdentity(listOfNotNull(originTitleAlias), originArtistAliases),
        candidate.matchIdentity(candidateTitleAliases, candidateArtistAliases),
        verifiedIsrc,
    )?.score

    fun selectBestMatch(metadata: MediaMetadata, candidates: List<ItemSong>): ItemSong? =
        rankMatches(metadata, candidates)?.firstOrNull()

    /** A null result means distinct recordings have indistinguishable strict metadata evidence. */
    fun rankMatches(metadata: MediaMetadata, candidates: List<ItemSong>): List<ItemSong>? =
        rankRecordings(metadata, candidates).ranked

    fun rankRecordings(metadata: MediaMetadata, candidates: List<ItemSong>): QQRecordingMatches {
        val validCandidates = candidates.filter { it.id > 0 }.distinctBy(ItemSong::id)
        if (validCandidates.isEmpty()) return QQRecordingMatches(emptyList())

        val native = validCandidates.firstOrNull { isNativeTrackMatch(metadata, it) }
        if (native != null) {
            val reissues = validCandidates.filter { it.id != native.id && native.sharesQQRecordingWith(it) }
                .sortedBy(ItemSong::id)
            val direct = listOf(native) + reissues
            val origin = metadata.matchIdentity()
            val scores = validCandidates.associate { item ->
                item.id to if (item.id == native.id) 100.0 else probeRelevanceScore(origin, item.matchIdentity(), item)
            }
            val probes = selectProbePool(direct, validCandidates, scores)
            return QQRecordingMatches(
                ranked = direct,
                probeCandidates = probes,
                catalogScores = scores,
            )
        }

        val origin = metadata.matchIdentity()
        val identities = validCandidates.map { candidate -> candidate to candidate.matchIdentity() }
        val ranked = identities.asSequence()
            .mapNotNull { (candidate, identity) ->
                matchScore(origin, identity)?.let { evidence -> candidate to evidence }
            }
            .sortedWith(compareByDescending<Pair<ItemSong, MatchEvidence>> { it.second.score }.thenBy { it.first.id })
            .toList()

        val ambiguousIndex = ranked.indices.firstOrNull { index ->
            val (candidate, evidence) = ranked[index]
            ranked.asSequence().drop(index + 1).takeWhile { evidence.score - it.second.score <= AMBIGUOUS_SCORE_DELTA }
                .any { !candidate.sharesQQRecordingWith(it.first) }
        }
        val direct = if (ambiguousIndex == 0) null else ranked.take(ambiguousIndex ?: ranked.size).map { it.first }
        val shortlist = if (direct == null) {
            val bestScore = ranked.first().second.score
            ranked.asSequence().takeWhile { bestScore - it.second.score <= AMBIGUOUS_SCORE_DELTA }
                .filter { it.second.canCompareTimeline }.map { it.first }.toList()
        } else emptyList()

        val catalogScores = HashMap<Long, Double>(identities.size * 2)
        val strictMap = ranked.associate { it.first.id to it.second.score }
        for ((song, identity) in identities) {
            val probe = probeRelevanceScore(origin, identity, song)
            val strictBonus = strictMap[song.id]?.let { 10.0 + it * 0.15 } ?: 0.0
            catalogScores[song.id] = probe + strictBonus
        }

        val directIds = (direct ?: shortlist).mapTo(mutableSetOf(), ItemSong::id)
        val wordAlternatives = timelineWordAlternatives(origin, identities.filterNot { it.first.id in directIds })
        val identitiesById = identities.associate { (song, identity) -> song.id to identity }
        val probePool = selectProbePool(
            priority = (direct ?: shortlist) + wordAlternatives,
            allCandidates = validCandidates,
            scores = catalogScores,
            origin = origin,
            identitiesById = identitiesById,
        )

        return QQRecordingMatches(
            ranked = direct,
            needsTimeline = shortlist,
            timelineWordAlternatives = wordAlternatives,
            probeCandidates = probePool,
            catalogScores = catalogScores,
        )
    }

    /**
     * Selects up to [MAX_PROBE_CANDIDATES] diverse, high-signal QQ candidates for single-shot
     * batched lyric fetching & timeline verification, across ALL providers.
     */
    private fun selectProbePool(
        priority: List<ItemSong>,
        allCandidates: List<ItemSong>,
        scores: Map<Long, Double>,
        origin: MatchIdentity? = null,
        identitiesById: Map<Long, MatchIdentity>? = null,
    ): List<ItemSong> {
        val result = ArrayList<ItemSong>(MAX_PROBE_CANDIDATES)
        val seenIds = HashSet<Long>()
        val groupCounts = HashMap<String, Int>()

        fun groupKey(song: ItemSong): String? {
            val ksongObj: ItemSong.Ksong? = song.ksong
            val fileObj: ItemSong.File? = song.file
            val ksongId = ksongObj?.id?.takeIf { it > 0 }
            val mediaMid = fileObj?.mediaMid?.takeIf(String::isNotBlank)
            return when {
                mediaMid != null -> "m:$mediaMid:${song.interval}"
                ksongId != null -> "k:$ksongId:${song.interval}"
                else -> null
            }
        }

        fun tryAdd(song: ItemSong, respectGroupCap: Boolean): Boolean {
            if (result.size >= MAX_PROBE_CANDIDATES || song.id in seenIds) return false
            if (respectGroupCap) {
                val gk = groupKey(song)
                if (gk != null && (groupCounts[gk] ?: 0) >= MAX_COPIES_PER_GROUP) return false
            }
            seenIds.add(song.id)
            groupKey(song)?.let { gk -> groupCounts[gk] = (groupCounts[gk] ?: 0) + 1 }
            result.add(song)
            return true
        }

        // First take priority matches (strict / shortlist / word alternatives).
        for (song in priority) tryAdd(song, respectGroupCap = false)

        // Then fill remaining slots with highest-scoring general candidates (universal across languages & providers).
        val scoredExtras = allCandidates
            .filter { it.id !in seenIds }
            .filter { song ->
                val identity = identitiesById?.get(song.id)
                if (origin != null && identity != null) isEligibleForTimelineProbe(origin, identity) else true
            }
            .sortedWith(compareByDescending<ItemSong> { scores[it.id] ?: 0.0 }.thenBy(ItemSong::id))

        for (song in scoredExtras) {
            if ((scores[song.id] ?: 0.0) < 28.0) break
            tryAdd(song, respectGroupCap = true)
            if (result.size >= MAX_PROBE_CANDIDATES) break
        }
        return result
    }

    private fun isEligibleForTimelineProbe(origin: MatchIdentity, candidate: MatchIdentity): Boolean {
        if ("instrumental" in candidate.editions && "instrumental" !in origin.editions) return false
        if ("preview" in candidate.editions && "preview" !in origin.editions) return false
        if (origin.durationMs > 0 && candidate.durationMs > 0) {
            val maxDelta = maxOf(15_000L, origin.durationMs / 10)
            if (abs(origin.durationMs - candidate.durationMs) > maxDelta) return false
        }
        val titleSim = bestTitleSimilarity(origin, candidate)
        val sameAlbum = albumSimilarity(origin, candidate) >= 0.72
        val tightDuration = origin.durationMs > 0 && candidate.durationMs > 0 &&
            abs(origin.durationMs - candidate.durationMs) <= 4_000L
        return titleSim >= 0.42 || (sameAlbum && tightDuration)
    }

    /**
     * Continuous, language-universal metadata relevance score in roughly [-40, 100].
     * Used for both probe-pool selection and lyric source sheet ordering.
     */
    private fun probeRelevanceScore(origin: MatchIdentity, candidate: MatchIdentity, song: ItemSong): Double {
        if ("instrumental" in candidate.editions && "instrumental" !in origin.editions) return -50.0
        if ("preview" in candidate.editions && "preview" !in origin.editions) return -40.0

        val titleSim = bestTitleSimilarity(origin, candidate)
        val titlePts = titleSim * 46.0

        val durationPts = if (origin.durationMs > 0 && candidate.durationMs > 0) {
            val delta = abs(origin.durationMs - candidate.durationMs)
            when {
                delta <= 1_000L -> 22.0
                delta <= 2_000L -> 19.0
                delta <= 4_000L -> 14.0
                delta <= 7_000L -> 8.0
                delta <= 12_000L -> 2.0
                else -> -15.0
            }
        } else 8.0

        val artistPts = when {
            origin.artistKeys.isEmpty() || candidate.artistKeys.isEmpty() -> 0.0
            samePerformerGroups(origin.performerGroups, candidate.performerGroups) -> 18.0
            origin.primaryArtistKeys.any { it in candidate.artistKeys } -> 14.0
            origin.artistKeys.any { it in candidate.artistKeys } -> 10.0
            else -> 0.0
        }

        val albumSim = albumSimilarity(origin, candidate)
        val albumPts = when {
            albumSim >= 0.99 -> 10.0
            albumSim >= 0.72 -> 7.0
            albumSim >= 0.50 -> 3.0
            else -> 0.0
        }

        val originArrangement = origin.editions - setOf("cover", "single version", "album version", "remaster")
        val candArrangement = candidate.editions - setOf("cover", "single version", "album version", "remaster")
        val editionPenalty = if (originArrangement != candArrangement) -22.0 else 0.0

        val originNumbers = titleNumbers(origin.creditedCompositionKey)
        val candNumbers = titleNumbers(candidate.creditedCompositionKey)
        val numberPenalty = if (originNumbers != candNumbers && (originNumbers.isNotEmpty() || candNumbers.isNotEmpty())) {
            -18.0
        } else 0.0

        val ksongObj: ItemSong.Ksong? = song.ksong
        val ksongHint = if ((ksongObj?.id ?: 0L) > 0L) 2.0 else 0.0
        return titlePts + durationPts + artistPts + albumPts + editionPenalty + numberPenalty + ksongHint
    }

    private fun bestTitleSimilarity(origin: MatchIdentity, candidate: MatchIdentity, includeParenthetical: Boolean = true): Double {
        val originForms = if (includeParenthetical) origin.searchableTitleForms else origin.primaryTitleForms
        val candForms = if (includeParenthetical) candidate.searchableTitleForms else candidate.primaryTitleForms
        var best = 0.0
        for (a in originForms) {
            if (a.isEmpty()) continue
            for (b in candForms) {
                if (b.isEmpty()) continue
                if (a == b) return 1.0
                val aCompact = a.filterNot(Char::isWhitespace)
                val bCompact = b.filterNot(Char::isWhitespace)
                if (aCompact.isNotEmpty() && aCompact == bCompact) {
                    best = maxOf(best, 0.98)
                    continue
                }
                if (aCompact.length >= 3 && bCompact.length >= 3) {
                    if (aCompact in bCompact || bCompact in aCompact) {
                        val ratio = minOf(aCompact.length, bCompact.length).toDouble() / maxOf(aCompact.length, bCompact.length)
                        // Prefix/containment of core title (e.g. `of Memories` in `of Memories feat. nachi`)
                        best = maxOf(best, 0.70 + 0.25 * ratio)
                        continue
                    }
                }
                val sim = LyricTextNormalizer.textSimilarity(aCompact, bCompact)
                if (sim > best) best = sim
            }
        }
        return best
    }

    private fun albumSimilarity(origin: MatchIdentity, candidate: MatchIdentity): Double {
        if (origin.albumKey in unknownReleases || candidate.albumKey in unknownReleases) return 0.0
        if (origin.fullAlbumKey == candidate.fullAlbumKey || origin.albumKey == candidate.albumKey) return 1.0
        val a = origin.albumKey.filterNot(Char::isWhitespace)
        val b = candidate.albumKey.filterNot(Char::isWhitespace)
        if (a.length >= 3 && b.length >= 3 && (a in b || b in a)) {
            val ratio = minOf(a.length, b.length).toDouble() / maxOf(a.length, b.length)
            return 0.72 + 0.25 * ratio
        }
        return LyricTextNormalizer.textSimilarity(a, b)
    }

    private data class TimelineWordCandidate(
        val song: ItemSong,
        val evidence: Int,
        val sameRelease: Boolean,
        val sharedPerformer: Boolean,
        val durationDelta: Long,
        val titleSim: Double,
    )

    // Discovers strong cross-performer/title-variant candidates; each must still pass lyric+timeline verification.
    private fun timelineWordAlternatives(
        origin: MatchIdentity,
        candidates: List<Pair<ItemSong, MatchIdentity>>,
    ): List<ItemSong> {
        val composition = origin.creditedCompositionKey
        if (origin.durationMs <= 0 || !isMeaningfulComposition(composition)) return emptyList()
        val originTitleNumbers = titleNumbers(composition)
        val arrangement = origin.editions - setOf("cover", "single version", "album version", "remaster")
        if ("instrumental" in arrangement || "preview" in arrangement) return emptyList()
        return candidates.mapNotNull { (song, candidate) ->
            val candArrangement = candidate.editions - setOf("cover", "single version", "album version", "remaster")
            if (candidate.durationMs <= 0 || candArrangement != arrangement) return@mapNotNull null
            val durationDelta = abs(origin.durationMs - candidate.durationMs)
            if (durationDelta > TIGHT_DURATION_DELTA_MS) return@mapNotNull null
            if ("remix" in arrangement && origin.remixers.isNotEmpty() && candidate.remixers.isNotEmpty() &&
                origin.remixers != candidate.remixers
            ) return@mapNotNull null
            if ("live" in arrangement && origin.liveEditions.isNotEmpty() && candidate.liveEditions.isNotEmpty() &&
                origin.liveEditions != candidate.liveEditions
            ) return@mapNotNull null

            val candidateComposition = candidate.creditedCompositionKey
            if (!isMeaningfulComposition(candidateComposition)) return@mapNotNull null
            if (originTitleNumbers != titleNumbers(candidateComposition)) return@mapNotNull null

            val exactComposition = composition == candidateComposition ||
                origin.baseTitleKey == candidate.baseTitleKey && origin.baseTitleKey.isNotBlank()
            val compactMatch = !exactComposition && sameTitleFormatting(composition, candidateComposition)
            val titleSim = bestTitleSimilarity(origin, candidate, includeParenthetical = false)
            val sharedPerformer = origin.artistKeys.any { it in candidate.artistKeys }
            val samePerformers = sharedPerformer && samePerformerGroups(origin.performerGroups, candidate.performerGroups)
            val albumSim = albumSimilarity(origin, candidate)
            val sameRelease = albumSim >= 0.72
            val independentRelease = sameRelease && origin.albumKey != composition && origin.albumKey != candidateComposition

            val evidence = when {
                samePerformers && exactComposition -> 6
                samePerformers && (compactMatch || titleSim >= 0.75) -> 5
                exactComposition -> 4
                compactMatch || (titleSim >= 0.75 && sameRelease) -> 3
                samePerformers && independentRelease -> 2
                else -> return@mapNotNull null
            }
            TimelineWordCandidate(song, evidence, sameRelease, sharedPerformer, durationDelta, titleSim)
        }.sortedWith(
            compareByDescending<TimelineWordCandidate> { it.evidence }
                .thenByDescending { it.sameRelease }
                .thenByDescending { it.sharedPerformer }
                .thenByDescending { it.titleSim }
                .thenBy { it.durationDelta },
        ).distinctBy { it.song.id }
            .take(MAX_TIMELINE_WORD_ALTERNATIVES)
            .map { it.song }
    }

    private fun isMeaningfulComposition(composition: String): Boolean {
        val characters = composition.codePoints().filter(Character::isLetterOrDigit).toArray()
        return characters.size >= 4 || characters.size >= 2 && characters.any {
            Character.UnicodeScript.of(it) in setOf(
                Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA,
                Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL,
            )
        }
    }

    fun isNativeTrackMatch(metadata: MediaMetadata, candidate: ItemSong): Boolean =
        metadata.trackRef.providerId == QQ_PROVIDER && candidate.id > 0 &&
            (metadata.trackRef.trackId == candidate.mid || metadata.trackRef.trackId == candidate.id.toString())

    fun isStoredSongCompatible(metadata: MediaMetadata, stored: QQSong): Boolean {
        if (stored.qid.toLongOrNull()?.let { it > 0 } != true) return false
        if (metadata.trackRef.providerId == QQ_PROVIDER) {
            if (metadata.trackRef.trackId == stored.qid) return true
            stored.mid?.takeIf(String::isNotBlank)?.let { return metadata.trackRef.trackId == it }
        }
        val identity = MatchIdentity(
            title = stored.title,
            artists = stored.artist.split(storedArtistSeparator).map { CatalogPerformer(it) },
            album = stored.album,
            durationMs = stored.duration * 1_000,
        )
        return matchScore(metadata.matchIdentity(), identity) != null
    }

    private fun MediaMetadata.catalogPerformers() = artists.map { CatalogPerformer(it.name, it.alias.orEmpty()) }

    private fun MediaMetadata.matchIdentity() = MatchIdentity(
        title = title,
        alternativeTitles = listOfNotNull(tns),
        artists = catalogPerformers(),
        album = album.title,
        durationMs = duration,
        edition = recordingVersion.orEmpty(),
        explicitEdition = true,
    )

    private fun Track.matchIdentity(alternativeTitles: List<String>, artistAliases: List<List<String>> = emptyList()) =
        MatchIdentity(
            title = title,
            alternativeTitles = alternativeTitles,
            artists = artists.mapIndexed { index, artist -> CatalogPerformer(artist.name, artistAliases.getOrNull(index).orEmpty()) },
            album = album.title,
            durationMs = durationMs,
            edition = version.orEmpty(),
            explicitEdition = true,
        )

    private fun ItemSong.matchIdentity(): MatchIdentity {
        val catalogAlbum: ItemSong.Album? = album
        return MatchIdentity(
            title = title.orEmpty().ifBlank { name.orEmpty() },
            alternativeTitles = listOf(name.orEmpty(), subtitle.orEmpty(), titleMain.orEmpty()),
            artists = singer.orEmpty().filterNotNull().map { performer ->
                val cleanName = LyricTextNormalizer.stripHtml(performer.name.orEmpty())
                val cleanTitle = LyricTextNormalizer.stripHtml(performer.title.orEmpty())
                CatalogPerformer(cleanName.ifBlank { cleanTitle }, listOf(cleanTitle))
            },
            album = catalogAlbum?.title.orEmpty().ifBlank { catalogAlbum?.name.orEmpty() },
            durationMs = interval * 1_000,
            edition = titleExtra.orEmpty(),
        )
    }

    private data class MatchEvidence(val score: Int, val canCompareTimeline: Boolean)

    private fun matchScore(origin: MatchIdentity, other: MatchIdentity, verifiedIsrc: Boolean = false): MatchEvidence? {
        val durationDifference = if (origin.durationMs > 0 && other.durationMs > 0) {
            abs(origin.durationMs - other.durationMs)
        } else null
        val durationTolerance = (origin.durationMs / 40).coerceIn(1_200L, MAX_DURATION_DELTA_MS)
        if (durationDifference != null && durationDifference > durationTolerance) return null
        if (origin.editions != other.editions) return null
        if (origin.remixers.isNotEmpty() && other.remixers.isNotEmpty() && origin.remixers.none { it in other.remixers }) {
            return null
        }
        if (origin.liveEditions.isNotEmpty() && other.liveEditions.isNotEmpty() && origin.liveEditions != other.liveEditions) {
            return null
        }
        if (verifiedIsrc) {
            val compatibleTiming = durationDifference != null
            if (!origin.title.hasCompatibleGuests(other.title) ||
                !origin.supportsVocalistCreditOn(other, compatibleTiming) ||
                !other.supportsVocalistCreditOn(origin, compatibleTiming)
            ) return null
            return MatchEvidence(100, canCompareTimeline = false)
        }

        val sameAlbum = origin.albumKey.isNotBlank() && origin.albumKey == other.albumKey
        val tightDuration = durationDifference != null && durationDifference <= TIGHT_DURATION_DELTA_MS
        val primaryArtistMatch = origin.primaryArtistKeys.any { it in other.creditedArtistKeys } &&
            other.primaryArtistKeys.any { it in origin.creditedArtistKeys }
        if (origin.artistKeys.none { it in other.artistKeys }) return null
        if (durationDifference == null && (!sameAlbum || origin.artistKeys.none { it in other.creditedArtistKeys })) {
            return null
        }
        // A secondary artist alone needs recording evidence beyond the song name.
        if (origin.primaryArtistKeys.none { it in other.artistKeys } && !sameAlbum && !tightDuration) return null
        if (origin.performerGroups.size > 1 && other.performerGroups.size > 1 &&
            !performerGroupSubset(origin.performerGroups, other.performerGroups) &&
            !performerGroupSubset(other.performerGroups, origin.performerGroups)
        ) return null

        val compatibleTiming = tightDuration || (durationDifference == null && sameAlbum)
        if (!origin.supportsVocalistCreditOn(other, compatibleTiming) ||
            !other.supportsVocalistCreditOn(origin, compatibleTiming)
        ) return null
        if (!origin.title.hasCompatibleGuests(other.title)) return null

        val fullTitleMatch = origin.title.fullKey.isNotBlank() && origin.title.fullKey == other.title.fullKey
        val originKey = origin.compositionKeyComparedTo(other, primaryArtistMatch, sameAlbum, tightDuration)
        val otherKey = other.compositionKeyComparedTo(origin, primaryArtistMatch, sameAlbum, tightDuration)
        val exactComposition = originKey.isNotBlank() && originKey == otherKey
        val fullArtistMatch = primaryArtistMatch && samePerformerGroups(origin.performerGroups, other.performerGroups)
        val formattingMatch = fullArtistMatch && (sameAlbum || tightDuration) &&
            sameTitleFormatting(originKey, otherKey)
        val alternateTitleMatch = fullArtistMatch && tightDuration &&
            (originKey in other.titleAliases || otherKey in origin.titleAliases)
        val parentheticalAlias = fullArtistMatch && sameAlbum && tightDuration &&
            (originKey in other.title.parentheticalAliases || otherKey in origin.title.parentheticalAliases)
        val closeTitle = fullArtistMatch && sameAlbum && tightDuration &&
            origin.title.canCompareLoosely && other.title.canCompareLoosely && nearTitle(originKey, otherKey)
        val titleScore = when {
            fullTitleMatch -> 40
            exactComposition -> 35
            formattingMatch -> 32
            alternateTitleMatch -> 25
            parentheticalAlias -> 20
            closeTitle -> 16
            else -> return null
        }
        val artistScore = when {
            fullArtistMatch -> 25
            origin.artistKeys.any { it in other.creditedArtistKeys } -> 18
            else -> 12
        }
        val albumScore = when {
            origin.fullAlbumKey.isNotBlank() && origin.fullAlbumKey == other.fullAlbumKey -> 15
            sameAlbum -> 10
            else -> 0
        }
        val timingScore = when {
            durationDifference == null -> -5
            durationDifference <= 1_000L -> 8
            tightDuration -> 5
            else -> 0
        }
        val compareTimeline = (fullTitleMatch || exactComposition || formattingMatch) && tightDuration && primaryArtistMatch
        return MatchEvidence(titleScore + artistScore + albumScore + timingScore, compareTimeline)
    }

    private class MatchIdentity(
        title: String,
        alternativeTitles: List<String> = emptyList(),
        private val artists: List<CatalogPerformer>,
        album: String,
        val durationMs: Long,
        edition: String = "",
        explicitEdition: Boolean = false,
    ) {
        val title = parseTitle(title, artists, edition)
        val fullAlbumKey = normalize(album)
        val albumKey = normalize(baseTitle(album))
        val titleAliases = titleAliasKeys(alternativeTitles)
        val creditedArtistKeys = artists.flatMap(CatalogPerformer::keys).toSet()
        val creditedCompositionKey get() = normalize(title.compositionWhen { it.isCreditedBy(creditedArtistKeys) })
        val baseTitleKey = normalize(this.title.base)
        val primaryTitleForms: List<String> = buildList {
            if (this@MatchIdentity.title.fullKey.isNotBlank()) add(this@MatchIdentity.title.fullKey)
            if (creditedCompositionKey.isNotBlank()) add(creditedCompositionKey)
            if (baseTitleKey.isNotBlank()) add(baseTitleKey)
            val core = normalize(extractCoreTitle(this@MatchIdentity.title.base))
            if (core.isNotBlank() && isMeaningfulComposition(core)) add(core)
            addAll(titleAliases)
        }.distinct()
        val searchableTitleForms: List<String> = (primaryTitleForms + this@MatchIdentity.title.parentheticalAliases).distinct()
        val performerGroups = artists.map(CatalogPerformer::keys).filter { it.isNotEmpty() }.distinct()
        val artistKeys = creditedArtistKeys + this.title.credits
            .filter { it.role == CreditRole.GUEST }.flatMap(TitleCredit::artistKeys)
        val primaryArtistKeys = artists.firstOrNull { it.keys.isNotEmpty() }?.keys.orEmpty()
        val editions = this.title.editions + qualifiedEditions(album) + declaredEditions(edition, explicitEdition, artists)
        val remixers = this.title.remixers + listOfNotNull(parseRemixer(edition))
        val liveEditions = this.title.liveEditions + listOfNotNull(parseLiveDetail(edition))

        fun supportsVocalistCreditOn(other: MatchIdentity, compatibleTiming: Boolean): Boolean {
            val versions = title.credits.filter { it.role == CreditRole.VOCALIST }
            if (versions.isEmpty()) return true
            val otherVersions = other.title.credits.filter { it.role == CreditRole.VOCALIST }
            if (otherVersions.isNotEmpty()) {
                return versions.size == otherVersions.size && versions.all { version ->
                    otherVersions.any { it.samePerformers(version) }
                }
            }
            return compatibleTiming && !other.title.unresolvedVersion &&
                versions.all { version ->
                    version.isCreditedBy(creditedArtistKeys) && version.isCreditedBy(other.creditedArtistKeys) &&
                        other.artists.all { artist -> artist.keys.any { it in version.artistKeys } } &&
                        other.title.credits.all { otherCredit -> otherCredit.artistKeys.any { it in version.artistKeys } }
                }
        }

        fun compositionKeyComparedTo(
            other: MatchIdentity,
            primaryArtistMatch: Boolean,
            sameAlbum: Boolean,
            tightDuration: Boolean,
        ): String = normalize(title.compositionWhen { credit ->
            when (credit.role) {
                CreditRole.VOCALIST -> credit.isCreditedBy(creditedArtistKeys) || credit.isCreditedBy(other.creditedArtistKeys)
                CreditRole.GUEST -> {
                    val sharedCredit = other.title.credits.any { it.role == credit.role && it.samePerformers(credit) }
                    val creditedHere = credit.isCreditedBy(creditedArtistKeys)
                    val creditedThere = credit.isCreditedBy(other.creditedArtistKeys)
                    val sharedRelease = sameAlbum && primaryArtistMatch && creditedHere &&
                        other.artists.all { artist -> artist.keys.any { it in creditedArtistKeys } }
                    (primaryArtistMatch && creditedThere) || sharedRelease ||
                        (tightDuration && creditedThere && !credit.inline) ||
                        (sharedCredit && primaryArtistMatch && (creditedHere || creditedThere))
                }
            }
        })
    }

    private enum class CreditRole { GUEST, VOCALIST }

    private data class TitleCredit(
        val role: CreditRole,
        val performers: List<Set<String>>,
        val inline: Boolean = false,
    ) {
        val artistKeys = performers.flatten().toSet()

        fun isCreditedBy(catalogKeys: Set<String>): Boolean =
            performers.all { performer -> performer.any { it in catalogKeys } }

        fun samePerformers(other: TitleCredit): Boolean = samePerformerGroups(performers, other.performers)
    }

    private fun samePerformerGroups(first: List<Set<String>>, second: List<Set<String>>): Boolean =
        first.size == second.size && performerGroupSubset(first, second)

    private fun performerGroupSubset(first: List<Set<String>>, second: List<Set<String>>): Boolean {
        if (first.size > second.size) return false
        val choices = first.map { keys -> second.indices.filter { index -> keys.any { it in second[index] } } }
        val assignments = IntArray(second.size) { -1 }
        fun assign(performer: Int, visited: BooleanArray): Boolean {
            for (candidate in choices[performer]) {
                if (visited[candidate]) continue
                visited[candidate] = true
                val current = assignments[candidate]
                if (current == -1 || assign(current, visited)) {
                    assignments[candidate] = performer
                    return true
                }
            }
            return false
        }
        return first.indices.all { assign(it, BooleanArray(second.size)) }
    }

    private data class InlineCredit(val label: TitleCredit, val text: String)

    private class ParsedTitle(
        val fullKey: String,
        val base: String,
        private val inlineCredits: List<InlineCredit>,
        private val annotatedCredits: List<Pair<TitleCredit, String>>,
        declaredCredit: TitleCredit?,
        val parentheticalAliases: Set<String>,
        val editions: Set<String>,
        val remixers: Set<String>,
        val liveEditions: Set<String>,
        val unresolvedVersion: Boolean,
    ) {
        val credits: List<TitleCredit> =
            mergeTitleCredits(annotatedCredits.map { it.first } + inlineCredits.map(InlineCredit::label) + listOfNotNull(declaredCredit))
        val canCompareLoosely = !unresolvedVersion && editions.isEmpty()

        fun compositionWhen(confirmed: (TitleCredit) -> Boolean): String {
            val remainingInlineCredits = inlineCredits.filterNot { confirmed(it.label) }.map(InlineCredit::text)
            val remainingNotes = annotatedCredits.filterNot { confirmed(it.first) }.map { it.second }
            return (listOf(base) + remainingInlineCredits + remainingNotes).joinToString(" ").trim()
        }

        fun hasCompatibleGuests(other: ParsedTitle): Boolean {
            val first = credits.filter { it.role == CreditRole.GUEST }.flatMap(TitleCredit::performers)
            val second = other.credits.filter { it.role == CreditRole.GUEST }.flatMap(TitleCredit::performers)
            if (first.isEmpty() || second.isEmpty()) return true
            return samePerformerGroups(first.distinct(), second.distinct())
        }
    }

    private fun mergeTitleCredits(credits: List<TitleCredit>): List<TitleCredit> {
        val unique = mutableListOf<TitleCredit>()
        for (credit in credits) {
            if (unique.none { it.role == credit.role && it.samePerformers(credit) }) unique.add(credit)
        }
        return unique
    }

    private fun parseTitle(rawTitle: String, performers: List<CatalogPerformer>, declaredLabel: String = ""): ParsedTitle {
        val title = LyricTextNormalizer.stripHtml(rawTitle)
        val capturedNotes = notes(title)
        val noteCredits = capturedNotes.mapNotNull { note -> parseCredit(note, performers)?.let { it to note } }
        val noteEditions = capturedNotes.filter { note -> noteCredits.none { it.second == note } }.flatMap(::editions)
        val visibleTitle = withoutNotes(title)
        val segments = titleSeparator.split(visibleTitle).toMutableList()
        val dashLabels = mutableListOf<String>()
        val inlineCredits = mutableListOf<InlineCredit>()

        while (segments.size > 1) {
            val label = segments.last()
            val credit = parseCredit(label, performers)
            if (credit == null && editions(label).isEmpty()) break
            segments.removeAt(segments.lastIndex)
            if (credit != null) inlineCredits += InlineCredit(credit, label)
            else dashLabels += label
        }

        var composition = segments.joinToString(" - ").ifBlank { visibleTitle.ifBlank { title.trim() } }
        // Handle compact dash version labels like `幻想コネクト-森羅万象ver.-` without spaces around hyphens.
        compactVersionDashSuffix.find(composition)?.let { suffix ->
            val label = suffix.groupValues[1].trim()
            val prefix = composition.substring(0, suffix.range.first).trim()
            if (prefix.isNotBlank()) {
                val credit = parseCredit(label, performers)
                val ed = editions(label)
                if (credit != null) {
                    inlineCredits += InlineCredit(credit, label)
                    composition = prefix
                } else if (ed.isNotEmpty()) {
                    dashLabels += label
                    composition = prefix
                }
            }
        }
        bareEditionSuffix.find(composition)?.let { suffix ->
            val label = suffix.groupValues[1]
            if (editions(label).isNotEmpty()) {
                dashLabels += label
                composition = composition.substring(0, suffix.range.first)
            }
        }
        val catalogKeys = performers.flatMap(CatalogPerformer::keys).toSet()

        while (true) {
            val vocalLabelStart = nameBeforeVersionLabel(composition)?.let { beforeLabel ->
                whitespace.findAll(beforeLabel).map { it.range.last + 1 }.firstOrNull { start ->
                    parseCredit(composition.substring(start), performers)?.let { it.isCreditedBy(catalogKeys) } == true
                }
            }
            val guestLabelStart = trailingGuestCredit.find(composition)?.groups?.get(1)?.range?.first
            val labelStart = vocalLabelStart ?: guestLabelStart
            val label = labelStart?.let { composition.substring(it).trim() }
            val credit = label?.let { parseCredit(it, performers, inline = true) }
            if (labelStart == null || label == null || credit == null) break
            inlineCredits += InlineCredit(credit, label)
            composition = composition.substring(0, labelStart).trimEnd()
        }

        val qualifierTexts = capturedNotes + dashLabels
        return ParsedTitle(
            fullKey = normalize(title),
            base = composition,
            inlineCredits = inlineCredits.asReversed(),
            annotatedCredits = noteCredits,
            declaredCredit = parseCredit(declaredLabel, performers),
            parentheticalAliases = titleAliasKeys(parentheses(title).filter { note -> noteCredits.none { it.second == note } }),
            editions = (noteEditions + dashLabels.flatMap(::editions)).toSet(),
            remixers = qualifierTexts.mapNotNull(::parseRemixer).toSet(),
            liveEditions = qualifierTexts.mapNotNull(::parseLiveDetail).toSet(),
            unresolvedVersion = nameBeforeVersionLabel(composition) != null,
        )
    }

    private fun extractCoreTitle(title: String): String {
        val folded = LyricTextNormalizer.foldWidth(title).trim()
        subtitleSplitRegex.find(folded)?.let { m ->
            val head = folded.substring(0, m.range.first).trim()
            if (isMeaningfulComposition(normalize(head))) return head
        }
        bilingualSplitRegex.find(folded)?.let { m ->
            val head = folded.substring(0, m.range.first).trim()
            if (isMeaningfulComposition(normalize(head))) return head
        }
        return folded
    }

    private fun parseCredit(
        label: String,
        performers: List<CatalogPerformer>,
        inline: Boolean = false,
    ): TitleCredit? {
        val guest = guestCreditLabel.matchEntire(label.trim())?.groupValues?.get(1)
        if (guest != null) {
            return performerKeys(guest, performers).takeIf { it.isNotEmpty() }?.let {
                TitleCredit(CreditRole.GUEST, it, inline = inline)
            }
        }
        val vocalist = nameBeforeVersionLabel(label) ?: return null
        if (normalize(label) in originalEditionLabels || editions(label).isNotEmpty()) return null
        return performerKeys(vocalist, performers).takeIf { it.isNotEmpty() }?.let {
            TitleCredit(CreditRole.VOCALIST, it, inline = inline)
        }
    }

    private fun performerKeys(value: String, performers: List<CatalogPerformer>): List<Set<String>> {
        val wholeName = normalizedArtistNames(value)
        val exactPerformer = performers.firstOrNull { performer -> wholeName.any { it in performer.keys } }
        if (exactPerformer != null) return listOf(exactPerformer.keys)
        return performerSeparator.split(value).mapNotNull { part ->
            normalizedArtistNames(part).takeIf { it.isNotEmpty() }?.let { keys ->
                performers.firstOrNull { performer -> keys.any { it in performer.keys } }?.keys ?: keys
            }
        }.distinct()
    }

    private fun nameBeforeVersionLabel(value: String): String? {
        val title = value.trim()
        val label = trailingVersionLabel.find(title) ?: return null
        return title.substring(0, label.range.first).trimEnd().takeIf(String::isNotBlank)
    }

    private fun baseTitle(title: String): String {
        return separatedSuffix.replace(withoutNotes(title)) { match ->
            if (editions(match.groupValues[1]).isEmpty()) match.value else ""
        }.trim()
    }

    private fun withoutNotes(title: String): String =
        titleNotes.replace(LyricTextNormalizer.foldWidth(title), " ").replace(whitespace, " ").trim()

    private fun notes(text: String): List<String> = titleNotes.findAll(LyricTextNormalizer.foldWidth(text))
        .map { it.value.substring(1, it.value.length - 1) }.toList()

    private fun parentheses(text: String): List<String> = titleNotes.findAll(LyricTextNormalizer.foldWidth(text))
        .filter { it.value.startsWith('(') }.map { it.value.substring(1, it.value.length - 1) }.toList()

    private fun titleAliasKeys(values: List<String>): Set<String> = values
        .filter { alias ->
            editions(alias).isEmpty() && notes(alias).none { parseCredit(it, emptyList()) != null } &&
                trailingGuestCredit.find(alias) == null && nameBeforeVersionLabel(alias) == null
        }
        .map(::normalize)
        .filter { it.isNotBlank() && !nonTitleNote.containsMatchIn(it) }
        .toSet()

    private fun qualifiedEditions(text: String): Set<String> = notes(text)
        .plus(separatedSuffix.find(LyricTextNormalizer.foldWidth(text))?.groupValues?.get(1).orEmpty())
        .flatMap(::editions)
        .toSet()

    private fun editions(text: String): Set<String> {
        val normalized = normalize(text)
        val known = editionMarkers.filterValues { it.containsMatchIn(normalized) }.keys
        return if (numericEdition.containsMatchIn(normalized)) known + normalized else known
    }

    private fun declaredEditions(text: String, explicit: Boolean, performers: List<CatalogPerformer>): Set<String> {
        val recognized = editions(text)
        if (recognized.isNotEmpty()) return recognized
        val label = normalize(text)
        if (!explicit || label in originalEditionLabels || parseCredit(text, performers) != null) return emptySet()
        return setOf(label)
    }

    private fun parseRemixer(text: String): String? = remixCredit.matchEntire(normalize(text))?.groupValues?.get(1)

    private fun parseLiveDetail(text: String): String? = liveEditionDetail.find(normalize(text))?.groupValues?.get(1)

    private fun languageEdition(latinNames: String, otherNames: String) = Regex(
        """^(?:$latinNames)$|\b(?:$latinNames)\s+(?:language|ver(?:sion)?|edition)\b|(?:$otherNames)(?:版| ver|ばーじょん)""",
    )

    private fun normalizedArtistNames(value: String): Set<String> =
        (listOf(value, baseTitle(value)) + parentheses(value).filter { note -> editions(note).isEmpty() })
            .map(::normalize)
            .filter { it.isNotBlank() && it !in unknownArtists && !nonArtistNote.containsMatchIn(it) }
            .toSet()

    private fun sameTitleFormatting(first: String, second: String): Boolean {
        val compact = first.filterNot(Char::isWhitespace)
        return compact.length >= 5 && compact == second.filterNot(Char::isWhitespace)
    }

    private fun titleNumbers(title: String): List<String> = numericToken.findAll(title).map { it.value }.toList()

    private fun nearTitle(first: String, second: String): Boolean {
        if (first.length !in 8..128 || second.length !in 8..128 || first == second) return false
        if (titleNumbers(first) != titleNumbers(second)) return false
        val a = first.codePoints().toArray()
        val b = second.codePoints().toArray()
        if (abs(a.size - b.size) > 1 || alphabetOf(a) != alphabetOf(b)) return false
        val shorter = if (a.size <= b.size) a else b
        val longer = if (a.size <= b.size) b else a
        val mismatch = shorter.indices.firstOrNull { shorter[it] != longer[it] } ?: return shorter.size != longer.size
        if (shorter.size < longer.size) return (mismatch until shorter.size).all { shorter[it] == longer[it + 1] }
        if ((mismatch + 1 until shorter.size).all { shorter[it] == longer[it] }) return true
        return mismatch + 1 < shorter.size && shorter[mismatch] == longer[mismatch + 1] &&
            shorter[mismatch + 1] == longer[mismatch] &&
            (mismatch + 2 until shorter.size).all { shorter[it] == longer[it] }
    }

    private fun alphabetOf(title: IntArray): Set<Character.UnicodeScript> =
        title.map(Character.UnicodeScript::of).filterTo(mutableSetOf()) {
            it != Character.UnicodeScript.COMMON && it != Character.UnicodeScript.INHERITED
        }

    internal fun normalize(value: String): String =
        LyricTextNormalizer.normalizeCatalog(value, foldCjkScript = true, foldKana = true)
}
