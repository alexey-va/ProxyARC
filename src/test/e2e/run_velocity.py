"""Real Velocity server-list status, callback ingress and MySQL durability."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
from io import BytesIO
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


ROOT = Path(__file__).resolve().parents[3]
FIXTURES = Path(__file__).parent / "fixtures"
VELOCITY_SHA = "0844bcabdcdb4f5b875906fd4c3365bc1bb76918e42bc595ed88ad195258dd75"
VELOCITY_URL = (
    f"https://fill-data.papermc.io/v1/objects/{VELOCITY_SHA}/"
    "velocity-4.3.1-45.jar"
)
BASE_URL = "http://127.0.0.1:25876"
MINECRAFT_26_3_PROTOCOL = 777
# Credentials belong only to the disposable CI database and callback listener.
SECRET = "proxyarc-disposable-e2e-callback"
PASSWORD = "proxyarc-disposable-e2e-mysql"


def request(path, body=None, content_type="application/x-www-form-urlencoded"):
    req = Request(BASE_URL + path, data=body, headers={"Content-Type": content_type})
    try:
        response = urlopen(req, timeout=15)
    except HTTPError as failure:
        response = failure
    with response:
        return response.status, response.read().decode()


def sql(statement):
    return subprocess.check_output([
        "docker", "exec", "-e", f"MYSQL_PWD={PASSWORD}",
        os.environ["E2E_MYSQL_CONTAINER"], "mysql", "-uproxyarc_e2e",
        "--batch", "--skip-column-names", "proxyarc_e2e", "-e", statement,
    ], text=True, timeout=15).strip()


def assert_pending_events(count):
    actual = sql("SELECT COUNT(*), SUM(reward_state = 'PENDING') FROM arc_votes_events")
    assert actual == f"{count}\t{count}", actual
    components = sql(
        "SELECT component_key, provider, COALESCE(currency_id, ''), "
        "SUM(amount), COUNT(*) FROM arc_votes_reward_components "
        "GROUP BY component_key, provider, currency_id ORDER BY component_key"
    )
    expected = (
        f"premium\tredis_economy\ttokens\t{3 * count}.00\t{count}\n"
        f"standard\tvault\t\t{1000 * count}.00\t{count}"
    )
    assert components == expected, (components, expected)


def encode_varint(value):
    encoded = bytearray()
    while value >= 128:
        encoded.append((value & 127) | 128)
        value >>= 7
    encoded.append(value)
    return bytes(encoded)


def read_varint(stream):
    result = 0
    for shift in range(0, 35, 7):
        byte = stream.read(1)
        assert byte, "Truncated Minecraft VarInt"
        result |= (byte[0] & 127) << shift
        if byte[0] < 128:
            return result
    raise AssertionError("Minecraft VarInt exceeds five bytes")


def assert_minecraft_status(phase):
    host = b"e2e.local"
    port = 25577
    handshake = (
        b"\x00" + encode_varint(MINECRAFT_26_3_PROTOCOL) + encode_varint(len(host))
        + host + port.to_bytes(2, "big") + b"\x01"
    )
    with socket.create_connection(("127.0.0.1", port), timeout=5) as connection:
        with connection.makefile("rb") as wire:
            # The handshake selects STATUS. The second frame is the empty Status Request.
            connection.sendall(encode_varint(len(handshake)) + handshake + b"\x01\x00")
            length = read_varint(wire)
            assert 0 < length <= 65_536, f"Unexpected Minecraft STATUS frame length: {length}"
            frame = wire.read(length)
    assert len(frame) == length, "Truncated Minecraft STATUS frame"
    response = BytesIO(frame)
    assert read_varint(response) == 0, "Expected a Minecraft Status Response packet"
    json_length = read_varint(response)
    payload = response.read()
    assert len(payload) == json_length, "Invalid Minecraft STATUS JSON length"
    status = json.loads(payload)
    version = status["version"]
    assert version == {"name": "Velocity 1.7.2-26.3", "protocol": MINECRAFT_26_3_PROTOCOL}, status
    assert status["description"] == "ProxyARC disposable E2E", status
    print(f"PASS Minecraft 26.3 STATUS ({phase}): {version['name']}, protocol {version['protocol']}", flush=True)


@contextmanager
def running_velocity(directory, environment, phase):
    log_path = directory / f"velocity-{phase}.log"
    with log_path.open("w") as log:
        process = subprocess.Popen([
            "java", "-Xms128M", "-Xmx512M", "-Dterminal.jline=false",
            "-jar", "velocity.jar",
        ], cwd=directory, env=environment, stdin=subprocess.PIPE, stdout=log,
            stderr=subprocess.STDOUT, text=True)
        try:
            deadline = time.monotonic() + 120
            while time.monotonic() < deadline:
                assert process.poll() is None, f"Velocity exited: {log_path}\n{log_path.read_text()[-12000:]}"
                try:
                    callback_ready = request("/callbacks/minecraft-rating") == (405, "method_not_allowed")
                except (URLError, TimeoutError):
                    callback_ready = False
                if callback_ready:
                    try:
                        assert_minecraft_status(phase)
                        break
                    except ConnectionRefusedError:
                        # The callback can be ready before Velocity binds its game port.
                        pass
                time.sleep(0.2)
            else:
                raise AssertionError(f"Velocity callback and game port not ready: {log_path}\n{log_path.read_text()[-12000:]}")
            yield
        finally:
            if process.poll() is None:
                try:
                    process.stdin.write("shutdown\n")
                    process.stdin.flush()
                    process.wait(timeout=20)
                except (BrokenPipeError, subprocess.TimeoutExpired):
                    process.terminate()
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=5)


def main():
    build = ROOT / "build"
    build.mkdir(exist_ok=True)
    directory = Path(tempfile.mkdtemp(prefix="velocity-e2e-", dir=build))
    print(f"Velocity E2E artifacts: {directory}", flush=True)
    jar = ROOT / "build/libs/ProxyARC.jar"
    assert jar.is_file(), "Run ./gradlew shadowJar before this acceptance test"
    download = Request(VELOCITY_URL, headers={
        "User-Agent": "RusCrafting-E2E/1.0 (https://github.com/alexey-va/ProxyARC)",
    })
    with urlopen(download, timeout=60) as response:
        content = response.read()
    assert hashlib.sha256(content).hexdigest() == VELOCITY_SHA, "Velocity checksum mismatch"
    (directory / "velocity.jar").write_bytes(content)
    modules = directory / "plugins/proxyarc/modules"
    modules.mkdir(parents=True)
    shutil.copy(jar, directory / "plugins/ProxyARC.jar")
    shutil.copy(FIXTURES / "velocity.toml", directory / "velocity.toml")
    shutil.copy(FIXTURES / "votes.yml", modules / "votes.yml")
    for module in ("redis", "logging", "discord", "telegram", "portal-bridge"):
        (modules / f"{module}.yml").write_text("enabled: false\n")
    environment = os.environ | {
        "PROXYARC_E2E_MYSQL_PASSWORD": PASSWORD,
        "PROXYARC_E2E_CALLBACK_SECRET": SECRET,
    }
    timestamp = str(int(time.time()))
    nickname = "VelocityVoteE2E"
    signature = hashlib.sha1((nickname + timestamp + SECRET).encode()).hexdigest()
    form = urlencode({"username": nickname, "timestamp": timestamp, "signature": signature}).encode()
    with running_velocity(directory, environment, "first"):
        assert request("/callbacks/minecraft-rating", form) == (200, "ok")
        assert_pending_events(1)
        print("PASS real Velocity records signed callback and both pending currency components", flush=True)
        with ThreadPoolExecutor(max_workers=8) as workers:
            results = list(workers.map(lambda _: request("/callbacks/minecraft-rating", form), range(8)))
        assert results == [(200, "ok")] * 8, results
        assert_pending_events(1)
        bad_form = urlencode({"username": nickname, "timestamp": timestamp, "signature": "0" * 40}).encode()
        assert request("/callbacks/minecraft-rating", bad_form) == (403, "invalid_signature")
        assert_pending_events(1)
        print("PASS concurrent replay and invalid signature preserve one durable event", flush=True)

    with running_velocity(directory, environment, "restarted"):
        assert request("/callbacks/minecraft-rating", form) == (200, "ok")
        assert_pending_events(1)
        boundary = "ProxyArcE2EBoundary"
        fields = {"nick": nickname, "time": timestamp, "sign": signature}
        multipart = ("".join(
            f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'
            for key, value in fields.items()
        ) + f"--{boundary}--\r\n").encode()
        assert request("/callbacks/hotmc", multipart, f"multipart/form-data; boundary={boundary}") == (200, "ok")
        assert_pending_events(2)
        print("PASS process restart preserves deduplication and HotMC records a separate source", flush=True)


if __name__ == "__main__":
    main()
