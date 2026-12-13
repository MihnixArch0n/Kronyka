# ADR-005 · Cache immutable auction inputs and optional terminal details

Implemented locally against [B06 v0.2](../02-reliability/NOTIFICATION-CONTRACT.md).
Release review is pending.

## Context and decision

Repeated public price reads share five immutable inputs. Store start price, floor price,
step decrement, step interval and start time under
`<namespace>:dutch-price-params:v1:<auction_id>`. Use separate namespaces across
deployments and after a database reset. Recompute price for each request using the
domain calculator. A price step and a Vickrey phase boundary need no event.
The dedicated `AuctionReads` service handles all three public queries. Keep live details,
visibility, filtered pages, counts, writes and settlement in PostgreSQL.
Exclude credentials, salts, hidden bids, negative lookups and caller-specific data.

Expiry is 540–600 seconds by default with jitter for load spreading. This is a retention
policy for immutable terms. A mutable view would need its own maximum age from read
start, capped by its next phase boundary. No mutable view is enabled.

The terminal flag additionally enables `<namespace>:terminal-detail:v1:<auction_id>`.
Only a committed SOLD Dutch row or SETTLED Vickrey row qualifies. V2 disallows
cancellation, another sale or a new commitment after these results. Its settlement
worker returns a no-op for an already settled auction. The stored projection contains
only public source fields. The DTO resolves status when responding and obtains the
Vickrey count separately. CANCELLED and EXPIRED always use PostgreSQL. Default
this extra lookup off until terminal-key reuse pays for probing every active detail.
Any client-specific representation would need separate access control and keys.

## B06 after-commit matrix

The publishing process calls `AuctionCacheInvalidator` with only `auctionId` and
`changeType`. No revision is available. Delivery is synchronous after commit, at most
once, without retries. Rollback, refusal and no-op emit nothing. Every event preserves
immutable price terms. DEL below operates on the optional shared terminal key.

| Change | Redis action | Rule |
|---|---|---|
| AUCTION_CREATED | None | No lists or negative lookups cached. |
| AUCTION_CANCELLED | DEL | Keep cancelled detail in PostgreSQL. |
| BID_COMMITTED | None | Read the current count from DB, including after recommit. |
| BID_REVEALED | None | No private bid values or live detail in Redis. |
| DUTCH_PURCHASED | DEL | Refill from a committed SOLD row. |
| VICKREY_SETTLED | DEL | Refill from a committed SETTLED row, including no winner. |

There is zero additional cache staleness for mutable fields. A read overlapping a
commit may return its earlier database snapshot. It cannot retain that live value
in Redis. An in-flight transaction bypasses both caches. Loss of a notification
cannot restore a previous active state. A delayed or duplicate DEL may discard
a valid refill. A delivery failure increments `kronyka.auction.change.publish.failures`
without reversing the purchase. There is no process-local copy. Change the namespace
after restoring a database or changing immutable fields or serialization.

## Alternatives and consequences

Caching full responses would freeze price steps. A TTL alone permits stale fills and a
delete alone can race a reader. For future mutable entries, advance a shared generation
and delete atomically after commit. Publish a load only if its observed generation still
matches, with remaining TTL measured from load start. Duplicates and delayed events
can evict again. Lost events require bounded expiry. B06 has no guaranteed monotonic
revision. The test model uses ten logical ticks only to demonstrate these properties.

On a cold key one local leader rechecks Redis. Bound waiters, wait time and concurrent
origin loads to protect the pool. Redis failure falls back within the same cap, then
returns 503/2013 on exhaustion. Monitor cache errors, coalescing, fallback, rejection,
hit/miss and DB loads. Skip the write after a failed cache read. Each adapter has
at most half the Hikari pool in concurrent loaders (minimum one, two in the overlay).
The terminal adapter has a bounded 200 ms wait, 32 waiting followers per JVM and
503/2014 on saturation. A price key has up to 32 followers per JVM. A waiter can
fall back only within the price load limit. A warm terminal lookup bypasses the
waiter queue even while another local request is loading that key. On a miss,
only the leader rechecks Redis. Followers can reuse a SOLD or SETTLED result
directly. Otherwise each takes a fresh database snapshot under the same load
limit. A Redis read failure skips the recheck and write. The two limits are separate.
With a five-connection pool they leave one connection outside these two limits.
Ordinary uncached reads and writes still compete for the shared pool.

The 100 ms Redis socket and pool waits apply to individual operations. They
do not bound total HTTP latency. The 540–600 s retention window keeps the small
hot set across repeated reads with staggered expiry. It has no role in phase
correctness and remains tunable pending representative traffic. Monitor Redis
`expired_keys` and `evicted_keys` separately from explicit invalidations.

See [cache measurements](../../DUTCH_PRICE_CACHE.md) and [verification](../03-scalability/QA.md).
