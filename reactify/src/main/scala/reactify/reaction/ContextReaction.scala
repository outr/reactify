package reactify.reaction

import reactify.ReactionContext

/** `reaction`, run with `captured` current (`ReactionContext`): what was current as it was attached. Its priority is
  * `reaction`'s, and it is the same as another wrapping the same reaction with the same captured. */
final class ContextReaction[T](val reaction: Reaction[T], val context: ReactionContext, val captured: AnyRef)
  extends Reaction[T] {
  override def priority: Double = reaction.priority

  override def apply(value: T, previous: Option[T]): ReactionStatus = {
    val before = context.enter(captured)
    try reaction(value, previous)
    finally context.exit(before)
  }
}
