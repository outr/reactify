package test

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import reactify.reaction.{ContextReaction, FunctionReaction}
import reactify.{Channel, ReactionContext, Val, Var}

/** What a reaction carries from where it was attached to where it runs (`ReactionContext`): with a context installed,
  * a reaction attached (`attach`, `changes`, `on`, `once`) with something current runs with it current, whoever fires
  * it, and what was current is back after, even where the reaction throws; a value worked out from others is worked out
  * again with what was current as it first was; with nothing current, or no context installed, a reaction is as it
  * always was. */
class ReactionContextSpec extends AnyWordSpec with Matchers {
  Contexts.installed()

  "A reaction attached with something current" should {
    "run with it current, whoever fires it, and leave what was current after" in {
      val v = Var(0)
      var heard: List[(Int, String)] = Nil
      Contexts.as("a")(v.attach(i => heard = heard :+ ((i, Contexts.now))))
      Contexts.as("b")(v.attach(i => heard = heard :+ ((i, Contexts.now))))
      Contexts.as("c") {
        v @= 1
        Contexts.now should be("c")
      }
      v @= 2
      Contexts.now should be(null)
      heard should be(List((1, "a"), (1, "b"), (2, "a"), (2, "b")))
    }
    "do so on a channel, for `changes`, `on` and `once`" in {
      val c = Channel[Int]
      val v = Var(0)
      var heard: List[String] = Nil
      Contexts.as("on")(c.on { heard = heard :+ ("on " + Contexts.now) })
      Contexts.as("once")(c.once(i => heard = heard :+ ("once " + i + " " + Contexts.now)))
      Contexts.as("changes")(v.changes((a, b) => heard = heard :+ ("changes " + a + ">" + b + " " + Contexts.now)))
      Contexts.as("elsewhere") {
        c @= 1
        c @= 2
        v @= 5
      }
      heard should be(List("on on", "once 1 once", "on on", "changes 0>5 changes"))
    }
    "put back what was current where the reaction throws" in {
      val v = Var(0)
      Contexts.as("a")(v.attach(_ => throw new IllegalStateException("thrown")))
      Contexts.as("b") {
        an[IllegalStateException] should be thrownBy (v @= 1)
        Contexts.now should be("b")
      }
    }
    "be taken out by what attaching it gave back" in {
      val v = Var(0)
      var heard = 0
      val r = Contexts.as("a")(v.attach(_ => heard += 1))
      r shouldBe a[ContextReaction[_]]
      v.reactions -= r
      v @= 1
      heard should be(0)
    }
    "not be added twice, as one attached with nothing current is not" in {
      val v = Var(0)
      var heard = 0
      val f = (_: Int) => heard += 1
      Contexts.as("a") {
        v.reactions += ReactionContext.around(FunctionReaction(f, 0.0))
        v.reactions += ReactionContext.around(FunctionReaction(f, 0.0))
      }
      v @= 1
      heard should be(1)
    }
  }

  "A value worked out from others" should {
    "be worked out again with what was current as it first was, and its reactions with theirs" in {
      val x = Var(1)
      var worked: List[(Int, String)] = Nil
      val y = Contexts.as("y")(Val {
        val n = x() * 2
        worked = worked :+ ((n, Contexts.now))
        n
      })
      var heard: List[(Int, String)] = Nil
      Contexts.as("z")(y.attach(n => heard = heard :+ ((n, Contexts.now))))
      Contexts.as("elsewhere")(x @= 2)
      worked should be(List((2, "y"), (4, "y")))
      heard should be(List((4, "z")))
    }
  }

  "A reaction attached with nothing current" should {
    "be the reaction itself, and run with whatever is current as it is fired" in {
      val v = Var(0)
      var heard: List[String] = Nil
      val r = v.attach(_ => heard = heard :+ Contexts.now)
      r shouldBe a[FunctionReaction[_]]
      Contexts.as("b")(v @= 1)
      v @= 2
      heard should be(List("b", null))
    }
  }

  "With no context installed" should {
    "nothing be captured, whatever the app thinks current" in {
      ReactionContext.install(null)
      try {
        val v = Var(0)
        var heard: List[String] = Nil
        val r = Contexts.as("a")(v.attach(_ => heard = heard :+ Contexts.now))
        r shouldBe a[FunctionReaction[_]]
        Contexts.as("b")(v @= 1)
        heard should be(List("b"))
      } finally Contexts.installed()
    }
  }
}
