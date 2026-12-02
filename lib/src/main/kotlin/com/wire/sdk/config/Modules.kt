/*
 * Wire
 * Copyright (C) 2025 Wire Swiss GmbH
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

package com.wire.sdk.config

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.wire.crypto.MlsTransport
import com.wire.sdk.AppsSdkDatabase
import com.wire.sdk.client.AssetsApiClient
import com.wire.sdk.client.AuthTokenManager
import com.wire.sdk.client.BackendClient
import com.wire.sdk.client.BackendClientHttp
import com.wire.sdk.client.ClientsApiClient
import com.wire.sdk.client.ConversationsApiClient
import com.wire.sdk.client.MlsApiClient
import com.wire.sdk.client.NotificationsApiClient
import com.wire.sdk.client.OneToOneConversationsApiClient
import com.wire.sdk.client.SearchApiClient
import com.wire.sdk.client.SelfApiClient
import com.wire.sdk.client.TeamsApiClient
import com.wire.sdk.client.UsersApiClient
import com.wire.sdk.crypto.CryptoClient
import com.wire.sdk.crypto.MlsCryptoClient
import com.wire.sdk.crypto.MlsTransportImpl
import com.wire.sdk.exception.WireException
import com.wire.sdk.exception.mapToWireException
import com.wire.sdk.logging.LoggingConfiguration
import com.wire.sdk.model.CryptoClientId
import com.wire.sdk.model.http.client.RegisterClientRequest
import com.wire.sdk.model.http.client.toApi
import com.wire.sdk.persistence.AppSqlLiteStorage
import com.wire.sdk.persistence.AppStorage
import com.wire.sdk.persistence.ConversationSqlLiteStorage
import com.wire.sdk.persistence.ConversationStorage
import com.wire.sdk.persistence.TeamSqlLiteStorage
import com.wire.sdk.persistence.TeamStorage
import com.wire.sdk.service.EventsRouter
import com.wire.sdk.service.KeyPackageReplenisher
import com.wire.sdk.service.MlsFallbackStrategy
import com.wire.sdk.service.PendingProposalScheduler
import com.wire.sdk.service.UserService
import com.wire.sdk.service.WireApplicationManager
import com.wire.sdk.service.WireTeamEventsListener
import com.wire.sdk.service.conversation.ConversationService
import com.wire.sdk.service.self.SelfService
import com.wire.sdk.utils.KtxSerializer
import com.wire.sdk.utils.mls
import com.wire.sdk.utils.obfuscateClientId
import com.wire.sdk.utils.obfuscateId
import com.wire.sdk.utils.xprotobuf
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.auth.Auth
import io.ktor.client.plugins.auth.providers.bearer
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.header
import io.ktor.http.encodedPath
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.serialization.kotlinx.json.json
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import org.koin.dsl.onClose
import org.slf4j.LoggerFactory
import com.wire.sdk.service.SubconversationService
import org.zalando.logbook.client.LogbookClient
import org.zalando.logbook.common.ExperimentalLogbookKtorApi

private const val WEBSOCKET_PING_INTERVAL_MILLIS = 20_000L
private val logger = LoggerFactory.getLogger(object {}::class.java.`package`.name)

val sdkModule =
    module {
        single<SqlDriver> {
            val dbUrl: String = getProperty("database-jdbc-url")
            initializeDatabase(dbUrl)
        } onClose { it?.close() }
        single<TeamStorage> { TeamSqlLiteStorage(AppsSdkDatabase(get())) }
        single<ConversationStorage> { ConversationSqlLiteStorage(AppsSdkDatabase(get())) }
        single<AppStorage> { AppSqlLiteStorage(AppsSdkDatabase(get())) }
        single<BackendClient> { BackendClientHttp(get(), get()) }
        single<ConversationsApiClient> { ConversationsApiClient(get()) }
        single<OneToOneConversationsApiClient> { OneToOneConversationsApiClient(get()) }
        single<UsersApiClient> { UsersApiClient(get()) }
        single<SelfApiClient> { SelfApiClient(get()) }
        single<AssetsApiClient> { AssetsApiClient(get()) }
        single<TeamsApiClient> { TeamsApiClient(get()) }
        single<SearchApiClient> { SearchApiClient(get()) }
        single<NotificationsApiClient> { NotificationsApiClient(get(), get()) }
        single<ClientsApiClient> { ClientsApiClient(get(), get()) }
        single<MlsApiClient> { MlsApiClient(get(), get()) }
        single<MlsTransport> { MlsTransportImpl(get()) }
        single<MlsFallbackStrategy> { MlsFallbackStrategy(get(), get()) }
        single { SubconversationService(get(), get(), get()) } onClose
            { it?.close() }
        single {
            EventsRouter(get(), get(), get(), get(), get(), get(), get(), get(), get(), get())
        } onClose { it?.close() }
        single<AuthTokenManager> { AuthTokenManager(get()) }
        single<HttpClient> {
            createHttpClient(IsolatedKoinContext.getApiHost(), get())
        } onClose { it?.close() }
        single { SelfService(get(), get()) }
        single<CryptoClient> {
            runBlocking {
                getOrInitCryptoClient(get(), get(), get(), get(), get(), get())
            }
        } onClose { it?.close() }
        single { WireTeamEventsListener(get(), get(), get(), get(), get()) }
        single { KeyPackageReplenisher(get(), get()) } onClose { it?.close() }
        single { PendingProposalScheduler(get(), get()) } onClose { it?.close() }

        // Services
        single {
            ConversationService(
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get()
            )
        }
        single { UserService(get(), get()) }

        // Manager
        single {
            WireApplicationManager(
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
                get()
            )
        }
    }

internal const val MAX_RETRY_NUMBER_ON_SERVER_ERROR = 10
private const val API_VERSION = "v15"

@Suppress("LongMethod")
@OptIn(ExperimentalLogbookKtorApi::class)
internal fun createHttpClient(
    apiHost: String,
    authTokenManager: AuthTokenManager
): HttpClient {
    return HttpClient(OkHttp) {
        // OkHttp needs ping interval set in engine
        engine {
            config {
                pingInterval(
                    java.time.Duration.ofMillis(WEBSOCKET_PING_INTERVAL_MILLIS)
                )
            }
        }
        expectSuccess = true
        HttpResponseValidator {
            handleResponseExceptionWithRequest { exception, _ ->
                val responseException = exception as? ResponseException
                    ?: return@handleResponseExceptionWithRequest

                responseException.mapToWireException()
            }
        }
        followRedirects = true
        install(LogbookClient) {
            logbook = LoggingConfiguration.logbook
        }

        install(ContentNegotiation) {
            json(KtxSerializer.json)
            mls()
            xprotobuf()
        }

        install(WebSockets) {
            contentConverter = KotlinxWebsocketSerializationConverter(Json)
        }

        // Add headers for client and version
        install(HttpRequestRetry) {
            retryOnServerErrors(maxRetries = MAX_RETRY_NUMBER_ON_SERVER_ERROR)
            exponentialDelay()
        }

        defaultRequest {
            url(apiHost)
            header("Wire-Client", "SDK Kotlin")
            header("Wire-Client-Version", Versions.SDK_VERSION)
        }

        install(
            createClientPlugin("VersionPrefixPlugin") {
                onRequest { request, _ ->
                    val path = request.url.encodedPath
                    val hasVersionPrefix =
                        path.startsWith("/$API_VERSION") || path.startsWith(API_VERSION)

                    if (!path.contains("/await") && !hasVersionPrefix) {
                        request.url.encodedPath = "/$API_VERSION$path"
                    }
                }
            }
        )

        install(Auth) {
            bearer {
                nonCancellableRefresh = true
                sendWithoutRequest { request ->
                    val publicPath = listOf("/access", "/api-version")

                    publicPath.none {
                        request.url.encodedPath.endsWith(it)
                    }
                }

                refreshTokens {
                    authTokenManager.refreshAccessToken(this)
                }
            }
        }
    }
}

/**
 * Creates a SQLite driver and runs any pending schema migrations.
 *
 * Reads the current `PRAGMA user_version` from the existing database and compares it
 * against the latest schema version. If the database is behind, runs all missing
 * migrations.
 *
 * This approach handles three cases safely:
 * - Fresh install: runs all .sqm files to create the latest schema from scratch.
 * - Existing user: skips already-existing tables (CREATE TABLE IF NOT EXISTS) and applies
 *   only missing migrations.
 * - Already up to date: detects matching versions and does nothing.
 */
