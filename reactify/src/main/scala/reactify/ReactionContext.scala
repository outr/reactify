package reactify

import reactify.reaction.{ContextReaction, Reaction}

/** What a reaction carries from where it is attached to where it runs: an app's notion of what is current (the window
  * acting, a request, a tenant), captured as a reaction is attached (`attach`, `changes`, `on`, `once`) or a value is
  * first worked out from others (a `Val`, a property bound with `:=`), and made current again each time it runs, whoever
  * fired it and on whatever thread: a change made in another window, a socket's thread, a timer.
  *
  * None is installed by default, and with none installed nothing is captured or restored, and nothing is made: each
  * attach reads one field. An app installs one with `ReactionContext.install`. Where it captures nothing (`capture`
  * gives null), the reaction is as one attached with none installed. */
trait ReactionContext {
  /** What is current now, as a reaction is attached or a value first worked out: null for nothing, which keeps nothing
    * and costs nothing. */
  def capture(): AnyRef

  /** `captured` made current, as a reaction attached with it runs (or its value is worked out again): what was current
    * before, handed back to `exit` as the reaction ends, on the same thread. */
  def enter(captured: AnyRef): AnyRef

  /** What `enter` gave back made current again. */
  def exit(before: AnyRef): Unit
}

object ReactionContext {
  @volatile private var installed: ReactionContext = null

  /** `context` captured and restored for every reaction attached from now on (null for none again). Those attached
    * before keep what they had. */
  def install(context: ReactionContext): Unit = installed = context

  /** The context installed, or null. */
  def current: ReactionContext = installed

  /** `reaction`, made to run with what is current now where a context is installed and captures something; else
    * `reaction` itself. */
  def around[T](reaction: Reaction[T]): Reaction[T] = {
    val context = installed
    if (context == null) reaction
    else {
      val captured = context.capture()
      if (captured == null) reaction else new ContextReaction[T](reaction, context, captured)
    }
  }

  /** What `v` hears the values it is worked out from change by, made as it first has one: worked out again with what
    * was current then, where a context is installed and captures something. */
  private[reactify] def dependent(v: Val[_]): Reaction[Any] = {
    val context = installed
    val captured = if (context == null) null else context.capture()
    if (captured == null) new Val.Dependent(v) else new Val.ContextDependent(v, context, captured)
  }
}
