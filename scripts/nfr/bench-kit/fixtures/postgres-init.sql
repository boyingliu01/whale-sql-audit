-- Phase A/B 压测最小表结构（PostgreSQL 16）
-- 与 mysql-init.sql 保持同一逻辑结构，便于跨库对照。

CREATE TABLE IF NOT EXISTS t (
    id      INTEGER PRIMARY KEY,
    name    VARCHAR(32)  NOT NULL,
    payload VARCHAR(255) NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS t_child (
    id    INTEGER PRIMARY KEY,
    t_id  INTEGER NOT NULL,
    note  VARCHAR(64) NOT NULL DEFAULT ''
);

CREATE INDEX IF NOT EXISTS idx_t_child_t_id ON t_child (t_id);

INSERT INTO t (id, name, payload)
VALUES (1, 'alice', 'p1'), (2, 'bob', 'p2'), (3, 'carol', 'p3')
ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, payload = EXCLUDED.payload;

INSERT INTO t_child (id, t_id, note)
VALUES (1, 1, 'c1'), (2, 1, 'c2'), (3, 2, 'c3')
ON CONFLICT (id) DO UPDATE SET note = EXCLUDED.note;
