-- Phase A/B 压测最小表结构（MySQL 8.4）
-- 只覆盖基准 SQL 形态：主键查询、JOIN、批量 INSERT、子查询。
-- 扩展场景时必须新建 migration，不得修改本文件后覆盖历史 run 的语义。

CREATE DATABASE IF NOT EXISTS bench;
USE bench;

CREATE TABLE IF NOT EXISTS t (
    id      INT PRIMARY KEY,
    name    VARCHAR(32)  NOT NULL,
    payload VARCHAR(255) NOT NULL DEFAULT ''
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS t_child (
    id    INT PRIMARY KEY,
    t_id  INT NOT NULL,
    note  VARCHAR(64) NOT NULL DEFAULT '',
    KEY idx_t_child_t_id (t_id)
) ENGINE = InnoDB;

INSERT INTO t (id, name, payload)
VALUES (1, 'alice', 'p1'), (2, 'bob', 'p2'), (3, 'carol', 'p3')
ON DUPLICATE KEY UPDATE name = VALUES(name), payload = VALUES(payload);

INSERT INTO t_child (id, t_id, note)
VALUES (1, 1, 'c1'), (2, 1, 'c2'), (3, 2, 'c3')
ON DUPLICATE KEY UPDATE note = VALUES(note);
