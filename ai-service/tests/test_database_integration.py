"""Runs against a migrated database. Set DB_PASSWORD (documind_ai role) to enable."""
import os

import psycopg
import pytest

from app.config import Settings
from app.database import database_is_ready

pytestmark = pytest.mark.skipif(not os.getenv("DB_PASSWORD"), reason="DB_PASSWORD not set")


def connect(settings: Settings):
    return psycopg.connect(
        host=settings.db_host, port=settings.db_port, dbname=settings.db_name,
        user=settings.db_user, password=settings.db_password.get_secret_value(),
    )


def test_database_ready():
    assert database_is_ready(Settings())


def test_wrong_password_is_not_ready():
    # Requires password authentication (scram) on the server, as in Docker.
    assert not database_is_ready(Settings(db_password="definitely-wrong"))


@pytest.mark.parametrize("statement", [
    "SELECT * FROM app.system_metadata",
    "CREATE TABLE ai.forbidden (id int)",
    "DELETE FROM ai.system_metadata",
])
def test_ai_role_is_least_privilege(statement):
    with connect(Settings()) as connection, pytest.raises(psycopg.errors.InsufficientPrivilege):
        connection.execute(statement)
