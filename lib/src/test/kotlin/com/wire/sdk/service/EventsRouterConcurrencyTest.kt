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

import com.wire.crypto.ConversationId
import com.wire.crypto.CoreCryptoException
import com.wire.crypto.MlsException
import com.wire.sdk.TestUtils
import com.wire.sdk.WireEventsHandler
import com.wire.sdk.WireEventsHandlerSuspending
import com.wire.sdk.client.ConversationsApiClient
import com.wire.sdk.client.MlsApiClient
import com.wire.sdk.config.IsolatedKoinContext
import com.wire.sdk.crypto.CryptoClient
import com.wire.sdk.crypto.DecryptedMlsMessage
import com.wire.sdk.model.Conversation
import com.wire.sdk.model.ConversationEntity
import com.wire.sdk.model.ConversationMember
import com.wire.sdk.model.CryptoClientId
import com.wire.sdk.model.CryptoProtocol
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.model.TeamId
import com.wire.sdk.model.WireMessage
import com.wire.sdk.model.http.EventContentDTO
import com.wire.sdk.model.http.EventResponse
import com.wire.sdk.model.http.conversation.ConversationMembers
import com.wire.sdk.model.http.conversation.ConversationResponse
import com.wire.sdk.model.http.conversation.ConversationRole
import com.wire.sdk.model.http.conversation.Member
import com.wire.sdk.model.http.conversation.MemberJoinEventData
import com.wire.sdk.persistence.AppStorage
import com.wire.sdk.persistence.TeamStorage
import com.wire.sdk.service.conversation.ConversationService
import com.wire.sdk.utils.MlsTestFixtures
import com.wire.sdk.utils.MockCoreCryptoClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * Tests for EventsRouter's concurrent event processing with channels.
 *
 * These tests verify that:
 * - Events for the same conversation are processed in order (FIFO)
 * - Events for different conversations can be processed in parallel
 * - Exception handling doesn't block other events
 * - Channel isolation prevents cross-conversation failures
 */
