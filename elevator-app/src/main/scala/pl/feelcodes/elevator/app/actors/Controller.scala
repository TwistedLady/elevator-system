package pl.feelcodes.elevator.app.actors

import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.scaladsl.{EntityRef, EntityTypeKey}
import org.apache.pekko.persistence.typed.{PersistenceId, RecoveryCompleted}
import org.apache.pekko.persistence.typed.scaladsl.{Effect, EffectBuilder, EventSourcedBehavior, RetentionCriteria}
import org.apache.pekko.util.Timeout
import pl.feelcodes.elevator.common.core.domain.*
import pl.feelcodes.elevator.common.dto.ElevatorStateDto
import pl.feelcodes.elevator.common.protocol.ControllerProtocol
import pl.feelcodes.elevator.common.events.ControllerEvents
import pl.feelcodes.elevator.common.logic.ControllerLogic

import scala.concurrent.duration.*
import scala.util.{Failure, Success}

/** Owns movement: turns orders into moves via NextFloorStrategy and marks reached orders done. */
object Controller:
  export ControllerProtocol.*
  export ControllerEvents.*

  type State = ControllerLogic.State

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("Controller")

  def apply(elevatorName: String,
            operatorProvider: String => EntityRef[Operator.Command],
            managerProvider: String => EntityRef[Manager.Command],
            suspendManager: ActorRef[SuspendManager.Command],
            doormanProvider: String => EntityRef[Doorman.Command],
            publish: ElevatorStateDto => Unit,
            doorDeadline: FiniteDuration = 10.seconds,
            moveDeadline: FiniteDuration = 15.seconds): Behavior[Command] =
    Behaviors.setup { context =>
      Behaviors.withTimers { timers =>

      given Timeout = SuspendDwell.duration + 2.seconds
      val SuspendRevealDelay = 500.millis

      var lastAsk = 0L

      def requestMove(s: State): Unit =
        lastAsk += 1
        val ask = lastAsk
        timers.startSingleTimer("suspend-reveal", RevealSuspended, SuspendRevealDelay)
        context.ask(suspendManager, SuspendManager.MayMove(s.elevatorName, s.elevatorState, _)) {
          case Success(SuspendManager.Decision(allowed)) => MoveDecision(allowed, ask)
          case Failure(_)                                => MoveRetry(ask)
        }

      def doorOpen: Boolean = timers.isTimerActive("door-deadline")

      def awaitsMove(s: State, from: Option[ElevatorState]): Boolean =
        s.waiting && !doorOpen && from.forall(_ == s.elevatorState)

      def awaitsDecision(s: State, ask: Long = lastAsk): Boolean =
        s.waiting && ask == lastAsk && !doorOpen && !timers.isTimerActive("move-deadline")

      def release(): EffectBuilder[Event, State] =
        timers.cancel("door-deadline")
        Effect.persist(WaitingSet(false)).thenRun((s: State) => context.self ! ChooseNext(s.orders))

      def closeDoor(s: State): Unit =
        doormanProvider(s.elevatorName) ! Doorman.BoardTimeout(s.elevatorName, s.elevatorState.floor)

      def publishState(s: State, suspended: Boolean): Unit =
        publish(ElevatorStateDto(s.elevatorName,
          s.elevatorState.direction.toString, s.elevatorState.motion.toString,
          s.elevatorState.floor.num, suspended))

      // A car held on the gate is physically stopped (it hasn't issued the next move yet), so
      // publish Stopped — never Moving-with-suspended, which would flash [↑] and S together.
      def publishHeld(s: State): Unit =
        publish(ElevatorStateDto(s.elevatorName,
          s.elevatorState.direction.toString, Motion.Stopped.toString,
          s.elevatorState.floor.num, suspended = true))

      EventSourcedBehavior[Command, Event, State](
        persistenceId = PersistenceId.of(TypeKey.name, elevatorName),
        emptyState = ControllerLogic.State.initial(elevatorName),
        commandHandler = (state, msg) =>
          msg match
            case Process(orders) =>
              Effect.persist(ControllerLogic.addUniqueOrders(state, orders))
                .thenRun(s => context.self ! ChooseNext(s.orders))

            case MarkExecuted(_, from) if !awaitsMove(state, from) =>
              Effect.none

            case MarkExecuted(newState, _) =>
              timers.cancel("move-deadline")
              val served = state.orders.filter(_.floor == newState.floor)
              Effect.persist(ControllerLogic.arrival(newState, served.nonEmpty)).thenRun { s =>
                publish(ElevatorStateDto(s.elevatorName,
                  newState.direction.toString, newState.motion.toString, newState.floor.num))
                suspendManager ! SuspendManager.Arrived(s.elevatorName, newState.floor)
                served.foreach(o => managerProvider(s.elevatorName) ! Manager.MarkDone(o.id))
                if served.nonEmpty then
                  timers.startSingleTimer("door-deadline", DoorDeadline, doorDeadline)
                  doormanProvider(s.elevatorName) ! Doorman.Serve(s.elevatorName, newState.floor)
                else context.self ! ChooseNext(s.orders)
              }

            case DoorClosed(floor) =>
              if doorOpen && floor == state.elevatorState.floor then release() else Effect.none

            case DoorDeadline =>
              release().thenRun(closeDoor)

            case ChooseNext(orders) =>
              if ControllerLogic.shouldAct(state, orders) then
                Effect.persist(WaitingSet(true)).thenRun(s => requestMove(s))
              else Effect.none

            case RevealSuspended =>
              Effect.none.thenRun(s => if awaitsDecision(s) then publishHeld(s))

            case MoveDecision(_, ask) if !awaitsDecision(state, ask) =>
              Effect.none

            case MoveRetry(ask) if !awaitsDecision(state, ask) =>
              Effect.none

            case MoveDecision(allowed, _) =>
              timers.cancel("suspend-reveal")
              if allowed then
                ControllerLogic.nextCommand(state, state.orders) match
                  case Some(command) =>
                    Effect.none.thenRun { s =>
                      timers.startSingleTimer("move-deadline", MoveDeadline, moveDeadline)
                      operatorProvider(s.elevatorName) ! Operator.Move(s.elevatorName, s.elevatorState, command)
                    }
                  case None => Effect.persist(WaitingSet(false)).thenRun(s => publishState(s, suspended = false))
              else Effect.persist(WaitingSet(false)).thenRun(s => publishState(s, suspended = false))

            case MoveDeadline =>
              Effect.none.thenRun(s => if s.waiting then requestMove(s))

            case MoveRetry(_) =>
              timers.cancel("suspend-reveal")
              Effect.persist(WaitingSet(false)).thenRun(s => context.self ! ChooseNext(s.orders))
        ,
        eventHandler = ControllerLogic.evolve
      ).receiveSignal {
        case (state, RecoveryCompleted) =>
          publishState(state, suspended = false)
          if state.waiting then
            closeDoor(state)
            requestMove(state)
          else context.self ! ChooseNext(state.orders)
      }.withTagger {
        case _: ElevatorStateUpdated => Set("controller-state")
        case _                       => Set.empty
      }.withRetention(RetentionCriteria.snapshotEvery(numberOfEvents = 100, keepNSnapshots = 2))
      }
    }
