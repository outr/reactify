package reactify.reaction

import reactify.Priority

/**
  * Reaction may be considered similar to `Observer` or `Listener` in other libraries. A Reaction may be added to a
  * Reactive in order to react when a value is fired upon it.
  *
  * @tparam T the type received by this Reaction
  */
trait Reaction[T] extends Ordered[Reaction[T]] {
  /**
    * Invoked when a new value is received by the associated Reactive
    *
    * @param value the new value
    * @param previous the previous value, if one was defined
    * @return
    */
  def apply(value: T, previous: Option[T]): ReactionStatus

  /**
    * Priority of this Reaction in contrast to other Reactions attached to the same Reactive. A higher value represents
    * a higher position in reactions list. See Priority for pre-defined values.
    */
  def priority: Double = Priority.Normal

  // (as `priority.compare` did, `java.lang.Double.compare`'s order: -0.0 before 0.0, NaN after all and equal to NaN;
  // written out, without the boxed numbers the ordering made where nothing takes them away, Scala Native's)
  override def compare(that: Reaction[T]): Int = {
    val a = this.priority
    val b = that.priority
    if (a < b) -1
    else if (a > b) 1
    else if (a == b) {
      if (a != 0.0) 0
      else {
        val negativeA = 1.0 / a < 0.0
        val negativeB = 1.0 / b < 0.0
        if (negativeA == negativeB) 0 else if (negativeA) -1 else 1
      }
    }
    else if (a != a) (if (b != b) 0 else 1)
    else -1
  }
}

object Reaction {
  def apply[T](f: T => Unit, priority: Double = Priority.Normal): Reaction[T] = FunctionReaction[T](f, priority)

  def changes[T](f: (T, T) => Unit, priority: Double = Priority.Normal): Reaction[T] = {
    ChangeFunctionReaction[T](f, priority)
  }
}