package pl.feelcodes.elevator.app.inbound

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.stream.RestartSettings
import org.apache.pekko.stream.scaladsl.{Flow, Source}
import org.scalatest.wordspec.AnyWordSpecLike

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

final class RestartingConsumerTests extends ScalaTestWithActorTestKit with AnyWordSpecLike {

  "RestartingConsumer" should {

    "resubscribe after a failure instead of dying" in {
      val attempts = AtomicInteger()
      val probe = createTestProbe[Int]()
      val source = () =>
        val attempt = attempts.incrementAndGet()
        if attempt < 3 then Source.failed[Int](RuntimeException("broker blip")) else Source.single(attempt)

      val done = RestartingConsumer.run(system, "test-consumer", source,
        Flow[Int].map { n => probe.ref ! n; n }, RestartSettings(10.millis, 50.millis, 0))

      probe.expectMessage(3)
      done.futureValue
      attempts.get shouldBe 3
    }
  }
}
