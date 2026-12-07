package reactify

import reactify.group.ValGroup
import reactify.reaction.{Reaction, ReactionStatus, Reactions}

import scala.util.{Failure, Success, Try}

class Val[T] protected() extends Reactive[T] with Stateful[T] {
  protected def this(f: => T) = {
    this()

    set(f)
  }

  /** What the value is worked out by: null for a value set as it is (`static`, `@=`), which has nothing to work out
    * (`evaluate` and a `Transaction` take the value itself), rather than a function giving it back kept for each. */
  protected var function: () => T = _

  // The state, kept as its parts rather than a `Try` made of them for each value: the value, where `heldFailure` is
  // null; what its function threw, otherwise (its value let go of); `Val.Unset` before it has either.
  private[reactify] var heldValue: T = _
  private[reactify] var heldFailure: AnyRef = Val.Unset

  // The value before its last change, where one is kept (a function reading its own value, evaluated again, reads it):
  // null where none is, as for most values, and `Val.NullPrevious` where it was null, rather than an `Option` of it.
  private[reactify] var heldPrevious: Any = _

  protected var _references: Set[Val[_]] = Set.empty

  /** The value's state: its value, what its function threw, or null before it has either. */
  protected def state: Try[T] = heldFailure match {
    case null => Success(heldValue)
    case f if f eq Val.Unset => null
    case f => Failure(f.asInstanceOf[Throwable])
  }
  protected def state_=(state: Try[T]): Unit = state match {
    case Success(t) =>
      heldValue = t
      heldFailure = null
    case Failure(t) =>
      heldValue = null.asInstanceOf[T]
      heldFailure = t
    case null =>
      heldValue = null.asInstanceOf[T]
      heldFailure = Val.Unset
  }

  /** The value before its last change, where one is kept. */
  protected def previous: Option[T] = heldPrevious match {
    case null => None
    case p => Some(Val.previousValue(p))
  }
  protected def previous_=(previous: Option[T]): Unit = heldPrevious = previous match {
    case Some(p) => Val.asPrevious(p)
    case _ => null
  }

  def references: Set[Val[_]] = _references

  // what it hears its dependencies change by, made when it first has one
  private lazy val reaction: Reaction[Any] = ReactionContext.dependent(this)

  protected def set(value: => T): Unit = Val.set(this, value)

  def option: Option[T] = heldFailure match {
    case null => Some(heldValue)
    case _ => None
  }
  def toTry: Try[T] = state

  def static(value: T): Unit = {
    function = null
    heldPrevious = Val.currentAsPrevious(this)
    heldValue = value
    heldFailure = null
    // A static value no longer depends on anything: stop listening
    _references.foreach(r => Reactions.remove(r.asInstanceOf[Val[Any]], reaction))
    _references = Set.empty
  }

  /**
    * Gets the current value from the current `State`
    */
  override def get: T = Val.get(this)

  /**
    * Group multiple Vals together
    */
  def &(that: Val[T]): Val[T] = and(that)

  /**
    * Group multiple Vals together
    */
  def and(that: Val[T]): Val[T] = ValGroup[T](List(this, that))

  def equality(t1: T, t2: T): Boolean = t1 == t2

  // from the state rather than `get`, which inside an evaluation would make this a dependency of it
  override protected def superseded(value: T): Boolean = heldFailure match {
    case null => !equality(heldValue, value)
    case _ => true
  }

  /**
    * Maps this Val to another type.
    */
  def map[R](f: T => R): Val[R] = Val(f(get))

  override def toString: String = s"Var($state)"
}

object Val {
  /** What a value with no state yet holds as its failure (`heldFailure`), its state being null: a read of it throws a
    * `MatchError`, made then. Not a `Throwable` itself: one made as the first value is (an app's start) is a stack
    * trace taken there, which on the web, with DevTools open (or Lighthouse, or any client of the DevTools protocol),
    * had the browser work out source positions for the whole script, about 0.3 s on a phone before the page showed. */
  private[reactify] val Unset: AnyRef = new Reactive.Marker

