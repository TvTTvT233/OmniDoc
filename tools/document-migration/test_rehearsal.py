"""Integration rehearsal. Requires a disposable MySQL server and MinIO endpoint."""

import io
import os
import unittest
import uuid
from unittest.mock import patch

import pymysql
from pymysql.cursors import DictCursor

import migrate as m


class MigrationRehearsal(unittest.TestCase):
    def test_cutover_and_recovery(self):
        suffix = uuid.uuid4().hex[:12]
        database = "migration_" + suffix
        bucket = "migration-" + suffix
        with patch.dict(os.environ, MYSQL_DATABASE="mysql"):
            with m.connect() as admin, admin.cursor() as c:
                c.execute(f"CREATE DATABASE {database} CHARACTER SET utf8mb4")
        with patch.dict(os.environ, MYSQL_DATABASE=database):
            s = m.store()
            s.make_bucket(bucket)
            with m.connect() as db, db.cursor(DictCursor) as c:
                c.execute(
                    "CREATE TABLE document (id VARCHAR(64) PRIMARY KEY, version INT, title VARCHAR(255), "
                    "content TEXT, summary TEXT, keywords TEXT, update_time DATETIME DEFAULT CURRENT_TIMESTAMP, "
                    "bucket_name VARCHAR(128), user_id BIGINT, status VARCHAR(20) DEFAULT 'active')"
                )
                c.execute(
                    "CREATE TABLE document_version (id VARCHAR(64) PRIMARY KEY, document_id VARCHAR(64), "
                    "version_number INT, title VARCHAR(255), content TEXT, summary TEXT, keywords TEXT, "
                    "change_log VARCHAR(500), created_by VARCHAR(64), create_time DATETIME DEFAULT CURRENT_TIMESTAMP)"
                )
                c.executemany(
                    "INSERT INTO document(id,title,version,bucket_name) VALUES (%s,%s,%s,%s)",
                    [(k, k, v, bucket) for k, v in [("d", 2), ("e", 1), ("f", 1), ("g", 1)]],
                )
                before = "初稿"
                c.executemany(
                    "INSERT INTO document_version(id,document_id,version_number,title,content) "
                    "VALUES(%s,%s,1,%s,%s)",
                    [
                        ("a", "d", "d", before),
                        ("b", "d", "d", before),
                        ("x", "f", "f", "X"),
                        ("y", "f", "f", "Y"),
                        ("z", "e", "e", None),
                    ],
                )
                for k, body in [("d", "修订🙂"), ("e", ""), ("f", "X")]:
                    binary = body.encode("utf8")
                    s.put_object(bucket, f"document-content/{k}.txt", io.BytesIO(binary), len(binary))
                with self.assertRaisesRegex(ValueError, "3 unresolved"):
                    m.migrate(db, c, s, set(), False)
                self.assertFalse(m.table_exists(c, m.STAGE))
                with self.assertRaisesRegex(ValueError, "3 unresolved"):
                    m.migrate(db, c, s, set(), True)
                self.assertFalse(m.table_exists(c, m.ARCHIVE))
                # Fixture adjudication only. Real input conflicts require owner review and archived evidence.
                c.execute("UPDATE document_version SET content='X' WHERE id='y'")
                c.execute("UPDATE document_version SET content='' WHERE id='z'")
                original = m.table_digest(c, m.LIVE)
                m.migrate(db, c, s, {"g"}, True)
                converted = m.table_digest(c, m.LIVE)
                m.migrate(db, c, s, set(), True)
                self.assertEqual(converted, m.table_digest(c, m.LIVE))
                self.assertEqual(original, m.table_digest(c, m.ARCHIVE))
                self.assertEqual(
                    m.rows(
                        c, "SELECT content FROM document_version WHERE document_id='d' AND version_number=2"
                    )[0]["content"],
                    "修订🙂",
                )
                with self.assertRaises(pymysql.IntegrityError):
                    c.execute(
                        "INSERT INTO document_version(id,document_id,version_number,title,content) "
                        "VALUES('bad','d',2,'d','bad')"
                    )
                m.rollback(c)
                self.assertEqual(original, m.table_digest(c, m.LIVE))
                # Legacy version capture remains writable.
                c.execute(
                    "INSERT INTO document_version(id,document_id,version_number,title,content) "
                    "VALUES('another','d',1,'d',%s)",
                    (before,),
                )
                m.migrate(db, c, s, {"g"}, True)
                c.execute("UPDATE document SET version=3 WHERE id='d'")
                c.execute(
                    "INSERT INTO document_version(id,document_id,version_number,title,content) "
                    "VALUES('after','d',3,'d','after-cutover')"
                )
                with self.assertRaisesRegex(ValueError, "post-cutover"):
                    m.rollback(c)
                # Rehearse on an independent table copy and a fresh MinIO bucket.
                clone = database + "_clone"
                c.execute(f"CREATE DATABASE {clone} CHARACTER SET utf8mb4")
                for t in ("document", m.LIVE, m.ARCHIVE, m.META):
                    c.execute(f"CREATE TABLE {clone}.{t} LIKE {t}")
                    c.execute(f"INSERT INTO {clone}.{t} SELECT * FROM {t}")
                with patch.dict(os.environ, MYSQL_DATABASE=clone):
                    with m.connect() as copy, copy.cursor() as cc:
                        self.assertEqual(m.table_digest(cc, m.LIVE), m.table_digest(c, m.LIVE))
                        cc.execute("UPDATE document SET bucket_name=%s", (bucket + "-clone",))
                        m.downgrade_clone(cc, s)
                        current = m.rows(cc, "SELECT * FROM document WHERE id='d'")[0]
                        self.assertEqual(m.read_object(s, current, set()), "after-cutover")
                        self.assertEqual(m.table_digest(cc, m.LIVE), m.table_digest(c, m.LIVE))
                        cc.execute(
                            "INSERT INTO document_version(id,document_id,version_number,title,content) "
                            "VALUES('legacy','d',3,'d','after-cutover')"
                        )
                print(f"rehearsal passed database={database} bucket={bucket}")


if __name__ == "__main__":
    unittest.main()
