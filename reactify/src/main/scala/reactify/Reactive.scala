package reactify

import reactify.reaction.{Reaction, ReactionStatus, Reactions}

import scala.concurrent.{Future, Promise}

/**
  * Reactive is the core trait for Reactify. The basic premise is that a Reactive represents an instance that can attach
  * Reactions and fire `T` and are received by those Reactions.
  *
  * @tparam T the type of value this Reactive receives
  */
trait Reactive[T] {
  /**
   * If true, events that are fired are synchronized to avoid concurrent invocations. Defaults to false.
   */
  protected def synchronize: Boolean = false

  /** Whether `value`, fired a while ago, is no longer this one's: a value that has moved on since. A channel's every
    * event counts, so a channel never says so. */
  protected def superseded(value: T): Boolean = false

  /**
    * If the current thread is reacting to a value currently, status represents the status of the reaction. This can be
    * set to ReactionStatus.Stop in order to stop propagation. This can also be achieved via stopPropagation().
    */
  def status: Option[ReactionStatus] = {
    val p = Reactive.propagationOf(this, Reactive.propagations.get())
    if (p == null || p.status == null) None else Some(p.status)
  }
  def status_=(status: ReactionStatus): Unit = {
    val p = Reactive.propagationOf(this, Reactive.propagations.get())
    assert(p != null && p.status != null, "Cannot set the status without an active reaction on this thread")
    p.status = status
  }

  /**
    * Shortcut functionality to call `status = ReactionStatus.Stop`
    */
  def stopPropagation(): Unit = status = ReactionStatus.Stop

  /** This one's own reactions, kept here rather than in a `Reactions` of its own: null where none has been asked for or
    * added yet, the reaction itself where it has one (most values have one or none), a `Reactions` where it has more,
    * and `Reactive.Unheard` where it is known to have none of its own. A `Reactions` for each value, and a list cell for
    * its one reaction, were most of what a value with a reaction cost, and one was made for every value fired with none.
    * Written only by `Reactions` (through `Reactions.OwnReactions`, what `reactions` is where it is not overridden). */
  @volatile private[reactify] var heldReactions: AnyRef = null

  /**
    * Reactions currently associated with this Reactive
    */
  def reactions: Reactions[T] = new Reactions.OwnReactions[T](this)

  /**
    * Convenience method to create a Reaction to attach to this Reactive
    *
    * @param f the function reaction
    * @param priority the priority in comparison to other reactions (Defaults to Priority.Normal)
    * @return created Reaction[T]
    */
  def attach(f: T => Unit, priority: Double = Priority.Normal): Reaction[T] = {
    Reactions.add(this, Reaction[T](f, priority))
  }

  /**
    * Convenience method to create a Reaction to monitor changes to this Reactive
    *
    * @param f the function reaction to receive changes
    * @param priority the priority in comparison to other reactions (Defaults to Priority.Normal)
    * @return created Reaction[T]
    */
  def changes(f: (T, T) => Unit, priority: Double = Priority.Normal): Reaction[T] = {
    Reactions.add(this, Reaction.changes[T](f, priority))
  }

  /**
    * Convenience method to create a Reaction to monitor changes to this Reactive when you don't care about the actual
    * value.
    *
    * @param f the function reaction to invoke in reaction to a value received
    * @param priority the priority in comparison to other reactions (Defaults to Priority.Normal)
    * @return created Reaction[T]
    */
  def on(f: => Unit, priority: Double = Priority.Normal): Reaction[T] = {
    attach(_ => f, priority)
  }

  /**
    * Convenience method to create a Reaction to monitor a single reaction based on an optional condition.
    *
    * @param f the function reaction
    * @param condition optional condition that must be true for this to fire (Defaults to accept anything)
    * @param priority the priority in comparison to other reactions (Defaults to Priority.Normal)
    * @return created Reaction[T]
    */
  def once(f: T => Unit, condition: T => Boolean = _ => true, priority: Double = Priority.Normal): Reaction[T] = {
    var reaction: Reaction[T] = null
    val function = (t: T) => if (condition(t)) {
      Reactions.remove(this, reaction)
      f(t)
    }
    reaction = Reaction[T](function, priority)
    Reactions.add(this, reaction)
    reaction
  }

