/*
 * Wire
 * Copyright (C) 2025 Wire Swiss GmbH
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see http://www.gnu.org/licenses/.
 */

package com.wire.sdk.service

import com.wire.crypto.CoreCryptoException
import com.wire.crypto.MlsException
import com.wire.crypto.Welcome
import com.wire.crypto.toGroupInfo
import com.wire.crypto.toWelcome
import com.wire.sdk.WireEventsHandler
import com.wire.sdk.WireEventsHandlerDefault
import com.wire.sdk.WireEventsHandlerSuspending
import com.wire.sdk.crypto.CryptoClient
import com.wire.sdk.crypto.DecryptedMlsMessage
import com.wire.sdk.exception.WireException
import com.wire.sdk.model.ConversationMember
import com.wire.sdk.model.CryptoClientId
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.model.TeamId
import com.wire.sdk.model.WireMessage
import com.wire.sdk.model.http.EventContentDTO
import com.wire.sdk.model.http.EventResponse
import com.wire.sdk.model.protobuf.ProtobufDeserializer
import com.wire.sdk.persistence.TeamStorage
import com.wire.integrations.protobuf.messages.Messages.GenericMessage
import com.wire.sdk.model.Conversation
import com.wire.sdk.model.http.conversation.ConversationRole
import com.wire.sdk.service.conversation.ConversationService
import io.ktor.client.plugins.ResponseException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.wire.sdk.client.ConversationsApiClient
import com.wire.sdk.client.MlsApiClient
import com.wire.sdk.persistence.AppStorage
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

