package pl.feelcodes.elevator.app.inbound

import org.scalatest.funsuite.AsyncFunSuite
import pl.feelcodes.elevator.common.core.domain.{Call, Floor}
import pl.feelcodes.elevator.common.dto.CallDto
import pl.feelcodes.elevator.common.serializable.Json

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.{Future, Promise}
import scala.jdk.CollectionConverters.*

final class CallConsumerTests extends AsyncFunSuite:

  private def call(id: String, floor: Int = 3) = Call(id, Floor(floor))

  test("decode | a call record becomes its elevator and Call"):
    val bytes = Json.encode(CallDto("c1", "e1", 4, "alice")).getBytes("UTF-8")
    assert(CallConsumer.decode(bytes).get == ("e1", Call("c1", Floor(4), Some("alice"))))

  test("decode | garbage and records without an id or elevator are failures, not exceptions"):
    assert(CallConsumer.decode("not json".getBytes("UTF-8")).isFailure)
    assert(CallConsumer.decode("""{"id":"c1","floor":3}""".getBytes("UTF-8")).isFailure)
    assert(CallConsumer.decode("""{"elevatorName":"e1","floor":3}""".getBytes("UTF-8")).isFailure)

  test("decode | an id the database or an entity cannot hold is a failure, so it is skipped and does not block the topic"):
    def record(id: String, elevator: String = "e1", passenger: String = null) =
      CallConsumer.decode(Json.encode(CallDto(id, elevator, 3, passenger)).getBytes("UTF-8"))
    assert(record("x" * 200).isSuccess)
    assert(record("x" * 201).isFailure)
    assert(record(s"a${0.toChar}b").isFailure)
    val halfEmoji = "\\" + "ud83d"
    assert(CallConsumer.decode(s"""{"id":"c$halfEmoji","elevatorName":"e1","floor":3}""".getBytes("UTF-8")).isFailure)
    assert(record("").isFailure)
    assert(record("c1", elevator = "e|1").isFailure)
    assert(record("c1", passenger = "a|b").isFailure)
    assert(record("c1", passenger = "").isFailure)

  test("ingest | ids are marked only after the Coordinator accepted them"):
    val accepted = Promise[Unit]()
    val marked = ConcurrentLinkedQueue[String]()
    val result = CallConsumer.ingest(
      Seq("e1" -> call("c1")),
      _ => Future.successful(Set.empty),
      (_, _) => accepted.future,
      ids => { marked.addAll(ids.asJava); Future.unit })
    assert(marked.isEmpty && !result.isCompleted)
    accepted.success(())
    result.map(_ => assert(marked.asScala.toSet == Set("c1")))

  test("ingest | a refused batch fails and leaves every id unmarked, so Kafka redelivers it"):
    val marked = ConcurrentLinkedQueue[String]()
    recoverToSucceededIf[IllegalStateException](CallConsumer.ingest(
      Seq("e1" -> call("c1")),
      _ => Future.successful(Set.empty),
      (_, _) => Future.failed(IllegalStateException("ask timed out")),
      ids => { marked.addAll(ids.asJava); Future.unit })).map(_ => assert(marked.isEmpty))

  test("ingest | an unreachable lift does not make the other lifts run their calls again"):
    val marked = ConcurrentLinkedQueue[String]()
    val slow = Promise[Unit]()
    val result = CallConsumer.ingest(
      Seq("e1" -> call("c1"), "e2" -> call("c2"), "e3" -> call("c3")),
      _ => Future.successful(Set.empty),
      (name, _) => name match
        case "e1" => Future.unit
        case "e2" => Future.failed(IllegalStateException("ask timed out"))
        case _    => slow.future,
      ids => { marked.addAll(ids.asJava); Future.unit })
    assert(!result.isCompleted)
    slow.success(())
    recoverToSucceededIf[IllegalStateException](result).map(_ => assert(marked.asScala.toSet == Set("c1", "c3")))

  test("ingest | many calls for one lift go in parts that fit in one message to another node"):
    val sent = ConcurrentLinkedQueue[List[Call]]()
    CallConsumer.ingest(
      (1 to 250).map(i => "e1" -> call(s"c$i")),
      _ => Future.successful(Set.empty),
      (_, calls) => { sent.add(calls); Future.unit },
      _ => Future.unit).map { _ =>
        assert(sent.asScala.map(_.size).toList == List(100, 100, 50))
        assert(sent.asScala.toList.flatten.map(_.id) == (1 to 250).map(i => s"c$i"))
      }

  test("ingest | known and repeated ids are dropped and the rest grouped per elevator"):
    val sent = ConcurrentLinkedQueue[(String, List[Call])]()
    CallConsumer.ingest(
      Seq("e1" -> call("c1"), "e1" -> call("c2"), "e2" -> call("c3"), "e1" -> call("c2"), "e1" -> call("c4")),
      _ => Future.successful(Set("c1")),
      (name, calls) => { sent.add(name -> calls); Future.unit },
      _ => Future.unit).map(_ =>
        assert(sent.asScala.toMap == Map("e1" -> List(call("c2"), call("c4")), "e2" -> List(call("c3")))))
