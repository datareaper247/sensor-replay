create table if not exists reading (
    id bigint generated always as identity primary key,
    device text not null,
    boot text not null,
    seq integer not null check (seq > 0),
    measured_ms bigint not null,
    milli_c integer not null,
    received_at timestamptz not null default clock_timestamp(),
    unique (device, boot, seq)
);

create or replace function sensor_status(sensor text, through_id bigint)
returns jsonb language sql stable as $$
    with events as (
        select *, lag(seq, 1, 0) over (partition by boot order by seq) as previous
        from reading
        where device = sensor and (through_id is null or id <= through_id)
    ), latest as (
        select * from events order by measured_ms desc, id desc limit 1
    ), arrival as (
        select * from events order by id desc limit 1
    ), gaps as (
        select boot, previous + 1 as first, seq - 1 as last
        from events where seq - previous > 1
    )
    select jsonb_build_object(
        'device', sensor, 'through', a.id,
        'lastReceipt', a.received_at,
        'count', (select count(*) from events),
        'latest', jsonb_build_object(
            'boot', l.boot, 'seq', l.seq, 'measuredMs', l.measured_ms, 'milliC', l.milli_c
        ),
        'stale', to_timestamp(l.measured_ms / 1000.0) <
            (case when through_id is null then statement_timestamp() else a.received_at end)
            - interval '5 minutes',
        'gaps', coalesce((select jsonb_agg(g order by boot, first) from gaps g), '[]'::jsonb)
    ) from latest l cross join arrival a
    where through_id is null or a.id = through_id
$$;
