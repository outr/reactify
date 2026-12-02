package test

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import reactify.reaction.Reaction
import reactify.{Channel, Priority, Val, Var}

import scala.language.implicitConversions

/** What reactify's bookkeeping keeps as it allocates less: reactions held in an array, changed in place where no fire
  * reads it; what an evaluation read noted in a frame kept for the thread; the value before made only for a reaction
  * that hears it. */
class BookkeepingSpec extends AnyWordSpec with Matchers {
  "Reactions in an array" should {
    "run a fire under way to the end of those it began with, however they change" in {
      val c = Channel[Int]
      var heard = List.empty[String]
      var b: Reaction[Int] = null
      var d: Reaction[Int] = null
      c.attach { _ =>
        heard = heard :+ "a"
        if (b != null) {
          c.reactions -= b
          b = null
          c.attach(_ => heard = heard :+ "low", Priority.Low)
          c.attach(_ => heard = heard :+ "end")
          c.reactions -= d
        }
      }
      b = c.attach(_ => heard = heard :+ "b")
      c.attach(_ => heard = heard :+ "c")
      d = c.attach(_ => heard = heard :+ "d")
      c @= 1
      heard should be(List("a", "b", "c", "d"))
      heard = Nil
      c @= 2
      heard should be(List("low", "a", "c", "end"))
    }
    "keep their order as they are taken out and put in with no fire, and after one" in {
      val c = Channel[Int]
      var heard = List.empty[Int]
      val all = (0 until 20).map(i => c.attach(_ => heard = heard :+ i))
      c.reactions -= all(0)
      c.reactions -= all(10)
      c.attach(_ => heard = heard :+ -1, Priority.Low)
      c @= 1
      heard should be(-1 :: (1 until 20).filter(_ != 10).toList)
      // the array a fire read is copied once, then changed in place again
      c.reactions -= all(5)
      c.reactions -= all(6)
      c.attach(_ => heard = heard :+ -2, Priority.Low)
      c.attach(_ => heard = heard :+ 100)
      heard = Nil
      c @= 2
      heard should be(-1 :: -2 :: (1 until 20).filter(i => i != 10 && i != 5 && i != 6).toList ::: List(100))
      c.reactions().size should be(19)
    }
    "hear a fire nested in one under way with the reactions as they are then" in {
      val c = Channel[Int]
      var heard = List.empty[String]
      var late: Reaction[Int] = null
      c.attach { i =>
        heard = heard :+ s"a$i"
        if (i == 1) {
          late = c.attach(j => heard = heard :+ s"late$j")
          c @= 2
        }
      }
      c.attach(i => heard = heard :+ s"b$i")
      c @= 1
      // the nested fire ends the outer one, which does not go on to `b` with the older value
      heard should be(List("a1", "a2", "b2", "late2"))
    }
    "let go of one taken out, in place or copied, and keep each once" in {
      val c = Channel[Int]
      val f = (_: Int) => ()
      val rs = (0 until 6).map(i => Reaction[Int](x => f(x + i)))
      rs.foreach(r => c.reactions += r)
      rs.foreach(r => c.reactions += r)
      c.reactions().size should be(6)
      c @= 1
      (c.reactions -= rs(2)) should be(true)
      (c.reactions -= rs(2)) should be(false)
      (c.reactions -= rs(4)) should be(true)
      c.reactions() should be(List(rs(0), rs(1), rs(3), rs(5)))
      rs.foreach(r => c.reactions -= r)
      c.reactions() should be(Nil)
    }
  }

  "An event set with `@=`" should {
    "reach a channel's reactions, and each channel of a group, as `:=` does" in {
      def heard(set: (Channel[Int], Int) => Unit): List[String] = {
        val a = Channel[Int]
        val b = Channel[Int]
        var heard = List.empty[String]
        a.attach(i => heard = heard :+ s"a$i")
        b.attach(i => heard = heard :+ s"b$i")
        set(a, 1)
        val both = a & b
        both.attach(i => heard = heard :+ s"g$i")
        set(both, 2)
        heard
      }
      val statically = heard((c, i) => c @= i)
      statically should be(heard((c, i) => c := i))
      statically should contain allOf ("a1", "a2", "b2", "g2")
    }
  }

