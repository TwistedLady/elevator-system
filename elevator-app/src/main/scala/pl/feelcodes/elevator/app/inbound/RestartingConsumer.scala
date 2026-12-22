package pl.feelcodes.elevator.app.inbound

import org.apache.pekko.Done
import org.apache.pekko.actor.CoordinatedShutdown
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.stream.scaladsl.{Flow, RestartSource, Sink, Source}
import org.apache.pekko.stream.{KillSwitches, RestartSettings}

import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}

object RestartingConsumer {
  val Backoff: RestartSettings = RestartSettings(1.second, 30.seconds, 0.2)

  def run[A](system: ActorSystem[?], name: String, source: () => Source[A, ?], process: Flow[A, ?, ?],
             backoff: RestartSettings = Backoff): Future[Done] = {
    given ActorSystem[?] = system
    given ExecutionContext = system.executionContext

    val killSwitch = KillSwitches.shared(name)

    val done = RestartSource
      .onFailuresWithBackoff(backoff) { () =>
        source().via(killSwitch.flow).via(process).mapError { case ex =>
          system.log.warn(s"$name failed, restarting", ex)
          ex
        }
      }
      .runWith(Sink.ignore)

    done.failed.foreach(ex => system.log.error("Kafka stream failed", ex))

    CoordinatedShutdown(system).addTask(CoordinatedShutdown.PhaseServiceUnbind, s"stop-$name") { () =>
      killSwitch.shutdown()
      done.recover { case _ => Done }
    }
    done
  }
}
