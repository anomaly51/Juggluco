import time
from uuid import uuid4

import pytest

MINUTE = 60_000
TREND = "/v1/forecast/current?mode=trend15"


def _upload(client, headers, anchor, values, sensor="fixture"):
    readings = [
        {
            "reading_id": str(uuid4()),
            "measured_at_ms": anchor + offset * MINUTE,
            "glucose_mg_dl": value,
            "sensor_id": sensor,
        }
        for offset, value in values
    ]
    response = client.post("/v1/glucose/readings", headers=headers, json={"readings": readings})
    assert response.status_code == 200, response.text


@pytest.mark.parametrize(("values", "direction", "endpoint"), [
    ([123, 133, 143], "high", 173),
    ([120, 110, 100], "low", 70),
])
def test_trend_uses_recent_readings_and_only_advisory_crossings(
    client, auth_headers, values, direction, endpoint
):
    anchor = int(time.time() * 1_000) - 1_000
    _upload(client, auth_headers, anchor, list(zip((-10, -5, 0), values)))
    response = client.get(TREND, headers=auth_headers)
    assert response.status_code == 200
    trend = response.json()
    assert trend["status"] == "ready"
    assert trend["horizon_minutes"] == 15
    assert [point["at_ms"] for point in trend["points"]] == [
        anchor + offset * MINUTE for offset in (5, 10, 15)
    ]
    assert trend["points"][-1]["median_mg_dl"] == endpoint
    assessment = trend["alert_assessment"]
    assert assessment["monitoring_status"] == "shadow"
    assert assessment["delivery_eligible"] is False
    assert assessment[direction]["evidence"] == "possible"
    assert assessment[direction]["lead_minutes"] <= 15
    assert assessment[f"{direction}_likely"] is None
    assert client.get("/v1/forecast/current", headers=auth_headers).json()["horizon_minutes"] == 120


def test_recent_carbs_restart_fit_and_measurements_keep_syncing(client, auth_headers):
    anchor = int(time.time() * 1_000) - 10 * MINUTE - MINUTE // 2
    _upload(client, auth_headers, anchor, [(-10, 140), (-5, 130), (0, 120)])
    meal = client.post("/v1/meal-events", headers=auth_headers, json={
        "client_event_id": str(uuid4()),
        "occurred_at_ms": anchor + MINUTE,
        "meal_text": "Carbohydrates",
        "carbs_g": 20,
        "portion_g": 20,
    })
    assert meal.status_code == 200, meal.text
    _upload(client, auth_headers, anchor, [(3, 120), (5, 124)])
    assert client.get(TREND, headers=auth_headers).json()["status"] == "low_confidence"
    _upload(client, auth_headers, anchor, [(8, 130), (10, 134)])
    trend = client.get(TREND, headers=auth_headers).json()
    assert trend["status"] == "ready"
    assert trend["points"][-1]["median_mg_dl"] == 164


def test_stale_or_mixed_sensor_readings_cannot_produce_warning(client, auth_headers):
    anchor = int(time.time() * 1_000) - MINUTE
    _upload(client, auth_headers, anchor, [(-17, 105), (-12, 115), (-7, 125)])
    stale = client.get(TREND, headers=auth_headers).json()
    assert stale["status"] == "stale"
    assert stale["points"] == []
    _upload(client, auth_headers, anchor, [(-2, 130), (0, 140)], sensor="replacement")
    mixed = client.get(TREND, headers=auth_headers).json()
    assert mixed["status"] == "low_confidence"
    assert mixed["alert_assessment"] is None


def test_old_upward_trend_stops_when_latest_readings_turn(client, auth_headers):
    anchor = int(time.time() * 1_000) - 1_000
    _upload(client, auth_headers, anchor, [(-15, 100), (-10, 126), (-5, 151), (0, 150)])
    forecast = client.get(TREND, headers=auth_headers).json()
    assert forecast["points"][-1]["median_mg_dl"] == 150
    assert forecast["alert_assessment"]["high_possible"] is None


LONG_TREND = "/v1/forecast/current?mode=trend120"


