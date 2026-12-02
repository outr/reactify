package test

import reactify.ReactionContext

/** A context for the specs: what is current is a name, this thread's alone (`now`), so that a spec running beside
  * another sees none of it. Installed once, as an app would; capturing nothing where nothing is current. */
object Contexts extends ReactionContext {
  private val names = new ThreadLocal[String]

  def now: String = names.get()

  /** `f` with `name` current, then what was. */
  def as[R](name: String)(f: => R): R = {
    val before = names.get()
    names.set(name)
    try f finally names.set(before)
  }

  override def capture(): AnyRef = names.get()
  override def enter(captured: AnyRef): AnyRef = {
    val before = names.get()
    names.set(captured.asInstanceOf[String])
    before
  }
  override def exit(before: AnyRef): Unit = names.set(before.asInstanceOf[String])

  def installed(): Unit = ReactionContext.install(this)
}
