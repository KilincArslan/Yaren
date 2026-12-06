from __future__ import annotations

import argparse
from collections import Counter
from dataclasses import dataclass, field
from datetime import UTC, date, datetime, time, timedelta
from enum import Enum, auto
from hashlib import sha256
import json
import logging
import os
from pathlib import Path
import re
import signal
import sqlite3
from threading import Event
from typing import Callable, Iterable, Protocol
from zoneinfo import ZoneInfo

TURKEY = ZoneInfo("Europe/Istanbul")
EPOCH_DAY = date(1970, 1, 1)
POLL_SECONDS = 30
DUE_MINUTES = 15
ALERT_MINUTES = 15
MAX_ATTEMPTS = 4
REMOTE_TOKEN_RETENTION = timedelta(days=270)
NOTICE_RETENTION = timedelta(days=8)
CLOCK_TOLERANCE = 120
logger = logging.getLogger("yaren.routine_notifications")


@dataclass(frozen=True)
class RoutinePlan:
    minute: int
    days: int
    on_day: int | None = None

    @classmethod
    def read(cls, fields: dict) -> RoutinePlan | None:
        minute = fields.get("minute")
        days = fields.get("days")
        on_day = fields.get("onDay")
        if type(minute) is not int or not 0 <= minute < 1440 or type(days) is not int:
            return None
        if "onDay" in fields:
            if days != 0 or type(on_day) is not int or not 0 <= on_day <= 2932896:
                return None
        elif not 0 < days < 128:
            return None
        return cls(minute, days, on_day)

    def scheduled(self, day: date) -> bool:
        if self.on_day is not None:
            return self.on_day == (day - EPOCH_DAY).days
        return bool(self.days & (1 << day.weekday()))


@dataclass(frozen=True)
class Occurrence:
    owner: str = field(repr=False)
    room: str = field(repr=False)
    routine: str = field(repr=False)
    day: date
    minute: int

    @property
    def scheduled_at(self) -> datetime:
        hour, minute = divmod(self.minute, 60)
        return datetime.combine(self.day, time(hour, minute), TURKEY)

    @property
    def expires_at(self) -> datetime:
        midnight = datetime.combine(self.day + timedelta(days=1), time.min, TURKEY)
        return min(self.scheduled_at + timedelta(minutes=DUE_MINUTES), midnight)

    def ttl(self, now: datetime) -> int:
        if now < self.scheduled_at:
            return 0
        return max(0, int((self.expires_at - now).total_seconds()))

    def data(self) -> dict[str, str]:
        return {
            "kind": "routine_due",
            "owner": self.owner,
            "room": self.room,
            "routine": self.routine,
            "date": self.day.isoformat(),
            "minute": str(self.minute),
        }

    def delivery_key(self) -> tuple[str, ...]:
        # Preserve the keys already used for routine reminders.
        return self.owner, self.room, self.routine, self.day.isoformat(), str(self.minute)


@dataclass(frozen=True)
class FamilyAlert:
    owner: str = field(repr=False)
    room: str = field(repr=False)
    event: str = field(repr=False)
    guardian: str = field(repr=False)
    at: datetime
    kind: str = "risk"

    @property
    def expires_at(self) -> datetime:
        return self.at + timedelta(minutes=ALERT_MINUTES)

    def ttl(self, now: datetime) -> int:
        if now < self.at:
            return 0
        return max(0, int((self.expires_at - now).total_seconds()))

    def data(self) -> dict[str, str]:
        return {"kind": "family_alert", "owner": self.owner, "room": self.room, "event": self.event}

    def delivery_key(self) -> tuple[str, ...]:
        return "family_alert", self.owner, self.room, self.event


Notification = Occurrence | FamilyAlert


@dataclass(frozen=True)
class Registration:
    installation: str = field(repr=False)
    token: str = field(repr=False)

    @classmethod
    def read(cls, installation: str, fields: dict, now: datetime) -> Registration | None:
        token = fields.get("token")
        updated_at = fields.get("updatedAt")
        if not isinstance(token, str) or not 1 <= len(token) <= 2048:
            return None
        if any(not 33 <= ord(char) <= 126 for char in token):
            return None
        if not isinstance(updated_at, datetime) or updated_at.tzinfo is None:
            return None
        if updated_at > now + timedelta(seconds=CLOCK_TOLERANCE):
            return None
        return cls(installation, token)


class Result(Enum):
    ACCEPTED = auto()
    INVALID_TOKEN = auto()
    RETRY = auto()
    REJECTED = auto()
    UNCERTAIN = auto()


@dataclass(frozen=True)
class DeliveryResult:
    result: Result
    retry_after_seconds: int = 0


