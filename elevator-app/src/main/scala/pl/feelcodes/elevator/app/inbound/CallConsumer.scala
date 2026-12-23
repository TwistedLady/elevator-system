package pl.feelcodes.elevator.app.inbound

import com.typesafe.config.Config
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.common.serialization.{ByteArrayDeserializer, StringDeserializer}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.sharding.typed.scaladsl.EntityRef
import org.apache.pekko.kafka.ConsumerMessage.CommittableMessage
import org.apache.pekko.kafka.scaladsl.{Committer, Consumer}
import org.apache.pekko.kafka.{CommitterSettings, ConsumerSettings, Subscriptions}
import org.apache.pekko.stream.scaladsl.Flow
import org.apache.pekko.util.Timeout
import pl.feelcodes.elevator.app.actors.Coordinator
import pl.feelcodes.elevator.common.core.domain.{Call, Floor}
import pl.feelcodes.elevator.common.dto.{CallDto, Ids}
import pl.feelcodes.elevator.common.serializable.Json

import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.DurationConverters.*
import scala.util.{Success, Try}

/** Reads calls from Kafka in batches, dedups by call id, and hands each elevator its calls.
  * Drains in-flight calls on shutdown; uncommitted ones redeliver (at-least-once + dedup). */
object CallConsumer {
  private final case class ConsumerConf(bootstrapServers: String,
                                        groupId: String,
                                        callTopic: String,
                                        batchMaxSize: Int,
                                        batchInterval: FiniteDuration)

  def run(system: ActorSystem[?],
          coordinatorProvider: String => EntityRef[Coordinator.Command],
          dedup: CallDedup): Unit = {
    given ActorSystem[?] = system
    given ExecutionContext = system.executionContext

    val cfg = readConsumerConf(system.settings.config)

    val consumerSettings =
      ConsumerSettings(system, new StringDeserializer, new ByteArrayDeserializer)
        .withBootstrapServers(cfg.bootstrapServers)
        .withGroupId(cfg.groupId)
        .withProperty(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false")
        .withProperty(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")

    val committerSettings = CommitterSettings(system)

    given Timeout = 10.seconds

    def accept(elevatorName: String, calls: List[Call]): Future[Coordinator.Accepted] =
      coordinatorProvider(elevatorName).ask(Coordinator.Accept(calls, _))

    val process =
      Flow[CommittableMessage[String, Array[Byte]]]
        .groupedWithin(cfg.batchMaxSize, cfg.batchInterval)
        .mapAsync(1) { msgs =>
          val calls = msgs.flatMap { msg =>
            decode(msg.record.value()).fold(
              ex => { system.log.warn(s"Skipping unreadable call at ${msg.record.topic}-${msg.record.partition}@${msg.record.offset}", ex); None },
              Some(_))
          }
          ingest(calls, dedup.alreadyProcessed, accept, dedup.markProcessed).map(_ => msgs.map(_.committableOffset))
        }
        .mapConcat(identity)
        .via(Committer.flow(committerSettings))

    RestartingConsumer.run(
      system,
      "call-consumer",
      () => Consumer.committableSource(consumerSettings, Subscriptions.topics(cfg.callTopic)),
      process)
  }

  def decode(value: Array[Byte]): Try[(String, Call)] = Try {
    val dto = Json.decode(value, classOf[CallDto])
    val ids = List(dto.id, dto.elevatorName) ++ Option(dto.passengerId)
    require(ids.forall(Ids.valid), s"id, elevatorName and passengerId ${Ids.Rule}")
    dto.elevatorName -> Call(dto.id, Floor(dto.floor), Option(dto.passengerId))
  }

  def ingest(calls: Seq[(String, Call)],
             alreadyProcessed: Set[String] => Future[Set[String]],
             accept: (String, List[Call]) => Future[Any],
             markProcessed: Set[String] => Future[Unit])(using ExecutionContext): Future[Unit] =
    for
      seen  <- alreadyProcessed(calls.map(_._2.id).toSet)
      fresh  = calls.filterNot((_, call) => seen(call.id)).distinctBy(_._2.id)
      groups = fresh.groupMap(_._1)(_._2).toList.flatMap((name, calls) => calls.grouped(100).map(name -> _))
      lifts <- Future.traverse(groups) { (elevatorName, batch) =>
                 accept(elevatorName, batch.toList)
                   .flatMap(_ => markProcessed(batch.map(_.id).toSet))
                   .transform(Success(_))
               }
      _     <- Future.fromTry(lifts.find(_.isFailure).getOrElse(Success(())))
    yield ()

  private def readConsumerConf(root: Config): ConsumerConf = {
    val cfg = root.getConfig("elevator.kafka")

    ConsumerConf(
      bootstrapServers = cfg.getString("bootstrap-servers"),
      groupId = cfg.getString("group-id"),
      callTopic = cfg.getString("call-topic"),
      batchMaxSize = cfg.getInt("call-batch-max-size"),
      batchInterval = cfg.getDuration("call-batch-interval").toScala
    )
  }
}
