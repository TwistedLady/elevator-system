package pl.feelcodes.elevator.common.dto

import java.nio.charset.StandardCharsets

object Ids:
  val Rule: String = "must be 1-200 characters without '|' or control characters"

  def valid(id: String): Boolean =
    id != null && id.nonEmpty && id.length <= 200 && !id.exists(c => c == '|' || c.isControl) &&
      StandardCharsets.UTF_8.newEncoder.canEncode(id)
