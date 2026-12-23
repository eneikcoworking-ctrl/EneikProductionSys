"""
Real, non-mocked coverage for launcher.py's port-remap logic (2026-08-11, reliability-strengthening
plan). This is the exact class of bug none of the Java-side mocked tests could ever catch tonight:
docker-cli missing, wrong health-check defaults, port collision, and the ports: list-concatenation
merge bug all live in this Python sidecar's own real interaction with YAML and Docker Compose, not in
any Java business logic. Runs against a real docker-compose.yml written to a temp file and real
PyYAML parsing/dumping - never a mock of yaml or of the file system.

Run with: pip install pytest && pytest test_launcher.py
"""
import yaml

from launcher import _remap_ports, EXTERNAL_PORT_BASE


def _write_compose(tmp_path, content: str):
    compose_file = tmp_path / "docker-compose.yml"
    compose_file.write_text(content)
    return compose_file


def test_remaps_a_single_published_port_matching_the_real_incident(tmp_path):
    # Exact shape of test-forty-third's real docker-compose.yml that collided with this factory's own
    # backend on host port 8080.
    compose_file = _write_compose(tmp_path, """
services:
  app:
    build:
      context: .
      dockerfile: Dockerfile
    ports:
      - "8080:8080"
    environment:
      - SPRING_PROFILES_ACTIVE=prod
""")

    port_map = _remap_ports(compose_file)

    assert port_map == {"app": (EXTERNAL_PORT_BASE, "8080")}
    assert EXTERNAL_PORT_BASE >= 18200, "must not collide with host production ports 18080..18113"
    rewritten = yaml.safe_load(compose_file.read_text())
    assert rewritten["services"]["app"]["ports"] == [f"{EXTERNAL_PORT_BASE}:8080"]
    # Every other key must survive untouched - the whole point is a surgical port rewrite, not a
    # regeneration of the file.
    assert rewritten["services"]["app"]["build"] == {"context": ".", "dockerfile": "Dockerfile"}
    assert rewritten["services"]["app"]["environment"] == ["SPRING_PROFILES_ACTIVE=prod"]


def test_remaps_multiple_services_to_sequential_ports(tmp_path):
    compose_file = _write_compose(tmp_path, """
services:
  app:
    ports:
      - "8080:8080"
  admin:
    ports:
      - "9000:9000"
""")

    port_map = _remap_ports(compose_file)

    assert port_map == {"app": (EXTERNAL_PORT_BASE, "8080"), "admin": (EXTERNAL_PORT_BASE + 1, "9000")}
    rewritten = yaml.safe_load(compose_file.read_text())
    assert rewritten["services"]["app"]["ports"] == [f"{EXTERNAL_PORT_BASE}:8080"]
    assert rewritten["services"]["admin"]["ports"] == [f"{EXTERNAL_PORT_BASE + 1}:9000"]


def test_a_service_with_no_ports_key_is_left_untouched(tmp_path):
    compose_file = _write_compose(tmp_path, """
services:
  worker:
    build:
      context: .
""")
    original = compose_file.read_text()

    port_map = _remap_ports(compose_file)

    assert port_map == {}
    assert compose_file.read_text() == original


def test_a_malformed_compose_file_returns_an_empty_map_instead_of_raising(tmp_path):
    compose_file = _write_compose(tmp_path, "not: [valid, yaml: structure")

    port_map = _remap_ports(compose_file)

    assert port_map == {}


def test_bound_memory_gives_every_unbounded_service_the_declared_limit(tmp_path, monkeypatch):
    """Plan §4.44. The launcher starts the product through the host docker socket, so its own 256m binds
    nothing it starts. Measured 2026-08-30: the product answered Cloudflare 530/1033 because no container of
    it existed - the launcher was kept down precisely because starting it reopened that unbounded path."""
    import launcher

    compose = tmp_path / "docker-compose.resolved.yml"
    compose.write_text(
        "services:\n"
        "  api:\n"
        "    image: api\n"
        "  db:\n"
        "    image: db\n"
        "    mem_limit: 128m\n"
    )
    monkeypatch.setattr(launcher, "CLIENT_STACK_MEM_LIMIT", "384m")

    bounded = launcher._bound_memory(compose)

    spec = launcher.yaml.safe_load(compose.read_text())
    assert bounded == 1
    assert spec["services"]["api"]["mem_limit"] == "384m"
    assert spec["services"]["db"]["mem_limit"] == "128m", "the client's own decision is not overwritten"


def test_bound_memory_changes_nothing_when_no_limit_is_declared(tmp_path, monkeypatch):
    """The other half: with nothing declared the launcher behaves exactly as before, so an operator who has
    not set the bound is not silently given one this factory invented."""
    import launcher

    compose = tmp_path / "docker-compose.resolved.yml"
    original = "services:\n  api:\n    image: api\n"
    compose.write_text(original)
    monkeypatch.setattr(launcher, "CLIENT_STACK_MEM_LIMIT", "")

    assert launcher._bound_memory(compose) == 0
    assert compose.read_text() == original


