package example.kronyka.infrastructure.transaction

import io.kotest.matchers.types.shouldBeInstanceOf
import example.kronyka.domain.model.SettlementAttempt
import org.springframework.transaction.IllegalTransactionStateException
import example.kronyka.domain.event.AuctionChange
import example.kronyka.domain.event.AuctionChangePublisher
import example.kronyka.domain.event.AuctionChangeType
import example.kronyka.domain.event.RecordingAuctionChangePublisher
import example.kronyka.domain.model.AuctionNotFoundException
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.ConcurrentFirstCommitmentException
import example.kronyka.domain.model.InvalidAuctionStateException
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.model.VickreyBid
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.domain.repository.VickreyBidRepository
import example.kronyka.domain.service.AuctionService
import example.kronyka.domain.service.DutchAuctionService
import example.kronyka.domain.service.DutchPriceCalculator
import example.kronyka.domain.service.VickreyAuctionService
import example.kronyka.domain.service.matchesBlindHash
import example.kronyka.infrastructure.persistence.tables.AuctionTable
import example.kronyka.infrastructure.persistence.tables.UserTable
import example.kronyka.infrastructure.persistence.tables.VickreyBidTable
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * Checks the shared transactional use-case boundary (B02 draft) on H2: one transaction per write,
 * notification only after commit, nothing on failure, and a failing listener never breaks a committed write.
 * No enclosing test transaction: every assertion reads committed data.
 */
@SpringBootTest
class TransactionalAuctionUseCasesTest {

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var auctionService: AuctionService

    @Autowired
    private lateinit var vickreyAuctionService: VickreyAuctionService

    @Autowired
    private lateinit var dutchAuctionService: DutchAuctionService

    @Autowired
    private lateinit var auctionRepository: AuctionRepository

    @Autowired
    private lateinit var bidRepository: VickreyBidRepository

    private val tx by lazy { TransactionTemplate(transactionManager) }

    @AfterEach
    fun cleanUp() {
        tx.executeWithoutResult {
            VickreyBidTable.deleteAll()
            AuctionTable.deleteAll()
            UserTable.deleteAll()
        }
    }

    @Test
    fun `a committed write is announced once and only after other connections can see it`() {
        val visibleWhenPublished = CopyOnWriteArrayList<Boolean>()
        val publisher = RecordingAuctionChangePublisher { visibleWhenPublished += isCommitted(it.auctionId) }
        val seller = user()
        val now = Clock.System.now()

        val auction = useCases(publisher).createDutchAuction(
            seller, "After-commit test", 1_000_000, 500_000, 10_000, 60, now - 1.minutes, now + 1.hours,
        )

        publisher.changes shouldBe listOf(AuctionChange(auction.id, AuctionChangeType.AUCTION_CREATED))
        visibleWhenPublished shouldBe listOf(true)
    }

    @Test
    fun `a failed write announces nothing`() {
        val publisher = RecordingAuctionChangePublisher()

        shouldThrow<AuctionNotFoundException> {
            useCases(publisher).commitBid(Uuid.random(), user(), "a".repeat(64), 200_000)
        }

        publisher.changes.shouldBeEmpty()
    }

    @Test
    fun `a failing listener neither fails nor undoes the committed write`() {
        val failing = AuctionChangePublisher { error("listener down") }
        val seller = user()
        val now = Clock.System.now()

        val auction = useCases(failing).createDutchAuction(
            seller, "Listener failure test", 1_000_000, 500_000, 10_000, 60, now - 1.minutes, now + 1.hours,
        )

        isCommitted(auction.id) shouldBe true
    }

