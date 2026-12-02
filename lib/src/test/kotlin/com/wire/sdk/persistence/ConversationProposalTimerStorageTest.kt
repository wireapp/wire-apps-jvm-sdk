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

package com.wire.sdk.persistence

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.wire.crypto.ConversationId
import com.wire.sdk.AppsSdkDatabase
import com.wire.sdk.model.ConversationEntity
import com.wire.sdk.model.QualifiedId
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class ConversationProposalTimerStorageTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also {
        AppsSdkDatabase.Schema.create(it)
    }
    private val storage = ConversationSqlLiteStorage(AppsSdkDatabase(driver))
    private val conversation = ConversationEntity(
        id = QualifiedId(UUID.randomUUID(), "wire.test"),
        name = "test",
        teamId = null,
        mlsGroupId = ConversationId(UUID.randomUUID().toString().toByteArray()),
        type = ConversationEntity.Type.GROUP
    )

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @Test
    fun `earliest proposal timer is kept`() {
        storage.save(conversation)

        storage.setProposalTimer(conversation.id, Instant.fromEpochSeconds(LATE))
        storage.setProposalTimer(conversation.id, Instant.fromEpochSeconds(EARLY))
        storage.setProposalTimer(conversation.id, Instant.fromEpochSeconds(LATE))

        assertEquals(
            mapOf(conversation.id to Instant.fromEpochSeconds(EARLY)),
            storage.getProposalTimers()
        )
    }

    @Test
    fun `saving the conversation again keeps the timer and clearing removes it`() {
        storage.save(conversation)
        storage.setProposalTimer(conversation.id, Instant.fromEpochSeconds(EARLY))

        storage.save(conversation.copy(name = "renamed"))
        assertEquals(setOf(conversation.id), storage.getProposalTimers().keys)

        storage.clearProposalTimer(conversation.id)
        assertTrue(storage.getProposalTimers().isEmpty())
    }

    @Test
    fun `deleting the conversation removes its timer`() {
        storage.save(conversation)
        storage.setProposalTimer(conversation.id, Instant.fromEpochSeconds(EARLY))

        storage.delete(conversation.id)

        assertTrue(storage.getProposalTimers().isEmpty())
    }

    private companion object {
        const val EARLY = 100L
        const val LATE = 200L
    }
}
