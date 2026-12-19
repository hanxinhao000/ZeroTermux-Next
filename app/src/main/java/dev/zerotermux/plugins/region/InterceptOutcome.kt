package dev.zerotermux.plugins.region

/**
 * How one link answered a call: hand it on, answer it, or stop it. Generic in the argument
 * type [A] and result type [R] so each region's executor keeps its own typed values, while
 * plugin programs send the same three outcomes over the wire.
 */
internal sealed interface InterceptOutcome<out A, out R> {
    /**
     * Hand the call to the rest of the chain and pass its result back unchanged. [args]
     * null keeps the arguments as the link received them; a value replaces them.
     */
    data class Proceed<out A>(val args: A? = null) : InterceptOutcome<A, Nothing>

    /**
     * Answer with [value]: a changed result when the link ran the rest of the chain first,
     * a replacement when it did not.
     */
    data class Return<out R>(val value: R) : InterceptOutcome<Nothing, R>

    /** Stop the call; the person sees the plugin's name with [reason]. */
    data class Cancel(val reason: String) : InterceptOutcome<Nothing, Nothing>
}

/**
 * The behavior this outcome uses, to check against the link's registration: an outcome
 * beyond it is a failed link, let through with its arguments unchanged. [ranRest] says
 * whether the link ran the rest of the chain before answering, which tells a changed
 * result from a replacement.
 */
internal fun InterceptOutcome<*, *>.behavior(ranRest: Boolean): RegionBehavior = when (this) {
    is InterceptOutcome.Proceed<*> -> if (args == null) RegionBehavior.Observe else RegionBehavior.ModifyArgs
    is InterceptOutcome.Return<*> -> if (ranRest) RegionBehavior.ModifyResult else RegionBehavior.Replace
    is InterceptOutcome.Cancel -> RegionBehavior.Cancel
}
