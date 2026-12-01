package reactify.reaction

/** What a `Reactions` keeps its reactions in, made with its first: all of it is read and written under the `Reactions`'s
  * lock. (Apart from it, so that a value's own reactions as something asks for them, `Reactions.OwnReactions`, which
  * keeps none, is as small as it was.) */
private[reactify] final class ReactionArray[T] {
  // Most values have a reaction or two, and keep them in an array in firing order (`items`, the first `count` of it). A
  // value that comes to have many (a theme's colour, one for each thing bound to it) moves them into an index
  // (`ReactionIndex`), where adding one and taking one out cost the same however many there are, and back to an array
  // once few are left.
  //
  // A fire reads `items` and `count` as they are (under this one's lock) and runs those, so a fire under way runs the
  // reactions it began with: a reaction added after the rest goes into the slot past `count`, which no fire reads, in
  // place (the array grows by half again as it fills); one put before others, or taken out, moves the others in place
  // where no fire has read the array (`shared`), and otherwise makes a new array, leaving the one a fire may be reading
  // as it was. The array was a list, and adding to its end copied the whole list.
  private[reactify] var items: Array[Reaction[T]] = null
  private[reactify] var count: Int = 0
  private[reactify] var index: ReactionIndex[T] = null
  // whether a fire has read `items` as they are (set by the fire, under the lock): changed other than at its end, they
  // are copied, and the copy is not
  private[reactify] var shared: Boolean = false
  // the list `list` hands out, made from the array where something asks for one, until the next change
  private var listed: List[Reaction[T]] = null

  /** The reactions, in firing order. */
  def list(): List[Reaction[T]] = {
    if (index != null) index()
    else {
      if (listed == null) {
        var l: List[Reaction[T]] = Nil
        var i = count - 1
        while (i >= 0) {
          l = items(i) :: l
          i -= 1
        }
        listed = l
      }
      listed
    }
  }

  /** Add `reaction`, unless the same one is here. */
  def add(reaction: Reaction[T]): Unit = {
    if (index != null) index += reaction
    else {
      // The reactions are kept sorted by priority and distinct, so the reaction goes where a stable sort of them with
      // it appended would put it (after every reaction that does not compare above it), unless the same one is already
      // there (`Reactions.same`).
      var i = 0
      while (i < count && !Reactions.same(items(i), reaction)) i += 1
      if (i == count) place(reaction)
    }
  }

  /** Add a reaction known not to be here already (a Val's own, on a value it has just come to depend on). */
  def append(reaction: Reaction[T]): Unit = {
    if (index != null) index.append(reaction)
    else place(reaction)
  }

  private def place(reaction: Reaction[T]): Unit = {
    val n = count
    if (n == 0 || items(n - 1).compare(reaction) <= 0) {
      // after the rest: into the slot past the last, which no fire reads
      if (items == null || n == items.length) {
        items = copied(n + 1, n, -1, null)
        shared = false
      }
      items(n) = reaction
    } else {
      // before the first that compares above it: those after moved up in place, or in a new array
      var at = 0
      while (at < n && items(at).compare(reaction) <= 0) at += 1
      if (shared || n == items.length) {
        items = copied(n + 1, n, at, reaction)
        shared = false
      } else {
        var i = n
        while (i > at) {
          items(i) = items(i - 1)
          i -= 1
        }
        items(at) = reaction
      }
    }
    count = n + 1
    listed = null
    if (count > Reactions.indexFrom) {
      val made = new ReactionIndex[T]
      var i = 0
      while (i < count) {
        made.append(items(i))
        i += 1
      }
      index = made
      items = null
      count = 0
    }
  }

  // A new array with room for `needed` (half as much again, at least 4), holding the first `n` of `items`, with `put`
  // at `at` where `at` is not -1 (those from `at` on moved up one).
  private def copied(needed: Int, n: Int, at: Int, put: Reaction[T]): Array[Reaction[T]] = {
    val room = if (needed < 4) 4 else needed + needed / 2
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
    if (at == n) a(j) = put
    a
  }

  /** Take `reaction` out: whether it was here. */
  def remove(reaction: Reaction[T]): Boolean = {
    if (index != null) {
      val removed = index -= reaction
      if (index.size < Reactions.indexTo) {
        val left = index()
        index = null
        items = null
        count = 0
        left.foreach(r => place(r))
      }
      removed
    } else {
      var found = 0
      var i = 0
      while (i < count) {
        if (items(i) eq reaction) found += 1
        i += 1
      }
      if (found == 0) false
      else {
        // the rest moved down over it in place, or, where a fire has read them, into a new array: the fire reads the
        // ones it began with
        val left = count - found
        val a = if (left == 0) null else if (!shared) items else new Array[Reaction[T]](if (left < 4) 4 else left + left / 2)
        var j = 0
        i = 0
        while (i < count) {
          val r = items(i)
          if (!(r eq reaction)) {
            a(j) = r
            j += 1
          }
          i += 1
        }
        if (a eq items) {
          while (j < count) {
            a(j) = null
            j += 1
          }
        }
        items = a
        shared = false
        count = left
        listed = null
        true
      }
    }
  }

  /** Take every reaction out. */
  def clear(): Unit = {
    if (index != null) index.clear()
    index = null
    items = null
    shared = false
    count = 0
    listed = null
  }

  /** How many reactions are left, as far as 2. (An index is never left with fewer than 8.) */
  def fewLeft: Int = {
    if (index != null) 2 else if (count > 2) 2 else count
  }

  /** The first reaction, where there is one: the one left where `fewLeft` is 1. */
  def first: Reaction[T] = {
    if (index != null) index().head else if (count == 0) null else items(0)
  }
}