private fun initializeDatabase(dbUrl: String): SqlDriver {
    logger.info("Database URL: {}", dbUrl)
    val driver: SqlDriver = JdbcSqliteDriver(url = dbUrl)

    val currentVersion = driver.executeQuery<Long>(
        identifier = null,
        sql = "PRAGMA user_version",
        mapper = { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0) ?: 0L)
        },
        parameters = 0
    ).value

    logger.info("Database version BEFORE migrate: {}", currentVersion)
    logger.info("Database Schema version: {}", AppsSdkDatabase.Schema.version)

    if (currentVersion < AppsSdkDatabase.Schema.version) {
        logger.info(
            "Database Migration needed, running migrations " +
                "from $currentVersion to ${AppsSdkDatabase.Schema.version}"
        )
        AppsSdkDatabase.Schema.migrate(
            driver = driver,
            oldVersion = currentVersion,
            newVersion = AppsSdkDatabase.Schema.version
        )
        driver.execute(null, "PRAGMA user_version = ${AppsSdkDatabase.Schema.version}", 0)
        logger.info("Database Migration completed successfully")
    } else {
        logger.info("Database is up to date, no migration needed")
    }

    val versionAfter = driver.executeQuery<Long>(
        identifier = null,
        sql = "PRAGMA user_version",
        mapper = { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0) ?: 0L)
        },
        parameters = 0
    ).value

    logger.info("Database version AFTER migrate: {}", versionAfter)

    return driver
}

