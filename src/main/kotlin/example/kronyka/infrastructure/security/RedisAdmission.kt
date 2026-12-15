package example.kronyka.infrastructure.security

import io.micrometer.core.instrument.MeterRegistry
import org.apache.commons.pool2.impl.GenericObjectPoolConfig
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.ClassPathResource
import redis.clients.jedis.Connection
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.RedisClient
import redis.clients.jedis.exceptions.JedisException
import java.time.Duration

sealed interface Admission {
    data object Allowed : Admission
    data object Unavailable : Admission
    data class Limited(val retrySeconds: Long) : Admission
}

fun interface Limiter {
    fun acquire(budgets: List<Budget>): Admission
}

class RedisAdmission(settings: AdmissionSettings, private val meters: MeterRegistry) : Limiter, AutoCloseable {
    private val prefix = "{${settings.namespace}:admission:v1}:"
    private val script = ClassPathResource("redis/admit.lua").getContentAsString(Charsets.UTF_8)
    private val client = RedisClient.builder()
        .hostAndPort(settings.host, settings.port)
        .clientConfig(DefaultJedisClientConfig.builder().timeoutMillis(settings.timeoutMillis).build())
        .poolConfig(GenericObjectPoolConfig<Connection>().apply {
            maxTotal = settings.connections
            maxIdle = settings.connections
            // Discard sockets from an earlier Redis process before executing a non-idempotent debit.
            testOnBorrow = true
            setMaxWait(Duration.ofMillis(settings.timeoutMillis.toLong()))
        }).build()

    private val dispatcher = AdmissionDispatcher(settings, meters) { batch ->
        client.pipelined().use { pipeline ->
            val replies = batch.map { request ->
                // Socket validation may have consumed the remaining request budget.
                if (!request.pending()) return@map null
                val budgets = request.budgets
                val keys = budgets.map { prefix + it.key }
                val args = budgets.flatMap { listOf(it.quota.burst.toString(), it.quota.perSecond.toString()) }
                pipeline.eval(script, keys, args)
            }
            pipeline.sync()
            replies.map { reply ->
                if (reply == null) return@map Admission.Unavailable
                try {
                    val wait = reply.get() as Long
                    if (wait == 0L) Admission.Allowed else Admission.Limited((wait + 999) / 1000)
                } catch (_: JedisException) {
                    meters.counter("kronyka.admission.failure", "reason", "command").increment()
                    Admission.Unavailable
                }
            }
        }
    }

    override fun acquire(budgets: List<Budget>): Admission {
        val decision = dispatcher.submit(budgets)
        val result = when (decision) {
            Admission.Allowed -> "allowed"
            Admission.Unavailable -> "unavailable"
            is Admission.Limited -> "limited"
        }
        meters.counter("kronyka.admission", "group", budgets.first().key, "result", result).increment()
        return decision
    }

    override fun close() {
        try {
            dispatcher.close()
        } finally {
            client.close()
        }
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "kronyka.admission", name = ["enabled"], havingValue = "true")
@EnableConfigurationProperties(AdmissionSettings::class)
class AdmissionConfig {
    @Bean
    fun admissionPolicy(settings: AdmissionSettings) = AdmissionPolicy(settings)

    @Bean
    fun limiter(settings: AdmissionSettings, meters: MeterRegistry) = RedisAdmission(settings, meters)
}
