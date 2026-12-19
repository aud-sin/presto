import sqlite3
from contextlib import contextmanager
from pathlib import Path

from presto.model import Budget, BudgetExhausted, PrestoError


class Ledger:
    """A durable body and attempt ledger with one active command per file."""

    def __init__(self, path: Path):
        self.path = path.resolve()
        self.db: sqlite3.Connection
        self.lock: sqlite3.Connection

    @classmethod
    def create(cls, path: Path, max_bytes: int, max_requests: int) -> None:
        if not all(type(value) is int and value > 0 for value in (max_bytes, max_requests)):
            raise PrestoError("Shared budget limits must be positive integers.")
        path.parent.mkdir(parents=True, exist_ok=True)
        try:
            with path.open("xb"):
                pass
        except FileExistsError:
            raise PrestoError("Choose a new file for the shared ledger.") from None
        db = sqlite3.connect(path)
        try:
            with db:
                db.execute("CREATE TABLE limits (version INTEGER, bytes INTEGER, requests INTEGER)")
                db.execute("INSERT INTO limits VALUES (1, ?, ?)", (max_bytes, max_requests))
                db.execute("""CREATE TABLE attempts (
                    id INTEGER PRIMARY KEY, kind TEXT NOT NULL, reserved INTEGER NOT NULL CHECK(reserved >= 0),
                    actual INTEGER CHECK(actual IS NULL OR (actual >= 0 AND actual <= reserved))
                )""")
        finally:
            db.close()

    def __enter__(self):
        if not self.path.is_file():
            raise PrestoError("Create the shared ledger before running a benchmark.")
        self.lock = sqlite3.connect(self.path.with_name(self.path.name + ".lock"), timeout=0)
        try:
            self.lock.execute("BEGIN EXCLUSIVE")
        except sqlite3.OperationalError:
            self.lock.close()
            raise PrestoError("The shared ledger is already in use or its lock is unavailable.") from None
        try:
            self.db = sqlite3.connect(self.path, timeout=0)
            version, self.max_bytes, self.max_requests = self.db.execute("SELECT * FROM limits").fetchone()
            if version != 1 or not all(type(n) is int and n > 0 for n in (self.max_bytes, self.max_requests)):
                raise ValueError
            totals = self.totals()
            if totals["remaining_bytes"] < 0 or totals["remaining_requests"] < 0:
                raise ValueError
        except (sqlite3.Error, TypeError, ValueError):
            if hasattr(self, "db"):
                self.db.close()
            self.lock.close()
            raise PrestoError("The shared ledger has an unsupported or damaged format.") from None
        return self

    def __exit__(self, *_):
        self.db.close()
        self.lock.close()

    def totals(self) -> dict:
        count, confirmed, held = self.db.execute("""SELECT COUNT(*), COALESCE(SUM(actual), 0),
            COALESCE(SUM(CASE WHEN actual IS NULL THEN reserved ELSE 0 END), 0) FROM attempts""").fetchone()
        return {"schema_version": 1, "max_bytes": self.max_bytes, "max_requests": self.max_requests,
                "requests_used": count, "confirmed_bytes": confirmed, "uncertain_reserved_bytes": held,
                "remaining_bytes": self.max_bytes - confirmed - held,
                "remaining_requests": self.max_requests - count}

    def charge(self, kind: str, cap: int) -> int:
        with self.db:
            row = self.db.execute("INSERT INTO attempts (kind, reserved, actual) VALUES (?, ?, ?)",
                                  (kind, cap, None if cap else 0))
        return row.lastrowid

    def settle(self, row: int, actual: int) -> None:
        with self.db:
            self.db.execute("UPDATE attempts SET actual = ? WHERE id = ?", (actual, row))


class SharedBudget(Budget):
    def __init__(self, max_bytes: int, max_requests: int, ledger: Ledger):
        super().__init__(max_bytes, max_requests)
        self.ledger = ledger
        self.initial = ledger.totals()

    @property
    def remaining(self) -> int:
        return min(super().remaining, self.initial["remaining_bytes"] - self.bytes_received)

    @property
    def remaining_requests(self) -> int:
        return min(super().remaining_requests, self.initial["remaining_requests"] - sum(self.requests.values()))

    def begin(self, kind: str) -> None:
        super().begin(kind)
        self.ledger.charge(kind, 0)

    @contextmanager
    def http(self, kind: str, cap: int):
        limit = min(self.remaining, cap)
        if limit <= 0:
            raise BudgetExhausted("The shared payload limit has been reached.")
        # Charge once before opening the socket. A hard stop leaves this upper bound in the ledger.
        Budget.begin(self, kind)
        row = self.ledger.charge(kind, limit)
        before = self.bytes_received
        try:
            yield limit
        finally:
            self.ledger.settle(row, self.bytes_received - before)

    def public_record(self) -> dict:
        return super().public_record() | {"shared": self.ledger.totals()}