class EventsRouterConcurrencyTest {
    @Test
    fun `orphan welcome fetches group info and joins by external commit`() =
        runTest {
            val conversationId = QualifiedId(UUID.randomUUID(), "wire.test")
            val mlsGroupId = ConversationId(UUID.randomUUID().toString().toByteArray())
            val groupInfo = MlsTestFixtures.groupInfoBytes()
            val conversationResponse = ConversationResponse(
                id = conversationId,
                teamId = null,
                groupId = Base64.getEncoder().encodeToString(mlsGroupId.copyBytes()),
                name = "Test Conversation",
                epoch = 1L,
                protocol = CryptoProtocol.MLS,
                members = ConversationMembers(
                    others = emptyList(),
                    self = TestUtils.dummyConversationMemberSelf(ConversationRole.MEMBER)
                ),
                type = ConversationResponse.Type.GROUP
            )
            val conversationEntity = ConversationEntity(
                id = conversationId,
                name = "Test Conversation",
                teamId = null,
                mlsGroupId = mlsGroupId,
                type = ConversationEntity.Type.GROUP
            )
            val conversationService = mockk<ConversationService> {
                every {
                    saveConversationWithMembers(conversationId, conversationResponse)
                } returns (conversationEntity to emptyList())
            }
            val conversationsApiClient = mockk<ConversationsApiClient> {
                coEvery { getConversationGroupInfo(conversationId) } returns groupInfo
                coEvery { getConversation(conversationId) } returns conversationResponse
            }
            val cryptoClient = mockk<CryptoClient> {
                coEvery {
                    processWelcomeMessage(any())
                } throws CoreCryptoException.Mls(MlsException.OrphanWelcome())
                coEvery { joinMlsConversationRequest(any()) } returns Unit
                coEvery { hasTooFewKeyPackageCount() } returns false
            }
            val testDispatcher = StandardTestDispatcher(testScheduler)
            val eventsRouter = createEventsRouter(
                conversationService = conversationService,
                conversationsApiClient = conversationsApiClient,
                cryptoClient = cryptoClient,
                dispatcher = testDispatcher
            )

            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = listOf(
                        EventContentDTO.Conversation.MlsWelcome(
                            qualifiedConversation = conversationId,
                            qualifiedFrom = QualifiedId(UUID.randomUUID(), "wire.test"),
                            time = Clock.System.now(),
                            data = generateWelcomeMessage()
                        )
                    )
                )
            )
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 1) { cryptoClient.processWelcomeMessage(any()) }
            coVerify(exactly = 1) {
                conversationsApiClient.getConversationGroupInfo(conversationId)
            }
            coVerify(exactly = 1) { cryptoClient.joinMlsConversationRequest(any()) }
            eventsRouter.close()
        }

    @Test
    fun `welcome callback is delivered when key package count check fails`() =
        runTest {
            assertWelcomeCallbackDeliveredWhenReplenishmentFails { cryptoClient, _ ->
                coEvery { cryptoClient.hasTooFewKeyPackageCount() } throws
                    IllegalStateException("CoreCrypto unavailable")
            }
        }

    @Test
    fun `welcome callback is delivered when key package upload fails`() =
        runTest {
            assertWelcomeCallbackDeliveredWhenReplenishmentFails { cryptoClient, mlsApiClient ->
                coEvery { cryptoClient.hasTooFewKeyPackageCount() } returns true
                coEvery { cryptoClient.mlsGenerateKeyPackages(any()) } returns emptyList()
                coEvery { mlsApiClient.uploadMlsKeyPackages(any()) } throws
                    IllegalStateException("Backend unavailable")
            }
        }

    @Test
    fun `given team member join event, when routed, then qualify user with app domain`() =
        runTest {
            val joinedUserId = UUID.randomUUID()
            val teamId = UUID.randomUUID()
            var capturedUserId: QualifiedId? = null
            var capturedTeamId: TeamId? = null
            val latch = CountDownLatch(1)
            val handler = object : WireEventsHandlerSuspending() {
                override suspend fun onTeamMemberJoined(
                    userId: QualifiedId,
                    teamId: TeamId
                ) {
                    capturedUserId = userId
                    capturedTeamId = teamId
                    latch.countDown()
                }
            }
            val router = createEventsRouter(wireEventsHandler = handler)

            router.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = listOf(
                        EventContentDTO.Team.MemberJoin(
                            teamId = teamId,
                            time = Clock.System.now(),
                            data = EventContentDTO.TeamMemberIdData(
                                nonQualifiedUserId = joinedUserId.toString()
                            )
                        )
                    ),
                    transient = true
                )
            )

            assertTrue(latch.await(1, TimeUnit.SECONDS))
            assertEquals(
                QualifiedId(joinedUserId, TestUtils.APPLICATION_QUALIFIED_ID.domain),
                capturedUserId
            )
            assertEquals(TeamId(teamId), capturedTeamId)
        }

    @Test
    fun `MLS proposal schedules a commit at event time plus the earliest commit delay`() =
        runTest {
            val conversationId = QualifiedId(UUID.randomUUID(), "wire.test")
            val mlsGroupId = ConversationId(UUID.randomUUID().toString().toByteArray())
            val eventTime = Instant.fromEpochSeconds(1_000)
            val conversationService = mockk<ConversationService> {
                coEvery { getConversationById(conversationId) } returns ConversationEntity(
                    id = conversationId,
                    name = null,
                    teamId = null,
                    mlsGroupId = mlsGroupId,
                    type = ConversationEntity.Type.GROUP
                )
            }
            val cryptoClient = mockk<CryptoClient> {
                coEvery { decryptMls(mlsGroupId, any()) } returns DecryptedMlsMessage(
                    message = null,
                    sender = null,
                    commitDelaySeconds = 60,
                    bufferedMessages = listOf(
                        DecryptedMlsMessage(null, null, commitDelaySeconds = 15)
                    )
                )
            }
            val scheduler = mockk<PendingProposalScheduler>(relaxed = true)
            val eventsRouter = createEventsRouter(
                conversationService = conversationService,
                cryptoClient = cryptoClient,
                pendingProposalScheduler = scheduler,
                dispatcher = StandardTestDispatcher(testScheduler)
            )

            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = listOf(
                        EventContentDTO.Conversation.NewMLSMessageDTO(
                            qualifiedConversation = conversationId,
                            qualifiedFrom = QualifiedId(UUID.randomUUID(), "wire.test"),
                            time = eventTime,
                            data = "encrypted-proposal",
                            subconversation = null
                        )
                    )
                )
            )
            testScheduler.advanceUntilIdle()

            verify(exactly = 1) {
                scheduler.scheduleCommit(conversationId, eventTime + 15.seconds)
            }
            eventsRouter.close()
        }

    @Test
    fun `MLS message sender comes from decrypted sender client ID`() =
        runTest {
            val conversationId = QualifiedId(UUID.randomUUID(), "wire.test")
            val decryptedSender = QualifiedId(UUID.randomUUID(), "sender.wire.test")
            val envelopeSender = QualifiedId(UUID.randomUUID(), "envelope.wire.test")
            val mlsGroupId = ConversationId(UUID.randomUUID().toString().toByteArray())
            val conversation = ConversationEntity(
                id = conversationId,
                name = null,
                teamId = null,
                mlsGroupId = mlsGroupId,
                type = ConversationEntity.Type.GROUP
            )
            val conversationService = mockk<ConversationService>()
            val cryptoClient = mockk<CryptoClient>()
            var receivedSender: QualifiedId? = null
            val wireEventsHandler = object : WireEventsHandlerSuspending() {
                override suspend fun onTextMessageReceived(wireMessage: WireMessage.Text) {
                    receivedSender = wireMessage.sender
                }
            }

            coEvery { conversationService.getConversationById(conversationId) } returns conversation
            coEvery { cryptoClient.decryptMls(mlsGroupId, any()) } returns DecryptedMlsMessage(
                message = MockCoreCryptoClient.GENERIC_TEXT_MESSAGE.toByteArray(),
                sender = CryptoClientId(decryptedSender, "1")
            )

            val testDispatcher = StandardTestDispatcher(testScheduler)
            val eventsRouter = createEventsRouter(
                conversationService = conversationService,
                cryptoClient = cryptoClient,
                wireEventsHandler = wireEventsHandler,
                dispatcher = testDispatcher
            )

            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = listOf(
                        EventContentDTO.Conversation.NewMLSMessageDTO(
                            qualifiedConversation = conversationId,
                            qualifiedFrom = envelopeSender,
                            time = Clock.System.now(),
                            data = "encrypted-message",
                            subconversation = null
                        )
                    )
                )
            )
            testScheduler.advanceUntilIdle()

            assertEquals(decryptedSender, receivedSender)
            eventsRouter.close()
        }

    @Test
    fun `events for same conversation are processed in order`() =
        runTest {
            // Arrange
            val conversationId = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val addedUsers = mutableListOf<QualifiedId>()
            val processedUsers = Collections.synchronizedList(mutableListOf<QualifiedId>())
            val conversationService = mockk<ConversationService>()

            coEvery {
                conversationService.saveMembers(any(), any())
            } coAnswers {
                val members = secondArg<List<ConversationMember>>()
                val eventNumber = members.first().userId
                processedUsers.add(eventNumber)
                delay(10) // Simulate processing time
            }

            val testDispatcher = StandardTestDispatcher(testScheduler)
            val eventsRouter = createEventsRouter(
                conversationService = conversationService,
                dispatcher = testDispatcher
            )

            // Act - Send 10 events for the same conversation
            val events = (1..10).map { _ ->
                val userId = QualifiedId(UUID.randomUUID(), "wire.test")
                addedUsers.add(userId)
                createMemberJoinEvent(conversationId, userId)
            }

            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = events
                )
            )

            // Advance time to allow all events to be processed
            testScheduler.advanceUntilIdle()

            // Assert - Events should be processed in order
            assertEquals(addedUsers, processedUsers)

            eventsRouter.close()
        }

    @Test
    fun `events for different conversations are processed in parallel`() =
        runTest {
            // Arrange
            val conversationA = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val conversationB = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val processingStartTimes = Collections.synchronizedMap(mutableMapOf<String, Long>())
            val conversationService = mockk<ConversationService>()

            coEvery {
                conversationService.saveMembers(any(), any())
            } coAnswers {
                val convId = firstArg<QualifiedId>()
                processingStartTimes[convId.id.toString()] = System.currentTimeMillis()
                delay(50) // Simulate processing time (real delay)
            }

            // Use real dispatcher for parallel processing
            val eventsRouter = createEventsRouter(
                conversationService = conversationService,
                dispatcher = Dispatchers.Default
            )

            val userId1 = QualifiedId(UUID.randomUUID(), "wire.test")
            val userId2 = QualifiedId(UUID.randomUUID(), "wire.test")

            // Act - Send events for two different conversations
            val events = listOf(
                createMemberJoinEvent(conversationA, userId1),
                createMemberJoinEvent(conversationB, userId2)
            )

            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = events
                )
            )

            // Wait for processing to complete (use real thread sleep for real dispatcher)
            Thread.sleep(200)

            // Assert - Both should have started processing around the same time (parallel)
            assertEquals(2, processingStartTimes.size)
            val times = processingStartTimes.values.sorted()
            val timeDifference = times[1] - times[0]
            assertTrue(
                timeDifference < 40,
                "Events should start processing in parallel (diff: ${timeDifference}ms)"
            )

            eventsRouter.close()
        }

    @Test
    fun `events in different EventResponses are processed in parallel`() =
        runTest {
            // Arrange
            val conversationA = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val conversationB = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val processingStartTimes = Collections.synchronizedMap(mutableMapOf<String, Long>())
            val conversationService = mockk<ConversationService>()

            coEvery {
                conversationService.saveMembers(any(), any())
            } coAnswers {
                val convId = firstArg<QualifiedId>()
                processingStartTimes[convId.id.toString()] = System.currentTimeMillis()
                delay(50) // Simulate processing time (real delay)
            }

            // Use real dispatcher for parallel processing
            val eventsRouter = createEventsRouter(
                conversationService = conversationService,
                dispatcher = Dispatchers.Default
            )

            val userId1 = QualifiedId(UUID.randomUUID(), "wire.test")
            val userId2 = QualifiedId(UUID.randomUUID(), "wire.test")

            // Act - Send events for two different conversations, in different EventResponses
            val events1 = listOf(
                createMemberJoinEvent(conversationA, userId1),
                createMemberJoinEvent(conversationA, userId2)
            )
            val events2 = listOf(
                createMemberJoinEvent(conversationB, userId1),
                createMemberJoinEvent(conversationB, userId2)
            )

            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = events1
                )
            )
            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = events2
                )
            )

            // Wait for processing to complete (use real thread sleep for real dispatcher)
            Thread.sleep(200)

            // Assert - Both should have started processing around the same time (parallel)
            assertEquals(2, processingStartTimes.size)
            val times = processingStartTimes.values.sorted()
            val timeDifference = times[1] - times[0]
            assertTrue(
                timeDifference < 40,
                "Events should start processing in parallel (diff: ${timeDifference}ms)"
            )

            eventsRouter.close()
        }

    @Test
    fun `exception in one event does not block other events in same conversation`() =
        runTest {
            // Arrange
            val conversationId = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val processedUsers = Collections.synchronizedList(mutableListOf<QualifiedId>())
            val conversationService = mockk<ConversationService>()

            val userId1 = QualifiedId(UUID.randomUUID(), "wire.test")
            val userId2 = QualifiedId(UUID.randomUUID(), "wire.test")
            val userId3 = QualifiedId(UUID.randomUUID(), "wire.test")

            coEvery {
                conversationService.saveMembers(any(), any<List<ConversationMember>>())
            } coAnswers {
                val members = secondArg<List<ConversationMember>>()
                val eventUser = members.first().userId
                if (eventUser == userId2) {
                    throw RuntimeException("Simulated error for userId2")
                }
                processedUsers.add(eventUser)
            }

            val testDispatcher = StandardTestDispatcher(testScheduler)
            val eventsRouter = createEventsRouter(
                conversationService = conversationService,
                dispatcher = testDispatcher
            )

            // Act - Send 3 events, second one will fail
            val events = listOf(
                createMemberJoinEvent(conversationId, userId1),
                createMemberJoinEvent(conversationId, userId2),
                createMemberJoinEvent(conversationId, userId3)
            )

            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = events
                )
            )

            // Advance time to allow all events to be processed
            testScheduler.advanceUntilIdle()

            // Assert - Events 1 and 3 should be processed, 2 should have failed
            assertEquals(listOf(userId1, userId3), processedUsers)

            eventsRouter.close()
        }

    @Test
    fun `exception in one conversation channel does not affect other channels`() =
        runTest {
            // Arrange
            val conversationA = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val conversationB = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val userId1 = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val userId2 = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val userId3 = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val processedEvents = Collections.synchronizedMap(
                mutableMapOf<QualifiedId, MutableList<QualifiedId>>()
            )
            val conversationService = mockk<ConversationService>()

            coEvery {
                conversationService.saveMembers(any(), any())
            } coAnswers {
                val convId = firstArg<QualifiedId>()
                val members = secondArg<List<ConversationMember>>()
                val eventNumber = members.first().userId

                // Conversation A: event 2 throws exception
                if (convId == conversationA && eventNumber == userId2) {
                    throw RuntimeException("Simulated error in conversation A")
                }

                processedEvents.computeIfAbsent(convId) { mutableListOf() }
                    .add(eventNumber)
            }

            val testDispatcher = StandardTestDispatcher(testScheduler)
            val eventsRouter = createEventsRouter(
                conversationService = conversationService,
                dispatcher = testDispatcher
            )

            // Act - Send events for both conversations
            val events = listOf(
                createMemberJoinEvent(conversationA, userId1),
                createMemberJoinEvent(conversationB, userId1),
                createMemberJoinEvent(conversationA, userId2), // This will fail
                createMemberJoinEvent(conversationB, userId2),
                createMemberJoinEvent(conversationA, userId3),
                createMemberJoinEvent(conversationB, userId3)
            )

            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = events
                )
            )

            // Advance time to allow all events to be processed
            testScheduler.advanceUntilIdle()

            // Assert
            // Conversation A: events 1 and 3 processed (2 failed)
            assertEquals(listOf(userId1, userId3), processedEvents[conversationA] ?: emptyList())
            // Conversation B: all events processed
            assertEquals(
                listOf(userId1, userId2, userId3),
                processedEvents[conversationB] ?: emptyList()
            )

            eventsRouter.close()
        }

    @Test
    fun `non-conversation events are processed in dedicated channel`() =
        runTest {
            // Arrange
            val teamStorage = mockk<TeamStorage>()
            val processedTeamInvites = Collections.synchronizedList(mutableListOf<UUID>())

            coEvery { teamStorage.save(any()) } coAnswers {
                // This should be TeamId, but there is an issue with mockk
                //     and value classes, so we use UUID directly
                val teamId = firstArg<UUID>()
                processedTeamInvites.add(teamId)
            }

            val testDispatcher = StandardTestDispatcher(testScheduler)
            val eventsRouter = createEventsRouter(
                teamStorage = teamStorage,
                dispatcher = testDispatcher
            )

            // Act - Send team invite events
            val teamId1 = UUID.randomUUID()
            val teamId2 = UUID.randomUUID()
            val events = listOf(
                EventContentDTO.Team.TeamInvite(
                    teamId = teamId1,
                    time = Clock.System.now(),
                    data = "Invite for teamId1"
                ),
                EventContentDTO.Team.TeamInvite(
                    teamId = teamId2,
                    time = Clock.System.now(),
                    data = "Invite for teamId2"
                )
            )

            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = events
                )
            )

            // Advance time to allow all events to be processed
            testScheduler.advanceUntilIdle()

            // Assert
            assertEquals(2, processedTeamInvites.size)
            assertTrue(processedTeamInvites.contains(teamId1))
            assertTrue(processedTeamInvites.contains(teamId2))

            eventsRouter.close()
        }

    @Test
    fun `mls reset event delegates to conversationService with new groupId`() =
        runTest {
            val conversationId = QualifiedId(id = UUID.randomUUID(), domain = "wire.test")
            val newGroupId = "newGroupIdBase64=="
            val conversationService = mockk<ConversationService>()

            coEvery {
                conversationService.resetMlsConversation(any(), any())
            } returns Unit

            val testDispatcher = StandardTestDispatcher(testScheduler)
            val eventsRouter = createEventsRouter(
                conversationService = conversationService,
                dispatcher = testDispatcher
            )

            val event = EventContentDTO.Conversation.MlsReset(
                qualifiedConversation = conversationId,
                qualifiedFrom = QualifiedId(UUID.randomUUID(), "wire.test"),
                time = Clock.System.now(),
                data = EventContentDTO.MlsConversationResetData(
                    groupId = "oldGroupIdBase64==",
                    newGroupId = newGroupId
                )
            )

            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = listOf(event)
                )
            )

            testScheduler.advanceUntilIdle()

            coVerify(exactly = 1) {
                conversationService.resetMlsConversation(
                    conversationId = conversationId,
                    newGroupId = newGroupId
                )
            }

            eventsRouter.close()
        }

    private fun createMemberJoinEvent(
        conversationId: QualifiedId,
        userId: QualifiedId
    ) = EventContentDTO.Conversation.MemberJoin(
        qualifiedConversation = conversationId,
        qualifiedFrom = QualifiedId(UUID.randomUUID(), "wire.test"),
        time = Clock.System.now(),
        data = MemberJoinEventData(
            users = listOf(
                Member(
                    userId = userId,
                    conversationRole = ConversationRole.MEMBER
                )
            )
        )
    )

    private suspend fun TestScope.assertWelcomeCallbackDeliveredWhenReplenishmentFails(
        configureFailure: (CryptoClient, MlsApiClient) -> Unit
    ) {
        val conversationId = QualifiedId(UUID.randomUUID(), "wire.test")
        val groupId = Base64.getEncoder()
            .encodeToString(UUID.randomUUID().toString().toByteArray())
        val conversationResponse = ConversationResponse(
            id = conversationId,
            teamId = null,
            groupId = groupId,
            name = "Test Conversation",
            epoch = 1L,
            protocol = CryptoProtocol.MLS,
            members = ConversationMembers(
                others = emptyList(),
                self = TestUtils.dummyConversationMemberSelf(ConversationRole.MEMBER)
            ),
            type = ConversationResponse.Type.GROUP
        )
        val conversationEntity = ConversationEntity(
            id = conversationId,
            name = conversationResponse.name,
            teamId = null,
            mlsGroupId = ConversationId(UUID.randomUUID().toString().toByteArray()),
            type = ConversationEntity.Type.GROUP
        )
        val conversationService = mockk<ConversationService> {
            every {
                saveConversationWithMembers(conversationId, conversationResponse)
            } returns (conversationEntity to emptyList())
        }
        val conversationsApiClient = mockk<ConversationsApiClient> {
            coEvery { getConversation(conversationId) } returns conversationResponse
        }
        val cryptoClient = mockk<CryptoClient>(relaxed = true)
        val mlsApiClient = mockk<MlsApiClient>(relaxed = true)
        var callbackDelivered = false
        val handler = object : WireEventsHandlerSuspending() {
            override suspend fun onAppAddedToConversation(
                conversation: Conversation,
                members: List<ConversationMember>
            ) {
                callbackDelivered = true
            }
        }
        configureFailure(cryptoClient, mlsApiClient)
        val eventsRouter = createEventsRouter(
            conversationService = conversationService,
            conversationsApiClient = conversationsApiClient,
            mlsApiClient = mlsApiClient,
            cryptoClient = cryptoClient,
            wireEventsHandler = handler,
            dispatcher = StandardTestDispatcher(testScheduler)
        )

        try {
            eventsRouter.route(
                EventResponse(
                    id = UUID.randomUUID().toString(),
                    payload = listOf(
                        EventContentDTO.Conversation.MlsWelcome(
                            qualifiedConversation = conversationId,
                            qualifiedFrom = QualifiedId(UUID.randomUUID(), "wire.test"),
                            time = Clock.System.now(),
                            data = generateWelcomeMessage()
                        )
                    )
                )
            )
            testScheduler.advanceUntilIdle()

            assertTrue(callbackDelivered)
        } finally {
            eventsRouter.close()
        }
    }

    private fun createEventsRouter(
        teamStorage: TeamStorage = mockk(relaxed = true),
        appStorage: AppStorage = mockk {
            every { getApplicationQualifiedId() } returns TestUtils.APPLICATION_QUALIFIED_ID
        },
        conversationService: ConversationService = mockk(relaxed = true),
        conversationsApiClient: ConversationsApiClient = mockk(relaxed = true),
        mlsApiClient: MlsApiClient = mockk(relaxed = true),
        cryptoClient: CryptoClient = mockk(relaxed = true),
        wireEventsHandler: WireEventsHandler = object : WireEventsHandlerSuspending() {},
        pendingProposalScheduler: PendingProposalScheduler = mockk(relaxed = true),
        dispatcher: CoroutineDispatcher = Dispatchers.Default
    ): EventsRouter {
        val mlsFallbackStrategy = mockk<MlsFallbackStrategy>(relaxed = true)

        return EventsRouter(
            teamStorage = teamStorage,
            appStorage = appStorage,
            conversationService = conversationService,
            conversationsApiClient = conversationsApiClient,
            mlsApiClient = mlsApiClient,
            wireEventsHandler = wireEventsHandler,
            cryptoClient = cryptoClient,
            mlsFallbackStrategy = mlsFallbackStrategy,
            subconversationService = mockk(relaxed = true),
            pendingProposalScheduler = pendingProposalScheduler,
            dispatcher = dispatcher
        )
    }

    private suspend fun generateWelcomeMessage(): String = MlsTestFixtures.generateWelcomeMessage()

    companion object {
        @JvmStatic
        @BeforeAll
        fun beforeAll() {
            IsolatedKoinContext.start()
            IsolatedKoinContext.setCryptographyStorageKey(TestUtils.CRYPTOGRAPHY_STORAGE_KEY)
        }

        @JvmStatic
        @AfterAll
        fun afterAll() {
            IsolatedKoinContext.stop()
        }
    }
}
