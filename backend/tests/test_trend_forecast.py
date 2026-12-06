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
