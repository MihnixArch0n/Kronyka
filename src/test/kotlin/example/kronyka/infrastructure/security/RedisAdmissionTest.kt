package example.kronyka.infrastructure.security

import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import redis.clients.jedis.RedisClient
import java.util.concurrent.Executors

@EnabledIfEnvironmentVariable(named = "C02_REDIS_PORT", matches = "[0-9]+")
class RedisAdmissionTest {
    private val settings = AdmissionSettings(namespace = "test-${kotlin.uuid.Uuid.random()}",
        port = System.getenv("C02_REDIS_PORT").toInt(), timeoutMillis = 1000)
    private val metrics = SimpleMeterRegistry()
    private val key = "{${settings.namespace}:admission:v1}:read"

    @Test
    fun `concurrent clients cannot overspend the shared budget`() {
        RedisAdmission(settings, metrics).use { first ->
            RedisAdmission(settings, metrics).use { second ->
                val clients = listOf(first, second)
                val global = Budget("read", Quota(7, 1))
                Executors.newFixedThreadPool(8).use { executor ->
                    val attempts = (0..39).map { i ->
                        executor.submit<Admission> {
                            clients[i % 2].acquire(listOf(global, Budget("user:$i", Quota(1, 1))))
                        }
                    }.map { it.get() }
                    attempts.count { it == Admission.Allowed } shouldBe 7
                    attempts.count { it == Admission.Limited(1) } shouldBe 33
                }
                RedisClient.builder().hostAndPort(settings.host, settings.port).build().use { client ->
                    (client.pttl(key) in 1L..7000L) shouldBe true
                }
            }
        }
    }

    @Test
    fun `rejected requests do not debit any budget and idle buckets expire`() {
        val global = Budget("read", Quota(2, 1))
        val a = Budget("reader:a", Quota(1, 1))
        val b = Budget("reader:b", Quota(1, 1))
        RedisAdmission(settings, metrics).use { limiter ->
            limiter.acquire(listOf(global, a)) shouldBe Admission.Allowed
            limiter.acquire(listOf(global, a)) shouldBe Admission.Limited(1)
            limiter.acquire(listOf(global, b)) shouldBe Admission.Allowed
            limiter.acquire(listOf(global, a)) shouldBe Admission.Limited(1)
            Thread.sleep(1100)
            limiter.acquire(listOf(global, a)) shouldBe Admission.Allowed
            Thread.sleep(2100)
            RedisClient.builder().hostAndPort(settings.host, settings.port).build().use {
                it.exists(key) shouldBe false
            }
        }
    }
}