  "A reaction's order" should {
    "be its priority's as java.lang.Double.compare has it" in {
      val ps = List(Double.NegativeInfinity, -1.5, -0.0, 0.0, 1.0, 2.5, Double.PositiveInfinity, Double.NaN)
      def at(p: Double): Reaction[Int] = Reaction[Int]((_: Int) => (), p)
      for (a <- ps; b <- ps)
        withClue(s"$a against $b")(Integer.signum(at(a).compare(at(b))) shouldBe Integer.signum(java.lang.Double.compare(a, b)))
    }
  }

  "An evaluation" should {
    "follow what it reads as that changes, each value once" in {
      val which = Var(true)
      val a = Var(1)
      val b = Var(2)
      var evaluated = 0
      val v = Val {
        evaluated += 1
        if (which()) a() + a() else b() + b() + which().hashCode() * 0
      }
      v() should be(2)
      v.references should be(Set(which, a))
      which @= false
      v() should be(4)
      v.references should be(Set(which, b))
      evaluated = 0
      a @= 10
      evaluated should be(0)
      b @= 3
      evaluated should be(1)
      v() should be(6)
    }
    "note many values read, some again, and hear each" in {
      val vars = (0 until 100).map(i => Var(i))
      var evaluated = 0
      val sum = Val {
        evaluated += 1
        vars.map(_.get).sum + vars.take(50).map(_.get).sum
      }
      sum() should be(4950 + 1225)
      sum.references.size should be(100)
      evaluated = 0
      vars(99) @= 0
      vars(0) @= 1
      evaluated should be(2)
      sum() should be(4950 - 99 + 1 + 1225 + 1)
      sum.references.size should be(100)
    }
    "keep a value's reads apart from those of one worked out inside its function" in {
      val a = Var(1)
      val b = Var(2)
      val outer = Val {
        val inner = Val(b() * 10)
        a() + inner()
      }
      outer() should be(21)
      outer.references.contains(a) should be(true)
      outer.references.contains(b) should be(false)
    }
    "let a throw leave nothing it read to the next evaluation" in {
      val a = Var(1)
      val b = Var(2)
      val failing = Val[Int] {
        if (a() > 0) throw new RuntimeException("no")
        a()
      }
      an[RuntimeException] should be thrownBy failing()
      failing.references should be(Set.empty)
      val other = Val(b() + 1)
      other.references should be(Set(b))
      b @= 5
      other() should be(6)
    }
  }

  "The value before" should {
    "reach a reaction on a value worked out from others, near and past the depth budget" in {
      val x = Var(1)
      var last: Val[Int] = x
      val chain = (0 until 12).map { _ =>
        val p = last
        last = Val(p() + 1)
        last
      }
      var near = List.empty[(Int, Int)]
      var far = List.empty[(Int, Int)]
      chain(1).changes((o, n) => near = near :+ (o -> n))
      chain(11).changes((o, n) => far = far :+ (o -> n))
      x @= 5
      x @= 6
      near should be(List(3 -> 7, 7 -> 8))
      far should be(List(13 -> 17, 17 -> 18))
    }
    "be Some of the value before for a Var, and None for a channel" in {
      val v = Var(1)
      var seen = List.empty[Option[Int]]
      v.reactions += Reaction[Int]((_: Int) => ())
      v.reactions += new Reaction[Int] {
        override def apply(value: Int, previous: Option[Int]): reactify.reaction.ReactionStatus = {
          seen = seen :+ previous
          reactify.reaction.ReactionStatus.Continue
        }
      }
      v @= 2
      v := 3
      val c = Channel[Int]
      c.reactions += new Reaction[Int] {
        override def apply(value: Int, previous: Option[Int]): reactify.reaction.ReactionStatus = {
          seen = seen :+ previous
          reactify.reaction.ReactionStatus.Continue
        }
      }
      c @= 4
      seen should be(List(Some(1), Some(2), None))
    }
  }
}
