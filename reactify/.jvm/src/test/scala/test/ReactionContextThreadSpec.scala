package test

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import reactify.{Channel, Var}

/** A reaction attached with something current (`ReactionContext`), fired on another thread (a socket's, a timer's):
  * it runs with what it was attached with current on that thread, and that thread's own is back after. */
class ReactionContextThreadSpec extends AnyWordSpec with Matchers {
  Contexts.installed()

  "A reaction fired on another thread" should {
    "run with what was current as it was attached" in {
      val v = Var(0)
      val c = Channel[String]
      var heard: List[String] = Nil
      Contexts.as("a") {
        v.attach(i => heard = heard :+ (i + " " + Contexts.now))
        c.attach(s => heard = heard :+ (s + " " + Contexts.now))
      }
      var after: String = "unset"
      val t = new Thread(() => {
        v @= 1
        c @= "socket"
        after = Contexts.now
      })
      t.start()
      t.join(10000L)
      heard should be(List("1 a", "socket a"))
      after should be(null)
    }
  }
}
