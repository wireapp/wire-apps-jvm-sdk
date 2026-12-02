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

package com.wire.sdk.crypto

import com.wire.crypto.CipherSuite
import com.wire.crypto.ConversationId
import com.wire.crypto.GroupInfo
import com.wire.crypto.KeyPackage
import com.wire.crypto.MlsTransport
import com.wire.crypto.Welcome
import com.wire.sdk.model.CryptoClientId
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.model.calling.SubconversationEpochInfo
import com.wire.sdk.model.http.MlsPublicKeys
import com.wire.sdk.model.http.client.PreKeyCrypto

internal interface CryptoClient : AutoCloseable {
    val cipherSuite: CipherSuite

    suspend fun encryptMls(
        mlsGroupId: ConversationId,
        message: ByteArray
    ): ByteArray

    suspend fun decryptMls(
        mlsGroupId: ConversationId,
        encryptedMessage: String
    ): DecryptedMlsMessage?

    /**
     * Commit the pending proposals of an MLS group, if any, and send the commit to the backend.
     */
    suspend fun commitPendingProposals(mlsGroupId: ConversationId)

    /**
     * Proteus Configuration
     */
    suspend fun initializeProteusClient()

    suspend fun generateProteusPreKeys(
        from: Int = PROTEUS_PREKEYS_FROM_COUNT,
        count: Int = PROTEUS_PREKEYS_MAX_COUNT
    ): List<PreKeyCrypto>

    suspend fun generateProteusLastPreKey(): PreKeyCrypto

    /**
     * MLS Configuration
     */
    suspend fun initializeMlsClient(
        cryptoClientId: CryptoClientId,
        mlsTransport: MlsTransport
    )

    suspend fun mlsGetPublicKey(): MlsPublicKeys

    suspend fun mlsGenerateKeyPackages(
        packageCount: UInt = DEFAULT_KEYPACKAGE_COUNT
    ): List<KeyPackage>

    /**
     * Create a request to join an MLS conversation.
     */
    suspend fun joinMlsConversationRequest(groupInfo: GroupInfo)

    /**
     * Create an MLS conversation, adding the client as the first member.
     */
    suspend fun createConversation(
        mlsGroupId: ConversationId,
        externalSenders: ByteArray
    )

    suspend fun updateKeyingMaterial(mlsGroupId: ConversationId)

    /**
     * Alternative way to add members (clients) to an MLS conversation.
     * Instead of creating a join request accepted by the new client,
     * this method directly adds members (clients) to a conversation.
     */
    suspend fun addClientsToMlsConversation(
        mlsGroupId: ConversationId,
        keyPackages: List<KeyPackage>
    )

    suspend fun removeClientsFromConversation(
        mlsGroupId: ConversationId,
        clientIds: List<CryptoClientId>
    )

    /**
     * Process an MLS welcome message, adding this client to a conversation, and return the groupId.
     */
    suspend fun processWelcomeMessage(welcome: Welcome)

    suspend fun hasTooFewKeyPackageCount(): Boolean

    suspend fun conversationExists(mlsGroupId: ConversationId): Boolean

    suspend fun conversationEpoch(mlsGroupId: ConversationId): ULong

    suspend fun wipeConversation(mlsGroupId: ConversationId)

    suspend fun getConferenceEpochInfo(
        conversationId: QualifiedId,
        mlsGroupId: ConversationId
    ): SubconversationEpochInfo

    companion object {
        const val DEFAULT_KEYPACKAGE_COUNT = 100u
        const val PROTEUS_PREKEYS_FROM_COUNT = 0
        const val PROTEUS_PREKEYS_MAX_COUNT = 10
    }
}
