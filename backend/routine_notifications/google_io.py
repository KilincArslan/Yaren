from __future__ import annotations

from datetime import UTC, datetime, timedelta
from email.utils import parsedate_to_datetime
from typing import Iterable
from uuid import uuid4

import google.auth
from google.auth.exceptions import RefreshError, TransportError
from google.auth.transport.requests import AuthorizedSession
from google.cloud import firestore
from google.cloud.firestore_v1.base_query import FieldFilter
from google.oauth2.credentials import Credentials as UserCredentials
from requests import RequestException

from .worker import (
    ALERT_MINUTES, DUE_MINUTES, TURKEY, DeliveryResult, FamilyAlert, Notification, Occurrence,
    Registration, Result, RoutinePlan,
)

FIRESTORE_SCOPE = "https://www.googleapis.com/auth/datastore"
FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
PLAN_FIELDS = ("minute", "days", "onDay")
TOKEN_FIELDS = ("token", "updatedAt")
READ_TIMEOUT = 8
FCM_ERROR_DETAILS = "type.googleapis.com/google.firebase.fcm.v1.FcmError"


def alert_kind(fields: dict) -> str | None:
    if "kind" not in fields:
        return "risk"
    if fields["kind"] == "help":
        return "help"
    return None


def alert_permissions(sharing, membership, guardian: str) -> set[str]:
    allowed = set()
    if membership.exists:
        if (membership.to_dict() or {}).get("guardian") != guardian:
            return allowed
        allowed.add("help")
    if (sharing.to_dict() or {}).get("enabled") is True:
        allowed.add("risk")
    return allowed


class FirestoreSchedule:
    def __init__(self, db: firestore.Client):
        self.db = db

    def check(self) -> None:
        self.db.collection("familyLinks").select(["room"]).limit(1).get(timeout=READ_TIMEOUT, retry=None)

    def candidates(self, now: datetime) -> Iterable[tuple[Notification, list[Registration]]]:
        links = self.db.collection("familyLinks").select(["room", "guardian"]).get(timeout=READ_TIMEOUT, retry=None)
        for link in links:
            fields = link.to_dict() or {}
            room = fields.get("room")
            if not isinstance(room, str) or not room or "/" in room:
                continue
            session = link.reference.collection("sessions").document(room)
            guardian = fields.get("guardian")
            if isinstance(guardian, str) and guardian and "/" not in guardian and guardian != link.id:
                yield from self._alerts(link.id, session, guardian, now)
            yield from self._routines(link.id, session, now)

    def _routines(self, owner, session, now: datetime) -> Iterable[tuple[Occurrence, list[Registration]]]:
        local = now.astimezone(TURKEY)
        minute = local.hour * 60 + local.minute
        today = local.date()
        plans = (
            session.collection("routines")
            .where(filter=FieldFilter("minute", ">=", max(0, minute - DUE_MINUTES)))
            .where(filter=FieldFilter("minute", "<=", minute))
            .select(PLAN_FIELDS)
            .get(timeout=READ_TIMEOUT, retry=None)
        )
        due = []
        for plan in plans:
            schedule = RoutinePlan.read(plan.to_dict() or {})
            if schedule is not None and schedule.scheduled(today):
                occurrence = Occurrence(owner, session.id, plan.id, today, schedule.minute)
                if occurrence.ttl(now):
                    due.append(occurrence)
        if due:
            registrations = self.db.collection("users").document(owner).collection("routineDevices")
            yield from self._registered(due, registrations, now)

    def _alerts(self, owner, session, guardian, now: datetime) -> Iterable[tuple[FamilyAlert, list[Registration]]]:
        sharing = session.collection("sharing").document("risk")
        membership = session.collection("membership").document("guardian")
        settings = self._snapshots([sharing, membership], ["enabled", "guardian"], None)
        if not {sharing.path, membership.path}.issubset(settings):
            return
        allowed = alert_permissions(settings[sharing.path], settings[membership.path], guardian)
        if not allowed:
            return
        alerts = (
            session.collection("alerts")
            .where(filter=FieldFilter("at", ">", now - timedelta(minutes=ALERT_MINUTES)))
            .where(filter=FieldFilter("at", "<=", now))
            .select(["at", "kind"])
            .get(timeout=READ_TIMEOUT, retry=None)
        )
        due = []
        for alert in alerts:
            fields = alert.to_dict() or {}
            at = fields.get("at")
            kind = alert_kind(fields)
            if kind is not None and kind in allowed and isinstance(at, datetime) and at.tzinfo is not None:
                notice = FamilyAlert(owner, session.id, alert.id, guardian, at, kind)
                if notice.ttl(now):
                    due.append(notice)
        if due:
            registrations = session.collection("alertDevices").where(filter=FieldFilter("guardian", "==", guardian))
            yield from self._registered(due, registrations, now)

    def _registered(self, due, registrations, now):
        devices = [
            registration
            for device in registrations.select(TOKEN_FIELDS).get(timeout=READ_TIMEOUT, retry=None)
            if (registration := Registration.read(device.id, device.to_dict() or {}, now)) is not None
        ]
        if devices:
            for notice in due:
                yield notice, devices

    def still_due(self, notice: Notification, registration: Registration, now: datetime) -> bool:
        link = self.db.collection("familyLinks").document(notice.owner)
        active = link.get(field_paths=["room", "guardian"], timeout=READ_TIMEOUT, retry=None)
        fields = active.to_dict() or {}
        if fields.get("room") != notice.room or active.read_time is None:
            return False
        session = link.collection("sessions").document(notice.room)
        if isinstance(notice, FamilyAlert):
            return fields.get("guardian") == notice.guardian and self._alert_still_due(
                session, notice, registration, now, active.read_time,
            )
        return self._routine_still_due(session, notice, registration, now, active.read_time)

    def _routine_still_due(self, session, occurrence, registration, now, read_time):
        routine = session.collection("routines").document(occurrence.routine)
        answer = routine.collection("answers").document(occurrence.day.isoformat())
        device = self.db.collection("users").document(occurrence.owner).collection("routineDevices").document(registration.installation)
        documents = self._snapshots([routine, answer, device], [*PLAN_FIELDS, *TOKEN_FIELDS], read_time)
        if not {routine.path, answer.path, device.path}.issubset(documents):
            return False
        schedule = RoutinePlan.read(documents[routine.path].to_dict() or {})
        current_device = Registration.read(
            registration.installation, documents[device.path].to_dict() or {}, now,
        )
        return (
            schedule is not None
            and schedule.minute == occurrence.minute
            and schedule.scheduled(occurrence.day)
            and not documents[answer.path].exists
            and current_device == registration
        )

    def _alert_still_due(self, session, notice, registration, now, read_time):
        sharing = session.collection("sharing").document("risk")
        membership = session.collection("membership").document("guardian")
        alert = session.collection("alerts").document(notice.event)
        device = session.collection("alertDevices").document(registration.installation)
        fields = self._snapshots(
            [sharing, membership, alert, device], ["enabled", "at", "kind", "guardian", *TOKEN_FIELDS], read_time,
        )
        if not {sharing.path, membership.path, alert.path, device.path}.issubset(fields):
            return False
        allowed = alert_permissions(fields[sharing.path], fields[membership.path], notice.guardian)
        event = fields[alert.path].to_dict() or {}
        current_device = fields[device.path].to_dict() or {}
        return (
            notice.kind in allowed
            and alert_kind(event) == notice.kind
            and event.get("at") == notice.at
            and current_device.get("guardian") == notice.guardian
            and Registration.read(registration.installation, current_device, now) == registration
        )

    def _snapshots(self, refs, field_paths, read_time):
        # A final dispatch supplies the read time of the active link.
        return {
            snapshot.reference.path: snapshot
            for snapshot in self.db.get_all(
                refs, field_paths=field_paths, read_time=read_time, timeout=READ_TIMEOUT, retry=None,
            )
        }


