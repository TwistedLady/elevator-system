package pl.feelcodes.elevator.app.readside

import org.scalatest.funsuite.AnyFunSuite
import pl.feelcodes.elevator.app.readside.CallStatusProjection.write
import pl.feelcodes.elevator.common.events.CoordinatorEvents.{CallAssigned, CallDone, CallReceived}

import java.time.Instant

class CallStatusProjectionTests extends AnyFunSuite:

  private val at = Instant.parse("2026-07-10T10:00:00.123456Z")

  test("received and done carry the event's time, so a late projection does not change the latency"):
    assert(write(CallReceived("c1", 3), "e1", at).params == Vector("c1", "e1", 3, at))
    assert(write(CallDone("c1"), "e1", at).params == Vector("c1", at))
    assert(Vector(CallReceived("c1", 3), CallDone("c1")).forall(!write(_, "e1", at).sql.contains("now()")))

  test("a second CallDone keeps the first done_at"):
    assert(write(CallDone("c1"), "e1", at).sql.endsWith("AND status <> 'DONE'"))

  test("assigned links the call to its order"):
    assert(write(CallAssigned("c1", "o1"), "e1", at).params == Vector("c1", "o1"))