  /**
    * Convenience method to create a `Future[T]` that will complete upon the next reaction that meets to supplied
    * condition.
    *
    * @param condition optional condition that must be true for this to fire (Defaults to accept anything)
    * @return Future[T]
    */
  def future(condition: T => Boolean = _ => true): Future[T] = {
    val promise = Promise[T]
    once(promise.success, condition)
    promise.future
  }
  /**
    * Fires the value to the Reactions
    */
  protected def fire(value: T, previous: Option[T], reactions: List[Reaction[T]] = this.reactions()): ReactionStatus = {
    val sync = synchronize
    val c = Reactive.propagations.get()
    if (reactions.isEmpty && !sync && (c.innermost == null || Reactive.propagationOf(this, c) == null)) {
      // No reactions and no propagation of this value in progress on this thread: the full path would begin and end a
      // propagation without effect. (A fire nested in an active one must still take it: its end ends the outer one.)
      ReactionStatus.Continue
    } else if (sync) {
      synchronized(propagate(value, previous, null, null, null, 0, reactions, c))
    } else {
      // A change that runs through a long chain of values nests a fire per link, and a small device stack (a Roku's is
      // about 120 frames) overruns a dozen links into a layout. Below `maxDepth` the propagation is the plain nested
      // call it always was — same order, same turn; past it a link is queued and run flat once the stack unwinds, by
      // the outermost fire, so an arbitrarily deep chain costs a bounded stack and still finishes in the same turn.
      if (c.depth >= Reactive.maxDepth) {
        // unless the value moves on before the link runs: its newer value, fired nearer the top, has reached the
        // reactions already (or is queued behind this), and this, run after it, would put the older value back
        c.back = (() => if (!superseded(value)) { propagate(value, previous, null, null, null, 0, reactions, c); () }) :: c.back
        ReactionStatus.Continue
      } else {
        c.depth += 1
        val top = c.depth == 1
        val status = try propagate(value, previous, null, null, null, 0, reactions, c) catch {
          // the outermost fire ends in a throw: what its chain deferred goes with it, as it would have nested, and is not
          // left for the next fire on this thread to run
          case t: Throwable => {
            if (top) Reactive.discard(c)
            throw t
          }
        } finally c.depth -= 1
        if (top) Reactive.drain(c)
        status
      }
    }
  }

  /** `fire` to this one's own reactions as they are now: its one reaction as it is, without a list made for it, and,
    * where it has none, nothing made at all. Where `reactions` is overridden (a group's, which hands each reaction to its
    * items), to those it gives, as `fire` with them would; that is asked once of a value that has never had one of its
    * own, which is known to have none after (`Reactive.Unheard`). */
  private[reactify] final def fireHeard(value: T, previous: Option[T]): ReactionStatus = fireChange(value, previous, null)

  /** `fireHeard`, with the value before given as a value holds it (`held`, as `Val.heldPrevious`: null for none) where
    * `previous` is null, made into an `Option` only where a reaction other than a value's own hears it: a value worked
    * out from others ignores what they were, and most values heard are heard only by those. Its reactions as they are
    * now: its one, the first `count` of its array (read under its lock, and never written while a fire may read them),
    * or a list (an index's, or those a group gives). What `fire` does, written out again rather than called, as a call
    * more for each link of a chain of fires would be a frame more on a small device stack. */
  private[reactify] final def fireChange(value: T, previous: Option[T], held: Any): ReactionStatus = {
    var one: Reaction[T] = null
    var items: Array[Reaction[T]] = null
    var n = 0
    var many: List[Reaction[T]] = Nil
    heldReactions match {
      case r: Reaction[T @unchecked] => one = r
      case null => reactions match {
        case own: Reactions.OwnReactions[_] if own.owner eq this => Reactions.unheard(this)
        case other => many = other()
      }
      case h: Reactions[T @unchecked] => h.synchronized {
        val s = h.store
        if (s != null) {
          if (s.index != null) many = s.index()
          else {
            items = s.items
            n = s.count
            s.shared = true
          }
        }
      }
      case _ => // none
    }
    val sync = synchronize
    val c = Reactive.propagations.get()
    if (one == null && n == 0 && many.isEmpty && !sync && (c.innermost == null || Reactive.propagationOf(this, c) == null)) {
      ReactionStatus.Continue
    } else if (sync) {
      synchronized(propagate(value, previous, held, one, items, n, many, c))
    } else if (c.depth >= Reactive.maxDepth) {
      val before = if (previous != null) previous else Val.heldOption[T](held)
      val first = one
      val array = items
      val size = n
      val rest = many
      c.back = (() => if (!superseded(value)) { propagate(value, before, null, first, array, size, rest, c); () }) :: c.back
      ReactionStatus.Continue
    } else {
      c.depth += 1
      val top = c.depth == 1
      val status = try propagate(value, previous, held, one, items, n, many, c) catch {
        // the outermost fire ends in a throw: what its chain deferred goes with it, as it would have nested, and is not
        // left for the next fire on this thread to run
        case t: Throwable => {
          if (top) Reactive.discard(c)
          throw t
        }
      } finally c.depth -= 1
      if (top) Reactive.drain(c)
      status
    }
  }

