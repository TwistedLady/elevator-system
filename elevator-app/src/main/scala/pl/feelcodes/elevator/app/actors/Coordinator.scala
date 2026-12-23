package pl.feelcodes.elevator.app.actors

import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.cluster.sharding.typed.scaladsl.{EntityRef, EntityTypeKey}
import org.apache.pekko.persistence.typed.PersistenceId
import org.apache.pekko.persistence.typed.scaladsl.{Effect, EffectBuilder, EventSourcedBehavior, RetentionCriteria}
import pl.feelcodes.elevator.common.core.domain.Call
import pl.feelcodes.elevator.common.dto.CallStateDto
import pl.feelcodes.elevator.common.protocol.CoordinatorProtocol
import pl.feelcodes.elevator.common.events.CoordinatorEvents
import pl.feelcodes.elevator.common.events.CoordinatorEvents.{CallAssigned, CallDone, CallReceived}
import pl.feelcodes.elevator.common.logic.CoordinatorLogic

/** Owns call status: receives calls, hands them to the Manager, tracks each call to done. */
object Coordinator:
  export CoordinatorProtocol.*

  final case class Accept(calls: List[Call], replyTo: ActorRef[Accepted]) extends Command
  final case class Accepted(calls: Int)

  type State = CoordinatorLogic.State

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("Coordinator")

  def apply(elevatorName: String,
            managerProvider: String => EntityRef[Manager.Command],
            passengerManagerProvider: String => EntityRef[PassengerManager.Command],
            publish: CallStateDto => Unit): Behavior[Command] =

    def receive(calls: List[Call]): EffectBuilder[CoordinatorEvents.Event, State] =
      Effect.persist(calls.map(c => CallReceived(c.id, c.floor.num))).thenRun { (_: State) =>
        calls.foreach(c => publish(CallStateDto(c.id, elevatorName, c.floor.num, "PROGRESS")))
        val (identified, anonymous) = calls.partition(_.passengerId.isDefined)
        if anonymous.nonEmpty then managerProvider(elevatorName) ! Manager.Combine(anonymous)
        identified.foreach(c => passengerManagerProvider(c.passengerId.get) ! PassengerManager.Route(elevatorName, c))
      }

    EventSourcedBehavior[Command, CoordinatorEvents.Event, State](
      persistenceId = PersistenceId.of(TypeKey.name, elevatorName),
      emptyState = CoordinatorLogic.State.empty,
      commandHandler = (state, msg) =>
        msg match
          case Handle(calls) =>
            receive(calls)

          case Accept(calls, replyTo) =>
            receive(calls).thenRun(_ => replyTo ! Accepted(calls.size))

          case AssignOrder(callId, orderId) =>
            Effect.persist(CallAssigned(callId, orderId))

          case MarkDone(callId) =>
            Effect.persist(CallDone(callId)).thenRun { _ =>
              publish(CallStateDto(callId, elevatorName, state.calls.getOrElse(callId, -1), "DONE"))
            }
      ,
      eventHandler = CoordinatorLogic.evolve
    ).withRetention(RetentionCriteria.snapshotEvery(numberOfEvents = 100, keepNSnapshots = 2))