  /** What a value whose value before its last change was null holds as that (`heldPrevious`), null being none. */
  private[reactify] val NullPrevious: AnyRef = new Reactive.Marker

  /** `p`, as `heldPrevious` holds it. */
  private[reactify] def asPrevious(p: Any): Any = if (p == null) NullPrevious else p

  /** What `heldPrevious` holds, as the value it was. */
  private[reactify] def previousValue[T](held: Any): T = {
    if (held.asInstanceOf[AnyRef] eq NullPrevious) null.asInstanceOf[T] else held.asInstanceOf[T]
  }

  /** What `heldPrevious` holds (or `currentAsPrevious` gave), as an `Option` of the value it was: None for null. */
  private[reactify] def heldOption[T](held: Any): Option[T] = if (held == null) None else Some(previousValue[T](held))

  /** `v`'s value as its previous one, as `heldPrevious` holds it, or null where it has none (`v.option` was None). */
  private[reactify] def currentAsPrevious(v: Val[_]): Any = v.heldFailure match {
    case null => asPrevious(v.heldValue)
    case _ => null
  }

  /** What `v` is worked out by, for a `Transaction` to put back: its function, or for a value set as it is, one giving
    * that value. */
  private[reactify] def functionOf[T](v: Val[T]): () => T = {
    val f = v.function
    if (f != null) f
    else v.heldFailure match {
      case null =>
        val value = v.heldValue
        () => value
      case _ => null
    }
  }

  def set[T](v: Val[T], value: => T): Unit = setFunction(v, () => value)

  private[reactify] def setFunction[T](v: Val[T], f: () => T): Unit = {
    v.function = f
    evaluate(v, updating = false)
  }

  /** `v` set to a value already in hand, as `@=` sets one: what `evaluate` would come to for a function that reads
    * nothing and cannot throw, without its bookkeeping (no evaluation frame on the thread, no `Try`, no comparing of
    * dependencies), and with no function kept for it. A value that depended on others stops listening to them; an
    * unchanged one fires nothing. Setting a plain value is most of what a UI does, and on a television the bookkeeping
    * was a third of building a screen. */
  private[reactify] def setValue[T](v: Val[T], value: T): Unit = {
    v.function = null
    if (v._references.nonEmpty) {
      v._references.foreach(r => Reactions.remove(r.asInstanceOf[Val[Any]], v.reaction))
      v._references = Set.empty
    }
    v.heldFailure match {
      case null if value == v.heldValue => // Same value, ignore
      case _ => {
        v.heldPrevious = currentAsPrevious(v)
        v.heldValue = value
        v.heldFailure = null
        // (the value before as an Option only where a reaction that is not a value's own hears it)
        v.fireChange(value, null, v.heldPrevious)
        // heard: a value set plainly has no more use for the one before it (only a function that reads its own value does,
        // and the evaluation that makes one sets it again), and kept, it held what it was (a screen left, a component taken
        // apart) until the next change
        v.heldPrevious = null
      }
    }
  }

  /** `f`, with what it reads made no dependency of a value being worked out around it: for what a change sets going
    * rather than what the value is worked out from (a UI laying out the components a value's function made, which
    * read where each one sits, the value's function then run again as each one was put in its place, and again for
    * the ones made then). A value worked out inside `f` still depends on what it reads itself. */
  def untracked[T](f: => T): T = {
    val c = Reactive.propagations.get()
    val outer = c.evaluating
    if (outer == null) f
    else {
      c.evaluating = null
      try f
      finally c.evaluating = outer
    }
  }

  def apply[T](value: => T): Val[T] = {
    val v = new Val[T]
    v.set(value)
    v
  }

