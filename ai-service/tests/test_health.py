import pytest
from fastapi.testclient import TestClient

from app import main
from app.config import Settings, get_settings

TEST_TOKEN = "x" * 40


@pytest.fixture
def client():
    main.app.dependency_overrides[get_settings] = lambda: Settings(
        db_password="unused",
        internal_service_token=TEST_TOKEN,
    )
    yield TestClient(main.app)
    main.app.dependency_overrides.clear()


def test_liveness_does_not_touch_database(client, monkeypatch):
    monkeypatch.setattr(main, "database_is_ready", lambda _: pytest.fail("database was called"))
    assert client.get("/health/live").json() == {"status": "UP"}


@pytest.mark.parametrize("ready,code", [(True, 200), (False, 503)])
def test_readiness_reflects_database(client, monkeypatch, ready, code):
    monkeypatch.setattr(main, "database_is_ready", lambda _: ready)
    response = client.get("/health/ready")
    assert response.status_code == code
    assert TEST_TOKEN not in response.text


def test_valid_request_id_is_echoed_and_unsafe_one_replaced(client):
    assert client.get("/health/live", headers={"X-Request-ID": "abc-123"}).headers["X-Request-ID"] == "abc-123"
    assert client.get("/health/live", headers={"X-Request-ID": "bad id!"}).headers["X-Request-ID"] != "bad id!"


def test_unhandled_errors_do_not_leak_details(client, monkeypatch):
    def boom(_):
        raise RuntimeError("secret detail")

    monkeypatch.setattr(main, "database_is_ready", boom)
    response = client.get("/health/ready")
    assert response.status_code == 500
    assert "secret detail" not in response.text
    assert TEST_TOKEN not in response.text