def retry_after(value: str | None) -> int:
    if not value:
        return 0
    try:
        if value.isascii() and value.isdecimal():
            seconds = int(value)
        else:
            timestamp = parsedate_to_datetime(value)
            if timestamp.tzinfo is None:
                return 0
            seconds = int((timestamp - datetime.now(UTC)).total_seconds()) + 1
        return min(86400, max(0, seconds))
    except (ValueError, TypeError, OverflowError):
        return 0


class FcmSender:
    def __init__(self, project: str, session: AuthorizedSession):
        self.url = f"https://fcm.googleapis.com/v1/projects/{project}/messages:send"
        self.session = session

    def check(self) -> bool:
        body = {
            "validate_only": True,
            "message": {
                "topic": "yaren-deployment-validation-" + uuid4().hex,
                "data": {"kind": "routine_due"},
                "android": {"priority": "HIGH", "ttl": "60s", "restricted_package_name": "com.agenticdroid"},
            },
        }
        with self.session.post(self.url, json=body, timeout=(4, 8), allow_redirects=False) as response:
            return response.status_code == 200

    def send(self, notice: Notification, registration: Registration, ttl: int) -> DeliveryResult:
        body = {
            "message": {
                "token": registration.token,
                "data": notice.data(),
                "android": {"priority": "HIGH", "ttl": f"{ttl}s", "restricted_package_name": "com.agenticdroid"},
            },
        }
        try:
            response = self.session.post(self.url, json=body, timeout=(4, 8), allow_redirects=False)
        except (RefreshError, TransportError):
            return DeliveryResult(Result.RETRY, 60)
        except RequestException:
            # The request can reach FCM before transport fails. Avoid a second dispatch after ambiguity.
            return DeliveryResult(Result.UNCERTAIN)
        with response:
            status = response.status_code
            if status == 200:
                return DeliveryResult(Result.ACCEPTED)
            if status == 404:
                try:
                    payload = response.json()
                    details = payload["error"].get("details", [])
                    if any(
                        item.get("@type") == FCM_ERROR_DETAILS and item.get("errorCode") == "UNREGISTERED"
                        for item in details if isinstance(item, dict)
                    ):
                        return DeliveryResult(Result.INVALID_TOKEN)
                except (ValueError, KeyError, AttributeError, TypeError):
                    pass
            if status in {502, 504}:
                return DeliveryResult(Result.UNCERTAIN)
            if status in {401, 403, 429, 500, 503}:
                delay = retry_after(response.headers.get("Retry-After"))
                return DeliveryResult(Result.RETRY, max(delay, 60 if status in {401, 403, 429} else 0))
            return DeliveryResult(Result.REJECTED)


def connect(project: str) -> tuple[FirestoreSchedule, FcmSender]:
    credentials, _ = google.auth.default(scopes=[FIRESTORE_SCOPE, FCM_SCOPE])
    if isinstance(credentials, UserCredentials):
        raise ValueError("A runtime workload identity is required.")
    database = firestore.Client(project=project, database="(default)", credentials=credentials)
    return FirestoreSchedule(database), FcmSender(
        project, AuthorizedSession(credentials, refresh_timeout=READ_TIMEOUT, max_refresh_attempts=1),
    )