class ScheduleSource(Protocol):
    def candidates(self, now: datetime) -> Iterable[tuple[Notification, list[Registration]]]: ...

    def still_due(self, notice: Notification, registration: Registration, now: datetime) -> bool: ...


class Sender(Protocol):
    def send(self, notice: Notification, registration: Registration, ttl: int) -> DeliveryResult: ...


def digest(*parts: str) -> str:
    return sha256(json.dumps(parts, ensure_ascii=True, separators=(",", ":")).encode()).hexdigest()


@dataclass(frozen=True)
class Delivery:
    occurrence: str
    installation: str
    token: str

    @classmethod
    def key(cls, notice: Notification, registration: Registration) -> Delivery:
        return cls(
            digest(*notice.delivery_key()),
            digest(registration.installation),
            digest(registration.token),
        )


class Ledger:
    """Keep only delivery and token hashes. A crash during a send leaves its claim terminal."""

    def __init__(self, path: str):
        self.db = sqlite3.connect(path, timeout=5, isolation_level="IMMEDIATE")
        self.db.executescript("""
            CREATE TABLE IF NOT EXISTS clock (id INTEGER PRIMARY KEY, last_seen INTEGER NOT NULL);
            CREATE TABLE IF NOT EXISTS deliveries (
                occurrence TEXT NOT NULL,
                installation TEXT NOT NULL,
                token TEXT NOT NULL,
                attempts INTEGER NOT NULL,
                retry_at INTEGER,
                purge_at INTEGER NOT NULL,
                PRIMARY KEY (occurrence, installation),
                UNIQUE (occurrence, token)
            );
            CREATE TABLE IF NOT EXISTS invalid_tokens (
                token TEXT PRIMARY KEY,
                purge_at INTEGER NOT NULL
            );
        """)

    def observe_clock(self, now: datetime) -> bool:
        stamp = int(now.timestamp())
        with self.db:
            self.db.execute("BEGIN IMMEDIATE")
            previous = self.db.execute("SELECT last_seen FROM clock WHERE id = 1").fetchone()
            if previous is not None and previous[0] - stamp > CLOCK_TOLERANCE:
                return False
            self.db.execute(
                "INSERT INTO clock VALUES(1, ?) ON CONFLICT(id) DO UPDATE "
                "SET last_seen = MAX(last_seen, excluded.last_seen)",
                (stamp,),
            )
            self.db.execute("DELETE FROM deliveries WHERE purge_at <= ?", (stamp,))
            self.db.execute("DELETE FROM invalid_tokens WHERE purge_at <= ?", (stamp,))
        return True

    def _eligible(self, delivery: Delivery, stamp: int) -> bool:
        if self.db.execute(
            "SELECT 1 FROM invalid_tokens WHERE token = ? AND purge_at > ?", (delivery.token, stamp),
        ).fetchone():
            return False
        if self.db.execute(
            "SELECT 1 FROM deliveries WHERE occurrence = ? AND token = ? AND installation != ?",
            (delivery.occurrence, delivery.token, delivery.installation),
        ).fetchone():
            return False
        entry = self.db.execute(
            "SELECT retry_at, attempts FROM deliveries WHERE occurrence = ? AND installation = ?",
            (delivery.occurrence, delivery.installation),
        ).fetchone()
        return entry is None or (entry[0] is not None and entry[0] <= stamp and entry[1] < MAX_ATTEMPTS)

    def eligible(self, delivery: Delivery, now: datetime) -> bool:
        return self._eligible(delivery, int(now.timestamp()))

    def claim(self, delivery: Delivery, now: datetime) -> int | None:
        with self.db:
            self.db.execute("BEGIN IMMEDIATE")
            if not self._eligible(delivery, int(now.timestamp())):
                return None
            row = self.db.execute(
                "INSERT INTO deliveries VALUES(?, ?, ?, 1, NULL, ?) "
                "ON CONFLICT(occurrence, installation) DO UPDATE "
                "SET token = excluded.token, attempts = attempts + 1, retry_at = NULL "
                "RETURNING attempts",
                (
                    delivery.occurrence, delivery.installation, delivery.token,
                    int((now + NOTICE_RETENTION).timestamp()),
                ),
            ).fetchone()
            return row[0]

    def retry(self, delivery: Delivery, at: datetime) -> None:
        with self.db:
            self.db.execute(
                "UPDATE deliveries SET retry_at = ? WHERE occurrence = ? AND installation = ? AND token = ?",
                (int(at.timestamp()), delivery.occurrence, delivery.installation, delivery.token),
            )

    def reject_token(self, delivery: Delivery, now: datetime) -> None:
        with self.db:
            self.db.execute(
                "INSERT INTO invalid_tokens VALUES(?, ?) ON CONFLICT(token) DO UPDATE SET purge_at = excluded.purge_at",
                (delivery.token, int((now + REMOTE_TOKEN_RETENTION).timestamp())),
            )
            self.db.execute(
                "UPDATE deliveries SET retry_at = ? WHERE occurrence = ? AND installation = ? AND token = ?",
                (int(now.timestamp()), delivery.occurrence, delivery.installation, delivery.token),
            )

    def close(self) -> None:
        self.db.close()