    @Test
    fun `each write announces its own change type`() {
        val publisher = RecordingAuctionChangePublisher()
        val useCases = useCases(publisher)
        val seller = user()
        val buyer = user()
        val bidder = user()
        val now = Clock.System.now()

        val sold = useCases.createDutchAuction(seller, "Sold", 1_000_000, 500_000, 10_000, 60, now - 1.minutes, now + 1.hours)
        useCases.buyDutchAuction(sold.id, buyer)
        val cancelled = useCases.createDutchAuction(seller, "Cancelled", 1_000_000, 500_000, 10_000, 60, now - 1.minutes, now + 1.hours)
        useCases.cancelAuction(cancelled.id, seller)
        val open = useCases.createVickreyAuction(seller, "Open", now, 100_000, now + 1.hours, now + 2.hours)
        useCases.commitBid(open.id, bidder, hash(150_000, "salt"), 150_000)
        val revealing = storedVickrey(seller, commitEnd = now - 1.minutes, revealEnd = now + 1.hours)
        storedBid(revealing.id, bidder, amount = 150_000, salt = "salt")
        useCases.revealBid(revealing.id, bidder, 150_000, "salt")
        val expired = storedVickrey(seller, commitEnd = now - 2.hours, revealEnd = now - 1.hours)
        useCases.settleVickreyAuction(expired.id).shouldBeInstanceOf<SettlementAttempt.Settled>()
        // A duplicate settlement is a no-op: it changes nothing, so it announces nothing (B06 contract).
        useCases.settleVickreyAuction(expired.id).shouldBeInstanceOf<SettlementAttempt.AlreadySettled>()

        publisher.changes.map { it.auctionId to it.changeType } shouldBe listOf(
            sold.id to AuctionChangeType.AUCTION_CREATED,
            sold.id to AuctionChangeType.DUTCH_PURCHASED,
            cancelled.id to AuctionChangeType.AUCTION_CREATED,
            cancelled.id to AuctionChangeType.AUCTION_CANCELLED,
            open.id to AuctionChangeType.AUCTION_CREATED,
            open.id to AuctionChangeType.BID_COMMITTED,
            revealing.id to AuctionChangeType.BID_REVEALED,
            expired.id to AuctionChangeType.VICKREY_SETTLED,
        )
    }

    @Test
    fun `settlement runs in one transaction through the adapter and is refused outside a transaction`() {
        val callSites = CopyOnWriteArrayList<String?>()
        val auctions = TransactionTrackingAuctionRepository(auctionRepository, callSites)
        val bids = TransactionTrackingBidRepository(bidRepository, callSites)
        val vickrey = VickreyAuctionService(auctions, bids)
        val adapter = TransactionalAuctionUseCases(
            tx,
            AuctionService(auctions, vickrey),
            vickrey,
            DutchAuctionService(auctions, DutchPriceCalculator()),
            AfterCommitPublisher(RecordingAuctionChangePublisher(), SimpleMeterRegistry()),
        )
        val seller = user()
        val now = Clock.System.now()

        val viaAdapter = storedVickrey(seller, commitEnd = now - 2.hours, revealEnd = now - 1.hours)
        adapter.settleVickreyAuction(viaAdapter.id)
        val adapterCalls = callSites.toList()
        callSites.clear()

        // The V0 scheduler path (service called without a transaction) is no longer possible: the locking
        // read requires one, so the auction lock can never be released early by autocommit.
        val withoutTransaction = storedVickrey(seller, commitEnd = now - 2.hours, revealEnd = now - 1.hours)
        shouldThrow<IllegalTransactionStateException> { vickrey.settleAuction(withoutTransaction.id) }

        adapterCalls shouldHaveSize 3
        adapterCalls.toSet() shouldHaveSize 1
        adapterCalls.first().shouldNotBeNull()
        auctionRepository.findById(viaAdapter.id)?.status shouldBe AuctionStatus.SETTLED
        auctionRepository.findById(withoutTransaction.id)?.status shouldBe AuctionStatus.COMMIT
    }

