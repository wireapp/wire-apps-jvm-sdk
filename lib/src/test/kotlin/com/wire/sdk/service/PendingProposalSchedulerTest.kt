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
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PendingProposalSchedulerTest {
    private val conversationId = QualifiedId(UUID.randomUUID(), "wire.test")
    private val mlsGroupId = ConversationId(UUID.randomUUID().toString().toByteArray())
    private val conversationStorage = mockk<ConversationStorage>(relaxed = true) {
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
    fun `commit is sent when the timer fires`() =
        runTest {
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(FIRING))

            testScheduler.advanceTimeBy(FIRING * MILLIS - 1)
            runCurrent()
            coVerify(exactly = 0) { cryptoClient.commitPendingProposals(any()) }

            testScheduler.advanceTimeBy(1)
            runCurrent()
            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            testScheduler.advanceUntilIdle()
            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `scheduling a later or equal date keeps the running timer`() =
        runTest {
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            scheduler.scheduleCommit(conversationId, seconds(LATER))
            testScheduler.advanceTimeBy(FIRING * MILLIS)
            runCurrent()

            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            testScheduler.advanceUntilIdle()
            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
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
            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }

            testScheduler.advanceUntilIdle()
            coVerify(exactly = 2) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `stop does not interrupt a commit in progress`() =
        runTest {
            val finishCommit = CompletableDeferred<Unit>()
            var commitCompleted = false
            coEvery { cryptoClient.commitPendingProposals(mlsGroupId) } coAnswers {
                finishCommit.await()
                commitCompleted = true
            }
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            runCurrent()
            scheduler.stop()
            finishCommit.complete(Unit)
            runCurrent()

            assertTrue(commitCompleted)
            scheduler.start()
            testScheduler.advanceUntilIdle()
            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `timers scheduled while stopped are launched on start and past ones fire immediately`() =
        runTest {
            val scheduler = createScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            testScheduler.advanceTimeBy(FIRING * MILLIS)
            runCurrent()
            coVerify(exactly = 0) { cryptoClient.commitPendingProposals(any()) }

            scheduler.start()
            runCurrent()
            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `stop pauses pending timers until the next start`() =
        runTest {
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            scheduler.stop()
            testScheduler.advanceUntilIdle()
            coVerify(exactly = 0) { cryptoClient.commitPendingProposals(any()) }

            scheduler.start()
            testScheduler.advanceUntilIdle()
            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `calling start again does not commit twice`() =
        runTest {
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            scheduler.start()
            scheduler.stop()
            scheduler.start()
            scheduler.start()
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `failed commit is not retried`() =
        runTest {
            coEvery { cryptoClient.commitPendingProposals(mlsGroupId) } throws
                IllegalStateException("network down")
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            testScheduler.advanceUntilIdle()
            scheduler.stop()
            scheduler.start()
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 1) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `stale proposal error is handled and a later proposal is committed`() =
        runTest {
            coEvery { cryptoClient.commitPendingProposals(mlsGroupId) } throws
                CoreCryptoException.Mls(MlsException.StaleProposal())
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            testScheduler.advanceUntilIdle()
            scheduler.scheduleCommit(conversationId, seconds(FIRING))
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 2) { cryptoClient.commitPendingProposals(mlsGroupId) }
            scheduler.close()
        }

    @Test
    fun `nothing is committed when the MLS group no longer exists`() =
        runTest {
            coEvery { cryptoClient.conversationExists(mlsGroupId) } returns false
            val scheduler = createStartedScheduler()

            scheduler.scheduleCommit(conversationId, seconds(0))
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 0) { cryptoClient.commitPendingProposals(any()) }
            scheduler.close()
        }

    @Test
    fun `scheduling after stop and close does not throw or commit`() =
        runTest {
            val scheduler = createStartedScheduler()

            scheduler.stop()
            scheduler.close()
            scheduler.scheduleCommit(conversationId, seconds(0))
            scheduler.start()
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 0) { cryptoClient.commitPendingProposals(any()) }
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
