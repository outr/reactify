package reactify.reaction

import reactify.Reactive

/**
  * Reactions represents a list of Reaction instances specifically associated with a Reactive
  */
class Reactions[T] {
  // Most values have a reaction or two, and keep them in an array in firing order (`items`, the first `count` of it),
  // as long as they are and grown by half again as more come. A value that comes to have many (a theme's colour, one
  // for each thing bound to it) moves them into an index (`ReactionIndex`), where adding one and taking one out cost
  // the same however many there are, and back to an array once few are left.
  //
  // A fire reads `items` and `count` as they are (under this one's lock) and runs those, so a fire under way runs the
  // reactions it began with: a reaction added after the rest goes into the slot past `count`, which no fire reads, in
  // place; one put before others, or taken out, moves the others in place where no fire has read the array since it
  // was made (`shared`), and otherwise makes a new array, leaving the one a fire may be reading as it was. The array was
  // a list, and adding to its end copied the whole list. What it keeps is no more than the list's cells were.
  private[reactify] var items: Array[Reaction[T]] = null
  // how many of `items` are reactions, and whether a fire has read them (`Reactions.Shared`), in one number
  private var counted: Int = 0
  private[reactify] var index: ReactionIndex[T] = null

  private[reactify] def count: Int = counted & Reactions.Counted
  private def shared: Boolean = (counted & Reactions.Shared) != 0
  private def counts(n: Int, read: Boolean): Unit = counted = if (read) n | Reactions.Shared else n

  /** The first `count` of `items`, for a fire to run, the array marked as read. Under this one's lock. */
  private[reactify] def read(): Unit = counted = counted | Reactions.Shared

  /**
    * Return all Reactions associated with this Reactive
    */
  def apply(): List[Reaction[T]] = synchronized {
    if (index != null) index()
    else {
      var l: List[Reaction[T]] = Nil
      var i = count - 1
      while (i >= 0) {
        l = items(i) :: l
        i -= 1
      }
      l
    }
  }

  /**
    * Add a Reaction
    */
  def +=(reaction: Reaction[T]): Reaction[T] = synchronized {
    if (index != null) index += reaction
    else {
      // The reactions are kept sorted by priority and distinct, so the reaction goes where a stable sort of them with
      // it appended would put it (after every reaction that does not compare above it), unless the same one is already
      // there (`Reactions.same`).
      val n = count
      var i = 0
      while (i < n && !Reactions.same(items(i), reaction)) i += 1
      if (i == n) place(reaction)
    }
    reaction
  }

  /** Add a reaction known not to be here already (a Val's own, on a value it has just come to depend on). */
  private[reactify] def append(reaction: Reaction[T]): Unit = synchronized {
    if (index != null) index.append(reaction)
    else place(reaction)
  }

  private def place(reaction: Reaction[T]): Unit = {
    val n = count
    if (n == 0 || items(n - 1).compare(reaction) <= 0) {
      // after the rest: into the slot past the last, which no fire reads
      if (items == null || n == items.length) {
        items = copied(n, -1, null)
        counts(n, read = false)
      }
      items(n) = reaction
    } else {
      // before the first that compares above it: those after moved up in place, or in a new array
      var at = 0
      while (at < n && items(at).compare(reaction) <= 0) at += 1
      if (shared || n == items.length) {
        items = copied(n, at, reaction)
        counts(n, read = false)
      } else {
        var i = n
        while (i > at) {
          items(i) = items(i - 1)
          i -= 1
        }
        items(at) = reaction
      }
    }
    counts(n + 1, shared)
    if (n + 1 > Reactions.indexFrom) {
      val made = new ReactionIndex[T]
      var i = 0
      while (i <= n) {
        made.append(items(i))
        i += 1
      }
      index = made
      items = null
      counts(0, read = false)
    }
  }

  // A new array with room for one more than `n` (as many as it holds now and half again, at least 2), holding the first
  // `n` of `items`, with `put` at `at` where `at` is not -1 (those from `at` on moved up one).
  private def copied(n: Int, at: Int, put: Reaction[T]): Array[Reaction[T]] = {
    val room = if (n < 2) 2 else n + 1 + n / 2
    val a = new Array[Reaction[T]](room)
    var i = 0
    var j = 0
    while (i < n) {
      if (i == at) {
        a(j) = put
        j += 1
      }
      a(j) = items(i)
      i += 1
      j += 1
    }
    a
  }

