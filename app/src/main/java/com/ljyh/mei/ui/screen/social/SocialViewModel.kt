package com.ljyh.mei.ui.screen.social

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import com.ljyh.mei.source.shared.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

internal class SocialScreenSession(private val repository: SourceSocialRepository, private val scope: CoroutineScope,
    private val invalidated: () -> Unit) {
    private var binding: Deferred<SourceSocialSession>? = null
    private var requestedProvider: String? = null
    private var watcher: Job? = null
    fun open(providerId: String? = null) {
        if (binding != null) {
            if (requestedProvider == providerId) return
            binding?.cancel()
            watcher?.cancel()
            invalidated()
        }
        requestedProvider = providerId
        binding = scope.async {
            repository.open(providerId).also {
                ensureActive()
                watcher = it.owner.guard(scope, invalidated)
            }
        }
    }
    suspend fun get(): SourceSocialSession {
        if (binding == null) open()
        return binding!!.await().also { it.owner.ensureCurrent() }
    }
}

data class ConversationsUiState(
    val isLoading: Boolean = true,
    val conversations: List<SourcePrivateConversation> = emptyList(),
    val error: String? = null,
    val nextTime: Long? = null,
    val isLoadingMore: Boolean = false,
    val loadMoreError: String? = null,
    val providerId: String? = null,
    val currentUserId: String = "",
)
data class ConversationUiState(val isLoading: Boolean = true, val userId: String? = null, val messages: List<SourcePrivateMessage> = emptyList(),
    val isSending: Boolean = false, val error: String? = null, val providerId: String? = null, val currentUserId: String = "",
    val draft: String = "") {
    internal fun withOwner(source: String, account: String): ConversationUiState {
        val sameOwner = providerId == null || providerId == source && currentUserId == account
        val state = if (sameOwner) this else ConversationUiState(userId = userId)
        return state.copy(providerId = source, currentUserId = account)
    }
}
data class MessageContactsUiState(val isLoading: Boolean = true, val contacts: List<SourceMessageContact> = emptyList(),
    val error: String? = null, val providerId: String? = null)

internal fun ConversationsUiState.markConversationRead(userId: String): ConversationsUiState {
    if (userId.isBlank() || conversations.isEmpty()) return this
    var changed = false
    val updated = conversations.map { conversation ->
        if (!conversation.isOfficialGroup && conversation.unreadCount > 0 &&
            conversation.participant(currentUserId).id == userId
        ) {
            changed = true
            conversation.copy(unreadCount = 0)
        } else {
            conversation
        }
    }
    return if (changed) copy(conversations = updated) else this
}

internal fun ConversationsUiState.mergeRefreshedConversations(
    page: SourceConversationPage,
    officialMessages: Boolean,
    preserveTail: Boolean,
    providerId: String,
    currentUserId: String,
): ConversationsUiState {
    val fresh = page.conversations.distinctBy { it.id }
    if (officialMessages && preserveTail && conversations.isNotEmpty()) {
        val freshIds = fresh.mapTo(hashSetOf()) { it.id }
        val tail = conversations.filterNot { it.id in freshIds }
        val merged = fresh + tail
        val mergedNextTime = if (tail.isNotEmpty()) {
            nextTime
        } else {
            page.nextTime.takeIf { page.hasMore && merged.isNotEmpty() && it > 0 }
        }
        return copy(
            isLoading = false,
            isLoadingMore = false,
            conversations = merged,
            nextTime = mergedNextTime,
            providerId = providerId,
            currentUserId = currentUserId,
            error = null,
        )
    }
    val mergedNextTime = if (officialMessages) {
        page.nextTime.takeIf { page.hasMore && fresh.isNotEmpty() && it > 0 }
    } else {
        null
    }
    return copy(
        isLoading = false,
        isLoadingMore = false,
        conversations = fresh,
        nextTime = mergedNextTime,
        providerId = providerId,
        currentUserId = currentUserId,
        error = null,
        loadMoreError = null,
    )
}

