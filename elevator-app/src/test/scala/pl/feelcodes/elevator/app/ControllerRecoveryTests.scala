package pl.feelcodes.elevator.app

/** Controller event-sourcing recovery: state rebuilds correctly across crashes and restarts. */

import com.typesafe.config.ConfigFactory
import org.apache.pekko.cluster.sharding.typed.testkit.scaladsl.TestEntityRef
import org.apache.pekko.persistence.testkit.scaladsl.EventSourcedBehaviorTestKit
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import org.apache.pekko.actor.testkit.typed.scaladsl.{FishingOutcomes, ScalaTestWithActorTestKit}
import org.apache.pekko.actor.typed.ActorRef
import pl.feelcodes.elevator.app.actors.{Controller, Doorman, Manager, Operator, SuspendManager}
import pl.feelcodes.elevator.common.core.domain.*
import pl.feelcodes.elevator.common.dto.ElevatorStateDto

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

object ControllerRecoveryTests {
  val config = ConfigFactory
    .parseString(
      """
        |pekko.serialization.jackson.jackson-modules += "pl.feelcodes.elevator.common.serializable.ElevatorDomainSerialization"
        |pekko.actor {
        |  allow-java-serialization = off
        |  serialization-bindings {
        |    "pl.feelcodes.elevator.common.protocol.ControllerProtocol$Command"  = jackson-cbor
        |    "pl.feelcodes.elevator.common.events.ControllerEvents$Event"         = jackson-cbor
        |    "pl.feelcodes.elevator.common.logic.ControllerLogic$State"           = jackson-cbor
        |    "pl.feelcodes.elevator.common.protocol.OperatorProtocol$Command"     = jackson-cbor
        |    "pl.feelcodes.elevator.common.protocol.ManagerProtocol$Command"      = jackson-cbor
        |  }
        |}
        |""".stripMargin
    )
    .withFallback(EventSourcedBehaviorTestKit.config)
    .withFallback(ConfigFactory.defaultReference())
    .resolve()
}

