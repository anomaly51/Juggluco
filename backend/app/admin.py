"""Owner-only overview of the phones that use this server.

Only the installation that claimed the server's original history may read it.
Profile databases are opened read-only: looking at a person never starts their
runtime and cannot change their data.
"""
from __future__ import annotations

import sqlite3
import time
from contextlib import closing
from pathlib import Path

from fastapi import HTTPException

DAY_MS = 86_400_000
SEEN_INTERVAL_MS = 60_000
CHART_STEP_MS = 5 * 60_000


def _header_number(value: str | None, highest: int) -> int | None:
    if not value or not value.isascii() or not value.isdigit() or len(value) > 15:
        return None
    number = int(value)
    return number if 0 < number <= highest else None


class Admin:
    def __init__(self, registry, directory: Path, owner_database: Path):
        self.registry, self.directory, self.owner_database = registry, directory, owner_database

    def _connect(self):
        connection = self.registry.connect()
        connection.execute("""CREATE TABLE IF NOT EXISTS installation_status (
            installation_id TEXT PRIMARY KEY, seen_at_ms INTEGER, version_code INTEGER,
            updated_at_ms INTEGER, name TEXT)""")
        return connection

    def seen(self, identifier: str, headers) -> None:
        """Remember contact and, from app 929 on, the installed version."""
        try:
            self._seen(identifier, headers)
        except sqlite3.Error:
            pass  # Statistics must never cost anybody a glucose reading.

    def _seen(self, identifier: str, headers) -> None:
        now = int(time.time() * 1000)
        version = _header_number(headers.get("x-juggluco-version"), 10_000_000)
        updated = _header_number(headers.get("x-juggluco-updated"), now + DAY_MS) if version else None
        with closing(self._connect()) as connection, connection:
            row = connection.execute("SELECT * FROM installation_status WHERE installation_id = ?",
                                     (identifier,)).fetchone()
            changed = version and (row is None or row["version_code"] != version
                                   or row["updated_at_ms"] != updated)
            if row and not changed and now - (row["seen_at_ms"] or 0) < SEEN_INTERVAL_MS:
                return
            connection.execute("""INSERT INTO installation_status
                (installation_id, seen_at_ms, version_code, updated_at_ms)
                VALUES (?, ?, ?, ?) ON CONFLICT(installation_id) DO UPDATE SET
                seen_at_ms = excluded.seen_at_ms""", (identifier, now, version, updated))
            if changed:
                connection.execute("""UPDATE installation_status SET version_code = ?,
                    updated_at_ms = ? WHERE installation_id = ?""",
                                   (version, updated, identifier))

    def _rows(self):
        with closing(self._connect()) as connection:
            return connection.execute("""SELECT i.id, i.legacy, i.dns_label, i.created_at, s.*
                FROM installations i LEFT JOIN installation_status s
                ON s.installation_id = i.id""").fetchall()

    def _readings(self, row, *, day=False):
        path = self.owner_database if row["legacy"] else self.directory / row["id"] / "health.sqlite3"
        if not path.is_file():
            return None, []
        try:
            with closing(sqlite3.connect(f"{path.resolve().as_uri()}?mode=ro", uri=True, timeout=5)) as connection:
                connection.row_factory = sqlite3.Row
                last = connection.execute("""SELECT measured_at_ms, glucose_mg_dl, trend_mg_dl_min,
                    received_at_ms FROM glucose_readings
                    ORDER BY measured_at_ms DESC, reading_id DESC LIMIT 1""").fetchone()
                if last is None or not day:
                    return last, []
                # The last value of every five minutes keeps the chart small.
                points = {}
                for at, glucose in connection.execute("""SELECT measured_at_ms, glucose_mg_dl
                        FROM glucose_readings WHERE measured_at_ms > ?
                        ORDER BY measured_at_ms, reading_id""", (last["measured_at_ms"] - DAY_MS,)):
                    points[at // CHART_STEP_MS] = [at, glucose]
                return last, list(points.values())
        except sqlite3.Error:
            # One unreadable profile must not hide everybody else.
            return None, []

    def _describe(self, row, last):
        reading = None if last is None else {
            "measured_at_ms": last["measured_at_ms"], "glucose_mg_dl": last["glucose_mg_dl"],
            "trend_mg_dl_min": last["trend_mg_dl_min"]}
        seen = max(row["seen_at_ms"] or 0, last["received_at_ms"] if last is not None else 0)
        return {"id": row["id"], "owner": bool(row["legacy"]), "name": row["name"] or "",
                "link_name": row["dns_label"] or "", "created_at_ms": row["created_at"] * 1000,
                "seen_at_ms": seen or None, "version_code": row["version_code"],
                "updated_at_ms": row["updated_at_ms"], "reading": reading}

    def users(self):
        users = [self._describe(row, self._readings(row)[0]) for row in self._rows()]
        users.sort(key=lambda user: (-(user["seen_at_ms"] or 0), -user["created_at_ms"]))
        now = int(time.time() * 1000)
        return {"now_ms": now, "users": users,
                "active": sum((user["seen_at_ms"] or 0) > now - DAY_MS for user in users)}

    def user(self, identifier: str):
        for row in self._rows():
            if row["id"] == identifier:
                last, points = self._readings(row, day=True)
                return {**self._describe(row, last), "now_ms": int(time.time() * 1000), "points": points}
        raise HTTPException(404, "user not found")

    def rename(self, identifier: str, name):
        if not isinstance(name, str) or len(name.strip()) > 60 or not (name.strip().isprintable()):
            raise HTTPException(422, "name invalid")
        with closing(self._connect()) as connection, connection:
            if not connection.execute("SELECT 1 FROM installations WHERE id = ?", (identifier,)).fetchone():
                raise HTTPException(404, "user not found")
            connection.execute("""INSERT INTO installation_status (installation_id, name) VALUES (?, ?)
                ON CONFLICT(installation_id) DO UPDATE SET name = excluded.name""",
                               (identifier, name.strip()))
        return self.user(identifier)
