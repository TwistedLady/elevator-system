CREATE TABLE IF NOT EXISTS order_history (
  order_id       VARCHAR(255) NOT NULL,
  created_seq_nr BIGINT       NOT NULL,
  elevator_name  VARCHAR(255) NOT NULL,
  floor          INT          NOT NULL,
  status         VARCHAR(16)  NOT NULL,
  created_at     TIMESTAMPTZ  NOT NULL,
  done_at        TIMESTAMPTZ,
  PRIMARY KEY (order_id, created_seq_nr)
);

CREATE TABLE IF NOT EXISTS order_history_call (
  call_id        VARCHAR(255) PRIMARY KEY,
  order_id       VARCHAR(255) NOT NULL,
  created_seq_nr BIGINT       NOT NULL,
  attached_at    TIMESTAMPTZ  NOT NULL
);