final class ControllerRecoveryTests
    extends ScalaTestWithActorTestKit(ControllerRecoveryTests.config)
    with AnyWordSpecLike
    with Matchers {

  private def newTestKit(
      suspend: ActorRef[SuspendManager.Command] = spawn(SuspendManager()),
      publish: ElevatorStateDto => Unit = _ => (),
      doorDeadline: FiniteDuration = 10.seconds,
      moveDeadline: FiniteDuration = 15.seconds) =
    val operatorProbe = createTestProbe[Operator.Command]()
    val managerProbe = createTestProbe[Manager.Command]()
    val doormanProbe = createTestProbe[Doorman.Command]()
    val operatorProvider =
      (name: String) => TestEntityRef(Operator.TypeKey, name, operatorProbe.ref)
    val managerProvider =
      (name: String) => TestEntityRef(Manager.TypeKey, name, managerProbe.ref)
    val doormanProvider =
      (name: String) => TestEntityRef(Doorman.TypeKey, name, doormanProbe.ref)
    val kit = EventSourcedBehaviorTestKit[Controller.Command, Controller.Event, Controller.State](
      system,
      Controller("lift-a", operatorProvider, managerProvider, suspend, doormanProvider, publish, doorDeadline, moveDeadline)
    )
    (kit, operatorProbe, managerProbe, doormanProbe)

  private def orderAt(id: String, floor: Int) = Order(id, Floor(floor), Set(s"c-$id"))

  "The Controller journal" should {

    "rebuild state after a crash and mark the served order done" in {
      val (esTestKit, _, managerProbe, _) = newTestKit()
      val order = orderAt("o-1", 3)

      esTestKit.runCommand(Controller.Process(Set(order)))
        .events should contain(Controller.OrderAccepted(order))

      val reached = ElevatorState(Direction.Up, Motion.Stopped, Floor(3))
      esTestKit.runCommand(Controller.MarkExecuted(reached))

      managerProbe.expectMessage(Manager.MarkDone("o-1"))

      val before = esTestKit.getState()
      before.elevatorState shouldBe reached
      before.orders shouldBe empty

      esTestKit.restart()
      eventually(esTestKit.getState() shouldBe before.copy(waiting = false))
    }

    "reveal suspended only when genuinely held on the gate, not on a normal move request" in {
      val published = new java.util.concurrent.ConcurrentLinkedQueue[ElevatorStateDto]()
      val gate = createTestProbe[SuspendManager.Command]()
      val (esTestKit, _, _, _) = newTestKit(gate.ref, published.add)
      val order = orderAt("o-s", 3)

      esTestKit.runCommand(Controller.Process(Set(order)))
      esTestKit.runCommand(Controller.ChooseNext(Set(order)))
      // asking the gate must NOT immediately mark the car suspended — that flashed [S] on normal moves
      published.asScala.exists(_.suspended) shouldBe false

      // only when the reveal timer fires (the gate is still holding the car) does it publish suspended
      esTestKit.runCommand(Controller.RevealSuspended)
      val held = published.asScala.filter(_.suspended).toList
      held should not be empty
      // a held car is stopped — never Moving-with-suspended
      all(held.map(_.motion)) shouldBe "Stopped"
    }

    "keep an outstanding (unserved) request after a crash" in {
      val (esTestKit, _, managerProbe, _) = newTestKit()
      val order = orderAt("o-2", 7)

      esTestKit.runCommand(Controller.Process(Set(order)))

      val midway = ElevatorState(Direction.Up, Motion.Moving, Floor(4))
      esTestKit.runCommand(Controller.MarkExecuted(midway))

      managerProbe.expectNoMessage()
      esTestKit.getState().orders should contain(order)

      esTestKit.restart()
      esTestKit.getState().orders should contain(order)
      esTestKit.getState().elevatorState.floor shouldBe Floor(4)
    }

    "re-ask the SuspendManager for the move on recovery when it crashed while waiting" in {
      val suspendProbe = createTestProbe[SuspendManager.Command]()
      val (esTestKit, _, _, _) = newTestKit(suspendProbe.ref)
      val order = orderAt("o-3", 9)

      esTestKit.runCommand(Controller.Process(Set(order)))
      esTestKit.runCommand(Controller.ChooseNext(Set(order)))
      esTestKit.getState().waiting shouldBe true
      suspendProbe.expectMessageType[SuspendManager.MayMove]

      esTestKit.restart()

      suspendProbe.expectMessageType[SuspendManager.MayMove]
    }

    "open the door on reaching a served floor and block moves until it closes" in {
      val (esTestKit, operatorProbe, managerProbe, doormanProbe) = newTestKit()
      val order = orderAt("o-5", 3)

      esTestKit.runCommand(Controller.Process(Set(order)))
      esTestKit.runCommand(Controller.ChooseNext(Set(order)))
      operatorProbe.expectMessageType[Operator.Move]

      esTestKit.runCommand(Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Moving, Floor(3))))
      managerProbe.expectMessage(Manager.MarkDone("o-5"))
      doormanProbe.expectMessage(Doorman.Serve("lift-a", Floor(3)))
      esTestKit.getState().waiting shouldBe true

      esTestKit.runCommand(Controller.DoorClosed(Floor(3)))
      operatorProbe.expectMessageType[Operator.Move].command shouldBe Command.Stop()
    }

    "move again after a crash with the door open and no orders left" in {
      val (esTestKit, operatorProbe, _, doormanProbe) = newTestKit()
      val here = orderAt("o-6", 0)

      esTestKit.runCommand(Controller.Process(Set(here)))
      operatorProbe.expectMessageType[Operator.Move]
      esTestKit.runCommand(Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Stopped, Floor(0))))
      doormanProbe.expectMessageType[Doorman.Serve]
      esTestKit.getState().waiting shouldBe true

      esTestKit.restart()
      doormanProbe.expectMessage(Doorman.BoardTimeout("lift-a", Floor(0)))
      eventually(esTestKit.getState().waiting shouldBe false)

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-7", 4))))
      operatorProbe.expectMessageType[Operator.Move].command shouldBe Command.Go(Direction.Up)
    }

    "resume when the Doorman never reports the door closed" in {
      val (esTestKit, operatorProbe, _, doormanProbe) = newTestKit(doorDeadline = 200.millis)

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-8", 3), orderAt("o-9", 7))))
      operatorProbe.expectMessageType[Operator.Move]
      esTestKit.runCommand(Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Moving, Floor(3))))
      doormanProbe.expectMessageType[Doorman.Serve]

      operatorProbe.expectMessageType[Operator.Move].command shouldBe Command.Go(Direction.Up)
      doormanProbe.expectMessage(Doorman.BoardTimeout("lift-a", Floor(3)))
    }

    "ignore a DoorClosed that belongs to no open door" in {
      val (esTestKit, operatorProbe, _, _) = newTestKit()

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-10", 5))))
      operatorProbe.expectMessageType[Operator.Move]

      esTestKit.runCommand(Controller.DoorClosed(Floor(0))).events shouldBe empty
      esTestKit.getState().waiting shouldBe true
    }

    "ignore a late DoorClosed from another floor" in {
      val (esTestKit, operatorProbe, _, doormanProbe) = newTestKit()

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-14", 3), orderAt("o-15", 7))))
      operatorProbe.expectMessageType[Operator.Move]
      esTestKit.runCommand(Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Moving, Floor(3))))
      doormanProbe.expectMessageType[Doorman.Serve]

      esTestKit.runCommand(Controller.DoorClosed(Floor(2))).events shouldBe empty
      esTestKit.runCommand(Controller.DoorClosed(Floor(3))).events should contain(Controller.WaitingSet(false))
    }

    "apply the answer to a move once, also when the move was sent twice" in {
      val (esTestKit, operatorProbe, _, _) = newTestKit()

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-16", 5))))
      val first = operatorProbe.expectMessageType[Operator.Move]
      val answer = Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Moving, Floor(1)), Some(first.state))

      esTestKit.runCommand(answer)
      operatorProbe.expectMessageType[Operator.Move].state shouldBe answer.state

      esTestKit.runCommand(answer).events shouldBe empty
      operatorProbe.expectNoMessage(300.millis)
    }

    "keep one move loop when an answer from before the crash arrives after recovery" in {
      val gate = createTestProbe[SuspendManager.Command]()
      val (esTestKit, operatorProbe, _, _) = newTestKit(gate.ref)
      def allow(ask: SuspendManager.MayMove): Unit = ask.replyTo ! SuspendManager.Decision(true)

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-17", 5))))
      allow(gate.expectMessageType[SuspendManager.MayMove])
      val sent = operatorProbe.expectMessageType[Operator.Move]

      esTestKit.restart()
      val afterRecovery = gate.expectMessageType[SuspendManager.MayMove]
      val moved = ElevatorState(Direction.Up, Motion.Moving, Floor(1))
      esTestKit.runCommand(Controller.MarkExecuted(moved, Some(sent.state)))
      gate.expectMessage(SuspendManager.Arrived("lift-a", Floor(1)))
      val afterAnswer = gate.expectMessageType[SuspendManager.MayMove]

      allow(afterRecovery)
      allow(afterAnswer)
      operatorProbe.expectMessageType[Operator.Move].state shouldBe moved
      operatorProbe.expectNoMessage(300.millis)
    }

    "wait for the answer to its newest question, also when an older one times out" in {
      val gate = createTestProbe[SuspendManager.Command]()
      val (esTestKit, operatorProbe, _, doormanProbe) = newTestKit(gate.ref)

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-22", 1), orderAt("o-23", 7))))
      gate.expectMessageType[SuspendManager.MayMove]
      esTestKit.restart()
      gate.expectMessageType[SuspendManager.MayMove]
      esTestKit.runCommand(Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Moving, Floor(1))))
      gate.expectMessage(SuspendManager.Arrived("lift-a", Floor(1)))
      doormanProbe.fishForMessage(3.seconds)(m => if m.isInstanceOf[Doorman.Serve] then FishingOutcomes.complete else FishingOutcomes.continue)
      esTestKit.runCommand(Controller.DoorClosed(Floor(1)))
      val newest = gate.expectMessageType[SuspendManager.MayMove]

      esTestKit.runCommand(Controller.MoveRetry(ask = 1)).events shouldBe empty
      gate.expectNoMessage(300.millis)

      newest.replyTo ! SuspendManager.Decision(true)
      operatorProbe.expectMessageType[Operator.Move].command shouldBe Command.Go(Direction.Up)
    }

    "not move while the door is open" in {
      val gate = createTestProbe[SuspendManager.Command]()
      val (esTestKit, operatorProbe, _, doormanProbe) = newTestKit(gate.ref)

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-18", 1), orderAt("o-19", 7))))
      val ask = gate.expectMessageType[SuspendManager.MayMove]
      esTestKit.runCommand(Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Moving, Floor(1))))
      doormanProbe.expectMessageType[Doorman.Serve]

      ask.replyTo ! SuspendManager.Decision(true)
      esTestKit.runCommand(Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Moving, Floor(2)))).events shouldBe empty
      operatorProbe.expectNoMessage(300.millis)
    }

    "publish the recovered state, so the live view does not keep an old one" in {
      val published = new java.util.concurrent.ConcurrentLinkedQueue[ElevatorStateDto]()
      val (esTestKit, _, _, _) = newTestKit(createTestProbe[SuspendManager.Command]().ref, published.add)

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-20", 3))))
      esTestKit.runCommand(Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Stopped, Floor(3))))
      published.clear()

      esTestKit.restart()
      eventually(published.asScala.headOption shouldBe Some(ElevatorStateDto("lift-a", "Up", "Stopped", 3)))
    }

    "take the suspended sign down when the gate opens and there is nothing to do" in {
      val published = new java.util.concurrent.ConcurrentLinkedQueue[ElevatorStateDto]()
      val gate = createTestProbe[SuspendManager.Command]()
      val (esTestKit, _, _, _) = newTestKit(gate.ref, published.add)

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-21", 0))))
      gate.expectMessageType[SuspendManager.MayMove]
      esTestKit.runCommand(Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Stopped, Floor(0))))
      esTestKit.restart()
      eventually(published.asScala.lastOption.map(_.suspended) shouldBe Some(true))

      esTestKit.runCommand(Controller.MoveDecision(true, ask = 1)).events should contain(Controller.WaitingSet(false))
      published.asScala.last.suspended shouldBe false
    }

    "send the move again when the Operator never answers" in {
      val (esTestKit, operatorProbe, _, _) = newTestKit(moveDeadline = 200.millis)

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-11", 5))))
      val lost = operatorProbe.expectMessageType[Operator.Move]

      operatorProbe.expectMessage(lost)
    }

    "not repeat a move the Operator already answered" in {
      val (esTestKit, operatorProbe, _, doormanProbe) = newTestKit(moveDeadline = 200.millis)

      esTestKit.runCommand(Controller.Process(Set(orderAt("o-12", 3), orderAt("o-13", 7))))
      operatorProbe.expectMessageType[Operator.Move]
      esTestKit.runCommand(Controller.MarkExecuted(ElevatorState(Direction.Up, Motion.Moving, Floor(3))))
      doormanProbe.expectMessageType[Doorman.Serve]

      operatorProbe.expectNoMessage(500.millis)
    }

    "release the waiting flag on MoveRetry so a failed ask does not strand the car" in {
      val (esTestKit, _, _, _) = newTestKit(createTestProbe[SuspendManager.Command]().ref)
      val order = orderAt("o-4", 6)

      esTestKit.runCommand(Controller.Process(Set(order)))
      esTestKit.runCommand(Controller.ChooseNext(Set(order)))
      esTestKit.getState().waiting shouldBe true

      esTestKit.runCommand(Controller.MoveRetry(ask = 1)).events should contain(Controller.WaitingSet(false))
    }
  }
}