  /** Evaluate `v`'s function, and on a new value fire its reactions. Only the function's own exception becomes the
    * value's `Failure` (rethrown by the next read); an exception thrown by a reaction propagates to whoever set the
    * value, rather than marking a value that was evaluated correctly as failed. A value set as it is (no function) is
    * evaluated as its function was, reading nothing: to the value it has.
    *
    * What the function reads is noted in its frame (`Frame`, the first value read held in it), each value once, and
    * compared with what it read last time (`_references`) where it is: only where they differ is a set of them made. A
    * set grown a value at a time, compared by its equality, was most of what an evaluation cost, made at every one though
    * what it reads is nearly always what it read before. */
  def evaluate[T](v: Val[T], updating: Boolean): Unit = {
    val f = v.function
    var evaluated: T = null.asInstanceOf[T]
    var failed: Throwable = null
    if (f == null && (v.heldFailure match { case null => true; case _ => false })) {
      evaluated = v.heldValue
      // it reads nothing: what it read before is let go of
      if (v._references.nonEmpty) {
        v._references.foreach(r => Reactions.remove(r.asInstanceOf[Val[Any]], v.reaction))
        v._references = Set.empty
      }
    } else {
      val c = Reactive.propagations.get()
      val outer = c.evaluating
      val e = c.enterEvaluation(v, updating)
      try {
        evaluated = f()
      } catch {
        case t: Throwable => failed = t
      } finally {
        c.evaluating = outer
      }
      if (failed == null) follow(v, e)
    }

    failed match {
      case null => {
        v.heldFailure match {
          case null if evaluated == v.heldValue => // Same value, ignore
          case _ => {
            v.heldPrevious = currentAsPrevious(v)
            v.heldValue = evaluated
            v.heldFailure = null
            v.fireChange(evaluated, null, v.heldPrevious)
          }
        }
      }
      case t => {
        v.heldPrevious = currentAsPrevious(v)
        v.heldValue = null.asInstanceOf[T]
        v.heldFailure = t
      }
    }
  }

  /** `v` made to depend on what its evaluation `e` read, where that is not what it depended on: detached from the
    * dropped, attached to the new, and they remembered. Nothing is made where they are the same. */
  private def follow(v: Val[_], e: Frame): Unit = {
    val before = v._references
    val n = e.count
    var same = before.size == n
    var i = 0
    while (same && i < n) {
      same = before.contains(e.readAt(i))
      i += 1
    }
    if (!same) {
      var references: Set[Val[_]] = Set.empty
      i = 0
      while (i < n) {
        references += e.readAt(i)
        i += 1
      }
      if (!sameReferences(before, references)) {
        val removed = before.diff(references)
        val added = references.diff(before)
        removed.foreach(r => Reactions.remove(r.asInstanceOf[Val[Any]], v.reaction))
        added.foreach(r => Reactions.append(r.asInstanceOf[Val[Any]], v.reaction))
        v._references = references
      }
    }
  }

  /** The same dependencies as last time? Checks the common cases — the same set, or one dependency that is the same
    * instance — before full set equality. */
  private def sameReferences(previous: Set[Val[_]], current: Set[Val[_]]): Boolean =
    (previous eq current) ||
      (previous.size == 1 && current.size == 1 && (previous.head eq current.head)) ||
      previous == current

  def get[T](v: Val[T]): T = {
    val e = Reactive.propagations.get().evaluating
    // a function reading its own value, evaluated again for a change to what it reads, reads the value before its own last
    // change; one with none kept (the value was last set plainly, or never changed) reads what it is
    if (e != null && (e.v eq v) && e.updating && v.heldPrevious != null) {
      previousValue[T](v.heldPrevious)
    } else {
      if (e != null && !(e.v eq v)) {
        e.read(v)
      }
      v.heldFailure match {
        case null => v.heldValue
        case u if u eq Unset => throw new MatchError(null)
        case t => throw t.asInstanceOf[Throwable]
      }
    }
  }

