/*
 *  Copyright 2026 King's College London
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.radarbase.authorizer.lifecycle

import jakarta.inject.Singleton
import jakarta.persistence.LockTimeoutException
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.ext.Provider
import org.glassfish.jersey.server.BackgroundScheduler
import org.glassfish.jersey.server.monitoring.ApplicationEvent
import org.glassfish.jersey.server.monitoring.ApplicationEventListener
import org.glassfish.jersey.server.monitoring.RequestEvent
import org.glassfish.jersey.server.monitoring.RequestEventListener
import org.radarbase.authorizer.config.AuthorizerConfig
import org.radarbase.authorizer.config.OAuthVersion
import org.radarbase.authorizer.doa.RestSourceUserRepository
import org.radarbase.authorizer.doa.entity.RestSourceUser
import org.radarbase.authorizer.service.DelegatedRestSourceAuthorizationService.Companion.GARMIN_AUTH
import org.radarbase.authorizer.service.LockService
import org.radarbase.authorizer.service.RestSourceAuthorizationService
import org.radarbase.authorizer.service.RestSourceUserSubscriptionService
import org.radarbase.jersey.service.AsyncCoroutineService
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps Garmin OAuth2 tokens alive and deregisters users past their end date.
 *
 * Garmin pushes data to the Push Endpoint, so nothing asks this service for a Garmin token during normal
 * ingestion, and a token is otherwise only refreshed when a client requests it. Garmin refresh tokens expire
 * about 90 days after they are issued, and every refresh issues a new one, so a user whose token is never
 * refreshed has to re-authorize after 90 days. This manager refreshes every expired access token once per pass,
 * which keeps the refresh token rotating.
 *
 * The same pass deregisters users whose end date passed more than [END_DATE_GRACE] ago. It refreshes the access
 * token first, since Garmin refuses a deregistration with an expired one, and marks the user unauthorized once
 * Garmin accepts it.
 */
@Provider
@Singleton
class GarminTokenLifecycleManager(
    @BackgroundScheduler
    @Context
    private val scheduler: ScheduledExecutorService,
    @Context private val config: AuthorizerConfig,
    @Context private val asyncService: AsyncCoroutineService,
    @Context private val userRepository: RestSourceUserRepository,
    @Context private val subscriptionService: RestSourceUserSubscriptionService,
    @Context private val lockService: LockService,
    @Context private val authorizationService: RestSourceAuthorizationService,
) : ApplicationEventListener {

    private var task: Future<*>? = null

    private val isEnabled: Boolean
        get() = config.restSourceClients.any {
            it.sourceType == GARMIN_AUTH && it.oauthVersion == OAuthVersion.OAUTH2
        }

    override fun onEvent(event: ApplicationEvent?) {
        event ?: return
        when (event.type) {
            ApplicationEvent.Type.INITIALIZATION_APP_FINISHED -> start()
            ApplicationEvent.Type.DESTROY_FINISHED -> cancel()
            else -> Unit
        }
    }

    override fun onRequest(requestEvent: RequestEvent?): RequestEventListener? = null

    @Synchronized
    private fun start() {
        if (task != null) return
        if (!isEnabled) {
            logger.info("Garmin OAuth2 is not configured — skipping Garmin token maintenance.")
            return
        }
        task = scheduler.scheduleAtFixedRate(
            ::runPass,
            INITIAL_DELAY_SECONDS, // initial delay to ensure liquibase is done.
            INTERVAL.toSeconds(),
            TimeUnit.SECONDS,
        )
        logger.info("Scheduled Garmin token maintenance every {} minute(s).", INTERVAL.toMinutes())
    }

    @Synchronized
    private fun cancel() {
        task?.let {
            it.cancel(true)
            task = null
        }
    }

    private fun runPass() {
        asyncService.runBlocking(PASS_TIMEOUT) {
            try {
                lockService.runLocked(PASS_LOCK, LOCK_TIMEOUT) { maintainTokens() }
            } catch (ex: LockTimeoutException) {
                logger.debug("Another replica holds the Garmin token maintenance lock — skipping this pass.")
            } catch (ex: Throwable) {
                logger.warn("Garmin token maintenance failed", ex)
            }
        }
    }

    private suspend fun maintainTokens() {
        val users = userRepository.listAll()
            .filter { it.sourceType == GARMIN_AUTH && it.authorized && it.id != null }

        var refreshed = 0
        var deregistered = 0
        var unauthorized = 0
        var failed = 0

        // Each user is handled on its own, so one user's failure never stops the pass for the others.
        for (user in users) {
            try {
                val outcome = subscriptionService.withUserLock(user) {
                    // Read the user again under the lock: it may have been deleted, revoked or refreshed since
                    // the list above.
                    val current = userRepository.read(user.id!!)
                    if (current == null || !current.authorized) {
                        Outcome.NONE
                    } else {
                        maintain(current)
                    }
                }
                when (outcome) {
                    Outcome.REFRESHED -> refreshed++
                    Outcome.DEREGISTERED -> deregistered++
                    Outcome.UNAUTHORIZED -> unauthorized++
                    Outcome.FAILED -> failed++
                    Outcome.NONE, null -> Unit
                }
            } catch (ex: Exception) {
                failed++
                logger.warn("Garmin token maintenance failed for user={}", user.userId, ex)
            }
        }

        logger.info(
            "Garmin token maintenance complete: {} authorized user(s), refreshed={}, deregistered={}, " +
                "unauthorized={}, failed={}.",
            users.size,
            refreshed,
            deregistered,
            unauthorized,
            failed,
        )
    }

    /** Runs with the user's token lock held. */
    private suspend fun maintain(user: RestSourceUser): Outcome {
        val endDateElapsed = user.endDate?.isBefore(Instant.now().minus(END_DATE_GRACE)) == true
        var refreshedToken = false

        if (!user.hasValidToken()) {
            val token = authorizationService.refreshToken(user)
            userRepository.updateToken(token, user)
            if (token == null) {
                logger.warn("Garmin refused to refresh the token of user={}, marked unauthorized.", user.userId)
                return Outcome.UNAUTHORIZED
            }
            refreshedToken = true
        }

        if (endDateElapsed) {
            return if (authorizationService.revokeToken(user)) {
                userRepository.updateToken(null, user)
                Outcome.DEREGISTERED
            } else {
                Outcome.FAILED
            }
        }

        return if (refreshedToken) Outcome.REFRESHED else Outcome.NONE
    }

    private enum class Outcome { NONE, REFRESHED, DEREGISTERED, UNAUTHORIZED, FAILED }

    companion object {
        private const val PASS_LOCK = "garmin-token-maintenance"
        private const val INITIAL_DELAY_SECONDS = 60L
        private val INTERVAL: Duration = Duration.ofHours(1)
        private val END_DATE_GRACE: Duration = Duration.ofDays(14)
        private val PASS_TIMEOUT = 50.minutes
        private val LOCK_TIMEOUT = 30.seconds
        private val logger = LoggerFactory.getLogger(GarminTokenLifecycleManager::class.java)
    }
}
