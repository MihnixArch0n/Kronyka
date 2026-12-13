package example.kronyka.integration.postgres

import example.kronyka.domain.model.VickreyBid
import example.kronyka.integration.postgres.support.Pause
import example.kronyka.integration.postgres.support.PostgresRaceTest
import example.kronyka.integration.postgres.support.PostgresRaceTestBase
import example.kronyka.integration.postgres.support.Race
import example.kronyka.integration.postgres.support.RaceEvidence
import example.kronyka.integration.postgres.support.RaceFixtures.Companion.blindHash
import example.kronyka.integration.postgres.support.describe
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.RepeatedTest
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Invariant (B02): a first commitment that passed the deadline check but writes after the deadline must not
 * overwrite a bid that another commitment of the same bidder created and revealed in the meantime; that
 * late commitment and the reveal cannot both be accepted.
 *
 * A first commitment finds no bid row, so its row lock locks nothing. This test pauses it after every
 * check, right before the write, which [VickreyRecommitRevealRaceTest] (pause before the deadline check,
 * bid row already stored) does not reach. Reported in the team lead's review of PR #2.
 *
 * Uses the real clock: the commit window closes 1.5 s after setup, while the late commitment is paused.
 */
@PostgresRaceTest
class VickreyFirstCommitRevealRaceTest : PostgresRaceTestBase() {

    @RepeatedTest(value = 3, name = RepeatedTest.LONG_DISPLAY_NAME)
    fun `reveal lands while a first commitment that passed the deadline check is paused before its write`() {
        val seller = fixtures.user()
        val bidder = fixtures.user()
        val now = dbNow()
        val commitEnd = now + 1500.milliseconds
        val auction = fixtures.vickreyAuction(seller, commitEndTime = commitEnd, revealEndTime = now + 10.minutes)

        val lateCommitPath = newPath()
        val commitPath = newPath()
        val revealPath = newPath()
        val pause = Pause("first commitment after its checks, before its write")
        lateCommitPath.hooks.beforeBidWrite = pause::hold

        var earlyCommit: Result<VickreyBid>? = null
        val outcome = Race.interleave(
            first = { lateCommitPath.commitBid(auction.id, bidder, blindHash(2_000_000, "late"), 2_000_000) },
            pause = pause,
            beforeSecond = {
                earlyCommit = runCatching { commitPath.commitBid(auction.id, bidder, blindHash(1_000_000, "early"), 1_000_000) }
                waitUntilDatabasePasses(commitEnd)
            },
            second = { revealPath.revealBid(auction.id, bidder, actualBid = 1_000_000, secretSalt = "early") },
        )

        val rows = fixtures.bidsOf(auction.id)
        val persisted = rows.singleOrNull()
        RaceEvidence.record(
            "first-commit-vs-reveal",
            "lateCommit=${outcome.first.describe()}",
            "earlyCommit=${earlyCommit?.describe()}",
            "reveal=${outcome.second.describe()}",
            "revealWaited=${outcome.secondWaitedForFirst}",
            "rows=${rows.size}",
            "final.revealed=${persisted?.isRevealed}",
            "final.actualBid=${persisted?.actualBid}",
            "final.hashIsEarlyCommitment=${persisted?.blindHash == blindHash(1_000_000, "early")}",
        )

        withClue("setup: the early commitment must be accepted before the deadline") {
            earlyCommit?.isSuccess shouldBe true
        }
        rows shouldHaveSize 1
        assertSoftly {
            withClue("a commitment written after the deadline and a reveal after the deadline must not both be accepted") {
                (outcome.first.isSuccess && outcome.second.isSuccess) shouldBe false
            }
            if (outcome.second.isSuccess) {
                withClue("an accepted reveal must remain persisted") {
                    persisted?.isRevealed shouldBe true
                    persisted?.actualBid shouldBe 1_000_000L
                    persisted?.blindHash shouldBe blindHash(1_000_000, "early")
                }
            }
        }
    }
}