  /**
    * Remove a Reaction
    */
  def -=(reaction: Reaction[T]): Boolean = synchronized {
    if (index != null) {
      val removed = index -= reaction
      if (index.size < Reactions.indexTo) {
        val left = index()
        index = null
        items = null
        counts(0, read = false)
        left.foreach(r => place(r))
      }
      removed
    } else {
      val n = count
      var found = 0
      var i = 0
      while (i < n) {
        if (items(i) eq reaction) found += 1
        i += 1
      }
      if (found == 0) false
      else {
        // the rest moved down over it in place, or, where a fire has read them, into a new array as long as they are:
        // the fire reads the ones it began with
        val left = n - found
        val a = if (left == 0) null else if (!shared) items else new Array[Reaction[T]](left)
        var j = 0
        i = 0
        while (i < n) {
          val r = items(i)
          if (!(r eq reaction)) {
            a(j) = r
            j += 1
          }
          i += 1
        }
        if (a eq items) {
          while (j < n) {
            a(j) = null
            j += 1
          }
        }
        items = a
        counts(left, read = false)
        true
      }
    }
  }

  /**
    * Remove all Reactions
    */
  def clear(): Unit = synchronized {
    if (index != null) index.clear()
    index = null
    items = null
    counts(0, read = false)
  }

  /** How many reactions are left, as far as 2: what a value holding these as its own (`Reactive.heldReactions`) asks
    * as one is taken out, to hold the one left as it is, or none. (An index is never left with fewer than 8.) */
  private[reaction] def fewLeft: Int = synchronized {
    if (index != null) 2 else if (count > 2) 2 else count
  }

  /** The first reaction, where there is one: the one left where `fewLeft` is 1. */
  private[reaction] def first: Reaction[T] = synchronized {
    if (index != null) index().head else if (count == 0) null else items(0)
  }
}

object Reactions {
  /** A value's own reactions (`Reactive.reactions`, where it is not overridden), kept on the value itself
    * (`Reactive.heldReactions`) rather than here: what a value with one reaction or none keeps is the reaction or
    * nothing, where it was a `Reactions` and a list cell for each, and this, made where something asks for them, is let
    * go of as soon as it has been used. A value with more holds a `Reactions` of them, which this hands each change on to;
    * one taken back to one or none holds that again. */
  final class OwnReactions[T](val owner: Reactive[T]) extends Reactions[T] {
    override def apply(): List[Reaction[T]] = owner.heldReactions match {
      case one: Reaction[T @unchecked] => one :: Nil
      case many: Reactions[T @unchecked] => many()
      case _ => Nil
    }

    override def +=(reaction: Reaction[T]): Reaction[T] = {
      hold(owner, reaction, known = false)
      reaction
    }

    override private[reactify] def append(reaction: Reaction[T]): Unit = hold(owner, reaction, known = true)

    override def -=(reaction: Reaction[T]): Boolean = release(owner, reaction)

    override def clear(): Unit = Reactions.synchronized {
      owner.heldReactions match {
        case many: Reactions[_] => many.clear()
        case _ => // nothing else to let go of
      }
      owner.heldReactions = Reactive.Unheard
    }
  }

  /** `reaction` added to `owner`'s reactions (`reactions += reaction`), without a `Reactions` made for it where `owner`
    * holds its own. */
  private[reactify] def add[T](owner: Reactive[T], reaction: Reaction[T]): Reaction[T] = {
    if (owner.heldReactions == null) owner.reactions += reaction
    else {
      hold(owner, reaction, known = false)
      reaction
    }
  }

  /** `reaction`, known not to be there already, added to `owner`'s reactions (`reactions.append`). */
  private[reactify] def append[T](owner: Reactive[T], reaction: Reaction[T]): Unit = {
    if (owner.heldReactions == null) owner.reactions.append(reaction)
    else hold(owner, reaction, known = true)
  }

  /** `reaction` taken out of `owner`'s reactions (`reactions -= reaction`). */
  private[reactify] def remove[T](owner: Reactive[T], reaction: Reaction[T]): Boolean = {
    if (owner.heldReactions == null) owner.reactions -= reaction
    else release(owner, reaction)
  }

