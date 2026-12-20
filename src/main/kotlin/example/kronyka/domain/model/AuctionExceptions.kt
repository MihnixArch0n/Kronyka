package example.kronyka.domain.model

sealed class AuctionException(message: String? = null) : RuntimeException(message)

class AuctionCancellationException : AuctionException()

class AuctionNotFoundException : AuctionException()

class BidNotFoundException : AuctionException()

class InvalidAuctionStateException(message: String) : AuctionException(message)

class InvalidAuctionTypeException : AuctionException()

class InvalidDepositException : AuctionException()

class RevealMismatchException : AuctionException()

class UnauthorizedAuctionActionException : AuctionException()

class InvalidReservePriceException : AuctionException()

class InvalidAuctionTimeException : AuctionException()

class DutchPurchaseConflictException(
    message: String = "Dutch auction has already been purchased or modified"
) : AuctionException(message)

/**
 * A first commitment found no bid row, but another commitment of the same bidder created that row before
 * this one wrote it (the stored row is not the one this commitment created). The write must not stand:
 * throwing rolls it back, and the caller runs the commitment once more, which then locks the stored row and
 * judges the deadline again.
 *
 * Not an [AuctionException]: it never reaches the API, because the retry finds the stored row and so
 * cannot raise it again.
 */
class ConcurrentFirstCommitmentException :
    RuntimeException("Another commitment of this bidder created the bid row after this commitment read it")
