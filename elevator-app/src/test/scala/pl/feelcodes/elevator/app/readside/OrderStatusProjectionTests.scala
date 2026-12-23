package pl.feelcodes.elevator.app.readside

import org.scalatest.funsuite.AnyFunSuite
import pl.feelcodes.elevator.app.readside.OrderStatusProjection.{Write, writes}
import pl.feelcodes.elevator.common.events.ManagerEvents.{OrderCreated, OrderDone, OrderExtended}

import java.time.Instant

class OrderStatusProjectionTests extends AnyFunSuite:

  private val at = Instant.parse("2026-07-10T10:00:00.123456Z")

  private def into(table: String, all: Vector[Write]): Vector[Any] =
    all.filter(w => w.sql.contains(s"INTO $table ") || w.sql.contains(s"UPDATE $table ")) match
      case Vector(w) => w.params.map { case a: Array[?] => a.toSet; case p => p }
      case other     => fail(s"expected one write to $table, got ${other.size}")

  test("OrderCreated opens an incarnation keyed by its own seqNr, at the event's time"):
    val all = writes(OrderCreated("o1", 3, Set("c1", "c2")), "e1", 7L, at)
    assert(all.size == 3)
    assert(into("order_status", all) == Vector("o1", "e1", 3, at))
    assert(into("order_history", all) == Vector("o1", 7L, "e1", 3, at))
    assert(into("order_history_call", all) == Vector("o1", 7L, Set("c1", "c2"), at))

  test("OrderExtended only attaches its calls, from its own time on"):
    val all = writes(OrderExtended("o1", Set("c3")), "e1", 8L, at)
    assert(all.size == 1)
    assert(into("order_history_call", all) == Vector("o1", 8L, Set("c3"), at))

  test("OrderDone closes the current status and the incarnation at the event's time"):
    val all = writes(OrderDone("o1"), "e1", 9L, at)
    assert(all.size == 2)
    assert(into("order_status", all) == Vector("o1", at))
    assert(into("order_history", all) == Vector("o1", 9L, at))

  test("no write depends on the wall clock, so a replay gives the same rows"):
    val events = Vector(OrderCreated("o1", 3, Set("c1")), OrderExtended("o1", Set("c2")), OrderDone("o1"))
    val all = events.zipWithIndex.flatMap((e, i) => writes(e, "e1", i + 1L, at))
    assert(all.forall(!_.sql.contains("now()")))