  /** `owner`, found to keep its own reactions and to have none, known to have none. */
  private[reactify] def unheard(owner: Reactive[_]): Unit = synchronized {
    if (owner.heldReactions == null) owner.heldReactions = Reactive.Unheard
  }

  // Adding and taking out are as a `Reactions` of the value's own did: the same reaction (`same`) is not added twice
  // (unless it is known not to be there), the reactions are kept in priority order, first come first within one, and a
  // reaction is taken out by identity. The value's hold changes under this one lock; a fire reads it as it is.
  private def hold[T](owner: Reactive[T], reaction: Reaction[T], known: Boolean): Unit = synchronized {
    owner.heldReactions match {
      case one: Reaction[T @unchecked] =>
        if (known || !same(one, reaction)) {
          val many = new Reactions[T]
          many.append(one)
          if (known) many.append(reaction) else many += reaction
          owner.heldReactions = many
        }
      case many: Reactions[T @unchecked] => if (known) many.append(reaction) else many += reaction
      case _ => owner.heldReactions = reaction
    }
  }

  private def release[T](owner: Reactive[T], reaction: Reaction[T]): Boolean = synchronized {
    owner.heldReactions match {
      case one: Reaction[_] =>
        if (one eq reaction) {
          owner.heldReactions = Reactive.Unheard
          true
        } else {
          false
        }
      case many: Reactions[T @unchecked] =>
        val removed = many -= reaction
        if (removed) {
          val left = many.fewLeft
          if (left == 0) owner.heldReactions = Reactive.Unheard
          else if (left == 1) owner.heldReactions = many.first
        }
        removed
      case _ => false
    }
  }

  /** How many reactions a value keeps as a plain list before it indexes them, and how few it goes back to one at. */
  private[reaction] val indexFrom: Int = 32
  private[reaction] val indexTo: Int = 8

  // in `Reactions.counted`: the count (never past `indexFrom`), and the bit saying a fire has read the array: low
  // enough that the number stays a small integer to a JavaScript engine (V8's are 31 bits), which keeps it in the object
  // rather than in a number of its own made at every write
  private[reaction] val Shared: Int = 1 << 16
  private[reaction] val Counted: Int = Shared - 1

  /** What a reaction is equal to others by, as a number: its function for the function reactions `attach` and `changes`
    * make (two of them are equal when their functions are), and the reaction itself for anything else. Equal reactions
    * have the same key, and most of those that are not have different ones. */
  private[reaction] def keyOf(reaction: Reaction[_]): Int = reaction match {
    case r: FunctionReaction[_] => System.identityHashCode(r.f)
    case r: ChangeFunctionReaction[_] => System.identityHashCode(r.f)
    case r => System.identityHashCode(r)
  }

  /** Whether two reactions are the same, as a list holds each once: the very same reaction, or two function reactions
    * (what `attach` and `changes` make) of the same kind, the same function and the same priority, which is what their
    * equality came to (a function is equal only to itself). Asked of each reaction already there whenever one is added,
    * so it compares by identity and fields rather than by `==`, a case class's whole equality, which on a platform that
    * emulates it (a Roku) was most of what adding a reaction cost. Any other reaction is the same only as itself, as the
    * index (`keyOf`) already took it. */
  private[reaction] def same(a: Reaction[_], b: Reaction[_]): Boolean = if (a eq b) true else a match {
    case x: ContextReaction[_] => b match {
      case y: ContextReaction[_] => (x.captured eq y.captured) && same(x.reaction, y.reaction)
      case _ => false
    }
    case x: FunctionReaction[_] => b match {
      case y: FunctionReaction[_] => (x.f eq y.f) && x.priority == y.priority
      case _ => false
    }
    case x: ChangeFunctionReaction[_] => b match {
      case y: ChangeFunctionReaction[_] => (x.f eq y.f) && x.priority == y.priority
      case _ => false
    }
    case _ => false
  }

  private[reaction] def slot(key: Int, size: Int): Int = {
    val m = key % size
    if (m < 0) m + size else m
  }

  private[reaction] def emptyBuckets[T](size: Int): Array[List[ReactionEntry[T]]] = {
    val b = new Array[List[ReactionEntry[T]]](size)
    var i = 0
    while (i < size) {
      b(i) = Nil
      i += 1
    }
    b
  }
}