def _start_local_http_server(handler_cls):
    import threading
    from http.server import HTTPServer

    server = HTTPServer(("127.0.0.1", 0), handler_cls)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, f"http://127.0.0.1:{port}"


def test_boundary_smoke_passes_on_clean_4xx_and_2xx_under_3s():
    """Pass 6.2: Boundary HTTP smoke accepts 2xx/4xx responses on empty, malformed, Cyrillic, and
    boundary-query payloads and stays strictly within the 3-second budget."""
    import json
    from http.server import BaseHTTPRequestHandler
    import launcher

    received = []

    class CleanHandler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):  # noqa: A002
            pass

        def do_GET(self):
            received.append(("GET", self.path))
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b'{"status":"ok"}')

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            received.append(("POST", self.path, raw.decode("utf-8", errors="replace")))
            try:
                parsed = json.loads(raw.decode("utf-8"))
            except Exception:
                self.send_response(400)
                self.end_headers()
                self.wfile.write(b'{"error":"invalid json"}')
                return
            if not parsed or parsed.get("value", 0) < 0:
                self.send_response(422)
                self.end_headers()
                self.wfile.write(b'{"error":"validation failed"}')
                return
            self.send_response(201)
            self.end_headers()

    server, base_url = _start_local_http_server(CleanHandler)
    try:
        resp = launcher.boundary_smoke(launcher.BoundarySmokeRequest(
            base_url=base_url,
            paths=["/measurements"],
            budget_seconds=3.0,
        ))
        assert resp.passed is True
        assert resp.probes_run == 4
        assert resp.server_errors == []
        assert resp.duration_ms < 3000
        # Confirm Cyrillic UTF-8 payload actually reached the server intact
        assert any("Тестовый замер" in item[2] for item in received if item[0] == "POST")
    finally:
        server.shutdown()


def test_boundary_smoke_fails_when_cyrillic_or_malformed_payload_triggers_http_500():
    """Pass 6.2 falsification: any HTTP 500 on malformed JSON or Cyrillic payload must fail smoke."""
    from http.server import BaseHTTPRequestHandler
    import launcher

    class CrashingHandler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):  # noqa: A002
            pass

        def do_GET(self):
            self.send_response(200)
            self.end_headers()

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            if b"invalid-json" in raw or "Тестовый".encode("utf-8") in raw:
                self.send_response(500)
                self.end_headers()
                self.wfile.write(b"Internal Server Error: UnicodeEncodeError")
                return
            self.send_response(400)
            self.end_headers()

    server, base_url = _start_local_http_server(CrashingHandler)
    try:
        resp = launcher.boundary_smoke(launcher.BoundarySmokeRequest(
            base_url=base_url,
            paths=["/api/items"],
            budget_seconds=3.0,
        ))
        assert resp.passed is False
        assert resp.probes_run == 4
        assert len(resp.server_errors) == 2
        assert "BOUNDARY_SMOKE_5XX" in (resp.error or "")
        assert {e["probe_name"] for e in resp.server_errors} == {"malformed_json_post", "cyrillic_boundary_post"}
    finally:
        server.shutdown()


def test_healthcheck_with_optional_boundary_smoke_surfaces_5xx_failure():
    """Pass 6.2: /healthcheck remains backward compatible by default, and surfaces 5xx when
    run_boundary_smoke=True."""
    from http.server import BaseHTTPRequestHandler
    import launcher

    class HealthOkApi500Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):  # noqa: A002
            pass

        def do_GET(self):
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"ok")

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0"))
            self.rfile.read(length)
            self.send_response(500)
            self.end_headers()
            self.wfile.write(b"boom")

    server, base_url = _start_local_http_server(HealthOkApi500Handler)
    try:
        default_hc = launcher.healthcheck(launcher.HealthCheckRequest(
            url=f"{base_url}/health",
            timeout_seconds=1.0,
        ))
        assert default_hc.status_code == 200
        assert default_hc.boundary_smoke_passed is None

        smoke_hc = launcher.healthcheck(launcher.HealthCheckRequest(
            url=f"{base_url}/health",
            timeout_seconds=1.0,
            run_boundary_smoke=True,
            smoke_paths=["/measurements"],
        ))
        assert smoke_hc.status_code == 200
        assert smoke_hc.boundary_smoke_passed is False
        assert smoke_hc.boundary_smoke_errors
        assert "BOUNDARY_SMOKE_5XX" in (smoke_hc.error or "")
    finally:
        server.shutdown()

