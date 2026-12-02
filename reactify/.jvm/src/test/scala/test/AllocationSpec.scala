package test

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import reactify.reaction.Reaction
import reactify.{Channel, Val, Var}

/** What reactify's own bookkeeping allocates, on the JVM, by the thread's count of bytes allocated (the least of five
  * runs, after a warm-up; values between 1 and 2, which the JVM keeps boxed once). Before 4.2.6 an evaluation made a
  * frame and a set grown a value at a time of what it read (it makes a frame of 32 bytes, holding the first value read),
  * a fire a propagation and the value before as an `Option` for any reaction, and a value's second to 32nd reactions
  * were added to a list by a copy of it. */
class AllocationSpec extends AnyWordSpec with Matchers {
  private val threads = java.lang.management.ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]

  private def allocated(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().getId)

  /** The bytes `step` allocates, each time, at the least. */
  private def each(n: Int)(step: Int => Unit): Double = {
    var i = 0
    while (i < 20000) {
      step(i)
      i += 1
    }
    var least = Long.MaxValue
    var r = 0
    while (r < 5) {
      val before = allocated()
      var j = 0
      while (j < n) {
        step(j)
        j += 1
      }
      val bytes = allocated() - before
      if (bytes < least) least = bytes
      r += 1
    }
    least.toDouble / n
  }

  "reactify's bookkeeping" should {
    "allocate only its frame to evaluate a value whose dependencies are those it had" in {
      val x = Var(1)
      val z = Var(2)
      val y = Val(x() + z() + x())
      // (its frame, holding the first value read, and an array for the second: 64 bytes)
      each(10000)(i => x @= 1 + (i & 1)) should be <= 64.0
      y() should be(6)
    }
    "allocate only its frame and the value before, as an Option, to fire a value heard by a reaction of its own" in {
      val x = Var(1)
      val y = Val(x() + 1)
      var heard = 0
      y.attach(_ => heard += 1)
      each(10000)(i => x @= 1 + (i & 1)) should be <= 48.0
      heard should be > 0
    }
    "allocate only their frames for a fire heard only by values worked out from it" in {
      val x = Var(1)
      val ys = (0 until 3).map(i => Val(x() + i))
      each(10000)(i => x @= 1 + (i & 1)) should be <= 96.0
      ys.map(_.get) should be(Vector(2, 3, 4))
    }
    "allocate nothing to fire an event set on a channel with `@=`" in {
      val c = Channel[Int]
      var heard = 0
      c.attach(i => heard += i)
      each(10000)(i => c @= 1 + (i & 1)) should be <= 4.0
      heard should be > 0
    }
    "allocate next to nothing to add a value's second to 32nd reactions" in {
      val f = (_: Int) => ()
      val made = Array.tabulate(32)(i => Reaction[Int](x => f(x + i)))
      // a channel, its reactions (`reactions` makes a view of them, 16 bytes, for each add) and 32 added
      val per = each(2000) { _ =>
        val c = Channel[Int]
        var i = 0
        while (i < 32) {
          c.reactions += made(i)
          i += 1
        }
      } / 32
      // (what the JIT leaves of the view and the array's growth: 18 to 36 bytes on HotSpot; a copied list was 280)
      per should be <= 64.0
    }
    "allocate nothing more to attach and fire a reaction where a context is installed but nothing is current" in {
      val v = Var(1)
      val f = (_: Int) => ()
      // attached and taken out again, with none installed, then with one capturing nothing (`Contexts`, none current)
      def attached(): Double = each(10000) { _ =>
        val r = v.attach(f)
        v.reactions -= r
      }
      reactify.ReactionContext.install(null)
      val plain = try attached() finally Contexts.installed()
      val installed = attached()
      installed should be <= plain
      // and a fire heard by its own reaction as with none (the second spec above)
      val x = Var(1)
      val y = Val(x() + 1)
      var heard = 0
      y.attach(_ => heard += 1)
      each(10000)(i => x @= 1 + (i & 1)) should be <= 48.0
      heard should be > 0
    }
  }
}
