package pl.feelcodes.elevator.app.readside

import org.apache.pekko.Done
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.sharding.typed.ShardedDaemonProcessSettings
import org.apache.pekko.cluster.sharding.typed.scaladsl.ShardedDaemonProcess
import org.apache.pekko.persistence.query.{Offset, TimestampOffset}
import org.apache.pekko.persistence.query.typed.EventEnvelope
import org.apache.pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import org.apache.pekko.projection.eventsourced.scaladsl.EventSourcedProvider
import org.apache.pekko.projection.r2dbc.scaladsl.{R2dbcHandler, R2dbcProjection, R2dbcSession}
import org.apache.pekko.projection.scaladsl.SourceProvider
import org.apache.pekko.projection.{ProjectionBehavior, ProjectionId}
import pl.feelcodes.elevator.app.actors.Coordinator
import pl.feelcodes.elevator.common.events.CoordinatorEvents

import java.time.Instant
import scala.concurrent.{ExecutionContext, Future}

/** Builds the `call_status` read table from Coordinator call events, for status queries. */
object CallStatusProjection {

  private val NumberOfInstances = 4

  private val UpsertReceivedSql =
    """INSERT INTO call_status (call_id, elevator_name, floor, status, created_at)
      |VALUES ($1, $2, $3, 'PROGRESS', $4)
      |ON CONFLICT (call_id) DO UPDATE SET
      |  elevator_name = $2,
      |  floor         = $3""".stripMargin

  private val AssignSql =
    "UPDATE call_status SET order_id = $2 WHERE call_id = $1"

  private val MarkDoneSql =
    "UPDATE call_status SET status = 'DONE', done_at = $2 WHERE call_id = $1 AND status <> 'DONE'"

  final case class Write(sql: String, params: Vector[AnyRef])

  def init(system: ActorSystem[?]): Unit = {
    val ranges = EventSourcedProvider.sliceRanges(system, R2dbcReadJournal.Identifier, NumberOfInstances)

    ShardedDaemonProcess(system).init(
      name = "call-status-projection",
      numberOfInstances = ranges.size,
      behaviorFactory = i => ProjectionBehavior(projection(system, ranges(i).min, ranges(i).max)),
      settings = ShardedDaemonProcessSettings(system).withRole(ElevatorStateProjection.ReadModelRole),
      stopMessage = Some(ProjectionBehavior.Stop)
    )
  }

  private def projection(system: ActorSystem[?], minSlice: Int, maxSlice: Int) = {
    given ActorSystem[?] = system

    val sourceProvider: SourceProvider[Offset, EventEnvelope[CoordinatorEvents.Event]] =
      EventSourcedProvider.eventsBySlices[CoordinatorEvents.Event](
        system,
        readJournalPluginId = R2dbcReadJournal.Identifier,
        entityType = Coordinator.TypeKey.name,
        minSlice = minSlice,
        maxSlice = maxSlice
      )

    R2dbcProjection.exactlyOnce(
      projectionId = ProjectionId("call-status", s"$minSlice-$maxSlice"),
      settings = None,
      sourceProvider = sourceProvider,
      handler = () => new Handler()
    )
  }

  private final class Handler extends R2dbcHandler[EventEnvelope[CoordinatorEvents.Event]] {
    override def process(session: R2dbcSession, envelope: EventEnvelope[CoordinatorEvents.Event]): Future[Done] =
      val w = write(envelope.event, entityId(envelope.persistenceId), eventTime(envelope))
      val statement = w.params.zipWithIndex.foldLeft(session.createStatement(w.sql)) { case (st, (p, i)) => st.bind(i, p) }
      session.updateOne(statement).map(_ => Done)(ExecutionContext.parasitic)
  }

  def write(event: CoordinatorEvents.Event, elevatorName: String, at: Instant): Write =
    event match {
      case CoordinatorEvents.CallReceived(callId, floor) =>
        Write(UpsertReceivedSql, Vector(callId, elevatorName, Int.box(floor), at))

      case CoordinatorEvents.CallAssigned(callId, orderId) =>
        Write(AssignSql, Vector(callId, orderId))

      case CoordinatorEvents.CallDone(callId) =>
        Write(MarkDoneSql, Vector(callId, at))
    }

  private def eventTime(envelope: EventEnvelope[?]): Instant =
    envelope.offset match {
      case t: TimestampOffset => t.timestamp
      case _                  => Instant.ofEpochMilli(envelope.timestamp)
    }

  private def entityId(persistenceId: String): String =
    persistenceId.split("\\|", 2) match {
      case Array(_, id) => id
      case _            => persistenceId
    }
}