  /** The propagation, in one function: the status is Continue while it runs and gone after it, even on an error; each
    * reaction runs in order while the status stays Continue; one that returns Stop, or stops propagation, ends it with
    * Stop. One function rather than a chain of them (and a loop rather than a closure per reaction), because a change
    * that propagates through many values nests a fire per value, and a platform with a small stack (a Roku's is about
    * 120 frames) runs out a few levels into a layout otherwise. The reactions are `one`, then the first `n` of `items`,
    * then `reactions`, each where it is there.
    *
    * The status lives in the propagation, on the thread's list of those under way, put there here and taken off at
    * the end, rather than in a thread-local of each value: one thread-local for the thread, and none made for each
    * value. The propagation is the thread's for its depth of nesting (`Propagations.enter`), not one made for each
    * fire. A value has one status on a thread, so a propagation of it nested in one under way (a reaction that sets
    * the value again) ends the outer one with it: the outer stops, and its later reactions do not hear the older value
    * after the newer.
    *
    * `previous` null is made from `held` (`Val.heldOption`) for the first reaction that is not a value's own
    * (`Val.Dependent`), which is given None, as it reads no value before. */
  private def propagate(value: T, previous: Option[T], held: Any, one: Reaction[T], items: Array[Reaction[T]], n: Int,
                        reactions: List[Reaction[T]], c: Reactive.Propagations): ReactionStatus = {
    val p = c.enter(this)
    var before = previous
    try {
      var stopped = false
      if (one != null) {
        val reactionStatus = if (one.isInstanceOf[Val.Dependent]) one(value, None) else {
          if (before == null) before = Val.heldOption[T](held)
          one(value, before)
        }
        stopped = !(reactionStatus == ReactionStatus.Continue && p.status == ReactionStatus.Continue)
      }
      var i = 0
      while (!stopped && i < n) {
        val reaction = items(i)
        val reactionStatus = if (reaction.isInstanceOf[Val.Dependent]) reaction(value, None) else {
          if (before == null) before = Val.heldOption[T](held)
          reaction(value, before)
        }
        stopped = !(reactionStatus == ReactionStatus.Continue && p.status == ReactionStatus.Continue)
        i += 1
      }
      var remaining = reactions
      while (!stopped && remaining.nonEmpty) {
        val reaction = remaining.head
        val reactionStatus = if (reaction.isInstanceOf[Val.Dependent]) reaction(value, None) else {
          if (before == null) before = Val.heldOption[T](held)
          reaction(value, before)
        }
        stopped = !(reactionStatus == ReactionStatus.Continue && p.status == ReactionStatus.Continue)
        remaining = remaining.tail
      }
      if (stopped) ReactionStatus.Stop else ReactionStatus.Continue
    } finally {
      c.innermost = p.outer
      c.leave(p)
      if (c.innermost != null) {
        val outer = Reactive.propagationOf(this, c)
        if (outer != null) outer.status = null
      }
    }
  }
}

object Reactive {
  /** How deep a chain of fires may nest before the rest runs flat rather than recursively: small enough that a device
    * with a shallow stack does not overrun it, large enough that an ordinary layout never reaches it. */
  private[reactify] val maxDepth: Int = 8

  /** What a value known to have no reactions of its own holds (`heldReactions`): one never given any, fired, or one
    * whose last was taken out. */
  private[reactify] val Unheard: AnyRef = new Marker

  /** A value a field holds to say what no value of the field's own could (`Unheard`, `Val.NullPrevious`). */
  private[reactify] final class Marker