internal fun ConversationsUiState.markOfficialGroupRead(): ConversationsUiState {
    if (conversations.isEmpty()) return this
    var changed = false
    val updated = conversations.map { conversation ->
        if (conversation.isOfficialGroup && conversation.unreadCount > 0) {
            changed = true
            conversation.copy(unreadCount = 0)
        } else {
            conversation
        }
    }
    return if (changed) copy(conversations = updated) else this
}

internal fun ConversationsUiState.isOfficialListFullyRead(): Boolean =
    !isLoading &&
        !isLoadingMore &&
        error == null &&
        nextTime == null &&
        conversations.none { it.unreadCount > 0 }

internal fun filterAggregatedOfficialConversations(
    conversations: List<SourcePrivateConversation>,
    currentUserId: String,
    officialParticipantIds: Set<String>,
): List<SourcePrivateConversation> {
    if (officialParticipantIds.isEmpty() || conversations.none { it.isOfficialGroup }) {
        return conversations
    }
    return conversations.filter { conversation ->
        conversation.isOfficialGroup || conversation.participant(currentUserId).id !in officialParticipantIds
    }
}

@HiltViewModel
class ConversationsViewModel @Inject constructor(private val repository: SourceSocialRepository) : ViewModel() {
    private val _state = MutableStateFlow(ConversationsUiState()); val state = _state.asStateFlow()
    private var officialMessages = false
    private var loadedScope: Pair<Boolean, String?>? = null
    private var hasPaginated = false
    private var loadJob: Job? = null
    private val session = SocialScreenSession(repository, viewModelScope) {
        loadJob?.cancel()
        loadedScope = null
        hasPaginated = false
        _state.value = ConversationsUiState(isLoading = false, error = "音源或账号已变更")
    }
    init {
        viewModelScope.launch {
            repository.officialMessagesAllRead.collect { (provider, account) ->
                if (officialMessages) return@collect
                val current = _state.value
                if (current.providerId == provider && current.currentUserId == account) {
                    val updated = current.markOfficialGroupRead()
                    if (updated != current) _state.value = updated
                }
            }
        }
        viewModelScope.launch {
            repository.officialParticipantIdsUpdated.collect { (provider, account) ->
                if (officialMessages) return@collect
                val current = _state.value
                if (current.providerId == provider && current.currentUserId == account) {
                    val ids = repository.cachedOfficialParticipantIds(provider, account).orEmpty()
                    val filtered = filterAggregatedOfficialConversations(current.conversations, account, ids)
                    if (filtered != current.conversations) {
                        _state.value = current.copy(conversations = filtered)
                    }
                }
            }
        }
    }
    private fun syncOfficialListState(state: ConversationsUiState) {
        if (!officialMessages) return
        val provider = state.providerId ?: return
        if (!state.isLoading && state.error == null) {
            val ids = state.conversations.mapTo(linkedSetOf()) { it.participant(state.currentUserId).id }
            repository.recordOfficialParticipantIds(
                providerId = provider,
                currentUserId = state.currentUserId,
                ids = ids,
                replace = state.nextTime == null && !state.isLoadingMore,
            )
        }
        syncOfficialAllReadSignal(state)
    }
    private fun syncOfficialAllReadSignal(state: ConversationsUiState) {
        if (!officialMessages) return
        val provider = state.providerId ?: return
        if (state.isOfficialListFullyRead()) {
            repository.notifyOfficialMessagesAllRead(provider, state.currentUserId)
        }
    }
    private suspend fun fetchConversationsPage(
        bound: SourceSocialSession,
        before: Long,
        silent: Boolean,
    ): SourceConversationPage {
        if (officialMessages) {
            return bound.conversations(true, before)
        }
        val cachedIds = if (silent) repository.cachedOfficialParticipantIds(bound.providerId, bound.userId) else null
        val (page, fetchedIds) = if (cachedIds != null) {
            bound.conversations(false, before) to null
        } else {
            coroutineScope {
                val pageDeferred = async { bound.conversations(false, before) }
                val officialIdsDeferred = async {
                    try {
                        bound.officialParticipantIds()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                }
                pageDeferred.await() to officialIdsDeferred.await()
            }
        }
        if (fetchedIds != null) {
            repository.recordOfficialParticipantIds(bound.providerId, bound.userId, fetchedIds, replace = true)
        }
        val effectiveIds = fetchedIds ?: cachedIds ?: repository.cachedOfficialParticipantIds(bound.providerId, bound.userId).orEmpty()
        val filtered = filterAggregatedOfficialConversations(page.conversations, bound.userId, effectiveIds)
        return if (filtered === page.conversations) page else page.copy(conversations = filtered)
    }
    fun load(officialMessages: Boolean, providerId: String? = null) {
        val scope = officialMessages to providerId
        val isSameScope = loadedScope == scope
        session.open(providerId)
        this.officialMessages = officialMessages
        loadedScope = scope
        val current = _state.value
        if (isSameScope && current.conversations.isNotEmpty() && current.error == null) {
            syncSilently()
        } else {
            hasPaginated = false
            refresh()
        }
    }
    fun refresh() {
        hasPaginated = false
        loadJob?.cancel()
        fetch(refresh = true, before = -1, silent = false)
    }
    private fun syncSilently() {
        loadJob?.cancel()
        fetch(refresh = true, before = -1, silent = true)
    }
    fun markRead(userId: String) {
        val current = _state.value
        val updated = current.markConversationRead(userId)
        if (updated != current) {
            _state.value = updated
            syncOfficialAllReadSignal(updated)
        }
    }
    fun loadMore() {
        val current = _state.value
        val before = current.nextTime ?: return
        if (!officialMessages || current.isLoading || current.isLoadingMore || current.error != null) return
        fetch(refresh = false, before = before)
    }
    private fun fetch(refresh: Boolean, before: Long, silent: Boolean = false) {
        val current = _state.value
        if (!silent) {
            _state.value = current.copy(
                isLoading = refresh,
                isLoadingMore = !refresh,
                error = null,
                loadMoreError = null,
            )
        }
        loadJob = viewModelScope.launch {
            try {
                val bound = session.get()
                ensureActive()
                if (!silent) {
                    _state.value = _state.value.copy(providerId = bound.providerId, currentUserId = bound.userId)
                }
                val page = fetchConversationsPage(bound, before, silent)
                ensureActive()
                if (silent && refresh) {
                    val latest = _state.value
                    val nextState = latest.mergeRefreshedConversations(
                        page = page,
                        officialMessages = officialMessages,
                        preserveTail = hasPaginated,
                        providerId = bound.providerId,
                        currentUserId = bound.userId,
                    )
                    if (nextState != latest) _state.value = nextState
                    syncOfficialListState(nextState)
                } else if (refresh) {
                    hasPaginated = false
                    val conversations = page.conversations.distinctBy { it.id }
                    val nextTime = if (officialMessages) {
                        page.nextTime.takeIf { page.hasMore && conversations.isNotEmpty() && it > 0 }
                    } else {
                        null
                    }
                    val nextState = ConversationsUiState(
                        isLoading = false,
                        conversations = conversations,
                        nextTime = nextTime,
                        providerId = bound.providerId,
                        currentUserId = bound.userId,
                    )
                    _state.value = nextState
                    syncOfficialListState(nextState)
                } else {
                    val previous = current.conversations
                    val conversations = (previous + page.conversations).distinctBy { it.id }
                    if (conversations.size > previous.size) hasPaginated = true
                    val nextTime = page.nextTime.takeIf {
                        page.hasMore && conversations.size > previous.size && it > 0 && it < before
                    }
                    val nextState = ConversationsUiState(
                        isLoading = false,
                        conversations = conversations,
                        nextTime = nextTime,
                        providerId = bound.providerId,
                        currentUserId = bound.userId,
                    )
                    _state.value = nextState
                    syncOfficialListState(nextState)
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (error: Exception) {
                ensureActive()
                val message = error.message?.takeIf(String::isNotBlank) ?: error.toString()
                if (error.lostAccountAccess()) {
                    hasPaginated = false
                    loadedScope = null
                    _state.value = ConversationsUiState(isLoading = false, error = message)
                } else if (silent) {
                    // Preserve the visible list when a background read-sync fails transiently.
                } else if (refresh) {
                    _state.value = _state.value.copy(isLoading = false, isLoadingMore = false, error = message, loadMoreError = null)
                } else {
                    _state.value = _state.value.copy(isLoadingMore = false, loadMoreError = message)
                }
            }
        }
    }
}

@HiltViewModel
class ConversationViewModel @Inject constructor(repository: SourceSocialRepository) : ViewModel() {
    private val _state = MutableStateFlow(ConversationUiState()); val state = _state.asStateFlow()
    private var loadJob: Job? = null
    private var sendJob: Job? = null
    private val session = SocialScreenSession(repository, viewModelScope) {
        loadJob?.cancel(); sendJob?.cancel(); _state.value = ConversationUiState(isLoading = false, error = "音源或账号已变更")
    }
    fun load(userId: String, providerId: String? = null) {
        session.open(providerId); loadJob?.cancel()
        val previous = _state.value
        if (previous.userId != userId) sendJob?.cancel()
        _state.value = if (previous.userId == userId) previous.copy(isLoading = true, error = null)
            else ConversationUiState(userId = userId)
        loadJob = viewModelScope.launch {
            try {
                val bound = session.get()
                ensureActive()
                _state.value = _state.value.withOwner(bound.providerId, bound.userId)
                val messages = bound.messages(userId)
                ensureActive()
                _state.value = _state.value.copy(isLoading = false, messages = messages)
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (error: Exception) { ensureActive(); fail(error) }
        }
    }
    fun updateDraft(text: String) {
        if (_state.value.userId != null) _state.value = _state.value.copy(draft = text)
    }
    fun send() {
        val current = _state.value
        val userId = current.userId ?: return
        if (current.draft.isBlank() || current.isSending || current.currentUserId.isBlank()) return
        loadJob?.cancel()
        _state.value = current.copy(isSending = true, isLoading = false, error = null)
        sendJob = viewModelScope.launch {
            try {
                val bound = session.get()
                bound.sendText(userId, current.draft.trim())
                ensureActive()
                if (_state.value.draft == current.draft) _state.value = _state.value.copy(draft = "")
                val messages = bound.messages(userId)
                ensureActive()
                _state.value = _state.value.copy(isSending = false, messages = messages)
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (error: Exception) { ensureActive(); fail(error) }
        }
    }
    private fun fail(error: Exception) {
        _state.value = if (error.lostAccountAccess()) ConversationUiState(isLoading = false, error = error.message)
            else _state.value.copy(isLoading = false, isSending = false, error = error.message)
    }
    fun playResource(resource: SourceShareResource, onReady: (MediaItem) -> Unit) {
        viewModelScope.launch {
            try { onReady(session.get().media(resource))
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (error: Exception) { _state.value = _state.value.copy(error = error.message) }
        }
    }
}

@HiltViewModel
class MessageContactsViewModel @Inject constructor(repository: SourceSocialRepository) : ViewModel() {
    private val _state = MutableStateFlow(MessageContactsUiState()); val state = _state.asStateFlow()
    private var loadJob: Job? = null
    private val session = SocialScreenSession(repository, viewModelScope) {
        loadJob?.cancel(); _state.value = MessageContactsUiState(isLoading = false, error = "音源或账号已变更")
    }
    fun open(providerId: String? = null) { session.open(providerId); refresh() }
    fun refresh() {
        loadJob?.cancel(); loadJob = viewModelScope.launch {
            _state.value = _state.value.copy(isLoading = true, error = null)
            try {
                val bound = session.get(); val contacts = bound.contacts()
                _state.value = MessageContactsUiState(isLoading = false, contacts = contacts, providerId = bound.providerId)
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (error: Exception) {
                _state.value = if (error.lostAccountAccess()) MessageContactsUiState(isLoading = false, error = error.message)
                    else _state.value.copy(isLoading = false, error = error.message)
            }
        }
    }
}