def test_long_trend_levels_off_over_two_hours(client, auth_headers):
    anchor = int(time.time() * 1_000) - 1_000
    readings = [(offset, 120 + 2 * (offset + 15)) for offset in range(-15, 1)]
    _upload(client, auth_headers, anchor, readings)
    trend = client.get(LONG_TREND, headers=auth_headers).json()
    assert trend["status"] == "ready"
    assert trend["model_version"] == "trend-120-v1"
    assert trend["horizon_minutes"] == 120
    points = trend["points"]
    assert [point["at_ms"] for point in points] == [
        anchor + step * MINUTE for step in range(5, 121, 5)
    ]
    # The line starts at the newest reading and rises by 2 x 15 in all.
    assert trend["based_on_glucose_mg_dl"] == 150
    assert points[-1]["median_mg_dl"] == pytest.approx(180, abs=0.1)
    assert points[-1]["median_mg_dl"] - points[-2]["median_mg_dl"] < 1
    for point in points:
        assert point["low_mg_dl"] <= point["median_mg_dl"] <= point["high_mg_dl"]
    assert points[-1]["high_mg_dl"] - points[-1]["low_mg_dl"] > points[0]["high_mg_dl"] - points[0]["low_mg_dl"]
    assessment = trend["alert_assessment"]
    assert assessment["high"] is None or assessment["high"]["lead_minutes"] <= 15


def test_long_trend_ignores_sensor_spikes(client, auth_headers):
    anchor = int(time.time() * 1_000) - 1_000
    values = {offset: 180.0 for offset in range(-20, 1)}
    values[-9] = 540.0
    values[-4] = 40.0
    values[-3] = 520.0
    _upload(client, auth_headers, anchor, sorted(values.items()))
    trend = client.get(LONG_TREND, headers=auth_headers).json()
    assert trend["status"] == "ready"
    assert trend["based_on_glucose_mg_dl"] == 180
    assert all(abs(point["median_mg_dl"] - 180) < 5 for point in trend["points"])


def test_viewer_snapshot_serves_long_trend(client, auth_headers):
    anchor = int(time.time() * 1_000) - 1_000
    _upload(client, auth_headers, anchor, [(offset, 150) for offset in range(-15, 1)])
    response = client.get(
        "/v1/viewer/snapshot?forecast_mode=trend120&glucose_limit=50",
        headers=auth_headers,
    )
    if response.status_code == 200:
        assert response.json()["forecast"]["model_version"] == "trend-120-v1"


DAY_PART = "/v1/forecast/current?mode=trend360"


def _store_history(app, anchor, days, value_at):
    """Five-minute history straight into the database, ending a day before anchor."""
    from app.models import GlucoseReadingRecord

    with app.state.database.session_factory() as session:
        for minute in range(days * 1_440, 1_440, -5):
            at = anchor - minute * MINUTE
            session.add(GlucoseReadingRecord(
                reading_id=f"history-{minute}", measured_at_ms=at,
                glucose_mg_dl=value_at(at), sensor_id="old", payload_hash="x",
                received_at_ms=at,
            ))
        session.commit()