// TODO This class is connected to too many services. Should keep only the concurrency and
//  routing logic, and delegate the core crypto + backend operations to 1-2 other services.
@Suppress("LongParameterList", "TooManyFunctions")
internal class EventsRouter internal constructor(
    private val teamStorage: TeamStorage,
    private val appStorage: AppStorage,
    private val conversationService: ConversationService,
    private val conversationsApiClient: ConversationsApiClient,
    private val mlsApiClient: MlsApiClient,
    private val wireEventsHandler: WireEventsHandler,
    private val cryptoClient: CryptoClient,
    private val mlsFallbackStrategy: MlsFallbackStrategy,
    private val subconversationService: SubconversationService,
    private val pendingProposalScheduler: PendingProposalScheduler,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(this::class.java)

    private val appQualifiedId: QualifiedId by lazy {
        appStorage.getApplicationQualifiedId()
    }

    fun getApplicationQualifiedId(): QualifiedId = appQualifiedId

    /**
     * Coroutine scope for running events of different conversation concurrently and
     * callbacks without blocking the main event processing.
     * Uses SupervisorJob to ensure that failure in one event processing does not affect others.
     */
    private val handlerScope = CoroutineScope(
        SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, throwable ->
            logger.error("Uncaught exception in event handler callback", throwable)
        }
    )

    /**
     * Cache of conversationId to its dedicated event processing channel.
     * Each channel ensures FIFO ordering for events within the same conversation.
     * Uses BUFFERED capacity to provide backpressure when a conversation
     * is processing events slower than they arrive. This should reach the websocket buffer and
     * simply wait before reading more events.
     *
     * Cache automatically evicts inactive conversations after a while or when full.
     */
    private val conversationChannels: Cache<String, Channel<suspend () -> Unit>> =
        Caffeine.newBuilder()
            .maximumSize(CHANNEL_CACHE_MAX_SIZE) // Safety net, avoid using too much memory
            .expireAfterAccess(CHANNEL_CACHE_EXPIRY, TimeUnit.MINUTES) // Remove inactive convs
            .removalListener<String, Channel<suspend () -> Unit>> { key, channel, cause ->
                logger.debug("Removing channel for conversation {}, reason: {}", key, cause)
                channel?.close()
            }
            .build()

    /**
     * Routes events to their appropriate handlers.
     * Events are dispatched to conversation-specific channels for parallel processing.
     * Events within the same conversation are processed sequentially (FIFO) to maintain ordering.
     * Returns immediately after dispatching, without waiting for processing to complete.
     */
    internal suspend fun route(eventResponse: EventResponse) {
        logger.debug("Event received: {}", eventResponse)

        eventResponse.payload?.forEach { event ->
            val channelKey = extractChannelKey(event)
            val channel = getOrCreateChannel(channelKey)
            channel.send { processEvent(event) }
        }
    }

    /**
     * Processes a single event based on its type.
     */
    @Suppress("LongMethod", "NestedBlockDepth", "CyclomaticComplexMethod")
    private suspend fun processEvent(event: EventContentDTO) {
        when (event) {
            is EventContentDTO.Team.TeamInvite -> {
                val teamId = TeamId(event.teamId)
                logger.info("Team invite from: $teamId")
                newTeamInvite(teamId)
            }
            is EventContentDTO.Conversation.MemberUpdateDTO -> {
                event.data.role?.let { newRole ->
                    conversationService.saveMembers(
                        conversationId = event.qualifiedConversation,
                        members = listOf(
                            ConversationMember(
                                userId = event.data.qualifiedUserId,
                                role = ConversationRole.fromApi(newRole)
                            )
                        )
                    )
                }
            }
            is EventContentDTO.Conversation.NewConversationDTO -> {
                logger.info("Joining conversation: $event")

                conversationService.saveConversationWithMembers(
                    qualifiedConversation = event.qualifiedConversation,
                    conversationResponse = event.data
                )
            }

            is EventContentDTO.Conversation.DeleteConversation -> {
                logger.info("Received event: ConversationDeleted, $event")
                conversationService.processDeletedConversation(event.qualifiedConversation)
                handlerScope.launch {
                    when (wireEventsHandler) {
                        is WireEventsHandlerDefault ->
                            wireEventsHandler.onConversationDeleted(event.qualifiedConversation)
                        is WireEventsHandlerSuspending ->
                            wireEventsHandler.onConversationDeleted(event.qualifiedConversation)
                    }
                }
            }

            is EventContentDTO.Conversation.MemberJoin -> {
                logger.info("Joining event from: ${event.qualifiedConversation}")
                val members = event.data.users.map {
                    ConversationMember(
                        userId = it.userId,
                        role = it.conversationRole
                    )
                }
                conversationService.saveMembers(event.qualifiedConversation, members)
                handlerScope.launch {
                    when (wireEventsHandler) {
                        is WireEventsHandlerDefault ->
                            wireEventsHandler.onUserJoinedConversation(
                                conversationId = event.qualifiedConversation,
                                members = members
                            )
                        is WireEventsHandlerSuspending ->
                            wireEventsHandler.onUserJoinedConversation(
                                conversationId = event.qualifiedConversation,
                                members = members
                            )
                    }
                }
            }

            is EventContentDTO.Conversation.MemberLeave -> {
                logger.info("Leaving event from: ${event.qualifiedConversation}")
                conversationService.deleteMembers(
                    conversationId = event.qualifiedConversation,
                    users = event.data.users
                )
                handlerScope.launch {
                    when (wireEventsHandler) {
                        is WireEventsHandlerDefault ->
                            wireEventsHandler.onUserLeftConversation(
                                conversationId = event.qualifiedConversation,
                                members = event.data.users
                            )
                        is WireEventsHandlerSuspending ->
                            wireEventsHandler.onUserLeftConversation(
                                conversationId = event.qualifiedConversation,
                                members = event.data.users
                            )
                    }
                }
            }

            is EventContentDTO.Conversation.MlsWelcome -> {
                logger.info("Joining MLS conversation: ${event.qualifiedConversation}")
                val welcome = Base64.getDecoder().decode(event.data).toWelcome()
                handleWelcomeEvent(
                    welcome = welcome,
                    qualifiedConversation = event.qualifiedConversation
                )
            }

            is EventContentDTO.Conversation.NewMLSMessageDTO -> {
                if (event.subconversation != null) {
                    processConferenceMessage(event)
                    return
                }
                val mlsGroupId = conversationService
                    .getConversationById(event.qualifiedConversation)
                    .mlsGroupId
                try {
                    val message = cryptoClient.decryptMls(
                        mlsGroupId = mlsGroupId,
                        encryptedMessage = event.data
                    )

                    logger.debug("Decryption successful")
                    message?.let {
                        schedulePendingProposalsCommit(it, event)
                        forwardDecryptedMessages(it, event)
                    }
                } catch (exception: MlsException) {
                    logger.warn("Message decryption failed, exception: ", exception)
                    mlsFallbackStrategy.verifyConversationOutOfSync(
                        mlsGroupId = mlsGroupId,
                        conversationId = event.qualifiedConversation
                    )
                } catch (exception: CoreCryptoException.Mls) {
                    logger.warn(
                        "Message decryption failed, exception:",
                        exception
                    )
                    mlsFallbackStrategy.verifyConversationOutOfSync(
                        mlsGroupId = mlsGroupId,
                        conversationId = event.qualifiedConversation
                    )
                }
            }

            is EventContentDTO.Conversation.MessageTimerUpdateDTO -> {
                processMessageTimerUpdateDTO(event)
            }

            is EventContentDTO.Conversation.MlsReset -> {
                logger.info("MLS reset event received for: ${event.qualifiedConversation}")
                conversationService.resetMlsConversation(
                    conversationId = event.qualifiedConversation,
                    newGroupId = event.data.newGroupId
                )
            }

            is EventContentDTO.Conversation.Typing -> {
                // Ignore silently
            }

            is EventContentDTO.Team.MemberJoin -> {
                val userId = QualifiedId(
                    id = UUID.fromString(event.data.nonQualifiedUserId),
                    domain = getApplicationQualifiedId().domain
                )
                val teamId = TeamId(event.teamId)
                logger.info("Team member join: teamId={}, userId={}", teamId, userId)
                handlerScope.launch {
                    when (wireEventsHandler) {
                        is WireEventsHandlerDefault ->
                            wireEventsHandler.onTeamMemberJoined(userId = userId, teamId = teamId)
                        is WireEventsHandlerSuspending ->
                            wireEventsHandler.onTeamMemberJoined(userId = userId, teamId = teamId)
                    }
                }
            }

            is EventContentDTO.Unknown -> {
                logger.debug("Unknown event type: {}", event)
            }
        }
    }

    private suspend fun processMessageTimerUpdateDTO(
        event: EventContentDTO.Conversation.MessageTimerUpdateDTO
    ) {
        conversationService.updateMessageTimer(
            conversationId = event.qualifiedConversation,
            messageTimer = event.data.messageTimer
        )
    }

    /**
     * Forwards the message to the appropriate handler (blocking or suspending) based on its type.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun forwardMessage(
        message: ByteArray,
        conversationId: QualifiedId,
        sender: CryptoClientId,
        timestamp: Instant
    ) {
        val genericMessage = GenericMessage.parseFrom(message)
        val wireMessage = ProtobufDeserializer.processGenericMessage(
            genericMessage = genericMessage,
            conversationId = conversationId,
            sender = sender.userId,
            timestamp = timestamp
        )

        handlerScope.launch {
            when (wireEventsHandler) {
                is WireEventsHandlerDefault -> when (wireMessage) {
                    is WireMessage.Text -> wireEventsHandler.onTextMessageReceived(wireMessage)
                    is WireMessage.Asset -> wireEventsHandler.onAssetMessageReceived(wireMessage)
                    is WireMessage.ButtonAction -> wireEventsHandler.onButtonClicked(wireMessage)
                    is WireMessage.Ping -> wireEventsHandler.onPingReceived(wireMessage)
                    is WireMessage.Location ->
                        wireEventsHandler.onLocationMessageReceived(wireMessage)
                    is WireMessage.Deleted -> wireEventsHandler.onMessageDeleted(wireMessage)
                    is WireMessage.TextEdited -> wireEventsHandler.onTextMessageEdited(wireMessage)
                    is WireMessage.Reaction ->
                        wireEventsHandler.onMessageReactionReceived(wireMessage)
                    is WireMessage.InCallEmoji -> wireEventsHandler.onInCallReactionReceived(
                        wireMessage
                    )
                    is WireMessage.InCallHandRaise -> wireEventsHandler.onInCallHandRaiseReceived(
                        wireMessage
                    )
                    is WireMessage.Calling -> wireEventsHandler.onCallingMessageReceived(
                        wireMessage.copy(senderClientId = sender.deviceId)
                    )
                    is WireMessage.Ignored -> logger.debug("Ignored event received.")
                    is WireMessage.Unknown -> logger.debug("Unknown event received.")
                    is WireMessage.Composite -> logger.debug("Composite event received.")
                    is WireMessage.ButtonActionConfirmation ->
                        logger.debug("ButtonActionConfirmation event received.")
                    is WireMessage.CompositeEdited ->
                        logger.debug("CompositeEdited event received.")
                }
                is WireEventsHandlerSuspending -> when (wireMessage) {
                    is WireMessage.Text -> wireEventsHandler.onTextMessageReceived(wireMessage)
                    is WireMessage.Asset -> wireEventsHandler.onAssetMessageReceived(wireMessage)
                    is WireMessage.ButtonAction -> wireEventsHandler.onButtonClicked(wireMessage)
                    is WireMessage.Ping -> wireEventsHandler.onPingReceived(wireMessage)
                    is WireMessage.Location ->
                        wireEventsHandler.onLocationMessageReceived(wireMessage)
                    is WireMessage.Deleted -> wireEventsHandler.onMessageDeleted(wireMessage)
                    is WireMessage.TextEdited -> wireEventsHandler.onTextMessageEdited(wireMessage)
                    is WireMessage.Reaction ->
                        wireEventsHandler.onMessageReactionReceived(wireMessage)
                    is WireMessage.InCallEmoji -> wireEventsHandler.onInCallReactionReceived(
                        wireMessage
                    )
                    is WireMessage.InCallHandRaise -> wireEventsHandler.onInCallHandRaiseReceived(
                        wireMessage
                    )
                    is WireMessage.Calling -> wireEventsHandler.onCallingMessageReceived(
                        wireMessage.copy(senderClientId = sender.deviceId)
                    )
                    is WireMessage.Ignored -> logger.debug("Ignored event received.")
                    is WireMessage.Unknown -> logger.debug("Unknown event received.")
                    is WireMessage.Composite -> logger.debug("Composite event received.")
                    is WireMessage.ButtonActionConfirmation ->
                        logger.debug("ButtonActionConfirmation event received.")
                    is WireMessage.CompositeEdited ->
                        logger.debug("CompositeEdited event received.")
                }
            }
        }
    }

    /**
     * Gets or creates a dedicated channel for a conversation.
     * Each channel has a consumer coroutine that processes events sequentially.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun getOrCreateChannel(channelKey: String): Channel<suspend () -> Unit> =
        conversationChannels.get(channelKey) { key ->
            Channel<suspend () -> Unit>(Channel.BUFFERED).also { channel ->
                handlerScope.launch {
                    for (processor in channel) {
                        try {
                            processor()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logger.error("Error processing event for channel {}", key, e)
                        }
                    }
                }
            }
        }

    /**
     * Extracts the channel name from an event using the conversationId for most events,
     * or a default one if the event is not conversation-specific.
     */
    private fun extractChannelKey(event: EventContentDTO): String {
        return if (event is EventContentDTO.Conversation) {
            event.qualifiedConversation.toFullString()
        } else {
            NON_CONVERSATION_EVENTS
        }
    }

    /**
     * Specifically decrypt and handle audio/video conferences (as MLS subconversations).
     * Send over the specific clientId as sender, forward epoch updates and subconversation leave.
     */
    private suspend fun processConferenceMessage(
        event: EventContentDTO.Conversation.NewMLSMessageDTO
    ) {
        if (event.subconversation != "conference") return
        val result = try {
            subconversationService.decrypt(
                event.qualifiedConversation,
                event.data
            )
        } catch (exception: WireException) {
            when (wireEventsHandler) {
                is WireEventsHandlerDefault -> wireEventsHandler.onCallingError(
                    event.qualifiedConversation,
                    exception
                )
                is WireEventsHandlerSuspending -> wireEventsHandler.onCallingError(
                    event.qualifiedConversation,
                    exception
                )
            }
            null
        } ?: return

        if (result.hasLeft) {
            when (wireEventsHandler) {
                is WireEventsHandlerDefault ->
                    wireEventsHandler.onConferenceLeft(event.qualifiedConversation)
                is WireEventsHandlerSuspending ->
                    wireEventsHandler.onSubconversationLeft(event.qualifiedConversation)
            }
        }
        result.epochInfo?.use { info ->
            when (wireEventsHandler) {
                is WireEventsHandlerDefault ->
                    wireEventsHandler.onConferenceEpochChanged(info)
                is WireEventsHandlerSuspending ->
                    wireEventsHandler.onSubconversationEpochChanged(info)
            }
        }

        forwardDecryptedMessages(result.message, event)
    }

    /**
     * If the message (or any buffered message) is a proposal, schedule a commit of the pending
     * proposals at the event time plus the delay given by CoreCrypto.
     */
    private fun schedulePendingProposalsCommit(
        message: DecryptedMlsMessage,
        event: EventContentDTO.Conversation.NewMLSMessageDTO
    ) {
        val commitDelaySeconds = (listOf(message) + message.bufferedMessages)
            .mapNotNull { it.commitDelaySeconds }
            .minOrNull() ?: return
        pendingProposalScheduler.scheduleCommit(
            conversationId = event.qualifiedConversation,
            firingDate = event.time + commitDelaySeconds.seconds
        )
    }

    /**
     * Forward the message (and any buffered messages) to the appropriate handler.
     * If the decrypted message is a commit or a proposal, it will be ignored.
     */
    private fun forwardDecryptedMessages(
        message: DecryptedMlsMessage,
        event: EventContentDTO.Conversation.NewMLSMessageDTO
    ) {
        (listOf(message) + message.bufferedMessages).forEach { decrypted ->
            val payload = decrypted.message ?: return@forEach
            val sender = decrypted.sender ?: return@forEach
            if (sender.userId != event.qualifiedFrom) {
                logger.error("MLS sender differs from the event envelope sender")
            }
            forwardMessage(
                message = payload,
                conversationId = event.qualifiedConversation,
                sender = sender,
                timestamp = event.time
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun handleWelcomeEvent(
        welcome: Welcome,
        qualifiedConversation: QualifiedId
    ) {
        processWelcomeMessage(
            welcome = welcome,
            qualifiedConversation = qualifiedConversation
        )
        val conversationResponse = conversationsApiClient.getConversation(qualifiedConversation)
        val (conversationEntity, members) = conversationService.saveConversationWithMembers(
            qualifiedConversation = qualifiedConversation,
            conversationResponse = conversationResponse
        )

        try {
            if (cryptoClient.hasTooFewKeyPackageCount()) {
                mlsApiClient.uploadMlsKeyPackages(
                    cryptoClient.mlsGenerateKeyPackages().map { it.serialize() }
                )
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.error(
                "Failed to replenish MLS key packages after joining conversation",
                exception
            )
        }

        val conversationModel = Conversation.fromEntity(conversationEntity)

        handlerScope.launch {
            when (wireEventsHandler) {
                is WireEventsHandlerDefault -> wireEventsHandler.onAppAddedToConversation(
                    conversation = conversationModel,
                    members = members
                )
                is WireEventsHandlerSuspending -> wireEventsHandler.onAppAddedToConversation(
                    conversation = conversationModel,
                    members = members
                )
            }
        }
    }

    /**
     * Processes the MLS welcome package.
     * Orphan welcomes are recovered by sending a join request to the Backend.
     */
    private suspend fun processWelcomeMessage(
        welcome: Welcome,
        qualifiedConversation: QualifiedId
    ) {
        try {
            cryptoClient.processWelcomeMessage(welcome)
        } catch (exception: CoreCryptoException.Mls) {
            if (exception.mlsError is MlsException.OrphanWelcome) {
                logger.info("Cannot process welcome, ask to join the conversation")
                val groupInfo =
                    conversationsApiClient.getConversationGroupInfo(qualifiedConversation)
                cryptoClient.joinMlsConversationRequest(groupInfo.toGroupInfo())
            } else {
                logger.error("Cannot process welcome message", exception)
                throw WireException.CryptographicSystemError(
                    "Cannot process welcome message"
                )
            }
        }
    }

    private fun newTeamInvite(teamId: TeamId) {
        try {
            logger.debug("Confirming team: {}", teamId.value.toString())
            teamStorage.save(teamId) // Can be done async ?
        } catch (e: ResponseException) {
            logger.error("Error fetching events from the backend", e)
        } catch (e: WireException) {
            logger.error("Internal error", e)
        }
    }

    override fun close() {
        conversationChannels.asMap().values.forEach { it.close() }
        conversationChannels.invalidateAll()
        handlerScope.cancel()
    }

    companion object {
        private const val NON_CONVERSATION_EVENTS = "NON_CONVERSATION_EVENTS"
        private const val CHANNEL_CACHE_MAX_SIZE = 100L
        private const val CHANNEL_CACHE_EXPIRY = 30L
    }
}
