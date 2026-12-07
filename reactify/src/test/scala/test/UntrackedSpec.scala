package test

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import reactify.{Val, Var}

import scala.language.implicitConversions

/** What a value's function reads inside `Val.untracked` is no dependency of it: a change to it does not work the value
  * out again, while what it reads outside still is. A value worked out inside keeps what it reads. */
class UntrackedSpec extends AnyWordSpec with Matchers {
  "Val.untracked" should {
    "leave what it reads out of the value being worked out" in {
      val tracked = Var(1)
      val side = Var(10)
      var runs = 0
      val v = Val {
        runs += 1
        tracked() + Val.untracked(side())
      }
      v() should be(11)
      side @= 20
      runs should be(1)
      v() should be(11)
      tracked @= 2
      runs should be(2)
      v() should be(22)
      v.references.exists(_ eq side) should be(false)
      v.references.exists(_ eq tracked) should be(true)
    }
    "keep the dependencies of a value worked out inside it" in {
      val a = Var(1)
      var inner: Val[Int] = null
      val outer = Val {
        Val.untracked {
          inner = Val(a() * 2)
          inner()
        }
      }
      outer() should be(2)
      a @= 3
      inner() should be(6)
      outer.references.isEmpty should be(true)
    }
    "put the evaluation back as it was when what it runs throws" in {
      val tracked = Var(1)
      val after = Var(5)
      val v = Val {
        try Val.untracked(throw new IllegalStateException("inside")) catch { case _: IllegalStateException => () }
        tracked() + after()
      }
      v() should be(6)
      after @= 6
      v() should be(7)
    }
    "read as it is outside any evaluation" in {
      val a = Var(4)
      Val.untracked(a() + 1) should be(5)
    }
  }
}