  /** A thread's propagations: its live depth and the links deferred past the budget, drained by its outermost fire, and
    * the innermost propagation under way (each holding the one it is nested in). The deferred links are a queue of two
    * lists, so that deferring one and running one each cost the same however many wait: `front`, next to run, in order,
    * and `back`, deferred since, newest first, turned over into `front` when it runs out. */
  private[reactify] final class Propagations {
    var depth: Int = 0
    var front: List[() => Unit] = Nil
    var back: List[() => Unit] = Nil
    var innermost: Propagation = null

    // The thread's propagations by how deeply they nest, each kept for the next at its depth: a fire with reactions made
    // one, and most of what it cost was that.
    private var frames: Array[Propagation] = null
    private var nested: Int = 0

    /** The evaluation under way on this thread (`Val.evaluate`), the innermost, or null; and the thread's evaluations'
      * frames, by how deeply they nest, each kept for the next at its depth, as `frames` are. */
    var evaluating: Val.Frame = null
    private var evaluations: Array[Val.Frame] = null
    private var evaluated: Int = 0

    /** A propagation of `reactive` begun, inside the innermost under way: the thread's at this depth. */
    def enter(reactive: Reactive[_]): Propagation = {
      if (frames == null) frames = new Array[Propagation](16)
      else if (nested == frames.length) frames = grown(frames)
      var p = frames(nested)
      if (p == null) {
        p = new Propagation(reactive, ReactionStatus.Continue, innermost)
        frames(nested) = p
      } else {
        p.reactive = reactive
        p.status = ReactionStatus.Continue
        p.outer = innermost
      }
      nested += 1
      innermost = p
      p
    }

    /** `p`, the propagation begun last, ended (once `innermost` is what it was nested in): it holds nothing after. */
    def leave(p: Propagation): Unit = {
      nested -= 1
      p.reactive = null
      p.outer = null
    }

    /** An evaluation of `v` begun, inside the one under way: the thread's frame at this depth, the innermost now. */
    def enterEvaluation(v: Val[_], updating: Boolean): Val.Frame = {
      if (evaluations == null) evaluations = new Array[Val.Frame](16)
      else if (evaluated == evaluations.length) evaluations = grownEvaluations(evaluations)
      var e = evaluations(evaluated)
      if (e == null) {
        e = new Val.Frame
        evaluations(evaluated) = e
      }
      e.v = v
      e.updating = updating
      e.outer = evaluating
      evaluated += 1
      evaluating = e
      e
    }

    /** `e`, the evaluation begun last, done with (once `evaluating` is what it was nested in): it holds nothing after. */
    def leaveEvaluation(e: Val.Frame): Unit = {
      evaluated -= 1
      e.clear()
    }

    private def grown(a: Array[Propagation]): Array[Propagation] = {
      val b = new Array[Propagation](a.length * 2)
      var i = 0
      while (i < a.length) {
        b(i) = a(i)
        i += 1
      }
      b
    }

    private def grownEvaluations(a: Array[Val.Frame]): Array[Val.Frame] = {
      val b = new Array[Val.Frame](a.length * 2)
      var i = 0
      while (i < a.length) {
        b(i) = a(i)
        i += 1
      }
      b
    }
  }

  /** A propagation of `reactive`'s value under way: its status, null once a nested propagation of the same value has
    * ended it. The thread's for its depth of nesting, used again by the next propagation there (`Propagations.enter`). */
  private[reactify] final class Propagation(var reactive: Reactive[_], var status: ReactionStatus, var outer: Propagation)

  private[reactify] val propagations: ThreadLocal[Propagations] = new ThreadLocal[Propagations] {
    override def initialValue(): Propagations = new Propagations
  }

  /** The innermost propagation of `reactive` under way on the thread whose propagations `c` are, or null. */
  private[reactify] def propagationOf(reactive: Reactive[_], c: Propagations): Propagation = {
    var p = c.innermost
    while (p != null && !(p.reactive eq reactive)) p = p.outer
    p
  }

  /** Run every link deferred past the depth budget, and any deferred while doing so, each with a fresh budget, in the
    * order they were deferred. One that throws ends the drain, and those still waiting go with it (`discard`), as they
    * would have, nested, before the budget: none is left for the next fire on this thread to run. */
  private[reactify] def drain(c: Propagations): Unit = {
    try {
      while (c.front.nonEmpty || c.back.nonEmpty) {
        if (c.front.isEmpty) {
          c.front = c.back.reverse
          c.back = Nil
        }
        val task = c.front.head
        c.front = c.front.tail
        c.depth += 1
        try task() finally c.depth -= 1
      }
    } catch {
      case t: Throwable => {
        discard(c)
        throw t
      }
    }
  }

  /** Drop every deferred link waiting on the thread whose propagations `c` are. */
  private[reactify] def discard(c: Propagations): Unit = {
    c.front = Nil
    c.back = Nil
  }

  def fire[T](reactive: Reactive[T], value: T, previous: Option[T], reactions: List[Reaction[T]]): ReactionStatus = {
    reactive.fire(value, previous, reactions)
  }
}
