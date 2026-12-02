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

import com.wire.crypto.CoreCryptoException
import com.wire.crypto.MlsException
import com.wire.sdk.crypto.CryptoClient
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.persistence.ConversationStorage
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/**
 * Commits pending MLS proposals of a conversation at a scheduled time.
 *
 * Every member of an MLS group may commit pending proposals. To avoid all of them committing at
 * once, CoreCrypto returns a per-client delay when decrypting a proposal. The commit is scheduled
 * at the event time plus that delay. Timers are persisted, so they survive restarts.
 *
 * Timers only run between [start] and [stop]. [start] is called once missed events are synced,
 * so commits are built on the latest epoch. It restores persisted timers, and timers whose time
 * has already passed fire immediately. While stopped, [scheduleCommit] only persists the timer.
 */
internal class PendingProposalScheduler(
    private val conversationStorage: ConversationStorage,
    private val cryptoClient: CryptoClient,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: Clock = Clock.System
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(this::class.java)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val timers = mutableMapOf<QualifiedId, Timer>()

    // Proposals received while a commit for the same conversation is in progress
    private val rescheduled = mutableMapOf<QualifiedId, Instant>()
    private var running = false

    private class Timer(val firingDate: Instant) {
        lateinit var job: Job
        var committing = false
    }

    @Synchronized
    fun start() {
        running = true
        conversationStorage.getProposalTimers().forEach { (conversationId, firingDate) ->
            if (timers[conversationId] == null) launchTimer(conversationId, firingDate)
        }
    }

    /**
     * Cancel timers that have not fired yet. A commit already in progress is completed.
     */
    @Synchronized
    fun stop() {
        running = false
        timers.values.filterNot { it.committing }.forEach { it.job.cancel() }
        timers.values.removeAll { !it.committing }
    }

    /**
     * Persist and schedule a commit of the pending proposals of the conversation.
     * If a commit is already scheduled for the conversation, the earliest one is kept.
     */
    @Synchronized
    fun scheduleCommit(
        conversationId: QualifiedId,
        firingDate: Instant
    ) {
        logger.debug(
            "Scheduling commit of pending proposals in {} at {}",
            conversationId,
            firingDate
        )
        val current = timers[conversationId]
        when {
            // The running commit may miss this proposal, schedule again once it completes
            current?.committing == true -> rescheduled.merge(conversationId, firingDate, ::minOf)
            current != null && current.firingDate <= firingDate -> Unit
            else -> {
                current?.job?.cancel()
                timers.remove(conversationId)
                conversationStorage.setProposalTimer(conversationId, firingDate)
                if (running) launchTimer(conversationId, firingDate)
            }
        }
    }

    private fun launchTimer(
        conversationId: QualifiedId,
        firingDate: Instant
    ) {
        val timer = Timer(firingDate)
        timers[conversationId] = timer
        timer.job = scope.launch {
            delay(firingDate - clock.now())
            if (markCommitting(conversationId, timer)) {
                // Do not interrupt a commit, the backend may already have accepted it
                withContext(NonCancellable) {
                    val done = commitPendingProposals(conversationId)
                    onCommitFinished(conversationId, timer, done)
                }
            }
        }
    }

    @Synchronized
    private fun markCommitting(
        conversationId: QualifiedId,
        timer: Timer
    ): Boolean {
        if (timers[conversationId] !== timer) return false
        timer.committing = true
        return true
    }

    @Synchronized
    private fun onCommitFinished(
        conversationId: QualifiedId,
        timer: Timer,
        done: Boolean
    ) {
        if (timers[conversationId] === timer) timers.remove(conversationId)
        val next = rescheduled.remove(conversationId)
        if (done) conversationStorage.clearProposalTimer(conversationId)
        if (next != null) {
            conversationStorage.setProposalTimer(conversationId, next)
            if (running) launchTimer(conversationId, next)
        }
    }

    /**
     * @return true if the timer is no longer needed, false if the commit should be retried later
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun commitPendingProposals(conversationId: QualifiedId): Boolean =
        try {
            conversationStorage.getById(conversationId)?.let { conversation ->
                if (cryptoClient.conversationExists(conversation.mlsGroupId)) {
                    cryptoClient.commitPendingProposals(conversation.mlsGroupId)
                }
            }
            true
        } catch (exception: CoreCryptoException.Mls) {
            // CoreCrypto transactions rethrow the original error, it is not wrapped.
            // A stale proposal was already committed by someone else, nothing to retry.
            val isStale = exception.mlsError is MlsException.StaleProposal
            if (!isStale) logger.error("Failed to commit pending proposals", exception)
            isStale
        } catch (exception: Exception) {
            // Keep the persisted timer, so the commit is retried on the next start
            logger.error("Failed to commit pending proposals", exception)
            false
        }

    override fun close() {
        stop()
        scope.cancel()
    }
}
