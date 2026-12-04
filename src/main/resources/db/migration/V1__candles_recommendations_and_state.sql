CREATE TABLE stored_candle (
    run_id text NOT NULL,
    instrument text NOT NULL,
    trading_date text NOT NULL DEFAULT '',
    sequence_number bigint NOT NULL,
    open_price double precision NOT NULL,
    high_price double precision NOT NULL,
    low_price double precision NOT NULL,
    close_price double precision NOT NULL,
    volume double precision NOT NULL,
    candle_time text,
    session_phase text,
    timeframe text,
    PRIMARY KEY (run_id, instrument, trading_date, sequence_number)
);

CREATE TABLE instrument_cursor (
    run_id text NOT NULL,
    instrument text NOT NULL,
    last_sequence_number bigint NOT NULL,
    PRIMARY KEY (run_id, instrument)
);

CREATE TABLE strategy_position (
    run_id text NOT NULL,
    instrument text NOT NULL,
    trading_date text NOT NULL,
    lots integer NOT NULL,
    entry_sequence bigint NOT NULL,
    stop_price double precision,
    target_price double precision,
    PRIMARY KEY (run_id, instrument, trading_date)
);

CREATE TABLE camp_journal (
    run_id text NOT NULL,
    instrument text NOT NULL,
    camp text NOT NULL,
    results double precision[] NOT NULL,
    PRIMARY KEY (run_id, instrument, camp)
);

CREATE TABLE camp_exit (
    run_id text NOT NULL,
    instrument text NOT NULL,
    exit_id text NOT NULL,
    PRIMARY KEY (run_id, instrument, exit_id)
);

CREATE TABLE recommendation_outbox (
    source_event_id text PRIMARY KEY,
    event_id text NOT NULL,
    correlation_id text NOT NULL,
    run_id text NOT NULL,
    instrument text NOT NULL,
    sequence_number bigint NOT NULL,
    signal text NOT NULL,
    confidence double precision NOT NULL,
    suggested_quantity integer NOT NULL,
    data_quality text NOT NULL,
    reason text NOT NULL,
    processing_time_ms bigint NOT NULL,
    metadata text NOT NULL,
    published boolean NOT NULL DEFAULT false
);
