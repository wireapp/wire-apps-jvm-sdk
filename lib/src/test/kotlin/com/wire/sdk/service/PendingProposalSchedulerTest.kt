/*
 * Wire
 * Copyright (C) 2026 Wire Swiss GmbH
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
import com.wire.sdk.crypto.CryptoClient
import com.wire.sdk.model.ConversationEntity
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.persistence.ConversationStorage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PendingProposalSchedulerTest {
    private val conversationId = QualifiedId(UUID.randomUUID(), "wire.test")
    private val mlsGroupId = ConversationId(UUID.randomUUID().toString().toByteArray())
    private val conversationStorage = mockk<ConversationStorage>(relaxed = true) {
        every { getProposalTimers() } returns emptyMap()
        every { getById(conversationId) } returns ConversationEntity(
            id = conversationId,
            name = null,
            teamId = null,
            mlsGroupId = mlsGroupId,
            type = ConversationEntity.Type.GROUP
        )
    }
    private val cryptoClient = mockk<CryptoClient>(relaxed = true) {
        coEvery { conversationExists(mlsGroupId) } returns true
    }

    @Test
    fun `commit is sent when the timer fires and the timer is cleared`() =
        runTest {
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(FIRING))

            verify { conversationStorage.setProposalTimer(conversationId, seconds(FIRING)) }
            testScheduler.advanceTimeBy(FIRING * MILLIS - 1)
            runCurrent()
            coVerify(exactly = 0) { cryptoClient.commitPendingProposals(any()) }

            testScheduler.advanceTimeBy(1)
            runCurrent()
            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            verify { conversationStorage.clearProposalTimer(conversationId) }
            scheduler.close()
        }

    @Test
    fun `scheduling a later or equal date keeps the running timer`() =
        runTest {
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            scheduler.scheduleCommit(conversationId, seconds(LATER))
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            verify(exactly = 1) { conversationStorage.setProposalTimer(any(), any()) }
            scheduler.close()
        }

    @Test
    fun `scheduling an earlier date replaces the running timer`() =
        runTest {
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(LATER))
            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            testScheduler.advanceTimeBy(FIRING * MILLIS)
            runCurrent()

            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            testScheduler.advanceUntilIdle()
            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `a new timer is started after the previous commit finished`() =
        runTest {
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            testScheduler.advanceUntilIdle()
            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 2) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `proposal received during a commit is scheduled again instead of being lost`() =
        runTest {
            val commitStarted = CompletableDeferred<Unit>()
            val finishCommit = CompletableDeferred<Unit>()
            coEvery { cryptoClient.commitPendingProposals(mlsGroupId) } coAnswers {
                if (!commitStarted.isCompleted) {
                    commitStarted.complete(Unit)
                    finishCommit.await()
                }
            }
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            runCurrent()
            commitStarted.await()
            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            finishCommit.complete(Unit)
            runCurrent()

            verifyOrder {
                conversationStorage.clearProposalTimer(conversationId)
                conversationStorage.setProposalTimer(conversationId, seconds(FIRING))
            }
            testScheduler.advanceUntilIdle()
            coVerify(exactly = 2) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `stop does not interrupt a commit in progress`() =
        runTest {
            val finishCommit = CompletableDeferred<Unit>()
            coEvery { cryptoClient.commitPendingProposals(mlsGroupId) } coAnswers {
                finishCommit.await()
            }
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            runCurrent()
            scheduler.stop()
            finishCommit.complete(Unit)
            runCurrent()

            verify { conversationStorage.clearProposalTimer(conversationId) }
            scheduler.close()
        }

    @Test
    fun `persisted timers are restored on start and past timers fire immediately`() =
        runTest {
            every { conversationStorage.getProposalTimers() } returns
                mapOf(conversationId to seconds(0))
            val scheduler = createScheduler()

            testScheduler.advanceTimeBy(FIRING * MILLIS)
            scheduler.start()
            runCurrent()

            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `timers are only persisted while stopped and started on start`() =
        runTest {
            val scheduler = createScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            testScheduler.advanceUntilIdle()

            verify { conversationStorage.setProposalTimer(conversationId, seconds(0)) }
            coVerify(exactly = 0) { cryptoClient.commitPendingProposals(any()) }

            every { conversationStorage.getProposalTimers() } returns
                mapOf(conversationId to seconds(0))
            scheduler.start()
            testScheduler.advanceUntilIdle()
            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `stop cancels pending timers and new ones are not started`() =
        runTest {
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            scheduler.stop()
            scheduler.scheduleCommit(conversationId, seconds(0))
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 0) { cryptoClient.commitPendingProposals(any()) }
            verify(exactly = 0) { conversationStorage.clearProposalTimer(any()) }
            scheduler.close()
        }

    @Test
    fun `stale proposal error clears the timer`() =
        runTest {
            coEvery { cryptoClient.commitPendingProposals(mlsGroupId) } throws
                CoreCryptoException.Mls(MlsException.StaleProposal())
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            testScheduler.advanceUntilIdle()

            verify { conversationStorage.clearProposalTimer(conversationId) }
            scheduler.close()
        }

    @Test
    fun `other errors keep the timer for a later retry`() =
        runTest {
            coEvery { cryptoClient.commitPendingProposals(mlsGroupId) } throws
                IllegalStateException("network down")
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            testScheduler.advanceUntilIdle()

            verify(exactly = 0) { conversationStorage.clearProposalTimer(any()) }
            scheduler.close()
        }

    @Test
    fun `timer is cleared without committing when the MLS group no longer exists`() =
        runTest {
            coEvery { cryptoClient.conversationExists(mlsGroupId) } returns false
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 0) { cryptoClient.commitPendingProposals(any()) }
            verify { conversationStorage.clearProposalTimer(conversationId) }
            scheduler.close()
        }

    private fun TestScope.createStartedScheduler() = createScheduler().also { it.start() }

    private fun TestScope.createScheduler() =
        PendingProposalScheduler(
            conversationStorage = conversationStorage,
            cryptoClient = cryptoClient,
            dispatcher = StandardTestDispatcher(testScheduler),
            clock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
            }
        )

    private fun seconds(value: Long) = Instant.fromEpochSeconds(value)

    private companion object {
        const val FIRING = 30L
        const val LATER = 60L
        const val MILLIS = 1000L
    }
}
