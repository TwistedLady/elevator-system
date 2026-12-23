package pl.feelcodes.elevator.bi

import java.sql.Timestamp
import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

/** The single fact table: correct grain tagging, derived durations, and the served
  * window hung onto CALL rows so the api can detect conflicts from them alone. */
class FactTableSpec extends AnyFunSuite with BeforeAndAfterAll {

  private var spark: SparkSession = _

  override def beforeAll(): Unit =
    spark = SparkSession.builder()
      .appName("fact-table-test")
      .master("local[1]")
      .config("spark.ui.enabled", "false")
      .config("spark.sql.shuffle.partitions", "1")
      .getOrCreate()

  override def afterAll(): Unit =
    if (spark != null) spark.stop()

  private def ts(s: String): Timestamp = Timestamp.valueOf(s)

  private def mileage(rows: (String, Long)*) = {
    val s = spark; import s.implicits._
    rows.map { case (e, m) => MileageRow(e, m) }.toDS()
  }
  // order_id, created_seq_nr, elevator_name, floor, status, created_at, done_at
  private def orderHistory(rows: (String, Long, String, Int, String, Timestamp, Timestamp)*): DataFrame = {
    val s = spark; import s.implicits._
    rows.toSeq.toDF("order_id", "created_seq_nr", "elevator_name", "floor", "status", "created_at", "done_at")
  }
  // call_id, order_id, created_seq_nr, attached_at
  private def orderCalls(rows: (String, String, Long, Timestamp)*): DataFrame = {
    val s = spark; import s.implicits._
    rows.toSeq.toDF("call_id", "order_id", "created_seq_nr", "attached_at")
  }
  // call_id, elevator_name, floor, order_id, status, created_at, done_at
  private def callStatus(rows: (String, String, Int, String, String, Timestamp, Timestamp)*): DataFrame = {
    val s = spark; import s.implicits._
    rows.toSeq.toDF("call_id", "elevator_name", "floor", "order_id", "status", "created_at", "done_at")
  }
  private def calls(rows: (String, String)*): DataFrame = {
    val s = spark; import s.implicits._
    rows.toSeq.toDF("call_id", "passenger_id")
  }

  private def build(m: org.apache.spark.sql.Dataset[MileageRow], oh: DataFrame, oc: DataFrame, cs: DataFrame, c: DataFrame): Seq[Row] =
    FactTable.build(m, oh, oc, cs, c, spark).collect().toSeq

  private def secs(r: Row): Double = r.getAs[Double]("processing_seconds")