/**
 * Initialize the [MlsCryptoClient] if it's not already initialized.
 * Uploads the MLS public keys and key packages to the backend.
 *
 * The following times the SDK is started, the client will be loaded from the storage.
 */
@Suppress("LongMethod", "LongParameterList")
internal suspend fun getOrInitCryptoClient(
    backendClient: BackendClient,
    clientsApiClient: ClientsApiClient,
    mlsApiClient: MlsApiClient,
    selfService: SelfService,
    appStorage: AppStorage,
    mlsTransport: MlsTransport
): CryptoClient {
    val mlsCipherSuiteCode = backendClient.getApplicationFeatures()
        .mlsFeatureResponse.mlsFeatureConfigResponse.defaultCipherSuite

    // Fetch and store the application QualifiedId
    selfService.fetchAndSaveApplicationData()
    val applicationQualifiedId = appStorage.getApplicationQualifiedId()
    logger.info("Retrieved Wire backend domain: ${applicationQualifiedId.domain}")

    val storedDeviceId = appStorage.getDeviceId()

    return if (storedDeviceId != null) {
        logger.info("Loading MLS Client for: ${storedDeviceId.obfuscateClientId()}")
        val cryptoClient = MlsCryptoClient.create(
            appId = applicationQualifiedId.id,
            ciphersuiteCode = mlsCipherSuiteCode
        )
        val cryptoClientId = CryptoClientId(
            userId = applicationQualifiedId,
            deviceId = storedDeviceId
        )
        // App has a client, load MLS client
        cryptoClient.initializeMlsClient(
            cryptoClientId = cryptoClientId,
            mlsTransport = mlsTransport
        )
        appStorage.setShouldRejoinConversations(should = false)
        cryptoClient
    } else {
        // App doesn't have a client, create one
        logger.info("Initializing Proteus Client")

        // No registered client: either a fresh install, or a previous client was invalidated
        // (invalid-credentials) and its deviceId cleared. Wipe any stale keystore so CoreCrypto
        // starts from a clean state. Safe here as no CoreCrypto client has the keystore open yet.
        MlsCryptoClient.deleteClientStorage(applicationQualifiedId.id)

        val cryptoClient = MlsCryptoClient.create(
            appId = applicationQualifiedId.id,
            ciphersuiteCode = mlsCipherSuiteCode
        )
        cryptoClient.initializeProteusClient()
        val preKeys = cryptoClient.generateProteusPreKeys()
        val lastKey = cryptoClient.generateProteusLastPreKey()

        val clientResponse = try {
            clientsApiClient.registerClient(
                registerClientRequest = RegisterClientRequest(
                    lastKey = lastKey.toApi(),
                    preKeys = preKeys.map { it.toApi() },
                    capabilities = RegisterClientRequest.DEFAULT_CAPABILITIES
                )
            )
        } catch (exception: WireException.ClientError) {
            throw IllegalStateException(
                "Error when registering client",
                exception
            )
        }

        val deviceId = clientResponse.id
        val cryptoClientId = CryptoClientId(
            userId = applicationQualifiedId,
            deviceId = deviceId
        )
        appStorage.saveDeviceId(deviceId = deviceId)

        logger.info(
            "Initializing MLS Client for {} on device: {}",
            applicationQualifiedId.id.obfuscateId(),
            deviceId.obfuscateClientId()
        )
        cryptoClient.initializeMlsClient(
            cryptoClientId = cryptoClientId,
            mlsTransport = mlsTransport
        )

        clientsApiClient.updateClientWithMlsPublicKey(
            cryptoClientId = cryptoClientId,
            mlsPublicKeys = cryptoClient.mlsGetPublicKey()
        )

        val mlsKeyPackages = cryptoClient.mlsGenerateKeyPackages().map { it.serialize() }
        uploadInitialMlsKeyPackages(
            mlsApiClient = mlsApiClient,
            mlsKeyPackages = mlsKeyPackages
        )

        appStorage.setShouldRejoinConversations(should = true)
        cryptoClient
    }
}

/**
 * Initial key-package upload is recoverable because the scheduler checks and replenishes the
 * backend inventory immediately after the SDK starts listening.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun uploadInitialMlsKeyPackages(
    mlsApiClient: MlsApiClient,
    mlsKeyPackages: List<ByteArray>
) {
    try {
        mlsApiClient.uploadMlsKeyPackages(mlsKeyPackages)
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: Exception) {
        logger.error(
            "Failed to upload initial MLS key packages; scheduled replenishment will retry",
            exception
        )
    }
}