    @Test
    fun `an overtaken first commitment is retried once and refused when the stored bid was revealed after the deadline`() {
        val publisher = RecordingAuctionChangePublisher()
        val seller = user()
        val bidder = user()
        val now = Clock.System.now()
        val auction = storedVickrey(seller, commitEnd = now + 1.hours, revealEnd = now + 2.hours)
        val revealed = storedBid(auction.id, bidder, amount = 150_000, salt = "early", revealedAt = now + 1.hours + 1.minutes)
        // First attempt: its read saw no row and the deadline had not passed. Retry: the deadline has passed.
        val bids = StaleFirstReadBidRepository(bidRepository, staleReads = 1)
        val adapter = useCases(publisher, bids, ScriptedClock(now, now + 1.hours + 2.minutes))

        shouldThrow<InvalidAuctionStateException> {
            adapter.commitBid(auction.id, bidder, hash(200_000, "late"), 200_000)
        }

        bids.lockingReads.get() shouldBe 2
        val stored = bidRepository.findByAuctionIdAndBidderId(auction.id, bidder).shouldNotBeNull()
        stored.id shouldBe revealed.id
        stored.blindHash shouldBe revealed.blindHash
        stored.isRevealed shouldBe true
        stored.actualBid shouldBe 150_000L
        publisher.changes.shouldBeEmpty()
    }

    @Test
    fun `an overtaken first commitment is retried once and recommits during the commit phase`() {
        val publisher = RecordingAuctionChangePublisher()
        val seller = user()
        val bidder = user()
        val now = Clock.System.now()
        val auction = storedVickrey(seller, commitEnd = now + 1.hours, revealEnd = now + 2.hours)
        val earlier = storedBid(auction.id, bidder, amount = 150_000, salt = "early")
        val bids = StaleFirstReadBidRepository(bidRepository, staleReads = 1)

        val result = useCases(publisher, bids, Clock.System).commitBid(auction.id, bidder, hash(200_000, "late"), 200_000)

        bids.lockingReads.get() shouldBe 2
        result.id shouldBe earlier.id
        val stored = bidRepository.findByAuctionIdAndBidderId(auction.id, bidder).shouldNotBeNull()
        stored.id shouldBe earlier.id
        stored.blindHash shouldBe hash(200_000, "late")
        stored.lockupDeposit shouldBe 200_000L
        publisher.changes shouldBe listOf(AuctionChange(auction.id, AuctionChangeType.BID_COMMITTED))
    }

    @Test
    fun `an overtaken first commitment is retried at most once`() {
        val publisher = RecordingAuctionChangePublisher()
        val seller = user()
        val bidder = user()
        val now = Clock.System.now()
        val auction = storedVickrey(seller, commitEnd = now + 1.hours, revealEnd = now + 2.hours)
        val earlier = storedBid(auction.id, bidder, amount = 150_000, salt = "early")
        // Cannot happen with a real database (the retry sees the stored row); checks the retry is bounded.
        val bids = StaleFirstReadBidRepository(bidRepository, staleReads = Int.MAX_VALUE)

        shouldThrow<ConcurrentFirstCommitmentException> {
            useCases(publisher, bids, Clock.System).commitBid(auction.id, bidder, hash(200_000, "late"), 200_000)
        }

        bids.lockingReads.get() shouldBe 2
        bidRepository.findByAuctionIdAndBidderId(auction.id, bidder).shouldNotBeNull().blindHash shouldBe earlier.blindHash
        publisher.changes.shouldBeEmpty()
    }

    private fun useCases(publisher: AuctionChangePublisher) = TransactionalAuctionUseCases(
        tx, auctionService, vickreyAuctionService, dutchAuctionService, AfterCommitPublisher(publisher, SimpleMeterRegistry()),
    )

    /** An adapter whose Vickrey service uses [bids] and judges deadlines by [deadlineClock]. */
    private fun useCases(publisher: AuctionChangePublisher, bids: VickreyBidRepository, deadlineClock: Clock): TransactionalAuctionUseCases {
        val vickrey = VickreyAuctionService(auctionRepository, bids, deadlineClock)
        return TransactionalAuctionUseCases(
            tx,
            AuctionService(auctionRepository, vickrey),
            vickrey,
            DutchAuctionService(auctionRepository, DutchPriceCalculator()),
            AfterCommitPublisher(publisher, SimpleMeterRegistry()),
        )
    }

    /** Looks the auction up on another thread, so through another connection and transaction. */
    private fun isCommitted(auctionId: Uuid): Boolean =
        Executors.newSingleThreadExecutor().use { executor ->
            executor.submit<Boolean> { auctionRepository.findById(auctionId) != null }.get(10, TimeUnit.SECONDS)
        }