  test("tags one row per grain with the right measures") {
    val rows = build(
      mileage("e1" -> 12L),
      orderHistory(("o1", 1L, "e1", 3, "DONE", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:04"))),
      orderCalls(("c1", "o1", 1L, ts("2026-07-10 10:00:00"))),
      callStatus(("c1", "e1", 3, "o1", "DONE", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:02.5"))),
      calls("c1" -> "alice"))

    val byGrain = rows.groupBy(_.getAs[String]("grain")).map { case (g, rs) => g -> rs.size }
    assert(byGrain === Map("ELEVATOR" -> 1, "ORDER" -> 1, "CALL" -> 1))

    val elevator = rows.find(_.getAs[String]("grain") == "ELEVATOR").get
    assert(elevator.getAs[Long]("floors_travelled") === 12L)

    val order = rows.find(_.getAs[String]("grain") == "ORDER").get
    assert(order.getAs[Boolean]("is_done"))
    assert(secs(order) === 4.0)

    val call = rows.find(_.getAs[String]("grain") == "CALL").get
    assert(call.getAs[String]("passenger_id") === "alice")
    assert(secs(call) === 2.5) // call latency: received -> done
  }

  test("CALL rows carry the served window of the order that served them (for conflict detection)") {
    val rows = build(
      mileage("e1" -> 0L),
      orderHistory(("o1", 1L, "e1", 5, "DONE", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:09"))),
      orderCalls(("c1", "o1", 1L, ts("2026-07-10 10:00:00"))),
      callStatus(("c1", "e1", 5, "o1", "DONE", ts("2026-07-10 10:00:01"), ts("2026-07-10 10:00:09"))),
      calls("c1" -> "bob"))

    val call = rows.find(_.getAs[String]("grain") == "CALL").get
    assert(call.getAs[Timestamp]("served_from") === ts("2026-07-10 10:00:00")) // order created
    assert(call.getAs[Timestamp]("served_to") === ts("2026-07-10 10:00:09"))   // order done
  }

  test("a call that joins an open order is served from the moment it joined, not from the order's start") {
    val rows = build(
      mileage("e2" -> 0L),
      orderHistory(("o2", 1L, "e2", 5, "DONE", ts("2026-07-10 10:00:01"), ts("2026-07-10 10:00:20"))),
      orderCalls(("bob-1", "o2", 1L, ts("2026-07-10 10:00:01")), ("alice-2", "o2", 1L, ts("2026-07-10 10:00:10"))),
      callStatus(
        ("bob-1", "e2", 5, "o2", "DONE", ts("2026-07-10 10:00:01"), ts("2026-07-10 10:00:20")),
        ("alice-2", "e2", 5, "o2", "DONE", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:20"))),
      calls("bob-1" -> "bob", "alice-2" -> "alice"))

    val from = rows.filter(_.getAs[String]("grain") == "CALL")
      .map(r => r.getAs[String]("call_id") -> r.getAs[Timestamp]("served_from")).toMap
    assert(from === Map("bob-1" -> ts("2026-07-10 10:00:01"), "alice-2" -> ts("2026-07-10 10:00:10")))
  }

  test("a frozen call (no order) and an anonymous call still produce CALL rows with nulls") {
    val rows = build(
      mileage("e1" -> 0L),
      orderHistory(),
      orderCalls(),
      callStatus(
        ("c1", "e1", 2, null.asInstanceOf[String], "PROGRESS", ts("2026-07-10 10:00:00"), null.asInstanceOf[Timestamp]),
        ("c2", "e1", 4, null.asInstanceOf[String], "PROGRESS", ts("2026-07-10 10:00:00"), null.asInstanceOf[Timestamp])),
      calls("c1" -> "carol")) // c2 anonymous (absent from calls topic)

    val callRows = rows.filter(_.getAs[String]("grain") == "CALL")
    assert(callRows.size === 2)
    val c1 = callRows.find(_.getAs[String]("call_id") == "c1").get
    assert(c1.getAs[String]("passenger_id") === "carol")
    assert(c1.isNullAt(c1.fieldIndex("served_from")))       // no order -> no served window
    assert(c1.isNullAt(c1.fieldIndex("processing_seconds"))) // not done -> no duration
    val c2 = callRows.find(_.getAs[String]("call_id") == "c2").get
    assert(c2.isNullAt(c2.fieldIndex("passenger_id")))       // anonymous
  }

  test("a call delivered twice by Kafka is still one CALL row") {
    val rows = build(
      mileage("e1" -> 0L),
      orderHistory(),
      orderCalls(),
      callStatus(("c1", "e1", 3, "o1", "DONE", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:02"))),
      calls("c1" -> "alice", "c1" -> "alice"))

    assert(rows.count(_.getAs[String]("grain") == "CALL") === 1)
  }

  private val none = null.asInstanceOf[Timestamp]

  test("the same floor served three times gives three ORDER rows for one recycled order id") {
    val rows = build(
      mileage("e1" -> 0L),
      orderHistory(
        ("o1", 1L, "e1", 3, "DONE", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:04")),
        ("o1", 3L, "e1", 3, "DONE", ts("2026-07-10 11:00:00"), ts("2026-07-10 11:00:05")),
        ("o1", 5L, "e1", 3, "DONE", ts("2026-07-10 12:00:00"), ts("2026-07-10 12:00:06"))),
      orderCalls(),
      callStatus(),
      calls())

    val orders = rows.filter(_.getAs[String]("grain") == "ORDER")
    assert(orders.map(_.getAs[String]("order_id")) === Seq("o1", "o1", "o1"))
    assert(orders.map(secs).sorted === Seq(4.0, 5.0, 6.0))
  }

  test("each call gets the window of its own incarnation, once, not the latest one with that id") {
    val rows = build(
      mileage("e1" -> 0L),
      orderHistory(
        ("o1", 1L, "e1", 3, "DONE", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:04")),
        ("o1", 3L, "e1", 3, "DONE", ts("2026-07-10 11:00:00"), ts("2026-07-10 11:00:05"))),
      orderCalls(("c1", "o1", 1L, ts("2026-07-10 10:00:00")), ("c2", "o1", 3L, ts("2026-07-10 11:00:00"))),
      callStatus(
        ("c1", "e1", 3, "o1", "DONE", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:04")),
        ("c2", "e1", 3, "o1", "DONE", ts("2026-07-10 11:00:00"), ts("2026-07-10 11:00:05"))),
      calls("c1" -> "alice", "c2" -> "alice"))

    val windows = rows.filter(_.getAs[String]("grain") == "CALL")
      .map(r => (r.getAs[String]("call_id"), r.getAs[Timestamp]("served_from"), r.getAs[Timestamp]("served_to")))
    assert(windows.sortBy(_._1) === Seq(
      ("c1", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:04")),
      ("c2", ts("2026-07-10 11:00:00"), ts("2026-07-10 11:00:05"))))
  }

  test("an unfinished incarnation is not done and leaves its call's window open") {
    val rows = build(
      mileage("e1" -> 0L),
      orderHistory(
        ("o1", 1L, "e1", 3, "DONE", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:04")),
        ("o1", 3L, "e1", 3, "PROGRESS", ts("2026-07-10 11:00:00"), none)),
      orderCalls(("c2", "o1", 3L, ts("2026-07-10 11:00:00"))),
      callStatus(("c2", "e1", 3, "o1", "PROGRESS", ts("2026-07-10 11:00:00"), none)),
      calls("c2" -> "alice"))

    assert(rows.filter(_.getAs[String]("grain") == "ORDER").map(_.getAs[Boolean]("is_done")).sorted === Seq(false, true))
    val call = rows.find(_.getAs[String]("grain") == "CALL").get
    assert(call.getAs[Timestamp]("served_from") === ts("2026-07-10 11:00:00"))
    assert(call.isNullAt(call.fieldIndex("served_to")))
  }

  test("a call whose incarnation is not in the history yet keeps its order id but has no window") {
    val rows = build(
      mileage("e1" -> 0L),
      orderHistory(("o1", 1L, "e1", 3, "DONE", ts("2026-07-10 10:00:00"), ts("2026-07-10 10:00:04"))),
      orderCalls(("c9", "o1", 3L, ts("2026-07-10 11:00:00"))),
      callStatus(("c9", "e1", 3, "o1", "PROGRESS", ts("2026-07-10 11:00:00"), none)),
      calls("c9" -> "alice"))

    val call = rows.find(_.getAs[String]("grain") == "CALL").get
    assert(call.getAs[String]("order_id") === "o1")
    assert(call.isNullAt(call.fieldIndex("served_from")))
  }
}
