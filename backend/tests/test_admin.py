import time

from fastapi.testclient import TestClient

from app.main import create_app
from conftest import make_settings
from test_connections import register
from test_forecast import reading_batch


def phones(client):
    return register(client, claim=True), register(client), register(client)


def test_owner_sees_everyone_with_glucose_version_and_update_time(tmp_path):
    now = int(time.time() * 1000)
    with TestClient(create_app(make_settings(tmp_path)), base_url="https://testserver") as client:
        (owner, oh), (person, ph), (silent, _) = phones(client)
        assert owner["admin"] is True and person["admin"] is False
        batch = reading_batch(now)
        version = {"X-Juggluco-Version": "929", "X-Juggluco-Updated": str(now - 5_000)}
        assert client.post(person["api_path"] + "/v1/glucose/readings", headers=ph | version,
                           json=batch).status_code == 200
        answer = client.get(owner["api_path"] + "/admin/users", headers=oh)
        assert answer.headers["cache-control"] == "no-store"
        users = {user["id"]: user for user in answer.json()["users"]}
        assert len(users) == 3 and answer.json()["active"] == 2
        assert answer.json()["users"][-1]["id"] == silent["installation_id"]
        seen = users[person["installation_id"]]
        last = max(batch["readings"], key=lambda reading: reading["measured_at_ms"])
        assert seen["reading"]["glucose_mg_dl"] == last["glucose_mg_dl"]
        assert (seen["version_code"], seen["updated_at_ms"]) == (929, now - 5_000)
        assert users[silent["installation_id"]]["reading"] is None
        assert users[silent["installation_id"]]["seen_at_ms"] is None
        assert users[owner["installation_id"]]["owner"] is True
        # An older or broken client must not erase a known version.
        client.get(person["api_path"] + "/connection", headers=ph | {"X-Juggluco-Version": "x"})
        detail = client.get(owner["api_path"] + "/admin/users/" + person["installation_id"], headers=oh).json()
        assert detail["version_code"] == 929
        assert detail["points"][-1] == [last["measured_at_ms"], last["glucose_mg_dl"]]
        assert len(detail["points"]) <= 289
        text = answer.text + str(detail)
        for private in (ph["Authorization"][7:], person["viewer_path"].split("=")[1], "owner_hash"):
            assert private not in text


def test_nobody_else_can_open_the_admin_panel(tmp_path):
    with TestClient(create_app(make_settings(tmp_path)), base_url="https://testserver") as client:
        (owner, oh), (person, ph), _ = phones(client)
        name = "/admin/users/" + owner["installation_id"] + "/name"
        assert client.get(person["api_path"] + "/admin/users", headers=ph).status_code == 404
        assert client.get(person["api_path"] + "/admin/users/" + owner["installation_id"], headers=ph).status_code == 404
        assert client.post(person["api_path"] + name, headers=ph, json={"name": "x"}).status_code == 404
        assert client.get(owner["api_path"] + "/admin/users", headers=ph).status_code == 401
        assert client.get(owner["api_path"] + "/admin/users").status_code == 401
        assert client.get("/v1/shares/" + owner["viewer_path"].split("=")[1] + "/admin/users").status_code in {401, 404}
        assert client.get("/admin/users").status_code == 404


def test_owner_names_a_person_and_bad_requests_change_nothing(tmp_path):
    settings = make_settings(tmp_path)
    with TestClient(create_app(settings), base_url="https://testserver") as client:
        (owner, oh), (person, ph), _ = phones(client)
        users = owner["api_path"] + "/admin/users"
        url = users + "/" + person["installation_id"] + "/name"
        assert client.post(url, headers=oh, json={"name": " Мама "}).json()["name"] == "Мама"
        for bad in ("x" * 61, 5, None, "a\nb"):
            assert client.post(url, headers=oh, json={"name": bad}).status_code == 422
        for path in ("/../../registry", "/nobody", "/nobody/name"):
            assert client.get(users + path, headers=oh).status_code == 404
        assert client.post(users + "/nobody/name", headers=oh, json={"name": "x"}).status_code == 404
        assert client.delete(users, headers=oh).status_code == 404
        # The name stays private to the owner.
        assert "Мама" not in client.get(person["api_path"] + "/connection", headers=ph).text
    with TestClient(create_app(settings), base_url="https://testserver") as client:
        names = [user["name"] for user in client.get(users, headers=oh).json()["users"]]
        assert "Мама" in names


def test_viewing_does_not_start_other_profiles_and_survives_a_broken_one(tmp_path):
    app = create_app(make_settings(tmp_path))
    with TestClient(app, base_url="https://testserver") as client:
        (owner, oh), (person, _), (other, _) = phones(client)
        connections = app.state.connections
        (connections.directory / other["installation_id"] / "health.sqlite3").write_bytes(b"broken")
        connections.runtimes.pop(person["installation_id"])
        answer = client.get(owner["api_path"] + "/admin/users", headers=oh)
        assert answer.status_code == 200 and len(answer.json()["users"]) == 3
        assert person["installation_id"] not in connections.runtimes
