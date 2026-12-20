"""Start a packaged Limbo fork twice against the same disposable Velocity data."""
import argparse
from pathlib import Path
import shutil
import time

from run_velocity import download_jar, java_environment, prepare_velocity, running_velocity


LIMBO_API_URL = "https://github.com/Elytrium/LimboAPI/releases/download/1.2.0/limboapi-1.2.0.jar"
LIMBO_API_SHA = "25582ebf5567fec1c20a03ad2c6e01fa05911a76749c67e7b0192acf508f7d31"


def reload_reply(process, log_path, plugin):
    start = log_path.stat().st_size
    process.stdin.write(f"{plugin} reload\n")
    process.stdin.flush()
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline and process.poll() is None:
        with log_path.open("rb") as log:
            log.seek(start)
            for line in log.read().decode(errors="replace").splitlines():
                if line.endswith("Reloaded successfully!"):
                    return line
        time.sleep(0.2)
    raise AssertionError(f"{plugin} did not handle its reload command: {log_path}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plugin", choices=["limboauth", "limbofilter"])
    plugin = parser.parse_args().plugin
    build = Path.cwd() / "build"
    candidates = [
        jar for jar in (build / "libs").glob(f"{plugin}-*.jar")
        if not jar.name.endswith(("-sources.jar", "-javadoc.jar", "-plain.jar"))
    ]
    assert len(candidates) == 1, f"Expected one packaged {plugin} JAR, found {candidates}"
    directory = prepare_velocity(build)
    plugins = directory / "plugins"
    download_jar(LIMBO_API_URL, LIMBO_API_SHA, plugins / "limboapi.jar")
    shutil.copy(candidates[0], plugins)
    config = plugins / plugin / "config.yml"
    marker = 'prefix: "Disposable 26.3"'
    for phase in ("first", "restarted"):
        log_path = directory / f"velocity-{phase}.log"
        with running_velocity(directory, java_environment(), phase, require_callback=False) as process:
            assert config.stat().st_size > 0, f"{plugin} did not initialize"
            if phase == "first":
                # Change the file while the old settings are still loaded.
                lines = config.read_text().splitlines()
                indexes = [i for i, line in enumerate(lines) if line.startswith("prefix: ")]
                assert len(indexes) == 1 and marker not in lines, f"Unexpected prefix in {config}"
                lines[indexes[0]] = marker
                config.write_text("\n".join(lines) + "\n")
                if plugin == "limbofilter":
                    # The outgoing command handler replies with its cached old component.
                    # Its replacement must already use the new prefix in the same process.
                    reload_reply(process, log_path, plugin)
            reply = reload_reply(process, log_path, plugin)
            assert reply.endswith("Disposable 26.3 Reloaded successfully!"), reply
        assert marker in config.read_text().splitlines(), f"{plugin} discarded the custom prefix ({phase})"
        log = log_path.read_text(errors="replace")
        assert "[limboapi]: Loaded!" in log and log.count(f"Loaded plugin {plugin} ") == 1, log[-12000:]
        if plugin == "limboauth":
            assert (plugins / plugin / "limboauth-v2.mv.db").stat().st_size > 0
        print(f"PASS {plugin} initialized and stopped cleanly ({phase})", flush=True)


if __name__ == "__main__":
    main()
