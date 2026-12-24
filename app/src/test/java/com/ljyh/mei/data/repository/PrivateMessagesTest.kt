package com.ljyh.mei.data.repository

import com.google.gson.JsonParser
import com.ljyh.mei.source.shared.SourceConversationPage
import com.ljyh.mei.source.shared.SourceMessageContact
import com.ljyh.mei.source.shared.SourcePrivateConversation
import com.ljyh.mei.ui.screen.social.ConversationUiState
import com.ljyh.mei.ui.screen.social.ConversationsUiState
import com.ljyh.mei.ui.screen.social.filterAggregatedOfficialConversations
import com.ljyh.mei.ui.screen.social.isOfficialListFullyRead
import com.ljyh.mei.ui.screen.social.markConversationRead
import com.ljyh.mei.ui.screen.social.markOfficialGroupRead
import com.ljyh.mei.ui.screen.social.mergeRefreshedConversations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateMessagesTest {
    @Test
    fun draftSurvivesInitialBindingAndIsClearedForAnotherOwner() {
        val composing = ConversationUiState(userId = "recipient", draft = "A pending message")
        val netease = composing.withOwner("netease", "listener")
        assertEquals(composing.draft, netease.draft)
        assertEquals(composing.draft, netease.withOwner("netease", "listener").draft)
        assertEquals("", netease.withOwner("netease", "another-listener").draft)
        assertEquals("", netease.withOwner("qqmusic", "listener").draft)
    }

    @Test
    fun sharedMessagesPreserveOpaqueIdentifiersAndOwnedResources() {
        val source = "plugin.messages"
        val message = com.ljyh.mei.source.shared.parseSourceMessage(source, JsonParser.parseString("""
            {"id":"9223372036854775806/message","fromUser":{"id":"user/alpha","nickname":"Sender"},
             "toUser":{"id":"user/beta","nickname":"Recipient"},"time":1700000000000,
             "payload":{"text":"Hello","resource":{"kind":"Song","id":"track/string/id","title":"Shared song"}}}
        """.trimIndent()))
        assertEquals("9223372036854775806/message", message.id)
        assertEquals("user/alpha", message.fromUser?.id)
        assertEquals(source, message.fromUser?.providerId)
        assertEquals(com.ljyh.mei.source.api.TrackRef(source, "track/string/id"), message.payload.resource?.ref)
        assertEquals("Hello", message.payload.summary)
    }

    @Test
    fun sharedRoomPlaybackKeepsForeignLookingIdentifiersWithinItsOwner() {
        val snapshot = com.ljyh.mei.source.shared.parseTogetherPlayback("plugin.room", JsonParser.parseString("""
            {"songIds":["42","track/string/id","42"],"playMode":"LIST",
             "command":{"commandType":"GOTO","targetSongId":"track/string/id","formerSongId":null,
                        "progressMs":1234,"isPlaying":false,"clientSequence":2,"serverSequence":3}}
        """.trimIndent()))
        assertEquals(listOf("42", "track/string/id", "42"), snapshot.tracks.map { it.trackId })
        assertTrue(snapshot.tracks.all { it.providerId == "plugin.room" })
        assertEquals(com.ljyh.mei.source.api.TrackRef("plugin.room", "track/string/id"), snapshot.command?.target)
        assertEquals(false, snapshot.command?.isPlaying)
        assertEquals(1234L, snapshot.command?.progressMs)
    }

    @Test
    fun markConversationReadClearsTargetUnreadWithoutTouchingOfficialGroup() {
        val self = SourceMessageContact("netease", "100", "Self", null, null, null)
        val alice = SourceMessageContact("netease", "200", "Alice", null, null, null)
        val bob = SourceMessageContact("netease", "300", "Bob", null, null, null)
        val official = SourceMessageContact("netease", "8888", "官方号消息", null, null, null)
        val state = ConversationsUiState(
            isLoading = false,
            currentUserId = self.id,
            providerId = "netease",
            conversations = listOf(
                SourcePrivateConversation("netease", "c-alice", alice, self, 200L, "Hi", unreadCount = 3),
                SourcePrivateConversation("netease", "c-official", official, self, 150L, "Notice", unreadCount = 2, isOfficialGroup = true),
                SourcePrivateConversation("netease", "c-bob", self, bob, 100L, "Hey", unreadCount = 1),
            ),
        )

        val cleared = state.markConversationRead("200")
        assertEquals(0, cleared.conversations[0].unreadCount)
        assertEquals(2, cleared.conversations[1].unreadCount)
        assertEquals(1, cleared.conversations[2].unreadCount)
        assertSame(cleared, cleared.markConversationRead("200"))
        assertSame(cleared, cleared.markConversationRead("8888"))
    }

    @Test
    fun silentRefreshMergePreservesPaginatedTailAndAvoidsChurnWhenUnchanged() {
        fun conversation(id: String, time: Long, unread: Int = 0) = SourcePrivateConversation(
            providerId = "netease",
            id = id,
            fromUser = SourceMessageContact("netease", "user-$id", "User $id", null, null, null),
            toUser = null,
            lastMessageTime = time,
            summary = "Msg $id",
            unreadCount = unread,
        )

        val first = conversation("1", 500L, unread = 0)
        val second = conversation("2", 400L, unread = 2)
        val third = conversation("3", 300L, unread = 1)
        val nonPaginated = ConversationsUiState(
            isLoading = false,
            conversations = listOf(first, second),
            nextTime = null,
            providerId = "netease",
            currentUserId = "100",
        )
        val identicalPage = SourceConversationPage(listOf(first, second), hasMore = false, nextTime = -1)
        val unchanged = nonPaginated.mergeRefreshedConversations(
            page = identicalPage,
            officialMessages = false,
            preserveTail = false,
            providerId = "netease",
            currentUserId = "100",
        )
        assertEquals(nonPaginated, unchanged)
        assertNull(unchanged.nextTime)

        val paginated = ConversationsUiState(
            isLoading = false,
            conversations = listOf(first, second, third),
            nextTime = 200L,
            providerId = "netease",
            currentUserId = "100",
        )
        val refreshedPageOne = SourceConversationPage(
            conversations = listOf(third.copy(lastMessageTime = 600L, unreadCount = 0), first),
            hasMore = true,
            nextTime = 450L,
        )
        val merged = paginated.mergeRefreshedConversations(
            page = refreshedPageOne,
            officialMessages = true,
            preserveTail = true,
            providerId = "netease",
            currentUserId = "100",
        )
        assertEquals(listOf("3", "1", "2"), merged.conversations.map { it.id })
        assertEquals(0, merged.conversations.first().unreadCount)
        assertEquals(200L, merged.nextTime)
        assertFalse(merged.isLoading)
    }

    @Test
    fun officialGroupOptimisticReadRequiresFullyLoadedReadList() {
        val self = SourceMessageContact("netease", "100", "Self", null, null, null)
        val officialAccount = SourceMessageContact("netease", "901", "网易云小秘书", null, null, null)
        val officialGroup = SourceMessageContact("netease", "8888", "官方号消息", null, null, null)
        val normalUser = SourceMessageContact("netease", "200", "Alice", null, null, null)
        val readRow = SourcePrivateConversation("netease", "o-1", officialAccount, null, 200L, "Hello", unreadCount = 0)
        val unreadRow = readRow.copy(unreadCount = 2)

        assertFalse(ConversationsUiState(isLoading = true, conversations = listOf(readRow)).isOfficialListFullyRead())
        assertFalse(ConversationsUiState(isLoading = false, isLoadingMore = true, conversations = listOf(readRow)).isOfficialListFullyRead())
        assertFalse(ConversationsUiState(isLoading = false, error = "boom", conversations = listOf(readRow)).isOfficialListFullyRead())
        assertFalse(ConversationsUiState(isLoading = false, nextTime = 123L, conversations = listOf(readRow)).isOfficialListFullyRead())
        assertFalse(ConversationsUiState(isLoading = false, nextTime = null, conversations = listOf(unreadRow)).isOfficialListFullyRead())
        assertTrue(ConversationsUiState(isLoading = false, nextTime = null, conversations = listOf(readRow)).isOfficialListFullyRead())
        assertTrue(ConversationsUiState(isLoading = false, nextTime = null, conversations = emptyList()).isOfficialListFullyRead())

        val outer = ConversationsUiState(
            isLoading = false,
            currentUserId = self.id,
            providerId = "netease",
            conversations = listOf(
                SourcePrivateConversation("netease", "c-official", officialGroup, self, 200L, "Notice", unreadCount = 3, isOfficialGroup = true),
                SourcePrivateConversation("netease", "c-normal", normalUser, self, 100L, "Hi", unreadCount = 4, isOfficialGroup = false),
            ),
        )
        val cleared = outer.markOfficialGroupRead()
        assertEquals(0, cleared.conversations[0].unreadCount)
        assertEquals(4, cleared.conversations[1].unreadCount)
        assertSame(cleared, cleared.markOfficialGroupRead())
    }

    @Test
    fun outerPrivateListFiltersOnlyAggregatedOfficialParticipants() {
        val self = SourceMessageContact("netease", "100", "Self", null, null, null)
        val officialGroup = SourceMessageContact("netease", "8888", "官方号消息", null, null, null)
        val assistant = SourceMessageContact("netease", "9003", "云音乐小秘书", null, null, null)
        val officialPeer = SourceMessageContact("netease", "9004", "网易云活动", null, null, null)
        val normalUser = SourceMessageContact("netease", "200", "Alice", null, null, null)

        val groupRow = SourcePrivateConversation("netease", "c-group", officialGroup, self, 400L, "聚合通知", unreadCount = 1, isOfficialGroup = true)
        val assistantRow = SourcePrivateConversation("netease", "c-assistant", assistant, self, 300L, "欢迎", unreadCount = 0)
        val outgoingOfficialRow = SourcePrivateConversation("netease", "c-official-out", self, officialPeer, 200L, "回复", unreadCount = 0)
        val normalRow = SourcePrivateConversation("netease", "c-normal", normalUser, self, 100L, "Hi", unreadCount = 2)

        val withGroup = listOf(groupRow, assistantRow, outgoingOfficialRow, normalRow)
        val filtered = filterAggregatedOfficialConversations(
            conversations = withGroup,
            currentUserId = self.id,
            officialParticipantIds = setOf("9003", "9004", "8888"),
        )
        assertEquals(listOf("c-group", "c-normal"), filtered.map { it.id })

        val withoutGroup = listOf(assistantRow, outgoingOfficialRow, normalRow)
        assertSame(
            withoutGroup,
            filterAggregatedOfficialConversations(
                conversations = withoutGroup,
                currentUserId = self.id,
                officialParticipantIds = setOf("9003", "9004", "8888"),
            ),
        )
        assertSame(
            withGroup,
            filterAggregatedOfficialConversations(
                conversations = withGroup,
                currentUserId = self.id,
                officialParticipantIds = emptySet(),
            ),
        )
    }

}