def utc_now() -> datetime:
    return datetime.now(UTC)


class Worker:
    def __init__(
        self, schedule: ScheduleSource, sender: Sender, ledger: Ledger,
        clock: Callable[[], datetime] = utc_now,
    ):
        self.schedule, self.sender, self.ledger, self.clock = schedule, sender, ledger, clock

    def tick(self) -> Counter:
        counts = Counter()
        started_at = self.clock()
        if not self.ledger.observe_clock(started_at):
            counts["clock_regression"] += 1
            return counts
        earliest_dispatch = started_at - timedelta(seconds=CLOCK_TOLERANCE)
        for notice, registrations in self.schedule.candidates(started_at):
            for registration in registrations:
                now = self.clock()
                delivery = Delivery.key(notice, registration)
                if not notice.ttl(now) or not self.ledger.eligible(delivery, now):
                    continue
                if not self.schedule.still_due(notice, registration, now):
                    continue
                now = self.clock()
                if now < earliest_dispatch:
                    counts["clock_regression"] += 1
                    return counts
                ttl = notice.ttl(now)
                if not ttl:
                    continue
                attempts = self.ledger.claim(delivery, now)
                if attempts is None:
                    continue
                result = self.sender.send(notice, registration, ttl)
                counts[result.result.name.lower()] += 1
                if result.result is Result.INVALID_TOKEN:
                    self.ledger.reject_token(delivery, now)
                elif result.result is Result.RETRY:
                    seconds = max(result.retry_after_seconds, 15 * 2 ** (attempts - 1))
                    retry_at = now + timedelta(seconds=seconds)
                    if retry_at < notice.expires_at:
                        self.ledger.retry(delivery, retry_at)
        return counts


def main() -> int:
    from .google_io import connect

    parser = argparse.ArgumentParser(description="Run the private Yaren routine reminder worker.")
    checks = parser.add_mutually_exclusive_group()
    checks.add_argument("--check", action="store_true", help="Check worker ADC and Firestore read access.")
    checks.add_argument("--check-fcm", action="store_true", help="Validate Firebase messaging without a recipient.")
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    logging.getLogger("google").setLevel(logging.ERROR)
    logging.getLogger("urllib3").setLevel(logging.ERROR)
    project = os.getenv("FIREBASE_PROJECT_ID", "")
    if not re.fullmatch(r"[a-z][a-z0-9-]{4,28}[a-z0-9]", project):
        logger.error("notification_configuration_invalid")
        return 2
    if os.getenv("FIRESTORE_EMULATOR_HOST"):
        logger.error("notification_live_worker_requires_real_firestore_configuration")
        return 2

    ledger = None
    try:
        schedule, sender = connect(project)
        if args.check:
            schedule.check()
            logger.info("notification_firestore_read_ready")
            return 0
        if args.check_fcm:
            if not sender.check():
                logger.error("notification_fcm_validation_failed")
                return 1
            logger.info("notification_fcm_validation_ready")
            return 0
        state_path = os.getenv("YAREN_NOTIFICATION_LEDGER", "/var/lib/yaren-notifications/requests.sqlite3")
        if not Path(state_path).is_absolute():
            logger.error("notification_ledger_requires_absolute_path")
            return 2
        ledger = Ledger(state_path)
        worker = Worker(schedule, sender, ledger)
        stop = Event()
        signal.signal(signal.SIGTERM, lambda *_: stop.set())
        signal.signal(signal.SIGINT, lambda *_: stop.set())
        logger.info("routine_notification_worker_started")
        while not stop.is_set():
            try:
                counts = worker.tick()
                if counts:
                    logger.info("notification_poll %s", " ".join(f"{name}={count}" for name, count in sorted(counts.items())))
            except Exception as error:
                logger.warning("notification_poll_failed type=%s", type(error).__name__)
            stop.wait(POLL_SECONDS)
        return 0
    except Exception as error:
        logger.error("notification_startup_failed type=%s", type(error).__name__)
        return 1
    finally:
        if ledger is not None:
            ledger.close()