    private fun user(): Uuid {
        val id = Uuid.random()
        tx.executeWithoutResult {
            UserTable.insert {
                it[UserTable.id] = id
                it[username] = id.toString()
                it[passwordHash] = "test-hash"
                it[fullName] = "Use case test user"
                it[createdAt] = Clock.System.now()
            }
        }
        return id
    }

    private fun storedVickrey(sellerId: Uuid, commitEnd: kotlin.time.Instant, revealEnd: kotlin.time.Instant): VickreyAuction {
        val now = Clock.System.now()
        return VickreyAuction(
            id = Uuid.random(),
            sellerId = sellerId,
            title = "Stored Vickrey",
            status = AuctionStatus.COMMIT,
            startTime = commitEnd - 1.hours,
            endTime = revealEnd,
            version = 0L,
            createdAt = now,
            reservePrice = 100_000L,
            commitEndTime = commitEnd,
            revealEndTime = revealEnd,
        ).also { auctionRepository.save(it) }
    }

    /** Stores a committed bid, already revealed when [revealedAt] is given. */
    private fun storedBid(auctionId: Uuid, bidderId: Uuid, amount: Long, salt: String, revealedAt: Instant? = null): VickreyBid {
        val blindHash = hash(amount, salt)
        check(matchesBlindHash(blindHash, amount, salt))
        val bid = VickreyBid(
            id = Uuid.random(),
            auctionId = auctionId,
            bidderId = bidderId,
            blindHash = blindHash,
            lockupDeposit = amount,
            actualBid = revealedAt?.let { amount },
            isRevealed = revealedAt != null,
            createdAt = Clock.System.now() - 30.minutes,
            revealedAt = revealedAt,
        )
        bidRepository.upsert(bid)
        return bid
    }

    private fun hash(amount: Long, salt: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("${amount}_$salt".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/** Records, for each repository call, the Exposed transaction id active at the call site (null = none). */
private class TransactionTrackingAuctionRepository(
    private val delegate: AuctionRepository,
    private val callSites: MutableList<String?>,
) : AuctionRepository by delegate {
    override fun findById(id: Uuid) = delegate.findById(id).also { callSites += currentTransactionId() }
    override fun findByIdForUpdate(id: Uuid) = delegate.findByIdForUpdate(id).also { callSites += currentTransactionId() }
    override fun save(auction: example.kronyka.domain.model.Auction) {
        callSites += currentTransactionId()
        delegate.save(auction)
    }
}

private class TransactionTrackingBidRepository(
    private val delegate: VickreyBidRepository,
    private val callSites: MutableList<String?>,
) : VickreyBidRepository by delegate {
    override fun findAllRevealedBidsByAuctionId(auctionId: Uuid) =
        delegate.findAllRevealedBidsByAuctionId(auctionId).also { callSites += currentTransactionId() }
}

private fun currentTransactionId(): String? = TransactionManager.currentOrNull()?.transactionId

/**
 * Simulates a first commitment whose locking read ran before another commitment of the same bidder created
 * the bid row: the first [staleReads] locking reads take the lock as usual but report no row.
 */
private class StaleFirstReadBidRepository(
    private val delegate: VickreyBidRepository,
    private val staleReads: Int,
) : VickreyBidRepository by delegate {
    val lockingReads = AtomicInteger()

    override fun findByAuctionIdAndBidderIdForUpdate(auctionId: Uuid, bidderId: Uuid): VickreyBid? {
        val stored = delegate.findByAuctionIdAndBidderIdForUpdate(auctionId, bidderId)
        return if (lockingReads.incrementAndGet() <= staleReads) null else stored
    }
}

/** Returns the given instants in order, one per call, then keeps returning the last one. */
private class ScriptedClock(vararg instants: Instant) : Clock {
    private val remaining = ArrayDeque(instants.toList())

    override fun now(): Instant = if (remaining.size > 1) remaining.removeFirst() else remaining.first()
}