  /** What a value hears the values it is worked out from change by: it works itself out again. It reads nothing of
    * the change, so a fire gives it no value before (`Reactive.propagate`). */
  private[reactify] class Dependent(v: Val[_]) extends Reaction[Any] {
    override def apply(value: Any, previous: Option[Any]): ReactionStatus = {
      Val.evaluate(v, updating = true)
      ReactionStatus.Continue
    }
  }

  /** A `Dependent` that works its value out again with what was current as it was made (`ReactionContext`): what was
    * current as the value was first worked out from others. */
  private[reactify] final class ContextDependent(v: Val[_], context: ReactionContext, captured: AnyRef)
    extends Dependent(v) {
    override def apply(value: Any, previous: Option[Any]): ReactionStatus = {
      val before = context.enter(captured)
      try super.apply(value, previous)
      finally context.exit(before)
    }
  }

  /** An evaluation under way (`evaluate`, which keeps the one it is nested in): the value, whether it is worked out
    * again for a change, and what it has read, each once, in the order first read: the first itself (`first`; most
    * values read one), the rest in `reads`, made at the second read. Past `Val.Scanned` values read, an open table of
    * them by identity (`table`) tells a value read before at once. Made for each evaluation
    * (`Reactive.Propagations.enterEvaluation`). */
  private[reactify] final class Frame(val v: Val[_], updates: Boolean) {
    private var first: Val[_] = null
    private var reads: Array[Val[_]] = null
    // how many values it has read, `first` among them, and whether it is worked out again for a change
    // (`Val.Updating`): one field for both, so that a frame is four references and a number
    private var counted: Int = if (updates) Val.Updating else 0
    private var table: Array[Val[_]] = null

    def updating: Boolean = (counted & Val.Updating) != 0
    def count: Int = counted & (Val.Updating - 1)

    /** The `i`th value read, the first 0. */
    def readAt(i: Int): Val[_] = if (i == 0) first else reads(i - 1)

    /** `r` read: noted, unless it was already. */
    def read(r: Val[_]): Unit = {
      if (count == 0) {
        first = r
        counted += 1
      } else if (table == null) {
        var seen = first eq r
        var i = 0
        while (!seen && i < count - 1) {
          seen = reads(i) eq r
          i += 1
        }
        if (!seen) {
          add(r)
          if (count > Val.Scanned) tabled()
        }
      } else if (put(r)) {
        add(r)
      }
    }

    private def add(r: Val[_]): Unit = {
      val n = count - 1
      if (reads == null) reads = new Array[Val[_]](4)
      else if (n == reads.length) {
        val more = new Array[Val[_]](n * 2)
        var i = 0
        while (i < n) {
          more(i) = reads(i)
          i += 1
        }
        reads = more
      }
      reads(n) = r
      counted += 1
    }

    // the table made, of what has been read
    private def tabled(): Unit = {
      table = new Array[Val[_]](64)
      var i = 0
      while (i < count) {
        put(readAt(i))
        i += 1
      }
    }

    // `r` put in the table: whether it was not there (the table kept at most half full)
    private def put(r: Val[_]): Boolean = {
      if ((count + 1) * 2 > table.length) {
        val old = table
        table = new Array[Val[_]](old.length * 2)
        var i = 0
        while (i < old.length) {
          if (old(i) != null) put(old(i))
          i += 1
        }
      }
      val mask = table.length - 1
      var at = System.identityHashCode(r) & mask
      while (table(at) != null && !(table(at) eq r)) at = (at + 1) & mask
      if (table(at) == null) {
        table(at) = r
        true
      } else {
        false
      }
    }
  }

  /** How many values read a frame looks through to tell one read before, before it keeps a table of them. */
  private[reactify] val Scanned: Int = 8

  // the bit of a frame's count saying it is worked out again for a change: low enough to stay a small integer to V8
  private[reactify] val Updating: Int = 1 << 20

  /** What an evaluation under way was, before `Frame`: no longer made, kept for code compiled against it. */
  class Evaluating(val v: Val[_], val updating: Boolean, var references: Set[Val[_]] = Set.empty)
}
