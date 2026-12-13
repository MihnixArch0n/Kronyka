package example.kronyka.infrastructure.cache

import example.kronyka.application.DutchPriceReader
import example.kronyka.application.PriceReadBusy
import example.kronyka.domain.model.DutchAuction
import example.kronyka.domain.service.DutchPriceCalculator
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.serialization.Serializable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
internal data class DutchTerms(
    val startPrice: Long,
    val floorPrice: Long,
    val stepDecrement: Long,
    val stepIntervalSeconds: Long,
    val startTime: Instant
) {
    init {
        require(floorPrice in 0..startPrice)
        require(stepDecrement > 0 && stepIntervalSeconds > 0)
    }

    constructor(auction: DutchAuction) : this(
        auction.startPrice, auction.floorPrice, auction.stepDecrement,
        auction.stepIntervalSeconds, auction.startTime
    )
}

internal class CacheReadUnavailable(cause: Exception) : RuntimeException(cause)

internal interface TermsStore {
    fun read(id: Uuid): DutchTerms?
    fun write(id: Uuid, terms: DutchTerms)
}

internal class DutchPriceCache(
    private val store: TermsStore,
    private val load: (Uuid) -> DutchTerms,
    private val calculator: DutchPriceCalculator,
    private val metrics: MeterRegistry,
    maxLoads: Int,
    private val maxWaiters: Int,
    private val waitMillis: Long,
    private val now: () -> Instant = { Clock.System.now() }
) : DutchPriceReader {
    private class Flight {
        val result = CompletableFuture<DutchTerms>()
        var waiters = 0
    }

    private val flights = mutableMapOf<Uuid, Flight>()
    private val slots = Semaphore(maxLoads)

    override fun price(id: Uuid): Long {
        val time = now()
        val cached = try {
            store.read(id)
        } catch (_: CacheReadUnavailable) {
            return calculate(onMiss(id, cacheUnavailable = true), time)
        }
        return calculate(cached ?: onMiss(id, cacheUnavailable = false), time)
    }

    private fun calculate(terms: DutchTerms, time: Instant): Long {
        return calculator.calculatePrice(
            terms.startPrice, terms.floorPrice, terms.stepDecrement,
            terms.stepIntervalSeconds, terms.startTime, time
        )
    }

    private fun onMiss(id: Uuid, cacheUnavailable: Boolean): DutchTerms {
        val leader: Boolean
        val flight = synchronized(flights) {
            val existing = flights[id]
            leader = existing == null
            if (existing == null) {
                if (!slots.tryAcquire()) reject()
                Flight().also { flights[id] = it }
            } else {
                if (existing.waiters >= maxWaiters) reject()
                existing.waiters++
                existing
            }
        }
        if (!leader) return await(flight, id, cacheUnavailable)
        try {
            // A previous leader may have populated Redis between our miss and registration.
            var fallback = cacheUnavailable
            val rechecked = if (cacheUnavailable) null else try {
                store.read(id)
            } catch (_: CacheReadUnavailable) {
                fallback = true
                null
            }
            // A timed-out backend cannot help this load. Avoid another timeout while holding a DB slot.
            val terms = rechecked ?: readDatabase(id, fallback).also { if (!fallback) store.write(id, it) }
            flight.result.complete(terms)
            return terms
        } catch (failure: Throwable) {
            flight.result.completeExceptionally(failure)
            throw failure
        } finally {
            synchronized(flights) {
                flights.remove(id)
                slots.release()
            }
        }
    }

    private fun await(flight: Flight, id: Uuid, cacheUnavailable: Boolean): DutchTerms {
        count("coalesced")
        try {
            return flight.result.get(waitMillis, TimeUnit.MILLISECONDS)
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            reject()
        } catch (_: TimeoutException) {
            if (!slots.tryAcquire()) reject()
            try {
                count("wait_fallback")
                return readDatabase(id, cacheUnavailable)
            } finally {
                slots.release()
            }
        } finally {
            synchronized(flights) { flight.waiters-- }
        }
    }

    private fun readDatabase(id: Uuid, fallback: Boolean): DutchTerms {
        if (fallback) count("fallback_db_load")
        count("db_load")
        return load(id)
    }

    private fun reject(): Nothing {
        count("rejected")
        throw PriceReadBusy()
    }

    private fun count(event: String) = metrics.counter("kronyka.dutch.price.cache", "event", event).increment()
}
