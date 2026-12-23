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
import pl.feelcodes.elevator.app.actors.Manager
import pl.feelcodes.elevator.common.events.ManagerEvents

import java.time.Instant
import scala.concurrent.{ExecutionContext, Future}

/** Builds two read tables from Manager order events, in one transaction: `order_status` (current status per
  * order id) and `order_history` (one row per order incarnation, keyed by the seqNr of its OrderCreated). */
object OrderStatusProjection {

  private val NumberOfInstances = 4

  private val UpsertCreatedSql =
    """INSERT INTO order_status (order_id, elevator_name, floor, status, created_at)
      |VALUES ($1, $2, $3, 'PROGRESS', $4)
      |ON CONFLICT (order_id) DO UPDATE SET
      |  elevator_name = $2,
      |  floor         = $3,
      |  status        = 'PROGRESS',
      |  created_at    = $4,
      |  done_at       = NULL""".stripMargin

  private val MarkDoneSql =
    "UPDATE order_status SET status = 'DONE', done_at = $2 WHERE order_id = $1"

  private val InsertIncarnationSql =
    """INSERT INTO order_history (order_id, created_seq_nr, elevator_name, floor, status, created_at)
      |VALUES ($1, $2, $3, $4, 'PROGRESS', $5)
      |ON CONFLICT (order_id, created_seq_nr) DO NOTHING""".stripMargin

  private val AttachCallsSql =
    """INSERT INTO order_history_call (call_id, order_id, created_seq_nr, attached_at)
      |SELECT c.call_id, h.order_id, h.created_seq_nr, $4
      |FROM unnest($3::text[]) AS c(call_id)
      |CROSS JOIN (
      |  SELECT order_id, max(created_seq_nr) AS created_seq_nr
      |  FROM order_history
      |  WHERE order_id = $1 AND created_seq_nr <= $2
      |  GROUP BY order_id) h
      |ON CONFLICT (call_id) DO NOTHING""".stripMargin

  private val MarkIncarnationDoneSql =
    """UPDATE order_history SET status = 'DONE', done_at = $3
      |WHERE order_id = $1
      |  AND created_seq_nr = (
      |    SELECT max(created_seq_nr) FROM order_history WHERE order_id = $1 AND created_seq_nr <= $2)""".stripMargin

  final case class Write(sql: String, params: Vector[AnyRef])

  def init(system: ActorSystem[?]): Unit = {
    val ranges = EventSourcedProvider.sliceRanges(system, R2dbcReadJournal.Identifier, NumberOfInstances)

    ShardedDaemonProcess(system).init(
      name = "order-status-projection",
      numberOfInstances = ranges.size,
      behaviorFactory = i => ProjectionBehavior(projection(system, ranges(i).min, ranges(i).max)),
      settings = ShardedDaemonProcessSettings(system).withRole(ElevatorStateProjection.ReadModelRole),
      stopMessage = Some(ProjectionBehavior.Stop)
    )
  }

  private def projection(system: ActorSystem[?], minSlice: Int, maxSlice: Int) = {
    given ActorSystem[?] = system

    val sourceProvider: SourceProvider[Offset, EventEnvelope[ManagerEvents.Event]] =
      EventSourcedProvider.eventsBySlices[ManagerEvents.Event](
        system,
        readJournalPluginId = R2dbcReadJournal.Identifier,
        entityType = Manager.TypeKey.name,
        minSlice = minSlice,
        maxSlice = maxSlice
      )

    R2dbcProjection.exactlyOnce(
      projectionId = ProjectionId("order-status", s"$minSlice-$maxSlice"),
      settings = None,
      sourceProvider = sourceProvider,
      handler = () => new Handler()
    )
  }

  private final class Handler extends R2dbcHandler[EventEnvelope[ManagerEvents.Event]] {
    override def process(session: R2dbcSession, envelope: EventEnvelope[ManagerEvents.Event]): Future[Done] =
      val statements = writes(envelope.event, entityId(envelope.persistenceId), envelope.sequenceNr, eventTime(envelope))
        .map(w => w.params.zipWithIndex.foldLeft(session.createStatement(w.sql)) { case (st, (p, i)) => st.bind(i, p) })
      session.update(statements).map(_ => Done)(ExecutionContext.parasitic)
  }

  def writes(event: ManagerEvents.Event, elevatorName: String, seqNr: Long, at: Instant): Vector[Write] =
    val seq = Long.box(seqNr)
    event match {
      case ManagerEvents.OrderCreated(orderId, floor, callIds, _, _) =>
        Vector(
          Write(UpsertCreatedSql, Vector(orderId, elevatorName, Int.box(floor), at)),
          Write(InsertIncarnationSql, Vector(orderId, seq, elevatorName, Int.box(floor), at)),
          Write(AttachCallsSql, Vector(orderId, seq, callIds.toArray, at))
        )

      case ManagerEvents.OrderExtended(orderId, callIds, _, _) =>
        Vector(Write(AttachCallsSql, Vector(orderId, seq, callIds.toArray, at)))

      case ManagerEvents.OrderDone(orderId) =>
        Vector(
          Write(MarkDoneSql, Vector(orderId, at)),
          Write(MarkIncarnationDoneSql, Vector(orderId, seq, at))
        )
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
