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

import com.wire.sdk.model.CryptoClientId

internal data class DecryptedMlsMessage(
    val message: ByteArray?,
    // Commits and proposals have no application-message sender.
    val sender: CryptoClientId?,
    val isActive: Boolean = true,
    val bufferedMessages: List<DecryptedMlsMessage> = emptyList(),
    // Seconds to wait before committing pending proposals, set only for proposals.
    // Null when there is nothing to commit or this client is being removed.
    val commitDelaySeconds: Long? = null
)
