"""Run against the disposable CI Redis service, never against production."""
import json
import pathlib
import socket
import textwrap
import unittest
import uuid


ROOT = pathlib.Path(__file__).resolve().parents[1]


def load_script(path, name):
    source = (ROOT / path).read_text()
    return textwrap.dedent(source.split(name + ' = new DefaultRedisScript<>("""', 1)[1].split('"""', 1)[0])


SAVE = load_script("homeease-tracking-service/src/main/java/com/homeease/tracking/service/LiveTrackingService.java", "FENCED_SAVE")
CLOSE = load_script("src/main/java/com/homeease/backend/service/TrackingClosureRecoveryJob.java", "REPAIR")


class RedisTrackingTest(unittest.TestCase):
    def setUp(self):
        self.sock = socket.create_connection(("127.0.0.1", 6379), timeout=3)
        self.reader = self.sock.makefile("rb")
        ident = str(uuid.uuid4())
        self.keys = [p + ident for p in ("test:assign:", "test:fix:", "test:shared:", "test:seq:", "test:session:", "test:history:")]
        self.assignment = json.dumps({"workerId": "w1", "trackingActive": True, "status": "ON_THE_WAY", "updatedAt": "v1"})
        self.command("SET", self.keys[0], self.assignment)

    def tearDown(self):
        self.command("DEL", *self.keys)
        self.reader.close()
        self.sock.close()

    def command(self, *args):
        payload = b"*" + str(len(args)).encode() + b"\r\n"
        for arg in args:
            raw = str(arg).encode()
            payload += b"$" + str(len(raw)).encode() + b"\r\n" + raw + b"\r\n"
        self.sock.sendall(payload)
        line = self.reader.readline()
        if line.startswith(b":"):
            return int(line[1:])
        if line.startswith(b"+"):
            return line[1:-2].decode()
        if line.startswith(b"$"):
            size = int(line[1:])
            if size == -1:
                return None
            data = self.reader.read(size)
            self.reader.read(2)
            return data.decode()
        raise AssertionError(line)

    def fix(self, seq, ts, worker="w1", version="v1"):
        return json.dumps({"assignmentWorkerId": worker, "assignmentVersion": version, "timestamp": ts, "sequenceNumber": seq})

    def save(self, data, seq, assignment=None):
        return self.command("EVAL", SAVE, 5, *self.keys[:4], self.keys[5], assignment or self.assignment, data, seq)

    def test_atomic_save_retry_and_reject_duplicate_stale_revision(self):
        first = self.fix(1, 100)
        self.assertEqual(self.save(first, 1), 1)
        self.assertEqual(self.command("GET", self.keys[1]), first)
        self.assertEqual(self.command("GET", self.keys[2]), first)
        self.assertEqual(self.command("GET", self.keys[3]), "1")
        self.assertEqual(self.command("ZCARD", self.keys[5]), 1)
        self.assertEqual(self.save(first, 1), 1)  # timeout after successful commit
        self.assertEqual(self.save(self.fix(2, 100), 2), -2)
        self.assertEqual(self.save(self.fix(1, 200), 1), -2)
        self.assertEqual(self.command("GET", self.keys[1]), first)
        self.assertEqual(self.command("GET", self.keys[2]), first)
        self.assertEqual(self.command("GET", self.keys[3]), "1")
        self.assertEqual(self.command("ZCARD", self.keys[5]), 1)
        self.assertGreater(self.command("TTL", self.keys[1]), 0)
        self.assertLessEqual(self.command("TTL", self.keys[2]), 120)

    def test_concurrent_writers_cannot_overwrite_a_newer_client_sequence(self):
        def frame(seq, ts, client, worker="w1", version="v1"):
            data = json.loads(self.fix(seq, ts, worker, version))
            return json.dumps(dict(data, clientSequence=client))
        first = frame(1, 100, 42)
        self.assertEqual(self.save(first, 1), 1)
        self.assertEqual(self.save(frame(2, 120, 41), 2), -2)
        self.assertEqual(self.save(frame(2, 140, 42), 2), -2)
        self.assertEqual(self.command("GET", self.keys[1]), first)
        new = self.assignment.replace("w1", "w2").replace("v1", "v2")
        self.command("SET", self.keys[0], new)
        self.assertEqual(self.save(frame(2, 150, 1, "w2", "v2"), 2, new), 1)

    def test_reassignment_rejects_inflight_old_worker_and_admits_new(self):
        self.assertEqual(self.save(self.fix(1, 100), 1), 1)
        new_assignment = self.assignment.replace("w1", "w2").replace("v1", "v2")
        self.command("SET", self.keys[0], new_assignment)
        self.assertEqual(self.save(self.fix(2, 200), 2), -1)
        self.assertEqual(self.command("GET", self.keys[3]), "1")
        self.assertEqual(self.save(self.fix(2, 90, "w2", "v2"), 2, new_assignment), 1)

    def test_arrival_and_cancel_fence_writes_and_recovery_is_idempotent(self):
        for stage in ("ARRIVED", "CANCELLED"):
            self.command("SET", self.keys[0], self.assignment)
            self.command("SET", self.keys[4], json.dumps({"trackingActive": True, "status": "ACTIVE"}))
            self.command("DEL", *self.keys[1:4])
            self.assertEqual(self.save(self.fix(1, 100), 1), 1)
            closed = json.dumps({"status": stage, "trackingActive": False, "workerId": "w1"})
            def repair():
                return self.command("EVAL", CLOSE, 4, self.keys[0], self.keys[4], self.keys[1], self.keys[2],
                                    closed, "ARRIVED" if stage == "ARRIVED" else "STOPPED", "2026-12-23T00:00:00Z")
            self.assertEqual(repair(), 1)
            self.assertEqual(repair(), 0)
            self.assertEqual(self.save(self.fix(2, 200), 2), -1)
            self.assertIsNone(self.command("GET", self.keys[1]))
            self.assertIsNone(self.command("GET", self.keys[2]))
            self.assertFalse(json.loads(self.command("GET", self.keys[4]))["trackingActive"])


if __name__ == "__main__":
    unittest.main()