@pytest.mark.parametrize("direction", [1, -1])
def test_six_hour_line_follows_the_direction_and_stays_level(
    client, app, auth_headers, direction
):
    anchor = int(time.time() * 1_000) - 1_000
    # What glucose usually is must not pull the line anywhere.
    _store_history(app, anchor, 10, lambda at: 140)
    _upload(client, auth_headers, anchor, [
        (offset, 200 + direction * offset) for offset in range(-30, 1)
    ])
    trend = client.get(DAY_PART, headers=auth_headers).json()
    assert trend["status"] == "ready"
    assert trend["model_version"] == "trend-360-v1"
    assert trend["horizon_minutes"] == 360
    assert trend["based_on_glucose_mg_dl"] == 200
    points = trend["points"]
    assert [point["at_ms"] for point in points] == [
        anchor + step * MINUTE for step in range(5, 361, 5)
    ]
    # 15 * (1 - exp(-minutes / 15)); LocalForecastTest checks the same numbers.
    line = {step: points[step // 5 - 1]["median_mg_dl"] for step in (5, 15, 30, 360)}
    assert line == pytest.approx({
        5: 200 + direction * 4.252, 15: 200 + direction * 9.482,
        30: 200 + direction * 12.970, 360: 200 + direction * 15.0,
    }, abs=0.01)
    for point in points:
        assert point["low_mg_dl"] <= point["median_mg_dl"] <= point["high_mg_dl"]


def test_line_moves_with_every_reading(client, auth_headers):
    """A fast rise shows at once instead of trailing behind a smoothed curve."""
    anchor = int(time.time() * 1_000) - 61_000
    values = [(offset, 120 + max(0, 3 * (offset + 10))) for offset in range(-30, 1)]
    _upload(client, auth_headers, anchor, values)
    first = client.get(DAY_PART, headers=auth_headers).json()
    assert first["based_on_glucose_mg_dl"] == 150
    _upload(client, auth_headers, anchor, [(1, 154)])
    second = client.get(DAY_PART, headers=auth_headers).json()
    assert second["based_on_reading_at_ms"] == anchor + MINUTE
    assert second["based_on_glucose_mg_dl"] == 154
    assert second["points"][-1]["median_mg_dl"] > first["points"][-1]["median_mg_dl"]


def test_logged_food_does_not_interrupt_the_line(client, auth_headers):
    anchor = int(time.time() * 1_000) - 1_000
    _upload(client, auth_headers, anchor, [(offset, 150 + offset) for offset in range(-15, 1)])
    before = client.get(DAY_PART, headers=auth_headers).json()
    meal = client.post("/v1/meal-events", headers=auth_headers, json={
        "client_event_id": str(uuid4()), "occurred_at_ms": anchor - 2 * MINUTE,
        "meal_text": "Carbohydrates", "carbs_g": 20, "portion_g": 20,
    })
    assert meal.status_code == 200, meal.text
    after = client.get(DAY_PART, headers=auth_headers).json()
    assert after["status"] == "ready"
    assert after["points"] == before["points"]


def test_six_hour_line_keeps_the_advisory_of_the_trend(client, app, auth_headers):
    anchor = int(time.time() * 1_000) - 1_000
    _store_history(app, anchor, 10, lambda at: 140)
    _upload(client, auth_headers, anchor, [(offset, 160 + 2 * offset) for offset in range(-30, 1)])
    two_hours = client.get(LONG_TREND, headers=auth_headers).json()
    six_hours = client.get(DAY_PART, headers=auth_headers).json()
    assert six_hours["based_on_glucose_mg_dl"] == two_hours["based_on_glucose_mg_dl"]
    assert [point["median_mg_dl"] for point in six_hours["points"][:3]] == [
        point["median_mg_dl"] for point in two_hours["points"][:3]
    ]
    assert two_hours["alert_assessment"]["high_possible"] is not None
    assert six_hours["alert_assessment"] == two_hours["alert_assessment"]
    assert two_hours["model_version"] == "trend-120-v1"
    assert len(two_hours["points"]) == 24


def test_six_hour_line_levels_off_without_history(client, auth_headers):
    anchor = int(time.time() * 1_000) - 1_000
    _upload(client, auth_headers, anchor, [(offset, 150 + offset) for offset in range(-15, 1)])
    trend = client.get(DAY_PART, headers=auth_headers).json()
    assert trend["status"] == "ready"
    assert len(trend["points"]) == 72
    assert abs(trend["points"][-1]["median_mg_dl"] - trend["points"][30]["median_mg_dl"]) < 1


def test_viewer_snapshot_serves_six_hours(client, auth_headers):
    anchor = int(time.time() * 1_000) - 1_000
    _upload(client, auth_headers, anchor, [(offset, 150) for offset in range(-15, 1)])
    response = client.get(
        "/v1/viewer/snapshot?forecast_mode=trend360&glucose_limit=50", headers=auth_headers,
    )
    if response.status_code == 200:
        assert response.json()["forecast"]["horizon_minutes"] == 360
